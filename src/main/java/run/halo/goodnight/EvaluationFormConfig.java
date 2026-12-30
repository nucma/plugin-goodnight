package run.halo.goodnight;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.Data;

/**
 * 活动评价表单的可编辑配置（文案 + 选项标签）。
 *
 * <p>保存在插件 ConfigMap 的 evaluationForm 键中，由「晚安 → 活动评价 → 表单配置」维护；
 * 公开表单与服务端校验/计分都读取同一份配置，后台改完立即生效，无需重新打包。</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class EvaluationFormConfig {

    public static final String CONFIG_KEY = "evaluationForm";

    private Map<String, String> texts = new LinkedHashMap<>();
    private List<NightOption> nights = new ArrayList<>();
    private List<String> moments = new ArrayList<>();
    private List<String> words = new ArrayList<>();
    private List<String> starLabels = new ArrayList<>();
    private List<NextOption> nextOptions = new ArrayList<>();
    private int maxMoments = 3;
    private int maxWords = 2;
    private int commentMaxLength = 240;
    /** 填写次数限制：开关、按设备（device）或按 IP（ip）、最多可填写次数。 */
    private boolean limitEnabled = true;
    private String limitScope = "device";
    private int limitMax = 1;

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NightOption {
        private String name = "";
        private String shortName = "";
        private String line1 = "";
        private String line2 = "";
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NextOption {
        private String label = "";
        private String subtitle = "";
        private double score = 0;
    }

    /** 文案字段的中文说明，供后台表单渲染。 */
    public static final Map<String, String> TEXT_LABELS = Map.ofEntries(
        Map.entry("kicker", "首屏顶部小字"),
        Map.entry("heroLine1", "首屏主标题第一行"),
        Map.entry("heroLine2", "首屏主标题第二行"),
        Map.entry("heroLine3", "首屏主标题第三行"),
        Map.entry("heroEn", "首屏英文短句"),
        Map.entry("heroLead", "首屏引导语（可换行）"),
        Map.entry("cardTag", "评价卡顶部英文标签"),
        Map.entry("cardTitle", "评价卡主标题"),
        Map.entry("cardSub", "评价卡副标题"),
        Map.entry("progressDone", "进度后缀"),
        Map.entry("q1Title", "01 题目"),
        Map.entry("q1Hint", "01 说明"),
        Map.entry("q2Title", "02 题目"),
        Map.entry("q2Hint", "02 说明"),
        Map.entry("q3Title", "03 题目"),
        Map.entry("q3Hint", "03 说明"),
        Map.entry("q3WordsLabel", "03 温度词小标题"),
        Map.entry("q4Title", "评语题目（题号 05，排最后）"),
        Map.entry("q4Hint", "评语说明（题号 05，选填）"),
        Map.entry("q4CommentLabel", "评语输入框标签"),
        Map.entry("q4CommentPlaceholder", "评语占位提示"),
        Map.entry("q4SignatureLabel", "署名标签"),
        Map.entry("q4SignaturePlaceholder", "署名占位提示"),
        Map.entry("q5Title", "意愿题目（题号 04）"),
        Map.entry("submitLabel", "提交按钮文字"),
        Map.entry("resetLabel", "重填按钮文字"),
        Map.entry("signoffHand", "页尾手写句"),
        Map.entry("signoffEn", "页尾英文"),
        Map.entry("thanksBadge", "提交成功页顶部标签"),
        Map.entry("thanksTitle", "提交成功页祝福标题"),
        Map.entry("thanksLine", "提交成功页祝福正文"),
        Map.entry("thanksFoot", "提交成功页页脚（提示已收讫）"),
        Map.entry("receiptThanks", "回执感谢语（接口返回）"),
        Map.entry("receiptDemoNote", "本地演示提示"),
        Map.entry("formIncomplete", "未填完提示"),
        Map.entry("tempPending", "未点星提示"),
        Map.entry("maxMomentsHint", "超出瞬间上限提示")
    );

    private static final Map<String, String> DEFAULT_TEXTS = Map.ofEntries(
        Map.entry("kicker", "全国高校自媒体联盟  ✦  跨年特别企划 2027"),
        Map.entry("heroLine1", "此刻"),
        Map.entry("heroLine2", "想要"),
        Map.entry("heroLine3", "听你说"),
        Map.entry("heroEn", "It's a warm day in winter."),
        Map.entry("heroLead", "从告别，到陪伴、想念、勇气，今晚走到「万家」。把这五夜留在心里的温度，写进这封回信。"),
        Map.entry("cardTag", "Good Night, Every Night"),
        Map.entry("cardTitle", "晚安计划活动评价"),
        Map.entry("cardSub", "五个夜晚的回信，匿名也可以"),
        Map.entry("progressDone", "已完成"),
        Map.entry("q1Title", "哪一封最让你舍不得合上？"),
        Map.entry("q1Hint", "只选一封，把最贴近你心的那一夜留下"),
        Map.entry("q2Title", "这五封信，曾在哪些瞬间接住你？"),
        Map.entry("q2Hint", "可多选，最多留住 3 枚片刻"),
        Map.entry("q3Title", "如果给这五晚一点温度，会是……"),
        Map.entry("q3Hint", "点亮灯火，再挑一两个形容它的词"),
        Map.entry("q3WordsLabel", "用一个词形容它"),
        Map.entry("q4Title", "写一句，留给晚安计划"),
        Map.entry("q4Hint", "夸奖、建议、想说的话，都欢迎；选填，可以不写"),
        Map.entry("q4CommentLabel", "你的评价"),
        Map.entry("q4CommentPlaceholder", "比如：第一晚让我和过去和解了，谢谢你们陪我走过这五夜……"),
        Map.entry("q4SignatureLabel", "署名"),
        Map.entry("q4SignaturePlaceholder", "名字或笔名即可，可留空匿名"),
        Map.entry("q5Title", "如果还有下一个五晚，你会……"),
        Map.entry("submitLabel", "✦ 封存回信"),
        Map.entry("resetLabel", "重填"),
        Map.entry("signoffHand", "愿今晚的你，与明天温柔相逢"),
        Map.entry("signoffEn", "GOODNIGHT PROJECT · 05 / 05"),
        Map.entry("thanksBadge", "回执 · 已封存"),
        Map.entry("thanksTitle", "祝你 2027 年，事事顺遂"),
        Map.entry("thanksLine", "谢谢你把五夜的温度写给我们，愿新的一年，心里有光，夜里好眠。"),
        Map.entry("thanksFoot", "已收讫 · 无需再次填写 · 晚安"),
        Map.entry("receiptTag", "GOODNIGHT RECEIPT · NO.05"),
        Map.entry("receiptTitle", "收讫 · 新生"),
        Map.entry("receiptThanks", "评价已收讫，谢谢你把五夜的温度写给我们"),
        Map.entry("receiptDemoNote", "本地演示 · 不自动上传"),
        Map.entry("formIncomplete", "还有未完成的题目，补齐后再封存吧"),
        Map.entry("tempPending", "待选"),
        Map.entry("maxMomentsHint", "最多选 3 个，先取消一个吧")
    );

    private static NightOption night(String name, String shortName, String line1, String line2) {
        var o = new NightOption();
        o.setName(name);
        o.setShortName(shortName);
        o.setLine1(line1);
        o.setLine2(line2);
        return o;
    }

    private static NextOption next(String label, String subtitle, double score) {
        var o = new NextOption();
        o.setLabel(label);
        o.setSubtitle(subtitle);
        o.setScore(score);
        return o;
    }

    /** 默认配置与当前表单 1:1 对应。 */
    public static EvaluationFormConfig defaults() {
        var cfg = new EvaluationFormConfig();
        cfg.setTexts(new LinkedHashMap<>(DEFAULT_TEXTS));
        cfg.setNights(new ArrayList<>(List.of(
            night("第一晚 · 告别", "告别", "是苦是乐", "都要过去了"),
            night("第二晚 · 陪伴", "陪伴", "夜色渐深", "把疲惫放下"),
            night("第三晚 · 想念", "想念", "明明去年才毕业", "却想了好久好久"),
            night("第四晚 · 勇气", "勇气", "黑夜为何如此寒冷", "因为黎明就要来到"),
            night("第五晚 · 万家", "万家", "万家灯火", "一起点亮！")
        )));
        cfg.setMoments(new ArrayList<>(List.of(
            "睡前忽然安静下来", "想把它抄给朋友", "眼眶热了一下", "想起某个具体的人",
            "第二天更有劲一点", "舍不得删掉那封信", "想对写信的人说谢谢", "只是觉得今晚不孤单"
        )));
        cfg.setWords(new ArrayList<>(List.of(
            "被接住", "慢下来了", "有点想哭", "想分享给谁", "刚刚好", "舍不得结束", "明年还来"
        )));
        cfg.setStarLabels(new ArrayList<>(List.of("", "微光", "温和", "刚刚好", "暖烘烘", "滚烫")));
        cfg.setNextOptions(new ArrayList<>(List.of(
            next("一定来", "还想再收五封信", 20),
            next("看心情", "偶尔来坐坐也不错", 10),
            next("先道别", "这一程已经很好了", 0)
        )));
        cfg.setMaxMoments(3);
        cfg.setMaxWords(2);
        cfg.setCommentMaxLength(240);
        cfg.setLimitEnabled(true);
        cfg.setLimitScope("device");
        cfg.setLimitMax(1);
        return cfg;
    }

    /** 清理、补全并限制规模，防止后台误填把表单写坏。 */
    public EvaluationFormConfig normalize() {
        var out = new EvaluationFormConfig();
        var safeTexts = new LinkedHashMap<String, String>();
        DEFAULT_TEXTS.forEach((key, def) -> {
            var v = texts == null ? null : texts.get(key);
            safeTexts.put(key, limit(clean(v), def, 300));
        });
        safeTexts.put("q2Hint", "可多选，最多留住 " + getSafeMaxMoments() + " 枚片刻");
        safeTexts.put("maxMomentsHint", "最多选 " + getSafeMaxMoments() + " 个，先取消一个吧");
        out.setTexts(safeTexts);

        out.setMaxMoments(getSafeMaxMoments());
        out.setMaxWords(getSafeMaxWords());
        out.setCommentMaxLength(Math.max(20, Math.min(1000, commentMaxLength <= 0 ? 240 : commentMaxLength)));
        out.setLimitEnabled(limitEnabled);
        out.setLimitScope("ip".equalsIgnoreCase(clean(limitScope)) ? "ip" : "device");
        out.setLimitMax(Math.max(0, Math.min(50, limitMax)));

        var nightsOut = new ArrayList<NightOption>();
        if (nights != null) {
            for (var n : nights) {
                if (n == null) continue;
                var name = limit(clean(n.getName()), "", 40);
                if (name.isEmpty()) continue;
                var o = new NightOption();
                o.setName(name);
                var shortName = clean(n.getShortName());
                o.setShortName(shortName.isEmpty() ? name.replaceFirst("^第[一二三四五六七八九十\\d]+晚\\s*[·•]\\s*", "") : limit(shortName, "", 20));
                o.setLine1(limit(clean(n.getLine1()), "", 30));
                o.setLine2(limit(clean(n.getLine2()), "", 30));
                nightsOut.add(o);
                if (nightsOut.size() >= 12) break;
            }
        }
        if (nightsOut.isEmpty()) nightsOut.addAll(defaults().getNights());
        out.setNights(nightsOut);

        out.setMoments(cleanList(moments, 30, 40, defaults().getMoments()));
        out.setWords(cleanList(words, 20, 20, defaults().getWords()));
        var labels = new ArrayList<String>();
        labels.add("");
        for (var s : cleanList(starLabels, 6, 10, defaults().getStarLabels())) {
            if (!s.isEmpty() && labels.size() < 6) labels.add(s);
        }
        while (labels.size() < 6) labels.add("");
        out.setStarLabels(labels);

        var nextOut = new ArrayList<NextOption>();
        if (nextOptions != null) {
            for (var n : nextOptions) {
                if (n == null) continue;
                var label = limit(clean(n.getLabel()), "", 20);
                if (label.isEmpty()) continue;
                var o = new NextOption();
                o.setLabel(label);
                o.setSubtitle(limit(clean(n.getSubtitle()), "", 40));
                o.setScore(Math.max(0, Math.min(20, n.getScore())));
                nextOut.add(o);
                if (nextOut.size() >= 6) break;
            }
        }
        if (nextOut.isEmpty()) nextOut.addAll(defaults().getNextOptions());
        out.setNextOptions(nextOut);
        return out;
    }

    public Set<String> nightNames() {
        var set = new LinkedHashMap<String, Boolean>();
        for (var n : nights) set.put(n.getName(), true);
        return set.keySet();
    }

    public NextOption nextOption(String label) {
        if (nextOptions == null) return null;
        for (var n : nextOptions) {
            if (n.getLabel().equals(label)) return n;
        }
        return null;
    }

    public String text(String key) {
        var v = texts == null ? null : texts.get(key);
        return v == null ? DEFAULT_TEXTS.getOrDefault(key, "") : v;
    }

    /** 填写次数限制是否按 IP（否则按设备，设备标识为空时回落 IP）。 */
    public boolean limitIsIp() {
        return "ip".equalsIgnoreCase(limitScope);
    }

    private int getSafeMaxMoments() {
        return Math.max(1, Math.min(5, maxMoments <= 0 ? 3 : maxMoments));
    }

    private int getSafeMaxWords() {
        return Math.max(1, Math.min(5, maxWords <= 0 ? 2 : maxWords));
    }

    private static List<String> cleanList(List<String> raw, int maxSize, int maxLen, List<String> def) {
        var out = new ArrayList<String>();
        Set<String> seen = new java.util.HashSet<>();
        if (raw != null) {
            for (var s : raw) {
                var v = limit(clean(s), "", maxLen);
                if (!v.isEmpty() && seen.add(v)) {
                    out.add(v);
                    if (out.size() >= maxSize) break;
                }
            }
        }
        return out.isEmpty() ? new ArrayList<>(def) : out;
    }

    private static String clean(String s) {
        return s == null ? "" : s.replaceAll("[\\p{Cntrl}]", "").trim();
    }

    private static String limit(String s, String def, int max) {
        if (s == null || s.isEmpty()) return def;
        return s.length() > max ? s.substring(0, max) : s;
    }

    /** 后台编辑用的可读文本序列化辅助：一行一项，字段用 | 分隔。 */
    public static String nightsToText(List<NightOption> rows) {
        var sb = new StringBuilder();
        for (var n : rows) {
            sb.append(n.getName()).append("|").append(n.getShortName()).append("|")
                .append(n.getLine1()).append("|").append(n.getLine2()).append("\n");
        }
        return sb.toString().trim();
    }

    public static String nextToText(List<NextOption> rows) {
        var sb = new StringBuilder();
        for (var n : rows) {
            sb.append(n.getLabel()).append("|").append(n.getSubtitle()).append("|").append(n.getScore()).append("\n");
        }
        return sb.toString().trim();
    }

    public static List<NightOption> nightsFromText(String text) {
        var out = new ArrayList<NightOption>();
        for (var line : (text == null ? "" : text).split("\\r?\\n")) {
            var p = line.split("\\|", -1);
            if (p.length == 0 || p[0].trim().isEmpty()) continue;
            out.add(night(p[0], p.length > 1 ? p[1] : "", p.length > 2 ? p[2] : "", p.length > 3 ? p[3] : ""));
        }
        return out;
    }

    public static List<NextOption> nextFromText(String text) {
        var out = new ArrayList<NextOption>();
        for (var line : (text == null ? "" : text).split("\\r?\\n")) {
            var p = line.split("\\|", -1);
            if (p.length == 0 || p[0].trim().isEmpty()) continue;
            double score = 0;
            if (p.length > 2) {
                try { score = Double.parseDouble(p[2].trim()); } catch (NumberFormatException ignored) {}
            }
            out.add(next(p[0], p.length > 1 ? p[1] : "", score));
        }
        return out;
    }

    public static List<String> linesFromText(String text) {
        var out = new ArrayList<String>();
        for (var line : (text == null ? "" : text).split("\\r?\\n")) {
            if (!line.trim().isEmpty()) out.add(line.trim());
        }
        return out;
    }

    public static String linesToText(List<String> rows) {
        return rows == null ? "" : String.join("\n", rows);
    }

    public static String textTemplatesJson() {
        var sb = new StringBuilder("{");
        TEXT_LABELS.keySet().stream().sorted().forEach(key -> {
            if (sb.length() > 1) sb.append(",");
            sb.append("\"").append(key).append("\":\"").append(escape(DEFAULT_TEXTS.get(key))).append("\"");
        });
        return sb.append("}").toString();
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "");
    }
}
