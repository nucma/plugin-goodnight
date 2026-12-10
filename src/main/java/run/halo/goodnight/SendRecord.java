package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 发信记录：每次群发按收件人逐条落库，供后台统计「每天发了多少封」与「某人参与了几次」。
 *
 * <p>成功与失败都记录（success 字段区分），便于统计投递成功率。
 * 一条记录 = 某任务在某时间对某邮箱的一次投递尝试。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "SendRecord", plural = "sendrecords", singular = "sendrecord")
public class SendRecord extends AbstractExtension {

    private Spec spec;

    @Data
    public static class Spec {
        @Schema(description = "收件邮箱（小写归一）")
        private String email;
        @Schema(description = "收件人昵称")
        private String nickname;
        @Schema(description = "所属学校全称（新版发信记录写入；旧记录按邮箱回查报名表）")
        private String school;
        @Schema(description = "来源任务名")
        private String taskName;
        @Schema(description = "邮件主题")
        private String subject;
        @Schema(description = "收到的信件标题（多封分发时）")
        private String letterTitle = "";
        @Schema(description = "发送时间（ISO-8601）")
        private String sentAt;
        @Schema(description = "是否投递成功")
        private boolean success;
    }
}
