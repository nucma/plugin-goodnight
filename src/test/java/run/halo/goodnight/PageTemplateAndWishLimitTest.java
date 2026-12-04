package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** 模板切换白名单与晚安内容 20 字下限的回归测试。 */
class PageTemplateAndWishLimitTest {

    @Test
    void 模板白名单与权限声明确认存在() throws IOException {
        var endpoint = read("src/main/java/run/halo/goodnight/GoodnightAdminEndpoint.java");
        for (var template : new String[] {
            "page_goodnight.html", "page_goodnight_heytea.html"}) {
            assertTrue(endpoint.contains("\"" + template + "\""),
                "模板白名单必须含 " + template);
        }
        assertFalse(endpoint.contains("page_goodnight_starry.html"), "模板白名单不得含星夜手记");
        assertTrue(endpoint.contains("/letters"), "后台应提供多条定时任务列表接口");
        assertTrue(endpoint.contains("/test"), "每条任务应可单独测试发信");
        assertTrue(endpoint.contains("\"/page-template\""), "必须声明 /page-template 路由");
        var role = read("src/main/resources/extensions/roleTemplate.yaml");
        assertTrue(role.contains("page-template"), "roleTemplate 必须声明 page-template 资源");
    }

    @Test
    void 晚安内容不足20字被拒且20字通过字段校验() throws Exception {
        var endpoint = new GoodnightPublicEndpoint(
            mock(ReactiveExtensionClient.class), mock(GoodnightSetting.class),
            mock(VerificationCodeService.class), mock(io.github.resilience4j.ratelimiter.RateLimiterRegistry.class),
            mock(UnsubscribeService.class), mock(IpLocationService.class));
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
            "x@qq.com", "123456", "小明", "某大学", "某校墙", wish, "dev-1");
    }

    private static String read(String path) throws IOException {
        try (var in = java.nio.file.Files.newInputStream(java.nio.file.Path.of(path))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
