package run.halo.goodnight;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 独立 SMTP 发信（不依赖 Halo 通知中心/邮件插件）。
 *
 * <p>支持配置多个发信邮箱（典型场景：每个校墙用各自的 QQ 邮箱）。发信时按报名的学校
 * 匹配对应账号，匹配不到用默认账号或第一个启用账号。邮件正文直接作为 HTML 发送，
 * 同时附带纯文本兜底。</p>
 *
 * <p>当未启用独立 SMTP 或没有可用账号时，{@link #isAvailable()} 返回 false，
 * 调用方回退到 Halo 通知中心，保证链路可用。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SmtpMailService {

    static final Duration SEND_TIMEOUT = Duration.ofSeconds(25);

    private final GoodnightSetting setting;

    /** 当前是否配置了可用的独立 SMTP 账号。 */
    public Mono<Boolean> isAvailable() {
        return setting.get().map(cfg -> cfg.isSmtpEnabled() && !usableAccounts(cfg.getMailAccounts()).isEmpty());
    }

    /**
     * 用独立 SMTP 发送一封邮件。
     *
     * @param to       收件邮箱
     * @param subject  主题
     * @param htmlBody HTML 正文（原样发送）
     * @param school   报名学校全称，用于匹配发信账号；可为空
     * @return true=已通过 SMTP 发出；false=未配置 SMTP，调用方应回退通知中心
     */
    public Mono<Boolean> sendOne(String to, String subject, String htmlBody, String school) {
        return setting.get().flatMap(cfg -> {
            var accounts = usableAccounts(cfg.getMailAccounts());
            if (!cfg.isSmtpEnabled() || accounts.isEmpty()) {
                return Mono.just(false);
            }
            var account = pickAccount(cfg, accounts, school);
            return Mono.fromCallable(() -> {
                doSend(account, to, subject, htmlBody);
                return true;
            })
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(SEND_TIMEOUT)
                .onErrorResume(error -> {
                    log.warn("独立 SMTP 发信失败（账号 {} → {}）: {}",
                        account.getLabel(), to, error.toString());
                    return Mono.just(false);
                });
        });
    }

    /** 过滤出配置完整且启用的账号。 */
    private List<GoodnightSetting.MailAccount> usableAccounts(List<GoodnightSetting.MailAccount> accounts) {
        if (accounts == null) {
            return List.of();
        }
        return accounts.stream()
            .filter(a -> a != null && a.isEnabled())
            .filter(a -> notBlank(a.getHost()) && notBlank(a.getUsername())
                && notBlank(a.getPassword()) && a.getPort() > 0)
            .toList();
    }

    /** 选账号：学校精确匹配 → 指定默认账号 → 通用账号 → 第一个。 */
    private GoodnightSetting.MailAccount pickAccount(GoodnightSetting.BasicConfig cfg,
                                                      List<GoodnightSetting.MailAccount> accounts,
                                                      String school) {
        if (notBlank(school)) {
            for (var a : accounts) {
                if (a.getSchools() != null && a.getSchools().stream()
                    .anyMatch(s -> s != null && s.trim().equals(school.trim()))) {
                    return a;
                }
            }
        }
        var defaultId = cfg.getDefaultMailAccountId();
        if (notBlank(defaultId)) {
            for (var a : accounts) {
                if (defaultId.equals(a.getId())) {
                    return a;
                }
            }
        }
        for (var a : accounts) {
            if (a.getSchools() == null || a.getSchools().isEmpty()) {
                return a;
            }
        }
        return accounts.get(0);
    }

    /** 真正投递（阻塞调用，由调用方放到 boundedElastic）。 */
    private void doSend(GoodnightSetting.MailAccount account, String to,
                        String subject, String htmlBody) throws Exception {
        // jakarta.mail 用线程上下文类加载器找 META-INF/services 里的 StreamProvider /
        // Activation provider。Halo 插件线程 TCCL 指向主程序加载器，看不到插件 jar 内的
        // provider 文件，会抛 "Cannot load interface jakarta.mail.util.StreamProvider"。
        // 只在投递期间切到插件自己的加载器，结束后无条件还原。
        withPluginLoader(() -> doSendWithPluginLoader(account, to, subject, htmlBody));
    }

    /** 在插件类加载器下执行，结束后无条件还原 TCCL。 */
    static void withPluginLoader(ThrowingTask task) throws Exception {
        var thread = Thread.currentThread();
        var oldLoader = thread.getContextClassLoader();
        thread.setContextClassLoader(SmtpMailService.class.getClassLoader());
        try {
            task.run();
        } finally {
            thread.setContextClassLoader(oldLoader);
        }
    }

    @FunctionalInterface
    interface ThrowingTask {
        void run() throws Exception;
    }

    private void doSendWithPluginLoader(GoodnightSetting.MailAccount account, String to,
                                        String subject, String htmlBody) throws Exception {
        var props = new Properties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.host", account.getHost().trim());
        props.put("mail.smtp.port", String.valueOf(account.getPort()));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        if (account.isSsl()) {
            props.put("mail.smtp.ssl.enable", "true");
            props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
            props.put("mail.smtp.socketFactory.port", String.valueOf(account.getPort()));
        } else if (account.getPort() == 587) {
            props.put("mail.smtp.starttls.enable", "true");
        }
        // QQ 邮箱要求 HELO 与账号域名一致时可开启；一般无需，留默认。

        var username = account.getUsername().trim();
        var session = Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(username, account.getPassword().trim());
            }
        });

        var message = new MimeMessage(session);
        var fromName = notBlank(account.getFromName()) ? account.getFromName() : "全国高校自媒体联盟";
        message.setFrom(new InternetAddress(username, fromName, StandardCharsets.UTF_8.name()));
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to.trim()));
        message.setSubject(subject == null ? "" : subject, StandardCharsets.UTF_8.name());

        // 纯文本兜底：把 HTML 标签剥掉，避免不支持 HTML 的客户端看到一堆尖括号
        var plain = htmlBody == null ? "" : htmlBody.replaceAll("<br\\s*/?>", "\n")
            .replaceAll("</p>", "\n").replaceAll("<[^>]+>", "").trim();
        var plainPart = new MimeBodyPart();
        plainPart.setText(plain.isEmpty() ? "（请使用支持 HTML 的邮件客户端查看）" : plain,
            StandardCharsets.UTF_8.name());
        var htmlPart = new MimeBodyPart();
        htmlPart.setContent(htmlBody == null ? "" : htmlBody, "text/html;charset=UTF-8");
        var multipart = new MimeMultipart("alternative");
        multipart.addBodyPart(plainPart);
        multipart.addBodyPart(htmlPart);
        message.setContent(multipart);
        message.saveChanges();

        Transport.send(message);
        log.info("独立 SMTP 发信成功（{} → {}）", account.getLabel(), to);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 供后台测试账号连通性用：发送一封简单测试邮件。 */
    public Mono<Boolean> sendTest(String to, String school) {
        var html = "<div style='font-family:sans-serif;padding:24px;'>"
            + "<h2 style='color:#d13e43;'>晚安计划 · 发信测试</h2>"
            + "<p>收到这封邮件，说明当前发信邮箱配置正确。</p></div>";
        return sendOne(to, "晚安计划 · 发信测试", html, school);
    }
}
