package run.halo.goodnight;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/**
 * 复用 Halo 系统邮件配置直接投递（不经过通知中心模板）。
 *
 * <p>Halo 把「系统 → 邮件」里填的 SMTP 配置存在 Secret
 * {@code notifier-setting-secret} 的 {@code default-email-notifier.json}。
 * 验证码邮件要保留插件自己的 HTML 模板，所以不能走通知中心渲染，
 * 改为读取这份配置后由插件自己组装 MIME 发出去：后台不用再单独配置 SMTP，
 * 换邮箱也只需改 Halo 的系统邮件设置。</p>
 *
 * <p>只用于验证码这类「必须原样发送 HTML」的短邮件。群发邮件仍走原链路。
 * 发信只带 HTML 单一版本，不附 text/plain 的 alternative：QQ / 微信内置预览
 * 常优先取纯文本 part，只显示剥掉样式的裸内容。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HaloMailService {

    static final String SECRET_NAME = "notifier-setting-secret";
    static final String CONFIG_KEY = "default-email-notifier.json";
    /** 容量清理里 Halo 系统邮箱的固定账号 id（不依赖 GN 独立 SMTP 开关）。 */
    public static final String SYSTEM_ACCOUNT_ID = "halo-system";
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(25);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ReactiveExtensionClient client;
    private final MailboxCleanupService mailboxCleanupService;

    /**
     * @return 四态结果：已发送 / 未配置 / 确认未投递（可回退）/ 结果未知（禁止换通道重发）
     */
    public Mono<MailOutcome> send(String to, String subject, String htmlBody) {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(secret -> {
                var raw = rawConfig(secret);
                if (raw == null || raw.isBlank()) {
                    return Mono.just(MailOutcome.NOT_CONFIGURED);
                }
                JsonNode cfg;
                try {
                    cfg = MAPPER.readTree(raw);
                } catch (Exception e) {
                    log.warn("解析 Halo 邮件配置失败: {}", e.toString());
                    return Mono.just(MailOutcome.NOT_CONFIGURED);
                }
                JsonNode root = cfg.path("enabled").asBoolean(true) ? cfg : cfg.path("email");
                JsonNode sender = root.path("sender");
                var host = text(sender, "host");
                var user = text(sender, "username");
                var password = text(sender, "password");
                var from = text(sender, "sender");
                var display = text(sender, "displayName");
                var encryption = text(sender, "encryption");
                var port = sender.path("port").asInt(0);
                if (isBlank(host) || isBlank(user) || isBlank(password) || port <= 0
                    || !sender.path("enable").asBoolean(true)) {
                    return Mono.just(MailOutcome.NOT_CONFIGURED);
                }
                var address = isBlank(from) ? user : from;
                var cleanupAccount = systemAccountOf(host, user, password);
                var estimateBytes = SmtpMailService.estimateMessageBytes(htmlBody);
                var large = estimateBytes >= SmtpMailService.LARGE_MAIL_ESTIMATE_BYTES;
                // 走 Halo 系统邮箱群发（如最后一晚 10MB/封 × 上百封）同样做发信前/发信中容量保护
                return mailboxCleanupService.prepareSend(cleanupAccount, estimateBytes)
                    .then(Mono.fromCallable(() -> {
                        SmtpMailService.withPluginLoader(() ->
                            doSend(host, port, user, password, address, display,
                                encryption, to, subject, htmlBody, large));
                        mailboxCleanupService.noteSent(cleanupAccount, estimateBytes);
                        return MailOutcome.SENT;
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(large ? SmtpMailService.LARGE_SEND_TIMEOUT : SEND_TIMEOUT)
                    .onErrorResume(error -> {
                        log.warn("使用 Halo 邮箱配置发信失败: {}", error.toString());
                        return Mono.just(MailOutcome.fromError(error));
                    }));
            })
            .defaultIfEmpty(MailOutcome.NOT_CONFIGURED)
            .onErrorResume(error -> "ExtensionNotFoundException".equals(error.getClass().getSimpleName())
                ? Mono.just(MailOutcome.NOT_CONFIGURED) : Mono.error(error));
    }

    /**
     * 当前 Halo「系统 → 邮件」是否配置了可用的 SMTP。
     * 用于区分「未配置，可继续回退下一通道」与「已配置但本次投递失败/超时，不应盲目换通道重发」。
     */
    public Mono<Boolean> isConfigured() {
        return client.fetch(Secret.class, SECRET_NAME)
            .map(secret -> {
                var raw = rawConfig(secret);
                if (raw == null || raw.isBlank()) return false;
                try {
                    JsonNode cfg = MAPPER.readTree(raw);
                    JsonNode root = cfg.path("enabled").asBoolean(true) ? cfg : cfg.path("email");
                    JsonNode sender = root.path("sender");
                    return !isBlank(text(sender, "host")) && !isBlank(text(sender, "username"))
                        && !isBlank(text(sender, "password")) && sender.path("port").asInt(0) > 0
                        && sender.path("enable").asBoolean(true);
                } catch (Exception e) {
                    log.warn("解析 Halo 邮件配置可用性失败: {}", e.toString());
                    return false;
                }
            })
            .defaultIfEmpty(false);
    }

    /** 从 Halo 邮件 Secret 的 JSON 解析出用于容量清理的账号（ssl=true 表示 IMAP 走 993 SSL）。 */
    static GoodnightSetting.MailAccount parseSystemAccount(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode cfg = MAPPER.readTree(raw);
            JsonNode root = cfg.path("enabled").asBoolean(true) ? cfg : cfg.path("email");
            JsonNode sender = root.path("sender");
            var host = text(sender, "host");
            var user = text(sender, "username");
            var password = text(sender, "password");
            var port = sender.path("port").asInt(0);
            if (isBlank(host) || isBlank(user) || isBlank(password) || port <= 0
                || !sender.path("enable").asBoolean(true)) {
                return null;
            }
            return systemAccountOf(host, user, password);
        } catch (Exception e) {
            return null;
        }
    }

    /** 构造仅用于 IMAP 容量检查/清理的系统邮箱账号（ssl=true 表示 IMAP 993 SSL，不影响 SMTP 加密方式）。 */
    static GoodnightSetting.MailAccount systemAccountOf(String host, String user, String password) {
        var acc = new GoodnightSetting.MailAccount();
        acc.setId(SYSTEM_ACCOUNT_ID);
        acc.setLabel("Halo 系统邮箱");
        acc.setHost(host);
        acc.setUsername(user);
        acc.setPassword(password);
        acc.setSsl(true);
        return acc;
    }

    static String rawConfig(Secret secret) {
        if (secret.getStringData() != null) {
            var value = secret.getStringData().get(CONFIG_KEY);
            if (value != null) {
                return value;
            }
        }
        if (secret.getData() != null && secret.getData().get(CONFIG_KEY) != null) {
            return new String(secret.getData().get(CONFIG_KEY), StandardCharsets.UTF_8);
        }
        return null;
    }

    private static String text(JsonNode node, String name) {
        var value = node.path(name);
        return value.isMissingNode() || value.isNull() ? "" : value.asText();
    }

    /** 日志脱敏：主题里的 6 位数字验证码替换成星号，日志不留明文码。 */
    static String maskCodes(String value) {
        return value == null ? "" : value.replaceAll("\\d{6}", "******");
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void doSend(String host, int port, String user, String password,
                               String from, String display, String encryption,
                               String to, String subject, String htmlBody, boolean large) throws Exception {
        var props = new Properties();
        props.put("mail.smtp.auth", "true");
        var addresses = SmtpMailService.validateSmtpEndpoint(host, port);
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.port", String.valueOf(port));
        props.put("mail.smtp.connectiontimeout", large ? "15000" : "10000");
        props.put("mail.smtp.timeout", large ? "60000" : "10000");
        props.put("mail.smtp.writetimeout", large ? "60000" : "10000");
        if (addresses != null) {
            var factory = new SmtpMailService.PinnedSocketFactory(addresses);
            props.put("mail.smtp.socketFactory", factory);
            props.put("mail.smtp.socketFactory.fallback", "false");
            props.put("mail.smtp.ssl.socketFactory", factory);
        }
        if ("SSL".equalsIgnoreCase(encryption)) {
            props.put("mail.smtp.ssl.enable", "true");
        } else if (!Boolean.getBoolean("nucma.mail.allowLoopbackForTests")) {
            // Halo 系统邮箱同样不允许明文降级；TLS/未声明加密均强制 STARTTLS
            props.put("mail.smtp.starttls.enable", "true");
            props.put("mail.smtp.starttls.required", "true");
        }

        var session = Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(user, password);
            }
        });
        var message = new MimeMessage(session);
        var fromName = isBlank(display) ? "全国高校自媒体联盟" : display;
        message.setFrom(new InternetAddress(from, fromName, StandardCharsets.UTF_8.name()));
        // 严格按单个地址解析：被污染的收件人字段不能扩成多收件人
        if (to == null || to.trim().isEmpty() || to.indexOf(',') >= 0 || to.indexOf(';') >= 0
            || to.indexOf(' ') >= 0 || to.indexOf('\n') >= 0 || to.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("收件地址不是有效的单个邮箱");
        }
        var recipient = new InternetAddress(to.trim());
        recipient.validate();
        message.setRecipient(Message.RecipientType.TO, recipient);
        // 主题先净化装饰符号：✦ 等非 GBK 符号在部分手机状态栏会乱码（详见 MailSubject）。
        // 这里同时是最后一道非空保护：调用方已净化兜底时结果不变，若净化后为空则回退默认主题，
        // 保证不会发出空主题邮件。
        message.setSubject(MailSubject.sanitizeOrDefault(subject), StandardCharsets.UTF_8.name());

        /* 只发 HTML 单一版本：不附 text/plain 的 alternative，避免 QQ / 微信
           内置预览优先取纯文本 part，只显示剥掉样式的裸内容。 */
        message.setContent(htmlBody == null ? "" : htmlBody, "text/html;charset=UTF-8");
        message.saveChanges();

        try {
            Transport.send(message);
        } catch (Exception e) {
            // 已进入投递阶段：无论异常文案是否含 auth，一律按「结果未知」处理，避免换通道重发
            throw new MailOutcome.DeliveryPhaseException(e);
        }
        // 这个方法被验证码、群发、测试发信、报名回执共用，日志不能写死「验证码邮件」；
        // 带上主题即可准确区分是哪种邮件。
        log.info("邮件已由插件通过 Halo 邮箱配置发出（{} → {}，主题：{}）", from, to,
            maskCodes(subject));
    }
}
