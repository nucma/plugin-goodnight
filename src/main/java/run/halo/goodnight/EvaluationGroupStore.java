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

/** 活动评价分组存储：写入插件 ConfigMap 的 evaluationGroups 键。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvaluationGroupStore {

    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final ReactiveExtensionClient client;

    public Mono<EvaluationGroupConfig> get() {
        return client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME)
            .map(cm -> {
                var raw = cm.getData() == null ? null : cm.getData().get(EvaluationGroupConfig.CONFIG_KEY);
                if (raw == null || raw.isBlank()) {
                    return EvaluationGroupConfig.defaults();
                }
                try {
                    var cfg = MAPPER.readValue(raw, EvaluationGroupConfig.class);
                    return (cfg == null ? EvaluationGroupConfig.defaults() : cfg).normalize();
                } catch (Exception e) {
                    log.warn("解析活动评价分组配置失败，按默认分组处理: {}", e.toString());
                    return EvaluationGroupConfig.defaults();
                }
            })
            .defaultIfEmpty(EvaluationGroupConfig.defaults())
            .onErrorReturn(EvaluationGroupConfig.defaults());
    }

    public Mono<EvaluationGroupConfig> save(EvaluationGroupConfig input) {
        var cfg = (input == null ? EvaluationGroupConfig.defaults() : input).normalize();
        final String json;
        try {
            json = MAPPER.writeValueAsString(cfg);
        } catch (Exception e) {
            throw new IllegalStateException("序列化活动评价分组配置失败", e);
        }
        return client.fetch(ConfigMap.class, GoodnightSettingStore.CONFIG_MAP_NAME)
            .flatMap(existing -> {
                var data = existing.getData() == null ? new HashMap<String, String>() : new HashMap<>(existing.getData());
                data.put(EvaluationGroupConfig.CONFIG_KEY, json);
                existing.setData(data);
                return client.update(existing).thenReturn(cfg);
            })
            .switchIfEmpty(Mono.defer(() -> {
                var cm = new ConfigMap();
                var meta = new Metadata();
                meta.setName(GoodnightSettingStore.CONFIG_MAP_NAME);
                cm.setMetadata(meta);
                var data = new HashMap<String, String>();
                data.put(EvaluationGroupConfig.CONFIG_KEY, json);
                cm.setData(data);
                return client.create(cm).thenReturn(cfg);
            }));
    }
}
