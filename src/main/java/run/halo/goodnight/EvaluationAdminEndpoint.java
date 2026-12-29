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
 *   <li>GET    /evaluation/analytics     → 综合分数分析与多维统计（?group= 指定分组，缺省为当前组）</li>
 *   <li>GET    /evaluation/list          → 分页查看大家填写的评价数据（?group= 同上）</li>
 *   <li>GET    /evaluation/-/export.csv  → 导出指定分组评价 CSV</li>
 *   <li>DELETE /evaluation/{name}        → 删除单条评价</li>
 *   <li>GET    /evaluation/groups        → 当前组与已封存组列表</li>
 *   <li>POST   /evaluation/groups/seal   → 封存当前组并开启新的一组（不删除数据）</li>
 *   <li>POST   /evaluation/groups/delete → 删除整组评价（已封存组连同分组记录一并移除）</li>
 *   <li>GET    /evaluation/form          → 读取表单可编辑文案与标签</li>
 *   <li>PUT    /evaluation/form          → 保存表单可编辑文案与标签</li>
 *   <li>POST   /evaluation/form/reset    → 恢复默认表单配置</li>
 *   <li>POST   /evaluation/recompute     → 按当前表单配置重新核算全部评价分数</li>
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
            .GET("/evaluation/groups", this::groups,
                builder -> builder.operationId("ListGoodnightEvaluationGroups")
                    .description("当前组与已封存组列表").tag(tag))
            .POST("/evaluation/groups/seal", this::sealGroup,
                builder -> builder.operationId("SealGoodnightEvaluationGroup")
                    .description("封存当前组并开启新的一组（不删除数据）").tag(tag))
            .POST("/evaluation/groups/delete", this::deleteGroup,
                builder -> builder.operationId("DeleteGoodnightEvaluationGroup")
                    .description("删除整组评价（已封存组连同分组记录一并移除）").tag(tag))
            .GET("/evaluation/form", this::getForm,
                builder -> builder.operationId("GetGoodnightEvaluationFormConfig")
                    .description("读取表单可编辑文案与选项标签").tag(tag))
            .PUT("/evaluation/form", this::saveForm,
                builder -> builder.operationId("SaveGoodnightEvaluationFormConfig")
                    .description("保存表单可编辑文案与选项标签").tag(tag))
            .POST("/evaluation/form/reset", this::resetForm,
                builder -> builder.operationId("ResetGoodnightEvaluationFormConfig")
                    .description("恢复默认表单配置").tag(tag))
            .POST("/evaluation/recompute", this::recompute,
                builder -> builder.operationId("RecomputeGoodnightEvaluations")
                    .description("按当前表单配置重新统计全部评价分数").tag(tag))
            .build();
    }

    private Mono<ServerResponse> analytics(ServerRequest request) {
        var group = request.queryParam("group").orElse("");
        return formStore.get()
            .flatMap(cfg -> service.analytics(cfg, group))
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
        var group = request.queryParam("group").orElse("");
        return service.exportCsv(group).flatMap(csv -> ServerResponse.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=goodnight-evaluations.csv")
            .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .bodyValue(csv));
    }

    private Mono<ServerResponse> groups(ServerRequest request) {
        return service.groups().flatMap(data -> ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON).bodyValue(data));
    }

    private Mono<ServerResponse> sealGroup(ServerRequest request) {
        return service.seal().flatMap(data -> ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON).bodyValue(data));
    }

    private Mono<ServerResponse> deleteGroup(ServerRequest request) {
        return request.bodyToMono(GroupRequest.class)
            .defaultIfEmpty(new GroupRequest(""))
            .map(body -> body == null || body.groupId() == null ? "" : body.groupId())
            .flatMap(service::deleteGroup)
            .flatMap(data -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON).bodyValue(data));
    }

    public record GroupRequest(String groupId) {}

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

    private Mono<ServerResponse> recompute(ServerRequest request) {
        return formStore.get()
            .flatMap(service::recompute)
            .flatMap(result -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON).bodyValue(result));
    }
}
