package run.halo.goodnight;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;

/**
 * 立即发送某条定时晚安信：占用任务（sending=true）→ 发送 → 写回已发送并取消定时。
 *
 * <p>后台「立即发送」与 MCP 工具 {@code send_letter_now} 共用这一份流程，避免 MCP 绕过
 * {@code claimSending} 造成同一封信被重复群发。</p>
 */
@Slf4j
@RequiredArgsConstructor
public class GoodnightManualSendService {

    private final ExtensionClient client;
    private final GoodnightLetterBodyStore bodyStore;
    private final GoodnightSendExecutor executor;
    private final GoodnightResendService resendService;

    /** 立即发送；任务不存在、正在发送、已发送、补发进行中等情况抛异常，由调用方转成 409/400/错误结果。 */
    public Mono<GoodnightSendExecutor.Result> sendNow(String name) {
        if (resendService != null && resendService.isRunning()) {
            return Mono.error(new IllegalStateException("发信失败补发正在进行中，请等待完成后再发送"));
        }
        return Mono.fromCallable(() -> claimSending(name))
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(letter -> executor.sendLetter(letter)
                .flatMap(result -> Mono.fromCallable(() -> finishSending(name, result))
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                .onErrorResume(error -> {
                    clearSending(name);
                    return Mono.error(error);
                }));
    }

    /** 发送前先占住任务：并发请求/定时任务看到 sending=true 会直接停下，避免重复投递。 */
    GoodnightLetter claimSending(String name) {
        for (var attempt = 0; attempt < 5; attempt++) {
            var letter = client.fetch(GoodnightLetter.class, name)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在"));
            var status = letter.getStatus();
            if (status == null) {
                status = new GoodnightLetter.Status();
                letter.setStatus(status);
            }
            if (status.isSending()) {
                throw new IllegalStateException("这条信正在发送，请勿重复操作");
            }
            if (status.isSent()) {
                throw new IllegalStateException("这条信已发送，不能重复发送");
            }
            status.setSending(true);
            status.setSendingSince(java.time.Instant.now().toString());
            status.setMessage("正在发送，请勿重复操作");
            try {
                bodyStore.offload(letter);
                client.update(letter);
                return letter;
            } catch (RuntimeException conflict) {
                if (attempt == 4) {
                    throw new IllegalStateException("任务正在更新，请稍后再试");
                }
            }
        }
        throw new IllegalStateException("任务正在更新，请稍后再试");
    }

    /** 发完写回最终状态；同样带重试，保证不会因为后台同步抢版本而丢状态。 */
    GoodnightSendExecutor.Result finishSending(String name, GoodnightSendExecutor.Result result) {
        for (var attempt = 0; attempt < 5; attempt++) {
            var letter = client.fetch(GoodnightLetter.class, name)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在"));
            var status = letter.getStatus();
            if (status == null) {
                status = new GoodnightLetter.Status();
                letter.setStatus(status);
            }
            status.setSending(false);
            status.setSendingSince(null);
            status.setLastRunAt(java.time.Instant.now().toString());
            status.setNextRunAt(null);
            status.setLastSentCount(result.sent());
            status.setLastFailedCount(result.failed());
            status.setSent(result.sent() > 0);
            status.setMessage(result.sent() > 0
                ? "已立即发送 " + result.sent() + " 封，失败 " + result.failed() + " 封（定时已取消）"
                : "发送失败 " + result.failed() + " 封，可检查后重试");
            if (letter.getSpec() != null) {
                letter.getSpec().setEnabled(false);
            }
            try {
                bodyStore.offload(letter);
                client.update(letter);
                executor.invalidatePreviewCache();
                return result;
            } catch (RuntimeException conflict) {
                if (attempt == 4) {
                    throw new IllegalStateException("状态写回失败，请刷新后查看结果");
                }
            }
        }
        return result;
    }

    void clearSending(String name) {
        try {
            client.fetch(GoodnightLetter.class, name).ifPresent(letter -> {
                var status = letter.getStatus();
                if (status == null || !status.isSending()) return;
                status.setSending(false);
                status.setSendingSince(null);
                status.setMessage("发送失败，可检查后重试");
                bodyStore.offload(letter);
                client.update(letter);
            });
        } catch (RuntimeException ignored) {
            log.warn("清理发送中状态失败：{}", name);
        }
    }
}
