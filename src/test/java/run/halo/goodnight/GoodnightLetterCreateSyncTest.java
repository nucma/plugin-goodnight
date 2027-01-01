package run.halo.goodnight;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ReactiveExtensionClient;

/** 保存任务时任务级主题/正文同步只认启用信，不能把禁用旧信当正文。 */
class GoodnightLetterCreateSyncTest {

    @Test
    void 仅有禁用信时不用禁用信覆盖任务级主题正文() throws Exception {
        var save = new GoodnightAdminEndpoint.LetterSaveRequest(
            "letter-sync-1", "任务标题", true, "2026-12-27T20:00",
            "任务主题", "任务正文", false, "manual", "", false, "all",
            List.of(letter("旧禁用主题", "", "旧禁用正文", false)),
            Map.of(), Map.of());

        var spec = saveAndCaptureSpec(save);
        assertEquals("任务主题", spec.getMailSubject(), "禁用信不得覆盖任务级主题");
        assertEquals("任务正文", spec.getMailBody(), "禁用信不得覆盖任务级正文");
    }

    @Test
    void 有启用信时同步第一封启用信的主题正文() throws Exception {
        var firstEnabled = letter("", "兼容主题", "<p>启用正文</p>", true);
        var save = new GoodnightAdminEndpoint.LetterSaveRequest(
            "letter-sync-1", "任务标题", true, "2026-12-27T20:00",
            "旧任务主题", "旧任务正文", false, "manual", "", false, "all",
            List.of(
                letter("禁用信", "", "禁用正文", false),
                firstEnabled,
                letter("第二封启用信", "", "<p>第二封</p>", true)),
            Map.of(), Map.of());

        var spec = saveAndCaptureSpec(save);
        assertEquals("兼容主题", spec.getMailSubject(), "应取第一封启用信主题（title 为空回退 subject）");
        assertEquals("<p>启用正文</p>", spec.getMailBody(), "任务级正文应同步为第一封启用信正文");
    }

    private static GoodnightLetter.Spec saveAndCaptureSpec(GoodnightAdminEndpoint.LetterSaveRequest save)
        throws Exception {
        var extensionClient = mock(ReactiveExtensionClient.class);
        when(extensionClient.fetch(GoodnightLetter.class, "letter-sync-1"))
            .thenReturn(Mono.empty());
        when(extensionClient.create(any(GoodnightLetter.class)))
            .thenAnswer(inv -> Mono.just(inv.getArgument(0, GoodnightLetter.class)));
        var endpoint = new GoodnightAdminEndpoint(
            mock(GoodnightSendExecutor.class),
            mock(GoodnightMailService.class),
            mock(GoodnightSettingStore.class),
            mock(SignupReceiptMailService.class),
            extensionClient,
            mock(ExtensionClient.class),
            mock(MailboxCleanupService.class),
            mock(GoodnightSendLock.class),
            mock(GoodnightSignupService.class),
            mock(GoodnightResendService.class),
            new GoodnightLetterBodyStore(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "gn-test-bodies")));

        var request = mock(ServerRequest.class);
        when(request.bodyToMono(GoodnightAdminEndpoint.LetterSaveRequest.class))
            .thenReturn(Mono.just(save));

        Method createLetter = GoodnightAdminEndpoint.class.getDeclaredMethod(
            "createLetter", ServerRequest.class);
        createLetter.setAccessible(true);
        @SuppressWarnings("unchecked")
        var responseMono = (Mono<ServerResponse>) createLetter.invoke(endpoint, request);
        var response = responseMono.block();
        assertNotNull(response);
        assertEquals(200, response.statusCode().value());

        var captor = ArgumentCaptor.forClass(GoodnightLetter.class);
        verify(extensionClient).create(captor.capture());
        return captor.getValue().getSpec();
    }

    @Test
    void 列表轻量视图保留引用而详情还原且不污染原对象() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("gn-view-body");
        try {
            var bodyStore = new GoodnightLetterBodyStore(dir);
            String bigHtml = "<p>" + "晚安灯火".repeat(30_000) + "</p>"; // 约 12 万字符，超过 64KB 内联上限
            var item = new GoodnightLetter.Letter();
            item.setTitle("大正文");
            item.setBody(bigHtml);
            item.setEnabled(true);
            var spec = new GoodnightLetter.Spec();
            spec.setLetters(new java.util.ArrayList<>(List.of(item)));
            var letter = new GoodnightLetter();
            letter.setSpec(spec);
            // offload 后 CRD 里存的是引用
            bodyStore.offload(letter);
            String ref = spec.getLetters().get(0).getBody();
            assertTrue(ref.startsWith("gnbody:"));

            var endpoint = new GoodnightAdminEndpoint(
                mock(GoodnightSendExecutor.class),
                mock(GoodnightMailService.class),
                mock(GoodnightSettingStore.class),
                mock(SignupReceiptMailService.class),
                mock(ReactiveExtensionClient.class),
                mock(ExtensionClient.class),
                mock(MailboxCleanupService.class),
                mock(GoodnightSendLock.class),
                mock(GoodnightSignupService.class),
                mock(GoodnightResendService.class),
                bodyStore);

            var light = endpoint.toLetterView(letter, false);
            assertEquals(ref, light.letters().get(0).getBody(), "轻量列表必须只回引用，不能内联 MB 级正文");

            var full = endpoint.toLetterView(letter, true);
            assertEquals(bigHtml, full.letters().get(0).getBody(), "按需详情应还原真实正文");
            assertEquals(ref, spec.getLetters().get(0).getBody(), "组装详情不得把 CRD 对象里的引用原地替换为 MB 级字符串");
        } finally {
            try (var walk = java.nio.file.Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @org.junit.jupiter.api.Test
    void 流式storeFile哈希与原方法一致且不读入字符串缓存() throws Exception {
        var dir = java.nio.file.Files.createTempDirectory("gn-store-file");
        try {
            var bodyStore = new GoodnightLetterBodyStore(dir);
            String html = "<!DOCTYPE html><html><body>" + "万家灯火晚安".repeat(50_000) + "</body></html>";
            String directRef = bodyStore.store(html);
            java.nio.file.Path tmpFile = dir.resolve("merged-stream.txt");
            java.nio.file.Files.writeString(tmpFile, html, java.nio.charset.StandardCharsets.UTF_8);

            String fileRef = bodyStore.storeFile(tmpFile);
            assertEquals(directRef, fileRef, "流式 storeFile 与原 store(String) 的哈希引用必须完全一致");
            assertEquals(html, bodyStore.resolveBody(fileRef), "流式落盘后的正文必须逐字一致");

            String missingRef = bodyStore.storeFile(dir.resolve("not-exists.txt"));
            assertEquals("", missingRef);
        } finally {
            try (var walk = java.nio.file.Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    private static GoodnightLetter.Letter letter(String title, String subject, String body,
                                                 boolean enabled) {
        var l = new GoodnightLetter.Letter();
        l.setTitle(title);
        l.setSubject(subject);
        l.setBody(body);
        l.setEnabled(enabled);
        return l;
    }
}
