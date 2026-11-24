package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 插件类隔离下 SMTP provider 加载回归。 */
class SmtpMailServiceTest {

    @Test
    void 投递期间切插件加载器且结束还原TCCL() throws Exception {
        var thread = Thread.currentThread();
        var original = thread.getContextClassLoader();
        // 模拟 Halo 插件线程：TCCL 是主程序加载器，看不到插件 jar 内的 provider 声明
        var foreign = new ClassLoader(null) {};
        thread.setContextClassLoader(foreign);
        try {
            var seen = new AtomicReference<ClassLoader>();
            var provider = new AtomicReference<Object>();
            SmtpMailService.withPluginLoader(() -> {
                seen.set(Thread.currentThread().getContextClassLoader());
                provider.set(jakarta.mail.util.StreamProvider.provider());
            });
            assertSame(SmtpMailService.class.getClassLoader(), seen.get(),
                "投递期间 TCCL 必须是插件自己的加载器");
            assertNotNull(provider.get(), "插件加载器下应能加载 StreamProvider");
            assertSame(foreign, thread.getContextClassLoader(), "TCCL 必须还原");
        } finally {
            thread.setContextClassLoader(original);
        }
    }
}
