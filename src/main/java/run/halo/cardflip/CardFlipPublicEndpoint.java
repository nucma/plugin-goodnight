package run.halo.cardflip;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.plugin.ApiVersion;

/**
 * 抽卡上报的公开接口（Halo 插件 CustomEndpoint 约定）。
 *
 * <p>为什么必须走这里：Halo 的 Spring Security CSRF filter 只对<b>非 {@code /apis/} 前缀</b>的
 * 自定义 POST 路由生效，{@code POST /cardflip/api/record} 会被拦成 403 ⇒
 * {@code drawStore.recordDraw()} 永不执行 ⇒ 每日额度永远扣不上、超次置灰永不触发。</p>
 *
 * <p>Halo 把插件 CustomEndpoint 的路由挂在 {@code /apis/{groupVersion}/{路由路径}} 下
 * （与 PluginGoodnight 的 {@code /apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/signups}
 * 同一套约定），该前缀：① 匿名可访问；② 不受 CSRF 拦截。
 * 最终地址：{@code POST /apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/records}。</p>
 */
@Component
@ApiVersion("api.plugin.halo.run/v1alpha1")
public class CardFlipPublicEndpoint implements CustomEndpoint {

    private final CardFlipRouter router;

    public CardFlipPublicEndpoint(CardFlipRouter router) {
        this.router = router;
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        // 路由路径里要带插件名：Halo 拼成 /apis/{groupVersion}{path}
        return RouterFunctions.route()
            .POST("/plugins/PluginGoodnight/records", router::record)
            .POST("/plugins/PluginGoodnight/my-card", router::myCard)
            .POST("/plugins/PluginGoodnight/my-card/send-code", router::sendMyCardCode)
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("api.plugin.halo.run/v1alpha1");
    }
}
