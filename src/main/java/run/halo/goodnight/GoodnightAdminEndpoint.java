package run.halo.goodnight;

import static org.springdoc.webflux.core.fn.SpringdocRouteBuilder.route;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.content.SinglePage;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.ApiVersion;

/**
 * 晚安计划管理动作端点（需登录，权限由 roleTemplate.yaml 控制）：
 *
 * <ul>
 *   <li>GET  /signups/-/export.csv → 导出全部报名内容为 CSV（带 BOM，防中文乱码与公式注入）</li>
 *   <li>POST /signups/-/send-now → 立即给全部报名者发一封晚安信</li>
 *   <li>POST /mail/test → 发测试邮件到指定邮箱，验证通知链路</li>
 * </ul>
 *
 * <p>报名的增删改查走 Halo 为标准扩展自动生成的 CRD 端点，这里只放「动作」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ApiVersion("goodnight.plugin.halo.run/v1alpha1")
public class GoodnightAdminEndpoint implements CustomEndpoint {

    private static final DateTimeFormatter FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final GoodnightSendExecutor executor;
    private final GoodnightMailService mailService;
    private final GoodnightSettingStore settingStore;
    private final ReactiveExtensionClient extensionClient;

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        var tag = "goodnight.plugin.halo.run/v1alpha1/GoodnightAdmin";
        return route()
            .GET("/signups/-/export.csv", this::exportCsv,
                builder -> builder.operationId("ExportGoodnightSignups")
                    .description("导出晚安计划报名内容为 CSV")
                    .tag(tag))
            .POST("/signups/-/send-now", this::sendNow,
                builder -> builder.operationId("SendGoodnightNow")
                    .description("立即给全部报名者发晚安信")
                    .tag(tag))
            .POST("/mail/test", this::testMail,
                builder -> builder.operationId("TestGoodnightMail")
                    .description("发送测试邮件验证通知链路")
                    .tag(tag))
            .GET("/settings", this::getSettings,
                builder -> builder.operationId("GetGoodnightSettings")
                    .description("读取晚安计划全部配置")
                    .tag(tag))
            .PUT("/settings", this::saveSettings,
                builder -> builder.operationId("SaveGoodnightSettings")
                    .description("保存晚安计划全部配置")
                    .tag(tag))
            .GET("/settings/text-labels", this::getTextLabels,
                builder -> builder.operationId("GetGoodnightTextLabels")
                    .description("前台文案项的中文说明")
                    .tag(tag))
            .GET("/page-template", this::getPageTemplate,
                builder -> builder.operationId("GetGoodnightPageTemplate")
                    .description("读取晚安计划主页面的当前模板")
                    .tag(tag))
            .PUT("/page-template", this::savePageTemplate,
                builder -> builder.operationId("SaveGoodnightPageTemplate")
                    .description("切换晚安计划主页面使用的模板")
                    .tag(tag))
            .GET("/signups/-/swap", this::swap,
                builder -> builder.operationId("SwapGoodnightContents")
                    .description("随机打乱报名内容并返回配对结果")
                    .tag(tag))
            .GET("/letters", this::listLetters,
                builder -> builder.operationId("ListGoodnightLetters")
                    .description("列出全部定时晚安信任务")
                    .tag(tag))
            .POST("/letters", this::createLetter,
                builder -> builder.operationId("CreateGoodnightLetter")
                    .description("新增一条定时晚安信任务")
                    .tag(tag))
            .DELETE("/letters/{name}", this::deleteLetter,
                builder -> builder.operationId("DeleteGoodnightLetter")
                    .description("删除一条定时晚安信任务")
                    .tag(tag))
            .POST("/letters/{name}/test", this::testLetter,
                builder -> builder.operationId("TestGoodnightLetter")
                    .description("按指定任务内容发一封测试邮件到指定邮箱")
                    .tag(tag))
            .GET("/unsubscribes", this::listUnsubscribes,
                builder -> builder.operationId("ListUnsubscribes")
                    .description("列出已退订邮箱")
                    .tag(tag))
            .POST("/unsubscribes", this::removeUnsubscribe,
                builder -> builder.operationId("RemoveUnsubscribe")
                    .description("移出退订名单（恢复发信）")
                    .tag(tag))
            .GET("/stats", this::getSendStats,
                builder -> builder.operationId("GetGoodnightSendStats")
                    .description("发信统计：每日发信数与每人参与次数")
                    .tag(tag))
            .build();
    }

    @Override
    public GroupVersion groupVersion() {
        return GroupVersion.parseAPIVersion("goodnight.plugin.halo.run/v1alpha1");
    }

    /** 由 GoodnightSignupService 提供全量报名（注入在下方构造）。 */
    private final GoodnightSignupService signupService;

    /** 列出全部定时晚安信任务，按创建时间返回，供后台设置页渲染列表。 */
    private Mono<ServerResponse> listLetters(ServerRequest request) {
        return extensionClient.listAll(GoodnightLetter.class, null, null)
            .map(letter -> {
                var spec = letter.getSpec();
                var status = letter.getStatus();
                return new LetterView(
                    letter.getMetadata().getName(),
                    spec == null ? "" : nz(spec.getTitle()),
                    spec != null && spec.isEnabled(),
                    spec == null ? "" : nz(spec.getSendAt()),
                    spec == null ? "" : nz(spec.getMailSubject()),
                    spec == null ? "" : nz(spec.getMailBody()),
                    spec != null && spec.isHtml(),
                    status != null && status.isSent(),
                    status == null ? "" : nz(status.getMessage()),
                    status == null || status.getNextRunAt() == null ? "" : status.getNextRunAt(),
                    status == null || status.getLastRunAt() == null ? "" : status.getLastRunAt(),
                    spec == null ? "all" : nz(spec.getDistributionMode()),
                    spec == null || spec.getLetters() == null
                        ? java.util.List.of() : spec.getLetters(),
                    spec == null || spec.getAssignByEmail() == null
                        ? java.util.Map.of() : spec.getAssignByEmail(),
                    spec == null || spec.getAssignBySchool() == null
                        ? java.util.Map.of() : spec.getAssignBySchool());
            })
            .collectList()
            .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(list));
    }

    /** 新增或更新一条任务：带 name 且已存在则更新，否则新建。 */
    private Mono<ServerResponse> createLetter(ServerRequest request) {
        return request.bodyToMono(LetterSaveRequest.class)
            .flatMap(body -> {
                var name = body.name() == null || body.name().isBlank()
                    ? null : body.name().trim();
                if (name == null) {
                    name = "gn-letter-" + java.util.UUID.randomUUID().toString().replace("-", "");
                }
                var finalName = name;
                var spec = new GoodnightLetter.Spec();
                spec.setTitle(body.title() == null ? "" : body.title());
                spec.setEnabled(body.enabled());
                spec.setSendAt(body.sendAt() == null ? "" : body.sendAt().trim());
                spec.setMailSubject(body.subject() == null ? "" : body.subject());
                spec.setMailBody(body.body() == null ? "" : body.body());
                spec.setHtml(body.html());
                spec.setDistributionMode(body.distributionMode() == null
                    ? "all" : (body.distributionMode().isBlank() ? "all" : body.distributionMode()));
                spec.setLetters(body.letters() == null
                    ? new java.util.ArrayList<>() : body.letters());
                spec.setAssignByEmail(body.assignByEmail() == null
                    ? new java.util.LinkedHashMap<>() : body.assignByEmail());
                spec.setAssignBySchool(body.assignBySchool() == null
                    ? new java.util.LinkedHashMap<>() : body.assignBySchool());
                Mono<GoodnightLetter> saved = extensionClient
                    .fetch(GoodnightLetter.class, finalName)
                    .flatMap(existing -> {
                        existing.setSpec(spec);
                        return extensionClient.update(existing);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        var letter = new GoodnightLetter();
                        var metadata = new run.halo.app.extension.Metadata();
                        metadata.setName(finalName);
                        letter.setMetadata(metadata);
                        letter.setSpec(spec);
                        letter.setStatus(new GoodnightLetter.Status());
                        return extensionClient.create(letter);
                    }));
                return saved.thenReturn(finalName);
            })
            .flatMap(name -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new LetterCreatedView(name)));
    }

    /** 按任务当前内容发一封测试邮件到运营指定的邮箱（不落库、不改任务状态）。 */
    private Mono<ServerResponse> testLetter(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightLetter.class, name)
            .flatMap(letter -> request.bodyToMono(LetterTestRequest.class)
                .defaultIfEmpty(new LetterTestRequest(null, null, null))
                .flatMap(body -> {
                    var spec = letter.getSpec();
                    if (spec == null) {
                        return Mono.just(false);
                    }
                    return mailService.sendLetterTest(body.email(), body.school(), body.name(),
                        spec.getMailSubject(), spec.getMailBody(), spec.isHtml());
                }))
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(Boolean.TRUE.equals(ok))))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    /** 删除一条任务。 */
    private Mono<ServerResponse> deleteLetter(ServerRequest request) {
        var name = request.pathVariable("name");
        return extensionClient.fetch(GoodnightLetter.class, name)
            .flatMap(extensionClient::delete)
            .then(ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)))
            .switchIfEmpty(ServerResponse.status(404).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("任务不存在")));
    }

    private Mono<ServerResponse> exportCsv(ServerRequest request) {
        return signupService.listAllForExport()
            .map(signups -> {
                var sb = new StringBuilder();
                sb.append('\ufeff'); // UTF-8 BOM，Excel 打开中文不乱码
                sb.append("邮箱,称呼,学校,校墙,晚安内容,状态,提交时间,发信时间,IP,省份,城市,入选交换,设备标识\n");
                for (var signup : signups) {
                    var spec = signup.getSpec();
                    if (spec == null) {
                        continue;
                    }
                    sb.append(csv(spec.getEmail())).append(',')
                        .append(csv(spec.getNickname())).append(',')
                        .append(csv(spec.getSchool())).append(',')
                        .append(csv(spec.getWall())).append(',')
                        .append(csv(spec.getWish())).append(',')
                        .append(csv(statusText(spec.getStatus()))).append(',')
                        .append(csv(formatTime(signup.getMetadata().getCreationTimestamp())))
                        .append(',').append(csv(spec.getSentAt())).append(',')
                        .append(csv(spec.getIp())).append(',')
                        .append(csv(spec.getProvince())).append(',')
                        .append(csv(spec.getCity())).append(',')
                        .append(spec.isExchangeSelected() ? "是" : "否").append(',')
                        .append(csv(spec.getDeviceId())).append('\n');
                }
                return sb.toString();
            })
            .flatMap(csv -> ServerResponse.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=goodnight-signups.csv")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .bodyValue(csv));
    }

    private Mono<ServerResponse> sendNow(ServerRequest request) {
        return request.bodyToMono(SendNowRequest.class)
            .defaultIfEmpty(new SendNowRequest(null, null))
            .flatMap(body -> executor.sendToAll(body.subject(), body.body()))
            .flatMap(result -> ServerResponse.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new SendResultView(result.sent(), result.failed(), result.total())));
    }

    private Mono<ServerResponse> testMail(ServerRequest request) {
        return request.bodyToMono(TestMailRequest.class)
            .flatMap(body -> mailService.sendTest(body.email(), body.school()))
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(Boolean.TRUE.equals(ok))));
    }

    /** 授权码回显掩码：非明文，避免 GET /settings 把发信台口令泄露给有读权限的角色。 */
    private static final String CONSOLE_CODE_MASK = "******";

    private Mono<ServerResponse> getSettings(ServerRequest request) {
        return settingStore.get()
            .map(cfg -> {
                // 文案补齐默认值，后台打开即可看到全部可编辑项
                cfg.setTexts(GoodnightTexts.merge(cfg.getTexts()));
                // 授权码只回显掩码，不回明文（保存时收到掩码会保留原值）
                if (cfg.getConsoleCode() != null && !cfg.getConsoleCode().isEmpty()) {
                    cfg.setConsoleCode(CONSOLE_CODE_MASK);
                }
                return cfg;
            })
            .flatMap(cfg -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(cfg));
    }

    private Mono<ServerResponse> saveSettings(ServerRequest request) {
        return request.bodyToMono(GoodnightSetting.BasicConfig.class)
            .flatMap(incoming -> {
                // 前端回显的是掩码：原样保留已存口令，避免"改别的字段顺手清空授权码"。
                if (CONSOLE_CODE_MASK.equals(incoming.getConsoleCode())) {
                    return settingStore.get()
                        .map(old -> {
                            incoming.setConsoleCode(old.getConsoleCode());
                            return incoming;
                        });
                }
                return Mono.just(incoming);
            })
            .flatMap(settingStore::save)
            .flatMap(cfg -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(true)));
    }

    private Mono<ServerResponse> getTextLabels(ServerRequest request) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(GoodnightTexts.labels());
    }

    /** 晚安计划主页面（slug=goodnight 的单页）当前使用的主题模板。 */
    private static final String GOODNIGHT_PAGE_SLUG = "goodnight";

    /**
     * 按 slug 找晚安单页。生产单页 name 是 UUID（如 01a23edd-…），
     * 只有 slug 恒为 goodnight；用 fetch(name=goodnight) 必然查不到，
     * 会让后台「页面样式」下拉读不到当前值、保存假成功。
     */
    private Mono<SinglePage> findGoodnightPage() {
        return extensionClient.list(SinglePage.class,
                page -> page.getSpec() != null
                    && GOODNIGHT_PAGE_SLUG.equals(page.getSpec().getSlug()),
                null)
            .next();
    }

    private Mono<ServerResponse> getPageTemplate(ServerRequest request) {
        return findGoodnightPage()
            .map(page -> {
                var spec = page.getSpec();
                return new PageTemplateView(
                    spec == null ? null : spec.getTemplate(),
                    page.getMetadata().getName());
            })
            .defaultIfEmpty(new PageTemplateView(null, GOODNIGHT_PAGE_SLUG))
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view));
    }

    private Mono<ServerResponse> savePageTemplate(ServerRequest request) {
        return request.bodyToMono(PageTemplateRequest.class)
            .flatMap(body -> {
                var template = body.template() == null ? "" : body.template().trim();
                if (template.isEmpty()
                    || (!template.equals("page_goodnight.html")
                        && !template.equals("page_goodnight_heytea.html"))) {
                    return Mono.error(new IllegalArgumentException("模板不在允许范围内"));
                }
                return findGoodnightPage()
                    .switchIfEmpty(Mono.error(new IllegalStateException(
                        "未找到 slug=goodnight 的单页，请先创建晚安计划页面")))
                    .flatMap(page -> {
                        var spec = page.getSpec();
                        if (spec == null) {
                            return Mono.error(new IllegalStateException("晚安计划单页没有 spec，无法切换模板"));
                        }
                        spec.setTemplate(template);
                        return extensionClient.update(page);
                    })
                    .then(Mono.defer(() -> ServerResponse.ok()
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new OkView(true))));
            })
            .onErrorResume(IllegalArgumentException.class, e -> ServerResponse.badRequest()
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage(e.getMessage())))
            .onErrorResume(e -> ServerResponse.status(500).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new ErrorMessage("切换模板失败：" + e.getMessage())));
    }

    /** 晚安交换：把报名内容随机打乱后重新配对（收件人 ← 别人的晚安），不落库。 */
    private Mono<ServerResponse> swap(ServerRequest request) {
        return signupService.listAllForExport().map(list -> {
            // 先记录每条晚安的来源（signup 名 + 昵称），打乱后仍能把编辑写回原作者
            var sources = new ArrayList<WishSource>();
            for (var s : list) {
                var spec = s.getSpec();
                if (spec != null && spec.getWish() != null && !spec.getWish().isBlank()) {
                    sources.add(new WishSource(s.getMetadata().getName(),
                        nz(spec.getNickname()), nz(spec.getWish())));
                }
            }
            Collections.shuffle(sources);
            var pairs = new ArrayList<SwapPairView>();
            for (int i = 0; i < list.size(); i++) {
                var spec = list.get(i).getSpec();
                if (spec == null) {
                    continue;
                }
                var src = sources.isEmpty() ? null : sources.get(i % sources.size());
                pairs.add(new SwapPairView(nz(spec.getNickname()), nz(spec.getSchool()),
                    nz(spec.getEmail()), src == null ? nz(spec.getWish()) : src.wish(),
                    src == null ? sname(list.get(i)) : src.name(),
                    src == null ? "" : src.nickname()));
            }
            return pairs;
        }).flatMap(pairs -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .bodyValue(pairs));
    }

    /* ---------- 发信统计 ---------- */

    private Mono<ServerResponse> getSendStats(ServerRequest request) {
        return extensionClient.listAll(SendRecord.class, null, null)
            .collectList()
            .map(records -> {
                var byDay = new java.util.LinkedHashMap<String, Integer>();
                var byUser = new java.util.LinkedHashMap<String, Integer>();
                int totalSent = 0;
                int totalFailed = 0;
                for (var r : records) {
                    var s = r.getSpec();
                    if (s == null) continue;
                    if (s.isSuccess()) {
                        totalSent++;
                        var day = s.getSentAt() == null || s.getSentAt().length() < 10
                            ? "" : s.getSentAt().substring(0, 10);
                        byDay.merge(day, 1, Integer::sum);
                        var key = nz(s.getNickname()) + " <" + nz(s.getEmail()) + ">";
                        byUser.merge(key, 1, Integer::sum);
                    } else {
                        totalFailed++;
                    }
                }
                var days = byDay.entrySet().stream()
                    .sorted(java.util.Comparator.<java.util.Map.Entry<String, Integer>, String>comparing(
                        e -> e.getKey()).reversed())
                    .map(e -> new DayStat(e.getKey(), e.getValue()))
                    .toList();
                var users = byUser.entrySet().stream()
                    .sorted(java.util.Comparator.<java.util.Map.Entry<String, Integer>, Integer>comparing(
                        e -> e.getValue()).reversed())
                    .map(e -> new UserStat(e.getKey(), e.getValue()))
                    .toList();
                return new StatsView(totalSent, totalFailed, records.size(), days, users);
            })
            .flatMap(view -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(view));
    }

    /* ---------- 退订名单 ---------- */

    private Mono<ServerResponse> listUnsubscribes(ServerRequest request) {
        return extensionClient.listAll(Unsubscribe.class, null, null)
            .filter(u -> u.getSpec() != null && !nz(u.getSpec().getEmail()).isBlank())
            .map(u -> {
                var s = u.getSpec();
                return new UnsubscribeView(nz(s.getEmail()),
                    nz(s.getUnsubscribedAt()), nz(s.getSource()));
            })
            .collectList()
            .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(list));
    }

    private Mono<ServerResponse> removeUnsubscribe(ServerRequest request) {
        return request.bodyToMono(UnsubscribeRemoveRequest.class)
            .flatMap(body -> {
                var email = nz(body.email()).trim().toLowerCase(java.util.Locale.ROOT);
                if (email.isEmpty()) {
                    return Mono.just(false);
                }
                return extensionClient.listAll(Unsubscribe.class, null, null)
                    .filter(u -> u.getSpec() != null
                        && email.equals(nz(u.getSpec().getEmail()).trim().toLowerCase(java.util.Locale.ROOT)))
                    .collectList()
                    .flatMap(list -> {
                        if (list.isEmpty()) {
                            return Mono.just(true);
                        }
                        return Flux.fromIterable(list)
                            .flatMap(extensionClient::delete)
                            .then(Mono.just(true));
                    });
            })
            .flatMap(ok -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .bodyValue(new OkView(Boolean.TRUE.equals(ok))));
    }

    private static String sname(Signup signup) {
        return signup.getMetadata() == null ? "" : signup.getMetadata().getName();
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** CSV 转义：引号加倍，并对公式注入字符加前缀，防 Excel 打开时执行公式。 */
    private static String csv(String value) {
        if (value == null) {
            return "";
        }
        var s = value.replace("\"", "\"\"");
        if (s.startsWith("=") || s.startsWith("+") || s.startsWith("-") || s.startsWith("@")) {
            s = "'" + s;
        }
        return "\"" + s + "\"";
    }

    private static String statusText(String status) {
        if ("SENT".equals(status)) {
            return "已发信";
        }
        if ("FAILED".equals(status)) {
            return "发信失败";
        }
        return "待处理";
    }

    private static String formatTime(java.time.Instant instant) {
        return instant == null ? "" : FORMATTER.format(instant);
    }

    /** 配对结果：to=收件人；wish=要发给他的晚安；name/from=这条晚安的来源（用于回写修改）。 */
    public record SwapPairView(String to, String school, String email, String wish,
                               String name, String from) {}
    private record WishSource(String name, String nickname, String wish) {}
    public record SendNowRequest(String subject, String body) {}
    public record SendResultView(int sent, int failed, int total) {}
    public record TestMailRequest(String email, String school) {}
    public record PageTemplateView(String template, String pageName) {}
    public record PageTemplateRequest(String template) {}
    public record LetterView(String name, String title, boolean enabled, String sendAt,
                             String subject, String body, boolean html, boolean sent,
                             String message, String nextRunAt, String lastRunAt,
                             String distributionMode, java.util.List<GoodnightLetter.Letter> letters,
                             java.util.Map<String, Integer> assignByEmail,
                             java.util.Map<String, Integer> assignBySchool) {}
    public record LetterSaveRequest(String name, String title, boolean enabled, String sendAt,
                                    String subject, String body, boolean html,
                                    String distributionMode, java.util.List<GoodnightLetter.Letter> letters,
                                    java.util.Map<String, Integer> assignByEmail,
                                    java.util.Map<String, Integer> assignBySchool) {}
    public record LetterCreatedView(String name) {}
    public record LetterTestRequest(String email, String school, String name) {}
    public record DayStat(String day, int sent) {}
    public record UserStat(String user, int count) {}
    public record StatsView(int totalSent, int totalFailed, int totalRecords,
                            java.util.List<DayStat> byDay, java.util.List<UserStat> byUser) {}
    public record UnsubscribeView(String email, String unsubscribedAt, String source) {}
    public record UnsubscribeRemoveRequest(String email) {}
    public record ErrorMessage(String message) {}
    public record OkView(boolean ok) {}
}
