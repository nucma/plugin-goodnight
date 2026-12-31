package run.halo.goodnight;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * 全局发信互斥锁（单插件实例内共享）。
 *
 * <p>定时信件、旧版 cron 定时、后台立即发送、独立发信台与失败补发全部共用这个锁：
 * 同一时刻只允许一个发信批次在跑，避免后台看不到进度时重复点击/双任务并发导致同一人收多封。</p>
 *
 * <p>获取返回一次性持有 token，释放必须携带同一 token（CAS）；未拿到锁的调用方
 * 即使误调 release 也不能释放别人持有的锁，重复释放也只会生效一次。</p>
 */
@Component
public class GoodnightSendLock {

    /**
     * 进程级共享持有者：插件 reload/重启会重建 Spring 容器与新实例，
     * 若放在实例字段里新旧实例各拿各的锁，两个批次会同时发信。
     */
    private static final AtomicReference<String> HOLDER = new AtomicReference<>();

    private final AtomicReference<String> holder = HOLDER;

    /** 尝试获取锁：成功返回持有 token，已被占用返回 {@code null}。 */
    public String acquire() {
        String token = UUID.randomUUID().toString();
        return holder.compareAndSet(null, token) ? token : null;
    }

    /** 仅当 token 与当前持有者一致时才释放；返回是否由本次调用释放成功。 */
    public boolean release(String token) {
        return token != null && holder.compareAndSet(token, null);
    }

    public boolean isBusy() {
        return holder.get() != null;
    }

    /** 仅供测试/诊断查看当前持有 token。 */
    String currentToken() {
        return holder.get();
    }
}
