# CHANGELOG

## 0.0.31（2026-12-12）· 验证码直连 Halo 邮箱配置 + 跑马灯速度后台可调

- 【中】验证码邮件不再依赖插件后台单独配置 SMTP：新增「复用 Halo 系统邮箱配置由插件原样发 HTML」链路，发件人沿用 Halo「系统 → 邮件」里配的号（线上为 hi@nucma.cn），正文保持新版模板，不再被通知中心模板改写。链路顺序改为：插件独立 SMTP → Halo 系统邮箱插件直发 → 通知中心兜底。
- 【中】晚安页参与成员跑马灯速度可在后台「报名与准入」调整（8–120 秒/圈，缺省 24，手机端前台自动 0.75 倍），公开配置新增 `marqueeDuration`，后台填错会收敛到合法区间。
- 【小】新增 `HaloMailService`，从 Halo Secret 读取邮件配置，密码不落代码；`VerificationCodeServiceTest` 同步补构造参数。

## 0.0.30（2026-12-12）· 验证码邮件换新模板（验证码外显 + 深色模式锁色）

- 【中】验证码邮件正文换成新版设计：浅紫页面 + 纯白卡面、稚笔标题、六格独立验证码。卡面与格子用白色、数字用近黑，企业微信邮箱开深色模式后仍能看清（旧版深紫字压暗后基本消失）。
- 【中】验证码外显：主题改为「晚安计划·邮箱验证码<六位码>」；正文最前加隐藏预文本「全国高校自媒体联盟 ✦ 跨年特别企划 2027 ✦ 您的验证码为<六位码> ✦ 十分钟内有效，请勿转发给他人。」，通知栏和列表摘要不点开就能看到码。
- 【中】整版锁色防深色模式：`color-scheme: only light` + `supported-color-schemes`、文字色 `!important` 与 `-webkit-text-fill-color` 双写、背景同时给纯色与同色 `linear-gradient`、`bgcolor` 属性兜底、补 `prefers-color-scheme: dark` 回浅色。
- 【小】标题与 GOOD NIGHT 改成渲染好的 PNG（base64 内联），不依赖收件人装字体；GOOD NIGHT 也因此不会被摘要在正文首段抓到。
- 【小】正文模板移到 `src/main/resources/mail/verify-code.html`，用 `{{CODE}}`（完整码）与 `{{D1}}`–`{{D6}}`（逐位）占位，改版只动 HTML 不改 Java。
- 【小】独立 SMTP 标题拼接去掉多余空格（原 `晚安计划 · 邮箱验证码 123456` → `晚安计划·邮箱验证码123456`）。
- 【小】回退链路（Halo 通知中心模板）的标题与纯文本同步同一口径；新增「模板按位灌入验证码且无残留占位符」单测。

## 0.0.29（2026-12-11）· 后台文案框自适应高度

- 【小】「前台文案」里的输入框改为按内容自动伸缩，短文案不再占一大块空白，长文本最高 520px 后可滚动。

## 0.0.28（2026-12-11）· 群发动态分批

- 【小】按实际报名人数动态分批：每封仍随机 3–5 秒；批数 = ceil(N/100)，每批人数均分，批间休息按「1 小时发完」倒推并封顶 10 分钟，再带 ±30 秒抖动。

## 0.0.27（2026-12-11）· 群发加入随机发信间隔

- 【小】批量发信每封之间随机等待 3–5 秒（最后一封不等待），避免固定间隔像脚本；整批超时从 10 分钟放宽到 2 小时，480 封需拆批发送。

## 0.0.26（2026-12-10）· 发信防重、方案预览、退订加密与后台总览（用户采纳项 1/2/3/4/6/7/8/11/12/15）

- 【大】防重复发信：`GoodnightLetter.Status` 新增 `sending` 占位态；立即发信先占状态再投递，带最新版本号重试 5 次，第二次请求直接 409 且不再发第二封；定时协调器看到 `sending` 直接跳过，根治乐观锁冲突导致的重复投递。
- 【中】发信方案预览：新增 `GET /letters/{name}/preview`，返回预计收件人数、逐人分配到第几封、以及检查提醒（无人可发、无启用信件、标题/正文为空、正文超 100KB、缺 `{{UNSUB_URL}}`）；后台写任务时就显示每位用户会收到哪一封。分发方式按当前启用信件数自动重算，一封=`all`、多封=`multi`，旧任务残留的 `multi` 标记不再生效。
- 【中】退订链接不再暴露邮箱：`unsubscribeUrl` 改为只输出 `?k=<AES-GCM 密文>`，密钥由原退订密钥 SHA-256 派生，随机 IV，URL-safe Base64，不可篡改；旧 `email+token` 链接继续兼容。退订页与确认接口都认 `k`，页面只显示遮罩邮箱（如 `20***@qq.com`），提交载荷不再带明文邮箱。
- 【中】测试发信走真实内容：`sendLetterTest` 取第一封启用信件的标题与正文，并生成真实退订链接，不再拿后台已隐藏的任务级正文或空退订占位符。
- 【中】后台「总览」页：`SignupList.vue` 新增默认 Tab；顶部三卡改为参与校墙 / 报名人数 / 成功发信（全部按校墙汇总），校墙卡整行可展开，展开后按邮箱去重列出成员、状态与参与次数；删除「每日发信量」和独立「每人参与次数」。
- 【中】失败名单下载：新增 `GET /stats/-/failures.csv`，统计页可下载失败明细。
- 【小】「恢复发信」路由改为 `POST /unsubscribes/-/restore`，避开与 Halo 通用扩展 create 路由冲突导致的 500。
- 【小】公开接口限流改抛 `TooManyRequestsException` 返回 429，不再 500。
- 【小】下线旧的一键群发：删除 `POST /signups/-/send-now` 及对应按钮、API 与权限项；报名列表、任务、候补、退订删除后本地立即移除，不等刷新。
- 【小】权限模板同步补齐 `letters/preview`、`stats/-/failures.csv`、`unsubscribes/-/restore`，移除旧 `signups/-/send-now`。
- 【小】单测跟随接口签名更新，`./gradlew jar test` 全通过（28 项）。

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
