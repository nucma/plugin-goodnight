package run.halo.goodnight;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * 评价表单短网址：GET /goodnightstar 直接打开活动评价表单页面。
 *
 * <p>Halo 会把插件上下文中的 RouterFunction Bean 注册到全局路由，因此游客可直接访问根路径。
 * 页面内容仍是插件内的 evaluation-form.html，文案与标签继续由后台「活动评价 → 表单配置」控制。
 */
@Configuration
@RequiredArgsConstructor
public class GoodnightStarRoute {

    private final EvaluationEndpoint evaluationEndpoint;

    @Bean
    public RouterFunction<ServerResponse> goodnightStarRouterFunction() {
        return route()
            .GET("/goodnightstar", evaluationEndpoint::formPage)
            .GET("/goodnightstar/", evaluationEndpoint::formPage)
            .build();
    }
}
