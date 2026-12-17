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
import org.springframework.stereotype.Component;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ExtensionUtil;
import run.halo.app.extension.controller.Controller;
import run.halo.app.extension.controller.ControllerBuilder;
import run.halo.app.extension.controller.Reconciler;

/**
 * 多条独立定时发信任务控制器：每条 {@link GoodnightLetter} 各自按 sendAt 定点发一次。
 *
 * <p>发完自动停用并写入状态，不会重复发送；HTML 模式按任务 spec.html 决定
 * 是否把正文原样发出（不套插件信封外壳）。</p>
 */
@Slf4j
@Component
public class GoodnightLetterReconciler implements Reconciler<Reconciler.Request> {

    static final ZoneId ZONE_ID = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final ExtensionClient client;
    private final GoodnightSendExecutor executor;

    public GoodnightLetterReconciler(ExtensionClient client, GoodnightSendExecutor executor) {
        this.client = client;
        this.executor = executor;
    }

    @Override
    public Result reconcile(Request request) {
        return client.fetch(GoodnightLetter.class, request.name())
            .map(this::reconcileOne)
            .orElseGet(Result::doNotRetry);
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
        var status = letter.getStatus();
        if (status == null) {
            status = new GoodnightLetter.Status();
            letter.setStatus(status);
        }

        // 正在手动发送时不要碰这条扩展，避免和立即发送抢版本号导致重复投递
        if (status.isSending()) {
            return Result.doNotRetry();
        }

        if (!spec.isEnabled() || status.isSent()) {
            var message = status.isSent() ? "已发送" : "定时任务已停用";
            if (status.getNextRunAt() != null || !message.equals(status.getMessage())) {
                status.setNextRunAt(null);
                status.setMessage(message);
                client.update(letter);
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
                client.update(letter);
            }
            return Result.doNotRetry();
        }

        var now = Instant.now();
        if (due.isAfter(now)) {
            var dueIso = due.toString();
            if (!Objects.equals(status.getNextRunAt(), dueIso)) {
                status.setNextRunAt(dueIso);
                status.setMessage("等待指定时间发送");
                client.update(letter);
            }
            return requeueAt(now, due);
        }

        // 到点：按任务自己的内容发一次（HTML 模式原样发送），随后自动停用
        var result = executor.sendLetter(letter).block();
        var sent = result == null ? 0 : result.sent();
        var failed = result == null ? 0 : result.failed();
        status.setLastRunAt(now.toString());
        status.setNextRunAt(null);
        status.setLastSentCount(sent);
        status.setLastFailedCount(failed);
        status.setSent(true);
        status.setMessage("发送成功 " + sent + " 封，失败 " + failed + " 封（已自动停用）");
        spec.setEnabled(false);
        client.update(letter);
        executor.invalidatePreviewCache();
        log.info("定时晚安信[{}]发送完成：{}", spec.getTitle(), status.getMessage());
        return Result.doNotRetry();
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
        return builder.extension(new GoodnightLetter()).workerCount(1).build();
    }
}
