package run.halo.cardflip;

import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 抽卡插件并入晚安插件后的设置迁移。
 *
 * <p>旧 {@code plugin-cardflip-configmap} 里的 {@code basic}/{@code copy} 原样复制到
 * {@code plugin-goodnight-configmap} 的 {@code cardflip_basic}/{@code cardflip_copy}；
 * 只补空键、永不覆盖已有配置，旧 ConfigMap 不存在或目标已存在时静默跳过。</p>
 */
@Slf4j
@Component
public class CardFlipSettingsMigration {

    static final String OLD_SETTINGS_CM = "plugin-cardflip-configmap";
    static final String SETTINGS_CM = "plugin-goodnight-configmap";
    private static final String OLD_BASIC_KEY = "basic";
    private static final String OLD_COPY_KEY = "copy";

    private final ReactiveExtensionClient client;

    public CardFlipSettingsMigration(ReactiveExtensionClient client) {
        this.client = client;
    }

    public Mono<Void> migrateOnce() {
        return client.fetch(ConfigMap.class, OLD_SETTINGS_CM)
            .flatMap(old -> {
                Map<String, String> oldData = old.getData();
                if (oldData == null || oldData.isEmpty()) {
                    return Mono.empty();
                }
                var basic = oldData.get(OLD_BASIC_KEY);
                var copy = oldData.get(OLD_COPY_KEY);
                if (isBlank(basic) && isBlank(copy)) {
                    return Mono.empty();
                }
                return client.fetch(ConfigMap.class, SETTINGS_CM)
                    .defaultIfEmpty(newConfigMap())
                    .flatMap(target -> {
                        Map<String, String> data = target.getData() == null
                            ? new HashMap<>() : new HashMap<>(target.getData());
                        boolean changed = false;
                        if (isBlank(data.get(CardFlipSetting.GROUP)) && !isBlank(basic)) {
                            data.put(CardFlipSetting.GROUP, basic);
                            changed = true;
                        }
                        if (isBlank(data.get(CardFlipSetting.COPY_GROUP)) && !isBlank(copy)) {
                            data.put(CardFlipSetting.COPY_GROUP, copy);
                            changed = true;
                        }
                        if (!changed) {
                            return Mono.empty();
                        }
                        boolean isNew = target.getMetadata() == null || target.getMetadata().getVersion() == null;
                        if (isNew) {
                            Metadata metadata = new Metadata();
                            metadata.setName(SETTINGS_CM);
                            target.setMetadata(metadata);
                        }
                        target.setData(data);
                        Mono<ConfigMap> write = isNew ? client.create(target) : client.update(target);
                        return write
                            .doOnSuccess(saved -> log.info("抽卡设置已从旧 ConfigMap 迁移到 {}", SETTINGS_CM))
                            .then();
                    });
            });
    }

    private static ConfigMap newConfigMap() {
        ConfigMap cm = new ConfigMap();
        Metadata metadata = new Metadata();
        metadata.setName(SETTINGS_CM);
        cm.setMetadata(metadata);
        cm.setData(new HashMap<>());
        return cm;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
