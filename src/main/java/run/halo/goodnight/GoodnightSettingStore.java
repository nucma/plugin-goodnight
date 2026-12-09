package run.halo.goodnight;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 把 BasicConfig 读写到插件 ConfigMap 的 basic 键。
 *
 * <p>Halo 原生设置页（settings.yaml）与插件自定义后台都写同一份 ConfigMap，
 * 两个入口看到的是同一份配置。写入用 reactive client 的 fetch→putDataItem→update，
 * ConfigMap 不存在则 create。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSettingStore {

    /** 与 plugin.yaml 的 configMapName 一致。 */
    public static final String CONFIG_MAP_NAME = "plugin-goodnight-configmap";

    private final ReactiveExtensionClient client;

    // 自建 mapper：既不依赖 Spring 注入的 bean（插件上下文隔离，注入会启动 FAILED），
    // 也不用 Halo 标记 removal 的 JsonUtils。BasicConfig 全是 String/数字/集合，裸 mapper 足够。
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 读取配置（与 ReactiveSettingFetcher 读同一份数据）。 */
    public Mono<GoodnightSetting.BasicConfig> get() {
        return client.fetch(ConfigMap.class, CONFIG_MAP_NAME)
            .map(cm -> {
                var raw = cm.getData() == null ? null : cm.getData().get(GoodnightSetting.GROUP);
                if (raw == null || raw.isBlank()) {
                    return GoodnightSetting.defaults();
                }
                try {
                    var cfg = MAPPER.readValue(raw, GoodnightSetting.BasicConfig.class);
                    return cfg == null ? GoodnightSetting.defaults() : normalize(cfg);
                } catch (Exception e) {
                    log.warn("解析晚安计划配置失败，按默认配置处理: {}", e.toString());
                    return GoodnightSetting.defaults();
                }
            })
            .defaultIfEmpty(GoodnightSetting.defaults())
            .onErrorReturn(GoodnightSetting.defaults());
    }

    /** 保存配置：合并默认值后写入 basic 键。 */
    public Mono<GoodnightSetting.BasicConfig> save(GoodnightSetting.BasicConfig input) {
        var cfg = normalize(input == null ? new GoodnightSetting.BasicConfig() : input);
        final String json;
        try {
            json = MAPPER.writeValueAsString(cfg);
        } catch (Exception e) {
            throw new IllegalStateException("序列化晚安计划配置失败", e);
        }
        return client.fetch(ConfigMap.class, CONFIG_MAP_NAME)
            .flatMap(existing -> {
                var data = existing.getData() == null ? new HashMap<String, String>() : new HashMap<>(existing.getData());
                data.put(GoodnightSetting.GROUP, json);
                existing.setData(data);
                return client.update(existing).thenReturn(cfg);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var cm = new ConfigMap();
                var metadata = new Metadata();
                metadata.setName(CONFIG_MAP_NAME);
                cm.setMetadata(metadata);
                var data = new HashMap<String, String>();
                data.put(GoodnightSetting.GROUP, json);
                cm.setData(data);
                return client.create(cm).thenReturn(cfg);
            }));
    }

    /** 兜底缺省字段，避免旧数据缺 key 导致 NPE。 */
    private static GoodnightSetting.BasicConfig normalize(GoodnightSetting.BasicConfig cfg) {
        if (cfg.getTexts() == null) {
            cfg.setTexts(new java.util.LinkedHashMap<>());
        }
        if (cfg.getMailAccounts() == null) {
            cfg.setMailAccounts(new java.util.ArrayList<>());
        }
        if (cfg.getAllowedSchools() == null) {
            cfg.setAllowedSchools(java.util.List.of());
        }
        if (cfg.getSchoolQuotas() == null) {
            cfg.setSchoolQuotas(new java.util.HashMap<>());
        }
        if (cfg.getQuotaMode() == null || cfg.getQuotaMode().isBlank()) {
            cfg.setQuotaMode("total");
        }
        if (cfg.getConsoleCode() == null) {
            cfg.setConsoleCode("");
        }
        if (cfg.getSignupStartAt() == null) {
            cfg.setSignupStartAt("");
        }
        if (cfg.getSignupEndAt() == null) {
            cfg.setSignupEndAt("");
        }
        if (cfg.getUnsubscribeSecret() == null) {
            cfg.setUnsubscribeSecret("");
        }
        if (cfg.getSiteBaseUrl() == null) {
            cfg.setSiteBaseUrl("");
        }
        return cfg;
    }
}
