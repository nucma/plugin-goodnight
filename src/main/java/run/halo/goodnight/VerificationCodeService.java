package run.halo.goodnight;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/**
 * 邮箱验证码：生成 6 位码，存内存（带过期），发到报名邮箱。
 *
 * <p>发信链路：插件后台独立 SMTP → 复用 Halo 系统邮箱配置由插件原样发 HTML →
 * 最后回退 Halo 通知中心（模板会改写正文，只作兜底）。验证码只存在内存，
 * 插件重启即失效（报名是短时效操作，可接受），校验时一次性消费。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VerificationCodeService {

    /** ReasonType，与 extensions/notification.yaml 里声明的一致（回退链路用）。 */
    public static final String CODE_REASON = "goodnight-verify-code";
    static final String RECEIPT_EMAIL_ATTR = "receiptEmail";
    static final Duration CODE_TTL = Duration.ofMinutes(10);
    static final Duration SEND_INTERVAL = Duration.ofSeconds(60);

    private final NotificationCenter notificationCenter;
    private final NotificationReasonEmitter notificationReasonEmitter;
    private final SmtpMailService smtpMailService;
    private final HaloMailService haloMailService;

    /** 验证码邮件主题前缀，编号直接拼在后面（锁屏/列表一眼可读）。 */
    private static final String CODE_SUBJECT = "晚安计划·邮箱验证码";

    /** 验证码邮件正文模板，放在资源里方便改版：{{CODE}} 为完整验证码，{{D1}}..{{D6}} 为逐位。 */
    private static final String CODE_HTML = loadCodeTemplate();

    private static String loadCodeTemplate() {
        try (var in = VerificationCodeService.class.getResourceAsStream("/mail/verify-code.html")) {
            if (in == null) {
                throw new IllegalStateException("缺少验证码邮件模板资源: /mail/verify-code.html");
            }
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取验证码邮件模板失败", e);
        }
    }

    static String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;");
    }

    /** 把 6 位码灌进模板：完整码用于预文本与标题，逐位用于六个格子。 */
    static String renderCodeHtml(String code, String wall) {
        var safeWall = wall == null || wall.isBlank() ? "全国高校自媒体联盟" : escapeHtml(wall);
        var html = CODE_HTML.replace("{{CODE}}", code)
            .replace("{{WALL}}", safeWall);
        for (var i = 0; i < 6 && i < code.length(); i++) {
            html = html.replace("{{D" + (i + 1) + "}}", String.valueOf(code.charAt(i)));
        }
        return html;
    }

    /** 发码结果：区分限流、已派发、投递失败，避免把真实故障误报成「太频繁」。 */
    public enum SendOutcome { SENT, THROTTLED, FAILED }

    /** 用途隔离（HALO-243/324）：报名/查改寄语/查本人卡各自只认本用途发出的码。 */
    public static final String PURPOSE_WISH = "wish";
    public static final String PURPOSE_MY_CARD = "my-card";

    /** 一条验证码记录；包级可见，便于 {@link #putCode} 把新建的实例返回给回滚逻辑。 */
    record CodeEntry(String code, Instant expiresAt, String purpose) {
        CodeEntry(String code, Instant expiresAt) {
            this(code, expiresAt, null);
        }
    }

    /**
     * 同一邮箱可保留最近几次发出的有效验证码：重发会换新码（旧邮件可能还在路上/置顶），
     * 若只认最后一个码，用户照着上一封邮件填就会提示「验证码不对」。这里保留 10 分钟内
     * 最近 2 个码（并行有效码越少爆破命中面越小），任一个通过都算验证成功；修改成功时一次性清空该邮箱全部码。
     */
    private final Map<String, java.util.List<CodeEntry>> codes = new ConcurrentHashMap<>();
    private static final int MAX_CODES_PER_EMAIL = 2;
    private final Map<String, Instant> lastSent = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    private static String normalize(String email) {
        return email == null ? "" : email.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * 记下一个有效验证码（包级可见，供单测直接验证多码并存语义）。
     *
     * @return 本次新建的条目实例；发送失败回滚时按实例移除，不按码值删除，
     *         避免误删此前已发出的同值旧码
     */
    /** 内存表上限：超过后清理已过期条目，防止匿名发码把 Map 撑到 OOM。 */
    private static final int MAX_TRACKED_EMAILS = 2000;

    private void pruneIfNeeded() {
        if (codes.size() <= MAX_TRACKED_EMAILS && lastSent.size() <= MAX_TRACKED_EMAILS) {
            return;
        }
        var now = Instant.now();
        codes.entrySet().removeIf(entry -> entry.getValue() == null
            || entry.getValue().stream().noneMatch(e -> !e.expiresAt().isBefore(now)));
        lastSent.entrySet().removeIf(entry -> entry.getValue() == null
            || entry.getValue().plus(SEND_INTERVAL.multipliedBy(2)).isBefore(now));
        // 仍然超限（短时间内大量不同邮箱）：只淘汰最旧的一批，不再整表清空（HALO-144/188）
        trimOldest(codes, MAX_TRACKED_EMAILS, list -> list.stream()
            .mapToLong(e -> e.expiresAt().toEpochMilli()).max().orElse(0L));
        trimOldest(lastSent, MAX_TRACKED_EMAILS, instant -> instant.toEpochMilli());
    }

    /** 把超过上限的 map 按「最早过期/最旧」逐个移除，避免 clear() 误伤全部状态。 */
    private static <K, V> void trimOldest(Map<K, V> map, int max, java.util.function.ToLongFunction<V> age) {
        if (map.size() <= max) {
            return;
        }
        int excess = map.size() - max;
        map.entrySet().stream()
            .sorted(java.util.Comparator.comparingLong(e -> age.applyAsLong(e.getValue())))
            .limit(excess)
            .map(Map.Entry::getKey)
            .toList()
            .forEach(key -> {
                V value = map.get(key);
                if (value != null) {
                    map.remove(key, value);
                }
            });
    }

    CodeEntry putCode(String email, String code, Instant expiresAt) {
        return putCode(email, code, expiresAt, null);
    }

    CodeEntry putCode(String email, String code, Instant expiresAt, String purpose) {
        pruneIfNeeded();
        var normalized = normalize(email);
        var entry = new CodeEntry(code, expiresAt, purpose);
        codes.compute(normalized, (key, list) -> {
            var now = Instant.now();
            var next = new java.util.ArrayList<CodeEntry>();
            if (list != null) {
                for (var e : list) {
                    if (!e.expiresAt().isBefore(now)) {
                        next.add(e);
                    }
                }
            }
            next.add(entry);
            // entry 总在末尾，超限时只会淘汰最旧的条目，不会把本次新建的挤掉
            while (next.size() > MAX_CODES_PER_EMAIL) {
                next.remove(0);
            }
            return next;
        });
        return entry;
    }

    /** 发送失败回滚：只移除本次 putCode 新建的那一条（按实例比较），不影响此前已发出的旧码。 */
    private void removeEntry(String normalized, CodeEntry entry) {
        codes.computeIfPresent(normalized, (key, list) -> {
            var next = new java.util.ArrayList<CodeEntry>();
            for (var e : list) {
                if (e != entry) {
                    next.add(e);
                }
            }
            return next.isEmpty() ? null : next;
        });
    }

    /** 生成并发送验证码。 */
    public Mono<SendOutcome> sendCode(String email) {
        return sendCode(email, null, null);
    }

    /**
     * 公开接口用的快速发码：限流 / 前置校验类结果立即返回；真正投递邮件最多等待
     * {@link #FAST_DISPATCH_WAIT}，超过就先按 SENT 返回，让前端马上结束等待，邮件继续在后台发。
     * 后台投递失败仍按原逻辑回滚验证码与限流占位，用户 60 秒后即可重试。
     */
    public Mono<SendOutcome> sendCodeFast(String email, String school, String wall) {
        return sendCodeFast(email, school, wall, null);
    }

    /** 带用途隔离的快速发码（HALO-243/324）。 */
    public Mono<SendOutcome> sendCodeFast(String email, String school, String wall, String purpose) {
        return Mono.defer(() -> {
            var sink = Sinks.<SendOutcome>one();
            sendCode(email, school, wall, purpose).subscribe(
                outcome -> sink.tryEmitValue(outcome),
                error -> {
                    if (sink.tryEmitError(error).isFailure()) {
                        log.warn("验证码邮件后台派发失败（{}）: {}", normalize(email), error.toString());
                    }
                });
            return sink.asMono()
                .timeout(FAST_DISPATCH_WAIT, Mono.just(SendOutcome.SENT))
                // 已收到明确结果（含 THROTTLED / FAILED）时直接透传；后台超时后仍异常则兜底 SENT
                .onErrorResume(error -> {
                    log.warn("验证码邮件状态等待异常（{}）: {}", normalize(email), error.toString());
                    return Mono.just(SendOutcome.SENT);
                });
        });
    }

    /** 前端快速返回上限：超过该时长不再等 SMTP / Halo 邮箱链路完成。 */
    static final Duration FAST_DISPATCH_WAIT = Duration.ofSeconds(2);

    /** 带学校参数的版本：独立 SMTP 时按学校选对应校墙的发信邮箱。 */
    public Mono<SendOutcome> sendCode(String email, String school, String wall) {
        return sendCode(email, school, wall, null);
    }

    /** 带用途隔离的版本（HALO-243/324）：发出的码只能通过同用途 verify/check 消费。 */
    public Mono<SendOutcome> sendCode(String email, String school, String wall, String purpose) {
        var normalized = normalize(email);
        var now = Instant.now();
        // 限流检查与时间戳占位合并为同一次 compute（ConcurrentHashMap 对同 key 原子执行）：
        // 旧写法「先 lastSent.get 判断、再 lastSent.put」在并发下存在中间窗口，同邮箱两个并发请求
        // 会同时通过 60 秒校验、各发一封验证码。现在只有抢到占位的请求才继续生成并投递验证码；
        // 未抢到的请求保留原时间戳（不顺延冷却期）并直接返回 THROTTLED。
        boolean[] acquired = {false};
        lastSent.compute(normalized, (key, prev) -> {
            if (prev != null && prev.plus(SEND_INTERVAL).isAfter(now)) {
                acquired[0] = false; // 仍在 60 秒冷却内：保留原时间戳，不占位
                return prev;
            }
            acquired[0] = true; // 已过冷却期：写入本次时间戳占位
            return now;
        });
        if (!acquired[0]) {
            return Mono.just(SendOutcome.THROTTLED); // 60 秒内不允许重发
        }
        var code = String.format("%06d", random.nextInt(1000000));
        var entry = putCode(normalized, code, now.plus(CODE_TTL), purpose);

        var html = renderCodeHtml(code, wall);
        // 验证码同时放进标题：收件箱列表、锁屏推送里不用点开邮件就能看到。
        // 与通知中心模板 "晚安计划 · 邮箱验证码 [(${code})]" 保持同一口径；
        // Halo 邮箱通道日志已对主题中的 6 位数字脱敏，不会把码明文写进日志。
        return smtpMailService.sendOne(normalized, CODE_SUBJECT, html, school)
            .flatMap(smtpOutcome -> {
                if (smtpOutcome.delivered()) {
                    return Mono.just(SendOutcome.SENT);
                }
                // 结果未知（超时/发送中断）：服务器可能已收信，保留本次验证码且绝不换通道重发
                if (!smtpOutcome.fallbackAllowed()) {
                    log.warn("验证码独立 SMTP 发信结果未知（{}），保留本次验证码且不回退其它通道", normalized);
                    return Mono.just(SendOutcome.SENT);
                }
                // 后台没单独配 SMTP 或确认未投递时，复用 Halo 系统邮箱由插件原样发 HTML；
                // 两边都不可配置/确认未投递才回退通知中心（模板会改写正文，带模板尾巴）。
                return haloMailService.send(normalized, CODE_SUBJECT, html)
                    .flatMap(haloOutcome -> {
                        if (haloOutcome.delivered()) {
                            return Mono.just(SendOutcome.SENT);
                        }
                        if (!haloOutcome.fallbackAllowed()) {
                            log.warn("验证码 Halo 邮箱发信结果未知（{}），保留本次验证码且不回落通知中心", normalized);
                            return Mono.just(SendOutcome.SENT);
                        }
                        return emitCode(normalized, code, wall)
                            .subscribeOn(Schedulers.boundedElastic())
                            .timeout(Duration.ofSeconds(10))
                            .thenReturn(SendOutcome.SENT);
                    });
            })
            .onErrorResume(error -> {
                log.warn("晚安计划验证码邮件派发失败: {}", error.toString());
                // 投递失败：只回滚本次生成的码与限流时间戳，让用户可立即重试，不被误锁 60 秒；
                // 之前已经发到用户邮箱里的旧码仍保持有效（按实例回滚，不按码值删）。
                // 两参 remove(key, value) 只在当前值仍是本次占位的 now 时才删除：
                // 若本次投递耗时超过 60 秒、后续请求已写入更新的时间戳，则不会误删后来者的占位。
                removeEntry(normalized, entry);
                lastSent.remove(normalized, now);
                return Mono.just(SendOutcome.FAILED);
            });
    }

    /**
     * 锁定按「邮箱 + IP」组合（HALO-187）：第三方从其它 IP 输错不会锁住受害者；
     * 跨 IP 分布式失败只按时间窗衰减计分并渐进增加校验延迟，绝不硬锁受害者邮箱。
     */
    private static final int MAX_FAILURES_PER_EMAIL = 5;
    private static final double DISTRIBUTED_DELAY_THRESHOLD = 20.0;
    private static final Duration FAILURE_LOCK = Duration.ofMinutes(10);
    private static final Duration FAILURE_DECAY_WINDOW = Duration.ofSeconds(60);
    private static final int MAX_TRACKED_FAILURES = 2000;
    static final String DEFAULT_IP = "unknown";
    private record FailureState(double score, Instant lastFailure, Instant lockedUntil) {}
    private final Map<String, FailureState> failures = new ConcurrentHashMap<>();
    private final Map<String, FailureState> distributedFailures = new ConcurrentHashMap<>();

    private static String failureKey(String normalized, String ip) {
        return failureKey(normalized, ip, null);
    }

    private static String failureKey(String normalized, String ip, String purpose) {
        return normalized + "|" + (ip == null || ip.isBlank() ? DEFAULT_IP : ip)
            + (purpose == null || purpose.isBlank() ? "" : "|" + purpose);
    }

    /** 指数时间窗衰减：60 秒内无新失败则旧分数持续衰减，避免历史失败永久累积。 */
    private static double decayedScore(FailureState old, Instant now) {
        if (old == null) return 0.0;
        long elapsed = Math.max(0L, Duration.between(old.lastFailure(), now).toMillis());
        return old.score() * Math.exp(-elapsed / (double) FAILURE_DECAY_WINDOW.toMillis());
    }

    private void pruneFailures(Instant now) {
        for (var map : java.util.List.of(failures, distributedFailures)) {
            map.entrySet().removeIf(e -> e.getValue() == null
                || (decayedScore(e.getValue(), now) < 0.5
                    && (e.getValue().lockedUntil() == null || !e.getValue().lockedUntil().isAfter(now))));
            if (map.size() > MAX_TRACKED_FAILURES) {
                // 只淘汰未锁定条目并保留活跃锁定，绝不 clear() 整表
                int excess = map.size() - MAX_TRACKED_FAILURES;
                var it = map.entrySet().iterator();
                while (it.hasNext() && excess > 0) {
                    var value = it.next().getValue();
                    if (value == null || value.lockedUntil() == null || !value.lockedUntil().isAfter(now)) {
                        it.remove();
                        excess--;
                    }
                }
            }
        }
        distributedNextAllowed.entrySet().removeIf(e -> e.getValue() == null || !e.getValue().isAfter(now));
    }

    private boolean isLocked(String normalized, String ip, Instant now, String purpose) {
        var local = failures.get(failureKey(normalized, ip, purpose));
        return local != null && local.lockedUntil() != null && local.lockedUntil().isAfter(now);
    }

    /** 渐进惩罚的非阻塞截止时间：高频失败时拒绝请求，绝不 Thread.sleep 占用工作线程（HALO-290）。 */
    private final Map<String, Instant> distributedNextAllowed = new ConcurrentHashMap<>();

    /** 非阻塞渐进延迟惩罚是否生效：未到截止时间的请求立即返回失败，不占线程。 */
    private boolean isDistributedDelayActive(String normalized, Instant now) {
        var until = distributedNextAllowed.get(normalized);
        return until != null && until.isAfter(now);
    }

    /** 按衰减后的失败分数设置下一次允许尝试的截止时间（上限 800ms），不 sleep。 */
    private void scheduleProgressiveDelay(String normalized, Instant now) {
        var global = distributedFailures.get(normalized);
        if (global == null) return;
        double score = decayedScore(global, now);
        if (score < DISTRIBUTED_DELAY_THRESHOLD) return;
        long millis = Math.min(800L, (long) ((score - DISTRIBUTED_DELAY_THRESHOLD + 1) * 20));
        if (millis > 0) {
            distributedNextAllowed.merge(normalized, now.plusMillis(millis),
                (old, next) -> next.isAfter(old) ? next : old);
        }
    }

    private void recordFailure(String normalized, String ip, Instant now, String purpose) {
        pruneFailures(now);
        var key = failureKey(normalized, ip, purpose);
        failures.compute(key, (k, old) -> {
            if (old != null && old.lockedUntil() != null && old.lockedUntil().isAfter(now)) {
                return old; // 仍在锁定期，不累加也不解锁
            }
            double score = decayedScore(old, now) + 1.0;
            if (score >= MAX_FAILURES_PER_EMAIL) {
                return new FailureState(0.0, now, now.plus(FAILURE_LOCK));
            }
            return new FailureState(score, now, null);
        });
        // 仅对「确实发过验证码」的邮箱累计跨 IP 失败，且永不硬锁（只渐进延迟）
        if (codes.containsKey(normalized)) {
            distributedFailures.compute(normalized, (k, old) -> {
                double score = Math.min(100.0, decayedScore(old, now) + 1.0);
                return new FailureState(score, now, null);
            });
        }
    }

    private void clearFailures(String normalized, String ip, String purpose) {
        failures.remove(failureKey(normalized, ip, purpose));
        distributedFailures.remove(normalized);
        distributedNextAllowed.remove(normalized);
    }

    /** 校验验证码，成功即消费（一次性）：匹配到就清空该邮箱全部码，未匹配不得消费任何码。 */
    public boolean verify(String email, String code) {
        return verify(email, code, DEFAULT_IP);
    }

    /** 带客户端 IP 的校验：锁定按邮箱+IP 组合。 */
    public boolean verify(String email, String code, String ip) {
        return verify(email, code, ip, null);
    }


    /** 带用途隔离的校验（HALO-243/324）：只消费同用途的码，失败计数也按用途分桶。 */
    public boolean verify(String email, String code, String ip, String purpose) {
        if (email == null || code == null) {
            return false;
        }
        var normalized = normalize(email);
        var trimmed = code.trim();
        var now = Instant.now();
        if (isLocked(normalized, ip, now, purpose) || isDistributedDelayActive(normalized, now)) {
            return false;
        }
        expireLocalLock(normalized, ip, now, purpose);
        boolean[] matched = {false};
        // 校验与消费合并为同一次 compute（ConcurrentHashMap 对同 key 原子执行）：
        // 旧写法「先 check 再 codes.remove」在并发下存在中间窗口，会误删校验期间刚重发的新码。
        codes.compute(normalized, (key, list) -> {
            if (list == null) {
                return null;
            }
            boolean hit = false;
            var alive = new java.util.ArrayList<CodeEntry>();
            for (var e : list) {
                if (e.expiresAt().isBefore(now)) {
                    continue; // 顺带清掉过期项
                }
                if (java.util.Objects.equals(e.purpose(), purpose)
                    && constantTimeEquals(e.code(), trimmed)) {
                    hit = true;
                }
                alive.add(e);
            }
            if (hit) {
                matched[0] = true;
                // 一次性消费：清空该邮箱全部有效码（不只是匹配到的那一条）
                return null;
            }
            // 未匹配：保留仍存活的条目，仅清理过期项
            return alive.isEmpty() ? null : alive;
        });
        if (matched[0]) {
            clearFailures(normalized, ip, purpose);
        } else {
            recordFailure(normalized, ip, now, purpose);
            scheduleProgressiveDelay(normalized, now);
        }
        return matched[0];
    }

    private void expireLocalLock(String normalized, String ip, Instant now, String purpose) {
        var key = failureKey(normalized, ip, purpose);
        var failure = failures.get(key);
        if (failure != null && failure.lockedUntil() != null && !failure.lockedUntil().isAfter(now)) {
            failures.remove(key, failure);
        }
    }

    /**
     * 校验但不消费：供「查本人寄语」这类只读操作使用。
     * 用户在同一个弹层里先查后改，查询若消费掉验证码，紧跟着的保存就会因码已失效而失败。
     * 验证码仍有 10 分钟有效期，且只有本人邮箱能收到，只读场景允许复用。
     * 同一邮箱在有效期内重发过多次时，任一未过期且匹配的验证码都有效。
     */
    public boolean check(String email, String code) {
        return check(email, code, DEFAULT_IP);
    }

    /** 带客户端 IP 的只读校验。 */
    public boolean check(String email, String code, String ip) {
        return check(email, code, ip, null);
    }


    /** 带用途隔离的只读校验（HALO-243/324）。 */
    public boolean check(String email, String code, String ip, String purpose) {
        if (email == null || code == null) {
            return false;
        }
        var normalized = normalize(email);
        var trimmed = code.trim();
        var now = Instant.now();
        if (isLocked(normalized, ip, now, purpose) || isDistributedDelayActive(normalized, now)) {
            return false;
        }
        expireLocalLock(normalized, ip, now, purpose);
        boolean[] matched = {false};
        codes.computeIfPresent(normalized, (key, list) -> {
            var alive = new java.util.ArrayList<CodeEntry>();
            for (var e : list) {
                if (e.expiresAt().isBefore(now)) {
                    continue;
                }
                alive.add(e);
                if (java.util.Objects.equals(e.purpose(), purpose)
                    && constantTimeEquals(e.code(), trimmed)) {
                    matched[0] = true;
                }
            }
            return alive.isEmpty() ? null : alive;
        });
        if (matched[0]) {
            clearFailures(normalized, ip, purpose);
            return true;
        }
        recordFailure(normalized, ip, now, purpose);
        scheduleProgressiveDelay(normalized, now);
        return false;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) {
            return false;
        }
        int diff = 0;
        for (var i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    /** 回退链路：Halo 通知中心。 */
    private Mono<Void> emitCode(String email, String code, String wall) {
        var interest = new Subscription.InterestReason();
        interest.setReasonType(CODE_REASON);
        interest.setExpression("props.%s == '%s'".formatted(
            RECEIPT_EMAIL_ATTR, email.replace("'", "''")));
        var subscriber = new Subscription.Subscriber();
        subscriber.setName(UserIdentity.anonymousWithEmail(email).name());

        var subject = Reason.Subject.builder()
            .apiVersion("goodnight.plugin.halo.run/v1alpha1")
            .kind("Signup")
            .name("verify-" + email)
            .title(CODE_SUBJECT)
            .build();
        Map<String, Object> attributes = Map.of(
            RECEIPT_EMAIL_ATTR, email,
            "code", code,
            "email", email,
            "wall", wall == null ? "" : wall
        );
        return notificationCenter.subscribe(subscriber, interest)
            .then(notificationReasonEmitter.emit(CODE_REASON, builder -> builder
                .author(UserIdentity.anonymousWithEmail(email))
                .subject(subject)
                .attributes(attributes)))
            .then();
    }
}
