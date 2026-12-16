package run.halo.goodnight;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import run.halo.mcpserver.api.McpToolDefinition;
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
            .permission(invocation -> reactor.core.publisher.Mono.just(true));
        return readOnly
            ? builder.annotations(run.halo.mcpserver.api.McpToolAnnotations.readOnly(description))
            : builder.annotations(run.halo.mcpserver.api.McpToolAnnotations.defaults(description));
    }

    /** 报名对象转可展示 Map（只含必要字段，不含 IP/设备号等隐私）。 */
    static Map<String, Object> signupView(Signup s) {
        var m = new LinkedHashMap<String, Object>();
        if (s == null || s.getSpec() == null) return m;
        var spec = s.getSpec();
        m.put("name", s.getMetadata() == null ? "" : s.getMetadata().getName());
        m.put("email", nz(spec.getEmail()));
        m.put("nickname", nz(spec.getNickname()));
        m.put("school", nz(spec.getSchool()));
        m.put("wish", nz(spec.getWish()));
        m.put("status", nz(spec.getStatus()));
        m.put("exchangeSelected", spec.isExchangeSelected());
        return m;
    }

    static String nz(String s) {
        return s == null ? "" : s;
    }

    static List<Map<String, Object>> signupsView(List<Signup> signups) {
        return signups.stream().map(McpToolSupport::signupView).toList();
    }
}
