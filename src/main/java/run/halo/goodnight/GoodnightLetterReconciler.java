package run.halo.goodnight;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;

/**
 * 多条独立定时发信任务控制器：每条 {@link GoodnightLetter} 各自按 sendAt 定点发一次。
 *
 * <p>防重复与稳定性硬约束（线上故障修复版）：
 * <ul>
 *   <li>任何写库前先外置大正文（offload），保证 7MB 巨行第一次状态更新即瘦身成小引用行，不再触发 R2DBC OOM。</li>
 *   <li>错过 sendAt 超过 10 分钟且非锁冲突重试中的任务绝不自动补跑（升级插件不触发历史第 5 波重复发送）。</li>
 *   <li>任何 OutOfMemoryError / RuntimeException 都在本控制器内捕获，绝不抛回 Halo DefaultController
 *       触发秒级 re-enqueue 死循环；发送中断只停用并引导走「失败补发」。</li>
 *   <li>sending=true 卡死超过 8 小时自动按中断恢复，避免状态永久锁死。</li>
 * </ul>
 */
@Slf4j
@Component
public class GoodnightLetterReconciler implements Reconciler<Reconciler.Request> {

    static final ZoneId ZONE_ID = ZoneId.of("Asia/Shanghai");
    static final Duration MAX_LATE_AUTO = Duration.ofMinutes(10);
    /** 锁冲突重试最长持续时间：超过则停止自动重试，避免无限推迟。 */
    static final Duration MAX_LOCK_RETRY_WINDOW = Duration.ofMinutes(30);
    /** 单次发送阻塞上限（略大于邮件服务 6 小时整批超时）。 */
    /** 略大于批量发信 6 小时整批超时，大名单不会被外层提前取消；逐封即时落库保证已发记录不丢。 */
    static final Duration SEND_TIMEOUT = Duration.ofHours(7);
    /** sending 状态卡死阈值：大名单发送可能超过 90 分钟，阈值放宽到 8 小时避免误判。 */
    static final Duration SENDING_STALE = Duration.ofHours(8);
    static final String LOCK_RETRY_FLAG = "锁冲突推迟重试";
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final ExtensionClient client;
    private final GoodnightSendExecutor executor;
    private final GoodnightLetterBodyStore bodyStore;

    public GoodnightLetterReconciler(ExtensionClient client, GoodnightSendExecutor executor,
                                     GoodnightLetterBodyStore bodyStore) {
        this.client = client;
        this.executor = executor;
        this.bodyStore = bodyStore;
    }

    @Override
    public Result reconcile(Request request) {
        try {
            return client.fetch(GoodnightLetter.class, request.name())
                .map(this::reconcileOneGuarded)
                .orElseGet(Result::doNotRetry);
        } catch (Throwable error) {
            // 最后一道防线：绝不把 OOM 或任何未预期异常抛给 Halo 控制器框架造成立即重新入队
            log.error("定时晚安信[{}]协调器外层异常，已拦截防框架重入队: {}", request.name(), error.toString());
            return Result.doNotRetry();
        }
    }

    private Result reconcileOneGuarded(GoodnightLetter letter) {
        try {
            return reconcileOne(letter);
        } catch (OutOfMemoryError error) {
            String name = letter.getMetadata() == null ? "" : letter.getMetadata().getName();
            log.error("定时晚安信[{}]执行 OOM，已拦截并停用自动任务", name, error);
            if (name != null && !name.isBlank()) {
                markAbortedSafely(name, "任务协调内存异常已停止自动重试（请用失败补发核对后补发）：" + briefError(error));
            }
            executor.invalidatePreviewCache();
            return Result.doNotRetry();
        } catch (Throwable error) {
            // 非致命异常不永久停用任务：稍后重试（超过迟到护栏后会自动暂停）
            String name = letter.getMetadata() == null ? "" : letter.getMetadata().getName();
            log.error("定时晚安信[{}]协调异常，稍后重试: {}", name, error.toString(), error);
            executor.invalidatePreviewCache();
            return new Result(true, Duration.ofMinutes(1));
        }
    }

    private Result reconcileOne(GoodnightLetter letter) {
        if (ExtensionUtil.isDeleted(letter)) {
            executor.invalidatePreviewCache();
            return Result.doNotRetry();
        }
        var spec = letter.getSpec();
        if (spec == null) {
            return Result.doNotRetry();
        }
        var status = ensureStatus(letter);
        var now = Instant.now();

        // 正在发送中：短轮询等待完成；超过 8 小时视为进程中断卡死，安全恢复并停用防重发
        if (status.isSending()) {
            Instant since = parseInstant(status.getSendingSince());
            if (since == null) {
                status.setSendingSince(now.toString());
                safeUpdate(letter);
                return new Result(true, Duration.ofMinutes(1));
            }
            if (Duration.between(since, now).compareTo(SENDING_STALE) >= 0) {
                status.setSending(false);
                status.setSendingSince(null);
                status.setLastRunAt(now.toString());
                status.setNextRunAt(null);
                status.setSent(true);
                spec.setEnabled(false);
                status.setMessage("上次发送中断超过 8 小时未完成，已停用以防重复投递；请核对后用失败补发");
                safeUpdate(letter);
                log.warn("定时晚安信[{}] sending 状态超过 8 小时未释放，已按中断停用", spec.getTitle());
                return Result.doNotRetry();
            }
            return new Result(true, Duration.ofMinutes(1));
        }

        if (!spec.isEnabled() || status.isSent()) {
            var defaultMsg = status.isSent() ? "已发送" : "定时任务已停用";
            // 保留错时暂停/手动暂停时写入的具体原因说明，不在下一轮 reconcile 覆盖成笼统提示
            boolean keepCustom = !status.isSent()
                && status.getMessage() != null && !status.getMessage().isBlank()
                && !"等待指定时间发送".equals(status.getMessage())
                && status.getNextRunAt() == null;
            var message = keepCustom ? status.getMessage() : defaultMsg;
            if (status.getNextRunAt() != null || !message.equals(status.getMessage())) {
                status.setNextRunAt(null);
                status.setMessage(message);
                safeUpdate(letter);
            }
            return Result.doNotRetry();
        }

        Instant due;
        try {
            var local = LocalDateTime.parse(spec.getSendAt() == null ? "" : spec.getSendAt().trim(),
                FORMATTER);
            due = local.atZone(ZONE_ID).toInstant();
        } catch (DateTimeParseException e) {
            if (!"发送时间格式无效".equals(status.getMessage())) {
                status.setNextRunAt(null);
                status.setMessage("发送时间格式无效，应为 yyyy-MM-ddTHH:mm");
                safeUpdate(letter);
            }
            return Result.doNotRetry();
        }

        if (due.isAfter(now)) {
            var dueIso = due.toString();
            if (!Objects.equals(status.getNextRunAt(), dueIso)) {
                status.setNextRunAt(dueIso);
                status.setMessage("等待指定时间发送");
                safeUpdate(letter);
            }
            return requeueAt(now, due);
        }

        // 防重护栏 1：同一时段已经执行过（有 lastRunAt >= due）绝不重跑
        Instant lastRun = parseInstant(status.getLastRunAt());
        if (lastRun != null && !lastRun.isBefore(due)) {
            status.setLastRunAt(lastRun.toString());
            status.setNextRunAt(null);
            status.setSent(true);
            status.setMessage("该发送时段已执行过（防重复保护），不再自动重跑；如需补发请用失败补发");
            spec.setEnabled(false);
            safeUpdate(letter);
            return Result.doNotRetry();
        }

        // 防重护栏 2：错过计划时间超 10 分钟且非锁冲突正在重试中，绝不自动补跑（升级不触发第 5 波）
        boolean lockRetrying = status.getMessage() != null
            && status.getMessage().contains(LOCK_RETRY_FLAG);
        Duration lateBy = Duration.between(due, now);
        boolean lockRetryExpired = lockRetrying && lateBy.compareTo(MAX_LOCK_RETRY_WINDOW) > 0;
        if (lateBy.compareTo(MAX_LATE_AUTO) > 0 && (!lockRetrying || lockRetryExpired)) {
            status.setSending(false);
            status.setSendingSince(null);
            status.setNextRunAt(null);
            status.setMessage(lockRetryExpired
                ? "因发信锁持续占用超过 30 分钟未执行，已暂停自动发送；请核对后使用「失败补发」或手动立即发送"
                : "已超过计划发送时间 10 分钟未执行，为防止重复投递已暂停自动发送（正文已瘦身保护）；"
                    + "请核对实际收件情况后使用「失败补发」，或手动点击立即发送");
            spec.setEnabled(false);
            safeUpdate(letter);
            log.warn("定时晚安信[{}]错过 sendAt 超过 10 分钟，已暂停自动补跑以防重复发送", spec.getTitle());
            return Result.doNotRetry();
        }

        // 正常到点（距计划时间 ≤10 分钟）：先落库抢占 sending=true，再执行发送
        var name = letter.getMetadata() == null ? null : letter.getMetadata().getName();
        if (name == null || !claimSending(name)) {
            // 抢占冲突不直接丢弃：30 秒后再检查（若已被停用/标已发会走上面分支退出）
            return new Result(true, Duration.ofSeconds(30));
        }

        try {
            var fresh = client.fetch(GoodnightLetter.class, name).orElse(letter);
            // 不在 subscribeOn 线程上订阅：Reactor 把 OOM 当致命错误同步抛出，
            // 若发生在调度线程会丢失给订阅方，导致 block() 一直等到超时。
            var result = executor.sendLetter(fresh).block(SEND_TIMEOUT);
            var sent = result == null ? 0 : result.sent();
            var failed = result == null ? 0 : result.failed();
            updateFresh(name, target -> {
                var st = ensureStatus(target);
                st.setSending(false);
                st.setSendingSince(null);
                st.setLastRunAt(now.toString());
                st.setNextRunAt(null);
                st.setLastSentCount(sent);
                st.setLastFailedCount(failed);
                st.setSent(true);
                st.setMessage("发送成功 " + sent + " 封，失败 " + failed + " 封（已自动停用）");
                if (target.getSpec() != null) target.getSpec().setEnabled(false);
            });
            executor.invalidatePreviewCache();
            log.info("定时晚安信[{}]发送完成：成功 {}，失败 {}", spec.getTitle(), sent, failed);
        } catch (SendLockBusyException lockConflict) {
            // 全局发信锁被占用：本次尚未发出任何邮件，释放 sending 并 1 分钟后重试（带锁重试标识）
            updateFresh(name, target -> {
                var st = ensureStatus(target);
                st.setSending(false);
                st.setSendingSince(null);
                st.setNextRunAt(now.plusSeconds(60).toString());
                st.setMessage("已有其他发信任务进行中（" + LOCK_RETRY_FLAG + "），1 分钟后自动重试");
            });
            log.warn("定时晚安信[{}]因全局发信锁占用推迟 1 分钟重试", spec.getTitle());
            return new Result(true, Duration.ofMinutes(1));
        } catch (OutOfMemoryError | RuntimeException error) {
            if (hasTimeoutCause(error)) {
                log.warn("定时晚安信[{}]等待发信结果超时，底层可能仍在发送，已停止自动重试", spec.getTitle(), error);
                markAbortedSafely(name, "发信等待超时，底层批次可能仍在发送（已停止自动重试防重复，请核对发信记录）");
                return Result.doNotRetry();
            }
            log.error("定时晚安信[{}]异常中断（含 OOM），已停止自动重试防重复投递", spec.getTitle(), error);
            markAbortedSafely(name, "发送异常中断（已停止自动重试以防重复投递，请核对失败名单后用失败补发）："
                + briefError(error));
        }
        return Result.doNotRetry();
    }

    private static boolean hasTimeoutCause(Throwable error) {
        Throwable cursor = error;
        while (cursor != null) {
            if (cursor instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void markAbortedSafely(String name, String message) {
        var now = Instant.now();
        updateFresh(name, target -> {
            var st = ensureStatus(target);
            st.setSending(false);
            st.setSendingSince(null);
            st.setLastRunAt(now.toString());
            st.setNextRunAt(null);
            st.setSent(true);
            st.setMessage(message);
            if (target.getSpec() != null) target.getSpec().setEnabled(false);
        });
    }

    private boolean claimSending(String name) {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                var freshOpt = client.fetch(GoodnightLetter.class, name);
                if (freshOpt.isEmpty()) return false;
                var fresh = freshOpt.get();
                if (ExtensionUtil.isDeleted(fresh)) return false;
                var spec = fresh.getSpec();
                var st = ensureStatus(fresh);
                if (spec == null || !spec.isEnabled() || st.isSent() || st.isSending()) {
                    return false;
                }
                // 抢占前复检 sendAt：配置可能已被并发修改/延后/取消
                var due = parseDue(spec.getSendAt());
                var now = Instant.now();
                if (due == null || now.isBefore(due)) {
                    return false;
                }
                boolean lockRetry = st.getMessage() != null && st.getMessage().contains(LOCK_RETRY_FLAG);
                var maxLate = lockRetry ? MAX_LOCK_RETRY_WINDOW : MAX_LATE_AUTO;
                if (Duration.between(due, now).compareTo(maxLate) > 0) {
                    return false;
                }
                var claimTs = now.toString();
                st.setSending(true);
                st.setSendingSince(claimTs);
                st.setMessage("定时到点，正在发送（防重复保护中）");
                bodyStore.offload(fresh);
                try {
                    client.update(fresh);
                    return true;
                } catch (Throwable updateError) {
                    // 写入可能已成功但响应报错：复核最新状态，确认本次抢占已落库就继续发送，
                    // 避免卡在 sending 状态 8 小时。
                    var verify = client.fetch(GoodnightLetter.class, name).orElse(null);
                    if (verify != null && verify.getStatus() != null
                        && verify.getStatus().isSending()
                        && claimTs.equals(verify.getStatus().getSendingSince())) {
                        log.warn("定时晚安信[{}]抢占写入响应异常但已确认落库，继续发送", name);
                        return true;
                    }
                    throw updateError;
                }
            } catch (Throwable conflict) {
                log.warn("定时晚安信[{}]抢占 sending 第 {} 次失败: {}", name, attempt + 1, conflict.toString());
            }
        }
        return false;
    }

    /**
     * 字段级合并写回：只更新 status 与「停用」标记，不拿旧快照整包覆盖并发编辑的正文/标题/收件配置（HALO-028）。
     */
    private void safeUpdate(GoodnightLetter letter) {
        var name = letter.getMetadata() == null ? null : letter.getMetadata().getName();
        if (name == null || name.isBlank()) {
            return;
        }
        var desiredStatus = letter.getStatus();
        boolean desiredDisable = letter.getSpec() != null && !letter.getSpec().isEnabled();
        updateFresh(name, fresh -> {
            if (fresh.getSpec() != null && desiredDisable) {
                fresh.getSpec().setEnabled(false);
            }
            if (desiredStatus != null) {
                var st = ensureStatus(fresh);
                st.setSent(desiredStatus.isSent());
                st.setSending(desiredStatus.isSending());
                st.setSendingSince(desiredStatus.getSendingSince());
                st.setLastRunAt(desiredStatus.getLastRunAt());
                st.setNextRunAt(desiredStatus.getNextRunAt());
                st.setLastSentCount(desiredStatus.getLastSentCount());
                st.setLastFailedCount(desiredStatus.getLastFailedCount());
                st.setMessage(desiredStatus.getMessage());
            }
        });
    }

    private void updateFresh(String name, Consumer<GoodnightLetter> editor) {
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                var freshOpt = client.fetch(GoodnightLetter.class, name);
                if (freshOpt.isEmpty()) return;
                var fresh = freshOpt.get();
                editor.accept(fresh);
                bodyStore.offload(fresh);
                client.update(fresh);
                return;
            } catch (Throwable conflict) {
                log.warn("定时晚安信[{}]状态写回第 {} 次异常: {}", name, attempt + 1, conflict.toString());
            }
        }
        log.warn("定时晚安信[{}]状态写回多次冲突/异常，未写回", name);
    }

    private static GoodnightLetter.Status ensureStatus(GoodnightLetter letter) {
        var st = letter.getStatus();
        if (st == null) {
            st = new GoodnightLetter.Status();
            letter.setStatus(st);
        }
        return st;
    }

    private static Instant parseDue(String sendAt) {
        if (sendAt == null || sendAt.isBlank()) return null;
        try {
            return LocalDateTime.parse(sendAt.trim(), FORMATTER).atZone(ZONE_ID).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String briefError(Throwable error) {
        var msg = error.getMessage() == null ? error.toString() : error.getMessage();
        return msg.length() > 120 ? msg.substring(0, 120) : msg;
    }

    private static Result requeueAt(Instant now, Instant next) {
        var delay = Duration.between(now, next);
        if (delay.isNegative() || delay.isZero()) {
            delay = Duration.ofSeconds(1);
        }
        return new Result(true, delay);
    }

    @Override
    public Controller setupWith(ControllerBuilder builder) {
        return builder.extension(new GoodnightLetter()).workerCount(2).build();
    }
}
