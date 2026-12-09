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
 * <p>发信链路优先走独立 SMTP（插件自己配置的发信邮箱，支持 HTML），未配置时回退 Halo
 * 通知中心。验证码只存在内存，插件重启即失效（报名是短时效操作，可接受），校验时一次性消费。</p>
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

    /** 系统默认文案（后台未配置时的兜底，避免正文出现空验证码）。 */
    private static final String CODE_SUBJECT = "晚安计划 · 邮箱验证码";
    private static final String CODE_HTML = """
        <div style="max-width:600px;margin:0 auto;padding:32px 24px;color:#2b2340;
             font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','Microsoft YaHei',sans-serif;
             line-height:1.8;background:linear-gradient(180deg,#2b2a5e,#6b4a7a);border-radius:14px;">
          <div style="background:rgba(255,255,255,.96);border-radius:10px;padding:28px;">
            <div style="font-size:13px;color:#8a7fa8;">全国高校自媒体联盟 · 晚安计划</div>
            <h2 style="margin:8px 0 18px;font-size:20px;color:#4a3a6a;">邮箱验证码</h2>
            <p style="margin:0 0 16px;font-size:15px;">你的报名验证码是：</p>
            <div style="display:inline-block;padding:12px 22px;background:#f5eef8;border-radius:8px;
                        font-size:28px;letter-spacing:6px;font-weight:700;color:#d13e43;">%s</div>
            <p style="margin:18px 0 0;font-size:13px;color:#8a7fa8;">验证码 10 分钟内有效，请勿转发给他人。若非本人操作，请忽略此邮件。</p>
          </div>
        </div>
        """;

    /** 发码结果：区分限流、已派发、投递失败，避免把真实故障误报成「太频繁」。 */
    public enum SendOutcome { SENT, THROTTLED, FAILED }

    private record CodeEntry(String code, Instant expiresAt) {}

    private final Map<String, CodeEntry> codes = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastSent = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** 生成并发送验证码。 */
    public Mono<SendOutcome> sendCode(String email) {
        return sendCode(email, null);
    }

    /** 带学校参数的版本：独立 SMTP 时按学校选对应校墙的发信邮箱。 */
    public Mono<SendOutcome> sendCode(String email, String school) {
        var normalized = email.trim().toLowerCase(java.util.Locale.ROOT);
        var now = Instant.now();
        var prev = lastSent.get(normalized);
        if (prev != null && prev.plus(SEND_INTERVAL).isAfter(now)) {
            return Mono.just(SendOutcome.THROTTLED); // 60 秒内不允许重发
        }
        var code = String.format("%06d", random.nextInt(1000000));
        codes.put(normalized, new CodeEntry(code, now.plus(CODE_TTL)));
        lastSent.put(normalized, now);

        var html = CODE_HTML.formatted(code);
        // 验证码同时放进标题：收件箱列表、锁屏推送里不用点开邮件就能看到。
        // 与通知中心模板 "晚安计划 · 邮箱验证码 [(${code})]" 保持同一口径。
        return smtpMailService.sendOne(normalized, CODE_SUBJECT + " " + code, html, school)
            .flatMap(sentBySmtp -> {
                if (Boolean.TRUE.equals(sentBySmtp)) {
                    return Mono.just(SendOutcome.SENT);
                }
                return emitCode(normalized, code)
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(Duration.ofSeconds(10))
                    .thenReturn(SendOutcome.SENT);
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
        if (email == null || code == null) {
            return false;
        }
        var normalized = email.trim().toLowerCase();
        var entry = codes.get(normalized);
        if (entry == null || entry.expiresAt().isBefore(Instant.now())) {
            codes.remove(normalized);
            return false;
        }
        var ok = constantTimeEquals(entry.code(), code.trim());
        if (ok) {
            codes.remove(normalized);
        }
        return ok;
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
    private Mono<Void> emitCode(String email, String code) {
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
            "email", email
        );
        return notificationCenter.subscribe(subscriber, interest)
            .then(notificationReasonEmitter.emit(CODE_REASON, builder -> builder
                .author(UserIdentity.anonymousWithEmail(email))
                .subject(subject)
                .attributes(attributes)))
            .then();
    }
}
