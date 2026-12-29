package run.halo.goodnight;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/**
 * 晚安计划活动评价实体：独立的评价子系统，与报名（Signup）完全隔离。
 *
 * <p>访客在第五晚「新生」评价页提交后落库，服务端计算综合分数 compositeScore（0–100）
 * 与分项得分，供评价分析后台统计与查看明细。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@GVK(group = "goodnight.plugin.halo.run", version = "v1alpha1",
    kind = "Evaluation", plural = "evaluations", singular = "evaluation")
public class Evaluation extends AbstractExtension {

    private EvaluationSpec spec;

    @Data
    public static class EvaluationSpec {

        @Schema(description = "最舍不得的一封，如 第三晚 · 想念")
        private String night;

        @Schema(description = "被接住的瞬间，最多 3 个")
        private List<String> moments;

        @Schema(description = "五晚温度星级 1–5")
        private Integer rating;

        @Schema(description = "形容这五晚的词，最多 2 个")
        private List<String> words;

        @Schema(description = "文字评价")
        private String comment;

        @Schema(description = "署名（可留空匿名）")
        private String signature;

        @Schema(description = "下一个五晚意愿：一定来 / 看心情 / 先道别")
        private String next;

        @Schema(description = "综合分数 0–100（服务端计算）")
        private Double compositeScore;

        @Schema(description = "分项得分：星级/意愿/瞬间/词/评语")
        private ScoreParts scoreParts;

        @Schema(description = "提交者 IP")
        private String ip;

        @Schema(description = "IP 归属地省份")
        private String province;

        @Schema(description = "IP 归属地城市")
        private String city;

        @Schema(description = "提交时间（ISO-8601，Asia/Shanghai）")
        private String createdAt;

        @Schema(description = "设备标识（用于轻量去重）")
        private String deviceId;

        @Schema(description = "所属评价分组（封存后新评价进入新分组；空视为第 1 组 g1）")
        private String groupId;
    }

    @Data
    public static class ScoreParts {
        private double rating;
        private double next;
        private double moments;
        private double words;
        private double comment;
    }
}
