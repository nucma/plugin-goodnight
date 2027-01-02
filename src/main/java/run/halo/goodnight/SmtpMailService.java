package run.halo.goodnight;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.SocketFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 独立 SMTP 发信（不依赖 Halo 通知中心/邮件插件）。
 *
 * <p>支持配置多个发信邮箱（典型场景：每个校墙用各自的 QQ 邮箱）。发信时按报名的学校
 * 匹配对应账号，匹配不到用默认账号或第一个启用账号。邮件只发 HTML 单一版本，
 * 不附 text/plain 的 alternative，避免客户端优先取纯文本而丢掉样式。</p>
 *
 * <p>当未启用独立 SMTP 或没有可用账号时，{@link #isAvailable()} 返回 false，
 * 调用方回退到 Halo 通知中心，保证链路可用。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SmtpMailService {

    static final Duration SEND_TIMEOUT = Duration.ofSeconds(25);
    /** 大邮件（如第五晚约 10MB/封）：服务器接收与入库耗时明显更长，整体超时放宽到 150 秒。 */
    static final Duration LARGE_SEND_TIMEOUT = Duration.ofSeconds(150);
    /** 估算超过 2MB 视为大邮件，放宽 socket 超时（默认 10s 读/写对 10MB 邮件容易误判超时）。 */
    static final long LARGE_MAIL_ESTIMATE_BYTES = 2L * 1024 * 1024;

    private final GoodnightSetting setting;
    private final MailboxCleanupService mailboxCleanupService;

    /** 单封投递结果：success=是否成功，error=失败原因（成功为空串）。 */
    public record DeliveryResult(boolean success, String error) {}

    /** 当前是否配置了可用的独立 SMTP 账号。 */
    public Mono<Boolean> isAvailable() {
        return setting.get().map(cfg -> {
            configureAllowedSmtpHosts(cfg.getAllowedSmtpHosts());
            return cfg.isSmtpEnabled() && !usableAccounts(cfg.getMailAccounts()).isEmpty();
        });
    }

    /**
     * 用独立 SMTP 发送一封邮件。
     *
     * @param to       收件邮箱
     * @param subject  主题
     * @param htmlBody HTML 正文（原样发送）
     * @param school   报名学校全称，用于匹配发信账号；可为空
     * @return 四态结果：已发送 / 未配置 / 确认未投递（可回退）/ 结果未知（禁止换通道重发）
     */
    public Mono<MailOutcome> sendOne(String to, String subject, String htmlBody, String school) {
        return setting.get().flatMap(cfg -> {
            configureAllowedSmtpHosts(cfg.getAllowedSmtpHosts());
            var accounts = usableAccounts(cfg.getMailAccounts());
            if (!cfg.isSmtpEnabled() || accounts.isEmpty()) {
                return Mono.just(MailOutcome.NOT_CONFIGURED);
            }
            var account = pickAccount(cfg, accounts, school);
            var estimateBytes = estimateMessageBytes(htmlBody);
            var large = estimateBytes >= LARGE_MAIL_ESTIMATE_BYTES;
            // 配合晚安计划群发：大邮件（约 10MB/封 × 上百份）会写满发件邮箱，发信前/发信中按占用提前彻底清理已发送。
            return mailboxCleanupService.prepareSend(account, estimateBytes)
                .then(Mono.fromCallable(() -> {
                    doSend(account, to, subject, htmlBody, large);
                    mailboxCleanupService.noteSent(account, estimateBytes);
                    return MailOutcome.SENT;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(large ? LARGE_SEND_TIMEOUT : SEND_TIMEOUT)
                .onErrorResume(error -> {
                    log.warn("独立 SMTP 发信失败（账号 {} → {}）: {}",
                        account.getLabel(), to, error.toString());
                    return Mono.just(MailOutcome.fromError(error));
                }));
        });
    }

    /** 过滤出配置完整且启用的账号。包内共用：邮箱容量清理等也只看这些账号。 */
    static List<GoodnightSetting.MailAccount> usableAccounts(List<GoodnightSetting.MailAccount> accounts) {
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
                        String subject, String htmlBody, boolean large) throws Exception {
        // jakarta.mail 用线程上下文类加载器找 META-INF/services 里的 StreamProvider /
        // Activation provider。Halo 插件线程 TCCL 指向主程序加载器，看不到插件 jar 内的
        // provider 文件，会抛 "Cannot load interface jakarta.mail.util.StreamProvider"。
        // 只在投递期间切到插件自己的加载器，结束后无条件还原。
        withPluginLoader(() -> doSendWithPluginLoader(account, to, subject, htmlBody, large));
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
                                        String subject, String htmlBody, boolean large) throws Exception {
        var props = new Properties();
        String smtpHost = account.getHost() == null ? "" : account.getHost().trim();
        int smtpPort = account.getPort();
        var addresses = validateSmtpEndpoint(smtpHost, smtpPort);
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.host", smtpHost);
        props.put("mail.smtp.port", String.valueOf(smtpPort));
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", large ? "60000" : "10000");
        props.put("mail.smtp.writetimeout", large ? "60000" : "10000");
        if (addresses != null) {
            // 把已通过内网校验的 IP 固定到连接层，杜绝校验后再解析的 DNS rebinding 窗口；
            // TLS 仍使用原始 hostname 做 SNI 与证书校验（Angus Mail 在 pinned socket 上包装 SSL）。
            var factory = new PinnedSocketFactory(addresses);
            props.put("mail.smtp.socketFactory", factory);
            props.put("mail.smtp.socketFactory.fallback", "false");
            props.put("mail.smtp.ssl.socketFactory", factory);
        }
        if (account.isSsl()) {
            props.put("mail.smtp.ssl.enable", "true");
            props.put("mail.smtp.ssl.checkserveridentity", "true");
        } else if (!Boolean.getBoolean("nucma.mail.allowLoopbackForTests")) {
            // 非 SSL 明文连接一律强制 STARTTLS 升级，防止被降级为明文
            props.put("mail.smtp.starttls.enable", "true");
            props.put("mail.smtp.starttls.required", "true");
            props.put("mail.smtp.ssl.checkserveridentity", "true");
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

        // 只发 HTML 单一版本：不再附 text/plain 的 alternative。
        // 部分客户端（QQ / 微信内置预览）会优先取纯文本 part，导致用户只看到剥掉样式的裸内容；
        // 去掉 alternative 后，收件端只能渲染 HTML，样式得以保留。
        message.setContent(htmlBody == null ? "" : htmlBody, "text/html;charset=UTF-8");
        message.saveChanges();

        try {
            Transport.send(message);
        } catch (Exception e) {
            // SMTP AUTH 失败发生在 MAIL FROM/DATA 之前，确定未投递，允许换通道（HALO-239）
            if (MailOutcome.isAuthenticationFailure(e)) {
                throw e;
            }
            // 其余进入投递阶段的异常一律按「结果未知」处理，不依赖异常文案判断阶段
            throw new MailOutcome.DeliveryPhaseException(e);
        }
        log.info("独立 SMTP 发信成功（{} → {}）", account.getLabel(), to);
    }

    /** 估算邮件在发件箱里占用的空间：UTF-8 字节 × 1.4（传输编码 + 头部开销）+ 8KB。 */
    static long estimateMessageBytes(String htmlBody) {
        if (htmlBody == null || htmlBody.isEmpty()) {
            return 0;
        }
        long raw = htmlBody.getBytes(StandardCharsets.UTF_8).length;
        return (long) (raw * 1.4d) + 8192;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 供后台测试账号连通性用：发送一封简单测试邮件。 */
    public Mono<MailOutcome> sendTest(String to, String school) {
        var html = "<div style='font-family:sans-serif;padding:24px;'>"
            + "<h2 style='color:#d13e43;'>晚安计划 · 发信测试</h2>"
            + "<p>收到这封邮件，说明当前发信邮箱配置正确。</p></div>";
        return sendOne(to, "晚安计划 · 发信测试", html, school);
    }
    /** DNS 解析超时：慢 DNS 不无限拖住发信线程，也不阻塞 WebFlux 事件循环。 */
    static final Duration SMTP_DNS_TIMEOUT = Duration.ofSeconds(3);

    /** 专用有界 DNS 解析池：超时可取消 Future，慢解析不会在 ForkJoin common pool 累积（HALO-212）。 */
    private static final ExecutorService SMTP_DNS_EXECUTOR = Executors.newFixedThreadPool(4, runnable -> {
        var thread = new Thread(runnable, "gn-smtp-dns-resolver");
        thread.setDaemon(true);
        return thread;
    });

    /** 设置页维护的白名单（不可变快照，杜绝静态全局镜像并发竞态，HALO-034）。 */
    private static volatile java.util.List<String> configuredAllowedSmtpHosts = java.util.List.of();

    /** 由设置读取路径调用，把设置页 white list 同步到端点校验。 */
    static void configureAllowedSmtpHosts(String hosts) {
        configuredAllowedSmtpHosts = parseAllowlist(hosts);
    }

    private static java.util.List<String> parseAllowlist(String raw) {
        if (raw == null || raw.isBlank()) {
            return java.util.List.of();
        }
        var out = new java.util.ArrayList<String>();
        for (var part : raw.split(",")) {
            var entry = part.trim().toLowerCase(java.util.Locale.ROOT);
            if (!entry.isEmpty()) {
                out.add(entry);
            }
        }
        return java.util.List.copyOf(out);
    }

    /**
     * 合法内网 SMTP 白名单（逗号分隔主机名，精确匹配或 *.suffix 按标签段匹配）：
     * 通过系统属性 {@code nucma.mail.allowedSmtpHosts} 或设置页 allowedSmtpHosts 显式授权，
     * 未配置时一律拦截内网（HALO-034）。
     */
    static boolean isAllowlistedSmtpHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String lower = host.toLowerCase(java.util.Locale.ROOT).trim();
        var entries = new java.util.ArrayList<String>(parseAllowlist(System.getProperty("nucma.mail.allowedSmtpHosts", "")));
        entries.addAll(configuredAllowedSmtpHosts);
        for (var entry : entries) {
            if (entry.equals(lower)) {
                return true;
            }
            if (entry.startsWith("*.")) {
                String suffix = entry.substring(1); // ".example.com"
                if (lower.endsWith(suffix) && lower.length() > suffix.length()) {
                    String sub = lower.substring(0, lower.length() - suffix.length());
                    // 按标签段匹配：*.example.com 命中 a.example.com，不命中 example.com / a.b.example.com
                    if (sub.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** DNS 结果短时缓存：慢 DNS 只影响单个主机的首次解析，不放大成所有发信线程长期占满（HALO-212）。 */
    private static final java.util.Map<String, CachedDns> DNS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_DNS_CACHE_ENTRIES = 256;
    private static final long DNS_SUCCESS_TTL_MS = 30_000L;
    private static final long DNS_FAILURE_TTL_MS = 5_000L;

    /** HALO-212：DNS 缓存有界，先清过期再按最早过期淘汰，避免慢 DNS 场景缓存无界增长。 */
    private static void putDnsCache(String host, CachedDns value, long now) {
        DNS_CACHE.entrySet().removeIf(e -> e.getValue() == null || e.getValue().expiresAt() <= now);
        if (DNS_CACHE.size() >= MAX_DNS_CACHE_ENTRIES && !DNS_CACHE.containsKey(host)) {
            DNS_CACHE.entrySet().stream()
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue() == null
                    ? Long.MIN_VALUE : e.getValue().expiresAt()))
                .limit(DNS_CACHE.size() - MAX_DNS_CACHE_ENTRIES + 1)
                .map(java.util.Map.Entry::getKey)
                .toList()
                .forEach(DNS_CACHE::remove);
        }
        DNS_CACHE.put(host, value);
    }

    private record CachedDns(InetAddress[] addresses, long expiresAt, String error) {}

    private static InetAddress[] resolveWithCache(String host) {
        long now = System.currentTimeMillis();
        var cached = DNS_CACHE.get(host);
        if (cached != null && cached.expiresAt() > now) {
            if (cached.error() != null) {
                throw new IllegalArgumentException(cached.error());
            }
            return cached.addresses();
        }
        Future<InetAddress[]> future = CompletableFuture.supplyAsync(() -> {
            try {
                return java.net.InetAddress.getAllByName(host);
            } catch (UnknownHostException e) {
                throw new CompletionException(e);
            }
        }, SMTP_DNS_EXECUTOR);
        try {
            var addresses = future.get(SMTP_DNS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (addresses == null || addresses.length == 0) {
                putDnsCache(host, new CachedDns(null, now + DNS_FAILURE_TTL_MS, "无法解析 SMTP 服务器地址"), now);
                throw new IllegalArgumentException("无法解析 SMTP 服务器地址");
            }
            putDnsCache(host, new CachedDns(addresses, now + DNS_SUCCESS_TTL_MS, null), now);
            return addresses;
        } catch (TimeoutException e) {
            future.cancel(true);
            putDnsCache(host, new CachedDns(null, now + DNS_FAILURE_TTL_MS, "解析 SMTP 服务器地址超时"), now);
            throw new IllegalArgumentException("解析 SMTP 服务器地址超时");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("解析 SMTP 服务器地址被中断");
        } catch (ExecutionException e) {
            putDnsCache(host, new CachedDns(null, now + DNS_FAILURE_TTL_MS, "无法解析 SMTP 服务器地址"), now);
            throw new IllegalArgumentException("无法解析 SMTP 服务器地址");
        }
    }

    /** 拦截 CGNAT（100.64/10）、运营商级与保留特殊段，避免 SSRF 绕过私网判断。 */
    private static boolean isBlockedSpecialAddress(InetAddress address) {
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int a = raw[0] & 0xff;
            int b = raw[1] & 0xff;
            if (a == 100 && b >= 64 && b <= 127) return true;    // CGNAT 100.64.0.0/10
            if (a == 192 && b == 0 && (raw[2] & 0xff) == 0) return true; // 192.0.0.0/24
            if (a == 192 && b == 0 && (raw[2] & 0xff) == 2) return true; // 192.0.2.0/24 TEST-NET-1
            if (a == 198 && (b & 0xfe) == 18) return true;       // 198.18.0.0/15 benchmarking
            if (a == 198 && b == 51 && (raw[2] & 0xff) == 100) return true; // 198.51.100.0/24
            if (a == 203 && b == 0 && (raw[2] & 0xff) == 113) return true; // 203.0.113.0/24
            if (a >= 224) return true;                           // 组播与保留段
        } else if (raw.length == 16) {
            if ((raw[0] & 0xfe) == 0xfc) return true;            // ULA fc00::/7
            if (raw[0] == 0x20 && raw[1] == 0x01 && raw[2] == 0x04 && raw[3] == 0x00) return true; // 2001:db8::/32
            if (raw[0] == 0x64 && raw[1] == 0xff && (raw[2] & 0xc0) == 0) return true; // 64:ff9b::/96 NAT64
        }
        return false;
    }

    /**
     * SMTP 目标校验：拒绝空主机、非法端口与指向本机/内网/特殊保留段的目标（防 SSRF）。
     *
     * @return 已通过校验的解析地址（供连接层固定 IP，消除 DNS rebinding 窗口，含白名单主机）；
     *         仅测试模式返回 null。
     */
    static InetAddress[] validateSmtpEndpoint(String host, int port) {
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("SMTP 服务器地址或端口无效");
        }
        // 仅供自动化测试连接本地假 SMTP（127.0.0.1）；生产不设置该属性，默认拦截回环/内网地址。
        if (Boolean.getBoolean("nucma.mail.allowLoopbackForTests")) {
            return null;
        }
        String lower = host.toLowerCase(java.util.Locale.ROOT).trim();
        boolean allowlisted = isAllowlistedSmtpHost(lower);
        if (!allowlisted && (lower.equals("localhost") || lower.endsWith(".localhost")
            || lower.endsWith(".local") || lower.equals("[::1]") || lower.equals("::1"))) {
            throw new IllegalArgumentException("不允许使用本机或内网 SMTP 地址");
        }
        var addresses = resolveWithCache(lower);
        for (var address : addresses) {
            if (!allowlisted && (address.isAnyLocalAddress() || address.isLoopbackAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress() || isBlockedSpecialAddress(address))) {
                throw new IllegalArgumentException("不允许使用本机、内网或特殊保留段 SMTP 地址");
            }
        }
        // 白名单主机同样固定本次已校验 IP，DNS 重绑定无法在校验与连接之间生效
        return addresses;
    }

    /**
     * 只连接已校验 IP 的 SocketFactory：连接阶段不再重新解析主机名，
     * 从而彻底关闭 validate → connect 之间的 DNS rebinding 窗口；TLS 握手仍使用原主机名。
     */
    static final class PinnedSocketFactory extends SocketFactory {
        private final InetAddress[] addresses;

        PinnedSocketFactory(InetAddress[] addresses) {
            this.addresses = addresses.clone();
        }

        @Override
        public Socket createSocket(String host, int port) throws java.io.IOException {
            java.io.IOException last = null;
            for (var address : addresses) {
                try {
                    var socket = new Socket();
                    socket.connect(new java.net.InetSocketAddress(address, port), 10_000);
                    return socket;
                } catch (java.io.IOException e) {
                    last = e;
                }
            }
            throw last == null ? new java.io.IOException("没有可用的 SMTP 目标地址") : last;
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws java.io.IOException {
            throw new java.io.IOException("SMTP 连接必须使用已校验的主机名白名单");
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
            throws java.io.IOException {
            return createSocket(host, port);
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress localAddress, int localPort)
            throws java.io.IOException {
            throw new java.io.IOException("SMTP 连接必须使用已校验的主机名白名单");
        }
    }

}
