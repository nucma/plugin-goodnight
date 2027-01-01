package run.halo.goodnight;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 发信台登录暴力破解防护：按 IP 统计失败次数，窗口内达到阈值后临时锁定。
 *
 * <p>纯内存实现，重启清零；与会话 token 同一生命周期。发信台是单实例后台工具，
 * 不需要跨节点共享状态，内存态足够，避免引入额外存储依赖。</p>
 */
@Component
public class LoginGuard {

    /** 窗口内最多允许的失败次数，达到即锁定。 */
    static final int MAX_FAILURES = 5;
    /** 失败计数窗口：距上次失败超过此时长则重新起算。 */
    static final Duration WINDOW = Duration.ofMinutes(15);
    /** 达到阈值后的锁定时长。 */
    static final Duration LOCK = Duration.ofMinutes(15);

    private record Attempt(int failures, Instant lastAt, Instant lockedUntil) {}

    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();

    /** 返回剩余锁定秒数，0 表示未锁定；锁定到期自动清除。 */
    public long lockedSeconds(String ip) {
        var a = attempts.get(ip);
        if (a == null || a.lockedUntil() == null) {
            return 0;
        }
        var now = Instant.now();
        if (!a.lockedUntil().isAfter(now)) {
            attempts.remove(ip, a);
            return 0;
        }
        return Math.max(1, Duration.between(now, a.lockedUntil()).getSeconds());
    }

    /**
     * 记录一次失败，返回本次失败后是否处于锁定状态。
     * 锁定期内的失败不累加；锁定已过期后再失败则重新起算窗口。
     */
    /** 内存表上限：超过后清理已过期/过窗口的记录，防止伪造 IP 撑爆内存。 */
    private static final int MAX_TRACKED_IPS = 2000;

    private void pruneIfNeeded(Instant now) {
        if (attempts.size() <= MAX_TRACKED_IPS) {
            return;
        }
        attempts.entrySet().removeIf(entry -> {
            var a = entry.getValue();
            if (a == null) return true;
            boolean lockExpired = a.lockedUntil() == null || !a.lockedUntil().isAfter(now);
            boolean windowExpired = a.lastAt() == null
                || Duration.between(a.lastAt(), now).compareTo(WINDOW) > 0;
            return lockExpired && windowExpired;
        });
        if (attempts.size() > MAX_TRACKED_IPS) {
            // 只淘汰最旧且未处于锁定期的记录：不再整表 clear，避免 2000+ IP 灌满后把既有锁定一起清掉
            int excess = attempts.size() - MAX_TRACKED_IPS;
            var evict = attempts.entrySet().stream()
                .filter(entry -> {
                    var a = entry.getValue();
                    return a != null && (a.lockedUntil() == null || !a.lockedUntil().isAfter(now));
                })
                .sorted(java.util.Comparator.comparing(e ->
                    e.getValue().lastAt() == null ? Instant.EPOCH : e.getValue().lastAt()))
                .limit(excess)
                .map(java.util.Map.Entry::getKey)
                .toList();
            evict.forEach(attempts::remove);
        }
    }

    public boolean recordFailure(String ip) {
        var now = Instant.now();
        pruneIfNeeded(now);
        var attempt = attempts.compute(ip, (key, old) -> {
            if (old == null
                || old.lastAt() == null
                || Duration.between(old.lastAt(), now).compareTo(WINDOW) > 0
                || (old.lockedUntil() != null && !old.lockedUntil().isAfter(now))) {
                return new Attempt(1, now, null);
            }
            if (old.lockedUntil() != null && old.lockedUntil().isAfter(now)) {
                return old;
            }
            var failures = old.failures() + 1;
            return new Attempt(failures, now,
                failures >= MAX_FAILURES ? now.plus(LOCK) : null);
        });
        return attempt.lockedUntil() != null && attempt.lockedUntil().isAfter(now);
    }

    /** 登录成功：清除该 IP 的失败记录。 */
    public void recordSuccess(String ip) {
        attempts.remove(ip);
    }
}
