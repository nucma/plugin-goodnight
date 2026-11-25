# CHANGELOG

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
