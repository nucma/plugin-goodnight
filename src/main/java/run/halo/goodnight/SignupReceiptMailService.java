package run.halo.goodnight;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * 报名成功回执邮件：正文复刻报名成功网页弹出的小票。
 *
 * <p>非关键通知（报名已落库，邮件仅作凭证与回顾），因此只走两层：插件独立 SMTP →
 * Halo 系统邮箱配置原样发 HTML。两者都不可用时记日志跳过，不惊动通知中心，
 * 也不允许发信失败回滚报名。按本站规则只发 HTML 单一版本，不附 text/plain。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SignupReceiptMailService {

    private static final ZoneId ZONE_SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter STAMP_FMT =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final DateTimeFormatter CODE_FMT =
        DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日 HH:mm");
    private static final String CIPHER = "QWERTYUIOP"; // 0→Q 1→W … 9→P，与前端防伪码同一口径
    private static final String SUBJECT = "晚安计划 · 报名成功回执";

    private final SmtpMailService smtpMailService;
    private final HaloMailService haloMailService;

    /** 发回执；任何发信失败都吞掉（报名不应因通知失败而回滚）。 */
    public Mono<Void> send(Signup signup) {
        if (signup == null || signup.getSpec() == null) {
            return Mono.empty();
        }
        var spec = signup.getSpec();
        String html;
        try {
            html = render(spec.getNickname(), spec.getEmail(), spec.getSchool(), spec.getWall(), spec.getWish());
        } catch (Exception error) {
            // 渲染失败同样不能影响报名结果
            log.warn("报名回执邮件渲染失败（不影响报名）: {}", error.toString());
            return Mono.empty();
        }
        return sendRaw(spec.getEmail(), spec.getSchool(), SUBJECT, html)
            .doOnNext(sent -> {
                if (!Boolean.TRUE.equals(sent)) {
                    log.warn("报名回执邮件未发出（独立 SMTP 与 Halo 系统邮箱均失败或不可用）: {}",
                        spec.getEmail());
                }
            })
            .onErrorResume(error -> {
                log.warn("报名回执邮件派发失败（不影响报名）: {}", error.toString());
                return Mono.just(false);
            })
            .then();
    }

    /**
     * 两层发信链路：独立 SMTP（按学校选账号）→ Halo 系统邮箱原样发 HTML。
     * 返回是否发出；两层都不可用时返回 false。后台单独发信据此给操作者明确反馈。
     */
    public Mono<Boolean> sendRaw(String email, String school, String subject, String html) {
        if (email == null || email.isBlank()) {
            return Mono.just(false);
        }
        return smtpMailService.sendOne(email, subject, html, school)
            .flatMap(smtpOutcome -> {
                if (smtpOutcome.delivered()) {
                    return Mono.just(true);
                }
                // 结果未知不换 Halo 通道重发，避免回执收到两份
                if (!smtpOutcome.fallbackAllowed()) {
                    return Mono.just(false);
                }
                return haloMailService.send(email, subject, html)
                    .map(MailOutcome::delivered);
            })
            .onErrorReturn(false);
    }

    /** 防伪码：创建时间戳逐位替换成字母，14 位，与前端小票同一算法。 */
    private static String ticketCode(Instant ts) {
        var digits = STAMP_FMT.format(LocalDateTime.ofInstant(ts, ZONE_SHANGHAI));
        var out = new StringBuilder(digits.length());
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            out.append(c >= '0' && c <= '9' ? CIPHER.charAt(c - '0') : c);
        }
        return out.toString();
    }

    static String render(String nickname, String email, String school, String wall, String wish) {
        var created = Instant.now();
        var code = ticketCode(created);
        var when = CODE_FMT.format(LocalDateTime.of(2026, 12, 27, 20, 0));
        String wallLabel = (wall == null || wall.isBlank()) ? (school == null ? "—" : school) : wall;
        String wishLabel = (wish == null || wish.isBlank()) ? "没有写下寄语" : html(wish);
        String nickLabel = (nickname == null || nickname.isBlank()) ? "未填写" : html(nickname);

        // 视觉沿用站点邮件语言（深紫 #1A1230 / 金 #A97B3D），表格布局 inline CSS；
        // 小票用暖白底 + 齿孔边，复刻网页小票的「纸」质感，不用外部图片/CDN。
        return """
            <!DOCTYPE html><html lang="zh-CN"><head><meta charset="UTF-8">
            <meta name="viewport" content="width=device-width,initial-scale=1"><title>报名成功</title></head>
            <body style="margin:0;padding:0;background:#F4F1F8;">
            <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="background:#F4F1F8;padding:28px 12px;">
            <tr><td align="center">
              <table role="presentation" width="600" cellpadding="0" cellspacing="0" border="0" style="width:100%%;max-width:600px;background:#FFFFFF;border-radius:16px;overflow:hidden;">
                <tr><td style="background:#1A1230;padding:28px 32px 24px;">
                  <div style="font-family:Helvetica,Arial,sans-serif;font-size:10px;letter-spacing:4px;color:#A97B3D;line-height:14px;">NUCMA · GOOD NIGHT PLAN</div>
                  <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:24px;font-weight:700;color:#FFFFFF;line-height:34px;padding-top:8px;">报名成功</div>
                  <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:12px;color:#B7A9CE;line-height:18px;padding-top:4px;">跨年特别企划 · 2027 · 五个夜晚，五封信</div>
                </td></tr>
                <tr><td style="padding:24px 32px 8px;">
                  <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:14px;line-height:22px;color:#4A4358;">你的晚安计划报名已确认。下面这张回执，和报名成功后网页弹出的是同一张小票。</div>
                </td></tr>
                <tr><td style="padding:16px 32px 24px;">
                  <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="background:#FFFDF8;border:1px solid #E8E0EE;border-radius:12px;">
                    <tr><td style="padding:18px 20px 12px;border-bottom:1px dashed #D8CFE0;">
                      <div style="font-family:Helvetica,Arial,sans-serif;font-size:13px;letter-spacing:2px;color:#1A1230;font-weight:700;">NUCMA</div>
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:11px;color:#8E7FA0;padding-top:2px;">防伪码 %s</div>
                    </td></tr>
                    <tr><td style="padding:12px 20px;">
                      <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:13px;line-height:24px;color:#4A4358;">
                        <tr><td style="width:76px;color:#8E7FA0;">收件人</td><td>%s</td></tr>
                        <tr><td style="color:#8E7FA0;">收件邮箱</td><td>%s</td></tr>
                        <tr><td style="color:#8E7FA0;">所属校墙</td><td>%s</td></tr>
                      </table>
                    </td></tr>
                    <tr><td style="padding:12px 20px;border-top:1px dashed #D8CFE0;">
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:11px;color:#8E7FA0;line-height:18px;">寄出内容</div>
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:13px;line-height:22px;color:#2B2433;padding-top:6px;white-space:pre-wrap;">%s</div>
                    </td></tr>
                    <tr><td style="padding:12px 20px;border-top:1px dashed #D8CFE0;">
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:11px;color:#8E7FA0;line-height:18px;">首封寄出</div>
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:14px;font-weight:700;color:#1A1230;line-height:22px;padding-top:4px;">%s</div>
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:11px;color:#8E7FA0;line-height:18px;">12 月 27 – 31 日 · 每晚 20:00 · 共 5 封</div>
                    </td></tr>
                    <tr><td style="padding:16px 20px;border-top:1px dashed #D8CFE0;text-align:center;">
                      <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:13px;color:#A97B3D;line-height:20px;">晚安，好梦。</div>
                    </td></tr>
                  </table>
                </td></tr>
                <tr><td style="padding:20px 32px 26px;border-top:1px solid #EFEBF5;">
                  <div style="font-family:'PingFang SC','Microsoft YaHei',sans-serif;font-size:11px;color:#A69CB6;line-height:17px;">这封邮件由晚安计划自动发出 · 全国高校自媒体联盟</div>
                </td></tr>
              </table>
            </td></tr>
            </table>
            </body></html>
            """.formatted(code, nickLabel, html(email), html(wallLabel), wishLabel, when);
    }

    private static String html(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
