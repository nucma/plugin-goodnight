package run.halo.goodnight;

import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ExtensionClient;
import run.halo.app.extension.Metadata;

/**
 * 升级保护：备份用户自定义 cron，避免插件升级时 Halo 重新应用扩展 YAML 覆盖回默认值（HALO-045）。
 *
 * <p>后台保存定时设置时写入 {@code plugin-goodnight-cron-backup}；插件启动时若发现
 * GoodnightSchedule 的 cron 被重置成 YAML 默认值而备份里有用户自定义值，则恢复备份。</p>
 */
@Slf4j
@Component
public class GoodnightCronGuard {

    public static final String BACKUP_CONFIG_MAP = "plugin-goodnight-cron-backup";
    public static final String CRON_KEY = "cron";
    public static final String DEFAULT_CRON = "0 0 21 * * *";

    private final ExtensionClient client;

    public GoodnightCronGuard(ExtensionClient client) {
        this.client = client;
    }

    /** 后台保存 cron 时记录备份；改回默认 cron 或 sendAt 模式时清除备份，避免旧备份重启复活（HALO-288）。 */
    public void backup(String cron) {
        var trimmed = safeTrim(cron);
        boolean isDefault = DEFAULT_CRON.equals(trimmed);
        boolean clearBackup = isDefault || trimmed.isEmpty();
        if (!clearBackup && !CronExpression.isValidExpression(trimmed)) {
            return;
        }
        try {
            var cm = fetchOrCreate();
            var data = cm.getData() == null
                ? new java.util.HashMap<String, String>() : new java.util.HashMap<>(cm.getData());
            if (clearBackup) {
                data.remove(CRON_KEY);
            } else {
                data.put(CRON_KEY, trimmed);
            }
            cm.setData(data);
            client.update(cm);
        } catch (Exception e) {
            log.warn("更新用户自定义 cron 备份失败（不影响保存）: {}", e.toString());
        }
    }

    /** 启动/升级后恢复用户 cron；若当前已被修改为非默认值，则同步备份当前值。 */
    public void restoreOnStart() {
        var schedule = client.fetch(GoodnightSchedule.class,
            GoodnightScheduleReconciler.SCHEDULE_NAME).orElse(null);
        if (schedule == null || schedule.getSpec() == null) {
            return;
        }
        var sendAt = safeTrim(schedule.getSpec().getSendAt());
        // HALO-288：sendAt 定时模式不依赖 cron，清掉旧备份防止重启后复活已废弃 cron
        if (!sendAt.isEmpty()) {
            backup("");
            return;
        }
        var current = safeTrim(schedule.getSpec().getCron());
        var backup = readBackup();
        if (!current.isEmpty() && !DEFAULT_CRON.equals(current)
            && CronExpression.isValidExpression(current)) {
            if (!current.equals(backup)) {
                backup(current);
            }
            return;
        }
        if (backup.isEmpty() || backup.equals(current)
            || !CronExpression.isValidExpression(backup)) {
            return;
        }
        schedule.getSpec().setCron(backup);
        try {
            client.update(schedule);
            log.info("插件升级后已恢复用户自定义 cron：{}", backup);
        } catch (Exception e) {
            log.warn("恢复用户自定义 cron 失败: {}", e.toString());
        }
    }

    private String readBackup() {
        try {
            var cm = client.fetch(ConfigMap.class, BACKUP_CONFIG_MAP).orElse(null);
            return cm == null || cm.getData() == null ? "" : safeTrim(cm.getData().get(CRON_KEY));
        } catch (Exception e) {
            return "";
        }
    }

    private ConfigMap fetchOrCreate() {
        var existing = client.fetch(ConfigMap.class, BACKUP_CONFIG_MAP).orElse(null);
        if (existing != null) {
            return existing;
        }
        var cm = new ConfigMap();
        var meta = new Metadata();
        meta.setName(BACKUP_CONFIG_MAP);
        cm.setMetadata(meta);
        cm.setData(Map.of());
        try {
            client.create(cm);
            return cm;
        } catch (RuntimeException e) {
            var created = client.fetch(ConfigMap.class, BACKUP_CONFIG_MAP).orElse(null);
            if (created != null) return created;
            throw e;
        }
    }

    /** 只规范化首尾与连续空白，保留 MON/JAN 等月份/星期名称的大小写（HALO-288）。 */
    static String safeTrim(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ");
    }
}
