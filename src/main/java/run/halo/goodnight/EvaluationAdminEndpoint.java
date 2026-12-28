package run.halo.goodnight;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.util.LinkedHashMap;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.plugin.ApiVersion;

/**
 * 活动评价后台动作端点（走 Halo 网站后台登录权限，由 roleTemplate.yaml 控制）：
 *
 * <ul>
 *   <li>GET    /evaluation/analytics     → 综合分数分析与多维统计</li>
 *   <li>GET    /evaluation/list          → 分页查看大家填写的评价数据</li>
 *   <li>GET    /evaluation/-/export.csv  → 导出全部评价 CSV</li>
 *   <li>DELETE /evaluation/{name}        → 删除单条评价</li>
 *   <li>GET    /evaluation/form          → 读取表单可编辑文案与标签</li>
 *   <li>PUT    /evaluation/form          → 保存表单可编辑文案与标签</li>
 *   <li>POST   /evaluation/form/reset    → 恢复默认表单配置</li>
 * </ul>
 *
 * <p>路径用单数 evaluation，避开评价 CRD 复数 evaluations 的核心 CRUD 路由，否则会被
 * 核心 ExtensionGetEndpoint 抢先匹配成「按 name 查询 Evaluation」而返回 404。</p>
 *
 * <p>在网站后台「晚安 → 活动评价」模块中调用，不单独建后台。</p>
 */
@Component
@RequiredArgsConstructor
@ApiVersion("goodnight.plugin.halo.run/v1alpha1")
public class EvaluationAdminEndpoint implements CustomEndpoint {

    private final EvaluationService service;
    private final EvaluationFormStore formStore;

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("goodnight.plugin.halo.run/v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "goodnight.plugin.halo.run/v1alpha1/EvaluationAdmin";
        return route()
            .GET("/evaluation/analytics", this::analytics,
                builder -> builder.operationId("GetGoodnightEvaluationAnalytics")
                    .description("活动评价综合分数与多维分析").tag(tag))
            .GET("/evaluation/list", this::list,
                builder -> builder.operationId("ListGoodnightEvaluations")
                    .description("分页查看活动评价明细").tag(tag))
            .GET("/evaluation/-/export.csv", this::exportCsv,
                builder -> builder.operationId("ExportGoodnightEvaluations")
                    .description("导出全部活动评价 CSV").tag(tag))
            .DELETE("/evaluation/{name}", this::delete,
                builder -> builder.operationId("DeleteGoodnightEvaluation")
                    .description("删除单条活动评价").tag(tag))
            .GET("/evaluation/form", this::getForm,
                builder -> builder.operationId("GetGoodnightEvaluationFormConfig")
                    .description("读取表单可编辑文案与选项标签").tag(tag))
            .PUT("/evaluation/form", this::saveForm,
                builder -> builder.operationId("SaveGoodnightEvaluationFormConfig")
                    .description("保存表单可编辑文案与选项标签").tag(tag))
            .POST("/evaluation/form/reset", this::resetForm,
                builder -> builder.operationId("ResetGoodnightEvaluationFormConfig")
                    .description("恢复默认表单配置").tag(tag))
            .build();
    }

    private Mono<ServerResponse> analytics(ServerRequest request) {
        return formStore.get()
            .flatMap(cfg -> service.analytics(cfg))
            .flatMap(data -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON).bodyValue(data));
    }

    private Mono<ServerResponse> list(ServerRequest request) {
        var query = new LinkedHashMap<String, String>();
        request.queryParams().forEach((key, values) ->
            query.put(key, values == null || values.isEmpty() ? "" : values.get(0)));
        return service.list(query).flatMap(data -> ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON).bodyValue(data));
    }

    private Mono<ServerResponse> exportCsv(ServerRequest request) {
        return service.csv().flatMap(csv -> ServerResponse.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=goodnight-evaluations.csv")
            .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .bodyValue(csv));
    }

    private Mono<ServerResponse> delete(ServerRequest request) {
        var name = request.pathVariable("name");
        return service.delete(name)
            .flatMap(v -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(java.util.Map.of("ok", true)))
            .switchIfEmpty(ServerResponse.badRequest().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(java.util.Map.of("message", "未找到该条评价")));
    }

    private Mono<ServerResponse> getForm(ServerRequest request) {
        return formStore.get().flatMap(cfg -> ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON).bodyValue(cfg));
    }

    private Mono<ServerResponse> saveForm(ServerRequest request) {
        return request.bodyToMono(EvaluationFormConfig.class)
            .flatMap(formStore::save)
            .flatMap(cfg -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON).bodyValue(cfg));
    }

    private Mono<ServerResponse> resetForm(ServerRequest request) {
        return formStore.save(EvaluationFormConfig.defaults())
            .flatMap(cfg -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON).bodyValue(cfg));
    }
}
