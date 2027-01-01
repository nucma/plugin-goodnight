package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 晚安计划报名实体：访客在 /goodnight 页面填写后落库。
 *
 * <p>字段设计与现有主题报名页一致：email/nickname/school/wall/wish。
 * status 用于后台筛选与发信状态跟踪：PENDING=待处理，SENT=已发信，FAILED=发信失败。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "Signup", plural = "signups", singular = "signup")
public class Signup extends AbstractExtension {

    private SignupSpec spec;

    @Data
    public static class SignupSpec {

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "报名邮箱")
        private String email;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "称呼")
        private String nickname;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "所属学校全称")
        private String school;

        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "所属校墙名称")
        private String wall;

        @Schema(description = "想写的晚安内容")
        private String wish;

        @Schema(description = "处理状态：PENDING=待处理，SENT=已发信，FAILED=发信失败")
        private String status;

        @Schema(description = "提交者 IP（限流与追溯）")
        private String ip;

        @Schema(description = "IP 归属地省份（报名时自动定位，如 广东省）")
        private String province;

        @Schema(description = "IP 归属地城市（报名时自动定位，如 深圳市）")
        private String city;

        @Schema(description = "是否同意寄语进入交换卡池：true=同意，false=明确拒绝，null=历史数据按已同意处理（避免卡池恒空）")
        private Boolean exchangeSelected;

        @Schema(description = "设备标识（同一设备去重用）")
        private String deviceId;

        @Schema(description = "最近一次发信时间（ISO-8601）")
        private String sentAt;

        @Schema(description = "最近一次发信失败原因")
        private String failReason;
    }
}
