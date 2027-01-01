package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 候补通知登记：报名名额满时，访客留下邮箱，下一轮开放时由运营手动通知。
 *
 * <p>与 {@link Signup} 完全独立，不占报名名额、不进报名统计、不参与发信任务。
 * 只保存归一化邮箱与登记时间；来源固定为 quota-full。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "GoodnightWaitlist", plural = "goodnightwaitlists", singular = "goodnightwaitlist")
public class GoodnightWaitlist extends AbstractExtension {

    private Spec spec;

    @Data
    public static class Spec {
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "归一化后的邮箱")
        private String email;

        @Schema(description = "登记时间（yyyy-MM-dd HH:mm:ss，Asia/Shanghai）")
        private String createdAt;

        @Schema(description = "来源：quota-full=报名名额已满")
        private String source = "quota-full";

        @Schema(description = "邮箱所有权确认：true=已点击确认链接，false=待确认，null=升级前存量按已确认处理")
        private Boolean verified;

        @Schema(description = "一次性确认令牌的 SHA-256 摘要（不存明文；确认成功后清空）")
        private String confirmToken;

        @Schema(description = "确认链接过期时间（ISO-8601）")
        private String confirmExpiresAt;

        @Schema(description = "最近一次确认信发送时间（毫秒时间戳，用于重发限流）")
        private String confirmSentAt;
    }
}
