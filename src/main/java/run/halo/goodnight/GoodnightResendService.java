package run.halo.goodnight;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

/**
 * 发信失败补发服务。
 *
 * <p>核心约定：
 * <ul>
 *   <li>补发对象按邮箱去重：最近一次投递失败或报名状态为 FAILED，且失败后没有更晚的成功投递；排除退订邮箱。</li>
 *   <li>只走已配置的 SMTP 原样通道（独立 SMTP 优先，其次 Halo 系统邮箱），不回落通知中心，失败如实保留 FAILED 并记录原因。</li>
 *   <li>严格串行逐封发送，每封之间随机间隔 3～5 秒（最后一封发完不等；不使用批次长休息）。</li>
 *   <li>后台异步执行 + 防重入，接口立即返回；连续 3 封失败自动停止，避免邮箱容量故障时持续空跑。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoodnightResendService {

    static final long GAP_MIN_MS = GoodnightMailService.SEND_GAP_MIN_MS;
    static final long GAP_MAX_MS = GoodnightMailService.SEND_GAP_MAX_MS;
    static final int MAX_CONSECUTIVE_FAILURES = 3;
    static final String DEFAULT_SUBJECT = GoodnightMailService.DEFAULT_SUBJECT;
    private static final String SCHEDULE_NAME = "goodnight-mail-schedule";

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

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicReference<ResendProgress> progress =
        new AtomicReference<>(idleProgress());
    private volatile RunSignals activeSignals;
    private volatile Disposable subscription;

    /* ---------------- 对外视图模型 ---------------- */

    public record FailurePerson(String email, String nickname, String school, String failReason,
                                String lastFailedAt, String lastSubject, String resendSubject) {}

    public record FailureListView(int total, int unsubscribedExcluded, List<FailurePerson> items) {}

    public record AttemptView(String email, boolean success, String error, String at) {}

    public record ResendProgress(boolean running, String state, String sourceLabel,
                                 int total, int done, int sent, int failed,
                                 String currentEmail, String message,
                                 String startedAt, String finishedAt, List<AttemptView> recent) {}

    public record ResendRequest(String sourceType, String letterName, String subject, String body,
                                Boolean html, List<String> emails) {}

    /* ---------------- 内部模型 ---------------- */

    private record CandidateItem(String email, Signup signup, String nickname, String school,
                                 String failReason, String lastFailedAt, String lastSubject) {}

    private record CandidateSnapshot(List<CandidateItem> items, int unsubscribedExcluded) {}

    private record PlannedContent(String subject, String body, String letterTitle) {}

    record ResendItem(Signup signup, String email, String subject, String body,
                      String letterTitle, boolean rawHtml, String taskName) {}

    private record PreparedJob(List<ResendItem> items, String sourceLabel, String startedAt,
                               RunSignals signals, String lockToken, long fence) {}

    /** 单次运行信号：cancel=管理员手动取消；abortReason=连续失败等原因自动中止。 */
    static final class RunSignals {
        final AtomicBoolean cancel = new AtomicBoolean(false);
        final AtomicReference<String> abortReason = new AtomicReference<>(null);
    }

    private static ResendProgress idleProgress() {
        return new ResendProgress(false, "IDLE", "", 0, 0, 0, 0, "",
            "尚未开始补发", "", "", List.of());
    }

    public boolean isRunning() {
        return running.get();
    }

    public ResendProgress progress() {
        return progress.get();
    }

    /* ---------------- 失败名单查询 ---------------- */

    /** 查询当前仍待补发的失败名单；sourceType=letter 且传了 letterName 时同时算出每人本次会收到的主题。 */
    public Mono<FailureListView> listFailures(String sourceType, String letterName) {
        return listFailures(sourceType, letterName, false);
    }

    /**
     * @param includeAll true 时返回全部未退订报名者（供管理员手动勾选范围），
     *                   兼容旧版多波重发把所有人状态覆盖成 SENT 的场景；false 为严格失败候选口径。
     */
    public Mono<FailureListView> listFailures(String sourceType, String letterName, boolean includeAll) {
        Mono<CandidateSnapshot> source = includeAll ? findAllPool() : findCandidates();
        return source.publishOn(Schedulers.boundedElastic()).flatMap(snap -> {
            boolean letterMode = (sourceType == null || sourceType.isBlank() || "letter".equals(sourceType))
                && letterName != null && !letterName.isBlank();
            if (!letterMode) {
                return Mono.just(toView(snap, Map.of()));
            }
            return Mono.fromCallable(() -> client.fetch(GoodnightLetter.class, letterName).orElse(null))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(letter -> {
                    if (letter == null) return Mono.just(toView(snap, Map.of()));
                    var signups = snap.items().stream().map(CandidateItem::signup).toList();
                    return planLetterContent(letter, signups)
                        .map(plan -> toView(snap, plan));
                })
            .defaultIfEmpty(toView(snap, Map.of()));
        });
    }

    private static FailureListView toView(CandidateSnapshot snap, Map<String, PlannedContent> plan) {
        var rows = new ArrayList<FailurePerson>();
        for (var item : snap.items()) {
            var planned = plan.get(item.email());
            rows.add(new FailurePerson(item.email(), item.nickname(), item.school(), item.failReason(),
                item.lastFailedAt(), item.lastSubject(), planned == null ? "" : planned.subject()));
        }
        return new FailureListView(rows.size(), snap.unsubscribedExcluded(), rows);
    }

    /** 失败名单口径：与后台 FAILED 状态 + 最新一条失败投递记录对齐，按邮箱去重并排除后续已成功投递者。 */
    private Mono<CandidateSnapshot> findCandidates() {
        return Mono.zip(
                reactiveClient.listAll(Signup.class, null, Sort.unsorted())
                    .filter(s -> s.getSpec() != null && s.getMetadata() != null).collectList(),
                reactiveClient.listAll(SendRecord.class, null, Sort.unsorted()).collectList(),
                unsubscribeService.unsubscribedEmails())
            .map(tuple -> {
                List<Signup> signups = tuple.getT1();
                List<SendRecord> records = tuple.getT2();
                Set<String> unsubscribed = new HashSet<>();
                for (var u : tuple.getT3()) unsubscribed.add(normalize(u));

                Map<String, Signup> signupByEmail = new LinkedHashMap<>();
                for (var s : signups) {
                    var email = normalize(s.getSpec().getEmail());
                    if (!isEmail(email)) continue;
                    var existing = signupByEmail.get(email);
                    if (existing == null
                        || (!"FAILED".equals(existing.getSpec().getStatus())
                            && "FAILED".equals(s.getSpec().getStatus()))) {
                        signupByEmail.put(email, s);
                    }
                }

                Map<String, List<SendRecord>> recordsByEmail = new HashMap<>();
                for (var r : records) {
                    if (r.getSpec() == null) continue;
                    var email = normalize(r.getSpec().getEmail());
                    if (email.isEmpty()) continue;
                    recordsByEmail.computeIfAbsent(email, k -> new ArrayList<>()).add(r);
                }

                var out = new ArrayList<CandidateItem>();
                int unsubSkipped = 0;
                for (var entry : signupByEmail.entrySet()) {
                    var email = entry.getKey();
                    var signup = entry.getValue();
                    var spec = signup.getSpec();
                    var history = recordsByEmail.getOrDefault(email, List.of());

                    SendRecord latestRecord = null;
                    SendRecord latestFailed = null;
                    Instant lastSuccessAt = null;
                    for (var r : history) {
                        var t = recordTime(r);
                        if (latestRecord == null || !t.isBefore(recordTime(latestRecord))) {
                            latestRecord = r;
                        }
                        if (r.getSpec().isSuccess()) {
                            if (lastSuccessAt == null || t.isAfter(lastSuccessAt)) lastSuccessAt = t;
                        } else {
                            if (latestFailed == null || !t.isBefore(recordTime(latestFailed))) {
                                latestFailed = r;
                            }
                        }
                    }
                    boolean latestFailedFlag = latestRecord != null && !latestRecord.getSpec().isSuccess();
                    boolean statusFailed = "FAILED".equals(spec.getStatus());
                    boolean successAfterFailure = latestFailed != null && lastSuccessAt != null
                        && lastSuccessAt.isAfter(recordTime(latestFailed));
                    if (!latestFailedFlag && !(statusFailed && !successAfterFailure)) continue;

                    var nickname = nz(spec.getNickname());
                    var school = nz(spec.getSchool());
                    var failReason = nz(spec.getFailReason());
                    if (failReason.isBlank()) failReason = "邮件投递失败";
                    String lastFailedAt = "";
                    String lastSubject = "";
                    if (latestFailed != null) {
                        lastFailedAt = nz(latestFailed.getSpec().getSentAt());
                        if (lastFailedAt.isBlank()) lastFailedAt = recordTime(latestFailed).toString();
                        lastSubject = nz(latestFailed.getSpec().getSubject());
                    }
                    if (unsubscribed.contains(email)) {
                        unsubSkipped++;
                        continue;
                    }
                    out.add(new CandidateItem(email, signup, nickname, school, failReason,
                        lastFailedAt, lastSubject));
                }
                out.sort(Comparator.comparing(CandidateItem::lastFailedAt).reversed()
                    .thenComparing(CandidateItem::email));
                return new CandidateSnapshot(List.copyOf(out), unsubSkipped);
            });
    }

    /**
     * 全部可补发池：所有带有效邮箱且未退订的报名者（按邮箱去重），不依赖 FAILED 标记。
     * 用于「从全部报名者中手动勾选」以及手动指定 emails 提交时的目标解析。
     */
    private Mono<CandidateSnapshot> findAllPool() {
        return Mono.zip(
                reactiveClient.listAll(Signup.class, null, Sort.unsorted())
                    .filter(s -> s.getSpec() != null && s.getMetadata() != null).collectList(),
                reactiveClient.listAll(SendRecord.class, null, Sort.unsorted()).collectList(),
                unsubscribeService.unsubscribedEmails())
            .publishOn(Schedulers.boundedElastic())
            .map(tuple -> {
                List<Signup> signups = tuple.getT1();
                List<SendRecord> records = tuple.getT2();
                Set<String> unsubscribed = new HashSet<>();
                for (var u : tuple.getT3()) unsubscribed.add(normalize(u));

                Map<String, Signup> signupByEmail = new LinkedHashMap<>();
                Set<String> unsubEmails = new HashSet<>();
                for (var s : signups) {
                    var email = normalize(s.getSpec().getEmail());
                    if (!isEmail(email)) continue;
                    if (unsubscribed.contains(email)) {
                        unsubEmails.add(email);
                        continue;
                    }
                    var existing = signupByEmail.get(email);
                    if (existing == null
                        || (!"FAILED".equals(existing.getSpec().getStatus())
                            && "FAILED".equals(s.getSpec().getStatus()))) {
                        signupByEmail.put(email, s);
                    }
                }

                Map<String, List<SendRecord>> recordsByEmail = new HashMap<>();
                for (var r : records) {
                    if (r.getSpec() == null) continue;
                    var email = normalize(r.getSpec().getEmail());
                    if (email.isEmpty()) continue;
                    recordsByEmail.computeIfAbsent(email, k -> new ArrayList<>()).add(r);
                }

                var out = new ArrayList<CandidateItem>();
                for (var entry : signupByEmail.entrySet()) {
                    var email = entry.getKey();
                    var signup = entry.getValue();
                    var spec = signup.getSpec();
                    var history = recordsByEmail.getOrDefault(email, List.of());
                    SendRecord latestRecord = null;
                    SendRecord latestFailed = null;
                    for (var r : history) {
                        var t = recordTime(r);
                        if (latestRecord == null || !t.isBefore(recordTime(latestRecord))) latestRecord = r;
                        if (!r.getSpec().isSuccess()
                            && (latestFailed == null || !t.isBefore(recordTime(latestFailed)))) {
                            latestFailed = r;
                        }
                    }
                    boolean failedState = "FAILED".equals(spec.getStatus())
                        || (latestRecord != null && !latestRecord.getSpec().isSuccess());
                    String failReason;
                    if (failedState) {
                        failReason = nz(spec.getFailReason());
                        if (failReason.isBlank()) failReason = "最近一次投递失败";
                    } else {
                        failReason = "当前状态 " + (nz(spec.getStatus()).isBlank() ? "未发送" : spec.getStatus())
                            + "（手动范围可勾选补发）";
                    }
                    SendRecord displayRecord = latestFailed != null ? latestFailed : latestRecord;
                    String lastTime = "";
                    String lastSubject = "";
                    if (displayRecord != null) {
                        lastTime = nz(displayRecord.getSpec().getSentAt());
                        if (lastTime.isBlank()) lastTime = recordTime(displayRecord).toString();
                        lastSubject = nz(displayRecord.getSpec().getSubject());
                    } else if (!nz(spec.getSentAt()).isBlank()) {
                        lastTime = spec.getSentAt();
                    }
                    out.add(new CandidateItem(email, signup, nz(spec.getNickname()), nz(spec.getSchool()),
                        failReason, lastTime, lastSubject));
                }
                out.sort(Comparator.comparing(CandidateItem::lastFailedAt).reversed()
                    .thenComparing(CandidateItem::email));
                return new CandidateSnapshot(List.copyOf(out), unsubEmails.size());
            });
    }

    /* ---------------- 补发启动 / 取消 ---------------- */

    /** 启动异步补发；校验失败同步报错（409 运行中 / 400 参数或配置问题）。 */
    public Mono<ResendProgress> start(ResendRequest request) {
        return Mono.fromCallable(() -> prepare(request))
            .subscribeOn(Schedulers.boundedElastic())
            .map(prepared -> {
                launch(prepared);
                return progress.get();
            });
    }

    public ResendProgress cancel() {
        var current = activeSignals;
        if (current != null && running.get()) {
            current.cancel.set(true);
            progress.updateAndGet(p -> new ResendProgress(p.running(), p.state(), p.sourceLabel(),
                p.total(), p.done(), p.sent(), p.failed(), p.currentEmail(),
                "正在取消：当前这封处理完后停止（当前发送间隙结束后不再继续）", p.startedAt(), p.finishedAt(), p.recent()));
        }
        return progress.get();
    }

    private PreparedJob prepare(ResendRequest req) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("补发任务正在进行中，请勿重复操作");
        }
        String lockToken = null;
        try {
            if (req == null) throw new IllegalArgumentException("缺少补发参数");
            // 与定时/立即发送/发信台共用同一把 JVM 全局发信锁，杜绝补发与正发并发重复投递
            lockToken = sendLock.acquire();
            if (lockToken == null) {
                throw new SendLockBusyException("已有发信任务正在执行中，请等待其完成后再补发");
            }
            Boolean channelReady = mailService.hasDirectMailChannel().block(Duration.ofSeconds(10));
            if (!Boolean.TRUE.equals(channelReady)) {
                throw new IllegalArgumentException(
                    "独立 SMTP 与 Halo 系统邮箱均未配置可用发信账号，请先配置发信邮箱或 Halo 系统邮件后再补发");
            }

            List<CandidateItem> targets;
            if (req.emails() != null && !req.emails().isEmpty()) {
                // 手动勾选提交：从「全部未退订报名者」解析目标，绝不与严格失败候选求交集
                // （旧版多波重发可能已把未成功者的状态覆盖成 SENT，严格失败候选会为 0 人）
                var pool = findAllPool().block(Duration.ofSeconds(60));
                Map<String, CandidateItem> byEmail = new LinkedHashMap<>();
                if (pool != null) {
                    for (var c : pool.items()) byEmail.putIfAbsent(c.email(), c);
                }
                Set<String> wanted = new java.util.LinkedHashSet<>();
                for (var e : req.emails()) {
                    var n = normalize(e);
                    if (isEmail(n)) wanted.add(n);
                }
                targets = new ArrayList<>();
                for (var email : wanted) {
                    var item = byEmail.get(email);
                    if (item != null) targets.add(item);
                }
            } else {
                var snapshot = findCandidates().block(Duration.ofSeconds(60));
                targets = new ArrayList<CandidateItem>(snapshot == null ? List.of() : snapshot.items());
            }
            if (targets.isEmpty()) {
                throw new IllegalArgumentException("没有需要补发的人员（可能已补发成功、已退订或未勾选）");
            }

            var targetSignups = targets.stream().map(CandidateItem::signup).toList();
            var sourceType = req.sourceType() == null || req.sourceType().isBlank()
                ? "letter" : req.sourceType().trim();

            List<ResendItem> items;
            String sourceLabel;
            String startedAt = Instant.now().toString();
            if ("custom".equals(sourceType)) {
                var body = nz(req.body());
                if (body.isBlank()) throw new IllegalArgumentException("补发正文不能为空");
                var subject = nz(req.subject()).isBlank() ? DEFAULT_SUBJECT : req.subject().trim();
                boolean rawHtml = Boolean.TRUE.equals(req.html());
                sourceLabel = "手动正文：" + subject;
                items = new ArrayList<>();
                for (var t : targets) {
                    items.add(new ResendItem(t.signup(), t.email(), subject, body, subject, rawHtml,
                        "补发·手动正文"));
                }
            } else if ("schedule".equals(sourceType)) {
                var schedule = client.fetch(GoodnightSchedule.class, SCHEDULE_NAME).orElse(null);
                var spec = schedule == null ? null : schedule.getSpec();
                var body = spec == null ? "" : nz(spec.getMailBody());
                if (body.isBlank()) throw new IllegalArgumentException("旧版定时配置的正文为空，无法用于补发");
                var subject = nz(spec.getMailSubject()).isBlank() ? DEFAULT_SUBJECT : spec.getMailSubject();
                sourceLabel = "定时配置：" + subject;
                items = new ArrayList<>();
                for (var t : targets) {
                    items.add(new ResendItem(t.signup(), t.email(), subject, body, subject, false,
                        "补发·定时配置"));
                }
            } else {
                var letterName = nz(req.letterName()).trim();
                if (letterName.isEmpty()) throw new IllegalArgumentException("请选择用于补发的定时发信任务");
                var letter = client.fetch(GoodnightLetter.class, letterName).orElse(null);
                if (letter == null || letter.getSpec() == null) {
                    throw new IllegalArgumentException("所选定时发信任务不存在，请重新选择");
                }
                var spec = letter.getSpec();
                var plan = planLetterContent(letter, targetSignups).block(Duration.ofSeconds(60));
                var fallbackTitle = nz(spec.getTitle()).isBlank() ? letterName : spec.getTitle();
                sourceLabel = "任务：" + fallbackTitle;
                String taskName = "补发·" + fallbackTitle;
                items = new ArrayList<>();
                for (var t : targets) {
                    var content = plan.get(t.email());
                    if (content == null || content.body().isBlank()) {
                        throw new IllegalArgumentException("所选任务中存在空白正文，请先完善任务正文后再补发");
                    }
                    items.add(new ResendItem(t.signup(), t.email(), content.subject(), content.body(),
                        content.letterTitle(), spec.isHtml(), taskName));
                }
            }

            cancelStaleSubscription();
            var signals = new RunSignals();
            activeSignals = signals;
            progress.set(new ResendProgress(true, "RUNNING", sourceLabel, items.size(), 0, 0, 0,
                items.get(0).email(), "补发进行中（每封间隔随机 3–5 秒）", startedAt, "", List.of()));

            return new PreparedJob(items, sourceLabel, startedAt, signals, lockToken,
                sendLock.currentFence());
        } catch (RuntimeException e) {
            // 仅释放本次真正拿到的锁；锁冲突时 lockToken 为 null，绝不能释放别人持有的锁
            if (lockToken != null) {
                sendLock.release(lockToken);
            }
            running.set(false);
            activeSignals = null;
            throw e;
        }
    }

    /** 插件停止时调用：取消进行中的补发并释放锁（doFinally 会走 finishRun 释放）。 */
    public void shutdown() {
        var signals = activeSignals;
        if (signals != null) {
            signals.cancel.set(true);
        }
        cancelStaleSubscription();
        progress.updateAndGet(p -> p.running()
            ? new ResendProgress(false, "CANCELLED", p.sourceLabel(), p.total(), p.done(),
                p.sent(), p.failed(), "", "插件已停用，补发任务已停止", p.startedAt(),
                Instant.now().toString(), p.recent())
            : p);
    }

    private void cancelStaleSubscription() {
        var old = subscription;
        if (old != null && !old.isDisposed()) old.dispose();
    }

    private void launch(PreparedJob job) {
        var signals = job.signals();
        // HALO-045：长补发共用心跳，每 5 分钟续期租约，避免超过 30min 被其它实例抢占
        var heartbeat = Flux.interval(Duration.ofMinutes(5), Duration.ofMinutes(5))
            .subscribe(tick -> sendLock.renew(job.lockToken()));
        Disposable disposable;
        try {
            disposable = buildSendFlux(job.items(), signals,
                item -> mailService.sendOneForResend(item.signup(), item.subject(), item.body(), item.rawHtml()),
                (item, result) -> Mono.<Void>fromRunnable(() -> persistOutcome(job, item, result))
                    .subscribeOn(Schedulers.boundedElastic()),
                GoodnightResendService::nextGapMs,
                ms -> Mono.delay(Duration.ofMillis(ms)),
                email -> progress.updateAndGet(p -> new ResendProgress(p.running(), p.state(),
                    p.sourceLabel(), p.total(), p.done(), p.sent(), p.failed(), email,
                    p.message(), p.startedAt(), p.finishedAt(), p.recent())))
            .doFinally(signal -> {
                heartbeat.dispose();
                finishRun(job, signals);
            })
            .subscribeOn(Schedulers.boundedElastic())
            .subscribe();
        } catch (RuntimeException e) {
            heartbeat.dispose();
            sendLock.release(job.lockToken());
            running.set(false);
            if (activeSignals == signals) activeSignals = null;
            throw e;
        }
        subscription = disposable;
    }

    private void finishRun(PreparedJob job, RunSignals signals) {
        try {
            var p = progress.get();
            String abort = signals.abortReason.get();
            int remaining = Math.max(0, p.total() - p.done());
            String state;
            String message;
            if (abort != null) {
                state = "ABORTED";
                message = abort + " 已尝试 " + p.done() + "/" + p.total()
                    + " 封（成功 " + p.sent() + "，失败 " + p.failed() + "），未发送 " + remaining
                    + " 人仍保留在失败名单中。";
            } else if (signals.cancel.get()) {
                state = "CANCELLED";
                message = "已手动取消补发：成功 " + p.sent() + " 封，失败 " + p.failed()
                    + " 封，未发送 " + remaining + " 人仍保留在失败名单中。";
            } else {
                state = "COMPLETED";
                message = "补发完成：成功 " + p.sent() + " 封，失败 " + p.failed() + " 封"
                    + (p.failed() > 0 ? "（失败者仍可再次补发）" : "。");
            }
            progress.set(new ResendProgress(false, state, job.sourceLabel(), p.total(), p.done(),
                p.sent(), p.failed(), "", message, job.startedAt(), Instant.now().toString(), p.recent()));
        } finally {
            sendLock.release(job.lockToken());
            running.set(false);
            if (activeSignals == signals) activeSignals = null;
        }
    }

    /* ---------------- 发送队列（严格 3～5s 间隔，可单测） ---------------- */

    static long nextGapMs() {
        return java.util.concurrent.ThreadLocalRandom.current()
            .nextLong(GAP_MIN_MS, GAP_MAX_MS + 1);
    }

    /**
     * 串行逐封发送并间隔等待的纯 Reactor 流水线。
     *
     * <p>先执行落库与进度回调，再在返回前挂起 3～5 秒间隙：concatMap 会等间隙结束后才拉取下一人，
     * 因此下一封邮件一定在上封结束 3～5 秒后才发出，最后一封之后不接间隙。
     * 中途取消/连续失败中止时，当前封完成后立即停止，不再拉取下一人。</p>
     */
    Flux<AttemptView> buildSendFlux(List<ResendItem> items, RunSignals signals,
                                    Function<ResendItem, Mono<SmtpMailService.DeliveryResult>> sender,
                                    BiFunction<ResendItem, SmtpMailService.DeliveryResult, Mono<Void>> persister,
                                    LongSupplier gapSupplier,
                                    Function<Long, Mono<Long>> delayFn,
                                    java.util.function.Consumer<String> onCurrent) {
        var consecutiveFailures = new AtomicInteger(0);
        return Flux.fromIterable(items)
            .index()
            .concatMap(indexed -> {
                long index = indexed.getT1();
                var item = indexed.getT2();
                if (signals.cancel.get() || signals.abortReason.get() != null) {
                    return Mono.<AttemptView>empty();
                }
                onCurrent.accept(item.email());
                Mono<SmtpMailService.DeliveryResult> sendMono = Mono.defer(() -> sender.apply(item))
                    .timeout(GoodnightMailService.RESEND_SINGLE_TIMEOUT)
                    .onErrorResume(err -> Mono.just(new SmtpMailService.DeliveryResult(
                        false, err.getMessage() == null ? err.toString() : err.getMessage())));
                return sendMono.flatMap(result -> {
                    var safe = result == null
                        ? new SmtpMailService.DeliveryResult(false, "投递无返回结果") : result;
                    if (safe.success()) {
                        consecutiveFailures.set(0);
                    } else if (consecutiveFailures.incrementAndGet() >= MAX_CONSECUTIVE_FAILURES) {
                        signals.abortReason.compareAndSet(null,
                            "连续 " + MAX_CONSECUTIVE_FAILURES + " 封投递失败，已自动停止，请检查发信邮箱容量、授权码或 SMTP 限制。");
                    }
                    var view = new AttemptView(item.email(), safe.success(), nz(safe.error()),
                        Instant.now().toString());
                    // 落库与进度更新在发送完成后立即执行；延迟只卡住下一次邮件的发起，最后一封不延迟。
                    return persister.apply(item, safe)
                        .onErrorResume(err -> {
                            log.warn("补发结果落库异常（{}）: {}", item.email(), err.toString());
                            return Mono.empty();
                        })
                        .then(Mono.just(view))
                        .flatMap(v -> {
                            // 落库后再次检查取消/熔断标志，避免落库期间点了取消还多等一个间隔。
                            boolean needGap = index < items.size() - 1
                                && !signals.cancel.get()
                                && signals.abortReason.get() == null;
                            if (!needGap) return Mono.just(v);
                            long gap = Math.max(GAP_MIN_MS, Math.min(GAP_MAX_MS, gapSupplier.getAsLong()));
                            return delayFn.apply(gap).thenReturn(v);
                        });
                });
            });
    }

    /* ---------------- 状态与记录落库 ---------------- */

    private void persistOutcome(PreparedJob job, ResendItem item, SmtpMailService.DeliveryResult result) {
        boolean ok = result.success();
        String error = nz(result.error());
        String now = Instant.now().toString();

        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                // HALO-289/045：补发落库同样校验 fence 代次与本地 token，旧持有者不得覆盖新批次状态
                if (sendLock.currentFence() != job.fence()
                    || !job.lockToken().equals(sendLock.currentToken())) {
                    log.warn("补发租约 fence 已变更，拒绝旧批次写入: {}", item.email());
                    return;
                }
                var fresh = client.fetch(Signup.class, item.signup().getMetadata().getName())
                    .orElse(item.signup());
                var spec = fresh.getSpec();
                if (spec != null) {
                    if (ok) {
                        spec.setStatus("SENT");
                        spec.setSentAt(now);
                        spec.setFailReason(null);
                    } else {
                        spec.setStatus("FAILED");
                        spec.setFailReason(error.isBlank()
                            ? "邮件投递失败，请检查发信邮箱配置或容量后重试"
                            : (error.length() > 200 ? error.substring(0, 200) : error));
                    }
                    client.update(fresh);
                }
                break;
            } catch (RuntimeException e) {
                if (attempt == 2) {
                    log.warn("补发状态回写失败（{}）: {}", item.email(), e.toString());
                }
            }
        }

        try {
            var record = new SendRecord();
            var md = new Metadata();
            md.setName(UUID.randomUUID().toString());
            md.setCreationTimestamp(Instant.now());
            record.setMetadata(md);
            var rs = new SendRecord.Spec();
            rs.setEmail(item.email());
            rs.setNickname(nz(item.signup().getSpec() == null ? "" : item.signup().getSpec().getNickname()));
            rs.setSchool(nz(item.signup().getSpec() == null ? "" : item.signup().getSpec().getSchool()));
            rs.setTaskName(item.taskName());
            rs.setSubject(item.subject());
            rs.setLetterTitle(nz(item.letterTitle()));
            rs.setSentAt(now);
            rs.setSuccess(ok);
            record.setSpec(rs);
            client.create(record);
        } catch (RuntimeException e) {
            log.warn("补发记录落库失败（{}）: {}", item.email(), e.toString());
        }

        AttemptView view = new AttemptView(item.email(), ok, error, now);
        progress.updateAndGet(p -> {
            var recent = new ArrayList<AttemptView>();
            recent.add(view);
            for (var old : p.recent()) {
                if (recent.size() >= 12) break;
                recent.add(old);
            }
            return new ResendProgress(p.running(), p.state(), p.sourceLabel(), p.total(),
                p.done() + 1, p.sent() + (ok ? 1 : 0), p.failed() + (ok ? 0 : 1), "",
                "补发进行中（每封间隔随机 3–5 秒）", p.startedAt(), p.finishedAt(), List.copyOf(recent));
        });
    }

    /* ---------------- 任务内容规划（与 GoodnightSendExecutor 口径一致） ---------------- */

    private Mono<Map<String, PlannedContent>> planLetterContent(GoodnightLetter letter,
                                                                List<Signup> targets) {
        final GoodnightLetter hydratedLetter = hydrateSafe(letter);
        var spec = hydratedLetter == null ? null : hydratedLetter.getSpec();
        if (spec == null) return Mono.just(Map.of());
        var enabledLetters = spec.getLetters() == null ? List.<GoodnightLetter.Letter>of()
            : spec.getLetters().stream().filter(l -> l != null && l.isEnabled()).toList();
        var first = enabledLetters.isEmpty() ? null : enabledLetters.get(0);
        var effectiveMode = enabledLetters.size() > 1 ? "multi" : "all";
        String subject = nz(spec.getMailSubject());
        String body = nz(spec.getMailBody());
        if (first != null) {
            if (nz(first.getTitle()).isBlank() == false) subject = first.getTitle();
            else if (!nz(first.getSubject()).isBlank()) subject = first.getSubject();
            if (!nz(first.getBody()).isBlank()) body = first.getBody();
        }
        if (subject.isBlank()) subject = DEFAULT_SUBJECT;
        final String defaultSubject = subject;
        final String defaultBody = body;
        final String defaultLetterTitle = first != null && !nz(first.getTitle()).isBlank()
            ? first.getTitle() : defaultSubject;

        if (!"multi".equals(effectiveMode)) {
            Map<String, PlannedContent> map = new HashMap<>();
            for (var s : targets) {
                map.put(normalize(s.getSpec().getEmail()),
                    new PlannedContent(defaultSubject, defaultBody, defaultLetterTitle));
            }
            return Mono.just(map);
        }

        return setting.get().flatMap(cfg -> {
            // 轮询分配必须基于全体有效报名者的原始顺序计算游标，再挑出失败子集，
            // 否则子集重新从第 1 封轮询会导致失败者的信件与原批次错位（打乱模式本身按邮箱固定排列，不受影响）。
            Mono<ExchangeDistributionService.Plan> planMono = cfg != null && cfg.isShuffleLetters()
                ? orderedLetters().flatMap(tasks -> distributionService.buildShuffled(
                    targets, tasks, hydratedLetter, spec.getMailSubject()))
                : allEligibleSignups().flatMap(all -> distributionService.build(all, spec));
            return planMono.map(plan -> {
                Map<String, PlannedContent> map = new HashMap<>();
                for (var s : targets) {
                    var email = normalize(s.getSpec().getEmail());
                    var snapshot = plan.byEmail().get(email);
                    if (snapshot == null) {
                        map.put(email, new PlannedContent(defaultSubject, defaultBody, defaultLetterTitle));
                    } else {
                        var sub = snapshot.subject().isBlank() ? defaultSubject : snapshot.subject();
                        map.put(email, new PlannedContent(sub, nz(snapshot.body()), sub));
                    }
                }
                return map;
            });
        });
    }

    /** 与 GoodnightSendExecutor.recipients() 一致：全部带有效邮箱报名者按存储顺序排列并排除退订。 */
    private Mono<List<Signup>> allEligibleSignups() {
        return Mono.zip(
                reactiveClient.listAll(Signup.class, null, Sort.unsorted())
                    .filter(s -> s.getSpec() != null && s.getSpec().getEmail() != null)
                    .collectList(),
                unsubscribeService.unsubscribedEmails())
            .map(tuple -> {
                Set<String> unsub = new HashSet<>();
                for (var u : tuple.getT2()) unsub.add(normalize(u));
                return tuple.getT1().stream()
                    .filter(s -> isEmail(s.getSpec().getEmail()))
                    .filter(s -> !unsub.contains(normalize(s.getSpec().getEmail())))
                    .toList();
            });
    }

    private Mono<List<GoodnightLetter>> orderedLetters() {
        return reactiveClient.listAll(GoodnightLetter.class, null, Sort.unsorted())
            .filter(letter -> letter.getSpec() != null && letter.getSpec().isEnabled())
            .sort(Comparator
                .comparing((GoodnightLetter letter) -> nz(letter.getSpec().getSendAt()))
                .thenComparing(letter -> letter.getMetadata() == null ? "" : nz(letter.getMetadata().getName())))
            .publishOn(Schedulers.boundedElastic())
            .map(this::hydrateSafe)
            .collectList();
    }

    /* ---------------- 工具方法 ---------------- */

    private static Instant recordTime(SendRecord record) {
        var sentAt = record.getSpec() == null ? null : parseInstant(record.getSpec().getSentAt());
        if (sentAt != null) return sentAt;
        if (record.getMetadata() != null && record.getMetadata().getCreationTimestamp() != null) {
            return record.getMetadata().getCreationTimestamp();
        }
        return Instant.EPOCH;
    }

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isEmail(String email) {
        return email != null && email.matches("^[^@\\s,;]+@[^@\\s,;]+\\.[^@\\s,;]{2,}$");
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
