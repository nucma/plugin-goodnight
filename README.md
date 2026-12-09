# plugin-goodnight · 晚安计划

NUCMA「晚安计划」跨年活动的报名与发信插件（Halo 2.27+）。前台页面在 [`theme-nucma`](https://gitee.com/nucma/theme-nucma) 的 `templates/page_goodnight.html`，插件负责数据、准入、验证码与发信。

## 能力

- **报名落库**：邮箱 + 校墙 + 一句晚安，写入 `Signup` 自定义模型；公开接口免登录。
- **校墙白名单准入**：后台按学校勾选参与校墙，非名单内直接拒绝。
- **报名起止时间**：按北京时间设开启 / 结束，未开始与已结束走不同提示，`/send-code` 与提交双向拦截。
- **名额控制**：总名额与单校名额二选一（互斥），每校可单独设名额；名额满在发验证码前就拦掉，不浪费邮件。
- **邮箱验证码**：独立验证码服务，有效期与重发冷却可配；同一设备默认只能报一次（可关）。
- **发信**：多 SMTP 账号 + HTML 正文，按报名学校匹配发信账号；支持立即群发、cron 定时、`sendAt` 一次性定点；未配置 SMTP 可回落 Halo 通知中心。
- **导出 / 内容交换**：报名内容导出 CSV；后台把晚安随机打乱重新配对（内容可改，写回原作者）。
- **发信台**：独立授权码登录的网页（`/console`），不依赖 Halo 后台账号，可看统计、复制内容、改模板、设定时、立即群发。

## 后台入口

安装启用后，左侧菜单「晚安」（月亮星芒图标）：报名列表 / 内容交换 / 设置（报名与准入、前台文案、发信邮箱）/ 定时发信。插件原生设置页只留引导，所有设置在侧栏页面里改。插件管理页使用专属月夜 logo。

## 构建

```bash
export CI=true
./gradlew build -x test
# 产物：build/libs/plugin-goodnight-<version>.jar
```

要求 JDK 21、Node ≥ 22.12（控制台 UI 用 pnpm 构建）。版本号在 `src/main/resources/plugin.yaml`、`build.gradle`、`ui/package.json` 三处对齐。

## 版本

`0.MINOR.PATCH`：体系级改动升 MINOR，修复升 PATCH；分支 `cqxql` 开发，`main` 只发版。
