package run.halo.cardflip;

import reactor.core.publisher.Mono;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 抽卡 ConfigMap 读取辅助。
 *
 * <p>Halo 对不存在的扩展抛 {@code ExtensionNotFoundException}（仅核心运行时提供，插件 API 无此类型），
 * 这里只把该异常折算为空结果（首次安装时 ConfigMap 尚未创建），其它读取错误继续向上传播，
 * 避免瞬时错误被当成空数据把额度或累计计数清空。</p>
 */
final class CardFlipConfigMaps {

    private CardFlipConfigMaps() {
    }

    static Mono<ConfigMap> fetch(ReactiveExtensionClient client, String name) {
        return Mono.defer(() -> {
            var result = client.fetch(ConfigMap.class, name);
            return result == null ? Mono.<ConfigMap>empty() : result;
        }).onErrorResume(CardFlipConfigMaps::isNotFound, e -> Mono.empty());
    }

    static boolean isNotFound(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if ("ExtensionNotFoundException".equals(current.getClass().getSimpleName())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
