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

        // 到点：先落库抢占 sending=true（阻止后台「立即发送」/其他触发并发进入），再执行发送
        var name = letter.getMetadata() == null ? null : letter.getMetadata().getName();
        if (name == null || !claimSending(name)) {
            return Result.doNotRetry();
        }

        try {
            // 重新取最新任务内容发一次（HTML 模式原样发送）
            var fresh = client.fetch(GoodnightLetter.class, name).orElse(letter);
            var result = executor.sendLetter(fresh).block();
            var sent = result == null ? 0 : result.sent();
            var failed = result == null ? 0 : result.failed();
            updateFresh(name, target -> {
                var st = ensureStatus(target);
                st.setSending(false);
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
        } catch (IllegalStateException lockConflict) {
            // 全局发信锁被占用：本次尚未发出任何邮件，释放 sending 并 1 分钟后重试（不会并发投递）
            updateFresh(name, target -> {
                var st = ensureStatus(target);
                st.setSending(false);
                st.setNextRunAt(now.plusSeconds(60).toString());
                st.setMessage("已有其他发信任务进行中，1 分钟后重试本次定时（防并发重复）");
            });
            log.warn("定时晚安信[{}]因全局发信锁占用推迟 1 分钟重试", spec.getTitle());
            return new Result(true, Duration.ofMinutes(1));
        } catch (RuntimeException error) {
            // 异常中断时绝不整批自动重跑：已发出的邮件已有逐封记录，重跑会对前半段重复投递。
            // 标记停用并提示改用「失败补发」精准补发未送达者。
            updateFresh(name, target -> {
                var st = ensureStatus(target);
                st.setSending(false);
                st.setLastRunAt(now.toString());
                st.setNextRunAt(null);
                st.setSent(true);
                st.setMessage("发送异常中断（已停止自动重试以防重复投递，请核对失败名单后用失败补发）："
                    + briefError(error));
                if (target.getSpec() != null) target.getSpec().setEnabled(false);
            });
            log.warn("定时晚安信[{}]异常中断，已停止自动重试防重复", spec.getTitle(), error);
        }
        return Result.doNotRetry();
    }

    private boolean claimSending(String name) {
        for (int attempt = 0; attempt < 5; attempt++) {
            var freshOpt = client.fetch(GoodnightLetter.class, name);
            if (freshOpt.isEmpty()) return false;
            var fresh = freshOpt.get();
            if (ExtensionUtil.isDeleted(fresh)) return false;
            var spec = fresh.getSpec();
            var st = ensureStatus(fresh);
            if (spec == null || !spec.isEnabled() || st.isSent() || st.isSending()) {
                return false;
            }
            st.setSending(true);
            st.setMessage("定时到点，正在发送（防重复保护中）");
            try {
                client.update(fresh);
                return true;
            } catch (RuntimeException conflict) {
                // 版本冲突重试
            }
        }
        return false;
    }

    private void updateFresh(String name, java.util.function.Consumer<GoodnightLetter> editor) {
        for (int attempt = 0; attempt < 5; attempt++) {
            var freshOpt = client.fetch(GoodnightLetter.class, name);
            if (freshOpt.isEmpty()) return;
            var fresh = freshOpt.get();
            editor.accept(fresh);
            try {
                client.update(fresh);
                return;
            } catch (RuntimeException conflict) {
                // 版本冲突重试
            }
        }
        log.warn("定时晚安信[{}]状态写回多次冲突，未写回", name);
    }

    private static GoodnightLetter.Status ensureStatus(GoodnightLetter letter) {
        var st = letter.getStatus();
        if (st == null) {
            st = new GoodnightLetter.Status();
            letter.setStatus(st);
        }
        return st;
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
        return builder.extension(new GoodnightLetter()).workerCount(1).build();
    }
}
