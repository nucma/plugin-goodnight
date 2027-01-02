package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/** HALO-282：后台交换同意补录入口必须响应式更新，且只改 consent。 */
@ExtendWith(MockitoExtension.class)
class GoodnightExchangeConsentTest {

    @Mock
    private ReactiveExtensionClient extensionClient;

    @InjectMocks
    private GoodnightAdminEndpoint endpoint;

    @Test
    void setExchangeConsentPersistsOnlyConsent() throws Exception {
        var signup = signup("signup-1", false);
        when(extensionClient.fetch(Signup.class, "signup-1")).thenReturn(Mono.just(signup));
        when(extensionClient.update(any(Signup.class))).thenAnswer(inv -> Mono.just(inv.getArgument(0)));

        var resp = invoke(new GoodnightAdminEndpoint.ExchangeConsentRequest(true), "signup-1");
        assertEquals(200, resp.statusCode().value());
        assertTrue(Boolean.TRUE.equals(signup.getSpec().getExchangeSelected()));
        assertEquals("原始寄语", signup.getSpec().getWish());
        verify(extensionClient).update(signup);
    }

    @Test
    void setExchangeConsentReturns404WhenMissing() throws Exception {
        when(extensionClient.fetch(Signup.class, "missing")).thenReturn(Mono.empty());
        var resp = invoke(new GoodnightAdminEndpoint.ExchangeConsentRequest(true), "missing");
        assertEquals(404, resp.statusCode().value());
        verify(extensionClient, never()).update(any(Signup.class));
    }

    private ServerResponse invoke(GoodnightAdminEndpoint.ExchangeConsentRequest body, String name)
        throws Exception {
        var request = mock(ServerRequest.class);
        when(request.pathVariable("name")).thenReturn(name);
        when(request.bodyToMono(GoodnightAdminEndpoint.ExchangeConsentRequest.class))
            .thenReturn(Mono.just(body));
        Method m = GoodnightAdminEndpoint.class.getDeclaredMethod("setExchangeConsent", ServerRequest.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        var mono = (Mono<ServerResponse>) m.invoke(endpoint, request);
        var resp = mono.block();
        assertEquals(true, resp != null);
        return resp;
    }

    private static Signup signup(String name, boolean consent) {
        var s = new Signup();
        var meta = new Metadata();
        meta.setName(name);
        s.setMetadata(meta);
        var spec = new Signup.SignupSpec();
        spec.setEmail("test@example.com");
        spec.setWish("原始寄语");
        spec.setExchangeSelected(consent);
        s.setSpec(spec);
        return s;
    }
}
