# CHANGELOG

## 0.0.37（2026-12-15）· 修复 0.0.35 带回的两处发信回退

### 一、改了什么

1. 修复线上验证码邮件掉回旧通知中心模板、且带纯文本「小尾巴」的问题——这是 0.0.35 合入 main 时把 0.0.29 的两项修复冲掉造成的回退。

### 二、具体改了什么

1. `VerificationCodeService.java`：恢复 `HaloMailService` 中间层（注入字段 + sendCode 里「独立 SMTP → Halo 系统邮箱原样发 HTML → 通知中心」三段链路），同时保留 0.0.35 新增的 wall 墙名署名。
2. `HaloMailService.java`：去掉 `MimeMultipart("alternative")` 的 text/plain part，改回只发 HTML 单版本（`setContent(html, "text/html;charset=UTF-8")`）；QQ/微信会优先取 text/plain，带尾巴就显示剥掉样式的裸文本。
3. `VerificationCodeServiceTest.java`：构造器补 HaloMailService mock；新增回归测试「SMTP 不可用时走 Halo 邮箱原样发 HTML 而非通知中心」，断言 HTML 带墙名。
4. 验证：`./gradlew test` 全过。

### 影响面

- 仅晚安计划报名验证码邮件的投递路径与 MIME 结构；群发邮件不受影响。修复后：配了独立 SMTP 走插件账号；没配则复用 Halo 后台邮箱原样发 GN 配色 HTML（带墙名）；两者都不可用才回退通知中心。


### 补充：提交提速（填完 6 位码后）

- `GoodnightPublicEndpoint.java`：提交报名路径上原有 4 次全量拉取 Signup（重复检查、设备检查、名额检查、算名次），改为 `client.list(..., page=1, size=1)` 只取 1 条拿 total 计数；名次直接用创建后的 total（自己就是最后一位）。
- 前置检查全程实测 0.02 秒（之前全量拉取随报名数增长而变慢）；`./gradlew test` 全过。

### 回退

- 撤销本批两处代码改动、版本回 0.0.36 即可回到回退状态（不推荐）。

> **【给 main 维护者的合入提示】**：本次是修复 0.0.35 带回的回退，合入 main 时**必须取 cqxql 的 `VerificationCodeService.java` 与 `HaloMailService.java`**，不要用 main 0.0.35 的旧版本覆盖，否则回退会重现。校验：`git show origin/cqxql:src/main/java/run/halo/goodnight/VerificationCodeService.java | grep -c haloMailService` 应 > 0；`git show origin/cqxql:src/main/java/run/halo/goodnight/HaloMailService.java | grep -c MimeMultipart` 应为 0。

## 0.0.36（2026-12-13）· 清理喜茶字样

- 【小】删除回归测试里对已废弃喜茶模板的断言字样；喜茶模板文件已在主题侧删除，相关源码不再保留任何喜茶/heytea 字样。

## 0.0.35（2026-12-13）· 找回后台跑马灯速度设置
- 【中】邮箱验证码邮件署名行改为「全国高校自媒体联盟 ✦ 所属校墙名」：发码接口接收 `wall` 字段，独立 SMTP 模板与通知中心模板都带上；墙名为空时回退为联盟名。
- 【小】邮件模板回归测试补上「校墙名出现在正文」断言。


- 【中】修好「合入 main 时把本地跑马灯设置冲掉」：`GoodnightSetting`、`GoodnightPublicEndpoint` 重新加上 `marqueeDuration`（8–120，缺省 24）并 clamp；后台「报名与准入」恢复「成员跑马灯速度」输入框，公开配置重新返回该字段。线上该配置原本是 90，插件升级后继续生效。
- 【小】版本 0.0.35（main 的 0.0.28 版本号曾覆盖本地 0.0.32，这里一并纠正）。

## 0.0.33（2026-12-13）· 合入 main 的功能，保留本地发信链路

- 【中】按用户指令合入 `origin/main` 的功能改动：五晚信件随机打乱（按邮箱固定排列、不把本人寄语发回本人）、发信方案预览同步显示打乱结果、XFF 限流修复、插件 logo 与后台月亮图标、退订与分发相关后端增强等（共 25 个文件）。
- 【小】按用户决定，邮件模板仍用本地新版（main 的 `verify-code.html` / notification-templates 未合）；`HaloMailService.java` 保留本地；「重新发送」文案保持 main 版本不改。

## 0.0.28（2026-12-12）· 五晚信件随机打乱 / 验证码邮件换版
- 【中】新增「五晚信件随机打乱」开关（晚安后台 → 报名与准入）。开启后以收件邮箱生成固定排列，每条定时任务按自己的夜晚序号取排列中的第 n 封：五晚不重复，重新预览/重发仍稳定。
- 【中】不会把本人报名寄语当作信件发回：正文含 `{{WISH}}` 或命中本人 submitted wish 的信件不参与该收件人的分配；可用信件不足时该晚跳过该收件人，不用重复内容凑数。
- 【小】发信方案预览同步显示随机打乱后的信件标题，未开启时保持原轮询展示。
- 【中】验证码邮件换用 cqxql 新版：浅紫页面 + 白卡面 + 六格验证码，标题图与 GOOD NIGHT 图内联 base64，不依赖收件人字体；验证码同时进标题与隐藏预文本，锁屏/列表不点开也能看到；`color-scheme:only light` + 双重锁色 + `bgcolor` 兜底，企业微信深色模式不再把字压没。
- 【小】验证码正文模板移到 `resources/mail/verify-code.html`，Java 只做 `{{CODE}}`/`{{D1}}`–`{{D6}}` 占位替换，后续改版不动代码；新增「逐位灌入且无残留占位符」单测。
- 取舍：仅取 cqxql 验证码邮件功能，未跟它的版本号 0.0.30、整仓 CRLF 与回退项；保留本地单版本 HTML 发信、rank/20:00 五晚、定向邮箱/学校、退订 AES-GCM 与防重复发信；本版升号 0.0.28。

## 0.0.27（2026-12-11）· 并入 cqxql 0.0.27–0.0.29 群发节奏与后台文案框自适应
- 【中】群发反脚本节奏：每封之间随机等待 3–5 秒（最后一封不等待），整批超时从 10 分钟放宽到 2 小时。
- 【中】按实际报名人数动态分批：批数 = ceil(N/100)，每批人数均分，批间休息按「1 小时发完」倒推并封顶 10 分钟，再带 ±30 秒抖动。
- 【小】后台「前台文案」输入框按内容自动伸缩（34–520px），切到文案 Tab 时自适应一次。
- 取舍：仅取发信编排（GoodnightMailService）与后台列表（SignupList.vue）功能代码，本地单版本 HTML 发信（SmtpMailService）、rank/20:00 五晚、退订 AES-GCM 与防重复发信全部保留；本版正式升号 0.0.27。

## 0.0.26（2026-12-10）· 并入 cqxql 0.0.26 发信防重/方案预览/退订加密/后台总览

并入 cqxql 0.0.26 的真功能，保留本地 rank、20:00 五晚与单版本 HTML 发信：

- 【大】防重复发信：`GoodnightLetter.Status` 新增 `sending` 占位态；立即发信先占状态再投递，带最新版本号重试 5 次，第二次请求直接 409；定时协调器见 `sending` 跳过，根治重复投递。
- 【中】发信方案预览：`GET /letters/{name}/preview` 返回预计收件人数、逐人分配到第几封与检查提醒；分发方式按启用信件数自动重算（一封 all、多封 multi）。
- 【中】退订链接加密：`unsubscribeUrl` 只输出 `?k=<AES-GCM 密文>`，密钥由原密钥 SHA-256 派生、随机 IV、URL-safe Base64，不可篡改；旧 `email+token` 链接兼容，页面只显示遮罩邮箱。
- 【中】测试发信取第一封启用信件的真实标题/正文与退订链接；后台新增「总览」Tab（按校墙汇总三卡、可展开成员明细）；新增 `GET /stats/-/failures.csv` 失败名单下载。
- 【小】恢复发信改 `POST /unsubscribes/-/restore` 避开通用 create 路由 500；公开接口限流改抛 429；下线旧一键群发 `POST /signups/-/send-now`；权限模板同步补齐；列表删除即时移除。
- 取舍：本地单版本 HTML 发信（SmtpMailService）与 rank/20:00 已保留，cqxql 未动该发信文件；本版升号为 0.0.26。

## 0.0.25（2026-12-09）· 插件标识补全、报名名次与五晚时间统一

- 独立 SMTP 发信改为只发 HTML 单一版本，移除 `text/plain` 的 alternative 兜底：避免 QQ / 微信内置预览优先取纯文本 part，只显示剥掉样式的裸内容。
- 报名成功回执新增 `rank`（第几位）与 `total`（总人数），供主题报名成功小票与分享海报展示名次；验证码、退订等回执维持原结构。
- 默认发信时间由 21:00 改为 20:00；报名首屏、表单提示与成功文案统一为「五晚 12 月 27–31 日、每晚 20:00」，与主题页面一致。
- `plugin.yaml` 声明 `logo: logo.svg`，插件管理页显示晚安专属月夜图标。
- 后台侧边栏「晚安」改为月亮星芒图标，不再与「投稿」共用信封图标。

## 0.0.24（2026-12-07）· 移除页面模板切换

- 移除 `/page-template` 读写端点、`getPageTemplate/savePageTemplate`、`findGoodnightPage` 及相关 DTO 与权限声明；晚安页固定使用主题的原版模板。
- 后台「设置」移除「页面模板」选择卡片；主题侧已删除喜茶拙趣风模板（配套主题 0.2.26）。

## 0.0.23（2026-12-07）· 定时发信任务折叠菜单

- 后台「定时发信」里每条任务改为可折叠设置卡：列表默认收起，点标题栏展开/收起；新增任务自动展开，保存后保持展开状态。
- 任务启停开关改为即时写后端，不必再点「保存任务」；未保存的新任务仍只改本地状态。
- 顺带移除设置保存时对已不存在的 `fetchSchedule()` 的调用，避免保存设置误报失败。

## 0.0.19（2026-12-07）· 自动提交提示文案

- 验证码弹窗后缀文案改为「填好后自动提交报名。」；已保存的旧默认值会在读取时自动升级，站长自定义文案不受影响。

## 0.0.18（2026-12-07）· 修复报名返回成功但不落库

- 公开报名接口把 `ipLocationService.locate(ip).map(...)` 改成 `flatMap(...)`：原来 `map` 把内层 `Mono<Signup>` 当作值返回，外层提前返回「报名成功」，但创建报名从未被订阅执行，后台自然查不到记录。
- 搭配主题 0.2.21：喜茶模板接入真实验证码报名链路，默认模板 6 位验证码填满自动提交。

## 0.0.17（2026-12-07）· 修复定时发信保存 500

- 单例定时任务 `updateSchedule` 改用 Halo 2.27 的 `metadata.version` 发送扩展版本；旧写法只带 `resourceVersion`，Halo 会把更新当成新建，INSERT 撞主键后返回 500「服务器内部发生错误」。
- 未显式传版本时先读取当前配置版本，避免调用方漏传再次触发 500；类型声明同步加上 `version`。

## 0.0.16（2026-12-07）· 后台侧栏改名与设置页引导

- Halo 后台侧边栏菜单由「晚安计划」改为「晚安」（路由 title 与 menu.name 同步）。
- 插件设置页从空白改为纯展示引导（`$el`，非 `$formkit`）：说明全部设置已移到侧栏「晚安」页、背景音乐在主题设置中，既不写 ConfigMap 也消除「空白像坏了」的困惑。设置页标签同步改为「晚安」。

## 0.0.15（2026-12-04）· 修复后台页面样式切换失效

- 后台「页面样式」下拉的 GET/PUT 端点改为按 slug=goodnight 查找单页。生产单页 name 是 UUID（如 01a23edd-…），旧逻辑用 name=goodnight 查找必然为空，导致下拉读不到当前值、保存假成功。
- 找不到单页时 PUT 明确报错，不再静默成功。

## 0.0.14（2026-12-03）· 页面模板移除星夜手记

> 合入 cqxql 第三十三批（提交 `50f8c68`），沿用版本号按规则升为 0.0.14。配套主题 theme-nucma 0.2.12。

- 后台「页面模板」选项由三项减为两项：原版晚安计划 / 喜茶拙趣风；移除「星夜手记」。
- 后端 `GET/PUT /page-template` 白名单同步移除 `page_goodnight_starry.html`；已设为星夜的单页需手动切回原版或喜茶拙趣风。
- 回归测试加断言防止星夜被误加回白名单。

## 0.0.13（2026-12-03）· 页面模板切换与 20 字下限正式发版

> 0.0.12 功能批次由 cqxql 推送，合入本地后按规则升号 0.0.13 发版；与 theme-nucma 0.2.11 的两套新模板配套上线。功能明细见下方 0.0.12 节。

- 后台「晚安计划 → 设置」可切换 `/goodnight` 主页面模板（原版 / 喜茶拙趣风 / 星夜手记），白名单 `GET/PUT /page-template`。
- 报名「写一句晚安」加 20 字下限，与前台一致。
- 配套主题：theme-nucma 0.2.11。

## 0.0.12（2026-12-01 补记）· 页面模板切换 / 晚安内容 20 字下限

> 本批是 `cqxql` 推送的增量（本地 main @ `e07df08`），沿用 **0.0.12** 未升版；远程 0.0.11（SMTP/TCCL 与模板占位符修复）、0.0.12（验证码邮件标题带码）已 rebase 合入，未被覆盖。

### 改了什么

1. 插件后台「晚安计划 → 设置」页新增「页面模板」卡片，可切换 `/goodnight` 主页面使用的主题模板（原版 / 喜茶拙趣风 / 星夜手记）。
2. 新增后台接口 `GET/PUT /apis/goodnight.plugin.halo.run/v1alpha1/page-template`，只写白名单模板，改的是单页 `spec.template`，不改主题文件。
3. 报名接口给「写一句晚安」加 20 字下限，与前台校验一致。
4. `roleTemplate.yaml` 给 view 角色加 `page-template` 的 `get`、manage 角色加 `update`。

### 具体改了什么

1. `GoodnightAdminEndpoint.java`
   - 注入 `ReactiveExtensionClient`，`fetch(SinglePage.class, "goodnight")` 读取当前模板；`savePageTemplate()` 白名单为 `page_goodnight.html` / `page_goodnight_heytea.html` / `page_goodnight_starry.html`，其它值直接拒绝。
   - 新增 `PageTemplateView(template, pageName)` / `PageTemplateRequest(template)` / `ErrorMessage(message)` 三个 record。
2. `ui/src/api/signups.ts`、`ui/src/views/SignupList.vue`
   - 新增 `getPageTemplate()` / `savePageTemplate()`；设置页「基础」子 tab 顶部加三张模板卡，点选即保存，当前项高亮；三卡文案对应原版 / 喜茶拙趣风 / 星夜手记。
3. `GoodnightPublicEndpoint.java`
   - `WISH_MIN = 20`、`WISH_MAX = 20000`；`wish` 去空白后不足 20 字返回「晚安内容至少要写 20 个字」，实测 2 字被拒、25 字通过字段校验（继续走验证码）。
4. `extensions/roleTemplate.yaml`
   - view 角色 `resources` 增 `page-template`（`get`）；manage 角色增 `page-template`（`update`）。

### 影响面

- 后台：设置页多一组模板切换卡片；旧权限角色需重新加载才看到新资源权限。
- 前台：`/goodnight` 所用模板随切换变化；`/goodnight-starry` 是独立页面，不受切换影响。
- 报名：晚安内容少于 20 字新增后端拦截，旧的长文本报名不受影响；主题侧 heytea 模板已同步前端校验。
- 数据：无新增字段；单页 `spec.template` 是 Halo 原生字段。

### 回退

- 后台把模板切回「晚安计划报名」即恢复原本 `/goodnight`。
- 代码 `git revert e07df08` 回到 rebase 后的 0.0.12；若只需关掉 20 字限制，把 `WISH_MIN` 改回原值即可。

## 0.0.12（2026-11-25）

### 优化（小）

- 报名验证码邮件标题直接带 6 位验证码，收件箱列表与推送通知里不用点开邮件就能看到；与通知中心回退链路的模板标题口径一致。

## 0.0.11（2026-11-24）

### 修复（小）

- 修复独立 SMTP 在 Halo 插件环境必然失败的问题：`jakarta.mail` 通过线程上下文类加载器查找 `StreamProvider`，插件线程 TCCL 指向主程序加载器，找不到插件 jar 内的服务声明，报 `Cannot load interface jakarta.mail.util.StreamProvider as ServiceLoader`，每次发信都静默回退通知中心。投递期间切换到插件加载器，结束无条件还原。
- 补 TCCL 切换与还原单测。

## 0.0.10（2026-11-24）

### 修复（小）

- 修复邮件正文模板崩溃：CSS 渐变中的 `0%,#...` 被 `String.formatted()` 当格式符解析，测试邮件与批量群发全部抛 `FormatFlagsConversionMismatchException`。改用单次扫描的占位符替换，正文里的 `%`、`{...}` 与 HTML 均原样保留。
- 修复配置反序列化：`settings.yaml` 的历史假字段 `settingsLocation` 写进 ConfigMap 后，严格反序列化让整份配置回落到默认值、SMTP 发信账号被丢弃。DTO 声明忽略未知字段，读取端同步放宽，并移除假字段。
- 补单测覆盖含 `%` 的邮件模板与含未知字段的配置读取。

## 0.0.9（2026-11-24）

### 修复（小）

- XFF 限流绕过终版修复。生产诊断确证 Halo native 策略会 `mutate()` 请求改写 remoteAddress 为可伪造的 XFF 最左值，手写反射/`setAccessible` 均拿不到被包装的原生请求。改用 Spring 官方 `ServerHttpRequestDecorator.getNativeRequest()` 递归解包，取 Reactor Netty TCP 真实对端（127.0.0.1 nginx），只读 XFF 最右真实 IP。生产实测轮换伪造 XFF 第 11 次起稳定 429。

## 0.0.8（2026-11-24）

### 修复（小）

- 修掉 XFF 限流绕过的真正根因：Spring 7 的 `ReactorServerHttpRequest` 是 package-private 类，public `getNativeRequest()` 从插件包反射调用抛 `IllegalAccessException` 被吞掉，回落到被 Halo native 改写的 `remoteAddress`（XFF 最左可伪造值）。反射补 `setAccessible(true)`，生产轮换伪造 XFF 复测第 12 次起稳定 429。

## 0.0.7（2026-11-24）

### 修复（小）

- 限流 IP 解析补取 Spring Reactor 请求包装内的 Netty 原生请求，确保按 TCP 层真实对端判断代理是否可信。

## 0.0.6（2026-11-24）

### 修复（小）

- 报名与后台登录限流的客户端 IP 改以 TCP 层真实对端判断代理是否可信；Halo 原生转发头改写 remoteAddress 后，伪造 XFF 不再能绕过限流 key。

## 0.0.2（2026-11-23）

隐私说明弹层，全文后台可改。

### 改了什么

- 报名页新增《隐私说明》弹层：同意勾选行与表单下方小字均可点开，九节全文（收集范围、用途、内容交换与展示、退订、保存期限与安全、共享披露、用户权利、未成年人、更新说明）。
- 同意条款改为富文本链接，点链接只开弹层，不误勾选同意框。
- 协议内容进入插件文案体系：`privacy.title` / `privacy.meta` / `privacy.close` / `privacy.linktext` / `privacy.html` 五项，后台「设置 → 前台文案 → 隐私说明」分组可整段修改，支持 HTML，缺键自动回落默认全文。

### 影响面

- 前台：报名表单多一个入口与弹层，提交、校验、发码流程不变。
- 后台：文案面板多一组可编辑项，旧配置无需迁移。
- 数据：无新增字段。

### 回退

- 后台分组逐项「还原默认」；`privacy.html` 清空则弹层无正文。
- 代码 `git revert` 本次提交回到 `0.0.1`。

## 0.0.1（2026-11-23）

首次入库。

- 报名：`POST /signups` 落库，`GET /config` 下发前台配置，`POST /send-code` 邮箱验证码。
- 准入：校墙白名单、报名起止时间（北京时间）、总名额 / 单校名额互斥、同设备去重；名额满在发信前拦截。
- 发信：多 SMTP 账号 + HTML 正文、按学校匹配账号；立即群发 / cron 定时 / `sendAt` 定点；可回落 Halo 通知中心。
- 后台：侧栏「晚安计划」页（报名列表 / 内容交换 / 设置 / 定时发信），设置含报名与准入、前台文案、发信邮箱。
- 发信台：授权码登录的 `/console` 独立网页，统计、复制内容、改模板、定时、群发、导出 CSV。
- 导出：报名内容 CSV；内容交换随机打乱后重新配对，支持改后写回原作者。
