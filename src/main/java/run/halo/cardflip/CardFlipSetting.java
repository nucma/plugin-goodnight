package run.halo.cardflip;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import reactor.core.publisher.Mono;
import run.halo.app.plugin.ReactiveSettingFetcher;

/**
 * cardflip 配置读取：从插件 ConfigMap 读取抽卡规则。
 *
 * <p>合并进 PluginGoodnight 后使用独立分组 {@code cardflip_basic} / {@code cardflip_copy}，
 * 避免与晚安计划自身的 {@code basic} 分组冲突；设置本体存于 {@code plugin-goodnight-configmap}。</p>
 *
 * <p>读不到时按默认配置兜底：每天 5 包、默认不允许重复抽到相同卡片。</p>
 */
@org.springframework.stereotype.Component
public class CardFlipSetting {

    /** settings / ConfigMap 里的抽卡规则分组名。 */
    public static final String GROUP = "cardflip_basic";
    /** 前台文案分组名。 */
    public static final String COPY_GROUP = "cardflip_copy";

    private final ReactiveSettingFetcher settingFetcher;

    public CardFlipSetting(ReactiveSettingFetcher settingFetcher) {
        this.settingFetcher = settingFetcher;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BasicConfig {
        /** 每天可抽卡包次数（>0；0 表示不限）。 */
        private int dailyDrawLimit = 5;
        /** 是否允许重复抽到已收录的相同卡片。 */
        private boolean allowDuplicates = false;
        /** 前台是否显示并允许使用「重置存档」按钮（默认允许，兼容原有行为）。 */
        private boolean allowResetArchive = true;
        /** 当天次数用尽后的提示文案。 */
        private String quotaExhaustedMessage = "今日抽卡次数已用完，明天再来吧。";
        /**
         * 抽卡翻信页地址（已停用，保留字段仅为兼容历史 ConfigMap）。
         * <p>抽卡翻信页由主题模板「抽卡翻信」渲染的单页提供，地址固定 {@code /cardflip}；
         * 但本字段不能从 schema 里删掉 —— Halo 把表单值写进 ConfigMap，删字段会让
         * ConfigMap 里的历史字段反序列化失败，后台设置页整片空白（与 plugin-goodnight 同一个坑）。
         */
        private String pageUrl = "";

        public int getDailyDrawLimit() { return dailyDrawLimit; }
        public void setDailyDrawLimit(int v) { this.dailyDrawLimit = v; }
        public boolean isAllowDuplicates() { return allowDuplicates; }
        public void setAllowDuplicates(boolean v) { this.allowDuplicates = v; }
        public boolean isAllowResetArchive() { return allowResetArchive; }
        public void setAllowResetArchive(boolean v) { this.allowResetArchive = v; }
        public String getQuotaExhaustedMessage() { return quotaExhaustedMessage; }
        public void setQuotaExhaustedMessage(String v) { this.quotaExhaustedMessage = v; }
        public String getPageUrl() { return pageUrl; }
        public void setPageUrl(String v) { this.pageUrl = v; }
    }

    /** 前台文案配置（分组 copy）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CopyConfig {
        private String tearHint = "撕开今晚的信";
        private String hintEnter = "撕开这包抽 1 封晚安信，翻开后点开可滚动读全文";
        private String hintZoom = "点击卡片可放大";
        private String btnFlip = "翻开这封信";
        private String btnCollect = "收下卡片";
        private String btnBack = "返回陈列";
        private String bannerKicker = "2027晚安计划";
        private String bannerTitle = "点击卡片翻转";
        private String packTag = "晚安计划";

        public String getTearHint() { return tearHint; }
        public void setTearHint(String v) { this.tearHint = v; }
        public String getHintEnter() { return hintEnter; }
        public void setHintEnter(String v) { this.hintEnter = v; }
        public String getHintZoom() { return hintZoom; }
        public void setHintZoom(String v) { this.hintZoom = v; }
        public String getBtnFlip() { return btnFlip; }
        public void setBtnFlip(String v) { this.btnFlip = v; }
        public String getBtnCollect() { return btnCollect; }
        public void setBtnCollect(String v) { this.btnCollect = v; }
        public String getBtnBack() { return btnBack; }
        public void setBtnBack(String v) { this.btnBack = v; }
        public String getBannerKicker() { return bannerKicker; }
        public void setBannerKicker(String v) { this.bannerKicker = v; }
        public String getBannerTitle() { return bannerTitle; }
        public void setBannerTitle(String v) { this.bannerTitle = v; }
        public String getPackTag() { return packTag; }
        public void setPackTag(String v) { this.packTag = v; }
    }

    private Mono<BasicConfig> config() {
        // 读取失败不按默认配置兜底（fail-closed）：默认额度/文案可能放开抽卡或暴露错误规则
        return settingFetcher.fetch(GROUP, BasicConfig.class)
            .doOnError(error -> org.slf4j.LoggerFactory.getLogger(CardFlipSetting.class)
                .warn("读取 cardflip 设置失败: {}", error.toString()))
            .defaultIfEmpty(defaults())
            .map(cfg -> {
                if (cfg.getDailyDrawLimit() < 0) {
                    cfg.setDailyDrawLimit(5);
                }
                if (cfg.getQuotaExhaustedMessage() == null || cfg.getQuotaExhaustedMessage().isBlank()) {
                    cfg.setQuotaExhaustedMessage("今日抽卡次数已用完，明天再来吧。");
                }
                if (cfg.getPageUrl() == null) {
                    cfg.setPageUrl("");
                }
                return cfg;
            });
    }

    public Mono<BasicConfig> get() {
        return config();
    }

    /** 读取前台文案配置，缺省回退默认值。 */
    public Mono<CopyConfig> copy() {
        return settingFetcher.fetch(COPY_GROUP, CopyConfig.class)
            .doOnError(error -> org.slf4j.LoggerFactory.getLogger(CardFlipSetting.class)
                .warn("读取 cardflip 前台文案失败，按默认处理: {}", error.toString()))
            .defaultIfEmpty(copyDefaults())
            .onErrorReturn(copyDefaults())
            .map(cfg -> {
                if (cfg.getTearHint() == null || cfg.getTearHint().isBlank()) cfg.setTearHint("撕开今晚的信");
                if (cfg.getHintEnter() == null || cfg.getHintEnter().isBlank()) cfg.setHintEnter("撕开这包抽 1 封晚安信，翻开后点开可滚动读全文");
                if (cfg.getHintZoom() == null || cfg.getHintZoom().isBlank()) cfg.setHintZoom("点击卡片可放大");
                if (cfg.getBtnFlip() == null || cfg.getBtnFlip().isBlank()) cfg.setBtnFlip("翻开这封信");
                if (cfg.getBtnCollect() == null || cfg.getBtnCollect().isBlank()) cfg.setBtnCollect("收下卡片");
                if (cfg.getBtnBack() == null || cfg.getBtnBack().isBlank()) cfg.setBtnBack("返回陈列");
                if (cfg.getBannerKicker() == null || cfg.getBannerKicker().isBlank()) cfg.setBannerKicker("2027晚安计划");
                if (cfg.getBannerTitle() == null || cfg.getBannerTitle().isBlank()) cfg.setBannerTitle("点击卡片翻转");
                if (cfg.getPackTag() == null || cfg.getPackTag().isBlank()) cfg.setPackTag("晚安计划");
                return cfg;
            });
    }

    public static BasicConfig defaults() {
        return new BasicConfig();
    }

    public static CopyConfig copyDefaults() {
        return new CopyConfig();
    }
}
