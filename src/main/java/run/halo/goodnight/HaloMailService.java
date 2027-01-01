package run.halo.goodnight;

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

/**
 * 插件自有备用 SMTP 通道（HALO-019）。
 *
 * <p>不再直读 Halo 系统 Secret {@code notifier-setting-secret}：备用通道凭据由站长在插件设置里
 * 显式勾选「备用发信通道」的账号提供，经 {@link GoodnightSettingStore} 存入插件自己的 Secret
 * 保险库；未配置时明确返回 {@link MailOutcome#NOT_CONFIGURED}，不静默借用系统凭据发信。</p>
 *
 * <p>与 {@link SmtpMailService} 一样，只发 HTML 单一版本，不附 text/plain 的 alternative，
 * 并固定已校验 IP、强制 STARTTLS（非 SSL）以防 SSRF 与降级。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HaloMailService {

    /** 备用账号在邮箱容量清理里的固定账号 id。 */
    public static final String SYSTEM_ACCOUNT_ID = "plugin-fallback";
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(25);

    private final GoodnightSettingStore settingStore;
    private final MailboxCleanupService mailboxCleanupService;

    /** 从插件自身设置中取明确标记为备用通道的完整账号；未配置返回 null。 */
    public static GoodnightSetting.MailAccount fallbackAccount(GoodnightSetting.BasicConfig cfg) {
        if (cfg == null || cfg.getMailAccounts() == null) {
            return null;
        }
        for (var acc : cfg.getMailAccounts()) {
            if (acc == null || !acc.isEnabled() || !acc.isFallback()) {
                continue;
            }
            if (isBlank(acc.getHost()) || isBlank(acc.getUsername())
                || isBlank(acc.getPassword()) || acc.getPort() <= 0) {
                continue;
            }
            return systemAccountOf(acc.getHost(), acc.getPort(), acc.getUsername(),
                acc.getPassword(), acc.isSsl());
        }
        return null;
    }

    /**
     * @return 四态结果：已发送 / 未配置 / 确认未投递（可回退）/ 结果未知（禁止换通道重发）
     */
    public Mono<MailOutcome> send(String to, String subject, String htmlBody) {
        return settingStore.get().flatMap(cfg -> {
            SmtpMailService.configureAllowedSmtpHosts(cfg.getAllowedSmtpHosts());
            var account = fallbackAccount(cfg);
            if (account == null) {
                return Mono.just(MailOutcome.NOT_CONFIGURED);
            }
            var host = account.getHost();
            var port = account.getPort();
            var user = account.getUsername();
            var password = account.getPassword();
            var address = user;
            var display = "全国高校自媒体联盟";
            var encryption = account.isSsl() ? "SSL" : "STARTTLS";
            var estimateBytes = SmtpMailService.estimateMessageBytes(htmlBody);
            var large = estimateBytes >= SmtpMailService.LARGE_MAIL_ESTIMATE_BYTES;
            return mailboxCleanupService.prepareSend(account, estimateBytes)
                .then(Mono.fromCallable(() -> {
                    SmtpMailService.withPluginLoader(() ->
                        doSend(host, port, user, password, address, display,
                            encryption, to, subject, htmlBody, large));
                    mailboxCleanupService.noteSent(account, estimateBytes);
                    return MailOutcome.SENT;
                })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(large ? SmtpMailService.LARGE_SEND_TIMEOUT : SEND_TIMEOUT)
                    .onErrorResume(error -> {
                        log.warn("备用邮箱发信失败: {}", error.toString());
                        return Mono.just(MailOutcome.fromError(error));
                    }));
        });
    }

    /** 当前插件是否配置了可用的备用邮箱账号。 */
    public Mono<Boolean> isConfigured() {
        return settingStore.get()
            .map(cfg -> fallbackAccount(cfg) != null)
            .defaultIfEmpty(false);
    }

    /** 构造仅用于 IMAP 容量检查/清理的备用邮箱账号（ssl=true 表示 IMAP 993 SSL）。 */
    static GoodnightSetting.MailAccount systemAccountOf(String host, String user, String password) {
        return systemAccountOf(host, 465, user, password, true);
    }

    static GoodnightSetting.MailAccount systemAccountOf(String host, int port, String user,
                                                       String password, boolean ssl) {
        var acc = new GoodnightSetting.MailAccount();
        acc.setId(SYSTEM_ACCOUNT_ID);
        acc.setLabel("插件备用发信邮箱");
        acc.setHost(host);
        acc.setPort(port);
        acc.setUsername(user);
        acc.setPassword(password);
        acc.setSsl(ssl);
        return acc;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 日志脱敏：主题里的 6 位数字验证码替换成星号，日志不留明文码。 */
    static String maskCodes(String value) {
        return value == null ? "" : value.replaceAll("\\d{6}", "******");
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
            // 备用邮箱同样不允许明文降级；TLS/未声明加密均强制 STARTTLS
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
        message.setSubject(MailSubject.sanitizeOrDefault(subject), StandardCharsets.UTF_8.name());
        message.setContent(htmlBody == null ? "" : htmlBody, "text/html;charset=UTF-8");
        message.saveChanges();

        try {
            Transport.send(message);
        } catch (Exception e) {
            // SMTP AUTH 失败发生在 MAIL FROM/DATA 之前，确定未投递，允许换通道（HALO-239）
            if (MailOutcome.isAuthenticationFailure(e)) {
                throw e;
            }
            // 已进入投递阶段：无论异常文案是否含 auth，一律按「结果未知」处理，避免换通道重发
            throw new MailOutcome.DeliveryPhaseException(e);
        }
        log.info("插件备用邮箱发信成功（{} → {}，主题：{}）", from, to, maskCodes(subject));
    }
}
