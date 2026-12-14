package run.halo.goodnight;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * <p>只用于验证码这类「必须原样发送 HTML」的短邮件。群发邮件仍走原链路。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HaloMailService {

    private static final String SECRET_NAME = "notifier-setting-secret";
    private static final String CONFIG_KEY = "default-email-notifier.json";
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(25);

    private final ReactiveExtensionClient client;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * @return true=已由插件通过 Halo 的邮箱配置发出；false=配置不可用或投递失败，
     *         调用方可以继续回退通知中心
     */
    public Mono<Boolean> send(String to, String subject, String htmlBody) {
        return client.fetch(Secret.class, SECRET_NAME)
            .flatMap(secret -> {
                var raw = rawConfig(secret);
                if (raw == null || raw.isBlank()) {
                    return Mono.just(false);
                }
                JsonNode cfg;
                try {
                    cfg = objectMapper.readTree(raw);
                } catch (Exception e) {
                    log.warn("解析 Halo 邮件配置失败: {}", e.toString());
                    return Mono.just(false);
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
                    return Mono.just(false);
                }
                var address = isBlank(from) ? user : from;
                return Mono.fromCallable(() -> {
                        SmtpMailService.withPluginLoader(() ->
                            doSend(host, port, user, password, address, display,
                                encryption, to, subject, htmlBody));
                        return true;
                    })
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(SEND_TIMEOUT)
                    .onErrorResume(error -> {
                        log.warn("使用 Halo 邮箱配置发信失败: {}", error.toString());
                        return Mono.just(false);
                    });
            })
            .defaultIfEmpty(false);
    }

    private static String rawConfig(Secret secret) {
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

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void doSend(String host, int port, String user, String password,
                               String from, String display, String encryption,
                               String to, String subject, String htmlBody) throws Exception {
        var props = new Properties();
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.host", host);
        props.put("mail.smtp.port", String.valueOf(port));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "10000");
        props.put("mail.smtp.writetimeout", "10000");
        if ("SSL".equalsIgnoreCase(encryption)) {
            props.put("mail.smtp.ssl.enable", "true");
            props.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
            props.put("mail.smtp.socketFactory.port", String.valueOf(port));
        } else if ("TLS".equalsIgnoreCase(encryption)) {
            props.put("mail.smtp.starttls.enable", "true");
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
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to.trim()));
        message.setSubject(subject == null ? "" : subject, StandardCharsets.UTF_8.name());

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
        log.info("验证码邮件已由插件通过 Halo 邮箱配置发出（{} → {}）", from, to);
    }
}
