package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class MailboxCleanupServiceTest {

    @Test
    void thresholdAndTargetAre900MbAnd200Mb() {
        assertThat(MailboxCleanupService.THRESHOLD_BYTES).isEqualTo(900L * 1024 * 1024);
        assertThat(MailboxCleanupService.TARGET_BYTES).isEqualTo(200L * 1024 * 1024);
        assertThat(MailboxCleanupService.DEFAULT_LIMIT_BYTES).isEqualTo(1024L * 1024 * 1024);
        assertThat(MailboxCleanupService.TARGET_BYTES).isLessThan(MailboxCleanupService.THRESHOLD_BYTES);
    }

    @Test
    void resolveImapHostFromSmtpHost() {
        assertThat(MailboxCleanupService.resolveImapHost("smtp.qq.com")).isEqualTo("imap.qq.com");
        assertThat(MailboxCleanupService.resolveImapHost(" SMTP.163.COM ")).isEqualTo("imap.163.COM");
        assertThat(MailboxCleanupService.resolveImapHost("smtp.exmail.qq.com"))
            .isEqualTo("imap.exmail.qq.com");
        // 非 smtp 前缀的主机保持原样（很多自建/企业邮局 IMAP 与 SMTP 同域）
        assertThat(MailboxCleanupService.resolveImapHost("mail.example.com")).isEqualTo("mail.example.com");
        assertThat(MailboxCleanupService.resolveImapHost("")).isEmpty();
        assertThat(MailboxCleanupService.resolveImapHost(null)).isEmpty();
    }

    @Test
    void trashAndJunkFoldersRecognized() {
        assertThat(MailboxCleanupService.isTrashOrJunkName("Deleted Messages")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Trash")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Junk")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Spam")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已删除")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已删除邮件")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("垃圾箱")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("垃圾邮件")).isTrue();

        assertThat(MailboxCleanupService.isTrashOrJunkName("INBOX")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("收件箱")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Sent Messages")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已发送")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Drafts")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("草稿箱")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("INBOX/Deleted Messages")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("[Gmail]/Trash")).isTrue();
        // 自建相似名文件夹不得被识别为可清理目录
        assertThat(MailboxCleanupService.isTrashOrJunkName("Deleted-backup")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("已删除备份")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("Not deleted")).isFalse();
        // 无 SPECIAL-USE 时自建层级目录不得按末段名称误判自动清理（HALO-143）
        assertThat(MailboxCleanupService.isTrashOrJunkName("projects/Trash")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("归档/已删除")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName(null)).isFalse();
    }

    @Test
    void sentFoldersRecognized() {
        assertThat(MailboxCleanupService.isSentName("Sent")).isTrue();
        assertThat(MailboxCleanupService.isSentName("Sent Messages")).isTrue();
        assertThat(MailboxCleanupService.isSentName("Sent Items")).isTrue();
        assertThat(MailboxCleanupService.isSentName("已发送")).isTrue();
        assertThat(MailboxCleanupService.isSentName("已发送邮件")).isTrue();

        assertThat(MailboxCleanupService.isSentName("INBOX")).isFalse();
        assertThat(MailboxCleanupService.isSentName("收件箱")).isFalse();
        assertThat(MailboxCleanupService.isSentName("Drafts")).isFalse();
        assertThat(MailboxCleanupService.isSentName("草稿箱")).isFalse();
        assertThat(MailboxCleanupService.isSentName("Deleted Messages")).isFalse();
        assertThat(MailboxCleanupService.isSentName("已删除")).isFalse();
        assertThat(MailboxCleanupService.isSentName("INBOX/Sent Messages")).isTrue();
        assertThat(MailboxCleanupService.isSentName("Sent mail")).isTrue();
        // 自建相似名文件夹不得被识别为已发送
        assertThat(MailboxCleanupService.isSentName("Sent-newsletter")).isFalse();
        assertThat(MailboxCleanupService.isSentName("Sent backup")).isFalse();
        assertThat(MailboxCleanupService.isSentName("projects/Sent")).isFalse();
        assertThat(MailboxCleanupService.isSentName("归档/已发送")).isFalse();
        assertThat(MailboxCleanupService.isSentName("")).isFalse();
        assertThat(MailboxCleanupService.isSentName(null)).isFalse();
    }

    private static GoodnightSetting.MailAccount fallbackAccount(String host, String username,
                                                               String password, boolean enabled) {
        var acc = new GoodnightSetting.MailAccount();
        acc.setId("fallback-1");
        acc.setLabel("备用邮箱");
        acc.setHost(host);
        acc.setPort(465);
        acc.setUsername(username);
        acc.setPassword(password);
        acc.setSsl(true);
        acc.setEnabled(enabled);
        acc.setFallback(true);
        return acc;
    }

    @Test
    void fallbackAccountResolvedFromPluginConfig() {
        var cfg = new GoodnightSetting.BasicConfig();
        cfg.setMailAccounts(List.of(fallbackAccount("smtp.qq.com", "123456@qq.com", "authcode", true)));
        var acc = HaloMailService.fallbackAccount(cfg);
        assertThat(acc).isNotNull();
        assertThat(acc.getId()).isEqualTo(HaloMailService.SYSTEM_ACCOUNT_ID);
        assertThat(acc.getLabel()).isEqualTo("插件备用发信邮箱");
        assertThat(acc.getHost()).isEqualTo("smtp.qq.com");
        assertThat(acc.getUsername()).isEqualTo("123456@qq.com");
        assertThat(acc.getPassword()).isEqualTo("authcode");
        assertThat(acc.isSsl()).isTrue();
    }

    @Test
    void fallbackAccountRejectsDisabledOrIncompleteOrNotMarkedFallback() {
        var cfg = new GoodnightSetting.BasicConfig();
        cfg.setMailAccounts(List.of(fallbackAccount("smtp.163.com", "a@163.com", "p", false)));
        assertThat(HaloMailService.fallbackAccount(cfg)).isNull();

        cfg.setMailAccounts(List.of(fallbackAccount("smtp.163.com", "a@163.com", "", true)));
        assertThat(HaloMailService.fallbackAccount(cfg)).isNull();

        var notFallback = fallbackAccount("smtp.163.com", "a@163.com", "p", true);
        notFallback.setFallback(false);
        cfg.setMailAccounts(List.of(notFallback));
        assertThat(HaloMailService.fallbackAccount(cfg)).isNull();
        assertThat(HaloMailService.fallbackAccount(null)).isNull();
        assertThat(HaloMailService.fallbackAccount(new GoodnightSetting.BasicConfig())).isNull();
    }

    @Test
    void viewAsyncIncludesUncheckedFallbackAccountEvenWhenGnSmtpDisabled() {
        var client = mock(ReactiveExtensionClient.class);
        var settingStore = mock(GoodnightSettingStore.class);
        var cfg = new GoodnightSetting.BasicConfig();
        cfg.setSmtpEnabled(false);
        cfg.setMailAccounts(List.of(fallbackAccount("smtp.qq.com", "999@qq.com", "p", true)));
        when(settingStore.get()).thenReturn(Mono.just(cfg));

        var service = new MailboxCleanupService(settingStore, client);
        var view = service.viewAsync().block();
        assertThat(view).isNotNull();
        assertThat(view.accounts()).hasSize(1);
        assertThat(view.accounts().get(0).accountId()).isEqualTo(HaloMailService.SYSTEM_ACCOUNT_ID);
        assertThat(view.accounts().get(0).username()).isEqualTo("999@qq.com");
        assertThat(view.accounts().get(0).checkedAt()).isEmpty();
    }

    @Test
    void runOnceWithoutAnyMailboxCompletesCleanly() {
        var client = mock(ReactiveExtensionClient.class);
        var settingStore = mock(GoodnightSettingStore.class);
        var cfg = new GoodnightSetting.BasicConfig();
        cfg.setSmtpEnabled(false);
        when(settingStore.get()).thenReturn(Mono.just(cfg));

        var service = new MailboxCleanupService(settingStore, client);
        service.runOnce().block();
        assertThat(service.view().accounts()).isEmpty();
    }

    /** 模拟主程序/其他插件自带一份 angus-mail：jakarta.mail 与 org.eclipse.angus 由独立类加载器加载。 */
    private static final class ForeignMailClassLoader extends java.net.URLClassLoader {
        ForeignMailClassLoader(java.net.URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && (name.startsWith("jakarta.mail.") || name.startsWith("org.eclipse.angus."))) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        // 回落父加载器（例如子 jar 未打包的类）
                    }
                }
                if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }

    @Test
    void imapCheckDoesNotHitStreamProviderNotASubtypeUnderForeignTccl() throws Exception {
        // 分别取 angus-mail 与 jakarta.mail-api 的 jar URL，构造与插件完全隔离的第二套 jakarta.mail 类
        var jarSet = new java.util.LinkedHashSet<java.net.URL>();
        jarSet.add(org.eclipse.angus.mail.imap.IMAPStore.class.getProtectionDomain()
            .getCodeSource().getLocation());
        jarSet.add(jakarta.mail.Store.class.getProtectionDomain()
            .getCodeSource().getLocation());
        var foreign = new ForeignMailClassLoader(jarSet.toArray(new java.net.URL[0]),
            MailboxCleanupServiceTest.class.getClassLoader());

        // 前置 sanity check：直接在外部 TCCL 下用原始 Session.getInstance 拿 Store，确实会复现线上 not a subtype
        var original = Thread.currentThread().getContextClassLoader();
        String rawReproMsg = "";
        try {
            Thread.currentThread().setContextClassLoader(foreign);
            var rawProps = new java.util.Properties();
            rawProps.put("mail.imaps.host", "127.0.0.1");
            rawProps.put("mail.imaps.port", "993");
            var rawSession = jakarta.mail.Session.getInstance(rawProps);
            rawSession.getStore("imaps");
        } catch (Throwable t) {
            var chain = new StringBuilder();
            for (var c = t; c != null; c = (c.getCause() == c ? null : c.getCause())) {
                chain.append(c).append(" -> ");
            }
            rawReproMsg = chain.toString();
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
        assertThat(rawReproMsg).contains("not a subtype");

        // 通过反射在 foreign TCCL 线程内直调 MailboxCleanupService.checkAndClean
        var client = mock(ReactiveExtensionClient.class);
        var settingStore = mock(GoodnightSettingStore.class);
        when(settingStore.get()).thenReturn(Mono.just(new GoodnightSetting.BasicConfig()));
        var service = new MailboxCleanupService(settingStore, client);

        var acc = HaloMailService.systemAccountOf("127.0.0.1", "bot@example.com", "dummy");
        // host 用 127.0.0.1（resolveImapHost 原样保留），993 本机未监听会立即 Connection refused
        var method = MailboxCleanupService.class.getDeclaredMethod(
            "checkAndClean", GoodnightSetting.MailAccount.class, int.class, long.class);
        method.setAccessible(true);

        MailboxCleanupService.AccountStatus status;
        try {
            Thread.currentThread().setContextClassLoader(foreign);
            status = (MailboxCleanupService.AccountStatus) method.invoke(service, acc, 1, 0L);
            // 执行结束后原线程 TCCL 必须被恢复，不能泄漏插件类加载器
            assertThat(Thread.currentThread().getContextClassLoader()).isSameAs(foreign);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
            foreign.close();
        }

        assertThat(status).isNotNull();
        assertThat(status.message()).isNotBlank();
        assertThat(status.message()).doesNotContain("not a subtype");
        assertThat(status.message()).doesNotContain("StreamProvider");
    }

    @Test
    void accountLockWaitTimesOutAndReportsFailure() throws Exception {
        var service = new MailboxCleanupService(mock(GoodnightSettingStore.class),
            mock(ReactiveExtensionClient.class));
        var key = "test-lock-account";
        var lock = service.lockFor(key);
        var acquired = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var holder = new Thread(() -> {
            lock.lock();
            acquired.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        holder.start();
        assertThat(acquired.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        try {
            var cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.lockAccount(key, cancelled, 30L))
                .isInstanceOf(java.util.concurrent.TimeoutException.class)
                .hasMessageContaining("等待账号锁超过");
            assertThat(cancelled.get()).isTrue();
        } finally {
            release.countDown();
            holder.join(2000);
        }
        // 持锁者释放后可立即重新获取，不永久锁死
        service.lockAccount(key, null, 30L);
        service.lockFor(key).unlock();
    }
}
