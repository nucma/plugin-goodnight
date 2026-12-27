package run.halo.goodnight;

import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * MCP 工具的条件注册。
 *
 * <p>必须用字符串形式的类条件：官方 MCP Server 未安装时，运行时类路径上没有这些 API 类，
 * 直接引用会导致本插件启动失败。装上 MCP Server 后 Bean 才会注册，工具自动出现在
 * 「工具 → MCP 服务」，由管理员在访问密钥里逐项授权。</p>
 */
@Configuration
@ConditionalOnClass(name = "run.halo.mcpserver.api.McpToolProvider")
public class McpToolConfiguration {

    @Bean
    GoodnightMcpReadToolProvider goodnightMcpReadToolProvider(
        ReactiveExtensionClient client,
        GoodnightSettingStore settingStore,
        UnsubscribeService unsubscribeService) {
        return new GoodnightMcpReadToolProvider(client, settingStore, unsubscribeService);
    }

    @Bean
    GoodnightMcpWriteToolProvider goodnightMcpWriteToolProvider(
        ReactiveExtensionClient client,
        GoodnightSendExecutor sendExecutor,
        GoodnightMailService mailService,
        SignupReceiptMailService receiptMailService,
        GoodnightLetterBodyStore bodyStore) {
        return new GoodnightMcpWriteToolProvider(client, sendExecutor, mailService, receiptMailService, bodyStore);
    }
}
