# CHANGELOG

## 0.0.67 · 2027-01-02（第六轮总表晚安与抽卡侧处置）

*影响面：晚安后台报名页与统计页、抽卡额度与回执、交换同意补录、发信队列与租约、验证码与清理；报名、退订与抽卡数据零迁移。*
- 【高】HALO-352：后台报名页 `listMembers()` 从 `page=1` 起，设置加载改 `Promise.allSettled` 并先赋值，失败降级 Toast 带真实原因，不再导致设置加载失败。
- 【高】HALO-353：卡池新增 `poolDiagnostics` 与可读 `invalid_card` 文案，统计页展示报名/SENT/同意/入池与空池原因；内置静态卡禁止假卡回退，空池明确提示。
- 【高】HALO-321：抽卡双 ConfigMap 改为明细先写、额度失败补偿回滚、幂等重放补写明细，单条目上限拒绝新身份不再淘汰旧记录。
- 【高】HALO-325：新增 `POST /signups/-/exchange-consent/batch` 批量补录，空 body/spec 拒绝、冲突 409、写审计日志；后台单条与批量补录加确认与 busy。
- 【中】HALO-324/243：验证码按 purpose 隔离（my-card 专用发码与模糊响应），失败分桶限流；HALO-040/234/323：落库队列 `lifecycleLock` 原子化、offer 受理状态、5 分钟排空上限与 fence 本地代次；HALO-042：KMP 重叠匹配与寄语缓存；HALO-045/289：发信锁 5 分钟心跳+fence、损坏租约可 reset；HALO-210：内层超时 6h50m；HALO-034/212：SMTP 不可变 allowlist 与 DNS 缓存 256；HALO-021：`verified=null` 按已确认；HALO-025：索引小写归一与 `exchangeSelected` 索引；HALO-142：邮箱清理异步限时 close；HALO-288：改 `sendAt` 清备份。
- 【低】HALO-319：`GoodnightTexts` 补 `agree.exchange` 中英文案。
- 【残留】HALO-025：仍有 37 处 `listAll`；HALO-210 超大名单分片未实施；HALO-032 requires 上界；HALO-295 仅口径说明。
- 【验证】`./gradlew test` 185 项全绿（含新增 `R7ResidualFixTest` 7 项）。

## 0.0.66 · 2027-01-02（HALO-282 后台交换同意补录入口修复）

*影响面：晚安后台报名交换同意补录入口；报名、退订与抽卡数据零迁移。*
- 【高】HALO-282：修复 `PUT /apis/goodnight.plugin.halo.run/v1alpha1/signups/{name}/exchange-consent` 在事件循环线程调用阻塞 `ExtensionClient` 且未订阅 `update` 导致 500、补录不落库的问题，改全响应式 `ReactiveExtensionClient.fetch/update`；补 `GoodnightExchangeConsentTest`（200/404 共 2 项）。
- 【验证】生产受控端到端：新报名勾选 `exchangeSelected=true` → 公开卡池 `count 0→1` → `POST /records` 抽卡 `ok=true`，测试后已还原（证据 `.local-halo/e2e-282-evidence.json`）。存量 150 条为 `exchangeSelected=false`，未自动公开真实用户寄语，站长可在后台按需补录。
- 【残留】HALO-025：`listAll` 全表扫描仍有 44 处（后台导出/MCP/统计为主），本版未全量改造；HALO-019/021 已由 Secret 保险库、SHA-256 候补令牌与 CSV 过滤覆盖。

## 0.0.65 · 2027-01-02（0.0.64 Spring 启动失败修复）

*影响面：仅修复 `CardFlipRouter` 双构造函数导致 Spring 无法自动装配、插件启动 FAILED 的问题；无功能与数据变更。*
- 【高】为 5 参构造补 `@Autowired`，保留 4 参测试构造；补 `springCanAutowireFiveArgConstructor` 回归断言，防止再次因多构造无主构造导致 `AggregatedRouterFunction` 启动失败。

## 0.0.64 · 2027-01-01（第五轮复检 · 晚安与抽卡残留收口）

> 说明：0.0.64 生产启动时因 `CardFlipRouter` 无 `@Autowired` 构造进入 `FAILED`，已由 0.0.65 修复，未覆盖已发布制品。

*影响面：发信租约与落库背压、交换同意与卡池/额度、备用发信通道、后台统计与搜索；报名、退订与抽卡数据零迁移。*
- 【高】候补确认链接基址只采信后台配置并校验 URI，忽略 Host/X-Forwarded-Host；候补令牌改 SHA-256 摘要存储、CSV 默认排除未确认候补；报名 `exchangeSelected` 明示同意落库，后台报名列表与报名页提供补录入口（需搭配 `theme-nucma 0.2.64+` 勾选）。
- 【高】发信落库改有界 `PersistQueue`（4096/并发 4）带背压，drain 超时保留锁不误报完成；发信租约改 30min TTL + 心跳续期 + fence 校验，释放顺序修正为先放远端租约再清本地 holder；验证码渐进延迟改非阻塞截止时间拒绝。
- 【中】抽卡 `state`/去重与额度计数统一，q/idem 独立于明细并按日分片清理；my-card 本人查卡改验证码 Proof 且不经同意过滤（公开池仍仅同意者）；卡池与索引缓存失效、Watcher 生命周期可释放；`suggest` 全量排序后取页。
- 【中】备用发信通道补后台勾选与前端入口、未配置明确报 `NOT_CONFIGURED`，不再直读系统 Secret；SMTP 白名单固定已校验 IP 并加 DNS 短时缓存；邮箱清理锁与超时中止；统计索引与 30s 缓存；后台补同意入口与剩余响应式 `Thread.sleep` 清理。
- 【小】口径更正（HALO-295）：1.2.4 独立仓与 0.0.62 的「按总表处置/按日分片」表述曾超前于各自代码，本版以实际实现为准；清单 `metadata.name: PluginGoodnight` 历史大写名明确不改名。175 个单测与构建全通过。

## 0.0.63 · 2027-01-01（第四轮复检总表 · 晚安与抽卡按总表处置）

> 口径更正：标题「按总表处置」指当时按第四轮总表处置全部非 100% 项；第五轮复检仍发现 32 条残留与新问题，已在 0.0.64 收尾。

*影响面：发信并发落库与跨实例租约、后台统计权限口径、公开配置与候补确认、邮件通道与后台下拉组件；报名、退订与抽卡数据零迁移。*
- 【高】发信落库改为逐封即时有界并发（`Sinks.Many<Mono<Void>>` + `flatMap(..., 4)`），不再整批堆积待写任务导致内存与超时风险；新增 ConfigMap 乐观锁租约 `plugin-goodnight-send-lease/lease` 与单调 fencing token（TTL 8h > 整批 7h 上限、冲突重试 5 次、租约损坏 fail-closed），防止多实例重复群发；用户自定义 cron 备份到 `plugin-goodnight-cron-backup` 并在启动恢复。
- 【高】统计 `StatsView` 移除 `members` 明细，只返回聚合计数，明细移到管理专属 `GET /stats/-/members`；`searchSignups` 改单遍 `SearchAccumulator` 同时计数与取页。
- 【中】公开配置动态解析 `siteBaseUrl`（配置优先，否则 `X-Forwarded-Proto/Host/Scheme`），移除硬编码 `https://nucma.cn`；候补确认改随机一次性 7 天令牌，未确认重复登记 60s 冷却重发。
- 【中】`MailOutcome.isAuthenticationFailure` 优先判 `FAILED`，认证失败不再失去换通道机会；SMTP DNS 解析改专用 4 线程有界池并超时取消；`HaloMailService` 改插件自有 fallback 账号，不再直读系统 `notifier-setting-secret`。
- 【小】`GnSelect.vue` 用 `useId` 生成唯一 `listboxId/controlId`，同步 `aria-controls/aria-labelledby`；后端 172 个单测与构建全通过。

## 0.0.62 · 2027-01-01（第三轮复检总表 · 晚安与抽卡按总表处置）

*影响面：报名候补确认、验证码与权限、发信与邮箱清理、抽卡记录与统计、发信台 UI；报名、退订与抽卡数据零迁移。*
- 【高】候补登记改为双重确认（发确认信+确认链接 HMAC 校验），未确认不进群发；只读「晚安计划查看」角色后台入口收回管理角色；SMTP 强制 STARTTLS 并固定已校验 IP 防 DNS rebinding；退订密钥 Secret 取消缓存、轮换即时生效且合并写不清空其他键。
- 【高】抽卡统计区分「未初始化/数据损坏/读取失败」，不再用今日记录覆盖真实历史总数；卡池仅公开同意交换的 `SENT` 寄语，不返回报名 UUID；`my-card` 增加 IP 与邮箱限流；抽卡记录按日分片并限制单身份/单日上限，nonce 持久化防重启重放。
- 【中】公开配置与名额计算、邮箱域名、预览快照加短 TTL 缓存与限流；后台搜索/统计改流式查询；发信逐封复检退订、记录确定性幂等键、发送超时提至 70 分钟并标注「底层可能仍在发送」；定点任务统一乐观锁重取更新，避免并发覆盖；邮箱清理超时中止 EXPUNGE，用量按 Message-ID 去重。
- 【中】发信台搜索/筛选改服务端查询并显示错误，定向选项分页全量拉取；统计不再拉 10000 条成员；启停只改任务开关不整包保存未保存编辑；测试/预览/立即发送使用已保存版本时明确提示；刷新前保护未保存编辑，还原默认真正恢复系统值；CSV 导出防护与表单编码兜底补齐。
- 【小】后端 170 个单测全部通过。

## 0.0.61 · 2027-01-01（修复总表按总表处置收尾）

*影响面：晚安计划验证码/退订密钥、发信与抽卡统计；报名、退订与抽卡数据零迁移。*
- 【中】退订密钥 Secret 读取加缓存与旧键只读兼容；验证码满额淘汰按最旧且保留本 key 有效码。
- 【小】抽卡同意口径、统计与权限细节收尾；后端测试全部通过。

## 0.0.60（2027-01-01）· 180 项问题总表收尾（晚安计划 + 抽卡翻信）
- 【高】安全与稳定性修复：
  - 候补验证码改为服务端随机令牌绑定 IP、一次性消费、取码/登记均限流；SVG 改为笔画路径绘制不再可被明文读取。
  - 报名/睡前信验证码邮件对墙名做 HTML 转义（通知模板改 `[[${wall}]]` 并在 `notification.yaml` 声明变量）；同邮箱最多保留 2 个有效码并加 5 次失败锁定 10 分钟，发信日志对验证码脱敏。
  - 只读「晚安计划查看」角色收回退订名单、候补名单、失败队列、信件全文/预览与测试发信权限，统一归管理角色；设置读取继续只回显掩码。
  - SMTP 发信强制 STARTTLS 校验（TLS 模式 `starttls.required=true`），收件地址严格按单个地址解析，拒绝逗号/分号注入。
  - 发信台授权码至少 8 位、主机与端口格式校验，修改授权码后旧会话全部失效并新增服务端退出登录。
- 【中】发信与抽卡稳定性：
  - 抽卡限流窗口修复 60 秒后永久失效；记录接口异常返回结构化 500 并释放 nonce；卡池仅收录已确认公开且同意交换的报名，本人查询可查看自己的卡片。
  - 抽卡设置读取失败不再回退默认额度；管理补丁只接受白名单键；客户端 IP 解析统一复用晚安主模块实现（可信代理与 IPv6 规范化一致）。
  - 发信前校验主题/正文非空；分发计划逐封发送前复检退订；预览缓存加版本号防止旧池写回；空收发件日志与容量分片上传补分片数与总量上限（防灌盘）。
  - 定时任务错时护栏（超过 10 分钟不补跑）、状态写回重取最新对象避免覆盖并发修改、异常中断停用防重复投递。
  - 登录失败锁定、限流表、会话表满时按过期/最旧淘汰，不再整表清空误伤已有锁定；邮箱用量统计去重。
- 【小】CSV 公式注入防护覆盖前导空白/制表符；退订页内联 JSON 转义 `<`、`>` 与行分隔符；验证码/统计/MCP 等全量查询收敛为流式与索引查询；版本号 `0.0.59` → `0.0.60`。

## 0.0.59（2026-12-31）· 抽卡翻信并入晚安计划 + 安全加固
- 【大】原 `plugin-cardflip` 抽卡翻信整体并入本插件，独立 `PluginCardFlip` 插件停用后可完全卸载：
  - 后端 `run.halo.cardflip`（抽卡路由/公开上报/管理端点/抽卡存储/统计存储/设置）随本插件加载，组件索引自动登记；抽卡公开接口迁至 `/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/records` 与 `.../my-card`；静态资源继续由 `/cardflip/**` 提供，主题 `page_cardflip.html` 无需改动。
  - 抽卡设置改存本插件 `plugin-goodnight-configmap` 的独立分组 `cardflip_basic` / `cardflip_copy`，不触碰晚安 `basic` 配置；升级启动时自动把旧 `plugin-cardflip-configmap` 的 `basic`/`copy` 复制到新键（只补空键、不覆盖，失败不影响晚安主流程）。抽卡记录 `cardflip-draw-records`、累计统计 `cardflip-draw-stats` 名称保持不变，历史数据零迁移。
  - 后台「抽卡」管理页（统计与计数、抽卡设置、前台文案）并入本插件控制台路由 `/cardflip`，使用 `plugin:goodnight:manage` 权限；`roleTemplate.yaml` 增加匿名抽卡上报权限与管理员抽卡管理端点权限，原生设置页保留「抽卡翻信」引导入口。
  - 保留安全修复：匿名调试路由与 GET 写副作用下线、抽卡上报走 POST + nonce 幂等 + IP 限流、卡池不返回报名 UUID、抽卡记录读失败不按空表回写；新增首次安装 ConfigMap 不存在时按空/初始化处理（仅忽略 `ExtensionNotFoundException`，其它读取错误继续向上传播）。
- 【中】安全加固：退订密钥留空自动生成并保存至 Halo Secret（移除源码硬编码兜底，读取失败 fail-closed）；只读 view 角色收回设置读取、PII 导出、邮箱明细与测试发信等权限；后台设置接口对 `smtp.password`、`unsubscribeSecret` 掩码处理且保存掩码时不覆盖原值；`listAll` 适配 Halo 2.28 排序告警。
- 【小】测试与验证：新增 `CardFlipRouterTest`（合并后修正前缀后 4 项全过）与 `GoodnightSecretStoreTest`，全量单测通过；本地 QA 18092 实测 0.0.58 → 0.0.59 升级、旧设置迁移、晚安 `basic` 零改动、抽卡上报/幂等/重复卡/统计接口、卸载旧插件后抽卡功能与数据保留均通过。
- 【中】第 3 批安全与稳定性修复（goodnight+cardflip）：
  - 定时发信 reconcile 带 6h10m 超时，`sending` 卡死阈值放宽到 8 小时；发信锁改为一次性 token 并跨插件重载共享（进程级静态持有者），只有锁持有者能释放；reconcile 遇到非致命异常改为 1 分钟后重试而非永久停用，OOM 仍立即停用拦截。
  - 抽卡卡 id 改为按报名实体 name 的 SHA-256 稳定派生（`gn-exchange-<16位hex>`）并按创建时间+实体名稳定排序，新增/删除报名或重启后图鉴与记录不再错位；`my-card` 改为按 `spec.email` 索引查询，只加载目标报名者的数据；前端状态接口失败时 fail-closed（不再视为不限次），localStorage 不可用时设备标识进程内固定。
  - 退订/申请等公开流程统一 fail-closed 配置读取、统一提示文案防枚举；IP 归属地改 HTTPS 并限制响应大小；公开配置接口补限流。
  - 外置正文存储（HALO-037 剩余）：增加目录配额（最多 512 个文件 / 256MB），超限明确拒绝新写入且不删除已有文件；写入时顺带清理超过 1 小时的中断遗留 `.tmp` 文件。
  - 全量查询收敛（HALO-025 剩余）：公开配置名额/各校人数改用 `countBy` 计数；后台发信统计改双表流式累计；评价明细分页改为流式过滤计数 + `skip/take`；MCP 只读工具支持按学校/邮箱索引查询并只取 limit 条，统计类工具改流式累计；IP 限流注册表增加 2000 上限与过期清理，防止被大量 IP 撑爆内存。

## 0.0.58（2026-12-31）· 邮箱清理支持 Halo 系统邮箱、邮件明细查看与勾选自选删除、IMAP 类加载器冲突修复
- 【中】修复后台「定时发信」保存任务（尤其第五晚约 9.5MB 星夜版 HTML）「保存任务」按钮一直转圈：
  - 根因（本地 8090 真实接口压测证实）：`createLetter` 保存后原样返回 `hydrate` 还原后的完整正文（单封 9.5MB 任务 `POST /letters` 响应体实测 9,493,174 字节），随后前端 `saveOneLetter` 又 `await fetchLetters()` 阻塞刷新，`GET /letters` 对所有任务逐个 `hydrateSafe` 返回全量正文（3 个 9.5MB 任务实测响应 28,479,406 字节）；三封任务仅保存+刷新就要在网络里来回搬运近 40MB 数据，叠加分片上传/保存 axios 默认 `timeout: 0`（无限等待）与无进度提示，在上行带宽小或网络抖动时长时间甚至永久转圈。
  - 后端：`GET /letters`（`listLetters`）改为轻量视图 `toLetterView(l, false)`，不 `hydrate`，正文保留 `gnbody:` 引用直接返回；新增 `GET /letters/-/detail?name=...`（`getLetterDetail`）按需读取单条任务并用 `bodyStore.resolveBody` 还原正文（不改动原 CRD 对象），`roleTemplate.yaml` view 角色补 `letters/-/detail` get 权限；`createLetter` 只返回 `LetterCreatedView(name)`（几十字节），删除不再使用的 `LetterSavedView`；`GoodnightLetterBodyStore` 新增非侵入 `resolveBody(String)`。
  - 前端：`fetchLetters` 改用轻量列表并保留本地已加载/编辑中的非引用正文，`toggleTask` 展开时与刷新后自动对展开项调 `getLetterDetail` 懒加载正文（只填本地仍为 `gnbody:` 的槽位，绝不覆盖用户输入；未加载完成直接保存也会提交原 `gnbody:` 引用保住原正文）；`saveOneLetter` 保存成功后直接本地保留正文与展开状态并立即停 loading，全量刷新改后台非阻塞 `void fetchLetters()`；并发守卫防重复提交，按钮文案实时显示 `准备中 / 上传正文 x/y / 保存中`；正文仍为引用时显示「点击重新加载」提示。
  - 超时与重试：`listLetters`（60s）、`getLetterDetail`（90s）、`saveLetter`（60s）显式设置超时；分片上传 `init`（60s）、每片（60s，最多 3 次自动重试，4xx 非 408 不重试，间隔 500ms/1000ms）、`finish`（120s），不再出现无超时的无限等待。新增 `列表轻量视图保留引用而详情还原且不污染原对象` 测试，`CI=true ./gradlew build` 全量 140 个测试全过。
  - 线上实测与日志根因追查（已彻底定位并上线修复）：用户安装新版后分片进度到 `上传正文 13/13` 卡住、线上全站打不开。通过宝塔 MCP 登录服务器取证：nginx 访问日志显示 13 片分片在 `03:30:08~03:30:14` 全部 200 成功，随后 `finish` 请求进入后端，`03:30:45` 抛出 `OutOfMemoryError: Java heap space`（线程 `dElastic` 上运行 `finishBodyUpload`），紧接着 **`reactor-http-epoll-1`（8080 监听 acceptor）被未捕获的 OOM 杀死**（容器 JVM 参数原为 `-Xmx256m`），导致 JVM 进程仍在运行（`OOMKilled=false`）但端口只积压不响应（Recv-Q=110）、Docker `restart: on-failure:3` 不会重启。进一步发现 `/proc/meminfo` 中 `HugePages_Total=1171`（每个 2MB，共 **2.34GB**）且全部空闲未被任何进程使用，把 3.8GB 物理内存锁得只剩约 180MB 可用、Swap 占用 2GB。
    - 代码根治：`finishBodyUpload` 改为纯流式拼接分片文件（固定 64KB 缓冲）→ 读前 600 字符判断 HTML（非 HTML 走流式逐行 `<p>` 转换）→ `GoodnightLetterBodyStore.storeFile(Path)` 流式算 SHA-256 原子落盘，全程不拼全量 StringBuilder、不往内存缓存写大字符串；`CACHE_CAPACITY` 由 32 降为 4。本地实测 10,080,049 字符 13 片合并 `finish` 783ms、哈希与字符长度及落盘字节与原正文完全一致（含纯文本分支），全量 141 测试通过。
    - 服务器环境修复：用特权容器 `echo 0 > /proc/sys/vm/nr_hugepages` 释放全部 1171 个闲置大页并写 `/etc/sysctl.d/99-halo-nr-hugepages.conf` 固化，可用物理内存从 ~200MB 恢复到 **2.4GB**；`/www/dk_project/dk_app/halo/nucma/docker-compose.yml` 的 `JVM_OPTS` 改为 `-Xmx1024m -Xms256m -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:+ExitOnOutOfMemoryError`（万一再发生致命 OOM 立即退出 JVM 交给 Docker 自动拉起，不再留僵尸假死），`restart` 改为 `unless-stopped`。已上传新 jar 替换线上 `PluginGoodnight-0.0.58.jar` 并 `docker compose up -d` 重建容器（原 compose 与旧 jar 已备份为 `.bak-oomfix-20261231` 和 `.bak-20261231-oomfix`）。验证线上 `STARTED` 正常、公网首页与 `/goodnightstar` 均 200。
- 【大】邮件明细查看与自选删除（满足「亲眼确认检测到哪些信、选哪封删哪封、删后复核」）：
  - 后端 `MailboxCleanupService` 新增 `listMessages` / `listMessagesSync`：以 `Folder.READ_ONLY` 打开目标文件夹（不打 \Seen 已读标记），只扫描垃圾箱/已发送白名单，按 `FetchProfile`（ENVELOPE/SIZE/INTERNALDATE + `UIDFolder.FetchProfileItem.UID`）一次批量预取并缓存全部邮件 UID（避免逐封 `getUID` 未缓存时逐封发 `FETCH n (UID)` 造成数千次网络往返拖垮列表），读取 `uid/uidValidity/subject/from/to/date/sizeBytes`，同时返回整个邮箱配额总占用 `usedBytes/limitBytes` 与可清理合计 `totalCount/totalBytes/trashCount/sentCount`，支持 `oldest/largest/newest` 排序与 20~500 条显示上限（`truncated` 标记）；整段 IMAP 走 `callWithPluginLoader` 切插件类加载器。
  - 新增 `deleteSelectedMessages`：单次最多 500 封并按 `folder+uid` 去重；先按 `imap.getMessagesByUID(long[])` 批量定位所选 UID 并批量预取 SIZE（避免逐封 `getMessageByUID` 多轮往返），**服务端删除前再次校验文件夹 `isTrashOrJunk || isSent`**（伪造 INBOX 请求直接安全拦截计入 `rejected`），并核对文件夹 `UIDVALIDITY` 与列表拉取时一致（列表项新增 `uidValidity`、删除 key 新增可选 `uidValidity`，前端勾选删除自动携带；若两次连接间服务器重建索引导致 `UIDVALIDITY` 变化则跳过该批邮件并提示重新拉取，防止旧 UID 误删另一封邮件）；每 50 封一批 `setFlags(DELETED)` + `expunge(batch)`，失败批次不累加计数并停止该文件夹后续批次，其余批次与尾批正常处理；完成后重新 `readQuota` 重算邮箱占用并同步刷新内存 `statuses`，返回 `deleted/notFound/rejected/freedBytes/usedBytesAfter/logs`。
  - `GoodnightAdminEndpoint` 新增 `GET /mailbox/messages`（参数 `accountId/limit/sort`）与 `POST /mailbox/delete`（body `{accountId, items:[{folder,uid}]}`）；`roleTemplate.yaml` view 角色补 `mailbox/messages` get（manage 继承 view）、manage 角色补 `mailbox/delete` create。
  - 前端每行邮箱新增「查看/选删邮件」展开面板：邮箱切换 pills、排序/显示条数下拉、「重新从服务器拉取」、邮箱总占用 vs 可清理合计对比卡片、全选/单选（点整行可勾选）、每封显示文件夹标签+大小+时间+主题+收件人/发件人（滚动列表最高 460px 适配移动端）；「彻底删除所选」带二次确认（显示封数与估算体积），完成后 Toast + 绿色核对横幅 + 删除明细日志 + **自动重新从服务器拉取列表（已删邮件从列表与勾选里同步消失）** + 刷新上方容量状态。
  - 测试：新增 `MailboxDetailAndDeleteTest` 内置支持 `UIDPLUS/QUOTA` 的内存 IMAP 服务器（4 个文件夹含收件箱/草稿箱）：验证列表只出垃圾/已发送共 5 封且 UID/大小/排序准确、按所选 2 封跨文件夹删除后重拉列表只剩 3 封且收件箱/草稿原封不动、伪造 `INBOX` 删除被安全拦截且未知 UID 计入 `notFound`；复查后补 305 封大批量下不出现单封 `FETCH n (UID)` 指令的性能断言、以及 `UIDVALIDITY` 变化时自选删除安全跳过不误删的用例。`CI=true ./gradlew build` 全量测试通过，`vue-tsc` 无新增错误；本地 Halo 8090 加载 0.0.58，CDP 自动化完整点击「查看明细 → 勾选两封 → 弹窗确定 → 列表由 5 变 3 且绿色核对横幅出现」并实拍 PC/移动端截图（截图核对修掉 `formatMb` 重复 MB 与移动端 min-width 撑宽问题）。
- 【小】第三轮复查收尾（提示准确性与清理路径细节）：
  - 拆出无前缀的 `friendlyReason(Throwable)`（遍历 cause 链识别 `AuthenticationFailedException` 与 `TimeoutException`），修复 `errorDeleteResult` 拼接产生「删除失败：检查失败：…」双前缀、以及 Reactor 包裹的 `TimeoutException` 因只判外层 `error instanceof TimeoutException` 而回退成英文原文的问题；列表侧 `friendlyError` 统一返回中文「检查超时」或「检查失败：<原因>」。`errorDeleteResult` 改包内可见并新增单测覆盖。
  - 自选删除部分成功但 `failed > 0` 时主 `message` 也写明「另有 N 封未确认删除成功」，不再只藏在下方日志列表里。
  - 前端 `doDeleteSelected` / `loadMailboxMessages` catch 区分 403（明确提示缺少晚安计划管理/查看权限）与 axios 超时 `ECONNABORTED`（提示后台可能仍在执行删除、不要立即反复重试并给出持久横幅警示）。
  - 自动/手动清理到 200MB 的 `cleanFolder` 批量 `FetchProfile` 补 `IMAPFolder.FetchProfileItem.INTERNALDATE`，避免 Date 头缺失/异常的邮件在 `messageTime` 回退 `getReceivedDate()` 时逐封触发 `FETCH INTERNALDATE`。
- 【中】第二轮复查加固自选删除的结果真实性、部分失败隔离与列表防重：
  - 单文件夹隔离与闭合结账：拆出 `deleteInOneFolder` + `FolderOutcome`，每个文件夹独立 `try/catch/finally` 与计数，文件夹级 SELECT/READ_WRITE 异常不再向外抛成 `errorDeleteResult(deleted=0)` 而掩盖其他文件夹已删成果；单文件夹内按「总数 − 已删 − 已确认不存在 − 索引变化跳过 − 非白名单拒绝 = 未完成 `failed`」闭合对账，`getMessageByUID` 读取异常与连接关闭中断不再误计入 `notFound`，未删成的剩余封数在日志与汇总 message 如实披露。
  - 超时与文案诚实性：后端自选删除外层超时 150s → 280s（前端 axios 160s → 290s），`errorDeleteResult` 识别 `TimeoutException` 时明确提示「后台可能仍在完成已开始的删除，请先重新拉取核对」而不是断言删除失败；移除后端未做列表重拉就写的「下方列表已重新从服务器拉取核对」。前端 `loadMailboxMessages` 返回 `boolean` 并维护 `mailboxMsgLoadError` 行内提示，`doDeleteSelected` 重拉成功后按最新服务器列表里是否仍存在本次 `folder+uid` 生成绿色/红色核对结论（重拉失败或仍有残留则不亮绿横幅），`res.deleted > 0` 时先本地剔除本次提交项防误勾。
  - 列表防重与日期容错：`collectFolderMessages` 按 `folder\nuid` 集合去重避免潜在重复 `:key` 或重复计数；`formatDetailDate` 对异常极端日期容错返回空字符串而不再导致整封邮件被跳过。新增 `oneFolderFailureDoesNotDiscardSuccessfulDeletesInOtherFolders` 测试（模拟排在前面的「已发送」SELECT 失败、后面「Trash」仍删 2 封且如实计数与披露 1 封未完成），全量 138 个测试通过。
- 【中】线上实测修复 IMAP `StreamProvider not a subtype`：手动/定时检查报「检查失败：jakarta.mail.util.StreamProvider: org.eclipse.angus.mail.util.MailStreamProvider not a subtype」。根因是 `MailboxCleanupService` 在 `boundedElastic` / 定时调度线程上直接 `Session.getInstance` + `getStore`，jakarta.mail 的 `ServiceLoader` 按线程 TCCL 找到了 Halo 主程序（或其他插件）类加载器里的 angus-mail `MailStreamProvider`，与插件类加载器内的 `jakarta.mail.util.StreamProvider` 类型不一致（根因是 `ServiceConfigurationError`，外层包成 `IllegalStateException: Cannot load interface jakarta.mail.util.StreamProvider`）。SMTP 发信此前已在 `SmtpMailService.withPluginLoader` 下运行所以未踩坑。现将 `checkAndClean`（`runAccounts` 手动/定时与 `prepareSendBlocking` 发信前共用的唯一入口）整段包进 `withPluginLoader`（原子引用返回结果，外层捕获 `Throwable` 兜底为 `failedStatus`，`finally` 恢复原 TCCL）。新增回归测试用隔离 `URLClassLoader` 再加载一套 `jakarta.mail`/`angus-mail` 类并设为当前线程 TCCL，前置断言直接复现 `not a subtype`，再验证修复后该报错消失且线程 TCCL 被完整还原。
- 【中】修复「线上走 Halo『系统 → 邮件』配置发信时后台看不到手动清理入口、自动/手动清理与群发保护都不生效」：Halo 系统邮件配置存在 Secret `notifier-setting-secret` 的 `default-email-notifier.json`（`HaloMailService` 读取同一配置）。`MailboxCleanupService` 注入 `ReactiveExtensionClient` 读取该 Secret 解析出固定 id `halo-system`、label「Halo 系统邮箱」的清理账号（IMAP 走 993 SSL，`resolveImapHost` 自动推导主机）；定时/全量手动检查把 Halo 系统邮箱放在第一位并始终纳入（不受 `smtpEnabled` 开关限制），与 GN 独立邮箱按邮箱地址去重；手动单账号支持传 `halo-system` 或该邮箱地址；`GET /mailbox/status` 改用 `viewAsync()`，已配置 Halo 系统邮箱但尚未检查时自动补一行「未检查」占位，保证按钮立即可见。
- 【中】Halo 系统邮箱发信链路接入容量保护与大邮件超时放宽：`HaloMailService.send`（晚安信回退通道、补发、报名回执、验证码、后台测试信共用）发信前调 `prepareSend`、成功后 `noteSent`；估算 ≥2MB 的邮件 `mail.smtp.timeout` / `mail.smtp.writetimeout` 从 10s 放宽到 60s，整体超时从 25s 放宽到 150s，避免最后一晚 10MB 大邮件在 Halo 通道超时失败。
- 【中】后台「设置 → 发信邮箱」把「邮箱容量自动清理」卡片移到该页**最顶部**并移出 `v-if="settings.smtpEnabled"`，关闭独立发信开关也直接显示；标题改为「邮箱容量自动清理（含 Halo 系统邮箱）」，Halo 行标注「来自 Halo 邮件设置」，提示文案更新为覆盖范围/自动清理/群发保护/手动清理四条；前端 `mailboxRows` 的 `checked` 改为按 `checkedAt` 非空判断并同时按 `accountId` 和 `username` 去重，避免占位行误显示为 0MB。
- 【中】复查修复补发外层超时与内层大邮件超时不一致：补发单封 `sendOneForResend` 原外层 45s、补发流水线 `buildSendFlux` 原外层 60s，均短于大邮件「发信前清理最坏 90s + SMTP 150s」预算，且 `Mono.fromCallable` 被取消时底层 `Transport.send` 不会中断，会导致大邮件补发被提前判失败并触发连续失败熔断、人工重发造成重复邮件。现统一为 `GoodnightMailService.RESEND_SINGLE_TIMEOUT = 260s`，确保内层超时先干净返回。
- 【小】测试与验证：新增 Halo Secret JSON 解析（含 `enabled=false` 时读 `email` 包裹层、`enable=false` 拒绝、字段不全拒绝）、`viewAsync` 在 `smtpEnabled=false` 下返回 Halo 占位行、无邮箱时 `runOnce` 正常结束等单测，并新增 `HaloMailServiceTest` 内嵌最小 SMTP 服务器真实投递用例（普通邮件与约 2.5MB 估算大邮件均真实完成 SMTP 会话，且按顺序触发 `prepareSend` 与 `noteSent`）；三处版本号升 0.0.58，`./gradlew build` 全量测试通过，`vue-tsc` 无新增错误（仅剩历史无关 `onUploadLetterBody` 未使用提示）。本地 Halo 8090 装入 0.0.57，真实接口 `/mailbox/status` 从本地已有 `notifier-setting-secret` 读出系统邮箱，CDP 在 `smtpEnabled=false` 下实拍 PC/移动端确认卡片置顶与按钮可见。

## 0.0.56（2026-12-31）· 发信邮箱容量自动清理、手动清理与群发大邮件容量保护
- 【大】新增 `MailboxCleanupService`：对所有启用且配置完整的独立 SMTP 发信邮箱，通过 IMAP 定时（启动 60 秒后首次、之后每 6 小时）检查容量；优先读 `QuotaAwareStore` 的 STORAGE 配额（KB × 1024），不支持时回退遍历文件夹按 `FetchProfile.Item.SIZE` 求和（默认上限 1GB）。占用超过 900 MB 时按时间从旧到新在「已删除/垃圾箱」类（`\Trash`/`\Junk` 属性或标准名）与「已发送」类（`\Sent` 或标准名）文件夹里打 `\Deleted` 标记并立即 `expunge` 彻底删除，直到降到 200 MB 以下；收件箱与草稿箱不动。只匹配标准文件夹名（含层级末段）避免误删自建文件夹；按时间预计算排序；每 50 封一批删除，单账号单次上限 4000 封；每账号独立锁串行，避免并发操作同一邮箱。`GoodnightPlugin.start()/stop()` 负责启动与释放定时任务。
- 【中】配合晚安计划群发的大邮件容量保护：`SmtpMailService.sendOne` 在发信前调用 `prepareSend`、成功后 `noteSent` 累加估算占用（估算 <256KB 的小邮件跳过）；当预计加上本封达到 800 MB（`SEND_CLEAN_TRIGGER_BYTES`）时提前连 IMAP 读真实占用并清理到 200 MB 以下再发下一封，解决 10 MB × 150 份超 1 GB 邮箱容量的问题。IMAP 失败退避 10 分钟、检查整体超时 90 秒且不阻断发信；清理结果回写后台状态。
- 【中】SMTP 大邮件超时放宽：估算 ≥2MB 的邮件 `mail.smtp.timeout` / `mail.smtp.writetimeout` 从 10 秒放宽到 60 秒，整体投递超时从 25 秒放宽到 150 秒（`LARGE_SEND_TIMEOUT`），降低 10 MB 大正文被误判超时失败、需人工补发的概率。
- 【中】后台「设置 → 发信邮箱」新增「邮箱容量自动清理」卡片与接口：新增 `GET /mailbox/status`、`POST /mailbox/cleanup`（支持 `{accountId, force}`，手动单账号不受 `smtpEnabled` 开关限制；账号不存在/停用/字段不全时在列表显示明确原因）；`StatusView` 带 `running/currentAccount/thresholdBytes/targetBytes/lastRunAt/accounts`。前端展示进度条、上次清理封数与明细日志、正在处理账号标识，每行「清理到 200MB」带二次确认并 2 秒轮询刷新；`roleTemplate.yaml` 补 view 角色 `mailbox/status` get、manage 角色 `mailbox/cleanup` create 权限。
- 【小】测试与构建：新增 `MailboxCleanupServiceTest` 与 `SmtpMailServiceTest` 估算用例；`./gradlew build` 与全量测试通过，`pnpm typecheck` 仅剩历史无关告警；本地 Halo 部署验证插件启动与接口返回，后台界面 PC/移动端截图检查通过（本地无真实邮箱授权码，未做真实 IMAP 删除实测）。

## 0.0.55（2026-12-31）· 评价表单内嵌字体覆盖「万家」等新文案，默认配置同步第五晚「万家」
- 【中】活动评价页第五晚改「万家」后 ZB / JL 字体子集缺「万、家、灯、火、起、点、亮、！、到、走」等字导致字形回退：`_build_fifth_night_form_v7.py` 把默认配置全部文案字符并入 `zb_chars` / `jl_chars` 重新生成 `evaluation-form.html`（ZB 303 字 / 156,448 字节，JL 444 字 / 96,536 字节，HTML 433,638 字节），线上配置所有渲染字符均已有对应字形。
- 【小】模板与 `EvaluationFormConfig` 默认值同步第五晚「万家 / 万家灯火 / 一起点亮！」与首屏引导语「今晚走到「万家」…」，`DEFAULT_CONFIG` 补 `receiptTag / receiptTitle`；已保存的 ConfigMap 配置不覆盖、不迁移；0.0.54 分片上传等能力不变。

## 0.0.54（2026-12-31）· 大正文改分片上传，修复第五晚/大文件保存触发 10MB 上限与 nginx 502
- 【中】新增大正文分片上传接口 `POST /letter-bodies/-/upload/init|chunk|finish`：后台保存或启停任务时，超过 30 万字符的正文自动切成约 80 万字符分片上传，服务端合并、按原逻辑解析并写入 `goodnight-bodies` 外置存储，返回 `gnbody:<hash>` 引用写回 `letters[].body`；任务保存 JSON 仅几百字节，不再受 Halo 10MB 请求缓冲上限及 nginx 502 影响。`GoodnightLetterBodyStore` 新增 `store(String)`；`roleTemplate.yaml` 管理角色补三个端点权限。
- 【中】前端 `uploadLetterBodyChunked` + `prepareTaskSavePayload`：`saveOneLetter / toggleLetterEnabled / onUploadLetterBody` 三条保存路径统一在保存前处理大正文，同一份正文按指纹缓存正文引用，重复保存/启停不重复上传；分片合并后自动清理临时目录，24 小时前残留自动清理。
- 【小】本地验证：第五晚星夜版 10,080,179 字符 → 13 片（单片约 800KB）合并耗时约 1 秒，任务保存请求 521 字节，回读正文与源文件逐字符一致；第四晚纯文字版 14,734,749 字符 → 19 片成功；`./gradlew build` 成功，`pnpm typecheck` 仅剩历史无关告警。

## 0.0.53（2026-12-30）· 修复大正文保存任务报 500（正文重复提交超 10MB 请求上限）
- 【中】修复图片版第四晚（`第四晚-勇气-浅紫版.html`，6,098,786 字节 / 5.8MB）保存任务失败：`taskSavePayload` 原先同时在任务级 `body` 与 `letters[0].body` 发送两份正文，使保存请求约 12.2MB，超过 Halo WebFlux 10,485,760 字节缓冲上限触发 `DataBufferLimitException` 返回 500；第三晚（4.5MB×2≈9.0MB）未超限所以能保存。现存在启用信时任务级 `body` 传空，由后端沿用第一封信正文，请求体减半。
- 【小】本地验证：复现原请求 500 并抓到 `Exceeded limit on max bytes to buffer : 10485760`；修复后保存第四晚 200，CRD 正文外置为 `gnbody:` 引用、列表读回首封信正文 6,098,658 字符与源文件一致；`pnpm build` 成功，`pnpm typecheck` 仅剩历史无关告警。单份正文超过约 9.5MB（如 14.7MB 纯文字版）仍受 10MB 单次请求上限约束，另行支持分片上传才可解决。

## 0.0.52（2026-12-29）· 评价分组封存/删除、评语题放最后且选填、下拉与感谢页优化
- 【中】评价分组：新增 `EvaluationGroupConfig` / `EvaluationGroupStore`（ConfigMap `evaluationGroups` 键，初始组 `g1`，`normalize()` 保证至少一个未封存组）与 `Evaluation.spec.groupId`；后台 `GET /evaluation/groups`、`POST /evaluation/groups/seal`（封存当前组并自动开新组）、`POST /evaluation/groups/delete`（当前组清空评价保留分组，已封存组连同记录删除），`analytics / list / export.csv` 支持 `group` 参数；填写次数上限改为按当前组统计，`limitMax=0` 表示不限制。
- 【中】公开表单新增 `GET .../evaluation-form/status?deviceId=`，提交回执带 `groupId`；评语题（原 04）移到表单最后（题号 05）并改为选填，原意愿题提前为 04，进度条与提交校验只计 4 道必答题，后端 `validate` 允许空评语（仅校验长度上限，空评语在综合分中按短评 2 分计）；空评语时感谢页/回执隐藏引用块与“想说的话”行。
- 【中】提交成功改为全屏感谢页（“祝你 2027 年，事事顺遂”），移除“再写一封/返回修改”，提交后锁定表单；已提交且达到上限时重新打开页面直接还原已收讫状态；感谢页标题/页脚与评语改为系统楷体栈，修复手写字体字形怪异与用户输入缺字混字体问题；04 题署名一行、字数统计移到输入框上方。
- 【小】后台「活动评价」：分组栏（当前组/已封存组切换、删除本组/删除该封存组二次确认）、筛选与限制方式下拉统一 `GnSelect`（支持 `disabled / clearable` 与 aria 属性）、补充综合分数计算与意愿分布说明、“重新统计”更名“重算分数”、最新摘选过滤空评语、明细表/详情空评语显示“（未填写评语）”；`roleTemplate.yaml` 补分组与状态接口权限。
- 【小】验证：`./gradlew build` 成功，`pnpm typecheck` 仅剩历史无关告警；本地 Halo 实测空评语提交 200（评语分项 2 分，综合分 87.8；长评语 5 分、90.8）、限次 0 不限制、封存/删除分组、状态接口与表单页面顺序（04 意愿 → 05 评语选填，进度 /4）均通过，测试数据已清理。

## 0.0.51（2026-12-28）· 活动评价子系统上线，评价表单后台可改
- 【中】新增「活动评价」：独立 CRD `Evaluation`（`goodnight.plugin.halo.run/v1alpha1`，含 `spec.rating/night/next/createdAt` 索引）+ 匿名公开提交接口 `POST /apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/evaluations`（每 IP 每分钟 3 次限流、IP 省市归属、服务端综合分 0–100）；后台「晚安 → 活动评价」页签含综合分 KPI、星级/意愿/夜晚/瞬间/温度词分布、每日趋势、最新评语、筛选分页详情、CSV 导出与删除。
- 【中】评价表单配置化：文案（36 项）、五晚标签、瞬间标签、温度词、星级标签、意愿选项与上限存插件 ConfigMap `evaluationForm` 键，后台「活动评价 → 表单配置」可改、可增删、可恢复默认，保存后公开表单与评分规则即时生效；`EvaluationFormConfig.normalize()` 做范围与默认值兜底。
- 【中】公开评价短网址 `/goodnightstar`（含 `/goodnightstar/`），通过插件内 `RouterFunction` 映射到 `evaluation-form.html`；`GET .../evaluation-form`、`GET .../evaluation-form/page` 公开只读。
- 【小】后台端点统一走单数 `/evaluation/*`（`analytics` / `list` / `- /export.csv` / `{name}` / `form` / `form/reset`），避开与 CRD 复数 `evaluations` 的核心路由冲突；`roleTemplate.yaml` 增补 anonymous / view / manage 对应权限。
- 【小】`./gradlew build` 全绿；`*影响面：后台晚安模块新增「活动评价」页签；前台新增 /goodnightstar；新增 Evaluation CRD 与 ConfigMap evaluationForm 键；其余报名/发信/信件/候补/退订功能不受影响。*`

## 0.0.50（2026-12-28）· 合入 cqxql 0.0.48 / 0.0.49 全套真功能并走完整双端发版
- 【中】合入 cqxql `cqxql-0.0.49` 主线：失败补发与全局发信互斥锁、三通道防双发、逐封即时落库、统一 3–5 秒间隔、大正文外置防 OOM（`GoodnightLetterBodyStore`）、定时防重护栏与手动勾选补发；完整保留 `0.0.47` 主线 MCP 17 工具、Halo 系统邮箱发信、主题净化、预览缓存、报名提速、验证码快速返回、退订状态页与上传不限 3MB。
- 【小】全局发信锁释放改为 `doOnTerminate` + `doOnCancel`，消除 `block()` 返回与 `doFinally` 释放之间的时序竞态；`./gradlew build` 全绿（119 测试）。
- 【小】生产曾实装 `0.0.49`，按不降级原则沿主线序列升 `0.0.49 → 0.0.50`，避免版本号回退与制品覆盖。

## 0.0.49（2026-12-28）· 大正文外置防 OOM、定时防重护栏与手动勾选补发（基于 0.0.48）
- 【高】根治巨型信件 CRD 触发 R2DBC `ExtensionStore.toString()` OOM 与状态写不回：新增 `GoodnightLetterBodyStore`，超过 64KB 的正文按 SHA-256 哈希外置为 `<workdir>/goodnight-bodies/<hash>.txt` 文件（`.tmp` 原子落盘、同内容哈希去重），CRD `spec.mailBody` 与 `spec.letters[].body` 只存 71 字符引用 `gnbody:<hash>`；读取、预览、测试、分配方案、手动/定时发送、补发与后台详情返回前全链路自动还原（hydrate），MCP 写入与上传正文同样先外置再入库。插件启动 12 秒后自动扫描迁移线上遗留大正文行（失败自动重试 5 次，只瘦身正文，不改 `enabled/sent/sendAt`，绝不发信）。
- 【高】定时防重与异常护栏：`GoodnightLetterReconciler` 顶层捕获 `Throwable`（含 `OutOfMemoryError`）返回 `doNotRetry`，彻底阻断 Halo 框架秒级重入队死循环；错过 `sendAt` 超 10 分钟且非锁冲突重试的遗留任务不再自动补跑，置 `enabled=false`、保持 `sent=false` 并写明暂停原因（不刷新 `lastRunAt`），保留手动立即发送；`lastRunAt >= sendAt` 防重；卡死 `sending=true` 超 90 分钟自动恢复停用；每次写库前先外置正文，线上 7.77MB 巨行第一次更新即瘦身。手动发送全程 `sendingSince` 计时。
- 【高】手动勾选补发与统计去重：`/failures` 支持 `includeAll=true`（`findAllPool` 提供全部未退订有效邮箱报名者，排除退订与无效邮箱）；补发前端新增「仅失败名单 / 从全部报名者中手动勾选」切换，全池模式默认 **0 勾选** 防误全量重发；`prepare` 按显式传入的 `emails` 全池取目标并仍复用原任务信件排版、分配游标与 `resendSubject`，只走独立 SMTP / Halo 系统邮箱，3～5 秒随机间隔与 3 连败熔断保持不变。发信统计的「成功人数 / 各校成功数」改为按邮箱去重（避免重复投递记录把成功数放大）。任务名不存在时 `/failures` 返回空视图对象而非空响应体。
- 【小】兼容与存储目录：`Signup`、`SendRecord`、`Unsubscribe` 及 `GoodnightLetter` 信件列表结构零改动，`GoodnightLetter.Status` 仅新增可选字段 `sendingSince`；cardflip 只读 `letters.size()` 与 `Signup.spec.wish`，对外置引用完全透明。外置目录按 `halo.work-dir`（配置/系统属性/环境变量）→ 插件 jar 所在 `plugins` 目录反推（线上解析为 `/root/.halo2/goodnight-bodies`）→ `user.home/.halo2` 顺序定位。
- 【小】验证：`gradlew test jar` 119 个测试全绿（新增 `GoodnightBodyStoreAndRecoveryTest` 7 项覆盖哈希往返、OOM 拦截、错时暂停、卡死恢复与手动全池补发）；本地 Halo 实测 `PluginGoodnight 0.0.49` 与 `PluginCardFlip 1.2.1` 同时 `STARTED`，300KB 大正文 CRD 缩为 71 字符引用且预览/详情逐字还原，模拟线上 4 小时前逾期未发的 300KB 遗留行在约 10 秒内自动瘦身为引用并停用（`sent=false`），全程 0 封外部邮件、0 次 OOM。

## 0.0.48（2026-12-27）· 发信失败补发与防重复发送根因修复（基于 0.0.47）
- 【中】基于 `0.0.47`（`origin/main` `071191a`）完整保留 `0.0.38`～`0.0.47` 全部功能（报名查改与回执、验证码与邮箱核验、Halo 系统邮箱发信、MCP 17 工具、主题净化与预览缓存、上传正文不限 3MB 等），新增「发信失败补发」：后台「发信统计」与报名列表提供失败候选名单（按所选定时/信件任务原排版发送，支持勾选子集、排除退订与后续已成功者），走独立 SMTP 或 Halo 系统邮箱直发通道，每封严格随机间隔 3～5 秒，带 3 连败熔断、实时进度查询与中途取消。
- 【中】防重复发送根因修复：新增全局互斥锁 `GoodnightSendLock`，手动群发、立即发信、定时/定点任务、MCP 与失败补发共用一把锁（冲突返回 409 或安全顺延）；定时信到点先抢占写 `sending=true`，发信逐封即时回写 `Signup` 与 `SendRecord`（失败重试 3 次），删除批间 10 分钟长休息统一为 3～5 秒间隔；定时器异常写 `lastRunAt` 不整批重跑。
- 【中】三通道防双发：`0.0.47` 群发原逻辑在独立 SMTP / Halo 系统邮箱超时或返回 false 时会立刻换下一通道（含通知中心）重发，造成「后台 1 条记录、用户收到 2 封」。现独立 SMTP 失败后仍可下迁至 Halo 系统邮箱，但一旦 Halo 系统邮箱已配置且投递返回失败/超时，直接记为失败进补发名单，不再回落通知中心二次投递；补发同样只走 SMTP 原样通道。
- 【小】兼容与权限：复用 `MailSubject.sanitizeOrDefault` 主题净化与 45 秒单封超时；`roleTemplate.yaml` 为 view/manage 角色补充 `failures`、`failures/resend`、`failures/cancel` 权限；未改动任何 CRD 数据模型与历史数据。
- 【小】验证：`gradlew test jar` 通过（112 个测试全绿）；本地 Halo 升级 `0.0.48` 后 `STARTED`，`/failures` 接口 200；Playwright 实测任务选择、勾选子集、确认提交、运行进度与完成态全流程通过。

## 0.0.47（2026-12-27）· 移除上传晚安邮件的 3MB 容量限制
- 【小】后台「上传晚安邮件正文」与「单封信单独上传 HTML/TXT」两处均移除 `file.size > 3 * 1024 * 1024` 的 3MB 上限与对应提示，大体积晚安邮件可直接上传；后端 `upload-body` 与任务保存本就没有大小校验，无需改动。
- 【小】同步 `ui/package.json` 版本至 0.0.47（此前停留在 0.0.45）；`gradlew test` 与 `build` 全绿，后台 console 产物已重构建并打进 jar。

## 0.0.46（2026-12-17）· 报名提速、验证码快速返回、退订状态页与发信兜底
- 【中】报名不再同步等待 IP 归属地查询，先落库再异步补省市，回执邮件异步发送；`/send-code` 与 `/signups/mine/send-code` 接入 `sendCodeFast`（最多等约 2 秒即回前端，失败回滚验证码与限流占位），消除验证码弹窗等待过长。
- 【小】退订页新增已退订状态判定（邮箱小写归一），已退订邮箱重开链接直接显示「已退订」；定时发信控制器不阻塞插件停止/升级，并补发信兜底。

## 0.0.45（2026-12-17）· 主题乱码修复 + 验证码多码并存与并发限流 + 报名查改/退订口径 + 发信与后台提速
- 【中】修复邮件主题在部分手机 / 客户端状态栏显示乱码（或出现「=?UTF-8?B?...?=」残片）：发信前统一净化主题，`✦ ★ ✉` 等装饰符换成兼容性更好的间隔号 `·`，emoji、私用区与不可见控制字符直接丢弃，换行折叠为空格；净化后为空（标题只有装饰符）回退默认主题，不发空主题。覆盖群发、后台测试发信、通知中心回退、验证码邮件、报名回执全部链路，正文与中文标点不受影响。
- 【中】同一邮箱 10 分钟内可同时保留最近 5 个未过期验证码：用户连点重发后，照上一封邮件里的旧码填写仍能通过，任一个匹配成功即一次性清空该邮箱全部码；发送失败只回滚本次新生成的码，不影响此前已发出的旧码。发送 60 秒限流改为原子占位，同邮箱并发发码只发出一封，不再出现两封同时发出。
- 【中】报名自助查询 / 修改与退订的行为口径修正：修改寄语固定按「报名窗口 → 确认报名存在 → 校验验证码 → 更新」的顺序处理，窗口已关闭或报名记录已被删除时直接给出对应提示（403 / 404），不再先把用户手里的验证码消耗掉；后台删除报名记录后，旧退订链接打开即提示已失效且不再写入退订记录。
- 【中】发信与后台性能 / 正确性：后台预览复用 30 秒内的信件池缓存，实际发送始终实时读库，各写路径主动清缓存；保存任务时只把第一封启用信同步为任务级主题 / 正文（不再回退到已禁用的信），上传正文与测试发信同样以第一封启用信为准；保存任务直接回传最新视图，后台列表不再重复传输同一份正文；分发预计算正文与 `{{WISH}}` 标记、按邮箱索引报名，消除大名单 / 大正文下的卡顿；清理无引用死代码。
- 【小】验证：`gradlew test` 94/94 全过；`gradlew build` 通过，产物 `plugin-goodnight-0.0.45.jar`。

## 0.0.44（2026-12-17）· 接入 Halo MCP Server 工具 + 发信日志文案修正
- 【中】新增 MCP 工具接入（Halo MCP Server 插件在场时自动出现在工具目录，分类「晚安计划」）：共 17 个工具，9 个只读（报名列表/统计、晚安信列表、发信统计、等候名单、退订名单、配置、邮箱是否已报名、已报名邮箱域名）+ 8 个管理与发送工具（测试发信、给指定报名者发信、群发、立即发某封信、创建/更新晚安信、删报名、删等候名单、恢复退订）。未安装 MCP Server 时插件照常启动，不受影响；访问受 MCP 密钥白名单控制。
- 【小】发信日志文案改为准确描述：统一为「邮件已由插件通过 Halo 邮箱配置发出（发件 → 收件，主题）」，不再把群发、测试、报名回执误记为「验证码邮件」。
- 【小】验证：`gradlew test` 45/45；QA 真机 MCP 握手 `tools/list` 返回 17 个晚安工具、白名单外调用被拒、只读工具调用成功；jar 内未打入 MCP API 类。

## 0.0.43（2026-12-16）· 群发信改走 Halo 系统邮件配置
- 【中】修复定时晚安信群发全失败：上传正文的任务开启「独立邮箱发信」后，独立 SMTP 未配置时会直接判失败且不回退，导致 12 封全挂。现在独立 SMTP 不可用时改走 Halo「系统 → 邮件」里的 SMTP 配置，由插件自己组装 HTML 原样发送（不经过通知中心模板、正文与样式不被改写），最后才回退通知中心。群发与验证码共用同一条已验证通道，后台无需再单独配发信账号。
- 【中】后台「测试发信」同步该链路：独立 SMTP 不可用时也先走 Halo 邮箱配置原样发。
- 【小】新增回归测试覆盖「专用发信任务在独立 SMTP 不可用时改走 Halo 邮箱配置」。
- 【小】验证：`gradlew test` 42/42；构建通过。

## 0.0.42（2026-12-16）· 修复查改发码限流误报 500
- 【中】修复用户短时间多次点「发送验证码」时显示「发送失败」的问题：限流拒绝原本被转成异常往外抛，落在各端点错误捕获的外层无法接住，冒泡成 500，前端只能显示兜底文案。现改为限流在源头直接返回 429「操作过于频繁，请稍后再试」，一处覆盖全部限流接口。
- 【小】新增 `RateLimitResponseTest`：验证限流命中返回 429 而非 500，锁住此回归点。
- 【小】验证：`gradlew test` 41/41；QA 真机连点发码 8 次，前 5 次正常、第 6 次起 429，全程无 500。

## 0.0.41（2026-12-16）· 邮箱即时核验 + 已报名域名联想 + 修复定时信 ReasonType
- 【中】新增两个只读限流接口：`signups/check` 按邮箱返回是否已报名（只回布尔不泄露详情），`signups/email-domains` 返回已报名邮箱的域名去重列表。供报名表单与查改弹层填完邮箱即核验、只联想已报名后缀。
- 【中】修复定时晚安信全量发送失败：HTML 原样模式依赖的 `goodnight-mail-raw` ReasonType 长期漏声明，导致 Halo 报 404、12 封全失败并自动停用。现补齐声明，并加构建期一致性测试保证每个通知模板的 reasonType 都已声明。
- 【小】验证：`gradlew test` 40/40；QA 真机 check 接口 true/false、域名列表去重、中文过滤与两处即时提示均通过。

## 0.0.40（2026-12-15）· 修复查改寄语发码误报 403
- 【小】新增查改专用发码端点 `signups/mine/send-code`：只校验邮箱格式并确认该邮箱确有报名记录，按记录里的学校发码。原报名发码端点无条件跑学校/名额/窗口校验，查改弹层只传邮箱会被误判 403「学校未参与」。旧端点校验原样保留，不让查改入口变成绕过校验刷码的后门。
- 【小】未报名邮箱明确返回「该邮箱没有报名记录」，不再误导为学校未参与。
- 【小】验证：`gradlew test` 37/37；QA 真机造报名记录后新端点 200、未报名邮箱 400、旧端点限流仍生效。

## 0.0.39（2026-12-15）· 修复查寄语后无法立即改的验证码问题
- 【小】修复「查/改本人寄语」的实际使用问题：原先查询时就把验证码消费掉，用户在同一弹层里查完紧接着改会因码已失效而失败。查询改为不消费校验、修改才消费，验证码仍有 10 分钟有效期且只有本人邮箱收得到。加测试覆盖。
- 【小】验证：`gradlew test` 37/37 全过（新增 1 条验证码语义测试）。

## 0.0.38（2026-12-15）· 报名自助查询/修改 + 回执邮件 + 后台单独发信
- 【中】报名者可自助查询与修改自己的晚安寄语：凭邮箱验证码确认归属，只读回本人寄语、不暴露昵称/学校/IP；修改限定在报名窗口内（发信开始前），避免寄语进入已生成的信堆后内容不一致。复用现有邮箱索引、验证码有效期与限流。
- 【中】报名成功后自动发一封回执邮件，正文复刻报名成功网页弹出的小票（防伪码、收件人、邮箱、校墙、寄语、首封时间与五封安排）。发信失败不影响报名落库。
- 【中】管理后台「报名管理」新增给指定报名者单独发邮件：操作列点信封图标，填写主题与正文即发；窄列里的删除按钮改为回收站图标，不再被挤成两行。
- 【小】验证：`gradlew test` 36/36 全过（新增 3 条回执邮件断言）；两端 QA 真机核验接口路由与前端交互。

## 0.0.37（2026-12-15）· 报名提交提速 + 配置兜底去重
- 【中】报名提交提速：名额与重复检查从「把全量报名记录拉到内存逐条数」改为服务端 `countBy` 索引计数，报名成功名次同样不再全量拉取。未采用协作者的 `list(Predicate).getTotal()` 写法——该 Predicate 是客户端内存过滤、`getTotal()` 不反映过滤结果，会误判重复与名额。
- 【小】配置缺省字段兜底合并为一份 `GoodnightSetting.normalize()`：原先读取与写入两条路径各写一遍、且字段已漂移（一个 HashMap 一个 LinkedHashMap），现在共用一份，加反射测试保证将来加字段不会漏补。
- 【小】验证：`gradlew test` 33/33 全过。

## 0.0.36（2026-12-15）· 修复验证码邮件掉进通知中心模板（小尾巴）
- 【中】修复 0.0.35 合入时带回的回归：删掉了「复用 Halo 系统邮箱配置发送」这一层，未配独立 SMTP 时验证码邮件直接掉到通知中心模板，正文被改写、带模板尾巴。恢复三层链路：独立 SMTP → Halo 邮箱配置原样发 HTML → 通知中心兜底，并保留 0.0.35 的校墙名署名。
- 【小】Halo 邮箱配置发信恢复只发 HTML 单一版本，去掉 `text/plain` alternative（QQ / 微信内置预览会优先取纯文本、只显示剥掉样式的裸内容）。
- 【小】补回归测试：SMTP 未配置时必须走 Halo 邮箱层、且不惊动通知中心。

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
