package run.halo.goodnight;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.SchemeManager;
import run.halo.app.extension.index.IndexSpecs;
import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/**
 * 晚安计划插件入口。
 *
 * <p>注册报名实体 Signup 与定时任务模型 GoodnightSchedule；控制器、端点、服务均为
 * Spring 组件，由组件扫描自动注册。</p>
 */
@Slf4j
@Component
public class GoodnightPlugin extends BasePlugin {

    private final SchemeManager schemeManager;
    private final run.halo.app.extension.ReactiveExtensionClient extensionClient;
    private final GoodnightLetterBodyStore bodyStore;
    private final MailboxCleanupService mailboxCleanupService;
    private final run.halo.cardflip.CardFlipSettingsMigration cardFlipSettingsMigration;
    private final GoodnightResendService resendService;
    private final GoodnightCronGuard cronGuard;
    private final run.halo.cardflip.CardFlipDrawStore cardFlipDrawStore;
    /** 启动时异步任务的句柄，stop 时必须取消，避免停用后仍写库/发信。 */
    private volatile reactor.core.Disposable migrationTask;
    private volatile reactor.core.Disposable bodyMigrationTask;
    private volatile reactor.core.Disposable pruneDrawShardsTask;

    public GoodnightPlugin(PluginContext pluginContext, SchemeManager schemeManager,
                           run.halo.app.extension.ReactiveExtensionClient extensionClient,
                           GoodnightLetterBodyStore bodyStore,
                           MailboxCleanupService mailboxCleanupService,
                           run.halo.cardflip.CardFlipSettingsMigration cardFlipSettingsMigration,
                           GoodnightResendService resendService,
                           GoodnightCronGuard cronGuard,
                           run.halo.cardflip.CardFlipDrawStore cardFlipDrawStore) {
        super(pluginContext);
        this.schemeManager = schemeManager;
        this.extensionClient = extensionClient;
        this.bodyStore = bodyStore;
        this.mailboxCleanupService = mailboxCleanupService;
        this.cardFlipSettingsMigration = cardFlipSettingsMigration;
        this.resendService = resendService;
        this.cronGuard = cronGuard;
        this.cardFlipDrawStore = cardFlipDrawStore;
    }

    @Override
    public void start() {
        // 报名按 email/status/school 建索引：后台去重、按状态筛选、按校墙统计都依赖这几列。
        schemeManager.register(Signup.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.email", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : lowerTrim(signup.getSpec().getEmail())));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.status", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : trimToNull(signup.getSpec().getStatus())));
            indexSpecs.add(IndexSpecs.<Signup, Boolean>single("spec.exchangeSelected", Boolean.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : signup.getSpec().getExchangeSelected()));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.school", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : lowerTrim(signup.getSpec().getSchool())));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.deviceId", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : trimToNull(signup.getSpec().getDeviceId())));
            // 定向联想与服务端搜索按校墙/昵称索引前缀查，索引统一小写以兼容混合大小写记录（HALO-025/291）
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.wall", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : lowerTrim(signup.getSpec().getWall())));
            indexSpecs.add(IndexSpecs.<Signup, String>single("spec.nickname", String.class)
                .indexFunc(signup -> signup.getSpec() == null ? null : lowerTrim(signup.getSpec().getNickname())));
        });
        // 旧定时任务配置模型（单例资源，独立发信台兼容用）。
        schemeManager.register(GoodnightSchedule.class);
        // 多条独立定时晚安信任务（后台设置页新增/编辑/删除）。
        schemeManager.register(GoodnightLetter.class, indexSpecs ->
            indexSpecs.add(IndexSpecs.<GoodnightLetter, String>single("spec.sendAt", String.class)
                .indexFunc(letter -> letter.getSpec() == null ? null : trimToNull(letter.getSpec().getSendAt()))));
        // 退订记录：按邮箱建索引，发信前批量排除。
        schemeManager.register(Unsubscribe.class, indexSpecs ->
            indexSpecs.add(IndexSpecs.<Unsubscribe, String>single("spec.email", String.class)
                .indexFunc(u -> u.getSpec() == null ? null : trimToNull(u.getSpec().getEmail()))));
        // 候补通知名单：按邮箱建索引；与报名表完全独立，不占名额。
        schemeManager.register(GoodnightWaitlist.class, indexSpecs ->
            indexSpecs.add(IndexSpecs.<GoodnightWaitlist, String>single("spec.email", String.class)
                .indexFunc(w -> w.getSpec() == null ? null : trimToNull(w.getSpec().getEmail()))));
        // 发信记录：按邮箱/时间建索引，供后台统计发信量与参与次数。
        schemeManager.register(SendRecord.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<SendRecord, String>single("spec.email", String.class)
                .indexFunc(r -> r.getSpec() == null ? null : trimToNull(r.getSpec().getEmail())));
            indexSpecs.add(IndexSpecs.<SendRecord, String>single("spec.sentAt", String.class)
                .indexFunc(r -> r.getSpec() == null ? null : trimToNull(r.getSpec().getSentAt())));
            indexSpecs.add(IndexSpecs.<SendRecord, Boolean>single("spec.success", Boolean.class)
                .indexFunc(r -> r.getSpec() == null ? null : r.getSpec().isSuccess()));
        });
        // 活动评价：独立评价子系统，按星级/最喜爱夜晚/意愿/提交日期建索引供分析筛选。
        schemeManager.register(Evaluation.class, indexSpecs -> {
            indexSpecs.add(IndexSpecs.<Evaluation, Integer>single("spec.rating", Integer.class)
                .indexFunc(e -> e.getSpec() == null ? null : e.getSpec().getRating()));
            indexSpecs.add(IndexSpecs.<Evaluation, String>single("spec.night", String.class)
                .indexFunc(e -> e.getSpec() == null ? null : trimToNull(e.getSpec().getNight())));
            indexSpecs.add(IndexSpecs.<Evaluation, String>single("spec.next", String.class)
                .indexFunc(e -> e.getSpec() == null ? null : trimToNull(e.getSpec().getNext())));
            indexSpecs.add(IndexSpecs.<Evaluation, String>single("spec.createdAt", String.class)
                .indexFunc(e -> e.getSpec() == null ? null : trimToNull(e.getSpec().getCreatedAt())));
        });
        // HALO-045：升级后若 cron 被重新应用扩展 YAML 覆盖回默认值，从备份恢复用户自定义 cron
        try {
            cronGuard.restoreOnStart();
        } catch (Exception e) {
            log.warn("启动时恢复用户自定义 cron 失败（不影响插件启动）: {}", e.toString());
        }
        log.info("晚安计划插件已启动");
        // 抽卡设置迁移：旧 plugin-cardflip-configmap → 本插件 ConfigMap 的 cardflip_* 分组。
        // 独立订阅、失败只记日志，绝不影响晚安计划启动与发信。
        var previousMigration = migrationTask;
        if (previousMigration != null && !previousMigration.isDisposed()) {
            previousMigration.dispose();
        }
        migrationTask = cardFlipSettingsMigration.migrateOnce().subscribe(
            ignored -> { },
            err -> log.warn("抽卡设置迁移失败（不影响晚安主流程）: {}", err.toString()));
        migrateOversizedLetterBodies();
        // 发信邮箱容量自动清理：每 6 小时检查一次，超 900MB 时彻底删除已删除/垃圾箱与已发送直到 200MB 以下。
        mailboxCleanupService.start();
        // 抽卡按日配额分片过期清理（HALO-147/285）：启动 2 分钟后首次执行，之后每天一次。
        var previousPruneTask = pruneDrawShardsTask;
        if (previousPruneTask != null && !previousPruneTask.isDisposed()) {
            previousPruneTask.dispose();
        }
        pruneDrawShardsTask = reactor.core.publisher.Flux
            .interval(java.time.Duration.ofMinutes(2), java.time.Duration.ofDays(1))
            .concatMap(ignored -> cardFlipDrawStore.pruneExpiredShards()
                .onErrorResume(err -> {
                    log.warn("抽卡过期配额分片清理失败（不影响抽卡）: {}", err.toString());
                    return reactor.core.publisher.Mono.empty();
                }))
            .subscribe();
    }

    /**
     * 启动后异步把历史超大 GoodnightLetter 行的大正文外置为文件引用并写回小行。
     * 只改 spec 正文存储形式，绝不触碰 enabled/sent/sendAt/status，绝不触发发信。
     */
    private void migrateOversizedLetterBodies() {
        var opts = run.halo.app.extension.ListOptions.builder().build();
        var sort = org.springframework.data.domain.Sort.unsorted();
        var previousBodyTask = bodyMigrationTask;
        if (previousBodyTask != null && !previousBodyTask.isDisposed()) {
            previousBodyTask.dispose();
        }
        bodyMigrationTask = reactor.core.publisher.Mono.delay(java.time.Duration.ofSeconds(12))
            .thenMany(reactor.core.publisher.Flux.defer(() ->
                extensionClient.listAll(GoodnightLetter.class, opts, sort)))
            .concatMap(letter -> reactor.core.publisher.Mono.fromCallable(() -> bodyStore.offload(letter))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .filter(Boolean::booleanValue)
                .flatMap(changed -> extensionClient.update(letter)
                    .doOnSuccess(saved -> log.info("晚安信任务[{}]大正文已完成外置瘦身，CRD 恢复小行存储",
                        letter.getMetadata() == null ? "" : letter.getMetadata().getName()))
                    .onErrorResume(err -> {
                        log.warn("晚安信任务大正文外置后写回失败（将在下次保存时重试）: {}", err.toString());
                        return reactor.core.publisher.Mono.empty();
                    })))
            .retryWhen(reactor.util.retry.Retry.backoff(5, java.time.Duration.ofSeconds(10)))
            .subscribe(
                v -> { },
                err -> log.warn("晚安信大正文启动迁移扫描未完成（不影响正常保存外置）: {}", err.toString()),
                () -> log.info("晚安信大正文启动迁移扫描完成")
            );
    }

    @Override
    public void stop() {
        // 先取消所有后台异步任务，再注销 Scheme：停用后不得继续迁移写库或补发邮件
        var m = migrationTask;
        migrationTask = null;
        if (m != null && !m.isDisposed()) m.dispose();
        var b = bodyMigrationTask;
        bodyMigrationTask = null;
        if (b != null && !b.isDisposed()) b.dispose();
        var p = pruneDrawShardsTask;
        pruneDrawShardsTask = null;
        if (p != null && !p.isDisposed()) p.dispose();
        try {
            resendService.shutdown();
        } catch (Exception e) {
            log.warn("停止补发任务失败: {}", e.toString());
        }
        mailboxCleanupService.stop();
        GoodnightConsoleEndpoint.revokeAllSessions();
        schemeManager.unregister(Scheme.buildFromType(Signup.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightSchedule.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightLetter.class));
        schemeManager.unregister(Scheme.buildFromType(Unsubscribe.class));
        schemeManager.unregister(Scheme.buildFromType(GoodnightWaitlist.class));
        schemeManager.unregister(Scheme.buildFromType(SendRecord.class));
        schemeManager.unregister(Scheme.buildFromType(Evaluation.class));
        log.info("晚安计划插件已停止");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        var trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String lowerTrim(String value) {
        var trimmed = trimToNull(value);
        return trimmed == null ? null : trimmed.toLowerCase(java.util.Locale.ROOT);
    }
}
