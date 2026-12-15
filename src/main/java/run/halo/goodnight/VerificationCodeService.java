package run.halo.goodnight;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/**
 * 邮箱验证码：生成 6 位码，存内存（带过期），发到报名邮箱。
 *
 * <p>发信链路：插件后台独立 SMTP → 复用 Halo 系统邮箱配置由插件原样发 HTML →
 * 最后回退 Halo 通知中心（模板会改写正文，只作兜底）。验证码只存在内存，
 * 插件重启即失效（报名是短时效操作，可接受），校验时一次性消费。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VerificationCodeService {

    /** ReasonType，与 extensions/notification.yaml 里声明的一致（回退链路用）。 */
    public static final String CODE_REASON = "goodnight-verify-code";
    static final String RECEIPT_EMAIL_ATTR = "receiptEmail";
    static final Duration CODE_TTL = Duration.ofMinutes(10);
    static final Duration SEND_INTERVAL = Duration.ofSeconds(60);

    private final NotificationCenter notificationCenter;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final SmtpMailService smtpMailService;
    private final HaloMailService haloMailService;

    /** 验证码邮件主题前缀，编号直接拼在后面（锁屏/列表一眼可读）。 */
    private static final String CODE_SUBJECT = "晚安计划·邮箱验证码";

    /** 验证码邮件正文模板，放在资源里方便改版：{{CODE}} 为完整验证码，{{D1}}..{{D6}} 为逐位。 */
    private static final String CODE_HTML = loadCodeTemplate();

    private static String loadCodeTemplate() {
        try (var in = VerificationCodeService.class.getResourceAsStream("/mail/verify-code.html")) {
            if (in == null) {
                throw new IllegalStateException("缺少验证码邮件模板资源: /mail/verify-code.html");
            }
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取验证码邮件模板失败", e);
        }
    }

    /** 把 6 位码灌进模板：完整码用于预文本与标题，逐位用于六个格子。 */
    static String renderCodeHtml(String code, String wall) {
        var html = CODE_HTML.replace("{{CODE}}", code)
            .replace("{{WALL}}", wall == null || wall.isBlank() ? "全国高校自媒体联盟" : wall);
        for (var i = 0; i < 6 && i < code.length(); i++) {
            html = html.replace("{{D" + (i + 1) + "}}", String.valueOf(code.charAt(i)));
        }
        return html;
    }

    /** 发码结果：区分限流、已派发、投递失败，避免把真实故障误报成「太频繁」。 */
    public enum SendOutcome { SENT, THROTTLED, FAILED }

    private record CodeEntry(String code, Instant expiresAt) {}

    private final Map<String, CodeEntry> codes = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastSent = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** 生成并发送验证码。 */
    public Mono<SendOutcome> sendCode(String email) {
        return sendCode(email, null, null);
    }

    /** 带学校参数的版本：独立 SMTP 时按学校选对应校墙的发信邮箱。 */
    public Mono<SendOutcome> sendCode(String email, String school, String wall) {
        var normalized = email.trim().toLowerCase(java.util.Locale.ROOT);
        var now = Instant.now();
        var prev = lastSent.get(normalized);
        if (prev != null && prev.plus(SEND_INTERVAL).isAfter(now)) {
            return Mono.just(SendOutcome.THROTTLED); // 60 秒内不允许重发
        }
        var code = String.format("%06d", random.nextInt(1000000));
        codes.put(normalized, new CodeEntry(code, now.plus(CODE_TTL)));
        lastSent.put(normalized, now);

        var html = renderCodeHtml(code, wall);
        // 验证码同时放进标题：收件箱列表、锁屏推送里不用点开邮件就能看到。
        // 与通知中心模板 "晚安计划 · 邮箱验证码 [(${code})]" 保持同一口径。
        return smtpMailService.sendOne(normalized, CODE_SUBJECT + code, html, school)
            .flatMap(sentBySmtp -> {
                if (Boolean.TRUE.equals(sentBySmtp)) {
                    return Mono.just(SendOutcome.SENT);
                }
                // 后台没单独配 SMTP 时，复用 Halo 系统邮箱由插件原样发 HTML；
                // 两边都不可用才回退通知中心（模板会改写正文，带模板尾巴）。
                return haloMailService.send(normalized, CODE_SUBJECT + code, html)
                    .flatMap(sentByHaloMail -> Boolean.TRUE.equals(sentByHaloMail)
                        ? Mono.just(SendOutcome.SENT)
                        : emitCode(normalized, code, wall)
                            .subscribeOn(Schedulers.boundedElastic())
                            .timeout(Duration.ofSeconds(10))
                            .thenReturn(SendOutcome.SENT));
            })
            .onErrorResume(error -> {
                log.warn("晚安计划验证码邮件派发失败: {}", error.toString());
                // 投递失败：回滚码与限流时间戳，让用户可立即重试，不被误锁 60 秒。
                codes.remove(normalized);
                lastSent.remove(normalized);
                return Mono.just(SendOutcome.FAILED);
            });
    }

    /** 校验验证码，成功即消费（一次性）。 */
    public boolean verify(String email, String code) {
        var ok = check(email, code);
        if (ok) {
            codes.remove(email.trim().toLowerCase(java.util.Locale.ROOT));
        }
        return ok;
    }

    /**
     * 校验但不消费：供「查本人寄语」这类只读操作使用。
     * 用户在同一个弹层里先查后改，查询若消费掉验证码，紧跟着的保存就会因码已失效而失败。
     * 验证码仍有 10 分钟有效期，且只有本人邮箱能收到，只读场景允许复用。
     */
    public boolean check(String email, String code) {
        if (email == null || code == null) {
            return false;
        }
        var normalized = email.trim().toLowerCase(java.util.Locale.ROOT);
        var entry = codes.get(normalized);
        if (entry == null || entry.expiresAt().isBefore(Instant.now())) {
            codes.remove(normalized);
            return false;
        }
        return constantTimeEquals(entry.code(), code.trim());
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (var i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    /** 回退链路：Halo 通知中心。 */
    private Mono<Void> emitCode(String email, String code, String wall) {
        var interest = new Subscription.InterestReason();
        interest.setReasonType(CODE_REASON);
        interest.setExpression("props.%s == '%s'".formatted(
            RECEIPT_EMAIL_ATTR, email.replace("'", "''")));
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());

        var subject = Reason.Subject.builder()
            .apiVersion("goodnight.plugin.halo.run/v1alpha1")
            .kind("Signup")
            .name("verify-" + email)
            .title(CODE_SUBJECT)
            .build();
        Map<String, Object> attributes = Map.of(
            RECEIPT_EMAIL_ATTR, email,
            "code", code,
            "email", email,
            "wall", wall == null ? "" : wall
        );
        return notificationCenter.subscribe(subscriber, interest)
            .then(notificationReasonEmitter.emit(CODE_REASON, builder -> builder
                .author(UserIdentity.anonymousWithEmail(email))
                .subject(subject)
                .attributes(attributes)))
            .then();
    }
}
