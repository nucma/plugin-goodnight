import { axiosInstance } from "@halo-dev/api-client";
import type {
  SignupList,
  GoodnightSchedule,
  ScheduleSpec,
  GoodnightSettings,
  GoodnightLetter,
  TaskLetter,
  UnsubscribeView,
  WaitlistView,
  SendStats,
  StatsMembersView,
  LetterPreview,
  FailureListView,
  ResendProgress,
  ResendRequest,
} from "@/types/signup";

const SIGNUPS_URL = "/apis/goodnight.plugin.halo.run/v1alpha1/signups";
const SCHEDULE_URL =
  "/apis/goodnight.plugin.halo.run/v1alpha1/goodnightschedules/goodnight-mail-schedule";
const ADMIN_URL = "/apis/goodnight.plugin.halo.run/v1alpha1";

export interface PublicConfig {
  signupOpen: boolean;
  /** 报名起止时间与当前窗口错误提示（由后端按北京时间计算） */
  signupStartAt: string;
  signupEndAt: string;
  signupWindowMessage: string;
  /** 报名状态：open / notStarted / ended / closed */
  signupState: string;
  allowedSchools: string[];
  notAllowedMessage: string;
  totalQuota: number;
  totalUsed: number;
  perSchoolQuota: number;
  perSchoolUsed: Record<string, number>;
  texts: Record<string, string>;
  quotaMode: "total" | "perSchool";
  schoolQuotas: Record<string, number>;
  quotaFullMessage: string;
  schoolQuotaFullMessage: string;
  /** 成员跑马灯一圈秒数 */
  marqueeDuration: number;
}

/** 所有成员校墙（用于后台白名单勾选） */
export interface MemberItem {
  name: string;
  spec: {
    displayName?: string;
    school?: string;
    avatar?: string;
  };
}

/** 按安全分页逐页拉取全部成员，不再用单次 size:100 静默截断，也不吞错误为空数组。
 *  PluginMembers 公开接口要求 page 为 1..1000000（1 起，HALO-352），不能从 0 开始。 */
export async function listMembers(): Promise<MemberItem[]> {
  const all: MemberItem[] = [];
  const size = 100;
  for (let page = 1; ; page++) {
    const { data } = await axiosInstance.get(
      "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/members",
      { params: { page, size } }
    );
    const items = (data?.items || []) as MemberItem[];
    all.push(...items);
    const total = data?.total ?? all.length;
    if (items.length === 0 || all.length >= total || page > 500) {
      if (all.length < total) throw new Error("成员列表分页拉取未完整，请刷新重试");
      break;
    }
  }
  return all;
}

/** 读取插件全部设置 */
export async function getSettings(): Promise<GoodnightSettings> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/settings`);
  return data as GoodnightSettings;
}

/** 保存插件全部设置 */
export async function saveSettings(settings: GoodnightSettings): Promise<void> {
  await axiosInstance.put(`${ADMIN_URL}/settings`, settings, {
    headers: { "Content-Type": "application/json" },
  });
}

/** 前台文案项的中文说明 */
export async function getTextLabels(): Promise<Record<string, string>> {
  try {
    const { data } = await axiosInstance.get(`${ADMIN_URL}/settings/text-labels`);
    return data as Record<string, string>;
  } catch {
    return {};
  }
}

/** 前台文案的系统默认值（供「还原默认」使用） */
export async function getTextDefaults(): Promise<Record<string, string>> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/settings/text-defaults`);
  return data as Record<string, string>;
}

/** 读取公开配置（含名额使用情况），后台进度卡片与前台报名页共用。 */
export async function getPublicConfig(): Promise<PublicConfig | undefined> {
  try {
    const { data } = await axiosInstance.get(
      "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/config"
    );
    return data as PublicConfig;
  } catch {
    return undefined;
  }
}

export async function listSignups(
  page: number,
  size: number,
  keyword?: string,
  status?: string
): Promise<SignupList> {
  const kw = (keyword || "").trim();
  const st = (status || "").trim();
  if (kw || st) {
    // 服务端全量筛选后分页：搜索/状态过滤不再局限于当前页
    const { data } = await axiosInstance.get(`${ADMIN_URL}/signups/-/search`, {
      params: { page: page - 1, size, keyword: kw, status: st },
    });
    return { items: (data.items || []) as SignupList["items"], total: data.total || 0 } as SignupList;
  }
  const { data } = await axiosInstance.get(SIGNUPS_URL, {
    params: { page: page - 1, size }, // Halo 分页从 0 开始
  });
  return data as SignupList;
}

/** 服务端联想定向选项（邮箱/学校/校墙），失败直接抛出由 UI 提示，不吞成空数据。 */
export async function suggestSignupValues(
  field: "email" | "school" | "wall" | "nickname",
  keyword = "",
  limit = 50
): Promise<string[]> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/signups/-/suggest`, {
    params: { field, keyword, limit },
  });
  return (data?.values || []) as string[];
}

/** 按安全分页大小逐页拉取全部报名（不依赖单次 size:10000，也不会静默截断）。 */
export async function listAllSignupsPaged(pageSize = 200): Promise<SignupList["items"]> {
  const all: SignupList["items"] = [];
  let page = 1;
  for (;;) {
    const data = await listSignups(page, pageSize);
    const items = data.items || [];
    all.push(...items);
    const total = data.total || 0;
    if (items.length === 0 || all.length >= total) break;
    if (page > 500) throw new Error("报名列表分页拉取未完整，请刷新重试");
    page++;
  }
  return all;
}

export async function deleteSignup(name: string): Promise<void> {
  await axiosInstance.delete(`${SIGNUPS_URL}/${encodeURIComponent(name)}`);
}

/** 下载导出 CSV（带 BOM），用 blob 触发浏览器下载。 */
export async function exportCsv(): Promise<void> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/-/export.csv`, {
    responseType: "blob",
  });
  const blob = new Blob([data], { type: "text/csv;charset=utf-8" });
  const url = URL.createObjectURL(blob);
  try {
    const a = document.createElement("a");
    a.href = url;
    const now = new Date();
    const p = (n: number) => String(n).padStart(2, "0");
    a.download = `goodnight-signups-${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}.csv`;
    document.body.appendChild(a);
    a.click();
    a.remove();
  } finally {
    // 过早 revoke 会让部分浏览器下载失败；延后释放并吞掉异常
    setTimeout(() => {
      try { URL.revokeObjectURL(url); } catch { /* ignore */ }
    }, 60000);
  }
}

/** 修改整条报名记录（称呼/邮箱/学校/校墙/晚安内容）。先取回完整对象再整体写回，避免丢字段。 */
export async function updateSignup(name: string, patch: {
  nickname?: string;
  email?: string;
  school?: string;
  wall?: string;
  wish?: string;
}): Promise<void> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/${encodeURIComponent(name)}`);
  await axiosInstance.put(
    `${SIGNUPS_URL}/${encodeURIComponent(name)}`,
    { ...data, spec: { ...(data?.spec || {}), ...patch } },
    { headers: { "Content-Type": "application/json" } }
  );
}

/** 修改某条报名的晚安内容（先取回完整对象再整体写回，避免丢字段）。 */
export async function updateSignupWish(name: string, wish: string): Promise<void> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/${encodeURIComponent(name)}`);
  await axiosInstance.put(
    `${SIGNUPS_URL}/${encodeURIComponent(name)}`,
    { ...data, spec: { ...(data?.spec || {}), wish } },
    { headers: { "Content-Type": "application/json" } }
  );
}

/** 站长补录/撤销某条报名的卡池公开同意（存量 null 按未同意，需明示补同意才入池）。 */
export async function setExchangeConsent(name: string, exchangeSelected: boolean): Promise<void> {
  await axiosInstance.put(
    `${ADMIN_URL}/signups/${encodeURIComponent(name)}/exchange-consent`,
    { exchangeSelected },
    { headers: { "Content-Type": "application/json" } }
  );
}

export async function testMail(email: string, school?: string): Promise<boolean> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/mail/test`,
    { email, school: school || null },
    { headers: { "Content-Type": "application/json" } }
  );
  return data?.ok === true;
}

/** 后台：给指定已报名者单独发一封邮件 */
export async function mailToSignup(
  signupName: string,
  subject: string,
  html: string
): Promise<boolean> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/signups/-/mail`,
    { signupName, subject, html },
    { headers: { "Content-Type": "application/json" } }
  );
  return data?.ok === true;
}

export async function getSchedule(): Promise<GoodnightSchedule | undefined> {
  try {
    const { data } = await axiosInstance.get(SCHEDULE_URL);
    return data as GoodnightSchedule;
  } catch {
    return undefined;
  }
}

/** 候补名单 */
export async function listWaitlist(): Promise<WaitlistView[]> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/waitlist`);
  return (data || []) as WaitlistView[];
}

export async function deleteWaitlist(name: string): Promise<void> {
  await axiosInstance.delete(`${ADMIN_URL}/waitlist/${encodeURIComponent(name)}`);
}

export async function exportWaitlistCsv(): Promise<void> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/waitlist/-/export.csv`, {
    responseType: "blob",
  });
  const url = URL.createObjectURL(new Blob([data], { type: "text/csv;charset=utf-8" }));
  const a = document.createElement("a");
  a.href = url;
  a.download = "goodnight-waitlist.csv";
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

export async function sendWaitlist(input: {
  subject: string;
  body: string;
  html: boolean;
}): Promise<{ sent: number; failed: number; total: number }> {
  const { data } = await axiosInstance.post(`${ADMIN_URL}/waitlist/-/send`, input, {
    headers: { "Content-Type": "application/json" },
  });
  return data;
}

/** 列出全部定时晚安信任务 */
export async function listLetters(): Promise<GoodnightLetter[]> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/letters`, { timeout: 60000 });
  return (data || []) as GoodnightLetter[];
}

/** 按需读取单条任务完整正文（列表接口只回元数据与 gnbody: 引用，避免一次拉几十 MB） */
export async function getLetterDetail(name: string): Promise<GoodnightLetter> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/letters/-/detail`, {
    params: { name },
    timeout: 90000,
  });
  return data as GoodnightLetter;
}

/** 预览这条任务会发给谁、每人收到哪一封 */
export async function previewLetter(name: string): Promise<LetterPreview> {
  const { data } = await axiosInstance.get(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/preview`
  );
  return data as LetterPreview;
}

/** 新增或更新一条任务（带 name 即为更新） */
export async function saveLetter(input: {
  name?: string;
  title: string;
  enabled: boolean;
  sendAt: string;
  subject: string;
  body: string;
  html: boolean;
  bodySource?: string;
  uploadedFileName?: string;
  dedicatedSender?: boolean;
  distributionMode?: "all" | "multi";
  letters?: TaskLetter[];
  assignByEmail?: Record<string, number>;
  assignBySchool?: Record<string, number>;
}): Promise<string> {
  const { data } = await axiosInstance.post(`${ADMIN_URL}/letters`, input, {
    headers: { "Content-Type": "application/json" },
    timeout: 60000,
  });
  return data?.name || "";
}

/** 仅切换任务启停：不提交未保存的正文与其它字段（HALO-041） */
export async function toggleLetterEnabled(name: string, enabled: boolean): Promise<void> {
  await axiosInstance.patch(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/enabled`,
    { enabled }
  );
}

/** 删除一条任务 */
export async function deleteLetter(name: string): Promise<void> {
  await axiosInstance.delete(`${ADMIN_URL}/letters/${encodeURIComponent(name)}`);
}

/** 按单条任务内容发测试邮件到指定邮箱 */
export async function uploadLetterBody(name: string, fileName: string, content: string): Promise<{
  fileName: string; length: number; dedicatedSender: boolean;
}> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/upload-body`,
    { fileName, content },
    { headers: { "Content-Type": "application/json" } }
  );
  return data;
}

/** 大正文分片大小（字符数）：800k 字符即使全中文约 2.4MB，远低于 Halo 10MB 单请求上限。 */
const BODY_CHUNK_CHARS = 800_000;

function splitBodyChunks(content: string): string[] {
  const chunks: string[] = [];
  let start = 0;
  while (start < content.length) {
    let end = Math.min(content.length, start + BODY_CHUNK_CHARS);
    if (end < content.length) {
      // 不要把代理对拆到两个分片里，否则单独 JSON 序列化会产生替换字符
      const code = content.charCodeAt(end - 1);
      if (code >= 0xd800 && code <= 0xdbff) end -= 1;
    }
    chunks.push(content.slice(start, end));
    start = end;
  }
  return chunks.length ? chunks : [""];
}

/**
 * 分片上传大正文：初始化会话 → 逐片上传 → 服务端合并、解析并外置存储，
 * 返回可直接写进 `letters[].body` 的正文值（大正文为 `gnbody:<hash>` 引用）。
 */
export async function uploadLetterBodyChunked(
  fileName: string,
  content: string,
  onProgress?: (done: number, total: number) => void
): Promise<string> {
  const chunks = splitBodyChunks(content);
  const { data: init } = await axiosInstance.post(`${ADMIN_URL}/letter-bodies/-/upload/init`, {
    fileName,
    totalChunks: chunks.length,
  }, { timeout: 60000 });
  const uploadId = init?.uploadId;
  if (!uploadId) throw new Error("上传初始化失败");
  for (let index = 0; index < chunks.length; index++) {
    // 分片按 uploadId+index 原子写入服务端文件，网络超时/抖动重试安全且幂等
    let lastError: unknown = null;
    let ok = false;
    for (let attempt = 1; attempt <= 3 && !ok; attempt++) {
      try {
        await axiosInstance.post(`${ADMIN_URL}/letter-bodies/-/upload/chunk`, {
          uploadId,
          index,
          content: chunks[index],
        }, { timeout: 60000 });
        ok = true;
      } catch (error) {
        lastError = error;
        const status = (error as { response?: { status?: number } })?.response?.status;
        // 400/403 等确定性错误不重试，直接抛出具体原因
        if (status && status >= 400 && status < 500 && status !== 408) throw error;
        if (attempt < 3) await new Promise((r) => setTimeout(r, 500 * attempt));
      }
    }
    if (!ok) {
      throw lastError instanceof Error
        ? new Error(`第 ${index + 1}/${chunks.length} 片上传失败（已自动重试）：${lastError.message}`)
        : new Error(`第 ${index + 1}/${chunks.length} 片上传失败，请重试`);
    }
    onProgress?.(index + 1, chunks.length);
  }
  const { data: fin } = await axiosInstance.post(`${ADMIN_URL}/letter-bodies/-/upload/finish`, {
    uploadId,
    fileName,
  }, { timeout: 120000 });
  return typeof fin?.body === "string" ? fin.body : "";
}

export async function testUploadedBody(name: string): Promise<{ admin: boolean; support: boolean }> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/upload-test`,
    {},
    { headers: { "Content-Type": "application/json" } }
  );
  return data;
}

export async function setUploadedChannel(name: string, mode: "halo" | "close"): Promise<boolean> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/upload-channel`,
    { mode },
    { headers: { "Content-Type": "application/json" } }
  );
  return data?.ok === true;
}

export async function sendLetterNow(name: string): Promise<{
  sent: number; failed: number; total: number;
}> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/send-now`,
    {},
    { headers: { "Content-Type": "application/json" } }
  );
  return data;
}

export async function testLetter(name: string, email: string, testName?: string): Promise<boolean> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/letters/${encodeURIComponent(name)}/test`,
    { email, school: null, name: testName || null },
    { headers: { "Content-Type": "application/json" } }
  );
  return data?.ok === true;
}

/** 列出已退订邮箱 */
export async function listUnsubscribes(): Promise<UnsubscribeView[]> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/unsubscribes`);
  return (data || []) as UnsubscribeView[];
}

/** 移出退订名单，恢复发信 */
export async function removeUnsubscribe(email: string): Promise<boolean> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/unsubscribes/-/restore`,
    { email },
    { headers: { "Content-Type": "application/json" } }
  );
  return data?.ok === true;
}

export async function getSendStats(): Promise<SendStats> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/stats`);
  return data as SendStats;
}

/** 按学校分页懒加载统计成员明细（仅 manage 角色可读，view 会收到 403）。 */
export async function getStatsMembers(school: string, page = 0, size = 200): Promise<StatsMembersView> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/stats/-/members`, {
    params: { school, page, size },
  });
  return data as StatsMembersView;
}

/** 清空发信统计（只删 SendRecord） */
export async function clearSendStats(): Promise<void> {
  await axiosInstance.delete(`${ADMIN_URL}/stats`);
}

/** 下载发信失败名单 CSV */
export async function exportFailuresCsv(): Promise<void> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/stats/-/failures.csv`, {
    responseType: "blob",
  });
  const url = URL.createObjectURL(new Blob([data], { type: "text/csv;charset=utf-8" }));
  const a = document.createElement("a");
  a.href = url;
  a.download = "晚安计划-发信失败名单.csv";
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

/** 查询当前待补发的发信失败人员（去重、排除退订与后续已成功投递者） */
export async function listFailureCandidates(
  sourceType: "letter" | "schedule" | "custom" = "letter",
  letterName?: string,
  includeAll = false
): Promise<FailureListView> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/failures`, {
    params: { sourceType, letterName: letterName || undefined, includeAll: includeAll || undefined },
  });
  return data as FailureListView;
}

/** 启动异步补发（后台立即返回进度，每封随机间隔 3～5 秒） */
export async function startFailureResend(input: ResendRequest): Promise<ResendProgress> {
  const { data } = await axiosInstance.post(`${ADMIN_URL}/failures/resend`, input, {
    headers: { "Content-Type": "application/json" },
  });
  return data as ResendProgress;
}

/** 查询补发进度 */
export async function getFailureResendProgress(): Promise<ResendProgress> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/failures/resend`);
  return data as ResendProgress;
}

/** 取消正在进行的补发 */
export async function cancelFailureResend(): Promise<ResendProgress> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/failures/cancel`,
    {},
    { headers: { "Content-Type": "application/json" } }
  );
  return data as ResendProgress;
}

export async function updateSchedule(spec: ScheduleSpec, version?: number): Promise<void> {
  // Halo 2.27 的扩展更新必须带 metadata.version；只带旧 resourceVersion 会被当成新建，
  // 服务端 INSERT 撞主键后返回 500「服务器内部发生错误」。没传版本时先读一次当前版本。
  let currentVersion = version;
  if (currentVersion === undefined) {
    const { data } = await axiosInstance.get<GoodnightSchedule>(SCHEDULE_URL);
    currentVersion = data?.metadata?.version;
  }
  if (currentVersion === undefined) {
    throw new Error("无法读取定时发信配置版本，请刷新页面后重试");
  }
  await axiosInstance.put(
    SCHEDULE_URL,
    {
      apiVersion: "goodnight.plugin.halo.run/v1alpha1",
      kind: "GoodnightSchedule",
      metadata: {
        name: "goodnight-mail-schedule",
        version: currentVersion,
      },
      spec,
    },
    { headers: { "Content-Type": "application/json" } }
  );
}

// ===== 发信邮箱容量自动清理 =====

export interface MailboxAccountStatus {
  accountId: string;
  label: string;
  username: string;
  imapHost: string;
  ok: boolean;
  usedBytes: number;
  limitBytes: number;
  usagePercent: number;
  quotaSupported: boolean;
  checkedAt: string;
  lastCleanupAt: string;
  deletedCount: number;
  deletedTrashCount: number;
  deletedSentCount: number;
  freedBytes: number;
  message: string;
  logs: string[];
}

export interface MailboxStatusView {
  running: boolean;
  currentAccount?: string;
  thresholdBytes: number;
  targetBytes: number;
  lastRunAt: string;
  accounts: MailboxAccountStatus[];
}

/** 读取各发信邮箱的容量占用与上次清理结果 */
export async function getMailboxStatus(): Promise<MailboxStatusView> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/mailbox/status`);
  return data as MailboxStatusView;
}

/**
 * 触发邮箱容量检查/清理（后台异步执行，返回后轮询状态）。
 * @param opts.accountId 只处理指定账号；不传则处理全部启用账号
 * @param opts.force     true=忽略 900MB 阈值，占用高于 200MB 就彻底清理到 200MB 以下（手动删除）
 */
export async function triggerMailboxCleanup(
  opts?: { accountId?: string; force?: boolean }
): Promise<{ started: boolean; message: string }> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/mailbox/cleanup`,
    { accountId: opts?.accountId || null, force: opts?.force === true },
    { headers: { "Content-Type": "application/json" } }
  );
  return data as { started: boolean; message: string };
}

/** 目标文件夹里的一封邮件明细（folder + uid 精确标识） */
export interface MailboxMessageItem {
  uid: number;
  uidValidity?: number | null;
  folder: string;
  folderLabel: string;
  folderType: string; // trash | sent
  subject: string;
  from: string;
  to: string;
  date: string;
  timeMillis: number;
  sizeBytes: number;
}

export interface MailboxMessagesView {
  accountId: string;
  username: string;
  ok: boolean;
  message: string;
  usedBytes: number;
  limitBytes: number;
  quotaSupported: boolean;
  totalCount: number;
  totalBytes: number;
  trashCount: number;
  trashBytes: number;
  sentCount: number;
  sentBytes: number;
  returnedCount: number;
  truncated: boolean;
  checkedAt: string;
  messages: MailboxMessageItem[];
}

export interface MailboxDeleteResult {
  ok: boolean;
  accountId: string;
  requested: number;
  deleted: number;
  notFound: number;
  rejected: number;
  freedBytes: number;
  usedBytesAfter: number;
  message: string;
  deletedAt: string;
  logs: string[];
}

/** 实时只读拉取「已删除/垃圾箱 + 已发送」邮件列表（不会把邮件标成已读） */
export async function getMailboxMessages(opts: {
  accountId: string;
  limit?: number;
  sort?: string;
}): Promise<MailboxMessagesView> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/mailbox/messages`, {
    params: {
      accountId: opts.accountId,
      limit: opts.limit || 200,
      sort: opts.sort || "oldest",
    },
    timeout: 110000,
  });
  return data as MailboxMessagesView;
}

/** 按勾选的 folder + uid 彻底删除指定邮件（服务端二次校验仅限垃圾箱/已发送） */
export async function deleteMailboxMessages(
  accountId: string,
  items: { folder: string; uid: number; uidValidity?: number | null }[]
): Promise<MailboxDeleteResult> {
  const { data } = await axiosInstance.post(
    `${ADMIN_URL}/mailbox/delete`,
    { accountId, items },
    { headers: { "Content-Type": "application/json" }, timeout: 290000 }
  );
  return data as MailboxDeleteResult;
}

// ===== 活动评价子系统（网站后台「晚安 → 活动评价」模块） =====

const EVALUATION_URL = `${ADMIN_URL}/evaluation`;

export interface RankItem {
  name: string;
  count: number;
  pct: number;
  avgComposite?: number;
  avgRating?: number;
}

export interface EvaluationAnalytics {
  total: number;
  avgComposite: number;
  avgRating: number;
  bands: RankItem[];
  ratingDist: RankItem[];
  nightRank: RankItem[];
  momentsRank: RankItem[];
  wordsRank: RankItem[];
  nextRank: RankItem[];
  dailyTrend: { date: string; count: number; avgComposite: number }[];
  scoreParts: Record<string, number>;
  recentComments: EvaluationItem[];
}

export interface EvaluationItem {
  id: string;
  night: string;
  moments: string[];
  rating: number;
  words: string[];
  comment: string;
  signature: string;
  next: string;
  compositeScore: number;
  scoreParts?: Record<string, number>;
  ip: string;
  province: string;
  city: string;
  createdAt: string;
}

export interface EvaluationListResult {
  total: number;
  page: number;
  size: number;
  items: EvaluationItem[];
}

export async function getEvaluationAnalytics(group?: string): Promise<EvaluationAnalytics> {
  const { data } = await axiosInstance.get<EvaluationAnalytics>(
    `${EVALUATION_URL}/analytics`,
    { params: group ? { group } : undefined }
  );
  return data;
}

export async function listEvaluations(params: Record<string, string | number>): Promise<EvaluationListResult> {
  const { data } = await axiosInstance.get<EvaluationListResult>(`${EVALUATION_URL}/list`, {
    params,
  });
  return data;
}

export async function exportEvaluationsCsv(group?: string): Promise<void> {
  const { data } = await axiosInstance.get(`${EVALUATION_URL}/-/export.csv`, {
    responseType: "blob",
    params: group ? { group } : undefined,
  });
  const blob = new Blob([data], { type: "text/csv;charset=utf-8" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = "goodnight-evaluations.csv";
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export async function deleteEvaluation(name: string): Promise<void> {
  await axiosInstance.delete(`${EVALUATION_URL}/${encodeURIComponent(name)}`);
}

export interface EvaluationGroup {
  id: string;
  name: string;
  createdAt: string;
  sealedAt: string;
  total: number;
  avgComposite: number;
}

export interface EvaluationGroupsResult {
  current?: EvaluationGroup;
  sealed: EvaluationGroup[];
}

export interface EvaluationSealResult {
  ok: boolean;
  message: string;
  total: number;
  sealedId: string;
  sealedName: string;
  currentId: string;
  currentName: string;
}

export async function getEvaluationGroups(): Promise<EvaluationGroupsResult> {
  const { data } = await axiosInstance.get<EvaluationGroupsResult>(`${EVALUATION_URL}/groups`);
  return data;
}

export async function sealEvaluationGroup(): Promise<EvaluationSealResult> {
  const { data } = await axiosInstance.post<EvaluationSealResult>(
    `${EVALUATION_URL}/groups/seal`
  );
  return data;
}

export interface EvaluationDeleteGroupResult {
  ok: boolean;
  message: string;
  deleted: number;
  groupId: string;
}

export async function deleteEvaluationGroup(groupId: string): Promise<EvaluationDeleteGroupResult> {
  const { data } = await axiosInstance.post<EvaluationDeleteGroupResult>(
    `${EVALUATION_URL}/groups/delete`,
    { groupId }
  );
  return data;
}

export interface EvaluationFormConfig {
  texts: Record<string, string>;
  nights: { name: string; shortName: string; line1: string; line2: string }[];
  moments: string[];
  words: string[];
  starLabels: string[];
  nextOptions: { label: string; subtitle: string; score: number }[];
  maxMoments: number;
  maxWords: number;
  commentMaxLength: number;
  limitEnabled: boolean;
  limitScope: "device" | "ip";
  limitMax: number;
}

export interface EvaluationRecomputeResult {
  total: number;
  updated: number;
  nextUnmatched: number;
  message: string;
}

export async function recomputeEvaluations(): Promise<EvaluationRecomputeResult> {
  const { data } = await axiosInstance.post<EvaluationRecomputeResult>(
    `${EVALUATION_URL}/recompute`
  );
  return data;
}

export async function getEvaluationForm(): Promise<EvaluationFormConfig> {
  const { data } = await axiosInstance.get<EvaluationFormConfig>(`${EVALUATION_URL}/form`);
  return data;
}

export async function saveEvaluationForm(cfg: EvaluationFormConfig): Promise<EvaluationFormConfig> {
  const { data } = await axiosInstance.put<EvaluationFormConfig>(`${EVALUATION_URL}/form`, cfg, {
    headers: { "Content-Type": "application/json" },
  });
  return data;
}

export async function resetEvaluationForm(): Promise<EvaluationFormConfig> {
  const { data } = await axiosInstance.post<EvaluationFormConfig>(`${EVALUATION_URL}/form/reset`);
  return data;
}

export const EVALUATION_FORM_PUBLIC_URL = "/goodnightstar";
