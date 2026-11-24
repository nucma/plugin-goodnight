package run.halo.goodnight;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/**
 * 批量发信：给报名者群发晚安邮件。
 *
 * <p>发信链路：优先独立 SMTP（每个校墙用自己的发信邮箱，正文按 HTML 发送），未配置时回退
 * Halo 通知中心。逐封发送并统计成功/失败，单封失败不影响其余。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightMailService {

    /** ReasonType，与 extensions/notification.yaml 声明一致（回退链路用）。 */
    public static final String MAIL_REASON = "goodnight-mail";
    static final String RECEIPT_EMAIL_ATTR = "receiptEmail";
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(15);
    static final String DEFAULT_SUBJECT = "今晚，也祝你晚安 · 全国高校自媒体联盟";

    private static final Pattern EMAIL_PATTERN =
        Pattern.compile("^[^@\\s,;]+@[^@\\s,;]+\\.[^@\\s,;]{2,}$");

    // 不用 String.formatted：正文是运营填写的 HTML，里面的 % 会被当成格式符解析
    // （CSS 渐变 0%,#xxx 曾直接抛 FormatFlagsConversionMismatchException）。
    // 用单次扫描的占位符替换，顺带避免正文里出现占位符时被二次替换。
    private static final Pattern MAIL_TOKEN = Pattern.compile("\\{\\{(TITLE|BODY)\\}\\}");
    private static final String MAIL_TEMPLATE = """
        <div style="max-width:640px;margin:0 auto;padding:8px;background:linear-gradient(180deg,#2b2a5e 0%,#6b4a7a 55%,#c8786a 100%);border-radius:14px;">
          <div style="background:rgba(255,255,255,.97);border-radius:10px;padding:32px 28px;">
            <div style="font-size:12px;letter-spacing:2px;color:#a99bbd;">NUCMA · 晚安计划</div>
            <h2 style="margin:14px 0 18px;font-size:21px;color:#4a3a6a;">{{TITLE}}</h2>
            <div style="margin:0;padding-top:16px;border-top:1px solid #eee;font-size:15px;line-height:1.9;color:#3b3450;">{{BODY}}</div>
            <div style="margin-top:24px;font-size:13px;color:#9a8fae;text-align:right;">—— 全国高校自媒体联盟</div>
          </div>
        </div>
        """;

    private final NotificationCenter notificationCenter;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final SmtpMailService smtpMailService;

    /**
     * 批量发信结果。
     *
     * @param outcomes 邮箱（小写）→ 是否投递成功。供执行器逐人回写状态，
     *                 避免把发送失败者误标为已发信。整批异常时为空 Map。
     */
    public record SendResult(int sent, int failed, Map<String, Boolean> outcomes) {
        public SendResult(int sent, int failed) {
            this(sent, failed, Map.of());
        }
    }

    /**
     * 给一批报名者发信。subject/body 为本次邮件内容（body 支持 HTML）。
     * 返回成功/失败计数；整批失败也返回结果对象，不抛异常。
     */
    public Mono<SendResult> sendBatch(List<Signup> signups, String subject, String body) {
        // 按邮箱去重，并记住该邮箱对应的学校（用于匹配发信账号）
        Map<String, String> emailToSchool = new LinkedHashMap<>();
        for (var s : signups) {
            if (s.getSpec() == null || !isEmail(s.getSpec().getEmail())) {
                continue;
            }
            var email = s.getSpec().getEmail().trim().toLowerCase();
            emailToSchool.putIfAbsent(email, s.getSpec().getSchool());
        }
        if (emailToSchool.isEmpty()) {
            return Mono.just(new SendResult(0, 0));
        }
        var bodyText = body == null ? "" : body;
        var title = subject == null || subject.isBlank() ? DEFAULT_SUBJECT : subject;
        var html = wrapHtml(title, bodyText);

        return Flux.fromIterable(emailToSchool.entrySet())
            .concatMap(entry -> {
                var email = entry.getKey();
                var school = entry.getValue();
                return smtpMailService.sendOne(email, title, html, school)
                    .flatMap(sentBySmtp -> {
                        if (Boolean.TRUE.equals(sentBySmtp)) {
                            return Mono.just(true);
                        }
                        // 回退：Halo 通知中心（模板按 mailSubject / mailBody 渲染）
                        return emitOne(email, title, bodyText)
                            .thenReturn(true)
                            .onErrorResume(error -> {
                                log.warn("晚安邮件派发失败（{}）: {}", email, error.toString());
                                return Mono.just(false);
                            });
                    })
                    .onErrorResume(error -> {
                        log.warn("晚安邮件派发失败（{}）: {}", email, error.toString());
                        return Mono.just(false);
                    })
                    // 带上邮箱，供上层逐人回写状态；false 表示该邮箱投递失败。
                    .map(ok -> Map.entry(email, Boolean.TRUE.equals(ok)));
            })
            .collectMap(Map.Entry::getKey, Map.Entry::getValue)
            .map(outcomes -> {
                int sent = 0;
                int failed = 0;
                for (var ok : outcomes.values()) {
                    if (Boolean.TRUE.equals(ok)) {
                        sent++;
                    } else {
                        failed++;
                    }
                }
                return new SendResult(sent, failed, outcomes);
            })
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(Duration.ofMinutes(10))
            // 整批异常：各邮箱都按失败回写，执行器可据此保留 FAILED 状态供补发。
            .onErrorReturn(new SendResult(0, emailToSchool.size(),
                emailToSchool.keySet().stream()
                    .collect(java.util.stream.Collectors.toMap(email -> email, email -> false))));
    }

    /** 把后台填写的正文包装成完整 HTML 邮件；正文本身即为 HTML，原样保留。 */
    static String wrapHtml(String title, String body) {
        var out = new StringBuilder(MAIL_TEMPLATE.length() + (body == null ? 0 : body.length()));
        var matcher = MAIL_TOKEN.matcher(MAIL_TEMPLATE);
        while (matcher.find()) {
            var replacement = "TITLE".equals(matcher.group(1))
                ? escapeHtml(title)
                : (body == null ? "" : body);
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;");
    }

    /** 回退链路：Halo 通知中心。 */
    private Mono<Void> emitOne(String email, String title, String body) {
        var interest = new Subscription.InterestReason();
        interest.setReasonType(MAIL_REASON);
        interest.setExpression("props.%s == '%s'".formatted(
            RECEIPT_EMAIL_ATTR, email.replace("'", "''")));
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());

        var subject = Reason.Subject.builder()
            .apiVersion("goodnight.plugin.halo.run/v1alpha1")
            .kind("Signup")
            .name("goodnight-mail-" + email)
            .title(title)
            .build();
        Map<String, Object> attributes = new java.util.HashMap<>();
        attributes.put(RECEIPT_EMAIL_ATTR, email);
        attributes.put("email", email);
        attributes.put("mailSubject", title);
        attributes.put("mailBody", body);

        return notificationCenter.subscribe(subscriber, interest)
            .then(notificationReasonEmitter.emit(MAIL_REASON, builder -> builder
                .author(UserIdentity.anonymousWithEmail(email))
                .subject(subject)
                .attributes(attributes)))
            .then();
    }

    /** 发测试邮件：优先独立 SMTP。 */
    public Mono<Boolean> sendTest(String email, String school) {
        if (!isEmail(email)) {
            return Mono.just(false);
        }
        var to = email.trim().toLowerCase();
        return smtpMailService.sendOne(to, "晚安计划 · 测试邮件",
            wrapHtml("测试邮件", "<p>这是一封测试邮件，收到即表示发信配置正常。</p>"), school)
            .flatMap(sentBySmtp -> {
                if (Boolean.TRUE.equals(sentBySmtp)) {
                    return Mono.just(true);
                }
                return emitOne(to, "晚安计划 · 测试邮件", "这是一封来自「晚安计划」插件的测试邮件，收到即表示邮件配置正常。")
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(SEND_TIMEOUT)
                    .thenReturn(true)
                    .onErrorResume(error -> {
                        log.warn("晚安测试邮件派发失败: {}", error.toString());
                        return Mono.just(false);
                    });
            })
            .onErrorResume(error -> {
                log.warn("晚安测试邮件派发失败: {}", error.toString());
                return Mono.just(false);
            });
    }

    private static boolean isEmail(String value) {
        return value != null && EMAIL_PATTERN.matcher(value.trim()).matches();
    }
}
