package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 一条独立的「定时晚安信」任务。
 *
 * <p>与旧的单例 {@link GoodnightSchedule} 并存：后者供独立发信台兼容，
 * 本实体供 Halo 后台「定时发信」列表使用，可新增任意多条，每条有自己的
 * 发送时间、主题、正文与 HTML 模式。到点发送一次后自动停用。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "GoodnightLetter", plural = "goodnightletters", singular = "goodnightletter")
public class GoodnightLetter extends AbstractExtension {

    private Spec spec;
    private Status status;

    @Data
    public static class Spec {
        @Schema(description = "任务名称，例如「第一晚 · 告别」")
        private String title = "";

        @Schema(description = "是否启用（到点发送后自动关闭）")
        private boolean enabled = false;

        @Schema(description = "发送时间（yyyy-MM-dd'T'HH:mm，Asia/Shanghai）")
        private String sendAt = "";

        @Schema(description = "邮件主题")
        private String mailSubject = "";

        @Schema(description = "邮件正文")
        private String mailBody = "";

        @Schema(description = "正文按完整 HTML 原样发送，不套插件信封外壳")
        private boolean html = false;

        /** 正文来源：manual=后台手填；upload=上传 HTML/TXT 文件解析。 */
        private String bodySource = "manual";

        /** 上传文件名（仅记录，便于后台核对） */
        private String uploadedFileName = "";

        /** 上传正文后强制走独立 SMTP，失败不回落 Halo 通知中心，避免同一封信发两遍/样式变样。 */
        private boolean dedicatedSender = false;

        /* ---------- 多封分发（一条任务里写多封，每人收一封） ---------- */
        @Schema(description = "分发模式：all=全部收同一封（默认）；multi=本任务多封分发")
        private String distributionMode = "all";

        @Schema(description = "本任务内的多封信（按顺序轮询分配）")
        private java.util.List<Letter> letters = new java.util.ArrayList<>();

        @Schema(description = "定向：邮箱 → 信件序号（从 0 起，邮箱优先于学校）")
        private java.util.Map<String, Integer> assignByEmail = new java.util.LinkedHashMap<>();

        @Schema(description = "定向：学校全称 → 信件序号（从 0 起）")
        private java.util.Map<String, Integer> assignBySchool = new java.util.LinkedHashMap<>();
    }

    /** 任务内的一封信：正文与署名来源，分配时按序号定位。 */
    @Data
    public static class Letter {
        @Schema(description = "信件标题（用户可见，作为邮件主题）")
        private String title = "";
        @Schema(description = "兼容旧配置：邮件主题（现在优先用 title）")
        private String subject = "";
        @Schema(description = "正文（HTML；署名等变量由信件内容自己写）")
        private String body = "";
        @Schema(description = "上传文件名（仅后台识别）")
        private String uploadedFileName = "";
        /** 旧版署名字段，保留仅为兼容历史配置，后台不再展示、发信不再使用。 */
        @Deprecated
        private String sourceNickname = "";
        @Deprecated
        private String sourceProvince = "";
        @Deprecated
        private String sourceCity = "";
        @Schema(description = "是否参与分发")
        private boolean enabled = true;
    }

    @Data
    public static class Status {
        @Schema(description = "是否已发送")
        private boolean sent = false;

        /** 正在发送中：防止并发点击/定时任务与立即发送重复投递同一封信。 */
        private boolean sending = false;

        @Schema(description = "上次执行时间（ISO-8601）")
        private String lastRunAt;

        @Schema(description = "计划执行时间（ISO-8601）")
        private String nextRunAt;

        @Schema(description = "上次发信成功数")
        private Integer lastSentCount;

        @Schema(description = "上次发信失败数")
        private Integer lastFailedCount;

        @Schema(description = "运行状态说明")
        private String message;
    }
}
