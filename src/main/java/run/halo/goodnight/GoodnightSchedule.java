package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 定时发信任务配置（单例，固定 name=goodnight-mail-schedule）。
 *
 * <p>由 Reconciler 按 cron 计算下次执行时间，到点批量给所有报名者发晚安信。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "GoodnightSchedule", plural = "goodnightschedules", singular = "goodnightschedule")
public class GoodnightSchedule extends AbstractExtension {

    private Spec spec;
    private Status status;

    @Data
    public static class Spec {
        @Schema(description = "是否启用定时发信")
        private boolean enabled = false;

        @Schema(description = "指定发送时间（yyyy-MM-dd'T'HH:mm，Asia/Shanghai），一次性定点发送；优先于 cron")
        private String sendAt = "";

        @Schema(description = "cron 表达式（Spring 6 位，秒 分 时 日 月 周），sendAt 为空时使用")
        private String cron = "0 0 20 * * *";

        @Schema(description = "邮件主题")
        private String mailSubject = "今晚，也祝你晚安 · 全国高校自媒体联盟";

        @Schema(description = "邮件正文")
        private String mailBody;
    }

    @Data
    public static class Status {
        @Schema(description = "上次执行时间（ISO-8601）")
        private String lastRunAt;

        @Schema(description = "下次执行时间（ISO-8601）")
        private String nextRunAt;

        @Schema(description = "上次发信成功数")
        private Integer lastSentCount;

        @Schema(description = "上次发信失败数")
        private Integer lastFailedCount;

        @Schema(description = "运行状态说明")
        private String message;
    }
}
