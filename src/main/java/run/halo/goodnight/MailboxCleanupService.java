package run.halo.goodnight;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Quota;
import jakarta.mail.QuotaAwareStore;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 发信邮箱容量自动清理。
 *
 * <p>QQ 等邮箱总容量约 1 GB，满了之后无法再发信。这里每 6 小时通过 IMAP 检查一次
 * 插件备用邮箱（在插件设置里勾选 fallback，受 Secret 保险库保护）以及启用的
 * 独立发信邮箱：占用超过 {@link #THRESHOLD_BYTES}（900 MB）时，按时间从旧到新
 * 彻底删除「已删除/垃圾箱」里的邮件，不够再删「已发送」里的邮件，直到占用降到
 * {@link #TARGET_BYTES}（200 MB）以下。收件箱、草稿箱一律不动。</p>
 *
 * <p>彻底删除 = 在 IMAP 上打 \Deleted 标记后立即 EXPUNGE（不是移动到已删除），
 * 只有这样才能真正释放服务器空间。</p>
 *
 * <p>不使用 Spring {@code @Scheduled}：插件 reload 时由 {@link GoodnightPlugin} 显式
 * 启动/停止，避免控制器重复拉起。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MailboxCleanupService {

    /** 1 MB（按 1024 进制，与 Windows 资源管理器显示的容量一致）。 */
    public static final long MB = 1024L * 1024L;
    /** 超过 900 MB 触发清理。 */
    public static final long THRESHOLD_BYTES = 900L * MB;
    /** 清理目标：降到 200 MB 以下。 */
    public static final long TARGET_BYTES = 200L * MB;
    /** 读不到服务器配额时的默认总容量（1 GB）。 */
    public static final long DEFAULT_LIMIT_BYTES = 1024L * MB;
    /**
     * 发信期间提前清理的占用水位：群发大邮件（如第五晚每封约 10 MB × 150 份）时，
     * 不能等写到 900 MB 再清理，提前到 800 MB 就把「已发送」清到 200 MB 以下，留出余量。
     */
    public static final long SEND_CLEAN_TRIGGER_BYTES = 800L * MB;
    /** 小于该大小的单封邮件不参与发信期清理估算（普通小邮件靠 6 小时定时检查兜底）。 */
    static final long MAIL_TRACK_MIN_BYTES = 256 * 1024;
    /** 超过该时间没有发信，下次发信前重新读取真实占用（防止估算漂移）。 */
    static final long SEND_TRACK_TTL_MS = 15 * 60_000L;
    /** 发信期 IMAP 检查失败后的退避时间：避免 IMAP 不可用时每封都卡在连接/登录上。 */
    static final long SEND_FAIL_BACKOFF_MS = 10 * 60_000L;

    /** 定时/手动检查：超过 900 MB 才清理。 */
    private static final int KIND_CHECK = 0;
    /** 手动强制清理：只要高于 200 MB 就清到 200 MB 以下。 */
    private static final int KIND_FORCE = 1;
    /** 发信期检查：预计占用达到 800 MB 就清到 200 MB 以下。 */
    private static final int KIND_SEND = 2;

    /** 插件启动后首次检查延迟：避开启动高峰。 */
    static final Duration INITIAL_DELAY = Duration.ofSeconds(60);
    /** 定时检查间隔。 */
    static final Duration CHECK_INTERVAL = Duration.ofHours(6);
    /** 单个账号一次检查超时（连接 + 删除都在内）。 */
    static final Duration ACCOUNT_TIMEOUT = Duration.ofMinutes(5);
    /** 账号锁等待上限：僵尸 IMAP 任务持锁时后续请求明确报错，不无限排队（HALO-142）。 */
    static final long ACCOUNT_LOCK_WAIT_MS = 20_000L;
    /** 每批删除多少封后执行一次 EXPUNGE。 */
    static final int DELETE_BATCH = 50;
    /** 单次检查单个账号最多彻底删除多少封，防止异常情况下无限删。 */
    static final int MAX_DELETE_PER_RUN = 4000;

    private static final DateTimeFormatter FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private final GoodnightSettingStore settingStore;
    private final ReactiveExtensionClient client;

    private final Map<String, AccountStatus> statuses = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Disposable scheduler;
    private volatile String lastRunAt = "";
    private volatile String currentAccountLabel = "";

    /** 群发期间每个账号的占用估算，用于发信前/发信中提前清理已发送。 */
    private static final class SendTracker {
        long estimatedUsed;
        long lastSendAt;
        long failBackoffUntil;
        boolean known;
    }

    private final Map<String, SendTracker> trackers = new ConcurrentHashMap<>();
    /** 每个账号一把可中断/可超时的锁：定时检查、手动清理、发信期清理串行访问同一账号（HALO-142）。 */
    private final Map<String, java.util.concurrent.locks.ReentrantLock> accountLocks = new ConcurrentHashMap<>();

    /** 单个邮箱的容量与清理状态（返回给后台展示）。 */
    public record AccountStatus(
        String accountId,
        String label,
        String username,
        String imapHost,
        boolean ok,
        long usedBytes,
        long limitBytes,
        int usagePercent,
        boolean quotaSupported,
        String checkedAt,
        String lastCleanupAt,
        int deletedCount,
        int deletedTrashCount,
        int deletedSentCount,
        long freedBytes,
        String message,
        List<String> logs
    ) {
    }

    /** 全部邮箱的汇总状态。 */
    public record StatusView(
        boolean running,
        String currentAccount,
        long thresholdBytes,
        long targetBytes,
        String lastRunAt,
        List<AccountStatus> accounts
    ) {
    }

    /** 目标文件夹里的一封邮件明细（uid + folder + uidValidity 精确标识，供勾选删除防误删用）。 */
    public record MailboxMessageItem(
        long uid,
        Long uidValidity,
        String folder,
        String folderLabel,
        String folderType,
        String subject,
        String from,
        String to,
        String date,
        long timeMillis,
        long sizeBytes
    ) {
    }

    /** 某邮箱「已删除/垃圾箱 + 已发送」实时扫描结果。 */
    public record MailboxMessagesView(
        String accountId,
        String username,
        boolean ok,
        String message,
        long usedBytes,
        long limitBytes,
        boolean quotaSupported,
        int totalCount,
        long totalBytes,
        int trashCount,
        long trashBytes,
        int sentCount,
        long sentBytes,
        int returnedCount,
        boolean truncated,
        String checkedAt,
        List<MailboxMessageItem> messages
    ) {
    }

    /** 勾选删除的单个目标：folder 全名 + IMAP UID（uidValidity 可选，传入时服务端核对索引未变才删）。 */
    public record MailboxDeleteKey(String folder, Long uid, Long uidValidity) {
    }

    /** 自选删除请求体。 */
    public record MailboxDeleteBody(String accountId, List<MailboxDeleteKey> items) {
    }

    /** 自选删除执行结果。 */
    public record MailboxDeleteResult(
        boolean ok,
        String accountId,
        int requested,
        int deleted,
        int notFound,
        int rejected,
        long freedBytes,
        long usedBytesAfter,
        String message,
        String deletedAt,
        List<String> logs
    ) {
    }

    /** 启动定时检查（插件 start 时调用；重复调用会先停掉旧任务）。 */
    public void start() {
        stop();
        scheduler = Flux.interval(INITIAL_DELAY, CHECK_INTERVAL)
            .onBackpressureDrop()
            .concatMap(tick -> runOnce()
                .onErrorResume(error -> {
                    log.warn("邮箱容量定时检查失败: {}", error.toString());
                    return Mono.empty();
                }))
            .subscribe(
                v -> { },
                error -> log.warn("邮箱容量自动清理定时任务异常退出: {}", error.toString()));
        log.info("邮箱容量自动清理已启动：每 {} 小时检查一次，超过 {} MB 时彻底清理「已删除/垃圾箱」「已发送」到 {} MB 以下",
            CHECK_INTERVAL.toHours(), THRESHOLD_BYTES / MB, TARGET_BYTES / MB);
    }

    /** 停止定时检查（插件 stop 时调用）。 */
    public void stop() {
        var current = scheduler;
        scheduler = null;
        if (current != null && !current.isDisposed()) {
            current.dispose();
        }
    }

    /** 后台读取当前状态（不触发网络检查，只读上次结果）。 */
    public StatusView view() {
        var list = new ArrayList<>(statuses.values().stream()
            .sorted(Comparator.comparing(s -> s.label() == null ? "" : s.label()))
            .toList());
        return new StatusView(running.get(), currentAccountLabel, THRESHOLD_BYTES, TARGET_BYTES, lastRunAt, list);
    }

    /** 后台读取当前状态：若 插件备用邮箱已配置但还没检查过，补一行「未检查」占位，保证手动按钮可见。 */
    public Mono<StatusView> viewAsync() {
        return haloSystemAccount()
            .defaultIfEmpty(new GoodnightSetting.MailAccount())
            .map(haloAcc -> {
                var view = view();
                if (isBlank(haloAcc.getUsername())) {
                    return view;
                }
                boolean exists = view.accounts().stream()
                    .anyMatch(s -> haloAcc.getUsername().trim().equalsIgnoreCase(s.username()));
                if (exists) {
                    return view;
                }
                var placeholder = new AccountStatus(
                    HaloMailService.SYSTEM_ACCOUNT_ID, displayLabel(haloAcc), haloAcc.getUsername().trim(),
                    resolveImapHost(haloAcc.getHost()), true, 0, DEFAULT_LIMIT_BYTES, 0, false,
                    "", "", 0, 0, 0, 0,
                    "尚未检查：读取的是 插件设置里标记的备用邮箱，可直接点右侧「清理到 200MB」手动清理",
                    List.of());
                var merged = new ArrayList<AccountStatus>();
                merged.add(placeholder);
                merged.addAll(view.accounts());
                return new StatusView(view.running(), view.currentAccount(), view.thresholdBytes(),
                    view.targetBytes(), view.lastRunAt(), merged);
            });
    }

    /** 读取插件自身配置里标记为备用的发信邮箱（HALO-019：不再直读 Halo 系统 Secret）。 */
    private Mono<GoodnightSetting.MailAccount> haloSystemAccount() {
        return settingStore.get()
            .flatMap(cfg -> {
                var acc = HaloMailService.fallbackAccount(cfg);
                return acc == null ? Mono.empty() : Mono.just(acc);
            })
            .onErrorResume(error -> {
                log.warn("读取插件备用邮箱配置失败: {}", error.toString());
                return Mono.empty();
            });
    }

    /** 后台手动触发一次检查清理（超过 900MB 才清）；已在执行时返回 false。 */
    public boolean triggerAsync() {
        return triggerAsync(false, null);
    }

    /**
     * 后台手动触发一次检查清理；已在执行时返回 false。
     *
     * @param force      true=忽略 900MB 阈值，只要占用高于 200MB 就彻底清理到 200MB 以下（手动删除测试用）
     * @param accountId  非空时只处理该账号（账号 id 或邮箱地址）
     */
    public boolean triggerAsync(boolean force, String accountId) {
        if (running.get()) {
            return false;
        }
        runOnce(force, accountId).subscribe(
            v -> { },
            error -> log.warn("手动邮箱容量清理失败: {}", error.toString()));
        return true;
    }

    /** 检查并清理所有启用的发信邮箱（超过 900MB 才清）。 */
    public Mono<Void> runOnce() {
        return runOnce(false, null);
    }

    /** 检查并清理启用的发信邮箱；force=true 时强制清理到 200MB 以下，accountId 非空时只处理单个账号。 */
    public Mono<Void> runOnce(boolean force, String accountId) {
        if (!running.compareAndSet(false, true)) {
            return Mono.empty();
        }
        final boolean forceClean = force;
        int kind = forceClean ? KIND_FORCE : KIND_CHECK;
        return Mono.zip(settingStore.get(), haloSystemAccount()
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty()))
            .flatMap(tuple -> {
                var cfg = tuple.getT1();
                var haloAcc = tuple.getT2().orElse(null);
                boolean single = accountId != null && !accountId.isBlank();
                if (single) {
                    // 手动清理单个账号：不受 SMTP 总开关影响（方便随时测试），但把找不到/停用/未填全的原因直接显示出来
                    var targetId = accountId.trim();
                    boolean isHaloTarget = targetId.equals(HaloMailService.SYSTEM_ACCOUNT_ID)
                        || (haloAcc != null && targetId.equalsIgnoreCase(haloAcc.getUsername().trim()));
                    if (isHaloTarget) {
                        if (haloAcc == null) {
                            statuses.put(HaloMailService.SYSTEM_ACCOUNT_ID,
                                errorStatus(HaloMailService.SYSTEM_ACCOUNT_ID, "插件备用邮箱", "",
                                    "插件备用邮箱尚未配置（请在发信邮箱里勾选一个账号作为备用通道）（未开启或未填完整），请先在插件设置里配置并勾选备用发信邮箱"));
                            return Mono.empty();
                        }
                        return runAccounts(List.of(haloAcc), kind);
                    }
                    var all = cfg.getMailAccounts() == null
                        ? List.<GoodnightSetting.MailAccount>of() : cfg.getMailAccounts();
                    var found = all.stream()
                        .filter(a -> a != null && (targetId.equals(accountKey(a)) || targetId.equals(a.getId())
                            || targetId.equals(a.getUsername())))
                        .findFirst();
                    if (found.isEmpty()) {
                        statuses.put(targetId, errorStatus(targetId, targetId, "",
                            "没有找到这个邮箱账号（可能还没保存到服务器，请先保存设置）"));
                        return Mono.empty();
                    }
                    var acc = found.get();
                    var key = accountKey(acc);
                    if (!acc.isEnabled()) {
                        statuses.put(key, errorStatus(key, displayLabel(acc), acc.getUsername(),
                            "该邮箱账号已停用，请先勾选「启用」后再清理"));
                        return Mono.empty();
                    }
                    if (isBlank(acc.getHost()) || isBlank(acc.getUsername()) || isBlank(acc.getPassword())) {
                        statuses.put(key, errorStatus(key, displayLabel(acc), acc.getUsername(),
                            "该邮箱的 SMTP 地址、邮箱账号或授权码未填写完整，请先补齐并保存"));
                        return Mono.empty();
                    }
                    return runAccounts(List.of(acc), kind);
                }
                // 定时/全量手动检查：插件备用邮箱始终参与（不依赖 GN 独立 SMTP 开关）；
                // GN 独立邮箱在 smtpEnabled 开启且配置完整时参与；同一邮箱地址去重避免重复登录清理。
                var batch = new ArrayList<GoodnightSetting.MailAccount>();
                var seenEmails = new java.util.HashSet<String>();
                if (haloAcc != null) {
                    batch.add(haloAcc);
                    seenEmails.add(haloAcc.getUsername().trim().toLowerCase(Locale.ROOT));
                }
                if (cfg.isSmtpEnabled()) {
                    for (var acc : SmtpMailService.usableAccounts(cfg.getMailAccounts())) {
                        if (acc.getUsername() != null
                            && seenEmails.add(acc.getUsername().trim().toLowerCase(Locale.ROOT))) {
                            batch.add(acc);
                        }
                    }
                }
                var keys = batch.stream()
                    .map(MailboxCleanupService::accountKey)
                    .collect(Collectors.toSet());
                statuses.keySet().retainAll(keys);
                return runAccounts(batch, kind);
            })
            .doFinally(signal -> {
                running.set(false);
                currentAccountLabel = "";
                lastRunAt = now();
            })
            .then();
    }

    private Mono<Void> runAccounts(List<GoodnightSetting.MailAccount> accounts, int kind) {
        return Flux.fromIterable(accounts)
            .concatMap(account -> Mono.defer(() -> {
                currentAccountLabel = displayLabel(account);
                var cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
                return Mono.fromCallable(() -> checkAndClean(account, kind, 0, cancelled))
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(ACCOUNT_TIMEOUT)
                    .doOnError(java.util.concurrent.TimeoutException.class,
                        e -> {
                            cancelled.set(true);
                            abortActiveStore(accountKey(account));
                        })
                    .doOnNext(status -> statuses.put(accountKey(account), status))
                    .onErrorResume(error -> {
                        cancelled.set(true);
                        log.warn("邮箱容量检查异常（{} / {}）: {}",
                            account.getLabel(), maskEmail(account.getUsername()), error.toString());
                        var failed = failedStatus(account, error);
                        statuses.put(accountKey(account), failed);
                        return Mono.just(failed);
                    });
            }))
            .then();
    }

    private static AccountStatus errorStatus(String accountId, String label, String username, String message) {
        return new AccountStatus(accountId, label, username, "", false, 0, DEFAULT_LIMIT_BYTES, 0, false,
            now(), "", 0, 0, 0, 0, message, List.of());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // ===== 邮件明细只读查看与自选删除 =====

    private static final int DETAIL_DEFAULT_LIMIT = 200;
    private static final int DETAIL_MAX_LIMIT = 500;
    private static final int DETAIL_DELETE_MAX = 500;
    private static final DateTimeFormatter DETAIL_DATE_FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai"));

    private static final class ScanStats {
        int totalCount;
        long totalBytes;
        int trashCount;
        long trashBytes;
        int sentCount;
        long sentBytes;
    }

    /** 在插件类加载器下执行阻塞 IMAP 任务并返回结果（ServiceLoader 按 TCCL 加载，必须切 TCCL）。 */
    private static <T> T callWithPluginLoader(java.util.concurrent.Callable<T> task) throws Exception {
        var ref = new java.util.concurrent.atomic.AtomicReference<T>();
        SmtpMailService.withPluginLoader(() -> ref.set(task.call()));
        return ref.get();
    }

    /** 解析手动查看/选删的目标账号：插件备用邮箱（plugin-fallback / 邮箱地址）或 GN 独立邮箱；空则取第一个可用账号。 */
    private Mono<GoodnightSetting.MailAccount> resolveForDetail(String accountId) {
        return Mono.zip(settingStore.get(), haloSystemAccount()
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty()))
            .flatMap(tuple -> {
                var cfg = tuple.getT1();
                var haloAcc = tuple.getT2().orElse(null);
                var target = accountId == null ? "" : accountId.trim();
                if (isBlank(target)) {
                    if (haloAcc != null) {
                        return Mono.just(haloAcc);
                    }
                    var enabled = SmtpMailService.usableAccounts(cfg.getMailAccounts());
                    if (!enabled.isEmpty()) {
                        return Mono.just(enabled.get(0));
                    }
                    return Mono.error(new IllegalStateException("请先指定邮箱账号（当前没有配置完整的邮箱）"));
                }
                if (target.equals(HaloMailService.SYSTEM_ACCOUNT_ID)
                    || (haloAcc != null && target.equalsIgnoreCase(haloAcc.getUsername().trim()))) {
                    return haloAcc != null
                        ? Mono.just(haloAcc)
                        : Mono.error(new IllegalStateException("插件备用邮箱尚未配置（请在发信邮箱里勾选一个账号作为备用通道）"));
                }
                var all = cfg.getMailAccounts() == null
                    ? List.<GoodnightSetting.MailAccount>of() : cfg.getMailAccounts();
                var found = all.stream()
                    .filter(a -> a != null && (target.equals(accountKey(a)) || target.equals(a.getId())
                        || target.equals(a.getUsername())))
                    .findFirst();
                if (found.isEmpty()) {
                    return Mono.error(new IllegalStateException("没有找到这个邮箱账号（请确认设置已保存）"));
                }
                var acc = found.get();
                if (isBlank(acc.getHost()) || isBlank(acc.getUsername()) || isBlank(acc.getPassword())) {
                    return Mono.error(new IllegalStateException("该邮箱的地址、邮箱账号或授权码未填写完整"));
                }
                return Mono.just(acc);
            });
    }

    /** 实时从服务器只读扫描「已删除/垃圾箱 + 已发送」邮件明细；READ_ONLY 打开，不会标已读或改动邮件。 */
    public Mono<MailboxMessagesView> listMessages(String accountId, int limit, String sort) {
        int capped = limit <= 0 ? DETAIL_DEFAULT_LIMIT : Math.max(20, Math.min(DETAIL_MAX_LIMIT, limit));
        return resolveForDetail(accountId)
            .flatMap(acc -> Mono.fromCallable(() -> {
                try {
                    return callWithPluginLoader(() -> listMessagesInner(acc, capped, sort, -1, null));
                } catch (Throwable error) {
                    log.warn("读取邮件明细失败（{}）: {}", maskEmail(acc.getUsername()), error.toString());
                    return errorMessagesView(acc, error);
                }
            }).subscribeOn(Schedulers.boundedElastic())
                .timeout(Duration.ofSeconds(100))
                .onErrorResume(error -> Mono.just(errorMessagesView(acc, error))));
    }

    /** 包内测试入口：可指定端口与是否 SSL（避免测试依赖本机 143/993 特权端口）。 */
    MailboxMessagesView listMessagesSync(GoodnightSetting.MailAccount acc, int limit, String sort,
                                         int portOverride, Boolean sslOverride) {
        int capped = Math.max(1, Math.min(DETAIL_MAX_LIMIT, limit));
        try {
            return callWithPluginLoader(() -> listMessagesInner(acc, capped, sort, portOverride, sslOverride));
        } catch (Throwable error) {
            return errorMessagesView(acc, error);
        }
    }

    private MailboxMessagesView listMessagesInner(GoodnightSetting.MailAccount acc, int limit,
                                                  String sort, int portOverride, Boolean sslOverride)
        throws Exception {
        boolean ssl = sslOverride != null ? sslOverride : acc.isSsl();
        String host = resolveImapHost(acc.getHost());
        int port = portOverride > 0 ? portOverride : (ssl ? 993 : 143);
        Store store = openImapStore(acc, host, port, ssl);
        try {
            var quota = readQuota(store);
            boolean quotaSupported = quota.used >= 0;
            long usedAll = quotaSupported ? quota.used : sumFolders(store);
            long limitBytes = quota.limit > 0 ? quota.limit : DEFAULT_LIMIT_BYTES;

            var items = new ArrayList<MailboxMessageItem>();
            var stats = new ScanStats();
            var seenKeys = new java.util.HashSet<String>();
            collectFolderMessages(findTargetFolders(store, true), true, items, stats, seenKeys);
            collectFolderMessages(findTargetFolders(store, false), false, items, stats, seenKeys);

            items.sort(switch (sort == null ? "oldest" : sort) {
                case "largest" -> Comparator.comparingLong(MailboxMessageItem::sizeBytes).reversed()
                    .thenComparingLong(MailboxMessageItem::timeMillis);
                case "newest" -> Comparator.comparingLong(MailboxMessageItem::timeMillis).reversed();
                default -> Comparator.comparingLong(MailboxMessageItem::timeMillis)
                    .thenComparing(Comparator.comparingLong(MailboxMessageItem::sizeBytes).reversed());
            });
            int n = Math.min(limit, items.size());
            var page = new ArrayList<>(items.subList(0, n));
            boolean truncated = items.size() > n;
            String message = stats.totalCount == 0
                ? "已实时连接服务器：「已删除/垃圾箱」和「已发送」里目前没有邮件（0 封），收件箱邮件未列入。"
                : "已实时从服务器读取：可清理文件夹共 " + stats.totalCount + " 封（合计 "
                    + mb(stats.totalBytes) + " MB），本次列出前 " + page.size() + " 封"
                    + (truncated ? "（未显示的可在删除这批后点「重新拉取」继续看）。" : "（全部已列出）。");

            return new MailboxMessagesView(
                acc.getId(), acc.getUsername(), true, message, usedAll, limitBytes, quotaSupported,
                stats.totalCount, stats.totalBytes, stats.trashCount, stats.trashBytes,
                stats.sentCount, stats.sentBytes, page.size(), truncated, now(), page);
        } finally {
            try {
                store.close();
            } catch (Exception ignored) {
                // 关闭失败不影响结果
            }
        }
    }

    private void collectFolderMessages(List<Folder> folders, boolean trash,
                                       List<MailboxMessageItem> out, ScanStats stats,
                                       java.util.Set<String> seenKeys) {
        for (var folder : folders) {
            boolean opened = false;
            try {
                folder.open(Folder.READ_ONLY);
                opened = true;
                var messages = folder.getMessages();
                if (messages == null || messages.length == 0) {
                    continue;
                }
                var profile = new FetchProfile();
                profile.add(FetchProfile.Item.ENVELOPE);
                profile.add(FetchProfile.Item.SIZE);
                profile.add(org.eclipse.angus.mail.imap.IMAPFolder.FetchProfileItem.INTERNALDATE);
                Long uidValidity = null;
                if (folder instanceof IMAPFolder imapFolder) {
                    // 关键性能点：FetchProfile 显式带 UID（UIDFolder.FetchProfileItem.UID），一次批量 FETCH
                    // 把所有邮件的 UID 缓存进内存。否则下面逐封 getUID(m) 会对未缓存 UID 逐封发 FETCH n (UID)，
                    // 几千封的「已发送」文件夹会产生几千次网络往返，拖到超时。
                    profile.add(UIDFolder.FetchProfileItem.UID);
                    try {
                        imapFolder.fetch(messages, profile);
                    } catch (MessagingException ignored) {
                        // 预取失败时下方逐封读取兜底
                    }
                    try {
                        long uv = imapFolder.getUIDValidity();
                        uidValidity = uv > 0 ? uv : null;
                    } catch (Exception ignored) {
                        // UIDVALIDITY 读不到则不传，不阻断查看
                    }
                }
                String fullName = folderName(folder);
                String label = friendlyFolderLabel(fullName);
                String type = trash ? "trash" : "sent";
                for (var m : messages) {
                    try {
                        long uid = folder instanceof IMAPFolder imapFolder
                            ? imapFolder.getUID(m) : m.getMessageNumber();
                        // 防重：同一 folder+uid 只进列表一次，避免前端 v-for key 重复或重复计数
                        if (!seenKeys.add(fullName + "\n" + uid)) {
                            continue;
                        }
                        long size = 0;
                        try {
                            size = Math.max(0, m.getSize());
                        } catch (MessagingException ignored) {
                            // 大小未知按 0
                        }
                        long time = messageTime(m);
                        String subject;
                        try {
                            subject = m.getSubject();
                        } catch (Exception ignored) {
                            subject = "";
                        }
                        if (isBlank(subject)) {
                            subject = "（无主题）";
                        }
                        subject = shortText(subject, 200);
                        String from;
                        String to;
                        try {
                            from = addresses(m.getFrom());
                        } catch (Exception e) {
                            from = "";
                        }
                        try {
                            to = addresses(m.getRecipients(Message.RecipientType.TO));
                        } catch (Exception e) {
                            to = "";
                        }
                        out.add(new MailboxMessageItem(
                            uid, uidValidity, fullName, label, type, subject, from, to,
                            formatDetailDate(time), time, size));
                        stats.totalCount++;
                        stats.totalBytes += size;
                        if (trash) {
                            stats.trashCount++;
                            stats.trashBytes += size;
                        } else {
                            stats.sentCount++;
                            stats.sentBytes += size;
                        }
                    } catch (Exception itemErr) {
                        log.warn("读取单封邮件摘要失败，跳过（{}）: {}", fullName, itemErr.toString());
                    }
                }
            } catch (MessagingException error) {
                log.warn("扫描文件夹失败（{}）: {}", folderName(folder), error.toString());
            } finally {
                if (opened) {
                    try {
                        folder.close(false);
                    } catch (Exception ignored) {
                        // 忽略关闭异常
                    }
                }
            }
        }
    }

    private static String formatDetailDate(long timeMillis) {
        try {
            return DETAIL_DATE_FORMATTER.format(java.time.Instant.ofEpochMilli(timeMillis));
        } catch (Exception e) {
            return "";
        }
    }

    /** 自选删除：只删勾选的 folder+UID，并在服务端二次校验文件夹白名单，绝不碰收件箱/草稿箱。 */
    public Mono<MailboxDeleteResult> deleteSelectedMessages(String accountId, List<MailboxDeleteKey> keys) {
        return deleteSelectedMessages(accountId, keys, null);
    }

    /** 带取消标志的自选删除：超时后设置 cancelled 并关闭底层 IMAP 连接，后台不再继续删除（HALO-142）。 */
    public Mono<MailboxDeleteResult> deleteSelectedMessages(String accountId, List<MailboxDeleteKey> keys,
                                                            java.util.concurrent.atomic.AtomicBoolean cancelled) {
        var activeKey = new java.util.concurrent.atomic.AtomicReference<String>();
        return resolveForDetail(accountId)
            .flatMap(acc -> Mono.fromCallable(() -> {
                try {
                    return callWithPluginLoader(() -> {
                        var key = accountKey(acc);
                        activeKey.set(key);
                        lockAccount(key, cancelled);
                        try {
                            if (cancelled != null && cancelled.get()) {
                                return errorDeleteResult(acc.getId(), keys == null ? 0 : keys.size(),
                                    new java.util.concurrent.TimeoutException("自选删除已超时取消"));
                            }
                            return deleteSelectedInner(acc, keys, -1, null, cancelled);
                        } finally {
                            lockFor(key).unlock();
                        }
                    });
                } catch (Throwable error) {
                    log.warn("自选删除执行异常（{}）: {}", maskEmail(acc.getUsername()), error.toString());
                    return errorDeleteResult(acc.getId(), keys == null ? 0 : keys.size(), error);
                }
            }).subscribeOn(Schedulers.boundedElastic())
                .timeout(Duration.ofSeconds(280))
                .doOnError(java.util.concurrent.TimeoutException.class,
                    e -> {
                        if (cancelled != null) cancelled.set(true);
                        var key = activeKey.get();
                        if (key != null) abortActiveStore(key);
                    })
                .onErrorResume(error -> Mono.just(
                    errorDeleteResult(accountId, keys == null ? 0 : keys.size(), error))));
    }

    /** 包内测试入口：指定端口与 SSL 执行自选删除。 */
    MailboxDeleteResult deleteSelectedSync(GoodnightSetting.MailAccount acc, List<MailboxDeleteKey> keys,
                                           int portOverride, Boolean sslOverride) {
        try {
            return callWithPluginLoader(() -> {
                var key = accountKey(acc);
                lockAccount(key, null);
                try {
                    return deleteSelectedInner(acc, keys, portOverride, sslOverride, null);
                } finally {
                    lockFor(key).unlock();
                }
            });
        } catch (Throwable error) {
            return errorDeleteResult(acc.getId(), keys == null ? 0 : keys.size(), error);
        }
    }

    /** 当前正在执行的 IMAP Store：超时取消时主动关闭，打断阻塞的 EXPUNGE/flush（HALO-142）。 */
    private final Map<String, Store> activeStores = new java.util.concurrent.ConcurrentHashMap<>();

    private void abortActiveStore(String key) {
        var store = activeStores.remove(key);
        if (store == null) {
            return;
        }
        // HALO-142：store.close() 本身可能阻塞，放到 boundedElastic 异步执行并限 3 秒，
        // 绝不阻塞 Reactor 超时回调或占用账号锁更久
        Mono.fromRunnable(() -> {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // 关闭失败忽略，socket 读超时最终会终止底层连接
                }
            })
            .subscribeOn(Schedulers.boundedElastic())
            .timeout(java.time.Duration.ofSeconds(3))
            .subscribe(null, e -> log.debug("异步关闭 IMAP Store 超时: {}", e.toString()));
    }

    private MailboxDeleteResult deleteSelectedInner(GoodnightSetting.MailAccount acc,
                                                    List<MailboxDeleteKey> keys,
                                                    int portOverride, Boolean sslOverride,
                                                    java.util.concurrent.atomic.AtomicBoolean cancelled)
        throws Exception {
        String key = accountKey(acc);
        if (keys == null || keys.isEmpty()) {
            return new MailboxDeleteResult(false, acc.getId(), 0, 0, 0, 0, 0, -1,
                "没有勾选任何邮件，未执行删除", now(), List.of());
        }
        if (keys.size() > DETAIL_DELETE_MAX) {
            return new MailboxDeleteResult(false, acc.getId(), keys.size(), 0, 0, 0, 0, -1,
                "单次最多删除 " + DETAIL_DELETE_MAX + " 封，请分批勾选删除", now(), List.of());
        }
        // 去重并保持顺序
        var distinctMap = new java.util.LinkedHashMap<String, MailboxDeleteKey>();
        for (var k : keys) {
            if (k != null && k.folder() != null && !k.folder().isBlank() && k.uid() != null && k.uid() > 0) {
                distinctMap.put(k.folder() + "\n" + k.uid(), k);
            }
        }
        var distinct = new ArrayList<>(distinctMap.values());
        int invalid = keys.size() - distinct.size();
        var byFolder = new java.util.LinkedHashMap<String, List<MailboxDeleteKey>>();
        for (var k : distinct) {
            byFolder.computeIfAbsent(k.folder(), f -> new ArrayList<>()).add(k);
        }

        boolean ssl = sslOverride != null ? sslOverride : acc.isSsl();
        String host = resolveImapHost(acc.getHost());
        int port = portOverride > 0 ? portOverride : (ssl ? 993 : 143);
        Store store = openImapStore(acc, host, port, ssl);
        activeStores.put(key, store);
        var logs = new ArrayList<String>();
        int deleted = 0;
        int notFound = 0;
        int rejected = 0;
        int staleSkipped = 0;
        int failed = 0;
        long freed = 0;
        try {
            var q0 = readQuota(store);
            long beforeUsed = q0.used;
            for (var entry : byFolder.entrySet()) {
                if (cancelled != null && cancelled.get()) {
                    logs.add("删除已超时取消，剩余文件夹不再处理");
                    break;
                }
                String folderFullName = entry.getKey();
                List<MailboxDeleteKey> folderKeys = entry.getValue();
                // 单文件夹隔离：某个文件夹异常/断连不丢弃其他文件夹已删成功的结果
                var outcome = deleteInOneFolder(store, folderFullName, folderKeys, logs);
                deleted += outcome.deleted();
                notFound += outcome.notFound();
                rejected += outcome.rejected();
                staleSkipped += outcome.staleSkipped();
                failed += outcome.failed();
                freed += outcome.freed();
            }

            var q1 = readQuota(store);
            long usedAfter = q1.used >= 0 ? q1.used : (beforeUsed >= 0 ? Math.max(0, beforeUsed - freed) : -1);
            String message;
            if (deleted == 0) {
                if (staleSkipped > 0) {
                    message = "所选邮件所在文件夹的服务器索引已变化，为防止误删已全部安全跳过（0 封实际删除），请点「重新从服务器拉取」刷新列表后再勾选";
                } else if (failed > 0) {
                    message = "本次没有确认删除成功（有 " + failed + " 封在删除过程中断或失败，请重新拉取列表核对后重试）";
                } else if (notFound > 0) {
                    message = "所选邮件在服务器上已不存在（0 封实际删除，可能刚被其他客户端删掉或已清理）";
                } else {
                    message = "本次没有删除任何邮件";
                }
            } else {
                message = "已从服务器彻底删除 " + deleted + " 封，释放 " + mb(freed) + " MB";
                if (usedAfter >= 0) {
                    message += "；删除后邮箱总占用约 " + mb(usedAfter) + " MB";
                }
                if (failed > 0) {
                    message += "（另有 " + failed + " 封未确认删除成功，请重新拉取后核对重试）";
                }
            }
            if (notFound > 0) {
                message += "（另有 " + notFound + " 封在服务器上已不存在）";
            }
            if (staleSkipped > 0 && deleted > 0) {
                message += "（另有 " + staleSkipped + " 封因索引变化安全跳过，请重新拉取后再删）";
            }
            if (rejected > 0) {
                message += "（安全拦截非目标文件夹 " + rejected + " 条）";
            }

            // 同步刷新上方邮箱容量状态，避免还要等 6 小时定时任务才看到占用变化
            var prev = statuses.get(key);
            long statusUsed = usedAfter >= 0 ? usedAfter : (prev != null ? prev.usedBytes() : 0);
            long statusLimit = q1.limit > 0 ? q1.limit
                : (prev != null && prev.limitBytes() > 0 ? prev.limitBytes() : DEFAULT_LIMIT_BYTES);
            statuses.put(key, new AccountStatus(
                acc.getId(), displayLabel(acc), acc.getUsername(), host, true,
                statusUsed, statusLimit, percent(statusUsed, statusLimit),
                q1.used >= 0 || prev != null && prev.quotaSupported(),
                now(), deleted > 0 ? now() : (prev != null ? prev.lastCleanupAt() : ""),
                deleted, 0, deleted, freed, message, List.copyOf(logs)));

            return new MailboxDeleteResult(deleted > 0, acc.getId(), distinct.size() + invalid,
                deleted, notFound, rejected, freed, usedAfter, message, now(), List.copyOf(logs));
        } finally {
            activeStores.remove(key, store);
            try {
                store.close();
            } catch (Exception ignored) {
                // 忽略关闭异常
            }
        }
    }

    private record FolderOutcome(int deleted, int notFound, int rejected, int staleSkipped,
                                 int failed, long freed) {
    }

    /** 在单个白名单文件夹内删除所选 UID；内部捕获异常并闭合统计（未删成也未确认消失的计入 failed）。 */
    private FolderOutcome deleteInOneFolder(Store store, String folderFullName,
                                            List<MailboxDeleteKey> folderKeys, List<String> logs) {
        int folderDeleted = 0;
        int folderNotFound = 0;
        int folderRejected = 0;
        int folderStale = 0;
        long folderFreed = 0;
        Folder folder = null;
        boolean opened = false;
        try {
            folder = store.getFolder(folderFullName);
            if (folder == null || !folder.exists()) {
                folderNotFound += folderKeys.size();
                logs.add("文件夹「" + folderFullName + "」在服务器上不存在，跳过 " + folderKeys.size() + " 封");
                return new FolderOutcome(0, folderNotFound, 0, 0, 0, 0);
            }
            // 安全红线：服务端再次校验文件夹必须是垃圾箱/已发送白名单，杜绝伪造请求删收件箱
            boolean allowed = (folder.getType() & Folder.HOLDS_MESSAGES) != 0
                && (isTrashOrJunk(folder) || isSent(folder));
            if (!allowed) {
                folderRejected += folderKeys.size();
                logs.add("安全拦截：文件夹「" + folderFullName + "」不属于已删除/已发送，已拒绝删除");
                log.warn("自选删除拒绝非目标文件夹（文件夹 {}，{} 封）", folderFullName, folderKeys.size());
                return new FolderOutcome(0, 0, folderRejected, 0, 0, 0);
            }

            folder.open(Folder.READ_WRITE);
            opened = true;
            var imap = folder instanceof IMAPFolder f ? f : null;

            // 防误删：UID 只在同一 UIDVALIDITY 下稳定有效。若两次连接之间服务器重建了邮箱索引
            //（UIDVALIDITY 变化），旧 UID 可能指向另一封邮件，此时整批跳过并提示重新拉取。
            List<MailboxDeleteKey> validKeys = folderKeys;
            Long expectedValidity = folderKeys.stream()
                .map(MailboxDeleteKey::uidValidity)
                .filter(v -> v != null && v > 0)
                .findFirst().orElse(null);
            Long actualValidity = null;
            if (imap != null && expectedValidity != null) {
                try {
                    long uv = imap.getUIDValidity();
                    if (uv > 0) {
                        actualValidity = uv;
                    }
                } catch (Exception ignored) {
                    // 服务器未提供时不阻断，仍靠文件夹白名单 + UID 定位
                }
            }
            if (actualValidity != null) {
                Long actual = actualValidity;
                validKeys = folderKeys.stream()
                    .filter(k -> k.uidValidity() == null || k.uidValidity() <= 0
                        || k.uidValidity().equals(actual))
                    .toList();
                int staleCount = folderKeys.size() - validKeys.size();
                if (staleCount > 0) {
                    folderStale += staleCount;
                    logs.add("安全保护：文件夹「" + friendlyFolderLabel(folderFullName)
                        + "」的服务器索引已变化（UIDVALIDITY 不一致），已跳过 " + staleCount
                        + " 封防止误删，请点「重新从服务器拉取」刷新列表后再勾选");
                }
            }

            if (!validKeys.isEmpty()) {
                List<Long> uids = validKeys.stream().map(MailboxDeleteKey::uid).toList();
                // 性能优化：按 UID 数组一次批量定位所有勾选邮件（并批量预取 SIZE），
                // 避免逐封 getMessageByUID 在多封勾选时产生多轮往返
                var msgByUid = new java.util.LinkedHashMap<Long, Message>();
                var fetchFailedUids = new java.util.HashSet<Long>();
                if (imap != null) {
                    long[] uidArr = uids.stream().mapToLong(Long::longValue).toArray();
                    Message[] fetched = null;
                    try {
                        fetched = imap.getMessagesByUID(uidArr);
                        if (fetched != null) {
                            for (Message m : fetched) {
                                if (m != null) {
                                    try {
                                        msgByUid.put(imap.getUID(m), m);
                                    } catch (Exception ignored) {
                                        // 跳过读不到 UID 的异常项
                                    }
                                }
                            }
                        }
                    } catch (Exception e) {
                        msgByUid.clear();
                        fetched = null;
                    }
                    if (fetched == null) {
                        for (Long uid : uids) {
                            try {
                                Message m = imap.getMessageByUID(uid);
                                if (m != null) {
                                    msgByUid.put(uid, m);
                                }
                            } catch (Exception e) {
                                // 读取出错不能当成「不存在」，单独记失败
                                fetchFailedUids.add(uid);
                                if (!folder.isOpen()) {
                                    break;
                                }
                            }
                        }
                    } else if (!msgByUid.isEmpty()) {
                        try {
                            var sizeProfile = new FetchProfile();
                            sizeProfile.add(FetchProfile.Item.SIZE);
                            imap.fetch(msgByUid.values().toArray(new Message[0]), sizeProfile);
                        } catch (Exception ignored) {
                            // SIZE 预取失败时下方 getSize 再兜底
                        }
                    }
                } else {
                    for (Long uid : uids) {
                        try {
                            Message m = folder.getMessage(uid.intValue());
                            if (m != null) {
                                msgByUid.put(uid, m);
                            }
                        } catch (Exception e) {
                            fetchFailedUids.add(uid);
                        }
                    }
                }

                var batchMsgs = new ArrayList<Message>(DELETE_BATCH);
                long batchBytes = 0;
                boolean batchFailed = false;
                for (Long uid : uids) {
                    if (batchFailed) {
                        break;
                    }
                    if (fetchFailedUids.contains(uid)) {
                        // 已在 fetchFailedUids 中，文件夹末尾统一按 failed 计算，不重复计 notFound
                        continue;
                    }
                    Message m = msgByUid.get(uid);
                    if (m == null) {
                        folderNotFound++;
                        continue;
                    }
                    long size = 0;
                    try {
                        size = Math.max(0, m.getSize());
                    } catch (Exception ignored) {
                        // 大小未知按 0
                    }
                    batchMsgs.add(m);
                    batchBytes += size;
                    if (batchMsgs.size() >= DELETE_BATCH) {
                        int count = batchMsgs.size();
                        long bytes = batchBytes;
                        if (expungeBatch(folder, imap, batchMsgs, logs, folderFullName)) {
                            folderDeleted += count;
                            folderFreed += bytes;
                        } else {
                            batchBytes = 0;
                            batchFailed = true;
                            break;
                        }
                        batchBytes = 0;
                    }
                }
                if (!batchFailed && !batchMsgs.isEmpty()) {
                    int count = batchMsgs.size();
                    long bytes = batchBytes;
                    if (expungeBatch(folder, imap, batchMsgs, logs, folderFullName)) {
                        folderDeleted += count;
                        folderFreed += bytes;
                    }
                    batchMsgs.clear();
                }
            }
        } catch (Exception folderError) {
            logs.add("「" + friendlyFolderLabel(folderFullName) + "」删除过程中断："
                + friendlyReason(folderError) + "（已成功的部分已生效）");
            log.warn("自选删除文件夹处理异常（{}）: {}", folderFullName, folderError.toString());
        } finally {
            if (opened && folder != null) {
                try {
                    folder.close(false);
                } catch (Exception ignored) {
                    // 忽略关闭异常
                }
            }
        }
        // 闭合账：总数 - 已删 - 已确认不存在 - 安全跳过 - 拒绝 = 失败/未完成数
        int folderFailed = Math.max(0,
            folderKeys.size() - folderDeleted - folderNotFound - folderStale - folderRejected);
        if (folderFailed > 0) {
            logs.add("「" + friendlyFolderLabel(folderFullName) + "」有 " + folderFailed
                + " 封未确认删除成功（失败或中断，未计入已删封数），请点「重新从服务器拉取」核对");
        }
        if (folderDeleted > 0) {
            logs.add("「" + friendlyFolderLabel(folderFullName) + "」彻底删除 " + folderDeleted
                + " 封，释放 " + mb(folderFreed) + " MB");
        }
        return new FolderOutcome(folderDeleted, folderNotFound, folderRejected, folderStale,
            folderFailed, folderFreed);
    }

    private boolean expungeBatch(Folder folder, IMAPFolder imap, List<Message> batchMsgs,
                                 List<String> logs, String folderFullName) {
        var arr = batchMsgs.toArray(new Message[0]);
        try {
            folder.setFlags(arr, new Flags(Flags.Flag.DELETED), true);
            if (imap != null) {
                imap.expunge(arr);
            } else {
                folder.expunge();
            }
            return true;
        } catch (Exception error) {
            String msg = "在「" + folderFullName + "」删除失败：" + shortMessage(error.getMessage() == null ? error.toString() : error.getMessage());
            logs.add(msg);
            log.warn("自选删除批次失败（{}）: {}", folderFullName, error.toString());
            return false;
        } finally {
            batchMsgs.clear();
        }
    }

    private Store openImapStore(GoodnightSetting.MailAccount acc, String host, int port, boolean ssl)
        throws MessagingException {
        var protocol = ssl ? "imaps" : "imap";
        var prefix = "mail." + protocol + ".";
        var props = new Properties();
        props.put(prefix + "host", host);
        props.put(prefix + "port", String.valueOf(port));
        props.put(prefix + "connectiontimeout", "15000");
        props.put(prefix + "timeout", "45000");
        props.put(prefix + "writetimeout", "45000");
        if (ssl) {
            props.put(prefix + "ssl.enable", "true");
        } else {
            props.put(prefix + "starttls.enable", "true");
        }
        var session = Session.getInstance(props);
        Store store = session.getStore(protocol);
        try {
            store.connect(host, port, acc.getUsername().trim(), acc.getPassword().trim());
            sendImapId(store);
            return store;
        } catch (MessagingException | RuntimeException error) {
            try {
                store.close();
            } catch (Exception ignored) {
                // 忽略关闭异常
            }
            throw error;
        }
    }

    private static String addresses(jakarta.mail.Address[] addrs) {
        if (addrs == null || addrs.length == 0) {
            return "";
        }
        var sb = new StringBuilder();
        for (var a : addrs) {
            if (a == null) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(a.toString());
        }
        return shortText(sb.toString(), 120);
    }

    private static String shortText(String value, int max) {
        if (value == null) return "";
        var clean = value.replace('\n', ' ').replace('\r', ' ').trim();
        return clean.length() > max ? clean.substring(0, max) + "…" : clean;
    }

    private static MailboxMessagesView errorMessagesView(GoodnightSetting.MailAccount acc, Throwable error) {
        return new MailboxMessagesView(acc.getId(), acc.getUsername(), false, friendlyError(error),
            0, DEFAULT_LIMIT_BYTES, false, 0, 0, 0, 0, 0, 0, 0, false, now(), List.of());
    }

    static MailboxDeleteResult errorDeleteResult(String accountId, int requested, Throwable error) {
        if (isTimeoutError(error)) {
            return new MailboxDeleteResult(false, accountId, requested, 0, 0, 0, 0, -1,
                "删除处理等待超时（服务器后台可能仍在完成已开始的删除），请勿立即反复重试，请先点「重新从服务器拉取」核对实际列表",
                now(), List.of("外层等待超时不能中断底层已发出的 IMAP 指令，已删除成功的部分不会回滚。"));
        }
        return new MailboxDeleteResult(false, accountId, requested, 0, 0, 0, 0, -1,
            "删除失败：" + friendlyReason(error) + "（请以点「重新从服务器拉取」后的实际列表为准）",
            now(), List.of());
    }

    // ===== 配合晚安计划群发：发信前/发信中保证空间 =====

    /**
     * 发信前调用：按估算大小检查，若这封发出去会让占用接近 900MB，先彻底清理「已删除/垃圾箱」
     * 与「已发送」再发。很小的邮件直接跳过，避免每封都连 IMAP。
     *
     * <p>永不抛错阻塞发信：检查/清理失败只记日志，本次发信照常尝试。</p>
     */
    public Mono<Void> prepareSend(GoodnightSetting.MailAccount account, long estimatedBytes) {
        return prepareSend(account, estimatedBytes, null);
    }

    /** 带取消标志的发信前检查：超时后设置 cancelled 并关闭 IMAP 连接，后台不再继续删除（HALO-142）。 */
    public Mono<Void> prepareSend(GoodnightSetting.MailAccount account, long estimatedBytes,
                                  java.util.concurrent.atomic.AtomicBoolean cancelled) {
        if (account == null || estimatedBytes < MAIL_TRACK_MIN_BYTES) {
            return Mono.empty();
        }
        return Mono.fromRunnable(() -> {
            try {
                prepareSendBlocking(account, estimatedBytes, cancelled);
            } catch (Exception error) {
                log.warn("发信前邮箱容量检查失败（{} / {}）: {}",
                    displayLabel(account), maskEmail(account.getUsername()), error.toString());
            }
        }).subscribeOn(Schedulers.boundedElastic())
            .timeout(Duration.ofSeconds(90))
            .doOnError(java.util.concurrent.TimeoutException.class,
                e -> {
                    if (cancelled != null) cancelled.set(true);
                    abortActiveStore(accountKey(account));
                })
            .onErrorResume(error -> {
                log.warn("发信前邮箱容量检查超时/异常，继续发信（{}）: {}",
                    maskEmail(account.getUsername()), error.toString());
                return Mono.empty();
            })
            .then();
    }

    private void prepareSendBlocking(GoodnightSetting.MailAccount account, long estimatedBytes,
                                     java.util.concurrent.atomic.AtomicBoolean cancelled) {
        var key = accountKey(account);
        var tracker = trackers.computeIfAbsent(key, k -> new SendTracker());
        long nowMs = System.currentTimeMillis();
        try {
            lockAccount(key, cancelled);
        } catch (java.util.concurrent.TimeoutException e) {
            // 账号锁被僵尸 IMAP 任务长期占用：本次跳过清理并退避，绝不阻塞发信线程
            log.warn("发信前邮箱容量检查未获取到账号锁（{} / {}）: {}",
                displayLabel(account), maskEmail(account.getUsername()), e.getMessage());
            tracker.known = false;
            tracker.lastSendAt = nowMs;
            tracker.failBackoffUntil = nowMs + SEND_FAIL_BACKOFF_MS;
            return;
        }
        try {
            if (nowMs < tracker.failBackoffUntil) {
                return;
            }
            boolean fresh = tracker.known && nowMs - tracker.lastSendAt <= SEND_TRACK_TTL_MS;
            if (fresh && tracker.estimatedUsed + estimatedBytes < SEND_CLEAN_TRIGGER_BYTES) {
                return;
            }
            // 估算接近水位（或估算未知/过期）：读一次真实占用，必要时先清到 200MB 以下
            var status = checkAndClean(account, KIND_SEND, estimatedBytes, cancelled);
            if (status.ok()) {
                statuses.put(key, status);
                tracker.estimatedUsed = status.usedBytes();
                tracker.known = true;
                tracker.lastSendAt = nowMs;
                tracker.failBackoffUntil = 0;
                if (status.deletedCount() > 0) {
                    log.info("发信期间已提前清理邮箱（{} / {}）：{}",
                        status.label(), maskEmail(account.getUsername()), status.message());
                }
            } else {
                // IMAP 不可用时退避一段时间，不阻塞后续发信；定时/手动检查仍会如实展示失败原因
                tracker.known = false;
                tracker.lastSendAt = nowMs;
                tracker.failBackoffUntil = nowMs + SEND_FAIL_BACKOFF_MS;
            }
        } finally {
            lockFor(key).unlock();
        }
    }

    /** 一封邮件发送成功后累加估算占用（纯内存，不连网）。 */
    public void noteSent(GoodnightSetting.MailAccount account, long estimatedBytes) {
        if (account == null || estimatedBytes < MAIL_TRACK_MIN_BYTES) {
            return;
        }
        var key = accountKey(account);
        var tracker = trackers.computeIfAbsent(key, k -> new SendTracker());
        long nowMs = System.currentTimeMillis();
        // noteSent 在发信热路径调用：拿不到锁直接跳过估算，绝不让发信线程排队等待 IMAP 锁
        if (!lockFor(key).tryLock()) {
            return;
        }
        try {
            if (!tracker.known || nowMs - tracker.lastSendAt > SEND_TRACK_TTL_MS) {
                // 期间没有读过配额，不凭旧值估算；下次发信前会重新读取
                tracker.known = false;
                tracker.lastSendAt = nowMs;
                return;
            }
            tracker.estimatedUsed += estimatedBytes;
            tracker.lastSendAt = nowMs;
        } finally {
            lockFor(key).unlock();
        }
    }

    java.util.concurrent.locks.ReentrantLock lockFor(String key) {
        return accountLocks.computeIfAbsent(key, k -> new java.util.concurrent.locks.ReentrantLock());
    }

    /** 带超时的账号锁获取：拿不到锁明确报 TimeoutException，不产生长期排队与僵尸线程（HALO-142）。 */
    void lockAccount(String key, java.util.concurrent.atomic.AtomicBoolean cancelled)
        throws java.util.concurrent.TimeoutException {
        lockAccount(key, cancelled, ACCOUNT_LOCK_WAIT_MS);
    }

    void lockAccount(String key, java.util.concurrent.atomic.AtomicBoolean cancelled, long waitMs)
        throws java.util.concurrent.TimeoutException {
        if (cancelled != null && cancelled.get()) {
            throw new java.util.concurrent.TimeoutException("账号任务已超时取消，放弃等待锁");
        }
        var lock = lockFor(key);
        try {
            if (!lock.tryLock(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (cancelled != null) cancelled.set(true);
                throw new java.util.concurrent.TimeoutException(
                    "等待账号锁超过 " + (waitMs / 1000) + " 秒，前一个 IMAP 任务可能仍在阻塞");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.TimeoutException("等待账号锁被中断");
        }
    }

    // ===== 连接与检查 =====

    /**
     * 检查单个账号：读用量，达到清理条件则彻底删除。阻塞调用，由调用方放到 boundedElastic。
     *
     * @param kind      KIND_CHECK（超 900MB 才清）/ KIND_FORCE（超 200MB 就清）/ KIND_SEND（发信前）
     * @param sendBytes 发信前检查时为这封邮件预留的估算大小，其他场景传 0
     */
    private AccountStatus checkAndClean(GoodnightSetting.MailAccount account, int kind, long sendBytes) {
        return checkAndClean(account, kind, sendBytes, null);
    }

    private AccountStatus checkAndClean(GoodnightSetting.MailAccount account, int kind, long sendBytes,
                                        java.util.concurrent.atomic.AtomicBoolean cancelled) {
        var key = accountKey(account);
        try {
            lockAccount(key, cancelled);
        } catch (java.util.concurrent.TimeoutException e) {
            log.warn("邮箱容量检查未获取到账号锁（{} / {}）: {}",
                displayLabel(account), maskEmail(account.getUsername()), e.getMessage());
            return failedStatus(account, e);
        }
        try {
            // jakarta.mail 的 ServiceLoader 按线程 TCCL 查找 StreamProvider / 协议 Provider。
            // 在 boundedElastic 或定时线程上默认 TCCL 指向 Halo 主程序类加载器，会加载到主程序
            // （或其他插件）里的 angus-mail 实现，与插件自己的 Session/Store 类型不一致，导致
            // "jakarta.mail.util.StreamProvider: ... MailStreamProvider not a subtype"（ServiceConfigurationError，
            // 属于 Error 而非 Exception）。整段 IMAP 会话必须切到插件类加载器执行并恢复原 TCCL。
            var holder = new java.util.concurrent.atomic.AtomicReference<AccountStatus>();
            try {
                SmtpMailService.withPluginLoader(() ->
                    holder.set(checkAndCleanLocked(account, kind, sendBytes, cancelled)));
            } catch (Throwable error) {
                log.warn("邮箱容量检查执行异常（{} / {}）: {}",
                    displayLabel(account), maskEmail(account.getUsername()), error.toString());
                return failedStatus(account, error);
            }
            var status = holder.get();
            return status != null ? status : failedStatus(account,
                new IllegalStateException("邮箱容量检查未返回状态"));
        } finally {
            lockFor(key).unlock();
        }
    }

    private AccountStatus checkAndCleanLocked(GoodnightSetting.MailAccount account, int kind, long sendBytes,
                                              java.util.concurrent.atomic.AtomicBoolean cancelled) {
        var checkedAt = now();
        var label = displayLabel(account);
        var host = resolveImapHost(account.getHost());
        var ssl = account.isSsl();
        var port = ssl ? 993 : 143;
        long triggerBytes;
        if (kind == KIND_FORCE) {
            triggerBytes = TARGET_BYTES;
        } else if (kind == KIND_SEND) {
            triggerBytes = Math.max(0, SEND_CLEAN_TRIGGER_BYTES - Math.max(0, sendBytes));
        } else {
            triggerBytes = THRESHOLD_BYTES;
        }
        Store store = null;
        try {
            var protocol = ssl ? "imaps" : "imap";
            var prefix = "mail." + protocol + ".";
            var props = new Properties();
            props.put(prefix + "host", host);
            props.put(prefix + "port", String.valueOf(port));
            props.put(prefix + "connectiontimeout", "15000");
            props.put(prefix + "timeout", "30000");
            props.put(prefix + "writetimeout", "30000");
            if (ssl) {
                props.put(prefix + "ssl.enable", "true");
            } else {
                props.put(prefix + "starttls.enable", "true");
            }
            var session = Session.getInstance(props);
            store = session.getStore(protocol);
            store.connect(host, port, account.getUsername().trim(), account.getPassword().trim());
            activeStores.put(accountKey(account), store);
            sendImapId(store);

            var quota = readQuota(store);
            var quotaSupported = quota.used >= 0;
            long used = quotaSupported ? quota.used : sumFolders(store);
            long limit = quota.limit > 0 ? quota.limit : DEFAULT_LIMIT_BYTES;

            var logs = new ArrayList<String>();
            var cleanupAt = "";
            int deleted = 0;
            int deletedTrash = 0;
            int deletedSent = 0;
            long freed = 0;
            String message;

            if (used <= triggerBytes) {
                if (kind == KIND_FORCE) {
                    message = "占用 " + mb(used) + " MB，已低于 " + mb(TARGET_BYTES) + " MB，无需清理";
                } else if (kind == KIND_SEND) {
                    message = "占用 " + mb(used) + " MB，空间充足";
                } else {
                    message = "占用 " + mb(used) + " MB，低于 " + mb(THRESHOLD_BYTES) + " MB，无需清理";
                }
            } else {
                var ctx = new CleanContext(used, logs, cancelled);
                for (var folder : findTargetFolders(store, true)) {
                    if (ctx.isCancelled()) break;
                    cleanFolder(folder, true, ctx);
                    if (ctx.isCancelled() || ctx.remaining <= TARGET_BYTES || ctx.deleted >= MAX_DELETE_PER_RUN) {
                        break;
                    }
                }
                if (!ctx.isCancelled() && ctx.remaining > TARGET_BYTES && ctx.deleted < MAX_DELETE_PER_RUN) {
                    for (var folder : findTargetFolders(store, false)) {
                        if (ctx.isCancelled()) break;
                        cleanFolder(folder, false, ctx);
                        if (ctx.isCancelled() || ctx.remaining <= TARGET_BYTES || ctx.deleted >= MAX_DELETE_PER_RUN) {
                            break;
                        }
                    }
                }
                deleted = ctx.deleted;
                deletedTrash = ctx.deletedTrash;
                deletedSent = ctx.deletedSent;
                freed = ctx.freed;

                long after = used;
                if (deleted > 0) {
                    // 配额可用时重新读取真实占用；否则按消息大小估算
                    var again = readQuota(store);
                    after = again.used >= 0 ? again.used : Math.max(0, used - freed);
                    cleanupAt = now();
                }
                if (deleted == 0) {
                    message = "占用 " + mb(used) + " MB，已到清理条件，但「已删除/垃圾箱」「已发送」里没有可清理的邮件";
                } else if (after <= TARGET_BYTES) {
                    message = "占用 " + mb(used) + " MB → " + mb(after) + " MB，已彻底删除 " + deleted
                        + " 封（释放 " + mb(freed) + " MB）";
                } else {
                    var tail = ctx.deleted >= MAX_DELETE_PER_RUN
                        ? "（已达单次清理上限，下次检查继续）"
                        : "（可清理的文件夹已清空）";
                    message = "占用 " + mb(used) + " MB → " + mb(after) + " MB，已彻底删除 " + deleted
                        + " 封，仍高于 " + mb(TARGET_BYTES) + " MB" + tail;
                }
                if (deleted > 0) {
                    log.info("邮箱容量清理完成（{} / {}）：{}", label, maskEmail(account.getUsername()), message);
                }
                used = after;
            }

            return buildStatus(account, used, limit, quotaSupported, checkedAt, cleanupAt,
                deleted, deletedTrash, deletedSent, freed, message, logs);
        } catch (Exception error) {
            log.warn("邮箱容量检查失败（{} / {}）: {}",
                label, maskEmail(account.getUsername()), error.toString());
            return failedStatus(account, error);
        } finally {
            activeStores.remove(accountKey(account), store);
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // 关闭失败不影响结果
                }
            }
        }
    }

    /**
     * 组装状态：本次没有清理时保留上一次清理的记录（清理时间/封数/释放大小/明细日志），
     * 避免下一次例行检查把「已清理 N 封」冲掉。
     */
    private AccountStatus buildStatus(GoodnightSetting.MailAccount account,
                                      long used, long limit, boolean quotaSupported,
                                      String checkedAt, String cleanupAt,
                                      int deleted, int deletedTrash, int deletedSent, long freed,
                                      String message, List<String> logs) {
        String label = displayLabel(account);
        String host = resolveImapHost(account.getHost());
        List<String> outLogs = List.copyOf(logs);
        if (deleted == 0) {
            var prev = statuses.get(accountKey(account));
            if (prev != null && prev.lastCleanupAt() != null && !prev.lastCleanupAt().isEmpty()) {
                cleanupAt = prev.lastCleanupAt();
                deleted = prev.deletedCount();
                deletedTrash = prev.deletedTrashCount();
                deletedSent = prev.deletedSentCount();
                freed = prev.freedBytes();
                if (outLogs.isEmpty()) {
                    outLogs = prev.logs();
                }
            }
        }
        return new AccountStatus(
            account.getId(), label, account.getUsername(), host, true,
            used, limit, percent(used, limit), quotaSupported,
            checkedAt, cleanupAt, deleted, deletedTrash, deletedSent, freed,
            message, outLogs);
    }

    private AccountStatus failedStatus(GoodnightSetting.MailAccount account, Throwable error) {
        var label = displayLabel(account);
        var host = resolveImapHost(account.getHost());
        return new AccountStatus(
            account.getId(), label, account.getUsername(), host, false,
            0, DEFAULT_LIMIT_BYTES, 0, false,
            now(), "", 0, 0, 0, 0, friendlyError(error), List.of());
    }

    /** QQ / 163 等要求在连接后发送 IMAP ID，部分服务器不支持会静默忽略。 */
    private void sendImapId(Store store) {
        if (store instanceof IMAPStore imapStore) {
            try {
                imapStore.id(Map.of("name", "PluginGoodnight", "vendor", "nucma.cn"));
            } catch (Exception ignored) {
                // 服务器不支持 ID 扩展
            }
        }
    }

    // ===== 用量读取 =====

    private record QuotaInfo(long used, long limit) {
    }

    /** 通过 IMAP QUOTA 读取 STORAGE 用量（单位 KB）；不支持或失败返回 used=-1。 */
    private QuotaInfo readQuota(Store store) {
        if (!(store instanceof QuotaAwareStore aware)) {
            return new QuotaInfo(-1, -1);
        }
        Quota[] quotas = null;
        try {
            quotas = aware.getQuota("INBOX");
        } catch (Exception ignored) {
            // 部分服务器不支持 QUOTA 扩展
        }
        if (quotas == null || quotas.length == 0) {
            try {
                quotas = aware.getQuota("");
            } catch (Exception ignored) {
                // 同上
            }
        }
        if (quotas == null) {
            return new QuotaInfo(-1, -1);
        }
        long used = -1;
        long limit = -1;
        for (var quota : quotas) {
            if (quota == null || quota.resources == null) {
                continue;
            }
            for (var resource : quota.resources) {
                if (resource != null && "STORAGE".equalsIgnoreCase(resource.name) && resource.usage >= 0) {
                    // RFC 2087：STORAGE 配额单位为 1024 字节（KB）
                    used = resource.usage * 1024L;
                    if (resource.limit > 0) {
                        limit = resource.limit * 1024L;
                    }
                }
            }
        }
        return new QuotaInfo(used, limit);
    }

    /**
     * 回退方案：遍历含邮件的文件夹，累加每封邮件 SIZE。
     * 跳过 All Mail / 所有邮件等聚合视图，并按 Message-ID 去重，
     * 避免 IMAP 同一封邮件在多个文件夹里被重复计数（HALO-143）。
     */
    private long sumFolders(Store store) throws MessagingException {
        long total = 0;
        var root = store.getDefaultFolder();
        var folders = root.list("*");
        if (folders == null) {
            return 0;
        }
        var seen = new java.util.HashSet<String>();
        for (var folder : folders) {
            try {
                if ((folder.getType() & Folder.HOLDS_MESSAGES) == 0 || isAggregateFolder(folder)) {
                    continue;
                }
                total += folderSize(folder, seen);
            } catch (MessagingException ignored) {
                // 单个文件夹读不到不影响其他文件夹
            }
        }
        return total;
    }

    private static long safeUid(IMAPFolder folder, Message message) {
        try {
            return folder.getUID(message);
        } catch (Exception e) {
            return 0L;
        }
    }

    /** Gmail「所有邮件」/ QQ「全部邮件」等聚合视图与实际文件夹内容重复，统计时跳过。 */
    private static boolean isAggregateFolder(Folder folder) {
        var attrs = attributes(folder);
        if (attrs.contains("\\all")) {
            return true;
        }
        return switch (leafName(folderName(folder))) {
            case "all mail", "all messages", "all", "所有邮件", "全部邮件" -> true;
            default -> false;
        };
    }

    private long folderSize(Folder folder, java.util.Set<String> seen) throws MessagingException {
        folder.open(Folder.READ_ONLY);
        try {
            var messages = folder.getMessages();
            if (messages == null || messages.length == 0) {
                return 0;
            }
            // 只取 SIZE 与 INTERNALDATE：不再全量 fetch ENVELOPE（主题/收发件人解析开销大，HALO-143）
            var profile = new FetchProfile();
            profile.add(FetchProfile.Item.SIZE);
            profile.add("INTERNALDATE");
            if (folder instanceof IMAPFolder imapFolder) {
                imapFolder.fetch(messages, profile);
            }
            long sum = 0;
            String folderKey = folderName(folder);
            for (var message : messages) {
                String messageId = null;
                try {
                    messageId = message.getHeader("Message-ID") == null
                        ? null : String.join(" ", message.getHeader("Message-ID")).trim();
                } catch (MessagingException ignored) {
                    // 没有 Message-ID 时按文件夹+UID 与大小/日期计数
                }
                long size = message.getSize();
                long date = 0L;
                try {
                    if (message instanceof org.eclipse.angus.mail.imap.IMAPMessage imapMessage) {
                        var internal = imapMessage.getReceivedDate();
                        if (internal != null) date = internal.getTime();
                    }
                } catch (MessagingException ignored) {
                    // 服务器不返回 INTERNALDATE 时按 0 处理
                }
                // 去重键包含大小与日期，避免无 ID 或同 ID 邮件误判为同一封（HALO-143）
                String dedupKey = (messageId != null && !messageId.isEmpty()
                        ? "id:" + messageId + "|" + size + "|" + date
                        : "uid:" + folderKey + "|" + (folder instanceof IMAPFolder imapFolder
                            ? safeUid(imapFolder, message) : 0L) + "|" + size + "|" + date);
                if (!seen.add(dedupKey)) {
                    continue;
                }
                if (size > 0) {
                    sum += size;
                }
            }
            return sum;
        } finally {
            try {
                folder.close(false);
            } catch (Exception ignored) {
                // 忽略关闭异常
            }
        }
    }

    // ===== 清理 =====

    private static final class CleanContext {
        long remaining;
        int deleted;
        int deletedTrash;
        int deletedSent;
        long freed;
        final List<String> logs;
        final java.util.concurrent.atomic.AtomicBoolean cancelled;

        CleanContext(long used, List<String> logs, java.util.concurrent.atomic.AtomicBoolean cancelled) {
            this.remaining = used;
            this.logs = logs;
            this.cancelled = cancelled;
        }

        boolean isCancelled() {
            return cancelled != null && cancelled.get();
        }
    }

    /** 找出可清理的文件夹：trash=true → 已删除/垃圾箱类；false → 已发送类。 */
    private List<Folder> findTargetFolders(Store store, boolean trash) throws MessagingException {
        var result = new ArrayList<Folder>();
        var folders = store.getDefaultFolder().list("*");
        if (folders == null) {
            return result;
        }
        for (var folder : folders) {
            try {
                if ((folder.getType() & Folder.HOLDS_MESSAGES) == 0) {
                    continue;
                }
                if (trash ? isTrashOrJunk(folder) : isSent(folder)) {
                    result.add(folder);
                }
            } catch (MessagingException ignored) {
                // 单个文件夹读不到不影响其他文件夹
            }
        }
        return result;
    }

    /** 在单个文件夹内按时间从旧到新彻底删除，直到达到目标或无可删。 */
    private void cleanFolder(Folder folder, boolean trash, CleanContext ctx) {
        String name = folderName(folder);
        int deletedBefore = ctx.deleted;
        long freedBefore = ctx.freed;
        try {
            folder.open(Folder.READ_WRITE);
            try {
                var messages = folder.getMessages();
                if (messages == null || messages.length == 0) {
                    return;
                }
                var profile = new FetchProfile();
                profile.add(FetchProfile.Item.ENVELOPE);
                profile.add(FetchProfile.Item.FLAGS);
                profile.add(FetchProfile.Item.SIZE);
                profile.add(org.eclipse.angus.mail.imap.IMAPFolder.FetchProfileItem.INTERNALDATE);
                if (folder instanceof IMAPFolder imapFolder) {
                    try {
                        imapFolder.fetch(messages, profile);
                    } catch (MessagingException ignored) {
                        // 拿不到元数据时退回逐封读取
                    }
                }
                // 每封只解析一次时间再排序，避免比较器反复触发 getReceivedDate 的 IMAP 往返
                var byTime = new ArrayList<Map.Entry<Long, Message>>(messages.length);
                for (var m : messages) {
                    byTime.add(Map.entry(messageTime(m), m));
                }
                byTime.sort(Map.Entry.comparingByKey());
                var ordered = new ArrayList<Message>(byTime.size());
                for (var entry : byTime) {
                    ordered.add(entry.getValue());
                }

                var pending = new ArrayList<Message>(DELETE_BATCH);
                long pendingBytes = 0;
                for (var message : ordered) {
                    if (ctx.isCancelled() || ctx.remaining <= TARGET_BYTES
                        || ctx.deleted + pending.size() >= MAX_DELETE_PER_RUN) {
                        break;
                    }
                    long size = 0;
                    try {
                        size = Math.max(0, message.getSize());
                    } catch (MessagingException ignored) {
                        // 大小未知按 0 处理，仍会删除
                    }
                    pending.add(message);
                    pendingBytes += size;
                    ctx.remaining = Math.max(0, ctx.remaining - size);
                    if (pending.size() >= DELETE_BATCH) {
                        boolean ok = flush(folder, pending, pendingBytes, trash, ctx, name);
                        pendingBytes = 0;
                        if (!ok) {
                            break;
                        }
                    }
                }
                if (!pending.isEmpty() && !ctx.isCancelled()) {
                    flush(folder, pending, pendingBytes, trash, ctx, name);
                }
                if (ctx.isCancelled()) {
                    ctx.logs.add("清理「" + friendlyFolderLabel(name) + "」已因超时中止，剩余邮件保留");
                }
            } finally {
                try {
                    folder.close(false);
                } catch (Exception ignored) {
                    // 忽略关闭异常
                }
            }
        } catch (MessagingException error) {
            ctx.logs.add("清理「" + name + "」失败：" + shortMessage(error.getMessage() == null ? error.toString() : error.getMessage()));
            log.warn("邮箱文件夹清理失败（{}）: {}", name, error.toString());
        }
        int deletedHere = ctx.deleted - deletedBefore;
        if (deletedHere > 0) {
            ctx.logs.add("「" + friendlyFolderLabel(name) + "」彻底删除 " + deletedHere + " 封，释放 "
                + mb(ctx.freed - freedBefore) + " MB");
        }
    }

    /** 后台日志里把常见英文文件夹名显示成中文，看不懂的保留原名。 */
    private static String friendlyFolderLabel(String raw) {
        var leaf = leafName(raw);
        return switch (leaf) {
            case "sent", "sent messages", "sent items", "sent mail" -> "已发送";
            case "deleted", "deleted messages", "deleted items" -> "已删除";
            case "trash", "trash messages" -> "垃圾箱（已删除）";
            case "junk", "junk mail", "junk e-mail", "spam" -> "垃圾箱（垃圾邮件）";
            default -> raw == null ? "" : raw;
        };
    }

    /**
     * 把一批邮件打上 \Deleted 并立即 EXPUNGE。失败时把预扣的空间估算加回去。
     *
     * @return true=成功，false=失败
     */
    private boolean flush(Folder folder, List<Message> pending, long pendingBytes,
                          boolean trash, CleanContext ctx, String folderLabel) {
        if (ctx.isCancelled()) {
            // 超时后绝不再下发 EXPUNGE，避免界面已显示结束而后台继续删信
            ctx.remaining += pendingBytes;
            pending.clear();
            return false;
        }
        var batch = pending.toArray(new Message[0]);
        try {
            folder.setFlags(batch, new Flags(Flags.Flag.DELETED), true);
            if (folder instanceof IMAPFolder imapFolder) {
                imapFolder.expunge(batch);
            } else {
                folder.expunge();
            }
            ctx.deleted += batch.length;
            if (trash) {
                ctx.deletedTrash += batch.length;
            } else {
                ctx.deletedSent += batch.length;
            }
            ctx.freed += pendingBytes;
            return true;
        } catch (MessagingException error) {
            ctx.remaining += pendingBytes;
            ctx.logs.add("在「" + folderLabel + "」彻底删除失败：" + shortMessage(error.getMessage() == null ? error.toString() : error.getMessage()));
            log.warn("邮箱邮件彻底删除失败（{}）: {}", folderLabel, error.toString());
            return false;
        } finally {
            pending.clear();
        }
    }

    private static long messageTime(Message message) {
        try {
            Date sent = message.getSentDate();
            if (sent != null) {
                return sent.getTime();
            }
        } catch (Exception ignored) {
            // 日期头缺失或格式错误
        }
        try {
            Date received = message.getReceivedDate();
            if (received != null) {
                return received.getTime();
            }
        } catch (Exception ignored) {
            // 忽略
        }
        return Long.MAX_VALUE;
    }

    // ===== 文件夹识别 =====

    /** SPECIAL-USE 白名单（RFC 6154）：服务器声明了特殊用途时一律以属性为准，不按名称误判自动清理（HALO-143）。 */
    private static final java.util.Set<String> SPECIAL_USE_ATTRS = java.util.Set.of(
        "\\trash", "\\junk", "\\sent", "\\inbox", "\\drafts", "\\archive", "\\flagged", "\\important", "\\all");

    private static boolean hasSpecialUse(String attrs) {
        if (attrs == null || attrs.isBlank()) return false;
        for (var token : attrs.split("\\s+")) {
            if (SPECIAL_USE_ATTRS.contains(token.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTrashOrJunk(Folder folder) {
        var attrs = attributes(folder);
        if (attrs.contains("\\trash") || attrs.contains("\\junk")) {
            return true;
        }
        if (hasSpecialUse(attrs)) {
            return false;
        }
        return isTrashOrJunkName(folderName(folder));
    }

    private static boolean isSent(Folder folder) {
        var attrs = attributes(folder);
        if (attrs.contains("\\sent")) {
            return true;
        }
        if (hasSpecialUse(attrs)) {
            return false;
        }
        return isSentName(folderName(folder));
    }

    /**
     * 按文件夹名识别「已删除 / 垃圾箱」（兼容 QQ、163、Gmail 等中英文命名）。
     * 只匹配标准名（含末段，如 INBOX/Deleted Messages），避免误删用户自建的相似名称文件夹。
     */
    static boolean isTrashOrJunkName(String rawName) {
        if (!allowedNameFallbackRoot(rawName)) {
            return false;
        }
        return switch (leafName(rawName)) {
            case "trash", "trash messages", "deleted", "deleted messages", "deleted items",
                 "junk", "junk mail", "junk e-mail", "spam",
                 "已删除", "已删除邮件", "垃圾箱", "垃圾邮件", "废件箱", "废纸篓" -> true;
            default -> false;
        };
    }

    /** 按文件夹名识别「已发送」（只匹配标准已发送名，绝不匹配收件箱、草稿箱或自建 sent 前缀文件夹）。 */
    static boolean isSentName(String rawName) {
        if (!allowedNameFallbackRoot(rawName)) {
            return false;
        }
        return switch (leafName(rawName)) {
            case "sent", "sent messages", "sent items", "sent mail", "已发送", "已发送邮件" -> true;
            default -> false;
        };
    }

    /**
     * 无 SPECIAL-USE 时的名称兜底只允许恰好两段标准路径（可选 [Gmail] / INBOX 前缀 + 一个标准末段名），
     * 防止「[Gmail]/子目录/Trash」「INBOX/项目/Trash」「项目.Trash」被误判为可自动清理文件夹（HALO-143）。
     */
    private static boolean allowedNameFallbackRoot(String rawName) {
        if (rawName == null) {
            return false;
        }
        var s = rawName.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("[gmail]/")) {
            s = s.substring("[gmail]/".length());
        } else if (s.startsWith("inbox/")) {
            s = s.substring("inbox/".length());
        } else if (s.startsWith("inbox.")) {
            s = s.substring("inbox.".length());
        }
        return !s.isEmpty() && s.indexOf('/') < 0 && s.indexOf('.') < 0;
    }

    /** 取层级路径的最后一段小写名：处理 INBOX/已发送、[Gmail]/Trash、INBOX.Sent Messages。 */
    private static String leafName(String rawName) {
        if (rawName == null) {
            return "";
        }
        var s = rawName.trim().toLowerCase(Locale.ROOT);
        var slash = s.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < s.length()) {
            s = s.substring(slash + 1);
        }
        // 仅对 INBOX.* 层级做点号拆分；my.sent / school.trash 这类自建点号文件夹
        // 必须整体参与判定，避免被误判为「已发送 / 垃圾箱」而自动清理。
        if (s.startsWith("inbox.")) {
            s = s.substring(6);
        }
        return s.trim();
    }

    private static String attributes(Folder folder) {
        if (folder instanceof IMAPFolder imapFolder) {
            try {
                var attrs = imapFolder.getAttributes();
                if (attrs != null) {
                    return String.join(" ", attrs).toLowerCase(Locale.ROOT);
                }
            } catch (Exception ignored) {
                // 拿不到属性时退回按名称匹配
            }
        }
        return "";
    }

    private static String folderName(Folder folder) {
        try {
            var full = folder.getFullName();
            return full == null ? "" : full;
        } catch (Exception ignored) {
            return "";
        }
    }

    // ===== 工具 =====

    /** SMTP 主机推导 IMAP 主机：smtp.qq.com → imap.qq.com；其他保持原地址。 */
    static String resolveImapHost(String smtpHost) {
        var host = smtpHost == null ? "" : smtpHost.trim();
        var lower = host.toLowerCase(Locale.ROOT);
        if (lower.startsWith("smtp.")) {
            return "imap." + host.substring(5);
        }
        if (lower.contains("smtp")) {
            return host.replaceFirst("(?i)smtp", "imap");
        }
        return host;
    }

    private static String accountKey(GoodnightSetting.MailAccount account) {
        if (account.getId() != null && !account.getId().isBlank()) {
            return account.getId().trim();
        }
        return account.getUsername() == null ? "" : account.getUsername().trim();
    }

    private static String displayLabel(GoodnightSetting.MailAccount account) {
        if (account.getLabel() != null && !account.getLabel().isBlank()) {
            return account.getLabel().trim();
        }
        return account.getUsername() == null ? "未命名账号" : account.getUsername().trim();
    }

    private static String friendlyError(Throwable error) {
        if (isTimeoutError(error)) {
            return "检查超时：请稍后重试，或确认邮箱可正常登录 IMAP";
        }
        return "检查失败：" + shortMessage(friendlyReason(error));
    }

    /** 纯原因描述（不带「检查失败」前缀），供删除日志与删除结果拼接，避免「删除失败：检查失败：」双前缀。 */
    static String friendlyReason(Throwable error) {
        var cursor = error;
        var last = error;
        while (cursor != null) {
            last = cursor;
            if (cursor instanceof AuthenticationFailedException) {
                return "IMAP 登录失败：授权码错误，或邮箱未开启 IMAP 服务";
            }
            if (cursor instanceof java.util.concurrent.TimeoutException) {
                return "操作超时：服务器响应过慢";
            }
            cursor = cursor == cursor.getCause() ? null : cursor.getCause();
        }
        var message = last.getMessage();
        if (message == null || message.isBlank()) {
            message = last.getClass().getSimpleName();
        }
        return shortMessage(message);
    }

    private static boolean isTimeoutError(Throwable error) {
        var cursor = error;
        while (cursor != null) {
            if (cursor instanceof java.util.concurrent.TimeoutException
                || cursor.getClass().getName().contains("Timeout")) {
                return true;
            }
            cursor = cursor == cursor.getCause() ? null : cursor.getCause();
        }
        return false;
    }

    private static String shortMessage(String message) {
        if (message == null) {
            return "";
        }
        var text = message.replace('\n', ' ').replace('\r', ' ').trim();
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / (double) MB);
    }

    private static int percent(long used, long limit) {
        if (limit <= 0 || used <= 0) {
            return 0;
        }
        return (int) Math.max(0, Math.min(100, Math.round(used * 100.0 / limit)));
    }

    private static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return "";
        }
        var value = email.trim();
        var at = value.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        var name = value.substring(0, at);
        var keep = Math.min(2, name.length());
        return name.substring(0, keep) + "***" + value.substring(at);
    }

    private static String now() {
        return FORMATTER.format(ZonedDateTime.now());
    }
}
