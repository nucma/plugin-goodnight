package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.mcpserver.api.McpToolDefinition;

/** MCP 工具契约：工具名唯一、Schema 合法、写工具必须明确标注副作用。 */
class McpToolContractTest {

    @Test
    void 只读工具名唯一且Schema合法() {
        var client = org.mockito.Mockito.mock(ReactiveExtensionClient.class);
        var settingStore = org.mockito.Mockito.mock(GoodnightSettingStore.class);
        var unsub = org.mockito.Mockito.mock(UnsubscribeService.class);
        var provider = new GoodnightMcpReadToolProvider(client, settingStore, unsub, new GoodnightMcpAuth(null));

        var tools = provider.tools().collectList().block();
        assertNotNull(tools);
        assertEquals(9, tools.size());

        var names = new HashSet<String>();
        for (var t : tools) {
            assertTrue(names.add(t.name()), "工具名必须唯一: " + t.name());
            assertTrue(t.name().matches("[a-z][a-z0-9_]*"), "工具名须 snake_case: " + t.name());
            assertSchema(t);
            assertTrue(t.annotations().readOnlyHint(), "只读工具须标 readOnly: " + t.name());
            assertNotNull(t.handler(), "工具须有 handler: " + t.name());
            assertNotNull(t.permission(), "工具须有 permission: " + t.name());
        }
    }

    @Test
    void 写工具名唯一且标注副作用() {
        var client = org.mockito.Mockito.mock(ReactiveExtensionClient.class);
        var executor = org.mockito.Mockito.mock(GoodnightSendExecutor.class);
        var mail = org.mockito.Mockito.mock(GoodnightMailService.class);
        var receipt = org.mockito.Mockito.mock(SignupReceiptMailService.class);
        var provider = new GoodnightMcpWriteToolProvider(client, executor, mail, receipt,
            org.mockito.Mockito.mock(GoodnightLetterBodyStore.class),
            org.mockito.Mockito.mock(run.halo.app.extension.ExtensionClient.class),
            org.mockito.Mockito.mock(GoodnightResendService.class),
            new GoodnightMcpAuth(null));

        var tools = provider.tools().collectList().block();
        assertNotNull(tools);
        assertEquals(8, tools.size());

        var names = new HashSet<String>();
        for (var t : tools) {
            assertTrue(names.add(t.name()), "工具名必须唯一: " + t.name());
            assertTrue(t.name().matches("[a-z][a-z0-9_]*"), "工具名须 snake_case: " + t.name());
            assertSchema(t);
            assertFalse(t.annotations().readOnlyHint(), "写工具不得标只读: " + t.name());
            assertTrue(t.annotations().destructiveHint(), "写工具须标 destructive: " + t.name());
        }
    }

    @Test
    void 读写工具名无交叉冲突() {
        var client = org.mockito.Mockito.mock(ReactiveExtensionClient.class);
        var read = new GoodnightMcpReadToolProvider(client,
            org.mockito.Mockito.mock(GoodnightSettingStore.class),
            org.mockito.Mockito.mock(UnsubscribeService.class),
            new GoodnightMcpAuth(null)).tools().collectList().block();
        var write = new GoodnightMcpWriteToolProvider(client,
            org.mockito.Mockito.mock(GoodnightSendExecutor.class),
            org.mockito.Mockito.mock(GoodnightMailService.class),
            org.mockito.Mockito.mock(SignupReceiptMailService.class),
            org.mockito.Mockito.mock(GoodnightLetterBodyStore.class),
            org.mockito.Mockito.mock(run.halo.app.extension.ExtensionClient.class),
            org.mockito.Mockito.mock(GoodnightResendService.class),
            new GoodnightMcpAuth(null)).tools().collectList().block();

        var readNames = new HashSet<String>();
        read.forEach(t -> readNames.add(t.name()));
        for (var t : write) {
            assertFalse(readNames.contains(t.name()), "读写工具名不得冲突: " + t.name());
        }
        assertEquals(17, readNames.size() + write.size());
    }

    @Test
    void 无角色时MCP工具权限回调与处理器均拒绝执行() {
        var client = org.mockito.Mockito.mock(ReactiveExtensionClient.class);
        var provider = new GoodnightMcpWriteToolProvider(client,
            org.mockito.Mockito.mock(GoodnightSendExecutor.class),
            org.mockito.Mockito.mock(GoodnightMailService.class),
            org.mockito.Mockito.mock(SignupReceiptMailService.class),
            org.mockito.Mockito.mock(GoodnightLetterBodyStore.class),
            org.mockito.Mockito.mock(run.halo.app.extension.ExtensionClient.class),
            org.mockito.Mockito.mock(GoodnightResendService.class),
            new GoodnightMcpAuth(null));
        var tools = provider.tools().collectList().block();
        assertNotNull(tools);
        for (var t : tools) {
            var allowed = t.permission().check(
                new run.halo.mcpserver.api.McpToolInvocation(t.name(), Map.of())).block();
            assertEquals(Boolean.FALSE, allowed, "无管理角色时 permission 必须拒绝: " + t.name());
            var result = t.handler().execute(
                new run.halo.mcpserver.api.McpToolInvocation(t.name(), Map.of())).block();
            assertNotNull(result);
            assertTrue(result.error(), "无管理角色时 handler 必须返回错误: " + t.name());
            assertTrue(result.textContent().contains("FORBIDDEN"), "须返回 FORBIDDEN: " + t.name());
        }
    }

    @Test
    void 写工具高危操作必须带confirm参数() {
        var client = org.mockito.Mockito.mock(ReactiveExtensionClient.class);
        var provider = new GoodnightMcpWriteToolProvider(client,
            org.mockito.Mockito.mock(GoodnightSendExecutor.class),
            org.mockito.Mockito.mock(GoodnightMailService.class),
            org.mockito.Mockito.mock(SignupReceiptMailService.class),
            org.mockito.Mockito.mock(GoodnightLetterBodyStore.class),
            org.mockito.Mockito.mock(run.halo.app.extension.ExtensionClient.class),
            org.mockito.Mockito.mock(GoodnightResendService.class),
            new GoodnightMcpAuth(null));
        var tools = provider.tools().collectList().block();
        assertNotNull(tools);
        for (var name : List.of("send_to_all", "send_letter_now", "delete_signup", "delete_waitlist",
            "restore_unsubscribe", "mail_to_signup", "test_mail")) {
            var def = tools.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
            var props = (Map<?, ?>) def.inputSchema().get("properties");
            assertTrue(props.containsKey("confirm"), "高危写工具须声明 confirm 参数: " + name);
        }
    }

    private static void assertSchema(McpToolDefinition t) {
        var schema = t.inputSchema();
        assertNotNull(schema, "须有 inputSchema: " + t.name());
        assertEquals("object", schema.get("type"), "Schema 类型须 object: " + t.name());
        assertNotNull(schema.get("properties"), "须有 properties: " + t.name());
    }
}
