package run.halo.goodnight;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

/**
 * 全局发信互斥锁：单 JVM 原子锁 + 基于 ConfigMap 乐观锁的跨实例租约与 fencing token（HALO-045）。
 *
 * <p>定时信件、旧版 cron 定时、后台立即发送、独立发信台与失败补发全部共用这个锁：
 * 同一时刻只允许一个发信批次在跑，避免后台看不到进度时重复点击/双任务并发导致同一人收多封。</p>
 *
 * <p>多实例部署时，租约写在 ConfigMap {@code plugin-goodnight-send-lease} 的 {@code lease} 键，
 * 每次获取用乐观锁递增 fencing token；进程崩溃后租约到期（默认 8 小时，大于 7 小时整批超时）
 * 自动失效，避免死锁。获取返回一次性持有 token，释放必须携带同一 token（CAS）。</p>
 */
@Slf4j
@Component
public class GoodnightSendLock {

    public static final String LEASE_CONFIG_MAP = "plugin-goodnight-send-lease";
    public static final String LEASE_KEY = "lease";
    /**
     * 租约有效期 30 分钟：由活跃持有者每 5 分钟心跳续期（HALO-045），
     * 长批次不会过期，持有者崩溃后最多 30 分钟自动释放，不再挡满 8 小时。
     */
    static final long LEASE_TTL_MS = 30L * 60 * 1000;
    /** 心跳续期间隔。 */
    static final long LEASE_RENEW_INTERVAL_MS = 5L * 60 * 1000;
    private static final int MAX_CONFLICT_RETRIES = 5;
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private record Lease(String token, long expiresAt, long fence, String owner) {
        boolean active(long now) {
            return token != null && !token.isBlank() && expiresAt > now;
        }
    }

    /**
     * 进程级共享持有者：插件 reload/重启会重建 Spring 容器与新实例，
     * 若放在实例字段里新旧实例各拿各的锁，两个批次会同时发信。
     */
    private static final AtomicReference<String> HOLDER = new AtomicReference<>();
    private static final AtomicReference<Long> CURRENT_FENCE = new AtomicReference<>(0L);

    private final AtomicReference<String> holder = HOLDER;
    private final ExtensionClient client;
    private final String owner = java.net.InetAddress.getLoopbackAddress().getHostName()
        + "-" + UUID.randomUUID().toString().substring(0, 8);

    /** 无参构造供单元测试/独立工具使用（仅单 JVM 锁）。 */
    public GoodnightSendLock() {
        this(null);
    }

    @Autowired
    public GoodnightSendLock(ExtensionClient client) {
        this.client = client;
    }

    /** 尝试获取锁：先占本 JVM 锁，再基于 ConfigMap 乐观锁抢占分布式租约；成功返回持有 token。 */
    public String acquire() {
        String token = UUID.randomUUID().toString();
        if (!holder.compareAndSet(null, token)) {
            return null;
        }
        if (client == null) {
            return token;
        }
        try {
            long fence = acquireRemoteLease(token);
            CURRENT_FENCE.set(fence);
            return token;
        } catch (RuntimeException e) {
            // 租约不可用（存储故障/乐观锁冲突耗尽）：宁可拒绝发信，绝不退化为多实例并发
            holder.compareAndSet(token, null);
            return null;
        }
    }

    /** 仅当 token 与当前持有者一致时才释放；先释放远程租约再清本地，紧接着的 acquire 不会误撞未释放租约（HALO-289）。 */
    public boolean release(String token) {
        if (token == null || !holder.compareAndSet(token, token)) {
            return false;
        }
        if (client != null) {
            try {
                releaseRemoteLease(token);
            } catch (RuntimeException e) {
                // 释放失败不阻塞流程：租约到期后会自动失效
            }
        }
        holder.compareAndSet(token, null);
        CURRENT_FENCE.set(0L);
        return true;
    }

    /**
     * 活跃持有者心跳续期：仅当远端租约仍属于该 token 时延长过期时间，
     * 崩溃进程因不再续期会在 TTL 后自动失效；返回是否续期成功。
     */
    public boolean renew(String token) {
        if (token == null || !token.equals(holder.get()) || client == null) {
            return false;
        }
        try {
            var cm = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
            if (cm == null) return false;
            Lease current = parseLease(cm);
            if (current == null || !token.equals(current.token())) {
                return false;
            }
            var data = cm.getData() == null ? new HashMap<String, String>() : new HashMap<>(cm.getData());
            var extended = new Lease(current.token(), System.currentTimeMillis() + LEASE_TTL_MS,
                current.fence(), current.owner());
            data.put(LEASE_KEY, serialize(extended));
            cm.setData(data);
            for (int attempt = 0; attempt < MAX_CONFLICT_RETRIES; attempt++) {
                try {
                    client.update(cm);
                    return true;
                } catch (RuntimeException conflict) {
                    if (!isConflict(conflict) || attempt == MAX_CONFLICT_RETRIES - 1) {
                        return false;
                    }
                    var fresh = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
                    var latest = fresh == null ? null : parseLease(fresh);
                    if (latest == null || !token.equals(latest.token())) return false;
                    var freshData = fresh.getData() == null
                        ? new HashMap<String, String>() : new HashMap<>(fresh.getData());
                    freshData.put(LEASE_KEY, serialize(extended));
                    fresh.setData(freshData);
                    cm = fresh;
                }
            }
            return false;
        } catch (RuntimeException e) {
            log.warn("发信租约续期失败: {}", e.toString());
            return false;
        }
    }

    /**
     * 人工重置损坏/僵尸租约（仅限 manage 权限的站长调用，且本 JVM 无活跃批次时）：
     * 保留 fencing 计数单调递增，清空 token 与过期时间，恢复后可重新获取锁（HALO-045）。
     */
    public boolean resetLease() {
        if (holder.get() != null || client == null) {
            return false;
        }
        try {
            var cm = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
            if (cm == null) return true;
            // HALO-289：损坏租约（非法 JSON / 字段缺失）不能被 parseLease 当成活跃租约挡住重置
            Lease current = null;
            if (!isCorruptLeaseData(cm)) {
                current = parseLease(cm);
                if (current != null && current.active(System.currentTimeMillis())) {
                    return false; // 活跃租约不可被人工抢占
                }
            }
            var data = cm.getData() == null ? new HashMap<String, String>() : new HashMap<>(cm.getData());
            long fence = current == null ? 0L : Math.max(0L, current.fence());
            data.put(LEASE_KEY, serialize(new Lease("", 0L, fence, owner)));
            cm.setData(data);
            client.update(cm);
            log.info("站长已人工重置损坏/过期的发信租约（fence 保留为 {}）", fence);
            return true;
        } catch (RuntimeException e) {
            log.warn("人工重置发信租约失败: {}", e.toString());
            return false;
        }
    }

    public boolean isBusy() {
        if (holder.get() != null) {
            return true;
        }
        return client != null && remoteLeaseActive();
    }

    /** 当前持有者的 fencing token（单调递增），供下游写入做新旧持有者隔离。 */
    public long currentFence() {
        return CURRENT_FENCE.get() == null ? 0L : CURRENT_FENCE.get();
    }

    /** 下游写入前确认自己仍是远端租约与本地 fencing 的合法持有者。 */
    public boolean isHeldBy(String token) {
        if (token == null || !token.equals(holder.get())) {
            return false;
        }
        if (client == null) {
            return true;
        }
        try {
            var cm = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
            Lease lease = parseLease(cm);
            return lease != null && token.equals(lease.token()) && lease.active(System.currentTimeMillis());
        } catch (RuntimeException e) {
            return false; // 读不到租约按失去持有权处理，fail-closed
        }
    }

    /** 仅供测试/诊断查看当前持有 token。 */
    String currentToken() {
        return holder.get();
    }

    private long acquireRemoteLease(String token) {
        for (int attempt = 0; attempt < MAX_CONFLICT_RETRIES; attempt++) {
            var cm = fetchOrCreate();
            Lease current = parseLease(cm);
            long now = System.currentTimeMillis();
            if (current != null && current.active(now)) {
                throw new IllegalStateException("其它实例仍持有发信租约");
            }
            long fence = (current == null ? 0L : Math.max(0L, current.fence())) + 1L;
            var next = new Lease(token, now + LEASE_TTL_MS, fence, owner);
            cm.setData(Map.of(LEASE_KEY, serialize(next)));
            try {
                client.update(cm);
                return fence;
            } catch (RuntimeException conflict) {
                if (!isConflict(conflict) || attempt == MAX_CONFLICT_RETRIES - 1) {
                    throw conflict;
                }
            }
        }
        throw new IllegalStateException("发信租约乐观锁冲突重试耗尽");
    }

    private void releaseRemoteLease(String token) {
        var cm = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
        if (cm == null) return;
        Lease current = parseLease(cm);
        if (current == null || !token.equals(current.token())) {
            return; // 租约已被新持有者接管，绝不清除别人的租约
        }
        var data = cm.getData() == null ? new HashMap<String, String>() : new HashMap<>(cm.getData());
        // 只清 token/过期时间，保留单调递增的 fencing 计数
        data.put(LEASE_KEY, serialize(new Lease("", 0L, current.fence(), owner)));
        cm.setData(data);
        for (int attempt = 0; attempt < MAX_CONFLICT_RETRIES; attempt++) {
            try {
                client.update(cm);
                return;
            } catch (RuntimeException conflict) {
                if (!isConflict(conflict) || attempt == MAX_CONFLICT_RETRIES - 1) {
                    return;
                }
                var fresh = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
                if (fresh == null) return;
                var latest = parseLease(fresh);
                if (latest == null || !token.equals(latest.token())) return;
                fresh.setData(data);
                cm = fresh;
            }
        }
    }

    private boolean remoteLeaseActive() {
        try {
            var cm = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
            Lease lease = parseLease(cm);
            return lease != null && lease.active(System.currentTimeMillis());
        } catch (RuntimeException e) {
            return true; // 读不到租约时按占用处理，fail-closed
        }
    }

    private ConfigMap fetchOrCreate() {
        var existing = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
        if (existing != null) {
            return existing;
        }
        var cm = new ConfigMap();
        var meta = new Metadata();
        meta.setName(LEASE_CONFIG_MAP);
        cm.setMetadata(meta);
        cm.setData(Map.of(LEASE_KEY, serialize(new Lease("", 0L, 0L, owner))));
        try {
            client.create(cm);
            return cm;
        } catch (RuntimeException e) {
            if (isConflict(e)) {
                var created = client.fetch(ConfigMap.class, LEASE_CONFIG_MAP).orElse(null);
                if (created != null) return created;
            }
            throw e;
        }
    }

    private static Lease parseLease(ConfigMap cm) {
        if (cm == null || cm.getData() == null) return null;
        var raw = cm.getData().get(LEASE_KEY);
        if (raw == null || raw.isBlank()) return null;
        try {
            return MAPPER.readValue(raw, Lease.class);
        } catch (Exception e) {
            // 损坏数据按活跃租约处理，避免覆盖未知持有者
            return new Lease("corrupt", Long.MAX_VALUE, 0L, "unknown");
        }
    }

    private static boolean isCorruptLeaseData(ConfigMap cm) {
        if (cm == null || cm.getData() == null) {
            return false;
        }
        var raw = cm.getData().get(LEASE_KEY);
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            var parsed = MAPPER.readValue(raw, Lease.class);
            return parsed == null || parsed.token() == null;
        } catch (Exception e) {
            return true;
        }
    }

    private static String serialize(Lease lease) {
        try {
            return MAPPER.writeValueAsString(lease);
        } catch (Exception e) {
            throw new IllegalStateException("序列化发信租约失败", e);
        }
    }

    private static boolean isConflict(Throwable e) {
        Throwable cursor = e;
        while (cursor != null) {
            String type = cursor.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
            if (type.contains("conflict") || type.contains("optimisticlock")
                || type.contains("alreadyexists") || type.contains("versionmismatch")) {
                return true;
            }
            var msg = String.valueOf(cursor.getMessage());
            if (msg.contains("409")) return true;
            cursor = cursor.getCause();
        }
        return false;
    }
}
