package run.halo.goodnight;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;

/**
 * 定时发信控制器：按 GoodnightSchedule.spec.cron 计算下次执行时间，
 * 到点调用 {@link GoodnightSendExecutor} 批量发信，并把执行结果写回 status。
 *
 * <p>采用 Halo Reconciler 的 requeueAt 机制（与成员插件的 CronMemberSubmitReconciler 一致），
 * 不使用 Spring @Scheduled——插件 reload 时控制器会重新拉起，cron 改动即时生效。</p>
 */
@Slf4j
@Component
public class GoodnightScheduleReconciler implements Reconciler<Reconciler.Request> {

    /** 单例任务资源名，后台固定编辑这一条。 */
    public static final String SCHEDULE_NAME = "goodnight-mail-schedule";
    static final ZoneId ZONE_ID = ZoneId.of("Asia/Shanghai");
    /** 错过计划时间超过该时长不再自动补跑（插件停用数日后重启用不补发过期 cron）。 */
    static final Duration MAX_LATE_AUTO = Duration.ofMinutes(10);
    /**
     * 等待整批发信结果的超时：必须大于批量发信设计的目标时长（1 小时，见
     * GoodnightMailService.BATCH_TARGET_MS）与单封 SMTP 极限耗时，避免大名单在
     * 5 分钟被误判失败而底层仍在发、reconciler 重试造成重复投递。
     */
    static final Duration SEND_TIMEOUT = Duration.ofMinutes(70);

    private final ExtensionClient client;
    private final GoodnightSendExecutor executor;

    public GoodnightScheduleReconciler(ExtensionClient client, GoodnightSendExecutor executor) {
        this.client = client;
        this.executor = executor;
    }

    @Override
    public Result reconcile(Request request) {
        return client.fetch(GoodnightSchedule.class, request.name())
            .map(this::reconcileTask)
            .orElseGet(Result::doNotRetry);
    }

    private Result reconcileTask(GoodnightSchedule task) {
        if (ExtensionUtil.isDeleted(task)) {
            return Result.doNotRetry();
        }
        var spec = task.getSpec();
        if (spec == null) {
            return Result.doNotRetry();
        }
        var status = task.getStatus();
        if (status == null) {
            status = new GoodnightSchedule.Status();
            task.setStatus(status);
        }

        var name = task.getMetadata() == null ? null : task.getMetadata().getName();
        if (!spec.isEnabled()) {
            if (status.getNextRunAt() != null || !"定时发信已停用".equals(status.getMessage())) {
                updateSchedule(name, fresh -> {
                    var st = ensureStatus(fresh);
                    st.setNextRunAt(null);
                    st.setMessage("定时发信已停用");
                });
            }
            return Result.doNotRetry();
        }

        var now = Instant.now();

        // sendAt 模式：一次性定点发送，优先于 cron；发完自动停用（用 lastRunAt + 发送时间标识防重复）。
        // 必须先于 cron 校验：前端用 sendAt 模式时会把 cron 清空，若先校验 cron 会被误判为表达式无效。
        var sendAt = spec.getSendAt();
        if (sendAt != null && !sendAt.isBlank()) {
            return reconcileOnce(task, spec, status, sendAt.trim(), now);
        }

        String cron = spec.getCron();
        if (cron == null || !CronExpression.isValidExpression(cron)) {
            if (!"定时表达式无效".equals(status.getMessage())) {
                updateSchedule(name, fresh -> {
                    var st = ensureStatus(fresh);
                    st.setNextRunAt(null);
                    st.setMessage("定时表达式无效");
                });
            }
            return Result.doNotRetry();
        }

        var lastRun = parseInstant(status.getLastRunAt());
        var reference = lastRun == null
            ? task.getMetadata().getCreationTimestamp() : lastRun;
        if (reference == null) {
            reference = now;
        }

        var expression = CronExpression.parse(cron);
        var dueAt = expression.next(reference.atZone(ZONE_ID));
        if (dueAt == null) {
            return Result.doNotRetry();
        }
        if (dueAt.toInstant().isAfter(now)) {
            var nextIso = dueAt.toInstant().toString();
            if (!Objects.equals(status.getNextRunAt(), nextIso)) {
                updateSchedule(task.getMetadata().getName(), fresh -> {
                    var st = ensureStatus(fresh);
                    st.setNextRunAt(nextIso);
                    st.setMessage("等待下次执行");
                });
            }
            return requeueAt(now, dueAt.toInstant());
        }

        // 迟到护栏：过期超过 10 分钟（如插件停用数日后重启用）不补跑，直接推进到下一次
        if (Duration.between(dueAt.toInstant(), now).compareTo(MAX_LATE_AUTO) > 0) {
            var skippedNext = expression.next(now.atZone(ZONE_ID));
            var skippedIso = skippedNext == null ? null : skippedNext.toInstant().toString();
            var skippedAt = dueAt.toInstant().toString();
            var skippedNow = now.toString();
            updateSchedule(task.getMetadata().getName(), fresh -> {
                var st = ensureStatus(fresh);
                st.setLastRunAt(skippedAt);
                st.setNextRunAt(skippedIso);
                st.setMessage("已错过计划时间超过 10 分钟，跳过本次以防补发过期邮件");
            });
            log.warn("晚安计划定时发信错过计划时间超过 10 分钟，已跳过本次");
            return skippedIso == null ? Result.doNotRetry()
                : requeueAt(now, Instant.parse(skippedIso));
        }

        // 到点：批量发信（带超时阻塞等待结果），再写回状态。
        // 全局锁冲突或异常中断均不抛给 Reconciler 框架重试，避免已发出的前半段被整批重发。
        GoodnightSendExecutor.Result result;
        try {
            result = executor.sendToAll(spec.getMailSubject(), spec.getMailBody())
                .block(SEND_TIMEOUT);
        } catch (SendLockBusyException lockConflict) {
            var nextAfterSkip = expression.next(now.atZone(ZONE_ID));
            var nextIso = nextAfterSkip == null ? null : nextAfterSkip.toInstant().toString();
            updateSchedule(name, fresh -> {
                var st = ensureStatus(fresh);
                st.setLastRunAt(now.toString());
                st.setNextRunAt(nextIso);
                st.setMessage("本次到点时已有其他发信任务执行中，已跳过以防并发重复投递");
            });
            log.warn("晚安计划定时发信跳过并发触发");
            return nextIso == null ? Result.doNotRetry()
                : requeueAt(now, Instant.parse(nextIso));
        } catch (RuntimeException error) {
            if (hasTimeoutCause(error)) {
                // 底层批次可能仍在发送：记录为“状态未知”，不自动重试、不把已发者标失败
                var nextAfterTimeout = expression.next(now.atZone(ZONE_ID));
                var nextIso = nextAfterTimeout == null ? null : nextAfterTimeout.toInstant().toString();
                updateSchedule(name, fresh -> {
                    var st = ensureStatus(fresh);
                    st.setLastRunAt(now.toString());
                    st.setNextRunAt(nextIso);
                    st.setMessage("发信等待超时，底层批次可能仍在发送，已跳过自动重跑以防重复投递；请核对发信记录");
                });
                log.warn("晚安计划定时发信等待超时，跳过自动重跑", error);
                return nextIso == null ? Result.doNotRetry()
                    : requeueAt(now, Instant.parse(nextIso));
            }
            var nextAfterErr = expression.next(now.atZone(ZONE_ID));
            var nextIso = nextAfterErr == null ? null : nextAfterErr.toInstant().toString();
            updateSchedule(name, fresh -> {
                var st = ensureStatus(fresh);
                st.setLastRunAt(now.toString());
                st.setNextRunAt(nextIso);
                st.setMessage("本次发信异常中断（已跳过自动重跑防重复，请用失败补发处理未发者）："
                    + briefError(error));
            });
            log.warn("晚安计划定时发信异常中断", error);
            return nextIso == null ? Result.doNotRetry()
                : requeueAt(now, Instant.parse(nextIso));
        }
        var next = expression.next(now.atZone(ZONE_ID));
        var nextIso = next == null ? null : next.toInstant().toString();
        int sentCount = result == null ? 0 : result.sent();
        int failedCount = result == null ? 0 : result.failed();
        var doneMessage = "上次发送成功 " + sentCount + " 封，失败 " + failedCount + " 封";
        updateSchedule(task.getMetadata().getName(), fresh -> {
            var st = ensureStatus(fresh);
            st.setLastRunAt(now.toString());
            st.setNextRunAt(nextIso);
            st.setLastSentCount(sentCount);
            st.setLastFailedCount(failedCount);
            st.setMessage(doneMessage);
        });
        log.info("晚安计划定时发信完成：{}", doneMessage);
        return nextIso == null ? Result.doNotRetry()
            : requeueAt(now, Instant.parse(nextIso));
    }

    /** 一次性定点发信：解析 sendAt，到点发送一次后自动停用，避免重复发。 */
    private Result reconcileOnce(GoodnightSchedule task, GoodnightSchedule.Spec spec,
                                 GoodnightSchedule.Status status, String sendAt, Instant now) {
        Instant due;
        try {
            var local = LocalDateTime.parse(sendAt, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            due = local.atZone(ZONE_ID).toInstant();
        } catch (DateTimeParseException e) {
            if (!"发送时间格式无效".equals(status.getMessage())) {
                updateSchedule(nameOf(task), fresh -> {
                    var st = ensureStatus(fresh);
                    st.setNextRunAt(null);
                    st.setMessage("发送时间格式无效，应为 yyyy-MM-ddTHH:mm");
                });
            }
            return Result.doNotRetry();
        }

        // 已执行过（lastRunAt 晚于计划时间）则不再重复发送
        var lastRun = parseInstant(status.getLastRunAt());
        if (lastRun != null && !lastRun.isBefore(due)) {
            if (!"本次定时发信已完成".equals(status.getMessage())) {
                updateSchedule(nameOf(task), fresh -> {
                    var st = ensureStatus(fresh);
                    st.setNextRunAt(null);
                    st.setMessage("本次定时发信已完成");
                });
            }
            return Result.doNotRetry();
        }

        if (due.isAfter(now)) {
            var dueIso = due.toString();
            if (!Objects.equals(status.getNextRunAt(), dueIso)) {
                updateSchedule(nameOf(task), fresh -> {
                    var st = ensureStatus(fresh);
                    st.setNextRunAt(dueIso);
                    st.setMessage("等待指定时间发送");
                });
            }
            return requeueAt(now, due);
        }

        if (Duration.between(due, now).compareTo(MAX_LATE_AUTO) > 0) {
            updateSchedule(nameOf(task), fresh -> {
                var st = ensureStatus(fresh);
                st.setLastRunAt(now.toString());
                st.setNextRunAt(null);
                st.setMessage("已超过预定发送时间 10 分钟，已跳过过期的一次性任务（不自动补发）");
            });
            return Result.doNotRetry();
        }

        // 到点：批量发信 → 写回状态 → 自动停用
        GoodnightSendExecutor.Result result;
        try {
            result = executor.sendToAll(spec.getMailSubject(), spec.getMailBody())
                .block(SEND_TIMEOUT);
        } catch (SendLockBusyException lockConflict) {
            // 尚未发出任何邮件：不更新 lastRunAt、不停用，1 分钟后重试本次定点任务
            updateSchedule(nameOf(task), fresh -> {
                var st = ensureStatus(fresh);
                st.setNextRunAt(now.plusSeconds(60).toString());
                st.setMessage("已有其他发信任务执行中，1 分钟后重试本次定时（防并发重复）");
            });
            log.warn("晚安计划定点发信因全局发信锁占用推迟 1 分钟重试");
            return new Result(true, Duration.ofMinutes(1));
        } catch (RuntimeException error) {
            if (hasTimeoutCause(error)) {
                updateSchedule(nameOf(task), fresh -> {
                    var st = ensureStatus(fresh);
                    st.setLastRunAt(now.toString());
                    st.setNextRunAt(null);
                    st.setMessage("发信等待超时，底层批次可能仍在发送；已自动停用防重复，请核对发信记录后再处理");
                    if (fresh.getSpec() != null) fresh.getSpec().setEnabled(false);
                });
                log.warn("晚安计划定点发信等待超时，已停用防重复", error);
                return Result.doNotRetry();
            }
            updateSchedule(nameOf(task), fresh -> {
                var st = ensureStatus(fresh);
                st.setLastRunAt(now.toString());
                st.setNextRunAt(null);
                st.setMessage("发送异常中断（已自动停用防重复，请核对失败名单后用失败补发）："
                    + briefError(error));
                if (fresh.getSpec() != null) fresh.getSpec().setEnabled(false);
            });
            log.warn("晚安计划定点发信异常中断，已停用防重复", error);
            return Result.doNotRetry();
        }
        var sent = result == null ? 0 : result.sent();
        var failed = result == null ? 0 : result.failed();
        var doneMessage = "定时发送成功 " + sent + " 封，失败 " + failed + " 封（已自动停用）";
        updateSchedule(nameOf(task), fresh -> {
            var st = ensureStatus(fresh);
            st.setLastRunAt(now.toString());
            st.setNextRunAt(null);
            st.setLastSentCount(sent);
            st.setLastFailedCount(failed);
            st.setMessage(doneMessage);
            if (fresh.getSpec() != null) fresh.getSpec().setEnabled(false);
        });
        log.info("晚安计划定点发信完成：{}", doneMessage);
        return Result.doNotRetry();
    }

    private static String nameOf(GoodnightSchedule task) {
        return task.getMetadata() == null ? null : task.getMetadata().getName();
    }

    /** Mono.block(Duration) 超时会包装为 RuntimeException，需沿 cause 链识别。 */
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

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static GoodnightSchedule.Status ensureStatus(GoodnightSchedule task) {
        var st = task.getStatus();
        if (st == null) {
            st = new GoodnightSchedule.Status();
            task.setStatus(st);
        }
        return st;
    }

    /** 写回状态前重取最新对象，避免用旧快照覆盖并发修改。 */
    private void updateSchedule(String name, java.util.function.Consumer<GoodnightSchedule> editor) {
        if (name == null || name.isBlank()) return;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                var opt = client.fetch(GoodnightSchedule.class, name);
                if (opt.isEmpty()) return;
                var fresh = opt.get();
                editor.accept(fresh);
                client.update(fresh);
                return;
            } catch (Throwable error) {
                log.warn("定时任务[{}]状态写回第 {} 次失败: {}", name, attempt + 1, error.toString());
            }
        }
        log.warn("定时任务[{}]状态写回多次失败，未写回", name);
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
        return builder.extension(new GoodnightSchedule()).workerCount(2).build();
    }
}
