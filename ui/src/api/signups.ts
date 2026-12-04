import { axiosInstance } from "@halo-dev/api-client";
import type {
  SignupList,
  GoodnightSchedule,
  ScheduleSpec,
  GoodnightSettings,
  GoodnightLetter,
  TaskLetter,
  UnsubscribeView,
  SendStats,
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

export async function listMembers(): Promise<MemberItem[]> {
  try {
    const { data } = await axiosInstance.get(
      "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginMembers/members",
      { params: { size: 100 } }
    );
    return (data?.items || []) as MemberItem[];
  } catch {
    return [];
  }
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

/** 晚安计划主页面当前使用的主题模板 */
export interface PageTemplateInfo {
  template: string | null;
  pageName: string;
}

export async function getPageTemplate(): Promise<PageTemplateInfo> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/page-template`);
  return data as PageTemplateInfo;
}

/** 切换晚安计划主页面的主题模板 */
export async function savePageTemplate(template: string): Promise<void> {
  await axiosInstance.put(
    `${ADMIN_URL}/page-template`,
    { template },
    { headers: { "Content-Type": "application/json" } }
  );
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

export async function listSignups(page: number, size: number): Promise<SignupList> {
  const { data } = await axiosInstance.get(SIGNUPS_URL, {
    params: { page: page - 1, size }, // Halo 分页从 0 开始
  });
  return data as SignupList;
}

export async function deleteSignup(name: string): Promise<void> {
  await axiosInstance.delete(`${SIGNUPS_URL}/${name}`);
}

/** 下载导出 CSV（带 BOM），用 blob 触发浏览器下载。 */
export async function exportCsv(): Promise<void> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/-/export.csv`, {
    responseType: "blob",
  });
  const blob = new Blob([data], { type: "text/csv;charset=utf-8" });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  const now = new Date();
  const p = (n: number) => String(n).padStart(2, "0");
  a.download = `goodnight-signups-${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}.csv`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  URL.revokeObjectURL(url);
}

export async function sendNow(subject?: string, body?: string): Promise<{
  sent: number;
  failed: number;
  total: number;
}> {
  const { data } = await axiosInstance.post(
    `${SIGNUPS_URL}/-/send-now`,
    { subject: subject || null, body: body || null },
    { headers: { "Content-Type": "application/json" } }
  );
  return data;
}

/** 内容交换：随机打乱报名内容后返回配对结果（不落库） */
export interface SwapPair {
  to: string;
  school: string;
  email: string;
  wish: string;
  /** 这条晚安来自哪条报名（改动写回该报名） */
  name: string;
  from: string;
}

export async function getSwapPairs(): Promise<SwapPair[]> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/-/swap`);
  return (data || []) as SwapPair[];
}

/** 修改整条报名记录（称呼/邮箱/学校/校墙/晚安内容）。先取回完整对象再整体写回，避免丢字段。 */
export async function updateSignup(name: string, patch: {
  nickname?: string;
  email?: string;
  school?: string;
  wall?: string;
  wish?: string;
}): Promise<void> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/${name}`);
  await axiosInstance.put(
    `${SIGNUPS_URL}/${name}`,
    { ...data, spec: { ...(data?.spec || {}), ...patch } },
    { headers: { "Content-Type": "application/json" } }
  );
}

/** 修改某条报名的晚安内容（先取回完整对象再整体写回，避免丢字段）。 */
export async function updateSignupWish(name: string, wish: string): Promise<void> {
  const { data } = await axiosInstance.get(`${SIGNUPS_URL}/${name}`);
  await axiosInstance.put(
    `${SIGNUPS_URL}/${name}`,
    { ...data, spec: { ...(data?.spec || {}), wish } },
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

export async function getSchedule(): Promise<GoodnightSchedule | undefined> {
  try {
    const { data } = await axiosInstance.get(SCHEDULE_URL);
    return data as GoodnightSchedule;
  } catch {
    return undefined;
  }
}

/** 列出全部定时晚安信任务 */
export async function listLetters(): Promise<GoodnightLetter[]> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/letters`);
  return (data || []) as GoodnightLetter[];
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
  distributionMode?: "all" | "multi";
  letters?: TaskLetter[];
  assignByEmail?: Record<string, number>;
  assignBySchool?: Record<string, number>;
}): Promise<string> {
  const { data } = await axiosInstance.post(`${ADMIN_URL}/letters`, input, {
    headers: { "Content-Type": "application/json" },
  });
  return data?.name || "";
}

/** 删除一条任务 */
export async function deleteLetter(name: string): Promise<void> {
  await axiosInstance.delete(`${ADMIN_URL}/letters/${encodeURIComponent(name)}`);
}

/** 按单条任务内容发测试邮件到指定邮箱 */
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
    `${ADMIN_URL}/unsubscribes`,
    { email },
    { headers: { "Content-Type": "application/json" } }
  );
  return data?.ok === true;
}

export async function getSendStats(): Promise<SendStats> {
  const { data } = await axiosInstance.get(`${ADMIN_URL}/stats`);
  return data as SendStats;
}

export async function updateSchedule(spec: ScheduleSpec, resourceVersion?: string): Promise<void> {
  await axiosInstance.put(
    SCHEDULE_URL,
    {
      apiVersion: "goodnight.plugin.halo.run/v1alpha1",
      kind: "GoodnightSchedule",
      metadata: {
        name: "goodnight-mail-schedule",
        ...(resourceVersion ? { resourceVersion } : {}),
      },
      spec,
    },
    { headers: { "Content-Type": "application/json" } }
  );
}
