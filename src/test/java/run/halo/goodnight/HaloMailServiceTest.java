package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/** HaloMailService 投递链路测试：内嵌最小 SMTP 服务，验证 prepareSend / noteSent 钩子与真实 SMTP 收发。 */
class HaloMailServiceTest {

    /** 极简 SMTP 服务：支持 EHLO/HELO/AUTH/MAIL/RCPT/DATA/QUIT，每次连接记录一封邮件的 DATA 内容。 */
    private static final class MiniSmtpServer implements AutoCloseable {
        private final ServerSocket server;
        private final List<String> messages = new CopyOnWriteArrayList<>();
        private final List<String> rcptTo = new CopyOnWriteArrayList<>();
        private volatile boolean running = true;

        MiniSmtpServer() throws IOException {
            server = new ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"));
            Thread t = new Thread(this::loop, "mini-smtp-test");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void loop() {
            while (running) {
                try {
                    Socket socket = server.accept();
                    Thread worker = new Thread(() -> handle(socket), "mini-smtp-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    if (!running) return;
                }
            }
        }

        private void handle(Socket socket) {
            try (socket) {
                socket.setSoTimeout(10000);
                OutputStream out = socket.getOutputStream();
                BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                write(out, "220 mini ESMTP ready\r\n");
                StringBuilder data = new StringBuilder();
                boolean inData = false;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (inData) {
                        if (line.equals(".")) {
                            inData = false;
                            messages.add(data.toString());
                            data.setLength(0);
                            write(out, "250 2.0.0 Ok: queued\r\n");
                        } else {
                            data.append(line).append("\n");
                        }
                        continue;
                    }
                    String upper = line.toUpperCase(java.util.Locale.ROOT);
                    if (upper.startsWith("EHLO") || upper.startsWith("HELO")) {
                        write(out, "250-mini\r\n250 AUTH LOGIN PLAIN\r\n");
                    } else if (upper.startsWith("AUTH PLAIN")) {
                        write(out, "235 2.7.0 Authentication successful\r\n");
                    } else if (upper.startsWith("AUTH LOGIN")) {
                        write(out, "334 VXNlcm5hbWU6\r\n");
                        reader.readLine();
                        write(out, "334 UGFzc3dvcmQ6\r\n");
                        reader.readLine();
                        write(out, "235 2.7.0 Authentication successful\r\n");
                    } else if (upper.startsWith("MAIL FROM:")) {
                        write(out, "250 2.1.0 Ok\r\n");
                    } else if (upper.startsWith("RCPT TO:")) {
                        rcptTo.add(line);
                        write(out, "250 2.1.1 Ok\r\n");
                    } else if (upper.startsWith("DATA")) {
                        inData = true;
                        write(out, "354 End data with <CR><LF>.<CR><LF>\r\n");
                    } else if (upper.startsWith("QUIT")) {
                        write(out, "221 2.0.0 Bye\r\n");
                        return;
                    } else if (upper.startsWith("NOOP") || upper.startsWith("RSET")) {
                        write(out, "250 2.0.0 Ok\r\n");
                    } else {
                        write(out, "250 OK\r\n");
                    }
                }
            } catch (Exception ignored) {
                // 客户端断开即结束该连接
            }
        }

        private static void write(OutputStream out, String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            server.close();
        }
    }

    private static ReactiveExtensionClient clientWithSecret(int port) {
        var json = "{\"enabled\":true,\"sender\":{\"enable\":true,\"host\":\"127.0.0.1\","
            + "\"port\":" + port + ",\"username\":\"bot@example.com\",\"password\":\"authcode\","
            + "\"sender\":\"bot@example.com\",\"displayName\":\"晚安计划\",\"encryption\":\"\"}}";
        var secret = new Secret();
        secret.setStringData(Map.of(HaloMailService.CONFIG_KEY, json));
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(eq(Secret.class), eq(HaloMailService.SECRET_NAME)))
            .thenReturn(Mono.just(secret));
        return client;
    }

    @Test
    void haloSendDeliversAndTriggersPrepareAndNoteSent() throws Exception {
        try (var smtp = new MiniSmtpServer()) {
            var cleanup = mock(MailboxCleanupService.class);
            when(cleanup.prepareSend(any(), anyLong())).thenReturn(Mono.empty());

            var service = new HaloMailService(clientWithSecret(smtp.port()), cleanup);
            MailOutcome ok = service.send("student@qq.com", "晚安测试 ✦ 今晚好梦", "<p>晚安</p>")
                .block(Duration.ofSeconds(20));

            assertThat(ok).isEqualTo(MailOutcome.SENT);
            // 等待异步连接收尾（DATA 已落盘后才返回 true，这里只做断言）
            assertThat(smtp.rcptTo).anyMatch(s -> s.contains("student@qq.com"));
            assertThat(smtp.messages).hasSize(1);
            assertThat(smtp.messages.get(0)).contains("<p>");

            long expected = SmtpMailService.estimateMessageBytes("<p>晚安</p>");
            verify(cleanup, times(1)).prepareSend(argThat(a ->
                HaloMailService.SYSTEM_ACCOUNT_ID.equals(a.getId())), eq(expected));
            verify(cleanup, times(1)).noteSent(any(), eq(expected));
        }
    }

    @Test
    void haloLargeMailStillDeliversAndReportsLargeEstimate() throws Exception {
        try (var smtp = new MiniSmtpServer()) {
            var cleanup = mock(MailboxCleanupService.class);
            when(cleanup.prepareSend(any(), anyLong())).thenReturn(Mono.empty());

            // 60 万汉字约 1.8MB UTF-8，估算值 1.8M × 1.4 ≈ 2.5MB > 2MB 大邮件阈值
            String html = "<div>" + "好".repeat(600_000) + "</div>";
            long expected = SmtpMailService.estimateMessageBytes(html);
            assertThat(expected).isGreaterThan(SmtpMailService.LARGE_MAIL_ESTIMATE_BYTES);

            var service = new HaloMailService(clientWithSecret(smtp.port()), cleanup);
            MailOutcome ok = service.send("student2@qq.com", "最后一晚", html)
                .block(Duration.ofSeconds(60));

            assertThat(ok).isEqualTo(MailOutcome.SENT);
            assertThat(smtp.rcptTo).anyMatch(s -> s.contains("student2@qq.com"));
            verify(cleanup, times(1)).prepareSend(any(), eq(expected));
            verify(cleanup, times(1)).noteSent(any(), eq(expected));
        }
    }

    @Test
    void haloSendReturnsFalseWhenConfigMissing() {
        var client = mock(ReactiveExtensionClient.class);
        when(client.fetch(eq(Secret.class), eq(HaloMailService.SECRET_NAME)))
            .thenReturn(Mono.empty());
        var cleanup = mock(MailboxCleanupService.class);
        var service = new HaloMailService(client, cleanup);

        assertThat(service.send("a@b.com", "t", "<p>x</p>").block())
            .isEqualTo(MailOutcome.NOT_CONFIGURED);
    }
}
