package run.halo.goodnight;

import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/**
 * 全局发信互斥锁（单插件实例内共享）。
 *
 * <p>定时信件、旧版 cron 定时、后台立即发送、独立发信台与失败补发全部共用这个锁：
 * 同一时刻只允许一个发信批次在跑，避免后台看不到进度时重复点击/双任务并发导致同一人收多封。</p>
 */
@Component
public class GoodnightSendLock {

    private final AtomicBoolean busy = new AtomicBoolean(false);

    public boolean tryAcquire() {
        return busy.compareAndSet(false, true);
    }

    public void release() {
        busy.set(false);
    }

    public boolean isBusy() {
        return busy.get();
    }
}
