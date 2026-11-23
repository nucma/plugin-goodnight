package run.halo.goodnight;

import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 发信执行器：拉取全部报名者 → 批量发信 → 回写每位报名者状态与时间。
 * 定时任务与后台「立即发送」共用，避免两套逻辑。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSendExecutor {

    private final ReactiveExtensionClient reactiveClient;
    private final ExtensionClient client;
    private final GoodnightMailService mailService;

    public record Result(int sent, int failed, int total) {}

    /** 给全部报名者发信。subject/body 为空时回退默认邮件内容。 */
    public Mono<Result> sendToAll(String subject, String body) {
        // 报名量通常有限，全量拉取后在内存过滤有效邮箱，避免依赖可能变动的查询 API。
        return reactiveClient.listAll(Signup.class, null, null)
            .filter(s -> s.getSpec() != null && s.getSpec().getEmail() != null)
            .collectList()
            .flatMap(signups -> {
                if (signups.isEmpty()) {
                    return Mono.just(new Result(0, 0, 0));
                }
                return mailService.sendBatch(signups, subject, body)
                    .flatMap(sendResult -> Mono.fromCallable(() -> {
                        var sentAt = Instant.now().toString();
                        var outcomes = sendResult.outcomes();
                        for (var signup : signups) {
                            client.fetch(Signup.class, signup.getMetadata().getName())
                                .ifPresent(fresh -> {
                                    var spec = fresh.getSpec();
                                    if (spec == null || spec.getEmail() == null) {
                                        return;
                                    }
                                    var email = spec.getEmail().trim().toLowerCase();
                                    // 只把真正投递成功的邮箱标 SENT；失败/整批异常标 FAILED 并留原因，
                                    // 保证失败者下次仍会被捞起重发，不再被误标「已发信」。
                                    var ok = Boolean.TRUE.equals(outcomes.get(email));
                                    if (ok) {
                                        spec.setStatus("SENT");
                                        spec.setSentAt(sentAt);
                                        spec.setFailReason(null);
                                    } else {
                                        spec.setStatus("FAILED");
                                        spec.setFailReason("邮件投递失败，请检查发信配置后重试");
                                    }
                                    client.update(fresh);
                                });
                        }
                        return new Result(sendResult.sent(), sendResult.failed(), signups.size());
                    }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()));
            });
    }
}
