package run.halo.goodnight;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Data;
import reactor.core.publisher.Mono;

/**
 * 晚安计划配置读取：经 {@link GoodnightSettingStore} 从插件 ConfigMap（settings.yaml 的 group）
 * 与 Halo Secret 合并读取全部设置。
 *
 * <p>configMap 分组名与 settings.yaml 的 group 一致；值必须是 JSON。新装插件没保存过设置时用
 * 默认配置（报名开放、白名单为空、名额不限、设备去重关闭）。读取失败不再按默认配置放行，
 * 而是返回 {@code configUnavailable=true}，由报名/发信入口 fail-closed 拒绝。</p>
 */
@org.springframework.stereotype.Component
@lombok.RequiredArgsConstructor
public class GoodnightSetting {

    /** settings.yaml 里的分组名。 */
    public static final String GROUP = "basic";

    private final GoodnightSettingStore settingStore;

    // Halo 原生设置页与自定义后台共用同一份 ConfigMap；历史字段（如 settingsLocation）
    // 会让整份配置反序列化失败，连带丢掉 SMTP 配置。对未知字段保持宽松。
    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class BasicConfig {
        /** 报名是否开放。 */
        private boolean signupOpen = true;
        /** 报名开始时间（Asia/Shanghai，yyyy-MM-dd'T'HH:mm）；留空表示不限制。 */
        private String signupStartAt = "";
        /** 报名结束时间（Asia/Shanghai，yyyy-MM-dd'T'HH:mm）；留空表示不限制。 */
        private String signupEndAt = "";
        /** 参与的学校全称白名单（校墙对应学校）；留空表示不限制。 */
        private List<String> allowedSchools = List.of();
        /** 未参与时的提示文案。 */
        private String notAllowedMessage = "您在的学校未参与，请联系您学校的校墙加入！";
        /** 站点邮箱（回执用）。 */
        private String contactEmail = "hi@nucma.cn";
        /** 名额模式："total"=只按总名额；"perSchool"=按各校名额（此时总名额上限失效）。 */
        private String quotaMode = "total";
        /** 总名额上限；quotaMode=total 时生效，<=0 表示不限。 */
        private int totalQuota = 0;
        /** 每个学校（校墙）的默认名额上限；quotaMode=perSchool 时生效，<=0 表示不限。 */
        private int perSchoolQuota = 0;
        /** 单个学校名额覆盖（学校全称 → 名额）；<=0 表示该校不限。缺省回落到 perSchoolQuota。 */
        private Map<String, Integer> schoolQuotas = new java.util.LinkedHashMap<>();
        /** 总名额已满提示文案（quotaMode=total）。 */
        private String quotaFullMessage = "本次晚安计划报名名额已满，感谢你的热情支持！";
        /** 单校名额已满提示文案（quotaMode=perSchool），可引导联系校墙/申请加名额。 */
        private String schoolQuotaFullMessage = "你所在学校的报名名额已满。若你的学校尚未参与，请联系你学校的校墙加入后报名；如需增加名额，也可联系校墙申请。";
        /** 发信台授权码（独立网页进入发信台用），留空表示未设置。 */
        private String consoleCode = "";
        /** 是否禁止同一设备二次报名。 */
        private boolean deviceDedupe = false;
        /** 检测到重复设备时的提示文案。 */
        private String deviceDuplicateMessage = "该设备已报名，请勿重复提交！";

        /** 晚安页参与成员跑马灯跑完一圈的秒数（8–120，缺省 24）。 */
        private int marqueeDuration = 24;

        /** 前台可编辑文案（key → 文案），缺省项由 GoodnightTexts 补齐。 */
        private Map<String, String> texts = new java.util.LinkedHashMap<>();

        /* ---------- 独立 SMTP 发信（不依赖 Halo 邮件插件） ---------- */
        /** 是否使用独立 SMTP 账号发信；false 时回退 Halo 通知中心。 */
        private boolean smtpEnabled = false;
        /** 显式授权的内网 SMTP 主机白名单（逗号分隔，精确主机名或 *.suffix）；命中时仍固定已校验 IP。 */
        private String allowedSmtpHosts = "";
        /** 发信邮箱账号列表（多个校墙各自 QQ 邮箱）。 */
        private List<MailAccount> mailAccounts = new ArrayList<>();
        /** 未指定账号校墙时使用的默认发信账号 id；留空用第一个启用账号。 */
        private String defaultMailAccountId = "";

        /* ---------- 邮件内容 ---------- */
        /** 五晚信件随机打乱：同一人每晚一封、五晚不重复，且不会把本人报名寄语当作信件内容。 */
        private boolean shuffleLetters = false;
        /** 群发邮件主题。 */
        private String mailSubject = "今晚，也祝你晚安 · 全国高校自媒体联盟";
        /** 群发邮件正文（支持 HTML）。 */
        private String mailBody = "";

        /* ---------- 退订（邮件页底链接 + 确认页 + 二次提醒） ---------- */
        /** 退订令牌签名密钥；留空自动生成随机密钥存 Halo Secret。改密钥会使旧邮件里的退订链接失效。 */
        private String unsubscribeSecret = "";
        /** 站点根地址（拼退订链接用），如 https://nucma.cn；留空用 Halo 站点地址。 */
        private String siteBaseUrl = "";
        /** 邮件页底退订入口文案（按钮文字）。 */
        private String unsubscribeMailText = "点此退订";
        /** 退订按钮上方的提示文案。 */
        private String unsubscribeHint = "不想再收到晚安来信？";
        /** 退订确认页标题。 */
        private String unsubscribePageTitle = "确认退订晚安计划";
        /** 退订确认页说明（支持 HTML），{email} 占位符替换为收件邮箱。 */
        private String unsubscribePageBody = "<p>你正在退订 <b>{email}</b> 的晚安计划邮件。</p><p>退订后将不再收到任何晚安来信，且无法自行恢复，需要重新报名。</p>";
        /** 退订确认页「确认退订」按钮文案。 */
        private String unsubscribeConfirmButton = "确认退订";
        /** 退订确认页「先不退订」按钮文案。 */
        private String unsubscribeCancelButton = "先不退订";
        /** 二次提醒标题。 */
        private String unsubscribeWarnTitle = "再确认一次";
        /** 二次提醒正文（支持 HTML）。 */
        private String unsubscribeWarnBody = "<p>退订后，你将不会再收到晚安计划的任何邮件。</p><p>如果这是误操作，请点「先不退订」。</p>";
        /** 二次提醒后最终确认按钮文案。 */
        private String unsubscribeFinalButton = "我确定，退订";
        /** 退订完成页标题。 */
        private String unsubscribeDoneTitle = "已退订";
        /** 退订完成页正文（支持 HTML）。 */
        private String unsubscribeDoneBody = "<p>该邮箱已从晚安计划发信名单中移除。</p><p>愿你今晚依然好眠。</p>";

        /** 运行期标记：配置或密钥读取失败（不参与序列化，写回 ConfigMap 时不落盘）。 */
        @JsonIgnore
        private boolean configUnavailable = false;
    }

    /** 单个发信邮箱账号（对应一个校墙的 QQ 邮箱）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @Data
    public static class MailAccount {
        /** 账号唯一 id。 */
        private String id = "";
        /** 备注名，如「重庆大学校墙」。 */
        private String label = "";
        /** SMTP 服务器，如 smtp.qq.com。 */
        private String host = "smtp.qq.com";
        /** SMTP 端口，QQ 邮箱 465。 */
        private int port = 465;
        /** 是否启用 SSL（465 用 SSL，587 用 STARTTLS）。 */
        private boolean ssl = true;
        /** 邮箱账号（也是发件人地址）。 */
        private String username = "";
        /** 授权码 / 密码。 */
        private String password = "";
        /** 发件人显示名。 */
        private String fromName = "全国高校自媒体联盟";
        /** 该账号服务的学校全称（白名单里的 school 值）；留空表示通用账号。 */
        private List<String> schools = new ArrayList<>();
        /** 是否启用该账号。 */
        private boolean enabled = true;
        /** 是否作为备用发信通道（独立 SMTP 未配置/确认未投递时使用插件自身凭据，禁止直读 Halo 系统 Secret）。 */
        private boolean fallback = false;
    }

    private Mono<BasicConfig> config() {
        return settingStore.get()
            .defaultIfEmpty(defaults())
            .map(GoodnightSetting::normalize);
    }

    public Mono<BasicConfig> get() {
        return config();
    }

    /**
     * 缺省字段兜底，避免旧配置缺 key 导致 NPE。
     * 读取（config）与写入（SettingStore）两条路径共用这一份，防止加字段时漏补一处。
     */
    public static BasicConfig normalize(BasicConfig cfg) {
        if (cfg == null) {
            cfg = new BasicConfig();
        }
        if (cfg.getTexts() == null) {
            cfg.setTexts(new java.util.LinkedHashMap<>());
        }
        if (cfg.getMailAccounts() == null) {
            cfg.setMailAccounts(new ArrayList<>());
        }
        if (cfg.getAllowedSchools() == null) {
            cfg.setAllowedSchools(List.of());
        }
        if (cfg.getSchoolQuotas() == null) {
            cfg.setSchoolQuotas(new java.util.LinkedHashMap<>());
        }
        if (cfg.getQuotaMode() == null || cfg.getQuotaMode().isBlank()) {
            cfg.setQuotaMode("total");
        }
        if (cfg.getConsoleCode() == null) {
            cfg.setConsoleCode("");
        }
        if (cfg.getSignupStartAt() == null) {
            cfg.setSignupStartAt("");
        }
        if (cfg.getSignupEndAt() == null) {
            cfg.setSignupEndAt("");
        }
        if (cfg.getUnsubscribeSecret() == null) {
            cfg.setUnsubscribeSecret("");
        }
        if (cfg.getSiteBaseUrl() == null) {
            cfg.setSiteBaseUrl("");
        }
        if (cfg.getAllowedSmtpHosts() == null) {
            cfg.setAllowedSmtpHosts("");
        }
        return cfg;
    }

    public static BasicConfig defaults() {
        var cfg = new BasicConfig();
        cfg.setTexts(GoodnightTexts.defaults());
        return cfg;
    }
}
