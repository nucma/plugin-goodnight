package run.halo.goodnight;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 晚安计划前台文案默认值与后台可编辑项的中文说明。
 *
 * <p>前台页面所有可见文字都通过 data-gn / data-gn-html 标记，JS 从公开配置读取
 * texts 覆盖。这里维护「key → 默认文案」与「key → 后台显示名」，后台文案面板据此
 * 自动渲染输入框，新增文案只需在此登记即可。</p>
 */
public final class GoodnightTexts {

    private GoodnightTexts() {}

    /** 默认文案（按后台展示顺序排列）。 */
    public static Map<String, String> defaults() {
        Map<String, String> m = new LinkedHashMap<>();
        // 首屏
        m.put("hero.eyebrow", "跨年特别企划 · 2027");
        m.put("hero.title", "晚安计划");
        m.put("hero.en", "Good Night, Every Night");
        m.put("hero.lead", "这一年，你辛苦了。<br>跨年的五个夜晚，我们想为你写五封信——<br>关于<b>告别、陪伴，和重新开始的勇气</b>。每晚 20:00，一封写给你的信，陪你入睡。");
        m.put("hero.sig", "— 互动宣教 · 多元交流");
        m.put("hero.slogan", "GOOD NIGHT · SEE YOU IN 2027");
        // 报名未开始 / 已结束：首屏倒计时与状态提示（{time} 会替换为起止时间）
        m.put("window.notStarted.title", "报名尚未开始");
        m.put("window.notStarted.desc", "报名将于 {time} 开启，届时请回来写下你的晚安。");
        m.put("window.ended.title", "报名已结束");
        m.put("window.ended.desc", "本次晚安计划报名已经结束，感谢你的关注。");
        m.put("window.closed.title", "报名暂未开放");
        m.put("window.closed.desc", "报名入口暂时关闭，请留意校墙通知。");
        m.put("window.countdown.prefix", "距报名开启还有");
        m.put("window.unit.day", "天");
        m.put("window.unit.hour", "时");
        m.put("window.unit.min", "分");
        m.put("window.unit.sec", "秒");
        // 五个夜晚
        // 引言卡
        // 表单头
        m.put("form.title", "报名参与晚安计划");
        // 字段
        m.put("field.email.title", "邮箱地址");
        m.put("field.email.ph", "用于接收这五封信");
        m.put("field.nick.title", "你的称呼");
        m.put("field.nick.ph", "我们该怎样称呼你");
        m.put("field.wall.title", "所属校墙");
        m.put("field.wall.ph", "输入校墙名称搜索…");
        m.put("field.wish.title", "寄出你的晚安");
        m.put("field.wish.example", "示例：希望你能在新的一年里，依然保有勇气和温柔，每晚都能安心入睡。");
        m.put("field.wish.ph", "想说的话，都写在这里…");
        // 按钮与说明
        m.put("agree.text", "我已阅读并同意<a href=\"#\" data-gn-open=\"privacy\">《隐私说明》</a>，同意接收晚安计划邮件，并知晓每封邮件均可退订。");
        // 卡池交换同意勾选（HALO-319）：中英文案均登记，主题报名页 data-gn="agree.exchange" 直接读取
        m.put("agree.exchange", "我愿意让寄出的晚安信进入「抽卡翻信」交换卡池（未勾选不影响收信，可联系管理员补录）");
        m.put("agree.exchange.en", "I agree to let my goodnight message join the card-draw exchange pool (optional; you can still receive letters, and admins can add consent later).");
        m.put("submit.text", "写下晚安 · 收下第一封信");
        // 隐私说明弹层
        m.put("privacy.linktext", "《隐私说明》");
        m.put("privacy.title", "隐私说明");
        m.put("privacy.meta", "生效日期：2026 年 11 月 23 日 · 全国高校自媒体联盟（NUCMA）");
        m.put("privacy.close", "我知道了");
        m.put("privacy.html", privacyHtml());
        // 报名成功庆祝层（全屏烟花）
        m.put("celebrate.title", "恭喜你报名成功！");
        m.put("celebrate.desc", "12 月 27 日晚 20:00，第一封晚安会如约抵达。<br>愿这个跨年，有人陪你一起入睡。");
        // 验证码弹窗
        m.put("modal.title", "验证邮箱");
        m.put("modal.sub.before", "验证码已发送至 ");
        m.put("modal.sub.after", "，填好后自动提交报名。");
        m.put("modal.cancel", "取消");
        m.put("modal.verify", "确认提交");
        m.put("modal.resend", "重新发送验证码");
        m.put("modal.submitting", "提交中…");
        // 校墙下拉
        m.put("wall.other", "其他 / 未列出");
        m.put("wall.empty", "没有匹配的校墙，可直接选「其他 / 未列出」");
        // 通用提示
        m.put("err.email", "请填写正确的邮箱地址");
        m.put("err.wishMin", "寄出你的晚安至少写 20 字");
        m.put("err.code", "请填写 6 位验证码");
        m.put("err.network", "网络异常，请稍后重试");
        return m;
    }

    /**
     * 隐私说明默认全文（后台可整段替换）。用 h4 分节、ul 列点，前台弹层直接按此排版，
     * 因此这里只使用最基础的标签，避免后台编辑后样式失控。
     */
    public static String privacyHtml() {
        return """
<p>感谢你参与「晚安计划」。这份说明告诉你：报名时我们会收集哪些信息、用来做什么、保存多久，以及你可以怎样查询、更正或删除它们。请在勾选同意前完整阅读。</p>
<h4>一、我们收集哪些信息</h4>
<ul>
<li><b>报名信息</b>：邮箱地址、你希望被称呼的名字、所属校墙与学校、你写下的晚安内容。</li>
<li><b>验证记录</b>：邮箱验证码的发送与校验结果，仅用于确认邮箱真实有效。</li>
<li><b>设备与网络信息</b>：提交时间、IP 地址及其归属地（省 / 市）、浏览器随机生成的设备标识，用于限流、防止重复报名、名额统计，以及为晚安来信标注「来自 xx 省市的 xx 来信」。</li>
</ul>
<h4>二、我们如何使用这些信息</h4>
<ul>
<li>按活动安排向你发送晚安邮件；每天可能发出多封不同的信，我们会把适合的信件分配给报名者，运营也可能为特定邮箱或学校指定某一封。</li>
<li>核验邮箱归属，避免误投、冒用，以及他人邮箱被恶意提交。</li>
<li>统计每日发信数量、各校墙报名人数与每位报名者参与的次数，用于活动复盘与向校墙反馈汇总数字（不包含个人邮箱明细）。</li>
<li>排查异常提交、保障活动稳定运行。</li>
</ul>
<h4>三、内容交换与公开展示</h4>
<p>你写下的晚安内容可能经运营整理、排版后作为「晚安来信」分发给其他报名者，署名格式为「来自 xx 省市的 xx 来信」，其中省市取自报名时的 IP 归属地、昵称取自你填写的称呼。我们不会在信件中附带你的邮箱。若你在晚安内容里自行写明了姓名、学校、联系方式等信息，这些内容可能随信件一并展示，请你自行斟酌后再提交。</p>
<h4>四、邮件与退订</h4>
<p>我们只用你的邮箱发送本活动相关邮件，不发送广告，也不将邮箱提供给第三方用于营销。每封邮件底部都有退订链接；点击后需二次确认，确认后该邮箱会从发信名单中移除，不再收到晚安邮件。你也可以通过下方联系邮箱要求退订或删除信息，我们会核验后处理。退订记录（邮箱、退订时间、来源）会被保存，用于确保退订持续生效。</p>
<h4>五、保存期限与安全</h4>
<p>报名数据保存在本活动使用的服务器与数据库中，仅限活动运营人员因发信、统计、答疑而访问。我们通过账号权限控制、最小化授权与访问日志等方式保护数据。活动结束后 90 天内，我们将删除或匿名化处理报名数据；法律法规另有规定或你另行同意的除外。</p>
<h4>六、共享与披露</h4>
<p>我们不会出售、出租你的个人信息。仅在以下情形进行必要共享：</p>
<ul>
<li>（1）为投递邮件，向邮件服务提供方传输收件地址；</li>
<li>（2）取得你的单独同意；</li>
<li>（3）法律法规要求，或应司法机关、监管部门的合法要求。</li>
</ul>
<h4>七、你的权利</h4>
<p>你可以要求查询、更正、删除你的报名信息（包括邮箱填错后的修正），也可以撤回同意、退订邮件。请通过活动页面公布的联系邮箱联系我们，我们核验身份后处理；若你无法确认报名时使用的邮箱，可提供大致提交时间与校墙，协助我们定位。</p>
<h4>八、未成年人</h4>
<p>若你未满 14 周岁，请在监护人同意与指导下报名。监护人可联系我们更正或删除相关信息。</p>
<h4>九、本说明的更新</h4>
<p>活动调整时我们可能更新本说明，更新版本在本页面公布并自公布之日起生效；涉及收集范围、使用目的等重大变化时，我们会在报名页显著提示并重新征得同意。</p>
<p>如对本说明有任何疑问，欢迎通过活动页面公布的联系邮箱（默认 hi@nucma.cn）与我们联系。</p>
            """;
    }

    /** 后台文案面板里每个 key 的中文说明；按分组顺序。 */
    /** 后台文案区的显示名：只写简短标签，分区由前端 UI 负责。 */
    public static Map<String, String> labels() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("hero.eyebrow", "顶部小标签");
        m.put("hero.title", "大标题");
        m.put("hero.en", "英文副标题");
        m.put("hero.lead", "导语（支持 HTML）");
        m.put("hero.sig", "落款");
        m.put("hero.slogan", "角落标语");
        m.put("window.notStarted.title", "未开始标题");
        m.put("window.notStarted.desc", "未开始说明（{time} = 开始时间）");
        m.put("window.ended.title", "已结束标题");
        m.put("window.ended.desc", "已结束说明（{time} = 结束时间）");
        m.put("window.closed.title", "手动关闭标题");
        m.put("window.closed.desc", "手动关闭说明");
        m.put("window.countdown.prefix", "倒计时前缀");
        m.put("window.unit.day", "单位：天");
        m.put("window.unit.hour", "单位：时");
        m.put("window.unit.min", "单位：分");
        m.put("window.unit.sec", "单位：秒");
        m.put("form.title", "表单标题");
        m.put("field.email.title", "邮箱标签");
        m.put("field.email.ph", "邮箱占位");
        m.put("field.nick.title", "称呼标签");
        m.put("field.nick.ph", "称呼占位");
        m.put("field.wall.title", "校墙标签");
        m.put("field.wall.ph", "校墙占位");
        m.put("field.wish.title", "晚安内容标签");
        m.put("field.wish.example", "晚安内容示例");
        m.put("field.wish.ph", "晚安内容占位");
        m.put("agree.text", "同意条款（支持 HTML）");
        m.put("agree.exchange", "卡池交换同意勾选（中文）");
        m.put("agree.exchange.en", "卡池交换同意勾选（英文）");
        m.put("submit.text", "提交按钮");
        m.put("privacy.linktext", "入口链接文字");
        m.put("privacy.title", "弹层标题");
        m.put("privacy.meta", "生效日期行");
        m.put("privacy.close", "关闭按钮");
        m.put("privacy.html", "弹层全文（支持 HTML）");
        m.put("celebrate.title", "大字标题");
        m.put("celebrate.desc", "说明（支持 HTML）");
        m.put("modal.title", "标题");
        m.put("modal.sub.before", "说明前缀");
        m.put("modal.sub.after", "说明后缀");
        m.put("modal.cancel", "取消按钮");
        m.put("modal.verify", "确认按钮");
        m.put("modal.resend", "重发按钮");
        m.put("modal.submitting", "提交中文案");
        m.put("wall.other", "其他项");
        m.put("wall.empty", "无匹配提示");
        m.put("err.email", "邮箱格式错误");
        m.put("err.wishMin", "晚安内容不足 20 字");
        m.put("err.code", "验证码位数错误");
        m.put("err.network", "网络异常");
        return m;
    }

    /** 合并默认文案与后台已保存文案：缺省项用默认值补齐，保证新增 key 立即生效。 */
    public static Map<String, String> merge(Map<String, String> saved) {
        Map<String, String> m = defaults();
        if (saved != null) {
            saved.forEach((k, v) -> {
                if (v != null) {
                    m.put(k, v);
                }
            });
        }
        // 旧文案升级：后台保存的隐私说明若仍是「一段式」第六条（编号没换行），
        // 自动把这一段替换为分行列表，其余已保存文案保持原样。
        var privacy = m.get("privacy.html");
        if (privacy != null && privacy.contains("仅在以下情形进行必要共享：（1）")
            && !privacy.contains("<li>（1）")) {
            var old = "<p>我们不会出售、出租你的个人信息。仅在以下情形进行必要共享：（1）为投递邮件，"
                + "向邮件服务提供方传输收件地址；（2）取得你的单独同意；（3）法律法规要求，"
                + "或应司法机关、监管部门的合法要求。</p>";
            var updated = "<p>我们不会出售、出租你的个人信息。仅在以下情形进行必要共享：</p>"
                + "<ul><li>（1）为投递邮件，向邮件服务提供方传输收件地址；</li>"
                + "<li>（2）取得你的单独同意；</li>"
                + "<li>（3）法律法规要求，或应司法机关、监管部门的合法要求。</li></ul>";
            if (privacy.contains(old)) {
                m.put("privacy.html", privacy.replace(old, updated));
            }
        }
        // 旧文案升级：把仍是最初默认值的几个字段文案同步到新版
        if ("写一句晚安".equals(m.get("field.wish.title"))) {
            m.put("field.wish.title", "寄出你的晚安");
        }
        if ("写下晚安 · 收下第一封信".equals(m.get("submit.text"))) {
            m.put("submit.text", "报名晚安计划 · 收下第一封信");
        }
        // 6 位验证码填满即提交，旧提示「请在下方填写…完成报名」会误导用户继续点按钮。
        if ("，请在下方填写 6 位验证码完成报名。".equals(m.get("modal.sub.after"))) {
            m.put("modal.sub.after", "，填好后自动提交报名。");
        }
        return m;
    }
}
