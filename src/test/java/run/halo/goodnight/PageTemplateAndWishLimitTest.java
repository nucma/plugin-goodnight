package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** 模板切换已移除与晚安内容 20 字下限的回归测试。 */
class PageTemplateAndWishLimitTest {

    @Test
    void 模板切换已彻底移除且其余接口完好() throws IOException {
        var endpoint = read("src/main/java/run/halo/goodnight/GoodnightAdminEndpoint.java");
        assertFalse(endpoint.contains("/page-template"), "不得再声明 /page-template 路由");
        assertFalse(endpoint.contains("page_goodnight_heytea.html"), "不得再引用喜茶模板");
        assertFalse(endpoint.contains("PageTemplate"), "不得再保留模板切换 DTO");
        assertTrue(endpoint.contains("/letters"), "后台应提供多条定时任务列表接口");
        assertTrue(endpoint.contains("/test"), "每条任务应可单独测试发信");
        var role = read("src/main/resources/extensions/roleTemplate.yaml");
        assertFalse(role.contains("page-template"), "roleTemplate 不得再声明 page-template 资源");
    }

    @Test
    void 报名创建不等待IP归属地且回执异步派发() throws IOException {
        var endpoint = read("src/main/java/run/halo/goodnight/GoodnightPublicEndpoint.java");
        assertTrue(endpoint.contains("client.create(toEntity(b, ip, \"\", \"\"))"),
            "报名应先以空省市落库，不再等待外部 IP 归属地查询");
        assertFalse(endpoint.contains(".map(loc -> client.create("),
            "map 会让 create 永不执行，却仍返回报名成功");
        assertFalse(endpoint.contains("ipLocationService.locate(ip)\n                    .flatMap(loc -> client.create("),
            "IP 归属地查询不得阻塞报名落库");
        assertTrue(endpoint.contains("Mono.defer(() -> receiptMailService.send(signup))"),
            "回执邮件渲染应延迟到订阅时执行，避免异常影响报名");
        assertTrue(endpoint.contains(".subscribeOn(Schedulers.boundedElastic())"),
            "回执邮件应在独立线程异步派发");
    }

    @Test
    void 自动提交提示文案会升级旧默认值但不覆盖自定义() {
        var old = "，请在下方填写 6 位验证码完成报名。";
        var updated = "，填好后自动提交报名。";
        assertEquals(updated, GoodnightTexts.merge(java.util.Map.of("modal.sub.after", old))
            .get("modal.sub.after"));
        var custom = "，请手动点确认按钮。";
        assertEquals(custom, GoodnightTexts.merge(java.util.Map.of("modal.sub.after", custom))
            .get("modal.sub.after"));
        assertEquals(updated, GoodnightTexts.defaults().get("modal.sub.after"));
    }

    @Test
    void 晚安内容不足20字被拒且20字通过字段校验() throws Exception {
        var endpoint = new GoodnightPublicEndpoint(
            mock(ReactiveExtensionClient.class), mock(GoodnightSetting.class),
            mock(VerificationCodeService.class), mock(io.github.resilience4j.ratelimiter.RateLimiterRegistry.class),
            mock(UnsubscribeService.class), mock(IpLocationService.class),
            mock(SignupReceiptMailService.class), mock(GoodnightSecretStore.class));
        Method validate = GoodnightPublicEndpoint.class.getDeclaredMethod(
            "validateFields", GoodnightPublicEndpoint.SignupRequest.class);
        validate.setAccessible(true);

        var tooShort = request("一".repeat(19));
        Object shortMono = validate.invoke(endpoint, tooShort);
        var error = assertThrows(Exception.class, () -> ((Mono<?>) shortMono).block());
        assertTrue(error.toString().contains("至少要写 20 个字"), error.toString());

        var ok = request("一".repeat(20));
        Object result = validate.invoke(endpoint, ok);
        assertNotNull(result);
        assertInstanceOf(Mono.class, result);
        assertNotNull(((Mono<?>) result).block(), "20 字以上应通过字段校验");
    }

    private static GoodnightPublicEndpoint.SignupRequest request(String wish) {
        return new GoodnightPublicEndpoint.SignupRequest(
            "x@qq.com", "123456", "小明", "某大学", "某校墙", wish, "dev-1", Boolean.TRUE);
    }

    private static String read(String path) throws IOException {
        try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of(path))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
