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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 发信邮箱容量自动清理。
 *
 * <p>QQ 等邮箱总容量约 1 GB，满了之后无法再发信。这里每 6 小时通过 IMAP 检查一次
 * 所有启用的发信邮箱：占用超过 {@link #THRESHOLD_BYTES}（900 MB）时，按时间从旧到新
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
    /** 每批删除多少封后执行一次 EXPUNGE。 */
    static final int DELETE_BATCH = 50;
    /** 单次检查单个账号最多彻底删除多少封，防止异常情况下无限删。 */
    static final int MAX_DELETE_PER_RUN = 4000;

    private static final DateTimeFormatter FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private final GoodnightSettingStore settingStore;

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
    /** 每个账号一把锁：定时检查、手动清理、发信期清理可能同时触发，串行访问同一账号。 */
    private final Map<String, Object> accountLocks = new ConcurrentHashMap<>();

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
        var list = statuses.values().stream()
            .sorted(Comparator.comparing(s -> s.label() == null ? "" : s.label()))
            .toList();
        return new StatusView(running.get(), currentAccountLabel, THRESHOLD_BYTES, TARGET_BYTES, lastRunAt, list);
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
        return settingStore.get()
            .flatMap(cfg -> {
                boolean single = accountId != null && !accountId.isBlank();
                if (single) {
                    // 手动清理单个账号：不受 SMTP 总开关影响（方便随时测试），但把找不到/停用/未填全的原因直接显示出来
                    var targetId = accountId.trim();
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
                var accounts = SmtpMailService.usableAccounts(cfg.getMailAccounts());
                if (!cfg.isSmtpEnabled() || accounts.isEmpty()) {
                    return Mono.empty();
                }
                var keys = accounts.stream()
                    .map(MailboxCleanupService::accountKey)
                    .collect(Collectors.toSet());
                statuses.keySet().retainAll(keys);
                return runAccounts(accounts, kind);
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
                return Mono.fromCallable(() -> checkAndClean(account, kind, 0))
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(ACCOUNT_TIMEOUT)
                    .doOnNext(status -> statuses.put(accountKey(account), status))
                    .onErrorResume(error -> {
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

    // ===== 配合晚安计划群发：发信前/发信中保证空间 =====

    /**
     * 发信前调用：按估算大小检查，若这封发出去会让占用接近 900MB，先彻底清理「已删除/垃圾箱」
     * 与「已发送」再发。很小的邮件直接跳过，避免每封都连 IMAP。
     *
     * <p>永不抛错阻塞发信：检查/清理失败只记日志，本次发信照常尝试。</p>
     */
    public Mono<Void> prepareSend(GoodnightSetting.MailAccount account, long estimatedBytes) {
        if (account == null || estimatedBytes < MAIL_TRACK_MIN_BYTES) {
            return Mono.empty();
        }
        return Mono.fromRunnable(() -> {
            try {
                prepareSendBlocking(account, estimatedBytes);
            } catch (Exception error) {
                log.warn("发信前邮箱容量检查失败（{} / {}）: {}",
                    displayLabel(account), maskEmail(account.getUsername()), error.toString());
            }
        }).subscribeOn(Schedulers.boundedElastic())
            .timeout(Duration.ofSeconds(90))
            .onErrorResume(error -> {
                log.warn("发信前邮箱容量检查超时/异常，继续发信（{}）: {}",
                    maskEmail(account.getUsername()), error.toString());
                return Mono.empty();
            })
            .then();
    }

    private void prepareSendBlocking(GoodnightSetting.MailAccount account, long estimatedBytes) {
        var key = accountKey(account);
        var tracker = trackers.computeIfAbsent(key, k -> new SendTracker());
        long nowMs = System.currentTimeMillis();
        synchronized (lockFor(key)) {
            if (nowMs < tracker.failBackoffUntil) {
                return;
            }
            boolean fresh = tracker.known && nowMs - tracker.lastSendAt <= SEND_TRACK_TTL_MS;
            if (fresh && tracker.estimatedUsed + estimatedBytes < SEND_CLEAN_TRIGGER_BYTES) {
                return;
            }
            // 估算接近水位（或估算未知/过期）：读一次真实占用，必要时先清到 200MB 以下
            var status = checkAndClean(account, KIND_SEND, estimatedBytes);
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
        }
    }

    /** 一封邮件发送成功后累加估算占用（纯内存，不连网）。 */
    public void noteSent(GoodnightSetting.MailAccount account, long estimatedBytes) {
        if (account == null || estimatedBytes < MAIL_TRACK_MIN_BYTES) {
            return;
        }
        var tracker = trackers.computeIfAbsent(accountKey(account), k -> new SendTracker());
        long nowMs = System.currentTimeMillis();
        synchronized (lockFor(accountKey(account))) {
            if (!tracker.known || nowMs - tracker.lastSendAt > SEND_TRACK_TTL_MS) {
                // 期间没有读过配额，不凭旧值估算；下次发信前会重新读取
                tracker.known = false;
                tracker.lastSendAt = nowMs;
                return;
            }
            tracker.estimatedUsed += estimatedBytes;
            tracker.lastSendAt = nowMs;
        }
    }

    private Object lockFor(String key) {
        return accountLocks.computeIfAbsent(key, k -> new Object());
    }

    // ===== 连接与检查 =====

    /**
     * 检查单个账号：读用量，达到清理条件则彻底删除。阻塞调用，由调用方放到 boundedElastic。
     *
     * @param kind      KIND_CHECK（超 900MB 才清）/ KIND_FORCE（超 200MB 就清）/ KIND_SEND（发信前）
     * @param sendBytes 发信前检查时为这封邮件预留的估算大小，其他场景传 0
     */
    private AccountStatus checkAndClean(GoodnightSetting.MailAccount account, int kind, long sendBytes) {
        synchronized (lockFor(accountKey(account))) {
            return checkAndCleanLocked(account, kind, sendBytes);
        }
    }

    private AccountStatus checkAndCleanLocked(GoodnightSetting.MailAccount account, int kind, long sendBytes) {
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
            if (ssl) {
                props.put(prefix + "ssl.enable", "true");
            } else {
                props.put(prefix + "starttls.enable", "true");
            }
            var session = Session.getInstance(props);
            store = session.getStore(protocol);
            store.connect(host, port, account.getUsername().trim(), account.getPassword().trim());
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
                var ctx = new CleanContext(used, logs);
                for (var folder : findTargetFolders(store, true)) {
                    cleanFolder(folder, true, ctx);
                    if (ctx.remaining <= TARGET_BYTES || ctx.deleted >= MAX_DELETE_PER_RUN) {
                        break;
                    }
                }
                if (ctx.remaining > TARGET_BYTES && ctx.deleted < MAX_DELETE_PER_RUN) {
                    for (var folder : findTargetFolders(store, false)) {
                        cleanFolder(folder, false, ctx);
                        if (ctx.remaining <= TARGET_BYTES || ctx.deleted >= MAX_DELETE_PER_RUN) {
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

    /** 回退方案：遍历所有含邮件的文件夹，累加每封邮件 SIZE。 */
    private long sumFolders(Store store) throws MessagingException {
        long total = 0;
        var root = store.getDefaultFolder();
        var folders = root.list("*");
        if (folders == null) {
            return 0;
        }
        for (var folder : folders) {
            try {
                if ((folder.getType() & Folder.HOLDS_MESSAGES) == 0) {
                    continue;
                }
                total += folderSize(folder);
            } catch (MessagingException ignored) {
                // 单个文件夹读不到不影响其他文件夹
            }
        }
        return total;
    }

    private long folderSize(Folder folder) throws MessagingException {
        folder.open(Folder.READ_ONLY);
        try {
            var messages = folder.getMessages();
            if (messages == null || messages.length == 0) {
                return 0;
            }
            var profile = new FetchProfile();
            profile.add(FetchProfile.Item.SIZE);
            if (folder instanceof IMAPFolder imapFolder) {
                imapFolder.fetch(messages, profile);
            }
            long sum = 0;
            for (var message : messages) {
                long size = message.getSize();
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

        CleanContext(long used, List<String> logs) {
            this.remaining = used;
            this.logs = logs;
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
                    if (ctx.remaining <= TARGET_BYTES || ctx.deleted + pending.size() >= MAX_DELETE_PER_RUN) {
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
                if (!pending.isEmpty()) {
                    flush(folder, pending, pendingBytes, trash, ctx, name);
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

    private static boolean isTrashOrJunk(Folder folder) {
        var attrs = attributes(folder);
        if (attrs.contains("\\trash") || attrs.contains("\\junk")) {
            return true;
        }
        return isTrashOrJunkName(folderName(folder));
    }

    private static boolean isSent(Folder folder) {
        var attrs = attributes(folder);
        if (attrs.contains("\\sent")) {
            return true;
        }
        return isSentName(folderName(folder));
    }

    /**
     * 按文件夹名识别「已删除 / 垃圾箱」（兼容 QQ、163、Gmail 等中英文命名）。
     * 只匹配标准名（含末段，如 INBOX/Deleted Messages），避免误删用户自建的相似名称文件夹。
     */
    static boolean isTrashOrJunkName(String rawName) {
        return switch (leafName(rawName)) {
            case "trash", "trash messages", "deleted", "deleted messages", "deleted items",
                 "junk", "junk mail", "junk e-mail", "spam",
                 "已删除", "已删除邮件", "垃圾箱", "垃圾邮件", "废件箱", "废纸篓" -> true;
            default -> false;
        };
    }

    /** 按文件夹名识别「已发送」（只匹配标准已发送名，绝不匹配收件箱、草稿箱或自建 sent 前缀文件夹）。 */
    static boolean isSentName(String rawName) {
        return switch (leafName(rawName)) {
            case "sent", "sent messages", "sent items", "sent mail", "已发送", "已发送邮件" -> true;
            default -> false;
        };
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
        var dot = s.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < s.length()) {
            s = s.substring(dot + 1);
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
        var cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        if (error instanceof AuthenticationFailedException || cause instanceof AuthenticationFailedException) {
            return "IMAP 登录失败：授权码错误，或邮箱未开启 IMAP 服务";
        }
        if (error instanceof java.util.concurrent.TimeoutException) {
            return "检查超时：请稍后重试，或确认邮箱可正常登录 IMAP";
        }
        var message = cause.getMessage();
        if (message == null || message.isBlank()) {
            message = cause.getClass().getSimpleName();
        }
        return "检查失败：" + shortMessage(message);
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
