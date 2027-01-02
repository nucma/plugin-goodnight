package run.halo.goodnight;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 第六轮残留修复的针对性回归断言（HALO-034/143/243/288/319/324/353）。 */
class R7ResidualFixTest {

    @Test
    void texts包含交换同意中英文键() {
        assertThat(GoodnightTexts.defaults()).containsKeys("agree.exchange", "agree.exchange.en");
        assertThat(GoodnightTexts.defaults().get("agree.exchange")).contains("抽卡翻信");
        assertThat(GoodnightTexts.defaults().get("agree.exchange.en")).contains("exchange pool");
        assertThat(GoodnightTexts.labels()).containsKeys("agree.exchange", "agree.exchange.en");
    }

    @Test
    void KMP忽略空白匹配覆盖重叠前缀() {
        assertThat(ExchangeDistributionService.containsIgnoringWhitespace("  aa a b ", "aab")).isTrue();
        assertThat(ExchangeDistributionService.containsIgnoringWhitespace("aaab", "aab")).isTrue();
        assertThat(ExchangeDistributionService.containsIgnoringWhitespace("aaa", "aab")).isFalse();
    }

    @Test
    void SMTP白名单通配按标签段命中单字子域() {
        SmtpMailService.configureAllowedSmtpHosts("*.example.com");
        assertThat(SmtpMailService.isAllowlistedSmtpHost("a.example.com")).isTrue();
        assertThat(SmtpMailService.isAllowlistedSmtpHost("example.com")).isFalse();
        assertThat(SmtpMailService.isAllowlistedSmtpHost("a.b.example.com")).isFalse();
        assertThat(SmtpMailService.isAllowlistedSmtpHost("evil-example.com")).isFalse();
        SmtpMailService.configureAllowedSmtpHosts("");
    }

    @Test
    void 自建嵌套文件夹不误判垃圾箱() {
        assertThat(MailboxCleanupService.isTrashOrJunkName("[Gmail]/Trash")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("INBOX/Deleted Messages")).isTrue();
        assertThat(MailboxCleanupService.isTrashOrJunkName("[Gmail]/子目录/Trash")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("INBOX/项目/Trash")).isFalse();
        assertThat(MailboxCleanupService.isTrashOrJunkName("项目.Trash")).isFalse();
    }

    @Test
    void 验证码用途隔离跨用途码被拒绝且失败计数独立() {
        var service = new VerificationCodeService(null, null, null, null);
        var future = Instant.now().plusSeconds(600);
        service.putCode("u@example.com", "111111", future, VerificationCodeService.PURPOSE_MY_CARD);
        assertThat(service.verify("u@example.com", "111111", "1.1.1.1")).isFalse();
        assertThat(service.verify("u@example.com", "111111", "1.1.1.1",
            VerificationCodeService.PURPOSE_WISH)).isFalse();
        assertThat(service.verify("u@example.com", "111111", "1.1.1.1",
            VerificationCodeService.PURPOSE_MY_CARD)).isTrue();
        // 查卡码消费后不能用于其它用途
        service.putCode("u@example.com", "222222", future, VerificationCodeService.PURPOSE_MY_CARD);
        assertThat(service.verify("u@example.com", "222222", "1.1.1.1")).isFalse();
    }

    @Test
    void sendAt模式清空cron备份() {
        var store = new HashMap<String, Object>();
        var client = memoryClient(store);
        var guard = new GoodnightCronGuard(client);
        guard.backup("0 30 20 * * *");
        assertThat(store.containsKey("ConfigMap:" + GoodnightCronGuard.BACKUP_CONFIG_MAP)).isTrue();
        guard.backup("");
        var cm = (ConfigMap) store.get("ConfigMap:" + GoodnightCronGuard.BACKUP_CONFIG_MAP);
        assertThat(cm.getData()).doesNotContainKey(GoodnightCronGuard.CRON_KEY);
    }

    private static ExtensionClient memoryClient(Map<String, Object> store) {
        var client = mock(ExtensionClient.class);
        when(client.fetch(any(Class.class), anyString())).thenAnswer(inv -> {
            Class<?> type = inv.getArgument(0);
            String name = inv.getArgument(1);
            var value = store.get(type.getSimpleName() + ":" + name);
            return value == null ? Optional.empty() : Optional.of(value);
        });
        doAnswer(inv -> {
            var ext = inv.getArgument(0);
            store.put(ext.getClass().getSimpleName() + ":" + ((ConfigMap) ext).getMetadata().getName(), ext);
            return null;
        }).when(client).create(any());
        doAnswer(inv -> {
            var ext = inv.getArgument(0);
            store.put(ext.getClass().getSimpleName() + ":" + ((ConfigMap) ext).getMetadata().getName(), ext);
            return null;
        }).when(client).update(any());
        return client;
    }
}
