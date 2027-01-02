# plugin-goodnight · 晚安计划

NUCMA「晚安计划」跨年活动的报名与发信插件（Halo 2.27+），并已合并原 `plugin-cardflip` 抽卡翻信能力。前台页面在 [`theme-nucma`](https://github.com/nucma/theme-nucma) 的 `templates/page_goodnight.html` 与 `templates/page_cardflip.html`，插件负责数据、准入、验证码、发信与抽卡翻信页后端。

## 能力

- **报名落库**：邮箱 + 校墙 + 一句晚安，写入 `Signup` 自定义模型；公开接口免登录。
- **校墙白名单准入**：后台按学校勾选参与校墙，非名单内直接拒绝。
- **报名起止时间**：按北京时间设开启 / 结束，未开始与已结束走不同提示，`/send-code` 与提交双向拦截。
- **名额控制**：总名额与单校名额二选一（互斥），每校可单独设名额；名额满在发验证码前就拦掉，不浪费邮件。
- **邮箱验证码**：独立验证码服务，有效期与重发冷却可配；同一设备默认只能报一次（可关）。
- **发信**：内置发信逻辑优先读 Halo「系统 → 邮件」里的 SMTP 配置原样发 HTML（也支持独立 SMTP 账号，按报名学校匹配发信账号失败时可回落 Halo 邮箱配置）；支持立即群发、cron 定时、`sendAt` 一次性定点；再不可用才回落 Halo 通知中心。
- **MCP 工具**：安装并启用 Halo MCP Server 插件后，自动提供「晚安计划」分类下 17 个工具（9 个只读查询 + 8 个管理/发送：群发、立即发信、编辑晚安信、删记录、恢复退订等）；未安装时插件照常运行。
- **导出 / 内容交换**：报名内容导出 CSV；后台把晚安随机打乱重新配对（内容可改，写回原作者）。
- **发信台**：独立授权码登录的网页（`/console`），不依赖 Halo 后台账号，可看统计、复制内容、改模板、设定时、立即群发。
- **抽卡翻信（原 `plugin-cardflip`）**：提供 `/cardflip` 页面静态资源、只读卡池 `/cardflip/api/cards`、规则状态 `/cardflip/api/state`、匿名抽卡上报与本人卡查询（`POST /plugins/PluginGoodnight/records`、`/plugins/PluginGoodnight/my-card`）。抽卡记录与累计统计沿用 `cardflip-draw-records`、`cardflip-draw-stats` ConfigMap；抽卡设置存于本插件 ConfigMap 的 `cardflip_basic`、`cardflip_copy` 分组，升级时自动从旧 `plugin-cardflip-configmap` 迁移（只补空键、不覆盖已有配置）。

## 后台入口

安装启用后，左侧菜单「晚安」（月亮星芒图标）：报名列表 / 内容交换 / 设置（报名与准入、前台文案、发信邮箱）/ 定时发信；另提供「抽卡」（卡片图标）页面管理抽卡累计计数、每日次数、前台文案与重置存档开关。插件原生设置页只留引导，所有设置在侧栏页面里改。插件管理页使用专属月夜 logo。

## 构建

```bash
export CI=true
./gradlew build -x test
# 产物：build/libs/plugin-goodnight-<version>.jar
```

要求 JDK 21、Node ≥ 22.12（控制台 UI 用 pnpm 构建）。版本号在 `src/main/resources/plugin.yaml`、`build.gradle`、`ui/package.json` 三处对齐。

## 版本

`0.MINOR.PATCH`：体系级改动升 MINOR，修复升 PATCH；分支 `cqxql` 开发，`main` 只发版。当前版本 `0.0.66`。报名页新增「抽卡翻信交换同意」勾选并传 `exchangeSelected`（未勾选不影响收信，存量 `null`/`false` 按未同意处理，管理员可在后台报名列表通过 `/signups/{name}/exchange-consent` 补录，0.0.66 修复该入口响应式更新）；发信邮箱新增备用通道入口。清单 `metadata.name: PluginGoodnight` 为历史大写名，涉及现网数据与 URL，明确不改名。
