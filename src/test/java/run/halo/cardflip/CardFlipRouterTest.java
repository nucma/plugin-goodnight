package run.halo.cardflip;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.cardflip.CardFlipRouter.SignupView;

/** 抽卡公开接口安全契约：匿名调试路由下线、GET 副作用下线、卡池脱敏与额度校验。 */
class CardFlipRouterTest {

    private static final String BASE = "/apis/api.plugin.halo.run/v1alpha1";

    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CardFlipSetting setting = mock(CardFlipSetting.class);
    private final CardFlipDrawStore drawStore = mock(CardFlipDrawStore.class);
    private final CardFlipStatsStore statsStore = mock(CardFlipStatsStore.class);

    private WebTestClient web() {
        when(client.listAllNames(any(), any(), any(Sort.class))).thenReturn(Flux.empty());
        var router = new CardFlipRouter(client, setting, drawStore, statsStore);
        var publicEndpoint = new CardFlipPublicEndpoint(router);
        RouterFunction<ServerResponse> api = RouterFunctions.route()
            .path(BASE, publicEndpoint::endpoint)
            .build();
        // CardFlipRouter 自身已匹配 /cardflip/**，无需再嵌套前缀。
        return WebTestClient.bindToRouterFunction(router.and(api)).build();
    }

    private SignupView signup(String name, String status, String email, String wish) {
        var view = new SignupView();
        var meta = new Metadata();
        meta.setName(name);
        view.setMetadata(meta);
        var spec = new SignupView.Spec();
        spec.setStatus(status);
        spec.setEmail(email);
        spec.setWish(wish);
        spec.setNickname("同学");
        spec.setExchangeSelected(true);
        view.setSpec(spec);
        return view;
    }

    @Test
    void diagnosticRoutesAndGetRecordAreGone() {
        var web = web();
        web.get().uri("/cardflip/api/settings-raw").exchange().expectStatus().isNotFound();
        web.get().uri("/cardflip/api/settings-rebuild").exchange().expectStatus().isNotFound();
        web.get().uri("/cardflip/api/record?device=spoof&cardId=gn-exchange-n1-1")
            .exchange().expectStatus().isNotFound();
        web.get().uri("/cardflip/api/my-card?email=a@qq.com")
            .exchange().expectStatus().isNotFound();
    }

    @Test
    void cardsOnlyExposeSentSignupsWithoutUuid() {
        when(client.listAll(any(), any(), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(SignupView.class),
            any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(
                signup("uuid-pending", "PENDING", "p@qq.com", "尚未审核的寄语内容"),
                signup("uuid-sent", "SENT", "s@qq.com", "已经确认公开的寄语内容")));

        web().get().uri("/cardflip/api/cards").exchange()
            .expectStatus().isOk()
            .expectBody()
            .jsonPath("$.count").isEqualTo(1)
            .jsonPath("$.cards[0].body").isEqualTo("已经确认公开的寄语内容")
            .jsonPath("$.cards[0].code").doesNotExist()
            .jsonPath("$.cards[0].source").doesNotExist();
    }

    @Test
    void recordValidatesCardAgainstPoolAndQuota() {
        when(client.listAll(any(), any(), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(org.mockito.ArgumentMatchers.eq(SignupView.class),
            any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(signup("uuid-sent", "SENT", "s@qq.com", "公开寄语内容")));
        var cfg = new CardFlipSetting.BasicConfig();
        cfg.setDailyDrawLimit(1);
        cfg.setAllowDuplicates(false);
        when(setting.get()).thenReturn(Mono.just(cfg));
        when(drawStore.recordDraw(any(), any(), any(), org.mockito.ArgumentMatchers.eq(1),
            org.mockito.ArgumentMatchers.eq(false)))
            .thenReturn(Mono.just(new CardFlipDrawStore.DrawResult(java.util.List.of(CardFlipRouter.cardIdOf("uuid-sent")),
                false, false)));
        when(drawStore.todayDrawTotal()).thenReturn(Mono.just(1));
        when(statsStore.incrementTotal(any())).thenReturn(Mono.just(1L));

        var web = web();
        // 卡池外 cardId 被拒绝
        web.post().uri(BASE + "/plugins/PluginGoodnight/records")
            .bodyValue(Map.of("cardId", "forged-id", "nonce", "n1"))
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.reason").isEqualTo("invalid_card");

        // 合法卡一次成功，同 nonce 重放被拒绝
        var cardId = CardFlipRouter.cardIdOf("uuid-sent");
        web.post().uri(BASE + "/plugins/PluginGoodnight/records")
            .bodyValue(Map.of("cardId", cardId, "nonce", "n2"))
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.ok").isEqualTo(true);
        web.post().uri(BASE + "/plugins/PluginGoodnight/records")
            .bodyValue(Map.of("cardId", cardId, "nonce", "n2"))
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.reason").isEqualTo("duplicate_request");
    }

    @Test
    void springCanAutowireFiveArgConstructor() throws Exception {
        var ctor = CardFlipRouter.class.getConstructor(
            run.halo.app.extension.ReactiveExtensionClient.class,
            CardFlipSetting.class, CardFlipDrawStore.class, CardFlipStatsStore.class,
            run.halo.goodnight.VerificationCodeService.class);
        assertThat(ctor.isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class)).isTrue();
    }

    @Test
    void myCardUsesPostBodyAndStripsUuid() {
        when(client.listAll(org.mockito.ArgumentMatchers.eq(SignupView.class),
            any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(signup("uuid-sent", "SENT", "s@qq.com", "公开寄语内容")));
        assertThat(web().post().uri(BASE + "/plugins/PluginGoodnight/my-card")
            .bodyValue(Map.of("email", "S@qq.com"))
            .exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.found").isEqualTo(true)
            .jsonPath("$.card.code").doesNotExist()
            .jsonPath("$.card.source").doesNotExist()
            .returnResult().getResponseBody()).isNotNull();
    }
}
