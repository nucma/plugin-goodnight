package run.halo.goodnight;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 发信执行器：拉取报名者 → 排除退订 → （可选）交换分发 → 批量发信 → 回写状态。
 * 定时任务与后台「立即发送」共用，避免两套逻辑。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightSendExecutor {

    private final ReactiveExtensionClient reactiveClient;
    private final ExtensionClient client;
    private final GoodnightMailService mailService;
    private final UnsubscribeService unsubscribeService;
    private final ExchangeDistributionService distributionService;
    private final GoodnightSetting setting;
    private final GoodnightSendLock sendLock;
    private final GoodnightLetterBodyStore bodyStore;

    private GoodnightLetter hydrateSafe(GoodnightLetter letter) {
        if (letter == null) return null;
        return java.util.Optional.ofNullable(bodyStore.hydrate(letter)).orElse(letter);
    }

    /** 预览用信件池短缓存：发信始终实时读库，只有后台「预览/刷新方案」复用 30 秒内的结果。 */
    private static final long PREVIEW_POOL_TTL_MS = 30_000;
    private record CachedPool(List<GoodnightLetter> letters, long expiresAt) {}
    private record CachedRecipients(List<Signup> signups, long expiresAt) {}
    private final java.util.concurrent.atomic.AtomicReference<CachedPool> previewPool =
        new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicReference<CachedRecipients> previewRecipients =
        new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicLong previewVersion =
        new java.util.concurrent.atomic.AtomicLong();

    /** 任务保存/删除/上传正文后主动失效，避免预览读到旧内容。 */
    public void invalidatePreviewCache() {
        previewVersion.incrementAndGet();
        previewPool.set(null);
        previewRecipients.set(null);
    }

    public record Result(int sent, int failed, int total) {}

    public boolean isSending() {
        return sendLock.isBusy();
    }

    /** 当前发信批次的 fence 与持有 token，供下游 SendRecord/Signup 写入校验（HALO-045/289）。 */
    private final java.util.concurrent.atomic.AtomicLong activeFence =
        new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicReference<String> activeToken =
        new java.util.concurrent.atomic.AtomicReference<>();

    private <T> Mono<T> withSendLock(Mono<T> body) {
        // 分布式租约要读写 ConfigMap，放到 boundedElastic，避免阻塞 WebFlux 事件循环
        return Mono.<String>defer(() -> {
            String lockToken = sendLock.acquire();
            return lockToken == null
                ? Mono.error(new SendLockBusyException("已有发信或补发任务正在执行中，请勿重复触发"))
                : Mono.just(lockToken);
        })
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(lockToken -> {
                activeFence.set(sendLock.currentFence());
                activeToken.set(lockToken);
                // 活跃批次每 5 分钟续期租约，持有者崩溃则不续期，TTL 到期后自动释放（HALO-045）
                var heartbeat = reactor.core.publisher.Flux
                    .interval(Duration.ofMillis(GoodnightSendLock.LEASE_RENEW_INTERVAL_MS))
                    .flatMap(tick -> Mono.fromCallable(() -> sendLock.renew(lockToken))
                        .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()))
                    .doOnError(error -> log.warn("发信租约心跳异常: {}", error.toString()))
                    .onErrorResume(error -> reactor.core.publisher.Flux.empty())
                    .subscribe();
                // doOnTerminate 保证在发出完成信号之前释放锁（调用方 block() 返回即可立即重入），
                // doFinally 兜底取消场景；持有 token + CAS 保证只释放一次且不会误放别人的锁（HALO-289）
                var released = new java.util.concurrent.atomic.AtomicBoolean(false);
                Runnable cleanup = () -> {
                    if (released.compareAndSet(false, true)) {
                        heartbeat.dispose();
                        activeFence.set(0L);
                        activeToken.set(null);
                        sendLock.release(lockToken);
                    }
                };
                return body.doOnTerminate(cleanup).doFinally(signal -> cleanup.run());
            });
    }

    /** 给全部报名者发同一封信。subject/body 为空时回退默认内容（普通模式，套信封外壳）。 */
    public Mono<Result> sendToAll(String subject, String body) {
        return sendToAll(subject, body, false);
    }

    /** 给全部报名者发同一封信；rawHtml=true 时按完整 HTML 原样发送。 */
    public Mono<Result> sendToAll(String subject, String body, boolean rawHtml) {
        return withSendLock(ensureConfigReady().then(recipients()).flatMap(signups -> send(signups, subject, body, rawHtml, false,
            "统一发信", nz(subject))));
    }

    /** 配置/密钥读取失败时暂停发信（fail-closed），避免用默认配置继续群发。 */
    private Mono<Boolean> ensureConfigReady() {
        Mono<GoodnightSetting.BasicConfig> cfgMono = setting.get();
        if (cfgMono == null) {
            return Mono.just(true);
        }
        return cfgMono
            .map(cfg -> {
                if (cfg != null && cfg.isConfigUnavailable()) {
                    throw new IllegalStateException("系统配置暂时不可用，已暂停发信，请稍后重试或联系管理员");
                }
                return true;
            })
            .defaultIfEmpty(true);
    }

    /**
     * 按任务的交换分发规则发信。
     *
     * <p>exchange 模式下从信件池为每位收件人分配一封信（定向优先、其余轮询），
     * 每封信按自己的署名与正文替换占位符；其余情况与 sendToAll 一致。</p>
     */
    public Mono<Result> sendLetter(GoodnightLetter letter) {
        // 配置/密钥读取失败时暂停发信（fail-closed）
        return ensureConfigReady()
            .then(Mono.fromCallable(() -> hydrateSafe(letter))
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .flatMap(this::doSendLetter));
    }

    private Mono<Result> doSendLetter(GoodnightLetter letter) {
        var spec = letter.getSpec();
        if (spec == null) {
            return Mono.error(new IllegalStateException("晚安信任务配置为空，已停止发送"));
        }
        var dedicated = spec.isDedicatedSender();
        // 以当前启用的信件数重新决定发送方式，旧任务里残留的 distributionMode 不再生效。
        var enabledLetters = spec.getLetters() == null ? List.<GoodnightLetter.Letter>of()
            : spec.getLetters().stream().filter(l -> l != null && l.isEnabled()).toList();
        var first = enabledLetters.isEmpty() ? null : enabledLetters.get(0);
        var effectiveMode = enabledLetters.size() > 1 ? "multi" : "all";
        var effectiveSubject = spec.getMailSubject();
        var effectiveBody = spec.getMailBody();
        if (first != null) {
            if (first.getTitle() != null && !first.getTitle().isBlank()) {
                effectiveSubject = first.getTitle();
            } else if (first.getSubject() != null && !first.getSubject().isBlank()) {
                effectiveSubject = first.getSubject();
            }
            if (first.getBody() != null && !first.getBody().isBlank()) {
                effectiveBody = first.getBody();
            }
        }
        final String subject = effectiveSubject;
        final String body = effectiveBody;
        if (nz(subject).isBlank()) {
            return Mono.error(new IllegalStateException("邮件主题为空，已停止发送"));
        }
        if (!"multi".equals(effectiveMode) && nz(body).isBlank()) {
            return Mono.error(new IllegalStateException("邮件正文为空，已停止发送"));
        }
        if ("multi".equals(effectiveMode)) {
            for (var letterItem : enabledLetters) {
                if (letterItem.getBody() == null || letterItem.getBody().isBlank()) {
                    // 多封信任务里任一启用信件正文为空都拒绝发送，避免发出空信
                    return Mono.error(new IllegalStateException("多封信任务中存在正文为空的信件，已停止发送"));
                }
            }
        }
        final String taskTitle = nz(spec.getTitle()).isBlank()
            ? (letter.getMetadata() == null ? "定时信任务" : nz(letter.getMetadata().getName()))
            : nz(spec.getTitle());
        final String firstLetterTitle = first != null && !nz(first.getTitle()).isBlank()
            ? first.getTitle() : subject;
        return withSendLock(Mono.zip(recipients(), setting.get()).flatMap(tuple -> {
            var signups = tuple.getT1();
            var cfg = tuple.getT2();
            if (!"multi".equals(effectiveMode)) {
                return send(signups, subject, body, spec.isHtml(), dedicated, taskTitle, firstLetterTitle);
            }
            var planMono = cfg != null && cfg.isShuffleLetters()
                ? orderedLetters(false).flatMap(tasks ->
                    distributionService.buildShuffled(signups, tasks, letter, spec.getMailSubject()))
                : distributionService.build(signups, spec);
            return planMono.flatMap(plan -> {
                if (plan.byEmail().isEmpty()) {
                    // 没有有效信件时回落第一封/任务默认正文，避免这一晚一封都发不出去
                    return send(signups, subject, body, spec.isHtml(), dedicated, taskTitle, firstLetterTitle);
                }
                return sendWithPlan(signups, plan, spec.isHtml(), dedicated, taskTitle);
            });
        }));
    }

    /** 发信前预览：有多少人会收到，以及每个人会收到哪一封。 */
    public record DistributionPreview(int total, String mode, List<Assignment> assignments,
                                      List<String> warnings) {
        public record Assignment(String email, String nickname, String school,
                                 int letterIndex, String letterTitle) {}
    }

    /** 生成发信方案预览，不发送任何邮件。 */
    public Mono<DistributionPreview> preview(GoodnightLetter letter) {
        return Mono.fromCallable(() -> hydrateSafe(letter))
            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .flatMap(this::doPreview);
    }

    private Mono<DistributionPreview> doPreview(GoodnightLetter letter) {
        var spec = letter.getSpec();
        if (spec == null) {
            return Mono.just(new DistributionPreview(0, "all", List.of(), List.of("任务配置为空")));
        }
        var enabled = spec.getLetters() == null ? List.<GoodnightLetter.Letter>of()
            : spec.getLetters().stream().filter(l -> l != null && l.isEnabled()).toList();
        var mode = enabled.size() > 1 ? "multi" : "all";
        return Mono.zip(recipientsForPreview(), setting.get()).flatMap(tuple -> {
            var signups = tuple.getT1();
            var cfg = tuple.getT2();
            boolean shuffled = cfg != null && cfg.isShuffleLetters();
            var rows = new ArrayList<DistributionPreview.Assignment>();
            var warnings = checkPreview(signups.size(), enabled);
            if ("all".equals(mode)) {
                var title = enabled.isEmpty() ? "" : letterTitle(enabled.get(0));
                for (var signup : signups) {
                    rows.add(assignment(signup, 0, title));
                }
                return Mono.just(new DistributionPreview(signups.size(), mode, rows, warnings));
            }
            var planMono = shuffled
                ? orderedLetters(true).flatMap(tasks ->
                    distributionService.buildShuffled(signups, tasks, letter, spec.getMailSubject()))
                : distributionService.build(signups, spec);
            return planMono.map(plan -> {
                for (var signup : signups) {
                    var snapshot = plan.byEmail().get(normalize(signup.getSpec().getEmail()));
                    if (snapshot == null) {
                        rows.add(assignment(signup, 0, "本晚无可用信件"));
                        continue;
                    }
                    if (shuffled) {
                        rows.add(assignment(signup, Math.max(snapshot.poolIndex(), 0), snapshot.subject()));
                        continue;
                    }
                    var index = 0;
                    for (var i = 0; i < enabled.size(); i++) {
                        var one = enabled.get(i);
                        if (sameText(letterTitle(one), snapshot.subject())
                            && sameText(one.getBody(), snapshot.body())) {
                            index = i;
                            break;
                        }
                    }
                    rows.add(assignment(signup, index, letterTitle(enabled.get(index))));
                }
                return new DistributionPreview(signups.size(), mode, rows, warnings);
            });
        });
    }

    /** 发信前检查：把明显会导致发空信/显示异常的问题提前告诉管理员。 */
    private static List<String> checkPreview(int recipients, List<GoodnightLetter.Letter> enabled) {
        var warnings = new ArrayList<String>();
        if (recipients == 0) warnings.add("当前没有可接收的报名者");
        if (enabled.isEmpty()) warnings.add("没有启用的信件");
        for (var i = 0; i < enabled.size(); i++) {
            var one = enabled.get(i);
            var label = "第 " + (i + 1) + " 封";
            if (letterTitle(one).isBlank()) warnings.add(label + "没写标题");
            var body = nz(one.getBody());
            if (body.isBlank()) warnings.add(label + "正文是空的");
            if (body.length() > 100 * 1024) warnings.add(label + "正文超过 100KB，部分邮箱可能显示不全");
            if (!body.contains("{{UNSUB_URL}}")) warnings.add(label + "没有放退订链接占位符");
        }
        return warnings;
    }

    private static DistributionPreview.Assignment assignment(Signup signup, int index, String title) {
        var spec = signup.getSpec();
        return new DistributionPreview.Assignment(
            spec == null ? "" : nz(spec.getEmail()),
            spec == null ? "" : nz(spec.getNickname()),
            spec == null ? "" : nz(spec.getSchool()),
            index, title);
    }

    private static String letterTitle(GoodnightLetter.Letter letter) {
        if (letter.getTitle() != null && !letter.getTitle().isBlank()) return letter.getTitle();
        if (letter.getSubject() != null && !letter.getSubject().isBlank()) return letter.getSubject();
        return "";
    }

    private static boolean sameText(String a, String b) {
        return (a == null ? "" : a).equals(b == null ? "" : b);
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /** 随机打乱要跨五晚取同一排列：按发送时间固定任务顺序，避免每次列表顺序漂移。 */
    private Mono<List<GoodnightLetter>> orderedLetters(boolean allowCache) {
        if (allowCache) {
            var cached = previewPool.get();
            if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
                return Mono.just(cached.letters());
            }
        }
        long version = previewVersion.get();
        return reactiveClient.listAll(GoodnightLetter.class, null, Sort.unsorted())
            .filter(letter -> letter.getSpec() != null && letter.getSpec().isEnabled())
            .sort(Comparator
                .comparing((GoodnightLetter letter) -> nz(letter.getSpec().getSendAt()))
                .thenComparing(letter -> letter.getMetadata() == null ? "" : nz(letter.getMetadata().getName())))
            .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .map(this::hydrateSafe)
            .collectList()
            .doOnNext(list -> {
                // 加载期间若配置被保存/删除已失效过缓存，旧的结果不再写回，避免旧池覆盖新配置
                if (allowCache && version == previewVersion.get()) {
                    previewPool.set(new CachedPool(list, System.currentTimeMillis() + PREVIEW_POOL_TTL_MS));
                }
            });
    }

    /** 预览用收件人快照短缓存；实际发送永远走 recipients() 实时读库并逐封复检退订。 */
    private Mono<List<Signup>> recipientsForPreview() {
        var cached = previewRecipients.get();
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
            return Mono.just(cached.signups());
        }
        return recipients().doOnNext(list ->
            previewRecipients.set(new CachedRecipients(list, System.currentTimeMillis() + PREVIEW_POOL_TTL_MS)));
    }

    /** 拉取有效报名并排除全部退订邮箱。 */
    private Mono<List<Signup>> recipients() {
        return Mono.zip(
                reactiveClient.listAll(Signup.class, null, Sort.unsorted())
                    .filter(s -> s.getSpec() != null && s.getSpec().getEmail() != null)
                    .collectList(),
                unsubscribeService.unsubscribedEmails())
            .map(tuple -> {
                var unsubscribed = tuple.getT2();
                return tuple.getT1().stream()
                    .filter(s -> !unsubscribed.contains(normalize(s.getSpec().getEmail())))
                    .toList();
            });
    }

    /** 按邮箱去重后的报名者索引（保持列表顺序），防止重复报名 CRD 写出重复记录。 */
    private static Map<String, Signup> indexByEmail(List<Signup> signups) {
        Map<String, Signup> map = new LinkedHashMap<>();
        for (var s : signups) {
            if (s != null && s.getSpec() != null && s.getSpec().getEmail() != null) {
                map.putIfAbsent(normalize(s.getSpec().getEmail()), s);
            }
        }
        return map;
    }

    /** 有界落库队列：容量上限 + 背压 + 有界并发 4，绝不无界堆积、不丢已发记录（HALO-040/234）。 */
    private static final class PersistQueue {
        static final int MAX_PENDING = 4096;
        static final int CONCURRENCY = 4;
        private final java.util.concurrent.Semaphore capacity =
            new java.util.concurrent.Semaphore(MAX_PENDING);
        private final java.util.concurrent.Semaphore slots =
            new java.util.concurrent.Semaphore(CONCURRENCY);
        private final java.util.concurrent.ConcurrentLinkedQueue<Mono<Void>> queue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final java.util.concurrent.atomic.AtomicInteger inFlight =
            new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean completed =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicInteger failedPersists =
            new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.CountDownLatch drained =
            new java.util.concurrent.CountDownLatch(1);
        /** 入队与完成标记同一把锁，消除 complete 与 offer 交错导致队列永不被 pump 的竞态（HALO-040/323）。 */
        private final Object lifecycleLock = new Object();

        /** 队列满时在 boundedElastic 线程上阻塞等待空位，形成背压；返回 false 表示未受理（调用方须报错）。 */
        boolean offer(Mono<Void> task) {
            try {
                capacity.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failedPersists.incrementAndGet();
                return false;
            }
            synchronized (lifecycleLock) {
                if (completed.get()) {
                    capacity.release();
                    failedPersists.incrementAndGet();
                    return false;
                }
                queue.add(task);
            }
            pump();
            return true;
        }

        void complete() {
            boolean changed;
            synchronized (lifecycleLock) {
                changed = completed.compareAndSet(false, true);
            }
            if (changed) {
                pump();
            }
        }

        private void pump() {
            while (slots.tryAcquire()) {
                Mono<Void> task;
                synchronized (lifecycleLock) {
                    task = queue.poll();
                }
                if (task == null) {
                    slots.release();
                    break;
                }
                inFlight.incrementAndGet();
                task.onErrorResume(error -> {
                    failedPersists.incrementAndGet();
                    log.warn("单封发信落库失败（已发但落库未确认）: {}", error.toString());
                    return Mono.empty();
                })
                    .doFinally(signal -> {
                        inFlight.decrementAndGet();
                        slots.release();
                        capacity.release();
                        pump();
                    })
                    .subscribe();
            }
            synchronized (lifecycleLock) {
                if (completed.get() && queue.isEmpty() && inFlight.get() == 0) {
                    drained.countDown();
                }
            }
        }

        boolean await(long millis) {
            try {
                return drained.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        /** 排空硬上限：超时返回 false 并明确报错，绝不无限持锁（HALO-040/323）。 */
        boolean awaitDrainedBounded(long millis) {
            try {
                return drained.await(millis, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        void markFailed() {
            failedPersists.incrementAndGet();
        }

        int failed() {
            return failedPersists.get();
        }

        int remaining() {
            return queue.size() + inFlight.get();
        }
    }

    /** drain 超时阈值：超过该时长仍报明确错误（但锁保留到落完，不误报完成）。 */
    private static final long PERSIST_DRAIN_TIMEOUT_MS = 60_000L;
    /** 排空硬上限：存储永挂时最多再等 5 分钟即释放锁并报「已发落库未确认」。 */
    private static final long PERSIST_DRAIN_HARD_LIMIT_MS = 5L * 60 * 1000;

    /** 统一发信：按邮箱去重，逐封出结果立即落库（在下一封间隔之前）。 */
    private Mono<Result> send(List<Signup> signups, String subject, String body,
                              boolean rawHtml, boolean dedicated, String taskName, String letterTitle) {
        if (signups.isEmpty()) {
            return Mono.just(new Result(0, 0, 0));
        }
        var emailToSignup = indexByEmail(signups);
        Set<String> persisted = ConcurrentHashMap.newKeySet();
        var bodyText = body == null ? "" : body;
        var title = subject == null || subject.isBlank() ? GoodnightMailService.DEFAULT_SUBJECT : subject;
        var batchId = java.util.UUID.randomUUID().toString();
        // 逐封发送成功后立即投递到有界并发落库队列，不攒到批末：崩溃/取消时已发记录不丢（HALO-234/040/210）
        var persistQueue = new PersistQueue();
        var sendMono = mailService.sendBatch(signups, title, bodyText, rawHtml, dedicated, (email, ok) -> {
            if (persisted.add(email)) {
                boolean accepted = persistQueue.offer(
                    persistOne(emailToSignup.get(email), ok, taskName, title, letterTitle, batchId,
                        persistQueue));
                if (!accepted) {
                    log.error("已发邮件落库任务未被受理，请人工核对状态（{}）", email);
                }
            }
        });
        return sendMono.flatMap(sendResult -> {
            // 兜底补齐未触发回调的邮箱（例如整批超时走 onErrorReturn），已落库的绝不重写
            for (var entry : sendResult.outcomes().entrySet()) {
                var email = normalize(entry.getKey());
                if (persisted.add(email)) {
                    boolean accepted = persistQueue.offer(persistOne(emailToSignup.get(email),
                        Boolean.TRUE.equals(entry.getValue()), taskName, title, letterTitle, batchId,
                        persistQueue));
                    if (!accepted) {
                        log.error("已发邮件兜底落库任务未被受理，请人工核对状态（{}）", email);
                    }
                }
            }
            var result = new Result(sendResult.sent(), sendResult.failed(), emailToSignup.size());
            // 所有回调与兜底投递已结束，先标记入队完成再等待排空（否则 drained 永不触发）
            persistQueue.complete();
            return Mono.fromCallable(() -> {
                boolean onTime = persistQueue.await(PERSIST_DRAIN_TIMEOUT_MS);
                if (!onTime) {
                    // 超时：保留锁到硬上限，期间继续排空；硬上限后明确报错释放锁，不无限挂起
                    log.warn("发信落库收尾超过 {}ms，仍有 {} 条待落库，锁继续保留至硬性上限",
                        PERSIST_DRAIN_TIMEOUT_MS, persistQueue.remaining());
                    onTime = persistQueue.awaitDrainedBounded(
                        Math.max(1000L, PERSIST_DRAIN_HARD_LIMIT_MS - PERSIST_DRAIN_TIMEOUT_MS));
                }
                return onTime;
            })
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .flatMap(onTime -> {
                    int failed = persistQueue.failed();
                    if (failed > 0) {
                        return Mono.<Result>error(new IllegalStateException(
                            "已发送 " + result.sent() + " 封，其中 " + failed
                                + " 封发信状态/记录落库未确认，请核对后台发信记录后补发"));
                    }
                    return onTime ? Mono.just(result)
                        : Mono.<Result>error(new IllegalStateException(
                            "发信落库收尾超时（仍有 " + persistQueue.remaining()
                                + " 条已发落库未确认），请核对后台发信记录后补发"));
                });
        })
            .doOnCancel(() -> Mono.fromRunnable(() -> {
                persistQueue.complete();
                persistQueue.await(PERSIST_DRAIN_TIMEOUT_MS);
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).subscribe())
            .doOnError(error -> Mono.fromRunnable(() -> {
                persistQueue.complete();
                persistQueue.await(PERSIST_DRAIN_TIMEOUT_MS);
            }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).subscribe())
            .doFinally(signal -> persistQueue.complete());
    }

    /** 按分发计划发信：每封可能主题/正文不同，非阻塞串行逐封发送并统一保持 3–5 秒间隔、逐封即时落库。 */
    private Mono<Result> sendWithPlan(List<Signup> signups, ExchangeDistributionService.Plan plan,
                                      boolean rawHtml, boolean dedicated, String taskName) {
        if (signups.isEmpty()) {
            return Mono.just(new Result(0, 0, 0));
        }
        var emailToSignup = indexByEmail(signups);
        var entries = new ArrayList<>(plan.byEmail().entrySet());
        int size = entries.size();
        var batchId = java.util.UUID.randomUUID().toString();
        return Flux.fromIterable(entries)
            .index()
            .concatMap(indexed -> {
                long index = indexed.getT1();
                var entry = indexed.getT2();
                var email = entry.getKey();
                var target = emailToSignup.get(email);
                if (target == null) return Mono.empty();
                var snapshot = entry.getValue();
                var subject = snapshot.subject().isBlank()
                    ? GoodnightMailService.DEFAULT_SUBJECT : snapshot.subject();
                // 长批次间隔数小时，发送前逐封复检退订状态，已退订的直接跳过
                var unsubscribedMono = unsubscribeService.isUnsubscribed(email);
                var itemMono = (unsubscribedMono == null ? Mono.just(false) : unsubscribedMono)
                    .flatMap(unsubscribed -> {
                        if (Boolean.TRUE.equals(unsubscribed)) {
                            return Mono.empty();
                        }
                        return mailService.sendBatch(List.of(target), subject, snapshot.body(),
                                rawHtml, dedicated, null)
                            .map(r -> Boolean.TRUE.equals(r.outcomes().getOrDefault(email, r.sent() > 0)))
                            .onErrorReturn(false)
                            .flatMap(ok -> persistOne(target, ok, taskName, subject, subject, batchId)
                                .thenReturn(ok));
                    });
                if (index >= size - 1) return itemMono;
                long gap = ThreadLocalRandom.current()
                    .nextLong(GoodnightMailService.SEND_GAP_MIN_MS, GoodnightMailService.SEND_GAP_MAX_MS + 1);
                return itemMono.flatMap(ok -> Mono.delay(Duration.ofMillis(gap)).thenReturn(ok));
            })
            .collectList()
            .map(list -> {
                int sent = 0;
                for (var ok : list) if (Boolean.TRUE.equals(ok)) sent++;
                return new Result(sent, list.size() - sent, emailToSignup.size());
            });
    }

    /**
     * 单人即时落库：返回冷 Mono，由调用方在 boundedElastic 上订阅执行，回调线程不阻塞。
     * SendRecord 使用「报名者 + 信件 + 批次」的确定性幂等 name，重试绝不新建 UUID 造成重复记录。
     */
    private Mono<Void> persistOne(Signup snapshot, boolean ok, String taskName,
                                  String subject, String letterTitle, String batchId) {
        return persistOne(snapshot, ok, taskName, subject, letterTitle, batchId, null);
    }

    private Mono<Void> persistOne(Signup snapshot, boolean ok, String taskName,
                                  String subject, String letterTitle, String batchId,
                                  PersistQueue queue) {
        if (snapshot == null || snapshot.getMetadata() == null) {
            return Mono.empty();
        }
        var name = snapshot.getMetadata().getName();
        var sentAt = Instant.now().toString();
        var recordName = sendRecordName(name, letterTitle, batchId);
        return Mono.<Void>fromCallable(() -> {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    // 下游写入校验本地 fence 代次 + 持有 token：旧持有者/已过期租约的迟到回调不得覆盖新批次；
                    // 不再逐封远程读租约（HALO-040/323：读失败静默丢记录），避免把已发记录误丢
                    if (sendLock.currentFence() != activeFence.get()
                        || activeToken.get() == null
                        || !activeToken.get().equals(sendLock.currentToken())) {
                        log.warn("发信租约 fence 已变更或已失去持有权，拒绝旧批次写入: {}", name);
                        return null;
                    }
                    var freshOpt = client.fetch(Signup.class, name);
                    if (freshOpt.isEmpty()) return null;
                    var fresh = freshOpt.get();
                    var spec = fresh.getSpec();
                    if (spec == null) return null;
                    if (ok) {
                        spec.setStatus("SENT");
                        spec.setSentAt(sentAt);
                        spec.setFailReason(null);
                    } else {
                        spec.setStatus("FAILED");
                        spec.setFailReason("邮件投递失败，请检查发信配置、邮箱容量或稍后使用失败补发");
                    }
                    client.update(fresh);

                    var record = new SendRecord();
                    var md = new run.halo.app.extension.Metadata();
                    md.setName(recordName);
                    md.setCreationTimestamp(Instant.now());
                    record.setMetadata(md);
                    var rs = new SendRecord.Spec();
                    rs.setEmail(normalize(spec.getEmail()));
                    rs.setNickname(nz(spec.getNickname()));
                    rs.setSchool(nz(spec.getSchool()));
                    rs.setTaskName(nz(taskName));
                    rs.setSubject(nz(subject));
                    rs.setLetterTitle(nz(letterTitle));
                    rs.setSentAt(sentAt);
                    rs.setSuccess(ok);
                    record.setSpec(rs);
                    if (client.fetch(SendRecord.class, recordName).isEmpty()) {
                        client.create(record);
                    }
                    return null;
                } catch (RuntimeException e) {
                    if (attempt == 2) {
                        log.warn("发信状态/记录落库失败（{}）: {}", name, e.toString());
                        if (queue != null) queue.markFailed();
                    }
                }
            }
            return null;
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
            .onErrorResume(error -> {
                log.warn("发信落库 Mono 异常（{}）: {}", name, error.toString());
                return Mono.empty();
            });
    }

    /** Halo 资源名要求小写字母/数字/-：用 SHA-256 摘要保证确定性且长度合规。 */
    static String sendRecordName(String signupName, String letterTitle, String batchId) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            for (var part : new String[]{nz(signupName), nz(letterTitle), nz(batchId)}) {
                md.update(part.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                md.update((byte) 0);
            }
            return "gn-rec-" + java.util.HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            return "gn-rec-" + Integer.toHexString(
                java.util.Objects.hash(signupName, letterTitle, batchId));
        }
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(java.util.Locale.ROOT);
    }

}
