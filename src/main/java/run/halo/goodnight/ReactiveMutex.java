package run.halo.goodnight;

import java.util.concurrent.Semaphore;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 进程内异步互斥器：把「先查后建」类检查（名额/重复邮箱/评价次数）串行化，
 * 避免并发请求同时通过检查。等待与业务都在 boundedElastic 上执行，不阻塞事件循环。
 */
final class ReactiveMutex {

    private final Semaphore permit = new Semaphore(1, true);

    <T> Mono<T> withLock(java.util.function.Supplier<Mono<T>> action) {
        return Mono.usingWhen(
            Mono.fromCallable(() -> {
                permit.acquire();
                return Boolean.TRUE;
            }).subscribeOn(Schedulers.boundedElastic()),
            ignored -> Mono.defer(action),
            ignored -> Mono.fromRunnable(permit::release),
            (ignored, error) -> Mono.fromRunnable(permit::release),
            ignored -> Mono.fromRunnable(permit::release));
    }
}
