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
        m.put("hero.lead", "这一年，你辛苦了。<br>跨年的五个夜晚，我们想为你写五封信——<br>关于<b>告别、陪伴，和重新开始的勇气</b>。每晚 22:00，一封写给你的信，陪你入睡。");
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
        m.put("form.desc", "留下联系方式，五个夜晚的来信，就从今晚开始。");
        m.put("form.required", "<i>*</i> 为必填项 · 每晚 22:00 送达");
        // 字段
        m.put("field.email.title", "邮箱地址");
        m.put("field.email.tip", "只用于这五封信，不会打扰你");
        m.put("field.email.ph", "用于接收这五封信");
        m.put("field.nick.title", "你的称呼");
        m.put("field.nick.tip", "会出现在写给你的信里");
        m.put("field.nick.ph", "我们该怎样称呼你");
        m.put("field.wall.title", "所属校墙");
        m.put("field.wall.tip", "来自联盟成员校墙，找不到可选「其他」");
        m.put("field.wall.ph", "输入校墙名称搜索…");
        m.put("field.wish.title", "写一句晚安");
        m.put("field.wish.tip", "你的这句话，也许会成为某封信的开头");
        m.put("field.wish.ph", "想说的话，都写在这里…");
        // 按钮与说明
        m.put("agree.text", "我已阅读并同意《隐私说明》，同意接收晚安计划邮件，并知晓每封邮件均可一键退订。");
        m.put("submit.text", "写下晚安 · 收下第一封信");
        m.put("privacy.text", "邮箱信息受保护 · 随时可退订");
        m.put("done.title", "报名成功");
        m.put("done.desc", "今晚 22:00，第一封晚安会如约抵达。");
        // 报名成功庆祝层（全屏烟花）
        m.put("celebrate.title", "恭喜你报名成功！");
        m.put("celebrate.desc", "今晚 22:00，第一封晚安会如约抵达。<br>愿这个跨年，有人陪你一起入睡。");
        // 验证码弹窗
        m.put("modal.title", "验证邮箱");
        m.put("modal.sub.before", "验证码已发送至 ");
        m.put("modal.sub.after", "，请在下方填写 6 位验证码完成报名。");
        m.put("modal.code.ph", "••••••");
        m.put("modal.cancel", "取消");
        m.put("modal.verify", "确认提交");
        m.put("modal.resend", "重新发送验证码");
        m.put("modal.submitting", "提交中…");
        // 校墙下拉
        m.put("wall.other", "其他 / 未列出");
        m.put("wall.empty", "没有匹配的校墙，可直接选「其他 / 未列出」");
        m.put("wall.restricted.tip", "仅显示参与本次计划的校墙");
        // 通用提示
        m.put("err.email", "请填写正确的邮箱地址");
        m.put("err.required", "请填写必填项");
        m.put("err.code", "请填写 6 位验证码");
        m.put("err.network", "网络异常，请稍后重试");
        m.put("msg.code.sent", "验证码已发送，请查收邮件");
        m.put("msg.success", "报名成功");
        return m;
    }

    /** 后台文案面板里每个 key 的中文说明；按分组顺序。 */
    public static Map<String, String> labels() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("hero.eyebrow", "首屏 / 顶部小标签");
        m.put("hero.title", "首屏 / 大标题");
        m.put("hero.en", "首屏 / 英文副标题");
        m.put("hero.lead", "首屏 / 导语（支持 HTML）");
        m.put("hero.sig", "首屏 / 落款");
        m.put("hero.slogan", "首屏 / 角落标语");
        m.put("window.notStarted.title", "报名未开始 / 标题");
        m.put("window.notStarted.desc", "报名未开始 / 说明（{time} 替换为开始时间）");
        m.put("window.ended.title", "报名已结束 / 标题");
        m.put("window.ended.desc", "报名已结束 / 说明（{time} 替换为结束时间）");
        m.put("window.closed.title", "手动关闭 / 标题");
        m.put("window.closed.desc", "手动关闭 / 说明");
        m.put("window.countdown.prefix", "倒计时 / 前缀");
        m.put("window.unit.day", "倒计时 / 单位「天」");
        m.put("window.unit.hour", "倒计时 / 单位「时」");
        m.put("window.unit.min", "倒计时 / 单位「分」");
        m.put("window.unit.sec", "倒计时 / 单位「秒」");
        m.put("form.title", "表单 / 标题");
        m.put("form.desc", "表单 / 描述");
        m.put("form.required", "表单 / 必填说明（支持 HTML）");
        m.put("field.email.title", "字段 / 邮箱 标签");
        m.put("field.email.tip", "字段 / 邮箱 提示");
        m.put("field.email.ph", "字段 / 邮箱 占位");
        m.put("field.nick.title", "字段 / 称呼 标签");
        m.put("field.nick.tip", "字段 / 称呼 提示");
        m.put("field.nick.ph", "字段 / 称呼 占位");
        m.put("field.wall.title", "字段 / 校墙 标签");
        m.put("field.wall.tip", "字段 / 校墙 提示");
        m.put("field.wall.ph", "字段 / 校墙 占位");
        m.put("field.wish.title", "字段 / 晚安内容 标签");
        m.put("field.wish.tip", "字段 / 晚安内容 提示");
        m.put("field.wish.ph", "字段 / 晚安内容 占位");
        m.put("agree.text", "表单 / 同意条款");
        m.put("submit.text", "表单 / 提交按钮");
        m.put("privacy.text", "表单 / 隐私说明");
        m.put("done.title", "成功页 / 标题");
        m.put("done.desc", "成功页 / 说明");
        m.put("celebrate.title", "成功庆祝层 / 大字标题");
        m.put("celebrate.desc", "成功庆祝层 / 说明（支持 HTML）");
        m.put("modal.title", "验证码弹窗 / 标题");
        m.put("modal.sub.before", "验证码弹窗 / 前缀");
        m.put("modal.sub.after", "验证码弹窗 / 后缀");
        m.put("modal.code.ph", "验证码弹窗 / 输入框占位");
        m.put("modal.cancel", "验证码弹窗 / 取消按钮");
        m.put("modal.verify", "验证码弹窗 / 确认按钮");
        m.put("modal.resend", "验证码弹窗 / 重发按钮");
        m.put("modal.submitting", "验证码弹窗 / 提交中文案");
        m.put("wall.other", "校墙 / 其他项");
        m.put("wall.empty", "校墙 / 无匹配提示");
        m.put("wall.restricted.tip", "校墙 / 白名单提示");
        m.put("err.email", "提示 / 邮箱格式错误");
        m.put("err.required", "提示 / 必填未填");
        m.put("err.code", "提示 / 验证码位数错误");
        m.put("err.network", "提示 / 网络异常");
        m.put("msg.code.sent", "提示 / 验证码已发送");
        m.put("msg.success", "提示 / 报名成功");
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
        return m;
    }
}
