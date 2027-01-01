package run.halo.goodnight;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import run.halo.mcpserver.api.McpToolDefinition;
import run.halo.mcpserver.api.McpToolInvocation;
import run.halo.mcpserver.api.McpToolResult;

/** MCP 工具的公共辅助：参数读取、Schema 构造、结果封装。 */
final class McpToolSupport {

    private McpToolSupport() {}

    /** 空对象 Schema：所有工具入参统一为 object（无入参工具也用它）。 */
    static Map<String, Object> emptySchema() {
        return Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
    }

    /** 带字符串属性的 object Schema。 */
    static Map<String, Object> stringSchema(String... names) {
        var props = new LinkedHashMap<String, Object>();
        for (var name : names) {
            props.put(name, Map.of("type", "string"));
        }
        return Map.of("type", "object", "properties", props, "additionalProperties", false);
    }

    static String str(Map<String, Object> args, String key) {
        var v = args == null ? null : args.get(key);
        return v == null ? "" : v.toString().trim();
    }

    static Map<String, Object> ok(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return McpToolResult.success(m).structuredContent();
    }

    static McpToolResult okResult(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return McpToolResult.success(m);
    }

    static McpToolResult error(String code, String message) {
        return McpToolResult.error(code, message);
    }

    /** 工具描述统一构造器，减少重复样板。 */
    static McpToolDefinition.Builder tool(String name, String description, String displayTitle,
                                          Map<String, Object> schema, boolean readOnly) {
        var builder = McpToolDefinition.builder()
            .name(name)
            .description(description)
            .displayTitle(displayTitle)
            .category("晚安计划")
            .inputSchema(schema)
            // 默认拒绝；由 guarded(...) 按调用者角色覆盖为允许，避免漏配权限回调时恒放行
            .permission(invocation -> Mono.just(false));
        return readOnly
            ? builder.annotations(run.halo.mcpserver.api.McpToolAnnotations.readOnly(description))
            : builder.annotations(run.halo.mcpserver.api.McpToolAnnotations.defaults(description));
    }

    /**
     * 用角色校验包住工具定义：permission 回调与 handler 执行前都会校验调用者权限，
     * 无权限时返回 FORBIDDEN。即使 MCP Server 侧漏检，handler 自身也不会执行。
     */
    static McpToolDefinition guarded(McpToolDefinition def, Supplier<Mono<Boolean>> permission,
                                      String deniedMessage) {
        return McpToolDefinition.builder()
            .name(def.name())
            .title(def.title())
            .description(def.description())
            .displayTitle(def.displayTitle())
            .displayDescription(def.displayDescription())
            .category(def.category())
            .inputSchema(def.inputSchema())
            .outputSchema(def.outputSchema())
            .annotations(def.annotations())
            .permission(invocation -> permission.get())
            .handler(invocation -> permission.get().flatMap(granted -> Boolean.TRUE.equals(granted)
                ? def.handler().execute(invocation)
                : Mono.just(McpToolResult.error("FORBIDDEN", deniedMessage))))
            .build();
    }

    /** 邮件地址脱敏：只保留首字符与域名，读工具不返回完整 PII。 */
    static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return "";
        }
        var trimmed = email.trim();
        int at = trimmed.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        var local = trimmed.substring(0, at);
        var head = local.length() <= 1 ? local : local.substring(0, 1);
        return head + "***" + trimmed.substring(at);
    }

    /** 报名对象转可展示 Map（只含必要字段；邮箱脱敏，不含寄语全文/IP/设备号等隐私）。 */
    static Map<String, Object> signupView(Signup s) {
        var m = new LinkedHashMap<String, Object>();
        if (s == null || s.getSpec() == null) return m;
        var spec = s.getSpec();
        m.put("name", s.getMetadata() == null ? "" : s.getMetadata().getName());
        m.put("email", maskEmail(spec.getEmail()));
        m.put("nickname", nz(spec.getNickname()));
        m.put("school", nz(spec.getSchool()));
        m.put("status", nz(spec.getStatus()));
        m.put("exchangeSelected", !Boolean.FALSE.equals(spec.getExchangeSelected()));
        return m;
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }

    static List<Map<String, Object>> signupsView(List<Signup> signups) {
        return signups.stream().map(McpToolSupport::signupView).toList();
    }
}
