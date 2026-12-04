package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 晚安计划退订记录：报名者点邮件页底退订链接并二次确认后落库。
 *
 * <p>发信执行器在群发前会拉取全部退订邮箱并从收件名单中排除，使退订立即生效。
 * 邮箱统一小写归一，与报名/验证码口径一致。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "Unsubscribe", plural = "unsubscribes", singular = "unsubscribe")
public class Unsubscribe extends AbstractExtension {

    private UnsubscribeSpec spec;

    @Data
    public static class UnsubscribeSpec {
        @Schema(description = "退订邮箱（小写归一）")
        private String email;

        @Schema(description = "退订时间（ISO-8601）")
        private String unsubscribedAt;

        @Schema(description = "退订来源：mail=邮件页底链接，manual=后台手动")
        private String source = "mail";
    }
}
