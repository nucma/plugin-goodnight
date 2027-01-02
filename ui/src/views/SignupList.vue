<script lang="ts" setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch, type Ref } from "vue";
import {
  Dialog,
  IconRefreshLine,
  Toast,
  VButton,
  VEmpty,
  VLoading,
  VPagination,
  VStatusDot,
} from "@halo-dev/components";
import {
  deleteLetter,
  deleteSignup,
  exportCsv,
  suggestSignupValues,
  getPublicConfig,
  getSettings,
  getTextLabels,
  getTextDefaults,
  listMembers,
  listLetters,
  getLetterDetail,
  listSignups,
  mailToSignup,
  saveLetter,
  toggleLetterEnabled as patchLetterEnabled,
  saveSettings,
  sendLetterNow,
  uploadLetterBody,
  uploadLetterBodyChunked,
  testUploadedBody,
  setUploadedChannel,
  testLetter,
  testMail,
  updateSignup,
  setExchangeConsent,
  listUnsubscribes,
  removeUnsubscribe,
  listWaitlist,
  deleteWaitlist,
  exportWaitlistCsv,
  sendWaitlist,
  getSendStats,
  getStatsMembers,
  clearSendStats,
  exportFailuresCsv,
  getSchedule,
  listFailureCandidates,
  startFailureResend,
  getFailureResendProgress,
  cancelFailureResend,
  previewLetter,
  getMailboxStatus,
  triggerMailboxCleanup,
  getMailboxMessages,
  deleteMailboxMessages,
  type MailboxMessagesView,
  type MailboxMessageItem,
  type MemberItem,
  type PublicConfig,
  type MailboxStatusView,
} from "@/api/signups";
import GnSelect, { type Option } from "@/components/GnSelect.vue";
import EvaluationPanel from "./EvaluationPanel.vue";
import type {
  Signup,
  GoodnightSettings,
  MailAccount,
  GoodnightLetter,
  UnsubscribeView,
  WaitlistView,
  SendStats,
  LetterPreview,
  FailureListView,
  ResendProgress,
  GoodnightSchedule,
} from "@/types/signup";

type Tab = "overview" | "list" | "schedule" | "waitlist" | "unsubscribe" | "stats" | "evaluation" | "settings";
const tab = ref<Tab>("overview");
const evaluationTotal = ref(0);

// ===== 统计 =====
const config = ref<PublicConfig>();
const total = ref(0);
let configSeq = 0;
async function refreshStats() {
  const seq = ++configSeq;
  try {
    const next = await getPublicConfig();
    if (seq !== configSeq) return;
    config.value = next;
  } catch { /* 名额卡片读不到不影响主流程 */ }
}
const quotaMode = computed<"total" | "perSchool">(() => config.value?.quotaMode || "total");
const signupStateText = computed(() => ({
  open: "开放中", closed: "已关闭", notStarted: "未开始", ended: "已结束",
}[config.value?.signupState || ""] || "未知"));
/** 白名单已报名总人数（所有学校合计，来自公开统计） */
const registeredTotal = computed(() => config.value?.totalUsed ?? total.value);
/** 顶部名额卡片：与后台名额模式一致，perSchool 显示「各校名额合计 / 已报名合计」 */
const quotaUsed = computed(() =>
  quotaMode.value === "perSchool"
    ? (registeredTotal.value ?? 0)
    : (config.value?.totalUsed ?? total.value)
);
const quotaLimit = computed(() =>
  quotaMode.value === "perSchool"
    ? (quotaTotal.value || 0)
    : (config.value?.totalQuota || 0)
);
const quotaPercent = computed(() => {
  const q = quotaLimit.value;
  const used = quotaUsed.value;
  return q > 0 ? Math.min(100, Math.round((used / q) * 100)) : 0;
});
const consoleUrl = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/console";
/** 报名起止时间校验：结束早于开始 / 已过期时提示 */
const signupTimeWarning = computed(() => {
  const s = settings.value?.signupStartAt;
  const e = settings.value?.signupEndAt;
  if (s && e && e <= s) return "结束时间早于开始时间，保存后不会开放报名。";
  if (e && e < nowLocalStamp()) return "结束时间已过，前台当前不可报名。";
  return "";
});
function nowLocalStamp(): string {
  const d = new Date();
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}`;
}

// ===== 发信邮箱「负责的学校」下拉 =====
const openSchoolDrop = ref<string | null>(null);
const schoolDropUp = ref(false);
const schoolDropSearch = ref("");
function toggleSchoolDrop(accId: string, event?: MouseEvent) {
  const willOpen = openSchoolDrop.value !== accId;
  if (willOpen && event) {
    // 下方空间不足时向上展开，避免被视口底部裁切
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect();
    schoolDropUp.value = rect.bottom > window.innerHeight * 0.62;
  }
  openSchoolDrop.value = willOpen ? accId : null;
  schoolDropSearch.value = "";
}
function filteredAccountSchools() {
  const kw = schoolDropSearch.value.trim().toLowerCase();
  if (!kw) return allSchools.value;
  return allSchools.value.filter(
    (o) => o.school.toLowerCase().includes(kw) || o.label.toLowerCase().includes(kw)
  );
}
function accountSchoolSummary(acc: MailAccount): string {
  if (!acc.schools || acc.schools.length === 0) return "留空 = 通用账号";
  return `已选 ${acc.schools.length} 所学校`;
}
function closeSchoolDropOnOutside(e: MouseEvent) {
  const target = e.target as HTMLElement;
  if (!target.closest(".gn-school-dd")) openSchoolDrop.value = null;
  if (!target.closest(".gn-add-dd")) addSchoolOpen.value = false;
}

// ===== 白名单「添加学校」下拉（替代原生 select，样式与发信邮箱下拉一致） =====
const addSchoolOpen = ref(false);
const addSchoolUp = ref(false);
function toggleAddSchool(event?: MouseEvent) {
  const willOpen = !addSchoolOpen.value;
  if (willOpen && event) {
    const rect = (event.currentTarget as HTMLElement).getBoundingClientRect();
    addSchoolUp.value = rect.bottom > window.innerHeight * 0.62;
  }
  addSchoolOpen.value = willOpen;
  memberSearch.value = "";
}
function pickAddSchool(school: string) {
  pendingSchool.value = school;
  addSchoolOpen.value = false;
  memberSearch.value = "";
}
/** 白名单名额总数：perSchool 模式=各校名额之和；total 模式=总名额 */
const quotaTotal = computed(() => {
  if (quotaMode.value === "perSchool") {
    const map = settings.value?.schoolQuotas || {};
    return (settings.value?.allowedSchools || []).reduce((sum, s) => sum + (Number(map[s]) || 0), 0);
  }
  return settings.value?.totalQuota || 0;
});

// ===== 报名列表 =====
const page = ref(1);
const size = ref(20);
const items = ref<Signup[]>([]);
const loading = ref(false);
const keyword = ref("");
const statusFilter = ref<string | undefined>(undefined);

const statusOptions = [
  { label: "全部状态", value: undefined },
  { label: "待处理", value: "PENDING" },
  { label: "已发信", value: "SENT" },
  { label: "发信失败", value: "FAILED" },
];

function formatDatetime(date?: string): string {
  if (!date) return "";
  const d = new Date(date);
  if (Number.isNaN(d.getTime())) return date;
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}
function statusText(status?: string): string {
  return status === "SENT" ? "已发信" : status === "FAILED" ? "发信失败" : "待处理";
}
function statusState(status?: string): "success" | "warning" | "error" {
  return status === "SENT" ? "success" : status === "FAILED" ? "error" : "warning";
}

const listError = ref("");
let listSeq = 0;
/** 定向选项（邮箱/学校/校墙）改为服务端联想，失败给出 UI 提示且带序号竞态保护（HALO-041/025） */
const suggestedEmails = ref<string[]>([]);
const suggestedSchools = ref<string[]>([]);
const suggestedWalls = ref<string[]>([]);
const suggestSeq = { email: 0, school: 0, wall: 0 };
const suggestTimers: Record<string, ReturnType<typeof setTimeout> | undefined> = {};
const suggestError = ref("");

async function loadSuggestions(field: "email" | "school" | "wall", keyword = "") {
  const seq = ++suggestSeq[field];
  try {
    const values = await suggestSignupValues(field, keyword, 50);
    if (seq !== suggestSeq[field]) return;
    suggestError.value = "";
    if (field === "email") suggestedEmails.value = values;
    else if (field === "school") suggestedSchools.value = values;
    else suggestedWalls.value = values;
  } catch (error) {
    if (seq !== suggestSeq[field]) return;
    console.error("加载定向联想选项失败", error);
    suggestError.value = "加载定向选项失败，请检查网络或权限后重试";
    Toast.error(suggestError.value);
  }
}

function onSuggestKeyword(field: "email" | "school" | "wall", keyword: string) {
  if (suggestTimers[field]) clearTimeout(suggestTimers[field]);
  suggestTimers[field] = setTimeout(() => void loadSuggestions(field, keyword), 250);
}

async function refreshSignupOptions() {
  await Promise.all([
    loadSuggestions("email"),
    loadSuggestions("school"),
    loadSuggestions("wall"),
  ]);
}

async function fetchList() {
  const seq = ++listSeq;
  loading.value = true;
  listError.value = "";
  try {
    const data = await listSignups(page.value, size.value, keyword.value, statusFilter.value);
    if (seq !== listSeq) return; // 丢弃过期响应，避免旧结果覆盖新搜索
    items.value = data.items || [];
    total.value = data.total || 0;
  } catch (error) {
    if (seq !== listSeq) return;
    console.error("加载报名列表失败", error);
    listError.value = "加载报名列表失败，请检查网络或权限后重试";
    Toast.error(listError.value);
    // 失败时保留已有数据并显式显示错误，不吞成空列表
  } finally {
    if (seq === listSeq) loading.value = false;
  }
}

watch([page, size, statusFilter], fetchList);
watch(statusFilter, () => { page.value = 1; });
let keywordTimer: ReturnType<typeof setTimeout> | undefined;
watch(keyword, () => {
  page.value = 1;
  if (keywordTimer) clearTimeout(keywordTimer);
  keywordTimer = setTimeout(() => void fetchList(), 250);
});
onMounted(() => {
  fetchList();
  void refreshSignupOptions();
  fetchLetters();
  loadExtras();
  fetchWaitlist();
  refreshStats();
  loadSettings();
  void fetchScheduleForResend();
  void fetchResendProgress(false);
  document.addEventListener("click", closeSchoolDropOnOutside);
});
watch(tab, (value) => {
  if (value === "schedule") {
    fetchLetters();
  }
  if (value === "unsubscribe") void fetchUnsubscribes();
  if (value === "stats") {
    void fetchStats();
    void fetchFailures();
    void fetchResendProgress(false);
  }
});
onBeforeUnmount(() => {
  clearResendPoll();
  stopMailboxPoll();
  document.removeEventListener("click", closeSchoolDropOnOutside);
});

const resettingSendLock = ref(false);
function confirmResetSendLock() {
  if (resettingSendLock.value) return;
  Dialog.warning({
    title: "重置损坏发信租约？",
    description: "仅当没有活跃发信批次且租约数据损坏/过期时生效；活跃批次不会被抢占。",
    confirmText: "确认重置",
    onConfirm: async () => {
      resettingSendLock.value = true;
      try {
        await axiosInstance.post("/apis/goodnight.plugin.halo.run/v1alpha1/send-lock/reset");
        Toast.success("发信租约已重置（若仍有活跃批次则未改动）");
      } catch (error: any) {
        Toast.error("重置发信租约失败：" + (error?.response?.data?.message || error?.message || "请稍后重试"));
      } finally {
        resettingSendLock.value = false;
      }
    },
  });
}

const consentBusy = ref<Record<string, boolean>>({});
async function applyExchangeConsent(signup: Signup, next: boolean) {
  const key = signup.metadata.name;
  if (consentBusy.value[key]) return;
  consentBusy.value[key] = true;
  try {
    await setExchangeConsent(key, next);
    signup.spec.exchangeSelected = next;
    Toast.success(next ? "已补录卡池公开同意，可进入交换卡池" : "已撤销卡池公开同意");
  } catch (error: any) {
    console.error("更新公开同意失败", error);
    Toast.error("更新公开同意失败：" + (error?.response?.data?.message || error?.message || "请稍后重试"));
  } finally {
    delete consentBusy.value[key];
  }
}

function toggleExchangeConsent(signup: Signup) {
  const key = signup.metadata.name;
  if (consentBusy.value[key]) return;
  const next = !signup.spec.exchangeSelected;
  Dialog.warning({
    title: next ? "补录卡池公开同意？" : "撤销卡池公开同意？",
    description: next
      ? `将「${signup.spec.nickname}（${signup.spec.email}）」标记为同意进入交换卡池，仅修改同意字段。`
      : `将撤销「${signup.spec.nickname}（${signup.spec.email}）」的卡池公开同意，该报名将退出公开交换卡池。`,
    confirmText: next ? "确认补录" : "确认撤销",
    onConfirm: () => applyExchangeConsent(signup, next),
  });
}

function removeSignup(signup: Signup) {
  Dialog.warning({
    title: "删除这条报名？",
    description: `将删除「${signup.spec.nickname}（${signup.spec.school}）」的报名，此操作不可恢复。`,
    confirmType: "danger",
    onConfirm: async () => {
      try {
        await deleteSignup(signup.metadata.name);
        items.value = items.value.filter((x) => x.metadata.name !== signup.metadata.name);
        total.value = Math.max(0, total.value - 1);
        Toast.success("删除成功");
        void refreshSignupOptions();
        void refreshStats();
      } catch (error) {
        console.error("删除报名失败", error);
        Toast.error("删除失败，请稍后重试");
      }
    },
  });
}

const exporting = ref(false);
async function handleExport() {
  exporting.value = true;
  try {
    await exportCsv();
    Toast.success("已开始下载报名表");
  } catch (error) {
    console.error("导出失败", error);
    Toast.error("导出失败，请稍后重试");
  } finally {
    exporting.value = false;
  }
}

// ===== 报名记录编辑（点晚安内容/邮箱进入，纠正邮箱与复制内容） =====
const editingSignup = ref<Signup | null>(null);
const signupForm = ref({ nickname: "", email: "", school: "", wall: "", wish: "" });
const signupSaving = ref(false);

function openSignupEditor(signup: Signup) {
  editingSignup.value = signup;
  signupForm.value = {
    nickname: signup.spec?.nickname || "",
    email: signup.spec?.email || "",
    school: signup.spec?.school || "",
    wall: signup.spec?.wall || "",
    wish: signup.spec?.wish || "",
  };
}
function closeSignupEditor() {
  editingSignup.value = null;
  signupSaving.value = false;
}
async function saveSignupEditor() {
  if (!editingSignup.value) return;
  const f = signupForm.value;
  if (!/^[^@\s,;]+@[^@\s,;]+\.[^@\s,;]{2,}$/.test(f.email.trim())) {
    Toast.warning("邮箱格式不正确");
    return;
  }
  signupSaving.value = true;
  try {
    await updateSignup(editingSignup.value.metadata.name, {
      nickname: f.nickname.trim(), email: f.email.trim().toLowerCase(),
      school: f.school.trim(), wall: f.wall.trim(), wish: f.wish.trim(),
    });
    Toast.success("报名信息已保存");
    closeSignupEditor();
    void refreshSignupOptions();
    await fetchList();
  } catch (error) {
    console.error("保存报名信息失败", error);
    Toast.error("保存失败，请稍后重试");
  } finally {
    signupSaving.value = false;
  }
}
async function copyWish(text: string) {
  try {
    await navigator.clipboard.writeText(text || "");
    Toast.success("晚安内容已复制");
  } catch {
    Toast.error("复制失败，请手动选择");
  }
}

// ===== 定时发信：多条独立任务 =====
const letters = ref<GoodnightLetter[]>([]);
const letterBaselines = ref<Record<string, string>>({});
const lettersLoading = ref(false);
const letterSaving = ref<Set<string>>(new Set());
const letterToggling = ref<Set<string>>(new Set());
const letterTesting = ref<Set<string>>(new Set());
const letterSendingNow = ref<Set<string>>(new Set());
const letterPreviews = ref<Record<string, LetterPreview>>({});
const previewLoading = ref<Set<string>>(new Set());
const uploadBusy = ref<Set<string>>(new Set());
const uploadCheck = ref<{
  name: string;
  title: string;
  fileName: string;
  admin: boolean;
  support: boolean;
  step: "ask" | "failed";
} | null>(null);
const testEmails = ref<Record<string, string>>({});
const testNames = ref<Record<string, string>>({});

/** 任务内容指纹（只比较可编辑的业务字段，忽略 uiId 等本地态） */
function letterSnapshot(letter: GoodnightLetter): string {
  const spec = (letter as any).spec || {};
  return JSON.stringify({
    title: letter.title,
    date: letter.date,
    time: letter.time,
    enabled: letter.enabled,
    sent: letter.sent,
    subject: letter.subject,
    mailSubject: spec.mailSubject,
    html: letter.html,
    dedicatedSender: letter.dedicatedSender,
    distributionMode: letter.distributionMode,
    shuffle: (letter as any).shuffle,
    letters: letter.letters,
    assignByEmail: spec.assignByEmail,
    assignBySchool: spec.assignBySchool,
    body: letter.body,
  });
}
function isLetterDirty(letter: GoodnightLetter): boolean {
  if (!letter?.name) return false;
  const base = letterBaselines.value[letter.name];
  return base !== undefined && base !== letterSnapshot(letter);
}
const isAnyLetterDirty = computed(() => letters.value.some((l) => isLetterDirty(l)));

function splitSendAt(sendAt?: string): { date: string; time: string } {
  if (!sendAt) return { date: "", time: "21:00" };
  const [d, t] = sendAt.split("T");
  return { date: d || "", time: (t || "21:00").slice(0, 5) };
}
function combineSendAt(letter: GoodnightLetter): string {
  return letter.date && letter.time ? `${letter.date}T${letter.time}` : "";
}

function isBodyRef(value: unknown): value is string {
  return typeof value === "string" && value.startsWith("gnbody:");
}

const letterBodiesLoading = new Set<string>();

/** 按需拉取单条任务的完整正文：只填本地仍是 gnbody: 引用的槽位，绝不覆盖用户已改/已加载的内容 */
async function loadLetterBodies(letter: GoodnightLetter) {
  const name = letter.name;
  if (!name || letterBodiesLoading.has(name)) return;
  const needsBody = (letter.letters || []).some((o) => isBodyRef(o?.body)) || isBodyRef(letter.body);
  if (!needsBody) return;
  letterBodiesLoading.add(name);
  try {
    const detail = await getLetterDetail(name);
    // 从当前 letters.value 重新定位响应式对象（期间列表可能被后台刷新替换过）
    const current = letters.value.find((l) => l.name === name) as any;
    if (!current) return;
    const detailLetters: any[] = (detail.letters && detail.letters.length)
      ? detail.letters
      : [{ title: detail.subject || "", body: detail.body || "", enabled: true, uploadedFileName: detail.uploadedFileName || "" }];
    const wasDirty = isLetterDirty(current);
    const localLetters: any[] = current.letters || [];
    for (let j = 0; j < localLetters.length; j++) {
      if (isBodyRef(localLetters[j]?.body) && detailLetters[j] && !isBodyRef(detailLetters[j].body)) {
        localLetters[j].body = detailLetters[j].body;
        if (localLetters[j].uploadedFileName !== undefined) {
          localLetters[j].uploadedFileName = localLetters[j].uploadedFileName || detailLetters[j].uploadedFileName || "";
        }
      }
    }
    if (isBodyRef(current.body) && detail.body) current.body = detail.body;
    // 仅补齐服务端正文引用，不算用户编辑；同步基线避免被误判为未保存
    if (!wasDirty) {
      letterBaselines.value = { ...letterBaselines.value, [name]: letterSnapshot(current) };
    }
  } catch (error) {
    console.error("加载任务正文失败", error);
  } finally {
    letterBodiesLoading.delete(name);
  }
}

let lettersSeq = 0;
async function fetchLetters() {
  const seq = ++lettersSeq;
  lettersLoading.value = true;
  try {
    const list = await listLetters();
    if (seq !== lettersSeq) return;
    const prevByName = new Map(letters.value.filter((l) => l.name).map((l) => [l.name, l] as const));
    const next = list.map((item, i) => {
      const prev = item.name ? prevByName.get(item.name) : undefined;
      const parts = splitSendAt(item.sendAt);
      const mapped: any = { ...item, date: parts.date, time: parts.time, uiId: prev?.uiId || item.name || `task-${i}` };
      /* 旧任务只有任务级正文时，转成第一封信；任务永远至少有一封，第一封始终生效 */
      if (!mapped.letters || mapped.letters.length === 0) {
        mapped.letters = [{
          title: mapped.subject || "",
          body: prev && !isBodyRef(prev.body) && prev.body ? prev.body : (mapped.body || ""),
          uploadedFileName: mapped.uploadedFileName || "",
          enabled: true,
        }];
      } else if (prev?.letters) {
        // 列表接口只回引用：本地已经加载/编辑过的正文继续沿用，避免把编辑框里的正文冲成引用
        mapped.letters = mapped.letters.map((one: any, j: number) => {
          const localOne = prev.letters?.[j];
          if (one && isBodyRef(one.body) && localOne?.body && !isBodyRef(localOne.body)) {
            return { ...one, body: localOne.body };
          }
          return one;
        });
      }
      return mapped;
    });
    const nextBase: Record<string, string> = {};
    for (const item of next) {
      if (!item.name) continue;
      const prev = prevByName.get(item.name);
      // 已在编辑且未保存的任务：保留旧基线，确保仍被识别为 dirty
      if (prev && letterBaselines.value[item.name] !== undefined
          && letterBaselines.value[item.name] !== letterSnapshot(prev)) {
        nextBase[item.name] = letterBaselines.value[item.name];
      } else {
        nextBase[item.name] = letterSnapshot(item);
      }
    }
    letterBaselines.value = nextBase;
    letters.value = next;
    // 已展开的任务后台补齐正文（懒加载，不阻塞按钮转圈）
    for (const mapped of next) {
      if (mapped.name && expandedTasks.value[ mapped.uiId || mapped.name ] === true) {
        void loadLetterBodies(mapped);
      }
    }
  } catch (error) {
    console.error("加载定时发信任务失败", error);
    Toast.error("加载定时任务失败");
  } finally {
    if (seq === lettersSeq) lettersLoading.value = false;
  }
}

/** 折叠菜单：每条任务用稳定 key，未保存的新任务用本地 id */
const expandedTasks = ref<Record<string, boolean>>({});
function taskUiKey(letter: GoodnightLetter): string {
  return letter.uiId || taskKey(letter);
}
function isTaskExpanded(letter: GoodnightLetter): boolean {
  return expandedTasks.value[taskUiKey(letter)] === true;
}
function toggleTask(letter: GoodnightLetter) {
  const key = taskUiKey(letter);
  expandedTasks.value[key] = !expandedTasks.value[key];
  if (expandedTasks.value[key] && letter.name) {
    void loadLetterBodies(letter);
    void loadLetterPreview(letter);
  }
}

function addLetter() {
  const uiId = `new-${Date.now()}`;
  expandedTasks.value[uiId] = true;
  letters.value.unshift({
    name: "",
    uiId,
    title: `第 ${letters.value.length + 1} 封信`,
    enabled: true,
    sendAt: "",
    subject: "今晚，也祝你晚安 · 全国校园自媒体联盟",
    body: "",
    html: false,
    sent: false,
    message: "",
    nextRunAt: "",
    lastRunAt: "",
    distributionMode: "all",
    letters: [{ title: "", body: "", uploadedFileName: "", enabled: true }],
    assignByEmail: {},
    assignBySchool: {},
    date: "",
    time: "21:00",
  });
}

// ===== 退订名单 =====
const unsubscribes = ref<UnsubscribeView[]>([]);
const unsubscribeLoading = ref(false);
/** 只显示有邮箱的有效退订记录（前端再兜一层） */
const validUnsubscribes = computed(() =>
  (unsubscribes.value || []).filter((u) => !!(u.email || '').trim())
);

async function fetchUnsubscribes() {
  unsubscribeLoading.value = true;
  // 登录态过期时接口返回 302/HTML，可能挂起；超时后强制结束 loading
  const timer = setTimeout(() => { unsubscribeLoading.value = false; }, 8000);
  try {
    const list = await listUnsubscribes();
    unsubscribes.value = Array.isArray(list) ? list : [];
  } catch (error) {
    console.error("加载退订名单失败", error);
    unsubscribes.value = [];
  } finally {
    clearTimeout(timer);
    unsubscribeLoading.value = false;
  }
}

async function restoreUnsubscribe(email: string) {
  try {
    const ok = await removeUnsubscribe(email);
    if (ok) {
      unsubscribes.value = unsubscribes.value.filter((x) => x.email !== email);
      Toast.success("已恢复发信");
    } else {
      Toast.error("操作失败");
    }
  } catch (error) {
    Toast.error("操作失败");
  }
}

function addTaskLetter(letter: GoodnightLetter) {

  if (!letter.letters) letter.letters = [];

  letter.letters.push({
    title: "",
    body: "",
    uploadedFileName: "",
    enabled: true,
  });

}



// ===== 定向分配选择器 =====

const assignEmailKey = ref<Record<string, string>>({});   // letter.name → 选中的邮箱

const assignEmailIdx = ref<Record<string, number>>({});   // letter.name → 选中的信件序号(0 起)

const assignSchoolKey = ref<Record<string, string>>({});

const assignSchoolIdx = ref<Record<string, number>>({});



function taskKey(letter: GoodnightLetter): string {

  return letter.name || 'new';

}

function enabledCount(letter: GoodnightLetter): number {

  return (letter.letters || []).filter((x) => x.enabled).length;

}

function firstEnabledLetter(letter: GoodnightLetter) {
  return (letter.letters || []).find((x) => x.enabled) || null;
}

/** 任务级正文只为兼容旧字段：始终取第一封信，保证一封时全员收到同一封。 */
function taskSavePayload(letter: GoodnightLetter, enabled: boolean) {
  const first = firstEnabledLetter(letter);
  return {
    title: letter.title,
    enabled,
    sendAt: combineSendAt(letter),
    html: letter.html,
    subject: first?.title || "",
    // 有启用信时后端会自动用首封信正文回填任务级正文；这里不再重复发一份，
    // 否则大正文（如第四晚 6MB HTML）会在 JSON 里出现两遍，超过 Halo 10MB 请求体上限导致保存 500。
    body: first ? "" : letter.body || "",
    bodySource: letter.bodySource || (letter.uploadedFileName ? "upload" : "manual"),
    uploadedFileName: letter.uploadedFileName || "",
    dedicatedSender: !!letter.dedicatedSender,
    distributionMode: (enabledCount(letter) > 1 ? "multi" : "all") as "all" | "multi",
    letters: letter.letters || [],
    assignByEmail: letter.assignByEmail || {},
    assignBySchool: letter.assignBySchool || {},
  };
}

/** 超过该字符数的正文走分片上传，避免单个保存请求超过 Halo 10MB 缓冲上限。 */
const LARGE_BODY_CHARS = 300_000;
/** 同一份大正文在本次页面会话里只上传一次，启停开关/重复保存直接复用正文引用。 */
const chunkedRefCache = new Map<string, string>();

function bodyFingerprint(fileName: string, body: string): string {
  let hash = 5381;
  for (let i = 0; i < body.length; i++) {
    hash = ((hash << 5) + hash + body.charCodeAt(i)) | 0;
  }
  return `${fileName}|${body.length}|${hash}`;
}

async function bodyValueForSave(
  fileName: string,
  body: string,
  onProgress?: (done: number, total: number) => void
): Promise<string> {
  if (!body || body.length <= LARGE_BODY_CHARS || body.startsWith("gnbody:")) return body;
  const key = bodyFingerprint(fileName, body);
  const cached = chunkedRefCache.get(key);
  if (cached) return cached;
  const stored = await uploadLetterBodyChunked(fileName, body, onProgress);
  if (stored) {
    if (chunkedRefCache.size >= 8) {
      const oldest = chunkedRefCache.keys().next().value;
      if (oldest) chunkedRefCache.delete(oldest);
    }
    chunkedRefCache.set(key, stored);
  }
  return stored || body;
}

/** 保存前把大正文换成服务端外置引用，其余字段与 taskSavePayload 完全一致。 */
async function prepareTaskSavePayload(letter: GoodnightLetter, enabled: boolean, onStage?: (s: string) => void) {
  const base = taskSavePayload(letter, enabled);
  const progress = (done: number, total: number) =>
    onStage?.(total > 1 ? `上传正文 ${done}/${total}` : "上传正文");
  let body = await bodyValueForSave(base.uploadedFileName || "letter-1.html", base.body, progress);
  const letters: any[] = [];
  for (let i = 0; i < (base.letters || []).length; i++) {
    const one: any = base.letters[i];
    const original = one?.body || "";
    if (original.length > LARGE_BODY_CHARS && !original.startsWith("gnbody:")) {
      const fileName = one?.uploadedFileName || one?.title || `letter-${i + 1}.html`;
      const stored = await bodyValueForSave(fileName, original, progress);
      letters.push({ ...one, body: stored });
    } else {
      letters.push(one);
    }
  }
  return { ...base, body, letters };
}

function letterLabel(letter: GoodnightLetter, idx: number): string {
  const one = letter.letters?.[idx];
  return `第 ${idx + 1} 封${one?.title ? ' · ' + one.title : ''}`;
}

function addEmailAssign(letter: GoodnightLetter) {

  const k = taskKey(letter);

  const email = (assignEmailKey.value[k] || '').trim();

  const idx = assignEmailIdx.value[k];

  if (!email) { Toast.warning('请选择报名者'); return; }

  if (idx === undefined || idx === null) { Toast.warning('请选择第几封'); return; }

  if (!letter.assignByEmail) letter.assignByEmail = {};

  letter.assignByEmail[email] = idx;

  assignEmailKey.value[k] = '';

}

function removeEmailAssign(letter: GoodnightLetter, email: string) {

  if (letter.assignByEmail) delete letter.assignByEmail[email];

}

function addSchoolAssign(letter: GoodnightLetter) {

  const k = taskKey(letter);

  const school = (assignSchoolKey.value[k] || '').trim();

  const idx = assignSchoolIdx.value[k];

  if (!school) { Toast.warning('请选择学校'); return; }

  if (idx === undefined || idx === null) { Toast.warning('请选择第几封'); return; }

  if (!letter.assignBySchool) letter.assignBySchool = {};

  letter.assignBySchool[school] = idx;

  assignSchoolKey.value[k] = '';

}

function removeSchoolAssign(letter: GoodnightLetter, school: string) {

  if (letter.assignBySchool) delete letter.assignBySchool[school];

}

/** 定向选项均来自服务端联想接口，不再把全量报名塞进浏览器 */
const emailOptions = computed<Option[]>(() =>
  suggestedEmails.value.map((email) => ({ label: email, value: email }))
);
const wallSelectOptions = computed<Option[]>(() =>
  suggestedWalls.value.map((wall) => ({ label: wall, value: wall }))
);
const schoolSelectOptions = computed<Option[]>(() =>
  suggestedSchools.value.map((sch) => ({ label: sch, value: sch }))
);

function letterOptions(letter: GoodnightLetter): Option[] {

  return Array.from({ length: enabledCount(letter) }, (_, i) => ({

    label: letterLabel(letter, i),

    value: i,

  }));

}

// ===== 发信统计（以校墙为主） =====
const stats = ref<SendStats | null>(null);
const statsLoading = ref(false);
const schoolStatRows = computed(() => stats.value?.bySchool || []);
const schoolStatTotalSignups = computed(() =>
  schoolStatRows.value.reduce((sum, row) => sum + row.signups, 0));
const schoolStatTotalSent = computed(() =>
  schoolStatRows.value.reduce((sum, row) => sum + row.sent, 0));

function schoolRate(signups: number, sent: number): number {
  return signups > 0 ? Math.min(100, Math.round((sent / signups) * 100)) : 0;
}

/** 按学校懒加载统计成员明细（manage 专属接口；服务端索引分页，展开只拉一页，不循环拉全部分页）。 */
type SchoolMember = { email: string; name: string; status: string; count: number };
const schoolMemberCache = reactive<Record<string, SchoolMember[]>>({});
const schoolMemberLoading = reactive<Record<string, boolean>>({});
const schoolMemberError = reactive<Record<string, string>>({});
const schoolMemberTotal = reactive<Record<string, number>>({});
const schoolMemberPage = reactive<Record<string, number>>({});

async function loadSchoolMembers(school: string, append = false) {
  if (!school || schoolMemberLoading[school]) return;
  if (!append && schoolMemberCache[school]) return;
  const page = append ? (schoolMemberPage[school] ?? 0) + 1 : 0;
  schoolMemberLoading[school] = true;
  schoolMemberError[school] = "";
  try {
    const counts = new Map((stats.value?.byUser || []).map((u) => [u.user, u.count]));
    const byEmail = new Map<string, SchoolMember>((append ? schoolMemberCache[school] || [] : [])
      .map((m) => [m.email.toLowerCase(), m]));
    const view = await getStatsMembers(school, page, 200);
    for (const item of view.items || []) {
      const email = (item.email || "").trim();
      if (!email || byEmail.has(email.toLowerCase())) continue;
      const nickname = item.nickname || "";
      byEmail.set(email.toLowerCase(), {
        email,
        name: nickname || email,
        status: item.status || "",
        count: counts.get(`${nickname} <${email}>`) || 0,
      });
    }
    schoolMemberCache[school] = Array.from(byEmail.values())
      .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
    schoolMemberTotal[school] = view.total || 0;
    schoolMemberPage[school] = page;
  } catch (error) {
    schoolMemberError[school] = "加载成员明细失败（需要管理权限）";
    console.error("加载统计成员明细失败", error);
  } finally {
    schoolMemberLoading[school] = false;
  }
}

function onSchoolToggle(school: string, event: Event) {
  if ((event.target as HTMLDetailsElement)?.open) void loadSchoolMembers(school);
}

async function fetchStats() {
  statsLoading.value = true;
  for (const key of Object.keys(schoolMemberCache)) delete schoolMemberCache[key];
  for (const key of Object.keys(schoolMemberTotal)) delete schoolMemberTotal[key];
  for (const key of Object.keys(schoolMemberPage)) delete schoolMemberPage[key];
  try {
    // 统计与成员投影均由服务端聚合接口一次返回，不再在前端拉 10000 条报名
    stats.value = await getSendStats();
  } catch (error) {
    console.error("加载发信统计失败", error);
    Toast.error("加载发信统计失败，请稍后重试");
  } finally {
    statsLoading.value = false;
  }
}

async function doRefreshAll() {
  await Promise.all([
    fetchList(), refreshSignupOptions(), fetchLetters(), fetchWaitlist(),
    refreshStats(), fetchStats(), loadSettings(),
  ]);
}

/** 刷新前保护未保存编辑：设置或定时任务有未保存修改时先确认（HALO-041） */
async function refreshAllForOverview() {
  if (isSettingsDirty.value || isAnyLetterDirty.value) {
    Dialog.warning({
      title: "有未保存的编辑",
      description: "当前设置或定时任务存在未保存的修改，刷新将丢弃这些修改。是否仍要刷新？",
      confirmText: "放弃修改并刷新",
      onConfirm: () => void doRefreshAll(),
    });
    return;
  }
  await doRefreshAll();
}

function clearStats() {
  if (resendProgress.value?.running) {
    Toast.warning("补发任务进行中，请结束后再清除统计");
    return;
  }
  Dialog.warning({
    title: "清除发信统计？",
    description: "将删除全部发信记录与参与次数统计。报名数据、名额和候补名单不受影响，此操作不可恢复。",
    confirmType: "danger",
    onConfirm: async () => {
      statsLoading.value = true;
      try {
        await clearSendStats();
        Toast.success("发信统计已清除");
        await fetchStats();
      } catch (error) {
        console.error("清除发信统计失败", error);
        Toast.error("清除失败");
      } finally {
        statsLoading.value = false;
      }
    },
  });
}

function loadExtras() {
  void fetchUnsubscribes();
}

// ===== 发信失败补发 =====
const resendCard = ref<HTMLElement | null>(null);
const failures = ref<FailureListView | null>(null);
const failuresLoading = ref(false);
const scheduleConfig = ref<GoodnightSchedule | undefined>(undefined);
const resendSourceType = ref<"letter" | "schedule" | "custom">("letter");
const resendLetterName = ref("");
const resendSubject = ref("");
const resendBody = ref("");
const resendHtml = ref(false);
const resendSelected = ref<string[]>([]);
const resendProgress = ref<ResendProgress | null>(null);
const resendStarting = ref(false);
const resendCancelling = ref(false);
const resendDefaultsReady = ref(false);
// false = 严格失败名单；true = 从全部未退订报名者中手动勾选（用于状态被覆盖成全成功的情况）
const resendAllPool = ref(false);
let resendPollTimer: ReturnType<typeof setTimeout> | null = null;
let resendObservedRunning = false;

function clearResendPoll() {
  if (resendPollTimer) {
    clearTimeout(resendPollTimer);
    resendPollTimer = null;
  }
}

function scheduleResendPoll() {
  clearResendPoll();
  resendPollTimer = setTimeout(() => {
    resendPollTimer = null;
    void fetchResendProgress(true);
  }, 2000);
}

const resendAllChecked = computed(() => {
  const list = failures.value?.items || [];
  return list.length > 0 && resendSelected.value.length === list.length;
});
const resendPercent = computed(() => {
  const p = resendProgress.value;
  if (!p || p.total <= 0) return 0;
  return Math.min(100, Math.round((p.done * 100) / p.total));
});
const resendStateText = computed(() => {
  const map: Record<string, string> = {
    IDLE: "未开始", RUNNING: "补发中", COMPLETED: "已完成",
    CANCELLED: "已取消", ABORTED: "已自动停止", FAILED: "失败",
  };
  return map[resendProgress.value?.state || "IDLE"] || "未开始";
});
const resendSourceText = computed(() => {
  if (resendSourceType.value === "letter") {
    const l = letters.value.find((item) => item.name === resendLetterName.value);
    return l ? `「${l.title || l.name}」` : "未选择任务";
  }
  if (resendSourceType.value === "schedule") return "「旧版定时配置」";
  return `「手动正文：${resendSubject.value.trim() || "默认晚安主题"}」`;
});
const resendEstimateText = computed(() => {
  const sec = Math.round(resendSelected.value.length * 5);
  if (sec < 60) return `约 ${Math.max(5, sec)} 秒`;
  return `约 ${(sec / 60).toFixed(sec < 600 ? 1 : 0)} 分钟`;
});
const canStartResend = computed(() => {
  if (resendProgress.value?.running || resendStarting.value) return false;
  if (failuresLoading.value) return false;
  if (resendSelected.value.length === 0) return false;
  if (resendSourceType.value === "letter") return !!resendLetterName.value;
  if (resendSourceType.value === "custom") return !!resendBody.value.trim();
  return true;
});

function errorMessageOf(error: unknown, fallback: string): string {
  const e = error as { response?: { data?: { message?: string } } } | null;
  return e?.response?.data?.message || fallback;
}

async function fetchScheduleForResend() {
  scheduleConfig.value = await getSchedule();
  if (!resendBody.value && scheduleConfig.value?.spec?.mailBody) {
    resendBody.value = scheduleConfig.value.spec.mailBody;
    resendSubject.value = scheduleConfig.value.spec.mailSubject || "";
  }
}

function applyDefaultResendSource() {
  // 优先匹配失败记录里最近出现的主题；否则选最近执行过的定时任务。
  const subjectCount = new Map<string, number>();
  for (const item of failures.value?.items || []) {
    const s = (item.lastSubject || "").trim();
    if (s) subjectCount.set(s, (subjectCount.get(s) || 0) + 1);
  }
  const topSubject = Array.from(subjectCount.entries()).sort((a, b) => b[1] - a[1])[0]?.[0];
  let picked: GoodnightLetter | undefined;
  if (topSubject) {
    picked = letters.value.find(
      (l) => l.subject === topSubject || l.letters?.[0]?.title === topSubject
    );
  }
  if (!picked && letters.value.length) {
    const byLastRun = letters.value.filter((l) => l.lastRunAt).sort(
      (a, b) => (b.lastRunAt || "").localeCompare(a.lastRunAt || "")
    );
    picked = byLastRun[0] || letters.value[0];
  }
  if (picked) {
    resendSourceType.value = "letter";
    resendLetterName.value = picked.name;
  } else if (scheduleConfig.value?.spec?.mailBody) {
    resendSourceType.value = "schedule";
  } else {
    resendSourceType.value = "custom";
  }
}

async function fetchFailures(resetSelection = true) {
  if (!resendDefaultsReady.value) {
    await Promise.all([fetchLetters(), fetchScheduleForResend()]);
  }
  failuresLoading.value = true;
  try {
    const data = await listFailureCandidates(
      resendSourceType.value,
      resendSourceType.value === "letter" ? resendLetterName.value : "",
      resendAllPool.value
    );
    failures.value = data;
    if (resetSelection) {
      // 手动全部池模式默认不勾选任何人，避免误点全量重发；由管理员明确勾选
      resendSelected.value = resendAllPool.value ? [] : data.items.map((i) => i.email);
    }
    if (!resendDefaultsReady.value) {
      applyDefaultResendSource();
      resendDefaultsReady.value = true;
      if (resendSourceType.value === "letter" && resendLetterName.value) {
        failures.value = await listFailureCandidates("letter", resendLetterName.value, resendAllPool.value);
      }
    }
  } catch (error) {
    console.error("加载发信失败名单失败", error);
    Toast.error(errorMessageOf(error, "加载失败名单失败"));
  } finally {
    failuresLoading.value = false;
  }
}

function onResendSourceChange() {
  void fetchFailures(false);
}

function switchResendPool(all: boolean) {
  if (resendAllPool.value === all || resendProgress.value?.running) return;
  resendAllPool.value = all;
  void fetchFailures(true);
}

function toggleAllResend(event: Event) {
  const checked = (event.target as HTMLInputElement).checked;
  resendSelected.value = checked ? (failures.value?.items || []).map((i) => i.email) : [];
}

function applyResendProgress(p: ResendProgress) {
  const wasRunning = resendProgress.value?.running || resendObservedRunning;
  resendProgress.value = p;
  if (p.running) {
    resendObservedRunning = true;
    scheduleResendPoll();
  } else {
    clearResendPoll();
    if (wasRunning) {
      resendObservedRunning = false;
      if (p.state === "COMPLETED") Toast.success(p.message || "补发完成");
      else Toast.warning(p.message || "补发已结束");
      void Promise.all([fetchStats(), fetchList(), fetchLetters(), fetchFailures(true)]);
    }
  }
}

async function fetchResendProgress(poll: boolean) {
  try {
    const p = await getFailureResendProgress();
    applyResendProgress(p);
    if (poll && !p.running) clearResendPoll();
  } catch (error) {
    console.error("查询补发进度失败", error);
    if (poll) scheduleResendPoll();
  }
}

function goToResend() {
  tab.value = "stats";
  void fetchFailures();
  void fetchResendProgress(false);
  void nextTick(() => {
    resendCard.value?.scrollIntoView({ behavior: "smooth", block: "start" });
  });
}

function startResend() {
  if (resendSelected.value.length === 0) {
    Toast.warning("请先勾选要补发的人员");
    return;
  }
  if (resendSourceType.value === "letter" && !resendLetterName.value) {
    Toast.warning("请选择用于补发的定时发信任务");
    return;
  }
  if (resendSourceType.value === "custom" && !resendBody.value.trim()) {
    Toast.warning("请填写补发邮件正文");
    return;
  }
  Dialog.warning({
    title: `给选中的 ${resendSelected.value.length} 位报名者补发？`,
    description: `将使用 ${resendSourceText.value} 的内容逐封补发，每封之间随机间隔 3～5 秒，预计 ${resendEstimateText.value}。补发走已配置的 SMTP 通道（独立 SMTP 优先，其次 Halo 系统邮箱），不回落通知中心；连续 3 封失败会自动停止，请确认发信邮箱容量与授权码正常。`,
    confirmType: "primary",
    onConfirm: async () => {
      resendStarting.value = true;
      try {
        const p = await startFailureResend({
          sourceType: resendSourceType.value,
          letterName: resendSourceType.value === "letter" ? resendLetterName.value : null,
          subject: resendSubject.value,
          body: resendBody.value,
          html: resendHtml.value,
          emails: resendSelected.value,
        });
        applyResendProgress(p);
        Toast.success("已开始后台补发，可在本页查看实时进度");
      } catch (error) {
        console.error("启动失败补发失败", error);
        Toast.error(errorMessageOf(error, "启动补发失败"));
        await fetchResendProgress(false);
      } finally {
        resendStarting.value = false;
      }
    },
  });
}

async function cancelResend() {
  resendCancelling.value = true;
  try {
    const p = await cancelFailureResend();
    resendProgress.value = p;
    Toast.success("已请求取消补发，当前发送间隙结束后停止");
  } catch (error) {
    Toast.error(errorMessageOf(error, "取消失败"));
  } finally {
    resendCancelling.value = false;
  }
}


function markBusy(set: Ref<Set<string>>, key: string, busy: boolean) {
  const next = new Set(set.value);
  if (busy) next.add(key);
  else next.delete(key);
  set.value = next;
}

/** 启停开关即时写后端，不必再点「保存任务」；未保存的新任务只改本地状态 */
async function toggleLetterEnabled(letter: GoodnightLetter, event?: Event) {
  const target = event?.target as HTMLInputElement | undefined;
  const enabled = target ? !!target.checked : !letter.enabled;
  /* 重复 change 或目标状态与当前一致时直接忽略，避免「开了又关」 */
  if (letter.enabled === enabled) return;
  const key = letter.name || "new";
  if (letterToggling.value.has(key)) return;
  const busy = new Set(letterToggling.value);
  busy.add(key);
  letterToggling.value = busy;
  letter.enabled = enabled;
  if (!letter.name) {
    const done = new Set(letterToggling.value);
    done.delete(key);
    letterToggling.value = done;
    return;
  }
  markBusy(letterSaving, key, true);
  try {
    // 只写后端 enabled 字段，绝不把当前未保存的正文/配置整包保存（HALO-041）
    await patchLetterEnabled(letter.name, enabled);
    const base = letterBaselines.value[letter.name];
    if (base !== undefined) {
      const parsed = JSON.parse(base);
      parsed.enabled = enabled;
      letterBaselines.value = { ...letterBaselines.value, [letter.name]: JSON.stringify(parsed) };
    }
    Toast.success(enabled ? "任务已启用" : "任务已停用");
    // 后台轻量刷新状态标签（只回元数据，体积小），不再阻塞按钮 loading
    void fetchLetters();
  } catch (error) {
    letter.enabled = !enabled;
    console.error("切换任务启停失败", error);
    Toast.error("操作失败，请稍后重试");
  } finally {
    markBusy(letterSaving, key, false);
    const done = new Set(letterToggling.value);
    done.delete(key);
    letterToggling.value = done;
  }
}

const letterSaveStage = ref<Record<string, string>>({});

async function saveOneLetter(letter: GoodnightLetter) {
  if (!letter.date) {
    Toast.warning("请选择发送日期");
    return;
  }
  const key = letter.name || "new";
  if (letterSaving.value.has(key)) return;
  const oldKey = taskUiKey(letter);
  markBusy(letterSaving, key, true);
  letterSaveStage.value = { ...letterSaveStage.value, [key]: "准备中" };
  const setStage = (s: string) => {
    letterSaveStage.value = { ...letterSaveStage.value, [key]: s };
  };
  try {
    setStage("上传正文");
    const payload = await prepareTaskSavePayload(letter, letter.enabled, setStage);
    setStage("保存中");
    const savedName = await saveLetter({
      ...(letter.name ? { name: letter.name } : {}),
      ...payload,
    });
    // 本地已是最新内容，直接保留展开状态与正文，不再 await 全量拉列表阻塞转圈
    if (!letter.name && savedName) {
      letter.name = savedName;
    }
    if (savedName || letter.name) {
      expandedTasks.value[oldKey] = true;
      expandedTasks.value[letter.name] = true;
    }
    if (letter.name) {
      letterBaselines.value = { ...letterBaselines.value, [letter.name]: letterSnapshot(letter) };
    }
    Toast.success("任务已保存");
    void fetchLetters();
  } catch (error) {
    console.error("保存任务失败", error);
    const status = (error as { response?: { status?: number } })?.response?.status;
    const respData = (error as { response?: { data?: { message?: string; detail?: string } } })?.response?.data;
    const errMsg = (error as { message?: string; code?: string })?.message || "";
    const reason = status === 413
      ? "分片大小超出服务器限制（413），请联系管理员调大上传限制"
      : status === 403
        ? "没有保存权限（需晚安计划管理权限）"
        : (respData?.message || respData?.detail || (status ? `服务器返回 ${status}` : "") || (errMsg.includes("timeout") ? "请求超时，请重试" : errMsg) || "请稍后重试");
    Toast.error(`保存失败：${reason}`, { duration: 8000 } as any);
  } finally {
    markBusy(letterSaving, key, false);
    const next = { ...letterSaveStage.value };
    delete next[key];
    letterSaveStage.value = next;
  }
}

async function removeLetter(letter: GoodnightLetter) {
  if (!letter.name) {
    delete expandedTasks.value[taskUiKey(letter)];
    letters.value = letters.value.filter((l) => l !== letter);
    return;
  }
  Dialog.warning({
    title: "删除这条定时任务？",
    description: `「${letter.title || "未命名"}」删除后不可恢复。`,
    confirmType: "danger",
    onConfirm: async () => {
      try {
        await deleteLetter(letter.name);
        letters.value = letters.value.filter((x) => x.name !== letter.name);
        delete expandedTasks.value[taskUiKey(letter)];
        Toast.success("任务已删除");
      } catch (error) {
        console.error("删除任务失败", error);
        Toast.error("删除失败，请稍后重试");
      }
    },
  });
}

async function testOneLetter(letter: GoodnightLetter) {
  if (!letter.name) {
    Toast.warning("请先保存任务再测试");
    return;
  }
  if (isLetterDirty(letter)) {
    Toast.warning("当前任务有未保存的编辑，测试邮件将使用已保存版本；请先保存任务再测试");
    return;
  }
  const email = (testEmails.value[letter.name] || "").trim();
  if (!email) {
    Toast.warning("请填写测试收件邮箱");
    return;
  }
  const testName = (testNames.value[letter.name] || "").trim();
  markBusy(letterTesting, letter.name, true);
  try {
    const ok = await testLetter(letter.name, email, testName);
    if (ok) Toast.success(`测试邮件已发往 ${email}`);
    else Toast.error("发送失败，请检查发信邮箱配置");
  } catch (error) {
    console.error("测试发信失败", error);
    Toast.error("测试发信失败，请稍后重试");
  } finally {
    markBusy(letterTesting, letter.name, false);
  }
}

/** 与后端同样的内容级识别：有 HTML 标记就原样用，纯文本才按行包 <p>。 */
function parseLetterFile(fileName: string, raw: string): string {
  const lower = fileName.toLowerCase();
  const text = raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw;
  const head = text.slice(0, 600).toLowerCase();
  const htmlHints = ['<!doctype html', '<html', '<head', '<body', '<!--',
    '<div', '<p', '<br', '<h1', '<h2', '<h3', '<h4', '<h5', '<h6',
    '<ul', '<ol', '<li', '<table', '<tr', '<td', '<img', '<a ', '<a>',
    '<span', '<strong', '<b>', '<em', '<style', '<section', '<article', '<center',
    '&nbsp;', '&lt;', '&gt;', '&amp;'];
  if (lower.endsWith('.html') || lower.endsWith('.htm')
      || htmlHints.some((h) => head.includes(h) || text.toLowerCase().includes(h))) return text;
  return text.split(/\r?\n/).map((line) => {
    const safe = line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
    return `<p>${safe || '<br>'}</p>`;
  }).join('');
}

/** 每封信单独上传 HTML/TXT：内容写入这封信正文；该文件也算启用了专用 SMTP。 */
async function onTaskLetterUpload(event: Event, letter: GoodnightLetter, one: any) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  const lower = file.name.toLowerCase();
  if (!lower.endsWith('.html') && !lower.endsWith('.htm') && !lower.endsWith('.txt')) {
    Toast.warning('只支持 .html / .htm / .txt 文件');
    return;
  }
  if (file.size > 20 * 1024 * 1024) {
    Toast.warning('文件超过 20MB 上限');
    return;
  }
  try {
    const raw = await file.text();
    one.body = parseLetterFile(file.name, raw);
    one.uploadedFileName = file.name;
    letter.dedicatedSender = true;
    Toast.success(`已解析「${file.name}」到这封信正文`);
  } catch (error) {
    console.error('解析信件文件失败', error);
    Toast.error('读取文件失败');
  }
}

/** 上传 HTML/TXT：先读成文本，后端解析并写入正文，再自动试发 admin/support。 */
async function onUploadLetterBody(event: Event, letter: GoodnightLetter) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (!file) return;
  const lower = file.name.toLowerCase();
  if (!lower.endsWith(".html") && !lower.endsWith(".htm") && !lower.endsWith(".txt")) {
    Toast.warning("只支持 .html / .htm / .txt 文件");
    return;
  }
  if (file.size > 20 * 1024 * 1024) {
    Toast.warning("文件超过 20MB 上限");
    return;
  }
  const busyKey = letter.name || letter.uiId || "new";
  markBusy(uploadBusy, busyKey, true);
  try {
    if (!letter.name) {
      // 新任务还没落库，先用当前字段建一条任务，再上传正文，避免「选择文件点不动」
      if (!letter.letters || letter.letters.length === 0) {
        letter.letters = [{ title: "", body: letter.body || "", uploadedFileName: "", enabled: true }];
      }
      const createdPayload = await prepareTaskSavePayload(letter, false);
      createdPayload.title = letter.title || "未命名任务";
      const createdName = await saveLetter(createdPayload);
      if (!createdName) throw new Error("任务创建失败");
      letter.name = createdName;
      letter.uiId = createdName;
      expandedTasks.value[createdName] = true;
    }
  } catch (error) {
    console.error("上传前保存任务失败", error);
    Toast.error("保存任务失败，无法上传");
    markBusy(uploadBusy, busyKey, false);
    return;
  }
  try {
    const content = await file.text();
    const uploaded = await uploadLetterBody(letter.name, file.name, content);
    const uploadName = (uploaded && uploaded.fileName) || file.name;
    // 后端保存时用「第一封启用的信」回填任务级正文：上传内容必须同步写进那封信，
    // 否则保存 payload 里 letters 仍是旧正文，上传结果会被旧正文覆盖。
    if (!letter.letters || letter.letters.length === 0) {
      letter.letters = [{ title: letter.title || "", body: content, uploadedFileName: uploadName, enabled: true }];
    } else {
      const target = letter.letters.find((l: any) => l && l.enabled) || letter.letters[0];
      target.body = content;
      target.uploadedFileName = uploadName;
    }
    letter.body = content;
    letter.html = true;
    letter.bodySource = "upload";
    letter.uploadedFileName = uploadName;
    letter.dedicatedSender = true;
    Toast.success(`已解析「${file.name}」，正在试发到 admin/support`);
    const result = await testUploadedBody(letter.name);
    uploadCheck.value = {
      name: letter.name,
      title: letter.title,
      fileName: file.name,
      admin: result.admin,
      support: result.support,
      step: result.admin && result.support ? "ask" : "failed",
    };
    if (!result.admin || !result.support) {
      // 试发没出去：不弹「是否正常」，直接给解决路径
      const failed = [!result.admin ? "admin@nucma.cn" : "", !result.support ? "support@nucma.cn" : ""]
        .filter(Boolean).join(" / ");
      Toast.error(`试发失败：${failed}`);
    }
  } catch (error) {
    console.error("上传正文失败", error);
    Toast.error("上传或试发失败，请稍后重试");
    uploadCheck.value = {
      name: letter.name,
      title: letter.title,
      fileName: file.name,
      admin: false,
      support: false,
      step: "failed",
    };
  } finally {
    markBusy(uploadBusy, busyKey, false);
  }
}

async function confirmUploadedOk() {
  uploadCheck.value = null;
  Toast.success("已确认试发正常，上传正文将用于本任务全部收件人");
}

async function fallbackUploadedToHalo() {
  const check = uploadCheck.value;
  if (!check) return;
  try {
    const ok = await setUploadedChannel(check.name, "halo");
    if (!ok) throw new Error("fallback failed");
    const letter = letters.value.find((l) => l.name === check.name);
    if (letter) letter.dedicatedSender = false;
    uploadCheck.value = null;
    Toast.success("已切换为 Halo 系统发件，正文不变");
  } catch (error) {
    console.error("回落 Halo 失败", error);
    Toast.error("切换失败，请稍后重试");
  }
}

async function closeUploadedSend() {
  const check = uploadCheck.value;
  if (!check) return;
  try {
    await setUploadedChannel(check.name, "close");
    await fetchLetters();
    uploadCheck.value = null;
    Toast.warning("已关闭本次发信，可继续修改正文");
  } catch (error) {
    console.error("关闭发信失败", error);
    Toast.error("关闭失败，请稍后重试");
  }
}

async function loadLetterPreview(letter: GoodnightLetter) {
  if (!letter.name) {
    Toast.warning("请先保存任务，再看发信方案");
    return;
  }
  if (isLetterDirty(letter)) {
    Toast.warning("当前任务有未保存的编辑，发信方案将使用已保存版本；请先保存任务再预览");
    return;
  }
  markBusy(previewLoading, letter.name, true);
  try {
    letterPreviews.value[letter.name] = await previewLetter(letter.name);
  } catch (error) {
    console.error("加载发信方案失败", error);
    Toast.error("加载发信方案失败");
  } finally {
    markBusy(previewLoading, letter.name, false);
  }
}

async function sendOneNow(letter: GoodnightLetter) {
  if (!letter.name || letter.sent) return;
  // dirty 时禁止按已保存的旧版直接发送（HALO-041）
  if (isLetterDirty(letter)) {
    Toast.warning("当前任务有未保存修改，请先保存任务再立即发送，避免按旧版本发信");
    return;
  }
  Dialog.warning({
    title: "立即发送这条晚安信？",
    description: `「${letter.title || "未命名"}」将立刻按主题与正文发给全部报名者；发送后定时取消、状态改为已发送，不能重复发。`,
    confirmType: "primary",
    onConfirm: async () => {
      markBusy(letterSendingNow, letter.name, true);
      try {
        const result = await sendLetterNow(letter.name);
        Toast.success(`已发送 ${result.sent} 封，失败 ${result.failed} 封`);
        await fetchLetters();
      } catch (error) {
        console.error("立即发送失败", error);
        Toast.error("发送失败，请稍后重试");
      } finally {
        markBusy(letterSendingNow, letter.name, false);
      }
    },
  });
}

// ===== 候补通知名单 =====
const waitlist = ref<WaitlistView[]>([]);
const waitlistLoading = ref(false);
const waitlistSending = ref(false);
const waitlistSubject = ref("晚安计划下一轮报名开放通知");
const waitlistBody = ref("晚安计划下一轮报名即将开放，欢迎回来写下你的晚安。");
const waitlistHtml = ref(false);

let waitlistSeq = 0;
async function fetchWaitlist() {
  const seq = ++waitlistSeq;
  waitlistLoading.value = true;
  try {
    const next = await listWaitlist();
    if (seq !== waitlistSeq) return;
    waitlist.value = next;
  } catch (error) {
    console.error("加载候补名单失败", error);
    Toast.error("加载候补名单失败");
  } finally {
    if (seq === waitlistSeq) waitlistLoading.value = false;
  }
}

function removeWaitlist(item: WaitlistView) {
  Dialog.warning({
    title: "删除这条候补登记？",
    description: `${item.email} 将不再收到下一轮报名通知。`,
    confirmType: "danger",
    onConfirm: async () => {
      try {
        await deleteWaitlist(item.name);
        waitlist.value = waitlist.value.filter((x) => x.name !== item.name);
        Toast.success("已删除");
      } catch (error) {
        console.error("删除候补失败", error);
        Toast.error("删除失败");
      }
    },
  });
}

async function sendWaitlistNotice() {
  if (!waitlist.value.length) { Toast.warning("候补名单为空"); return; }
  waitlistSending.value = true;
  try {
    const result = await sendWaitlist({
      subject: waitlistSubject.value,
      body: waitlistBody.value,
      html: waitlistHtml.value,
    });
    Toast.success(`已发送 ${result.sent} 封，失败 ${result.failed} 封`);
    await fetchWaitlist();
  } catch (error) {
    console.error("候补群发失败", error);
    Toast.error("发送失败");
  } finally {
    waitlistSending.value = false;
  }
}

// ===== 设置面板 =====
type SettingsTab = "basic" | "texts" | "mail";
const settingsTab = ref<SettingsTab>("basic");
watch(settingsTab, async (value) => {
  if (value === "texts") {
    await nextTick();
    fitAllTextareas();
  }
  if (value === "mail") {
    void refreshMailboxStatus(true);
  }
});
const settingsLoading = ref(false);
const settingsSaving = ref(false);
const settings = ref<GoodnightSettings | null>(null);
const settingsBaseline = ref<string>("");
const isSettingsDirty = computed(() =>
  !!settings.value && !!settingsBaseline.value
  && JSON.stringify(settings.value) !== settingsBaseline.value
);
const textLabels = ref<Record<string, string>>({});
const textDefaults = ref<Record<string, string>>({});
const members = ref<MemberItem[]>([]);
const memberSearch = ref("");

/** 全部学校（去重），school → 展示名 */
const allSchools = computed(() => {
  const seen = new Set<string>();
  const result: { school: string; label: string }[] = [];
  for (const m of members.value) {
    const school = (m.spec?.school || "").trim();
    if (!school || seen.has(school)) continue;
    seen.add(school);
    result.push({ school, label: m.spec?.displayName || school });
  }
  return result;
});
const schoolLabel = (school: string) =>
  allSchools.value.find((o) => o.school === school)?.label || school;
/** 统计卡：按学校找成员头像与名称 */
const schoolMember = (school: string) =>
  members.value.find((m) => (m.spec?.school || "").trim() === school) || null;
const schoolDisplayName = (school: string) => schoolMember(school)?.spec?.displayName || school;
const schoolAvatar = (school: string) => schoolMember(school)?.spec?.avatar || "";

/** 未参与的学校（收进选择器，不铺开显示） */
const unselectedSchools = computed(() => {
  const chosen = new Set(settings.value?.allowedSchools || []);
  const kw = memberSearch.value.trim().toLowerCase();
  return allSchools.value.filter((o) => {
    if (chosen.has(o.school)) return false;
    return !kw || o.school.toLowerCase().includes(kw) || o.label.toLowerCase().includes(kw);
  });
});

const pendingSchool = ref("");
function addSchool() {
  const school = pendingSchool.value;
  if (!school || !settings.value) return;
  if (!settings.value.allowedSchools.includes(school)) {
    settings.value.allowedSchools.push(school);
    // 新增学校默认采用当前全局每校名额，之后可单独改
    if (settings.value.schoolQuotas[school] === undefined) {
      settings.value.schoolQuotas[school] = settings.value.perSchoolQuota;
    }
  }
  pendingSchool.value = "";
  memberSearch.value = "";
  addSchoolOpen.value = false;
}
function removeSchool(school: string) {
  if (!settings.value) return;
  const i = settings.value.allowedSchools.indexOf(school);
  if (i >= 0) settings.value.allowedSchools.splice(i, 1);
  delete settings.value.schoolQuotas[school];
}

/** 该校已报名数（来自公开统计） */
function schoolUsed(school: string): number {
  return config.value?.perSchoolUsed?.[school] || 0;
}
/** 该校生效名额：单独配置优先，回落全局 */
function schoolQuotaOf(school: string): number {
  const q = settings.value?.schoolQuotas?.[school];
  return q !== undefined ? Number(q) : (settings.value?.perSchoolQuota || 0);
}
function schoolPercent(school: string): number {
  const q = schoolQuotaOf(school);
  return q > 0 ? Math.min(100, Math.round((schoolUsed(school) / q) * 100)) : 0;
}

function errorReason(error: unknown): string {
  const anyErr = error as any;
  const msg = anyErr?.response?.data?.message || anyErr?.response?.data?.detail
    || anyErr?.response?.data?.error || anyErr?.message || String(error);
  return String(msg || "未知错误").slice(0, 200);
}

let settingsSeq = 0;
async function loadSettings() {
  const seq = ++settingsSeq;
  settingsLoading.value = true;
  // HALO-352：设置本体与成员列表解耦；成员插件停用或分页异常只降级提示，不拖垮整批设置加载
  const [sResult, labelsResult, defaultsResult, membersResult] = await Promise.allSettled([
    getSettings(),
    getTextLabels(),
    getTextDefaults(),
    listMembers(),
  ]);
  if (seq !== settingsSeq) return;
  const s = sResult.status === "fulfilled" ? sResult.value : null;
  if (!s) {
    const reason = sResult.status === "rejected" ? errorReason(sResult.reason) : "未知错误";
    console.error("加载设置失败", sResult.status === "rejected" ? sResult.reason : reason);
    Toast.error("加载设置失败：" + reason);
    settingsLoading.value = false;
    return;
  }
  settings.value = s;
  await nextTick();
  if (seq !== settingsSeq) return;
  fitAllTextareas();
  if (labelsResult.status === "fulfilled") textLabels.value = labelsResult.value;
  else console.warn("加载前台文案说明失败", labelsResult.reason);
  if (defaultsResult.status === "fulfilled") textDefaults.value = defaultsResult.value;
  else console.warn("加载前台文案默认值失败", defaultsResult.reason);
  if (membersResult.status === "fulfilled") {
    members.value = membersResult.value;
  } else {
    const reason = errorReason(membersResult.reason);
    console.warn("加载成员列表失败", membersResult.reason);
    Toast.warning("成员列表加载失败，校墙白名单勾选暂不可用：" + reason);
  }
  if (!s.mailAccounts || s.mailAccounts.length === 0) {
    s.mailAccounts = [newAccount()];
  }
  if (!s.schoolQuotas) {
    s.schoolQuotas = {};
  }
  if (s.shuffleLetters === undefined) {
    s.shuffleLetters = false;
  }
  if (s.allowedSmtpHosts === undefined || s.allowedSmtpHosts === null) {
    s.allowedSmtpHosts = "";
  }
  for (const acc of s.mailAccounts || []) {
    if (acc.fallback === undefined || acc.fallback === null) acc.fallback = false;
  }
  settingsBaseline.value = JSON.stringify(s);
  settingsLoading.value = false;
}

async function handleSaveSettings() {
  if (!settings.value) return;
  settingsSaving.value = true;
  try {
    // 数字输入框清空后 v-model.number 会给出 ""，直接提交会导致后端 Integer 解析失败；
    // 统一规范化为 0（不限），保证「清空名额 -> 保存」可正常工作（HALO-041）
    const payload: any = JSON.parse(JSON.stringify(settings.value));
    const toCount = (v: unknown, fallback: number): number => {
      if (v === "" || v === null || v === undefined) return fallback;
      const n = Number(v);
      return Number.isFinite(n) && n > 0 ? Math.floor(n) : fallback;
    };
    payload.totalQuota = toCount(payload.totalQuota, 0);
    payload.perSchoolQuota = toCount(payload.perSchoolQuota, 0);
    payload.marqueeDuration = Math.max(8, Math.min(120, toCount(payload.marqueeDuration, 24)));
    if (payload.schoolQuotas && typeof payload.schoolQuotas === "object") {
      for (const [school, v] of Object.entries(payload.schoolQuotas)) {
        payload.schoolQuotas[school] = toCount(v, 0);
      }
    }
    await saveSettings(payload);
    settings.value = payload;
    settingsBaseline.value = JSON.stringify(payload);
    Toast.success("设置已保存");
    await refreshStats();
  } catch (error) {
    console.error("保存设置失败", error);
    Toast.error("保存失败，请稍后重试");
  } finally {
    settingsSaving.value = false;
  }
}

function newAccount(): MailAccount {
  return {
    id: "acc-" + Date.now().toString(36) + Math.random().toString(36).slice(2, 6),
    label: "",
    host: "smtp.qq.com",
    port: 465,
    ssl: true,
    username: "",
    password: "",
    fromName: "全国高校自媒体联盟",
    schools: [],
    enabled: true,
    fallback: false,
  };
}
function addAccount() {
  settings.value?.mailAccounts.push(newAccount());
}
function removeAccount(index: number) {
  settings.value?.mailAccounts.splice(index, 1);
}

// ===== 发信邮箱容量自动清理 =====
const mailboxStatus = ref<MailboxStatusView | null>(null);
const mailboxLoading = ref(false);
const mailboxTriggering = ref(false);
let mailboxPollTimer: ReturnType<typeof setTimeout> | null = null;

function formatMb(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 MB";
  return (bytes / 1048576).toFixed(0) + " MB";
}
/** 把时间 yyyy-MM-dd HH:mm:ss 缩短为 MM-dd HH:mm，小屏不换行难看。 */
function shortTime(text?: string): string {
  if (!text) return "";
  return text.length >= 16 ? text.slice(5, 16) : text;
}
function mailboxIsBusy(s: { label: string; accountId: string }): boolean {
  const cur = mailboxStatus.value?.currentAccount;
  return !!cur && (cur === s.label || cur === s.accountId);
}

function stopMailboxPoll() {
  if (mailboxPollTimer) {
    clearTimeout(mailboxPollTimer);
    mailboxPollTimer = null;
  }
}

function scheduleMailboxPoll() {
  if (mailboxStatus.value?.running) {
    if (mailboxPollTimer) return;
    mailboxPollTimer = setTimeout(async () => {
      mailboxPollTimer = null;
      await refreshMailboxStatus(true);
    }, 2000);
  } else {
    stopMailboxPoll();
    mailboxTriggering.value = false;
  }
}

async function refreshMailboxStatus(silent = false) {
  if (!silent) mailboxLoading.value = true;
  try {
    mailboxStatus.value = await getMailboxStatus();
  } catch (error) {
    if (!silent) {
      console.error("读取邮箱容量状态失败", error);
      Toast.error("读取邮箱容量状态失败，请稍后重试");
    }
  } finally {
    if (!silent) mailboxLoading.value = false;
    scheduleMailboxPoll();
  }
}

async function runMailboxCleanup(accountId?: string, force = false) {
  if (mailboxTriggering.value || mailboxStatus.value?.running) return;
  mailboxTriggering.value = true;
  try {
    const res = await triggerMailboxCleanup({ accountId, force });
    if (res?.started) {
      Toast.success(force ? "已开始手动清理，完成后自动刷新" : "已开始检查邮箱容量，完成后自动刷新");
    } else {
      Toast.warning(res?.message || "正在检查中，请稍候");
      mailboxTriggering.value = false;
    }
    await refreshMailboxStatus(true);
  } catch (error) {
    console.error("触发邮箱容量检查失败", error);
    Toast.error("触发失败，请稍后重试");
    mailboxTriggering.value = false;
  }
}

/** 手动清理单个邮箱：彻底删除旧邮件到 200MB 以下，不可恢复，先二次确认。 */
function confirmMailboxCleanup(accountId: string, label: string) {
  Dialog.warning({
    title: "手动清理这个邮箱？",
    description: `将彻底删除「${label || accountId}」里「已删除/垃圾箱」和「已发送」的旧邮件（按时间从旧到新），直到占用降到 200 MB 以下；收件箱和草稿箱不受影响。彻底删除不可恢复。`,
    confirmType: "danger",
    onConfirm: async () => {
      await runMailboxCleanup(accountId, true);
    },
  });
}

/** 展示行：优先用后端检查结果；还没检查过的启用账号也补一行，方便直接手动清理。 */
const mailboxRows = computed(() => {
  const rows = (mailboxStatus.value?.accounts || []).map((s) => ({
    ...s,
    checked: !!(s.checkedAt && s.checkedAt.length > 0),
  }));
  const seen = new Set<string>();
  for (const s of rows) {
    if (s.accountId) seen.add(s.accountId);
    if (s.username) seen.add(s.username.trim().toLowerCase());
  }
  for (const acc of settings.value?.mailAccounts || []) {
    if (!acc.enabled || !acc.username?.trim() || !acc.password?.trim()) continue;
    const key = (acc.id || acc.username || "").trim();
    if (!key || seen.has(key) || seen.has(acc.username.trim().toLowerCase())) continue;
    seen.add(key);
    seen.add(acc.username.trim().toLowerCase());
    rows.push({
      accountId: acc.id || acc.username,
      label: acc.label || acc.username,
      username: acc.username,
      imapHost: "",
      ok: true,
      usedBytes: 0,
      limitBytes: 0,
      usagePercent: 0,
      quotaSupported: false,
      checkedAt: "",
      lastCleanupAt: "",
      deletedCount: 0,
      deletedTrashCount: 0,
      deletedSentCount: 0,
      freedBytes: 0,
      message: "尚未检查，可点右侧「手动清理」或上方「刷新状态」",
      logs: [],
      checked: false,
    });
  }
  return rows;
});
// ===== 邮件明细查看与自选删除 =====
const detailPanelRef = ref<HTMLElement | null>(null);
const mailboxDetailOpen = ref(false);
const detailAccountKey = ref("");
const mailboxMessages = ref<MailboxMessagesView | null>(null);
const mailboxMsgLoading = ref(false);
const mailboxMsgDeleting = ref(false);
const mailboxMsgSort = ref<"oldest" | "largest" | "newest">("oldest");
const mailboxMsgLimit = ref(200);
const selectedMsgKeys = ref<string[]>([]);
const mailboxLastDeleteText = ref("");
const mailboxLastDeleteOk = ref(false);
const mailboxLastDeleteLogs = ref<string[]>([]);
const mailboxMsgLoadError = ref("");
let detailReqSeq = 0;

function msgKey(m: { folder: string; uid: number }): string {
  return `${m.folder}\n${m.uid}`;
}
function formatSize(bytes: number): string {
  if (bytes >= 1048576) return `${(bytes / 1048576).toFixed(1)} MB`;
  return `${Math.max(1, Math.round(bytes / 1024))} KB`;
}
const detailAccountLabel = computed(() => {
  const found = mailboxRows.value.find((s) => (s.accountId || s.username) === detailAccountKey.value);
  return found ? (found.label || found.username || detailAccountKey.value) : detailAccountKey.value;
});

function openMailboxDetail(s: { accountId?: string; username?: string }) {
  const key = s.accountId || s.username || "";
  if (!key) return;
  if (mailboxDetailOpen.value && detailAccountKey.value === key) {
    mailboxDetailOpen.value = false;
    return;
  }
  if (detailAccountKey.value !== key) {
    detailAccountKey.value = key;
    selectedMsgKeys.value = [];
    mailboxMessages.value = null;
    mailboxLastDeleteText.value = "";
    mailboxLastDeleteLogs.value = [];
  }
  mailboxDetailOpen.value = true;
  void loadMailboxMessages(false);
  nextTick(() => detailPanelRef.value?.scrollIntoView({ behavior: "smooth", block: "nearest" }));
}

function switchDetailAccount(key: string) {
  if (!key || detailAccountKey.value === key) return;
  detailAccountKey.value = key;
  selectedMsgKeys.value = [];
  mailboxLastDeleteText.value = "";
  mailboxLastDeleteLogs.value = [];
  void loadMailboxMessages(false);
}

async function loadMailboxMessages(keepSelection = true): Promise<boolean> {
  if (!detailAccountKey.value) return false;
  const seq = ++detailReqSeq;
  mailboxMsgLoading.value = true;
  mailboxMsgLoadError.value = "";
  try {
    const view = await getMailboxMessages({
      accountId: detailAccountKey.value,
      limit: mailboxMsgLimit.value,
      sort: mailboxMsgSort.value,
    });
    if (seq !== detailReqSeq) return false;
    mailboxMessages.value = view;
    const present = new Set((view.messages || []).map(msgKey));
    // 已经被服务器删掉的邮件不在新列表里，自动从勾选集合剔除，界面直接体现“真删了”
    if (keepSelection) {
      selectedMsgKeys.value = selectedMsgKeys.value.filter((k) => present.has(k));
    } else {
      selectedMsgKeys.value = [];
    }
    if (!view.ok) {
      mailboxMsgLoadError.value = view.message || "服务器读取失败";
    }
    return !!view.ok;
  } catch (error) {
    if (seq !== detailReqSeq) return false;
    const status = (error as { response?: { status?: number } })?.response?.status;
    const msg = (error as { response?: { data?: { message?: string } } })?.response?.data?.message;
    const reason = status === 403 ? "没有查看权限（需晚安计划查看权限）" : (msg || "网络异常或超时");
    mailboxMsgLoadError.value = `拉取失败：${reason}。当前若仍显示列表，可能是旧缓存，请点「重新从服务器拉取」核对。`;
    Toast.error(reason || "读取邮件明细失败，请稍后重试");
    return false;
  } finally {
    if (seq === detailReqSeq) mailboxMsgLoading.value = false;
  }
}

watch([mailboxMsgSort, mailboxMsgLimit], () => {
  if (mailboxDetailOpen.value && detailAccountKey.value) {
    void loadMailboxMessages(true);
  }
});

const allVisibleSelected = computed(() => {
  const list = mailboxMessages.value?.messages || [];
  if (list.length === 0) return false;
  const set = new Set(selectedMsgKeys.value);
  return list.every((m) => set.has(msgKey(m)));
});

function toggleSelectAllVisible() {
  const list = mailboxMessages.value?.messages || [];
  const next = new Set(selectedMsgKeys.value);
  if (allVisibleSelected.value) {
    for (const m of list) next.delete(msgKey(m));
  } else {
    for (const m of list) next.add(msgKey(m));
  }
  selectedMsgKeys.value = [...next];
}
function isMsgChecked(m: MailboxMessageItem): boolean {
  return selectedMsgKeys.value.includes(msgKey(m));
}
function toggleMsgChecked(m: MailboxMessageItem) {
  const k = msgKey(m);
  selectedMsgKeys.value = isMsgChecked(m)
    ? selectedMsgKeys.value.filter((x) => x !== k)
    : [...selectedMsgKeys.value, k];
}

function confirmDeleteSelected() {
  const items = (mailboxMessages.value?.messages || [])
    .filter((m) => isMsgChecked(m))
    .map((m) => ({ folder: m.folder, uid: m.uid, uidValidity: m.uidValidity ?? null }));
  if (items.length === 0) {
    Toast.warning("请先勾选要删除的邮件");
    return;
  }
  const sumSize = (mailboxMessages.value?.messages || [])
    .filter((m) => isMsgChecked(m))
    .reduce((acc, m) => acc + (m.sizeBytes || 0), 0);
  Dialog.warning({
    title: `彻底删除所选 ${items.length} 封邮件？`,
    description: `将从「${detailAccountLabel.value}」的已删除/垃圾箱与已发送中彻底删除这 ${items.length} 封邮件（约 ${formatSize(sumSize)}），彻底删除后无法从服务器恢复。确认后会立即重新从服务器拉取列表核对。收件箱与草稿箱不受影响。`,
    confirmType: "danger",
    onConfirm: async () => {
      await doDeleteSelected(items);
    },
  });
}

async function doDeleteSelected(items: { folder: string; uid: number; uidValidity?: number | null }[]) {
  if (mailboxMsgDeleting.value) return;
  mailboxMsgDeleting.value = true;
  try {
    const targetKeys = new Set(items.map((i) => `${i.folder}\n${i.uid}`));
    const res = await deleteMailboxMessages(detailAccountKey.value, items);
    mailboxLastDeleteLogs.value = res.logs || [];
    selectedMsgKeys.value = [];
    // 先把本次提交的邮件从本地显示列表移除，避免重拉期间又误勾已删邮件
    if (res.deleted > 0 && mailboxMessages.value?.messages) {
      mailboxMessages.value.messages = mailboxMessages.value.messages.filter((m) => !targetKeys.has(msgKey(m)));
    }
    // 重新从服务器只读拉取列表 + 刷新顶部容量条，再根据重拉结果如实生成核对结论
    const reloadOk = await loadMailboxMessages(true);
    await refreshMailboxStatus(true);
    let text = `${res.deletedAt ? shortTime(res.deletedAt) : ""} ${res.message}`.trim();
    if (!reloadOk) {
      text += " 注意：自动重新拉取列表核对失败，下方列表可能仍是旧缓存，请手动点「重新从服务器拉取」核对。";
      mailboxLastDeleteOk.value = false;
    } else if (res.deleted > 0) {
      const remaining = (mailboxMessages.value?.messages || []).filter((m) => targetKeys.has(msgKey(m))).length;
      if (remaining === 0) {
        text += " 已重新从服务器拉取核对：本次提交的邮件已全部不在列表里。";
        mailboxLastDeleteOk.value = true;
      } else {
        text += ` 已重新拉取列表核对：列表中仍显示本次提交的 ${remaining} 封，请结合下方日志确认（可能索引已变化或未删成）。`;
        mailboxLastDeleteOk.value = false;
      }
    } else {
      text += " 下方列表已重新从服务器拉取（本次未发生删除）。";
      mailboxLastDeleteOk.value = false;
    }
    mailboxLastDeleteText.value = text;
    if (res.deleted > 0) {
      Toast.success(`已彻底删除 ${res.deleted} 封（释放 ${formatSize(res.freedBytes)}）`);
    } else {
      Toast.warning(res.message || "本次没有删除任何邮件");
    }
  } catch (error) {
    console.error("自选删除失败", error);
    const status = (error as { response?: { status?: number } })?.response?.status;
    const isTimeout = (error as { code?: string; message?: string })?.code === "ECONNABORTED";
    const msg = (error as { response?: { data?: { message?: string } } })?.response?.data?.message;
    mailboxLastDeleteOk.value = false;
    mailboxLastDeleteLogs.value = [];
    if (status === 403) {
      mailboxLastDeleteText.value = "删除失败：当前登录账号没有晚安计划「管理」权限，无法彻底删除邮件，请联系管理员授权。";
      Toast.warning("没有删除权限，请联系管理员授权");
    } else if (isTimeout) {
      mailboxLastDeleteText.value = "删除请求等待超时：服务器后台可能仍在完成已开始的删除，请勿立即反复重试，请先点「重新从服务器拉取」核对实际列表。";
      Toast.warning("删除等待超时，请先重新拉取列表核对");
    } else {
      mailboxLastDeleteText.value = `删除请求失败：${msg || "网络异常"}（请以点「重新从服务器拉取」后的实际列表为准）`;
      Toast.error("删除请求失败，请重新拉取列表确认");
    }
  } finally {
    mailboxMsgDeleting.value = false;
  }
}

function toggleAccountSchool(acc: MailAccount, school: string) {
  const i = acc.schools.indexOf(school);
  if (i >= 0) acc.schools.splice(i, 1);
  else acc.schools.push(school);
}

const textKeys = computed(() => Object.keys(textLabels.value));
/** 文案分区：只列 key，显示名由后台 labels 提供，避免每项再写一遍「xx /」 */
const TEXT_GROUPS: { title: string; hint?: string; keys: string[] }[] = [
  {
    title: "首屏",
    hint: "报名页首屏的标题、导语与角落标语。",
    keys: ["hero.eyebrow", "hero.title", "hero.en", "hero.lead", "hero.sig", "hero.slogan"],
  },
  {
    title: "报名窗口与倒计时",
    hint: "未开始 / 已结束 / 手动关闭三种状态与倒计时单位。",
    keys: [
      "window.notStarted.title", "window.notStarted.desc",
      "window.ended.title", "window.ended.desc",
      "window.closed.title", "window.closed.desc",
      "window.countdown.prefix",
      "window.unit.day", "window.unit.hour", "window.unit.min", "window.unit.sec",
    ],
  },
  {
    title: "报名表单",
    hint: "字段标签、占位、同意条款与按钮。",
    keys: [
      "form.title",
      "field.email.title", "field.email.ph",
      "field.nick.title", "field.nick.ph",
      "field.wall.title", "field.wall.ph",
      "field.wish.title", "field.wish.example", "field.wish.ph",
      "agree.text", "submit.text",
    ],
  },
  {
    title: "隐私说明",
    hint: "弹层全文支持 HTML；留空则弹层正文为空。",
    keys: ["privacy.title", "privacy.linktext", "privacy.meta", "privacy.close", "privacy.html"],
  },
  {
    title: "验证码弹窗",
    hint: "点报名后弹出的一次性验证码窗口。",
    keys: [
      "modal.title", "modal.sub.before", "modal.sub.after",
      "modal.cancel", "modal.verify", "modal.resend", "modal.submitting",
    ],
  },
  {
    title: "校墙下拉",
    hint: "「其他」项与无匹配时的提示。",
    keys: ["wall.other", "wall.empty"],
  },
  {
    title: "成功与提示",
    hint: "报名成功庆祝层文案与表单错误提示。",
    keys: ["celebrate.title", "celebrate.desc", "err.email", "err.wishMin", "err.code", "err.network"],
  },
];
/** 文案输入框按内容自适应高度，避免短文案也占一大块。 */
function autoGrowTextarea(event: Event) {
  const el = event.target as HTMLTextAreaElement | null;
  if (!el || el.tagName !== "TEXTAREA") return;
  el.style.height = "auto";
  const next = Math.max(34, Math.min(el.scrollHeight, 520));
  el.style.height = next + "px";
  el.style.overflowY = el.scrollHeight > 520 ? "auto" : "hidden";
}
function fitAllTextareas() {
  document.querySelectorAll<HTMLTextAreaElement>(".gn-text-input").forEach((el) => {
    el.style.height = "auto";
    const next = Math.max(34, Math.min(el.scrollHeight, 520));
    el.style.height = next + "px";
    el.style.overflowY = el.scrollHeight > 520 ? "auto" : "hidden";
  });
}

const textGroups = computed(() => {
  const all = new Set(textKeys.value);
  const groups = TEXT_GROUPS
    .map((g) => ({ ...g, keys: g.keys.filter((k) => all.has(k)) }))
    .filter((g) => g.keys.length > 0);
  const grouped = new Set(groups.flatMap((g) => g.keys));
  const rest = textKeys.value.filter((k) => !grouped.has(k));
  if (rest.length) groups.push({ title: "其他", hint: "未归类的文案。", keys: rest });
  return groups;
});
function resetText(key: string) {
  // 用系统默认值真正还原；公开 config.texts 是「已合并当前配置」的结果，不能当默认值
  const def = textDefaults.value[key];
  if (settings.value && def !== undefined) {
    settings.value.texts[key] = def;
    Toast.success("已还原为系统默认文案，记得点击保存设置");
  } else {
    Toast.warning("该文案暂无系统默认值");
  }
}

const testEmail = ref("");
const testSchool = ref("");
const testing = ref(false);
async function handleTestMail() {
  if (!testEmail.value.trim()) {
    Toast.warning("请先填写测试邮箱");
    return;
  }
  testing.value = true;
  try {
    const ok = await testMail(testEmail.value.trim(), testSchool.value.trim() || undefined);
    if (ok) {
      Toast.success("测试邮件已派发，请查收");
    } else {
      Toast.error("派发失败，请检查邮箱格式与发信配置");
    }
  } catch (error) {
    console.error("测试邮件失败", error);
    Toast.error("测试邮件失败，请检查发信配置");
  } finally {
    testing.value = false;
  }
}

// ---- 给指定已报名者单独发邮件 ----
const mailTarget = ref<Signup | undefined>(undefined);
const mailSubject = ref("");
const mailHtml = ref("");
const mailSending = ref(false);

function openMailDialog(signup: Signup) {
  mailTarget.value = signup;
  mailSubject.value = "晚安计划 · 一封给你的信";
  mailHtml.value = "";
}

function closeMailDialog() {
  mailTarget.value = undefined;
}

async function handleSendSignupMail() {
  const target = mailTarget.value;
  if (!target) return;
  if (!mailSubject.value.trim()) { Toast.warning("请填写邮件主题"); return; }
  if (!mailHtml.value.trim()) { Toast.warning("请填写邮件正文（支持 HTML）"); return; }
  mailSending.value = true;
  try {
    const ok = await mailToSignup(target.metadata.name, mailSubject.value.trim(), mailHtml.value);
    if (ok) {
      Toast.success(`邮件已发给 ${target.spec.email}`);
      closeMailDialog();
    } else {
      Toast.error("派发失败，请检查发信配置");
    }
  } catch (error) {
    console.error("单独发信失败", error);
    Toast.error("单独发信失败，请检查发信配置");
  } finally {
    mailSending.value = false;
  }
}
</script>

<template>
  <div class="gn-admin">
    <div class="gn-titlebar">
      <div>
        <h2>晚安计划</h2>
        <p class="gn-sub">报名管理 <i>·</i> 内容导出 <i>·</i> 批量定时发信</p>
      </div>
    </div>

    <!-- 统计卡片 -->
    <div class="gn-stats">
      <div class="gn-stat">
        <div class="gn-stat-icon gn-stat-people">✦</div>
        <div class="gn-stat-body">
          <div class="gn-stat-num">{{ total }}</div>
          <div class="gn-stat-label">报名总数</div>
        </div>
      </div>
      <div class="gn-stat">
        <div class="gn-stat-icon gn-stat-sent">✓</div>
        <div class="gn-stat-body">
          <div class="gn-stat-num">{{ config?.totalUsed ?? total }}</div>
          <div class="gn-stat-label">已计入名额</div>
        </div>
      </div>
      <div class="gn-stat gn-stat-quota">
        <div class="gn-stat-icon gn-stat-quota-icon">◎</div>
        <div class="gn-stat-body">
          <div class="gn-stat-num gn-stat-num--quota">
            <template v-if="quotaLimit > 0">{{ quotaUsed }}<span class="gn-quota-slash">/</span>{{ quotaLimit }}</template>
            <template v-else>不限</template>
          </div>
          <div class="gn-stat-label">{{ quotaMode === 'perSchool' ? '各校名额使用' : '总名额使用' }}</div>
          <div class="gn-progress">
            <div class="gn-progress-fill" :style="{ width: quotaPercent + '%' }"></div>
          </div>
        </div>
      </div>
    </div>

    <!-- Tab -->
    <div class="gn-tabs">
      <button :class="['gn-tab', { active: tab === 'overview' }]" @click="tab = 'overview'">总览</button>
      <button :class="['gn-tab', { active: tab === 'list' }]" @click="tab = 'list'">
        报名列表 <span class="gn-tab-badge">{{ total }}</span>
      </button>
      <button :class="['gn-tab', { active: tab === 'schedule' }]" @click="tab = 'schedule'">
        定时发信
      </button>
      <button :class="['gn-tab', { active: tab === 'waitlist' }]" @click="tab = 'waitlist'; fetchWaitlist()">
        候补名单 <span class="gn-tab-badge">{{ waitlist.length }}</span>
      </button>
      <button :class="['gn-tab', { active: tab === 'unsubscribe' }]" @click="tab = 'unsubscribe'">
        退订名单 <span class="gn-tab-badge">{{ validUnsubscribes.length }}</span>
      </button>
      <button :class="['gn-tab', { active: tab === 'stats' }]" @click="tab = 'stats'">
        发信统计
      </button>
      <button :class="['gn-tab', { active: tab === 'evaluation' }]" @click="tab = 'evaluation'">
        活动评价 <span class="gn-tab-badge">{{ evaluationTotal }}</span>
      </button>
      <button :class="['gn-tab', { active: tab === 'settings' }]" @click="tab = 'settings'">
        设置
      </button>
    </div>

    <!-- 总览 -->
    <section v-show="tab === 'overview'" class="gn-panel">
      <div class="gn-toolbar">
        <div>
          <h3 class="gn-card-title" style="margin-bottom:4px">今晚的整体情况</h3>
          <p class="gn-help">一眼看清报名、名额、任务和发信是否正常。</p>
        </div>
        <div class="gn-spacer"></div>
        <VButton size="sm" :loading="resettingSendLock" @click="confirmResetSendLock">重置损坏发信租约</VButton>
        <VButton size="sm" :loading="statsLoading" @click="refreshAllForOverview">刷新</VButton>
      </div>
      <div class="gn-overview-grid">
        <div class="gn-overview-card">
          <span>报名状态</span>
          <strong>{{ signupStateText }}</strong>
          <small>当前已报名 {{ total }} 人</small>
        </div>
        <div class="gn-overview-card">
          <span>名额使用</span>
          <strong>{{ quotaLimit > 0 ? quotaUsed + ' / ' + quotaLimit : '不限' }}</strong>
          <small>{{ quotaMode === 'perSchool' ? '按各校名额' : '按全校总名额' }}</small>
        </div>
        <div class="gn-overview-card">
          <span>参与校墙</span>
          <strong>{{ (config?.allowedSchools || []).length }}</strong>
          <small>{{ (config?.allowedSchools || []).length ? '已设置白名单' : '暂不限制' }}</small>
        </div>
        <div class="gn-overview-card">
          <span>待发任务</span>
          <strong>{{ letters.filter(x => x.enabled && !x.sent).length }}</strong>
          <small>共 {{ letters.length }} 条定时任务</small>
        </div>
        <div class="gn-overview-card">
          <span>成功发信</span>
          <strong>{{ stats?.totalSent ?? 0 }}</strong>
          <small>失败 {{ stats?.totalFailed ?? 0 }} 封</small>
        </div>
        <div class="gn-overview-card">
          <span>候补名单</span>
          <strong>{{ waitlist.length }}</strong>
          <small>退订 {{ validUnsubscribes.length }} 人</small>
        </div>
      </div>
    </section>

    <!-- 报名列表 -->
    <section v-show="tab === 'list'" class="gn-panel">
      <div class="gn-toolbar">
        <div class="gn-search-wrap">
          <span class="gn-search-icon">⌕</span>
          <input v-model="keyword" class="gn-search" placeholder="搜索称呼 / 邮箱 / 学校 / 校墙" />
        </div>
        <select v-model="statusFilter" class="gn-select">
          <option v-for="opt in statusOptions" :key="String(opt.value)" :value="opt.value">{{ opt.label }}</option>
        </select>
        <div class="gn-spacer"></div>
        <VButton size="sm" @click="fetchList"><IconRefreshLine /></VButton>
        <VButton size="sm" :loading="exporting" @click="handleExport">导出 CSV</VButton>
        <VButton size="sm" type="primary" @click="goToResend">补发失败人员</VButton>
      </div>

      <p class="gn-help">发信请到「定时发信」里操作，方便先预览会发给谁。</p>

      <p v-if="listError" class="gn-alert gn-alert--error" role="alert">{{ listError }}</p>
      <VLoading v-if="loading" />
      <VEmpty v-else-if="items.length === 0"
        :title="keyword || statusFilter ? '没有符合条件的报名' : '暂无报名'"
        :description="keyword || statusFilter ? '请调整搜索关键词或状态筛选' : '报名后会显示在这里'" />
      <div v-else class="gn-table-wrap">
        <table class="gn-table">
          <thead>
            <tr>
              <th>称呼</th>
              <th>邮箱</th>
              <th>学校 / 校墙</th>
              <th>归属地</th>
              <th>晚安内容</th>
              <th>状态</th>
              <th>提交时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="signup in items" :key="signup.metadata.name">
              <td class="gn-nick">{{ signup.spec.nickname }}</td>
              <td class="gn-email"><button type="button" class="gn-cell-link" @click="openSignupEditor(signup)" :title="signup.spec.email">{{ signup.spec.email }}</button></td>
              <td>
                <div class="gn-school">{{ signup.spec.school }}</div>
                <div class="gn-wall">{{ signup.spec.wall }}</div>
              </td>
              <td class="gn-time">{{ [signup.spec.province, signup.spec.city].filter(Boolean).join(" · ") || "—" }}</td>
              <td class="gn-wish"><button type="button" class="gn-cell-link gn-wish-link" @click="openSignupEditor(signup)" :title="signup.spec.wish">{{ signup.spec.wish || "—" }}</button></td>
              <td>
                <VStatusDot :state="statusState(signup.spec.status)" :text="statusText(signup.spec.status)" />
              </td>
              <td class="gn-time">{{ formatDatetime(signup.metadata.creationTimestamp) }}</td>
              <td>
                <div class="gn-row-actions gn-row-actions--icon">
                  <button type="button" class="gn-icon-btn" title="单独发邮件" aria-label="单独发邮件" @click="openMailDialog(signup)">
                    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="5" width="18" height="14" rx="2"/><path d="m3 7 9 6 9-6"/></svg>
                  </button>
                  <button type="button" class="gn-icon-btn" :disabled="!!consentBusy[signup.metadata.name]"
                    :title="signup.spec.exchangeSelected ? '撤销卡池公开同意' : '补录卡池公开同意'"
                    :aria-label="signup.spec.exchangeSelected ? '撤销卡池公开同意' : '补录卡池公开同意'"
                    :style="signup.spec.exchangeSelected ? 'color:#16803c' : ''"
                    @click="toggleExchangeConsent(signup)">
                    {{ consentBusy[signup.metadata.name] ? "处理中" : (signup.spec.exchangeSelected ? "✓同意" : "未同意") }}
                  </button>
                  <button type="button" class="gn-icon-btn gn-icon-btn--danger" title="删除报名" aria-label="删除报名" @click="removeSignup(signup)">
                    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="M19 6l-1 14H6L5 6"/><path d="M10 10v6M14 10v6"/></svg>
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="gn-pager">
        <VPagination v-model:page="page" v-model:size="size" :total="total" />
      </div>
    </section>

    <!-- 给指定已报名者单独发邮件 -->
    <div v-if="mailTarget" class="gn-mail-mask" @click.self="closeMailDialog">
      <div class="gn-mail-dialog" role="dialog" aria-modal="true" aria-label="单独发邮件">
        <div class="gn-mail-head">
          <strong>给「{{ mailTarget.spec.nickname || mailTarget.spec.email }}」发邮件</strong>
          <button type="button" class="gn-mail-x" aria-label="关闭" @click="closeMailDialog">×</button>
        </div>
        <div class="gn-mail-to">收件：{{ mailTarget.spec.email }}</div>
        <label class="gn-mail-label">主题
          <input v-model="mailSubject" type="text" class="gn-mail-input" />
        </label>
        <label class="gn-mail-label">正文（支持 HTML）
          <textarea v-model="mailHtml" rows="10" class="gn-mail-textarea" placeholder="<p>你好，……</p>"></textarea>
        </label>
        <div class="gn-mail-actions">
          <VButton @click="closeMailDialog">取消</VButton>
          <VButton type="primary" :loading="mailSending" @click="handleSendSignupMail">发送</VButton>
        </div>
      </div>
    </div>

    <!-- 候补名单 -->
    <section v-show="tab === 'waitlist'" class="gn-panel">
      <div class="gn-toolbar">
        <p class="gn-help gn-swap-help">
          报名名额满时登记的邮箱，独立保存，不占报名名额。下一轮开放时可在这里手动群发通知。
        </p>
        <div class="gn-spacer"></div>
        <VButton size="sm" @click="exportWaitlistCsv">导出 CSV</VButton>
        <VButton size="sm" :loading="waitlistLoading" @click="fetchWaitlist"><IconRefreshLine /></VButton>
      </div>
      <div class="gn-form-card" style="margin-bottom: 14px">
        <div class="gn-field-row">
          <label>通知主题</label>
          <input v-model="waitlistSubject" class="gn-input" />
        </div>
        <div class="gn-field-row">
          <label>通知正文</label>
          <textarea v-model="waitlistBody" class="gn-textarea" rows="5"></textarea>
        </div>
        <div class="gn-field-row">
          <label class="gn-switch-line">
            <input v-model="waitlistHtml" type="checkbox" />
            <span>{{ waitlistHtml ? '按 HTML 原样发送' : '套用插件邮件信封' }}</span>
          </label>
          <VButton type="primary" :loading="waitlistSending" @click="sendWaitlistNotice">
            给全部候补发送通知
          </VButton>
        </div>
      </div>
      <VLoading v-if="waitlistLoading" />
      <VEmpty v-else-if="waitlist.length === 0" title="暂无候补" description="名额满时登记的邮箱会出现在这里" />
      <div v-else class="gn-table-wrap">
        <table class="gn-table">
          <thead><tr><th>邮箱</th><th>登记时间</th><th>来源</th><th>已确认</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="item in waitlist" :key="item.name">
              <td class="gn-email">{{ item.email }}</td>
              <td class="gn-time">{{ item.createdAt }}</td>
              <td>{{ item.source === 'quota-full' ? '名额已满' : item.source }}</td>
              <td>{{ item.pendingConfirmation ? '待确认（不群发/不导出）' : '已确认' }}</td>
              <td>
                <button type="button" class="gn-icon-btn gn-icon-btn--danger" title="删除候补登记" aria-label="删除候补登记" @click="removeWaitlist(item)">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="M19 6l-1 14H6L5 6"/><path d="M10 10v6M14 10v6"/></svg>
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <!-- 退订名单 -->
    <section v-show="tab === 'unsubscribe'" class="gn-panel">
      <div class="gn-toolbar">
        <p class="gn-help gn-swap-help">
          邮件页底退订链接会打开确认页，用户二次确认后退订，这里的邮箱将不再收到任何晚安邮件。
          文案与站点地址在「设置 → 退订设置」里修改。
        </p>
        <div class="gn-spacer"></div>
        <VButton size="sm" :loading="unsubscribeLoading" @click="fetchUnsubscribes"><IconRefreshLine /></VButton>
      </div>
      <VLoading v-if="unsubscribeLoading" />
      <VEmpty v-else-if="validUnsubscribes.length === 0" title="暂无退订" description="没有人退订晚安计划" />
      <div v-else class="gn-table-wrap">
        <table class="gn-table">
          <thead><tr><th>邮箱</th><th>退订时间</th><th>来源</th><th>操作</th></tr></thead>
          <tbody>
            <tr v-for="(item, i) in validUnsubscribes" :key="item.email || i">
              <td class="gn-email">{{ item.email }}</td>
              <td class="gn-time">{{ item.unsubscribedAt }}</td>
              <td>{{ item.source === 'mail' ? '邮件链接' : '后台手动' }}</td>
              <td><VButton size="sm" @click="restoreUnsubscribe(item.email)">恢复发信</VButton></td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <!-- 发信统计 -->
    <section v-show="tab === 'stats'" class="gn-panel">
      <div class="gn-toolbar">
        <p class="gn-help">以校墙为主统计报名与发信；成功投递才计入。展开校墙可看成员参与次数。</p>
        <div class="gn-spacer"></div>
        <VButton size="sm" :loading="statsLoading" @click="fetchStats"><IconRefreshLine /></VButton>
        <VButton size="sm" @click="exportFailuresCsv">下载失败名单</VButton>
        <VButton size="sm" type="danger" :loading="statsLoading" @click="clearStats">清除统计</VButton>
      </div>

      <!-- 发信失败补发 -->
      <div ref="resendCard" class="gn-form-card gn-resend-card">
        <div class="gn-toolbar gn-resend-head">
          <div class="gn-resend-title-wrap">
            <h3 class="gn-card-title" style="margin-bottom:4px">发信失败补发</h3>
            <p class="gn-help">按邮箱去重，自动排除退订人员。走已配置的 SMTP 通道（独立 SMTP 优先，其次 Halo 系统邮箱），每封随机间隔 3～5 秒，连续 3 封失败自动停止。</p>
          </div>
          <div class="gn-spacer"></div>
          <span class="gn-resend-badge">{{ resendAllPool ? `手动范围 ${failures?.total ?? 0} 人` : `待补发 ${failures?.total ?? 0} 人` }}</span>
          <VButton size="sm" :loading="failuresLoading" @click="fetchFailures()">
            <IconRefreshLine />
          </VButton>
        </div>

        <div class="gn-resend-source-row" style="margin-top:8px; flex-wrap:wrap; align-items:center; gap:8px">
          <label class="gn-resend-label">人员范围</label>
          <VButton size="sm" :type="resendAllPool ? 'default' : 'primary'" :disabled="resendProgress?.running"
            @click="switchResendPool(false)">仅失败名单</VButton>
          <VButton size="sm" :type="resendAllPool ? 'primary' : 'default'" :disabled="resendProgress?.running"
            @click="switchResendPool(true)">从全部报名者中手动勾选</VButton>
          <span v-if="resendAllPool" class="gn-help">已显示全部未退订报名者（默认不勾选，请核对后勾选需要补发的人）</span>
        </div>

        <div v-if="!resendAllPool && !failuresLoading && (failures?.items || []).length === 0"
          class="gn-help" style="margin-top:8px; padding:10px 12px; border:1px dashed var(--color-border); border-radius:6px; display:flex; align-items:center; gap:10px; flex-wrap:wrap">
          <span>严格失败名单当前为 0 人。若历史发送状态曾被覆盖为「成功」，可手动指定补发对象：</span>
          <VButton size="sm" type="primary" @click="switchResendPool(true)">手动从全部报名者中选择补发</VButton>
        </div>

        <div class="gn-resend-source-row">
          <label class="gn-resend-label">补发内容来源</label>
          <select v-model="resendSourceType" class="gn-select" :disabled="resendProgress?.running" @change="onResendSourceChange">
            <option v-if="letters.length" value="letter">定时发信任务</option>
            <option v-if="scheduleConfig?.spec?.mailBody" value="schedule">旧版定时配置</option>
            <option value="custom">手动指定正文</option>
          </select>
          <select v-if="resendSourceType === 'letter'" v-model="resendLetterName"
            class="gn-select gn-resend-letter-select" :disabled="resendProgress?.running" @change="onResendSourceChange">
            <option value="" disabled>请选择任务</option>
            <option v-for="l in letters" :key="l.name" :value="l.name">
              {{ l.subject && l.subject !== (l.title || l.name) ? `${l.title || l.name} · ${l.subject}` : (l.title || l.name) }}
            </option>
          </select>
          <div class="gn-spacer"></div>
          <VButton v-if="resendProgress?.running" size="sm" type="danger" :loading="resendCancelling" @click="cancelResend">
            取消补发
          </VButton>
          <VButton v-else type="primary" size="sm" :loading="resendStarting" :disabled="!canStartResend" @click="startResend">
            补发选中（{{ resendSelected.length }} 人）
          </VButton>
        </div>

        <div v-if="resendSourceType === 'custom'" class="gn-resend-custom">
          <input v-model="resendSubject" class="gn-input" placeholder="邮件主题（留空使用默认晚安主题）" :disabled="resendProgress?.running" />
          <textarea v-model="resendBody" class="gn-textarea" rows="6" placeholder="填写要补发的邮件正文（支持 HTML，可用 {{NAME}} 等占位符）" :disabled="resendProgress?.running"></textarea>
          <label class="gn-resend-html-check">
            <input type="checkbox" v-model="resendHtml" :disabled="resendProgress?.running" />
            <span>正文是完整 HTML，原样发送不套插件信封外壳</span>
          </label>
        </div>

        <div v-if="resendProgress && resendProgress.state !== 'IDLE'" class="gn-resend-progress" :class="{ 'is-running': resendProgress.running }">
          <div class="gn-resend-progress-top">
            <strong>{{ resendStateText }}</strong>
            <span>{{ resendProgress.sourceLabel }}</span>
            <div class="gn-spacer"></div>
            <span>成功 {{ resendProgress.sent }} · 失败 {{ resendProgress.failed }} · 进度 {{ resendProgress.done }}/{{ resendProgress.total }}</span>
          </div>
          <div class="gn-resend-bar"><i :style="{ width: resendPercent + '%' }"></i></div>
          <p class="gn-help" style="margin:8px 0 0">{{ resendProgress.message }}</p>
          <p v-if="resendProgress.currentEmail" class="gn-help" style="margin:4px 0 0">当前发送：{{ resendProgress.currentEmail }}</p>
          <ul v-if="resendProgress.recent.length" class="gn-resend-recent">
            <li v-for="(r, idx) in resendProgress.recent.slice(0, 5)" :key="r.at + idx" :title="r.error || ''">
              <b :class="r.success ? 'gn-ok-text' : 'gn-fail-text'">{{ r.success ? "成功" : "失败" }}</b>
              <span class="gn-email">{{ r.email }}</span>
              <small v-if="!r.success && r.error">{{ r.error }}</small>
            </li>
          </ul>
        </div>

        <div class="gn-table-wrap gn-resend-table-wrap">
          <table v-if="(failures?.items || []).length" class="gn-table">
            <thead>
              <tr>
                <th style="width:44px"><input type="checkbox" :checked="resendAllChecked" @change="toggleAllResend" /></th>
                <th>称呼</th>
                <th>邮箱</th>
                <th>学校</th>
                <th>{{ resendAllPool ? '状态 / 说明' : '失败原因' }}</th>
                <th v-if="resendSourceType === 'letter'">本次补发主题</th>
                <th>{{ resendAllPool ? '最近记录时间' : '最近失败时间' }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="p in failures?.items" :key="p.email">
                <td><input type="checkbox" :value="p.email" v-model="resendSelected" /></td>
                <td><b>{{ p.nickname || "—" }}</b></td>
                <td class="gn-email">{{ p.email }}</td>
                <td>{{ p.school || "—" }}</td>
                <td class="gn-resend-reason" :title="p.failReason">{{ p.failReason }}</td>
                <td v-if="resendSourceType === 'letter'" :title="p.resendSubject">{{ p.resendSubject || "—" }}</td>
                <td class="gn-time">{{ p.lastFailedAt ? formatDatetime(p.lastFailedAt) : "—" }}</td>
              </tr>
            </tbody>
          </table>
          <VEmpty v-else :title="resendAllPool ? '暂无可勾选的报名者' : '当前没有待补发的失败人员'"
            :description="resendAllPool ? '所有报名者均已退订或邮箱无效' : '发信失败且之后未成功投递的人会显示在这里；也可点击上方「从全部报名者中手动勾选」'" />
        </div>
        <p v-if="failures?.unsubscribedExcluded" class="gn-help" style="margin-top:8px">
          另有 {{ failures.unsubscribedExcluded }} 位失败邮箱因已退订已自动跳过，不会补发。
        </p>
      </div>

      <VLoading v-if="statsLoading" />
      <template v-else-if="stats">
        <div class="gn-stat-cards">
          <div class="gn-stat-card"><span>参与校墙</span><strong>{{ schoolStatRows.length }}</strong></div>
          <div class="gn-stat-card"><span>报名人数</span><strong>{{ schoolStatTotalSignups }}</strong></div>
          <div class="gn-stat-card"><span>成功发信</span><strong>{{ schoolStatTotalSent }}</strong></div>
        </div>

        <h3 class="gn-card-title gn-mt">各校墙报名与发信</h3>
        <VEmpty v-if="schoolStatRows.length === 0" title="暂无校墙数据" description="报名后这里会按校墙汇总" />
        <div v-else class="gn-school-stats">
          <details v-for="row in schoolStatRows" :key="row.school" class="gn-school-stat"
            @toggle="onSchoolToggle(row.school, $event)">
            <summary class="gn-school-stat-summary">
              <div class="gn-school-stat-name">
                <img v-if="schoolAvatar(row.school)" class="gn-school-stat-avatar gn-school-stat-avatar-img"
                  :src="schoolAvatar(row.school)" :alt="schoolDisplayName(row.school)" />
                <span v-else class="gn-school-stat-avatar">{{ schoolDisplayName(row.school).charAt(0) }}</span>
                <strong :title="row.school">{{ schoolDisplayName(row.school) }}</strong>
              </div>
              <div class="gn-school-stat-metrics">
                <div><span>报名人数</span><b>{{ row.signups }}</b></div>
                <div><span>成功发信</span><b>{{ row.sent }}</b></div>
                <div><span>完成率</span><b>{{ schoolRate(row.signups, row.sent) }}%</b></div>
              </div>
              <span class="gn-school-stat-caret">›</span>
            </summary>
            <div class="gn-school-stat-members">
              <p v-if="schoolMemberLoading[row.school]" class="gn-help">正在加载成员明细…</p>
              <p v-else-if="schoolMemberError[row.school]" class="gn-help">{{ schoolMemberError[row.school] }}</p>
              <p v-else-if="(schoolMemberCache[row.school] || []).length === 0" class="gn-help">该校暂无报名成员。</p>
              <table v-else class="gn-table">
                <thead><tr><th>成员</th><th>邮箱</th><th>状态</th><th>参与次数</th></tr></thead>
                <tbody>
                  <tr v-for="m in schoolMemberCache[row.school]" :key="m.email">
                    <td><b>{{ m.name }}</b></td>
                    <td class="gn-email">{{ m.email }}</td>
                    <td>{{ statusText(m.status) }}</td>
                    <td>{{ m.count }} 次</td>
                  </tr>
                </tbody>
              </table>
              <p v-if="schoolMemberTotal[row.school] > (schoolMemberCache[row.school] || []).length" class="gn-help">
                已显示 {{ (schoolMemberCache[row.school] || []).length }} / {{ schoolMemberTotal[row.school] }} 人
                <button type="button" class="gn-link-btn" :disabled="schoolMemberLoading[row.school]"
                  @click="loadSchoolMembers(row.school, true)">加载下一页</button>
              </p>
            </div>
          </details>
        </div>
      </template>
      <VEmpty v-else title="未加载到统计" description="点刷新重试" />
    </section>

    <!-- 活动评价 -->
    <section v-show="tab === 'evaluation'" class="gn-panel">
      <EvaluationPanel @total-change="evaluationTotal = $event" />
    </section>

    <!-- 设置面板 -->

    <section v-show="tab === 'settings'" class="gn-panel">

      <div class="gn-subtabs">

        <button :class="['gn-subtab', { active: settingsTab === 'basic' }]" @click="settingsTab = 'basic'">报名与准入</button>

        <button :class="['gn-subtab', { active: settingsTab === 'texts' }]" @click="settingsTab = 'texts'">前台文案</button>

        <button :class="['gn-subtab', { active: settingsTab === 'mail' }]" @click="settingsTab = 'mail'">发信邮箱</button>

        <div class="gn-spacer"></div>

        <VButton size="sm" type="primary" :loading="settingsSaving" @click="handleSaveSettings">保存设置</VButton>

      </div>



      <VLoading v-if="settingsLoading" />

      <div v-else-if="settings" class="gn-settings">

        <!-- 报名与准入 -->

        <div v-show="settingsTab === 'basic'" class="gn-form-card">

          <h3 class="gn-card-title">报名开关与名额</h3>

          <div class="gn-switch-grid">

            <div class="gn-switch-cell">

              <div class="gn-switch-meta"><b>开放报名</b><span>关闭后前台无法提交</span></div>

              <label class="gn-switch-line">

                <input v-model="settings.signupOpen" type="checkbox" />

                <span :class="{ on: settings.signupOpen }">{{ settings.signupOpen ? "已开启" : "已关闭" }}</span>

              </label>

            </div>

            <div class="gn-switch-cell">

              <div class="gn-switch-meta"><b>同一设备禁止二次报名</b><span>按设备去重，防止重复提交</span></div>

              <label class="gn-switch-line">

                <input v-model="settings.deviceDedupe" type="checkbox" />

                <span :class="{ on: settings.deviceDedupe }">{{ settings.deviceDedupe ? "已开启" : "已关闭" }}</span>

              </label>

            </div>

            <div class="gn-switch-cell">

              <div class="gn-switch-meta"><b>五晚信件随机打乱</b><span>同一人五晚不重复，不发送本人寄语</span></div>

              <label class="gn-switch-line">

                <input v-model="settings.shuffleLetters" type="checkbox" />

                <span :class="{ on: settings.shuffleLetters }">{{ settings.shuffleLetters ? "已开启" : "已关闭" }}</span>

              </label>

            </div>

          </div>

          <div class="gn-field-row gn-mt">

            <label>名额模式 <span class="gn-unit">（两种方式只能选一个）</span></label>

            <div class="gn-mode-switch">

              <button type="button" :class="['gn-mode-btn',{active:settings.quotaMode==='total'}]" @click="settings.quotaMode='total'">

                <b>全校总名额</b><span>所有学校共用一个名额上限</span>

              </button>

              <button type="button" :class="['gn-mode-btn',{active:settings.quotaMode==='perSchool'}]" @click="settings.quotaMode='perSchool'">

                <b>各校单独名额</b><span>每个校墙单独限额，总名额失效</span>

              </button>

            </div>

          </div>

          <div v-if="settings.quotaMode==='total'" class="gn-field-row">

            <label>总名额上限 <span class="gn-unit">人</span></label>

            <input v-model.number="settings.totalQuota" class="gn-input gn-input--sm" type="number" min="0" />

            <span class="gn-help">0 表示不限。此模式下「各校单独名额」不生效。</span>

          </div>



          <h3 class="gn-card-title gn-mt">报名时间</h3>

          <p class="gn-help">按北京时间生效。留空表示不限制；未到开放时间或已结束，前台不再显示报名表单，首屏改为显示倒计时或结束提示（文案可在「前台文案」里改）。</p>

          <div class="gn-two-col">

            <div class="gn-field-row">

              <label>开放报名时间</label>

              <input v-model="settings.signupStartAt" class="gn-input" type="datetime-local" />

            </div>

            <div class="gn-field-row">

              <label>结束报名时间</label>

              <input v-model="settings.signupEndAt" class="gn-input" type="datetime-local" />

            </div>

          </div>

          <p v-if="signupTimeWarning" class="gn-help gn-warn">{{ signupTimeWarning }}</p>



          <h3 class="gn-card-title gn-mt">

            参与校墙（白名单）

            <span class="gn-quota-total">已报名 {{ registeredTotal }} 人</span>

            <span class="gn-quota-total gn-quota-total--ghost">名额总数 {{ quotaTotal || '不限' }}</span>

          </h3>

          <p class="gn-help">从下方选择器添加参与本次活动的学校；只有加入的学校可报名，留空则不限制。</p>



          <!-- 已选学校：卡片 + 单独名额 + 报名进度 -->

          <div class="gn-school-list">

            <div v-for="school in settings.allowedSchools" :key="school" class="gn-school-card">

              <div class="gn-school-card-top">

                <div class="gn-school-info">

                  <span class="gn-school-name">{{ schoolLabel(school) }}</span>

                  <span class="gn-school-full">{{ school }}</span>

                </div>

                <button type="button" class="gn-school-remove" title="移除该校" @click="removeSchool(school)">×</button>

              </div>

              <div class="gn-school-quota" :class="{ 'is-off': settings.quotaMode !== 'perSchool' }">

                <label>名额</label>

                <input

                  v-model.number="settings.schoolQuotas[school]"

                  class="gn-input gn-quota-input"

                  type="number"

                  min="0"

                  placeholder="不限"

                  :disabled="settings.quotaMode !== 'perSchool'"

                />

              </div>

              <div class="gn-school-progress">

                <div class="gn-progress" :class="{ 'is-off': settings.quotaMode !== 'perSchool' }">

                  <div class="gn-progress-fill" :style="{ width: schoolPercent(school) + '%' }"></div>

                </div>

                <span class="gn-school-count">

                  已报名 <b>{{ schoolUsed(school) }}</b>

                  <template v-if="settings.quotaMode === 'perSchool'">

                    <template v-if="schoolQuotaOf(school) > 0"> / {{ schoolQuotaOf(school) }}</template>

                    <template v-else> · 不限</template>

                  </template>

                </span>

              </div>

            </div>

            <p v-if="settings.allowedSchools.length === 0" class="gn-help gn-school-empty">

              尚未添加参与学校（当前不限制），从下方选择器添加。

            </p>

          </div>



          <!-- 未选学校：收进下拉选择器，默认不展示 -->

          <div class="gn-add-school">

            <label class="gn-add-label">＋ 添加学校</label>

            <div class="gn-add-controls">

              <div class="gn-school-dd gn-add-dd">

                <button

                  type="button"

                  :class="['gn-dd-trigger', { open: addSchoolOpen }]"

                  @click.stop="toggleAddSchool($event)"

                >

                  <span :class="['gn-dd-text', { muted: !pendingSchool }]">

                    {{ pendingSchool ? schoolLabel(pendingSchool) : "请选择要添加的学校" }}

                  </span>

                  <span class="gn-dd-arrow">▾</span>

                </button>

                <div

                  v-if="addSchoolOpen"

                  :class="['gn-dd-panel', { 'gn-dd-panel--up': addSchoolUp }]"

                  @click.stop

                >

                  <input

                    v-model="memberSearch"

                    class="gn-input gn-dd-search"

                    placeholder="输入关键字筛选学校…"

                  />

                  <div class="gn-dd-list">

                    <button

                      v-for="opt in unselectedSchools"

                      :key="opt.school"

                      type="button"

                      :class="['gn-dd-item', 'gn-dd-item--btn', { sel: pendingSchool === opt.school }]"

                      @click="pickAddSchool(opt.school)"

                    >

                      <span class="gn-dd-label">{{ opt.label }}</span>

                      <span class="gn-dd-sub">{{ opt.school }}</span>

                    </button>

                    <p v-if="unselectedSchools.length === 0" class="gn-help">没有更多可选学校了。</p>

                  </div>

                </div>

              </div>

              <VButton size="sm" type="primary" :disabled="!pendingSchool" @click="addSchool">添加</VButton>

            </div>

          </div>



          <h3 class="gn-card-title gn-mt">提示文案</h3>

          <div class="gn-two-col">

            <div class="gn-field-row">

              <label>未参与提示</label>

              <input v-model="settings.notAllowedMessage" class="gn-input" />

            </div>

            <div class="gn-field-row">

              <label>总名额已满提示 <span class="gn-unit">（全校模式）</span></label>

              <input v-model="settings.quotaFullMessage" class="gn-input" />

            </div>

            <div class="gn-field-row">

              <label>单校名额已满提示 <span class="gn-unit">（各校模式）</span></label>

              <input v-model="settings.schoolQuotaFullMessage" class="gn-input" />

            </div>

            <div class="gn-field-row">

              <label>重复设备提示</label>

              <input v-model="settings.deviceDuplicateMessage" class="gn-input" />

            </div>

            <div class="gn-field-row gn-mt">

              <label>成员跑马灯速度 <span class="gn-unit">秒 / 圈</span></label>

              <input v-model.number="settings.marqueeDuration" class="gn-input gn-input--sm" type="number" min="8" max="120" />

              <span class="gn-help">8–120 秒，数字越小越快；手机端自动按 0.75 倍计算。</span>

            </div>

            <div class="gn-field-row">

              <label>联系邮箱</label>

              <input v-model="settings.contactEmail" class="gn-input" type="email" />

            </div>

          </div>



          <h3 class="gn-card-title gn-mt">发信台授权码</h3>

          <p class="gn-help">独立发信台网页的进入口令。设置后访问 <code class="gn-console-url">/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/console</code>，输入此授权码进入。留空则禁止进入。</p>

          <div class="gn-two-col">

            <div class="gn-field-row">

              <label>授权码</label>

              <input v-model="settings.consoleCode" class="gn-input" type="text" placeholder="设置一个仅团队知晓的口令" />

            </div>

            <div class="gn-field-row">

              <label>快速打开发信台</label>

              <a class="gn-console-link" :href="consoleUrl" target="_blank" rel="noopener">在新窗口打开发信台 ↗</a>

            </div>

          </div>

        </div>



        <!-- 前台文案 -->
        <div v-show="settingsTab === 'texts'" class="gn-form-card">
          <h3 class="gn-card-title">前台文案</h3>
          <p class="gn-help">按区域修改报名页文字，改动保存后前台立即生效。</p>

          <details v-for="(group, gi) in textGroups" :key="group.title" class="gn-text-section" :open="gi < 3">
            <summary class="gn-text-section-head">
              <span>{{ group.title }}</span>
              <small>{{ group.keys.length }} 项</small>
            </summary>
            <div class="gn-text-section-body">
              <p v-if="group.hint" class="gn-help">{{ group.hint }}</p>
              <div v-for="key in group.keys" :key="key"
                :class="['gn-text-row', { 'gn-text-row--wide': key === 'privacy.html' }]">
                <div class="gn-text-label"><span>{{ textLabels[key] || key }}</span></div>
                <textarea v-model="settings.texts[key]" class="gn-text-input"
                  @input="autoGrowTextarea"
                  :rows="key === 'privacy.html' ? 14 : 2"
                  :placeholder="textLabels[key] || key"></textarea>
                <button class="gn-link" type="button" @click="resetText(key)">还原默认</button>
              </div>
            </div>
          </details>
        </div>

        <!-- 发信邮箱 -->

        <div v-show="settingsTab === 'mail'" class="gn-form-card">
          <div class="gn-account gn-mailbox-card">
            <div class="gn-account-head gn-mailbox-head">
              <strong class="gn-mailbox-title">邮箱容量自动清理（含 Halo 系统邮箱）</strong>
              <div class="gn-spacer"></div>
              <VButton size="sm" :disabled="mailboxLoading || mailboxTriggering"
                @click="refreshMailboxStatus()">刷新状态</VButton>
              <VButton size="sm" :disabled="mailboxLoading || mailboxTriggering || mailboxStatus?.running"
                @click="runMailboxCleanup()">
                {{ mailboxStatus?.running || mailboxTriggering ? "处理中…" : "检查并清理（超 900MB）" }}
              </VButton>
            </div>
            <ul class="gn-mailbox-tips">
              <li><b>覆盖范围</b>：自动包含 Halo「系统 → 邮件」里配置的发信邮箱，<b>不需要</b>开启下方「使用独立邮箱发信」；若同时开启了独立邮箱，也会一并检查（同一邮箱自动去重）。</li>
              <li><b>自动清理</b>：每 6 小时检查一次。超过 900 MB 时，按旧到新彻底删除「已删除/垃圾箱」→「已发送」，降到 200 MB 以下；收件箱与草稿箱不动。</li>
              <li><b>群发保护</b>：最后一晚 10 MB/封、上百份的大邮件，无论走 Halo 系统邮箱还是独立邮箱，发信前与发信过程中都会在约 800 MB 提前清理「已发送」，防止写满 1 GB 发不出去。</li>
              <li><b>手动清理</b>：每行右侧「清理到 200MB」立即彻底清理该邮箱旧邮件，可用来测试（二次确认，不可恢复）。IMAP 自动连接（如 smtp.qq.com → imap.qq.com），用同一授权码，需邮箱已开启 IMAP。</li>
            </ul>
            <div class="gn-mailbox-list">
              <div v-if="mailboxRows.length === 0" class="gn-help">
                {{ mailboxLoading ? "正在读取…" : "暂无可用邮箱。请先在 Halo 后台「系统 → 邮件」里开启 SMTP 发信，或开启下方「使用独立邮箱发信」并填写邮箱账号。" }}
              </div>
              <div v-for="s in mailboxRows" :key="s.accountId || s.username" class="gn-mailbox-item">
                <div class="gn-mailbox-line">
                  <div class="gn-mailbox-id">
                    <strong>{{ s.label || s.username }}</strong>
                    <small>{{ s.username }}<template v-if="s.accountId === 'halo-system'"> · 来自 Halo 邮件设置</template></small>
                  </div>
                  <div class="gn-spacer"></div>
                  <span v-if="mailboxIsBusy(s)" class="gn-mailbox-badge">正在检查/清理…</span>
                  <template v-if="s.checked && s.ok">
                    <div class="gn-mailbox-usage">
                      <span :class="['gn-mailbox-mb', { over: s.usagePercent >= 90, warn: s.usagePercent >= 80 && s.usagePercent < 90 }]">
                        {{ formatMb(s.usedBytes) }} <em>/ {{ formatMb(s.limitBytes) }}（{{ s.usagePercent }}%）</em>
                      </span>
                      <div class="gn-mailbox-bar">
                        <i :class="{ over: s.usagePercent >= 90, warn: s.usagePercent >= 80 && s.usagePercent < 90 }"
                          :style="{ width: Math.min(100, s.usagePercent) + '%' }"></i>
                      </div>
                    </div>
                  </template>
                  <span v-else-if="s.checked && !s.ok" class="gn-mailbox-mb err">读取失败</span>
                  <span v-else class="gn-mailbox-mb muted">未检查</span>
                  <VButton size="sm"
                    :disabled="mailboxMsgLoading && mailboxDetailOpen && detailAccountKey === (s.accountId || s.username)"
                    @click="openMailboxDetail(s)">
                    {{ mailboxDetailOpen && detailAccountKey === (s.accountId || s.username) ? "收起明细" : "查看/选删邮件" }}
                  </VButton>
                  <VButton size="sm" type="danger" class="gn-mailbox-del"
                    :title="'彻底删除「已删除/垃圾箱」和「已发送」的旧邮件到 200MB 以下（不可恢复）'"
                    :disabled="mailboxLoading || mailboxTriggering || mailboxStatus?.running"
                    @click="confirmMailboxCleanup(s.accountId || s.username, s.label || s.username)">
                    清理到 200MB
                  </VButton>
                </div>
                <p :class="['gn-help', 'gn-mailbox-msg', { err: !s.ok && s.checked }]">{{ s.message }}</p>
                <div class="gn-mailbox-meta">
                  <span v-if="s.lastCleanupAt" class="gn-mailbox-tag" :title="s.lastCleanupAt">
                    上次清理 {{ s.deletedCount }} 封（{{ shortTime(s.lastCleanupAt) }}）
                  </span>
                  <span v-if="s.checkedAt" class="gn-mailbox-time">检查于 {{ shortTime(s.checkedAt) }}</span>
                </div>
                <ul v-if="s.logs && s.logs.length" class="gn-mailbox-logs">
                  <li v-for="(log, i) in s.logs" :key="i">{{ log }}</li>
                </ul>
              </div>
              <p v-if="mailboxStatus?.lastRunAt" class="gn-help">上次检查：{{ mailboxStatus.lastRunAt }}</p>
            </div>

            <div v-if="mailboxDetailOpen" ref="detailPanelRef" class="gn-mailbox-detail">
              <div class="gn-mailbox-detail-head">
                <strong>邮件明细：{{ detailAccountLabel || detailAccountKey }}</strong>
                <span class="gn-help">（实时只读拉取，不会把邮件标为已读；只列出垃圾箱/已发送，收件箱绝不出现）</span>
              </div>
              <div v-if="mailboxRows.length > 1" class="gn-mailbox-switch">
                <button v-for="r in mailboxRows" :key="r.accountId || r.username" type="button"
                  :class="['gn-msg-pill', { active: detailAccountKey === (r.accountId || r.username) }]"
                  @click="switchDetailAccount(r.accountId || r.username)">
                  {{ r.label || r.username }}
                </button>
              </div>
              <div class="gn-msg-toolbar">
                <label class="gn-msg-ctrl">排序
                  <select v-model="mailboxMsgSort" class="gn-input gn-input-sm">
                    <option value="oldest">时间从旧到新</option>
                    <option value="largest">单封从大到小</option>
                    <option value="newest">时间从新到旧</option>
                  </select>
                </label>
                <label class="gn-msg-ctrl">显示
                  <select v-model.number="mailboxMsgLimit" class="gn-input gn-input-sm">
                    <option :value="100">前 100 封</option>
                    <option :value="200">前 200 封</option>
                    <option :value="500">前 500 封</option>
                  </select>
                </label>
                <VButton size="sm" :disabled="mailboxMsgLoading || mailboxMsgDeleting" @click="loadMailboxMessages(true)">
                  {{ mailboxMsgLoading ? "正在拉取…" : "重新从服务器拉取" }}
                </VButton>
                <div class="gn-spacer"></div>
                <VButton size="sm" type="danger"
                  :disabled="selectedMsgKeys.length === 0 || mailboxMsgLoading || mailboxMsgDeleting"
                  @click="confirmDeleteSelected">
                  {{ mailboxMsgDeleting ? "正在删除…" : `彻底删除所选（${selectedMsgKeys.length}）` }}
                </VButton>
              </div>

              <div v-if="mailboxMessages" :class="['gn-msg-summary', { err: !mailboxMessages.ok }]">
                <template v-if="mailboxMessages.ok">
                  <div class="gn-msg-summary-line">
                    <span>邮箱总占用：<b>{{ formatSize(mailboxMessages.usedBytes) }}</b><template v-if="mailboxMessages.limitBytes"> / {{ formatSize(mailboxMessages.limitBytes) }}</template></span>
                    <span>可清理文件夹合计：<b>{{ mailboxMessages.totalCount }} 封（{{ formatSize(mailboxMessages.totalBytes) }}）</b></span>
                  </div>
                  <div class="gn-help">
                    其中已删除/垃圾箱 {{ mailboxMessages.trashCount }} 封、已发送 {{ mailboxMessages.sentCount }} 封；其余占用来自收件箱、草稿箱等，不在下面列表里，也不会被删。
                  </div>
                  <div class="gn-help">{{ mailboxMessages.message }}</div>
                </template>
                <div v-else class="gn-msg-err">{{ mailboxMessages.message }}</div>
              </div>

              <div v-if="mailboxLastDeleteText" :class="['gn-msg-banner', { ok: mailboxLastDeleteOk }]">
                <div><b>{{ mailboxLastDeleteOk ? "删除结果：" : "结果提示：" }}</b>{{ mailboxLastDeleteText }}</div>
                <ul v-if="mailboxLastDeleteLogs.length" class="gn-msg-banner-logs">
                  <li v-for="(log, i) in mailboxLastDeleteLogs" :key="i">{{ log }}</li>
                </ul>
              </div>

              <div v-if="mailboxMessages && mailboxMessages.ok && mailboxMessages.messages.length" class="gn-msg-selectbar">
                <label class="gn-msg-checkall">
                  <input type="checkbox" :checked="allVisibleSelected" @change="toggleSelectAllVisible" />
                  <span>全选当前显示的 {{ mailboxMessages.messages.length }} 封</span>
                </label>
                <span class="gn-help">已勾选 {{ selectedMsgKeys.length }} 封</span>
              </div>

              <div v-if="mailboxMsgLoading && !mailboxMessages" class="gn-help gn-msg-empty">正在从服务器拉取邮件列表…</div>
              <div v-else-if="mailboxMessages && mailboxMessages.ok && mailboxMessages.messages.length === 0"
                class="gn-help gn-msg-empty">
                服务器「已删除/垃圾箱」和「已发送」里现在是空的（0 封）。如果你刚刚删除了邮件，列表里没有它们了，说明已经真正删干净。
              </div>

              <div v-if="mailboxMsgLoadError && mailboxMessages && mailboxMessages.ok" class="gn-msg-err" style="margin: 6px 0">
                {{ mailboxMsgLoadError }}
              </div>

              <div v-if="mailboxMessages && mailboxMessages.ok && mailboxMessages.messages.length" class="gn-msg-list">
                <div v-for="m in mailboxMessages.messages" :key="msgKey(m)" :class="['gn-msg-item', { checked: isMsgChecked(m) }]" @click="toggleMsgChecked(m)">
                  <input type="checkbox" :checked="isMsgChecked(m)" @click.stop @change="toggleMsgChecked(m)" />
                  <div class="gn-msg-body">
                    <div class="gn-msg-top">
                      <span :class="['gn-msg-folder', { sent: m.folderType === 'sent' }]">{{ m.folderLabel }}</span>
                      <span class="gn-msg-size">{{ formatSize(m.sizeBytes) }}</span>
                      <span class="gn-msg-date">{{ m.date }}</span>
                    </div>
                    <div class="gn-msg-subject">{{ m.subject || "（无主题）" }}</div>
                    <div class="gn-msg-addr">{{ m.folderType === "sent" ? "收件人：" + (m.to || "-") : "发件人：" + (m.from || "-") }}</div>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <h3 class="gn-card-title gn-mt">发信方式</h3>

          <div class="gn-field-row">

            <label>使用独立邮箱发信（不依赖 Halo 邮件插件）</label>

            <label class="gn-switch-line">

              <input v-model="settings.smtpEnabled" type="checkbox" />

              <span>{{ settings.smtpEnabled ? "已开启" : "已关闭（回退 Halo 通知中心）" }}</span>

            </label>

            <span class="gn-help">开启后使用下方配置的 QQ 等邮箱发信，可配置多个账号按校墙分配。独立 SMTP 未投递且存在已勾选「备用通道」的启用账号时，才使用插件自有备用凭据；未配置备用通道时明确返回 NOT_CONFIGURED，不会读取 Halo 系统邮件凭据。</span>

          </div>

          <p class="gn-help" style="margin: 8px 0; padding: 8px 10px; background: #f8f3ff; border-radius: 6px;">
            升级提示：卡池仅收录报名时明示同意交换寄语的报名（exchangeSelected=true）；升级前存量报名的同意字段为空，按「未同意」处理，公开卡池可能暂为空，需由站长在报名列表中为存量成员补充同意后方可进入卡池。
          </p>

          <div class="gn-field-row">

            <label>授权的内网 SMTP 主机白名单（可选，逗号分隔；精确主机名或 *.suffix）</label>

            <input v-model="settings.allowedSmtpHosts" class="gn-input" placeholder="如：mail.campus.edu.cn,*.internal.edu.cn" />

            <span class="gn-help">默认拒绝所有本机/内网/特殊保留段 SMTP 目标。仅在此显式授权内网发信服务器；命中白名单时仍会固定已校验 IP 并强制 TLS，防止 DNS 重绑定与明文降级。亦可另用系统属性 nucma.mail.allowedSmtpHosts 配置。</span>

          </div>



          <div v-if="settings.smtpEnabled">

            <div class="gn-account" v-for="(acc, idx) in settings.mailAccounts" :key="acc.id">

              <div class="gn-account-head">

                <strong>账号 {{ idx + 1 }}</strong>

                <div class="gn-spacer"></div>

                <label class="gn-switch-line">

                  <input v-model="acc.enabled" type="checkbox" />

                  <span>启用</span>

                </label>

                <label class="gn-switch-line" title="勾选后作为插件自有备用发信通道；未勾选任何备用账号时明确返回 NOT_CONFIGURED，不会借用 Halo 系统凭据">

                  <input v-model="acc.fallback" type="checkbox" />

                  <span>备用通道</span>

                </label>

                <VButton size="sm" type="danger" @click="removeAccount(idx)">删除</VButton>

              </div>

              <div class="gn-two-col">

                <div class="gn-field-row">

                  <label>备注名</label>

                  <input v-model="acc.label" class="gn-input" placeholder="如：重庆大学校墙" />

                </div>

                <div class="gn-field-row">

                  <label>发件人显示名</label>

                  <input v-model="acc.fromName" class="gn-input" />

                </div>

              </div>

              <div class="gn-three-col">

                <div class="gn-field-row">

                  <label>SMTP 服务器</label>

                  <input v-model="acc.host" class="gn-input" placeholder="smtp.qq.com" />

                </div>

                <div class="gn-field-row">

                  <label>端口</label>

                  <input v-model.number="acc.port" class="gn-input" type="number" />

                </div>

                <div class="gn-field-row">

                  <label>SSL</label>

                  <label class="gn-switch-line">

                    <input v-model="acc.ssl" type="checkbox" />

                    <span>{{ acc.ssl ? "SSL(465)" : "STARTTLS(587)" }}</span>

                  </label>

                </div>

              </div>

              <div class="gn-two-col">

                <div class="gn-field-row">

                  <label>邮箱账号</label>

                  <input v-model="acc.username" class="gn-input" placeholder="xxx@qq.com" />

                </div>

                <div class="gn-field-row">

                  <label>授权码 / 密码</label>

                  <input v-model="acc.password" class="gn-input" type="password" placeholder="QQ 邮箱授权码" />

                </div>

              </div>

              <div class="gn-field-row">

                <label>负责的学校（报名时按学校匹配此账号；可多选，留空为通用账号）</label>

                <div class="gn-school-dd">

                  <button

                    type="button"

                    :class="['gn-dd-trigger', { open: openSchoolDrop === acc.id }]"

                    @click.stop="toggleSchoolDrop(acc.id, $event)"

                  >

                    <span :class="['gn-dd-text', { muted: !acc.schools.length }]">{{ accountSchoolSummary(acc) }}</span>

                    <span class="gn-dd-arrow">▾</span>

                  </button>

                  <div

                    v-if="openSchoolDrop === acc.id"

                    :class="['gn-dd-panel', { 'gn-dd-panel--up': schoolDropUp }]"

                    @click.stop

                  >

                    <input

                      v-model="schoolDropSearch"

                      class="gn-input gn-dd-search"

                      placeholder="输入关键字筛选学校…"

                    />

                    <div v-if="acc.schools.length" class="gn-dd-chosen">

                      <span v-for="s in acc.schools" :key="s" class="gn-dd-tag">

                        {{ schoolLabel(s) }}

                        <button type="button" class="gn-dd-tag-x" @click="toggleAccountSchool(acc, s)">×</button>

                      </span>

                    </div>

                    <div class="gn-dd-list">

                      <label

                        v-for="opt in filteredAccountSchools()"

                        :key="opt.school"

                        :class="['gn-dd-item', { sel: acc.schools.includes(opt.school) }]"

                      >

                        <input

                          type="checkbox"

                          :checked="acc.schools.includes(opt.school)"

                          @change="toggleAccountSchool(acc, opt.school)"

                        />

                        <span class="gn-dd-label">{{ opt.label }}</span>

                        <span class="gn-dd-sub">{{ opt.school }}</span>

                      </label>

                      <p v-if="filteredAccountSchools().length === 0" class="gn-help">没有匹配的学校。</p>

                    </div>

                  </div>

                </div>

              </div>

            </div>

            <VButton size="sm" @click="addAccount">+ 添加发信邮箱</VButton>



            <div class="gn-field-row gn-mt">

              <label>默认发信账号</label>

              <select v-model="settings.defaultMailAccountId" class="gn-input">

                <option value="">自动（第一个启用的通用账号）</option>

                <option v-for="acc in settings.mailAccounts" :key="acc.id" :value="acc.id">

                  {{ acc.label || acc.username || acc.id }}

                </option>

              </select>

            </div>

          </div>

          <h3 class="gn-card-title gn-mt">群发邮件内容</h3>
          <div class="gn-field-row">
            <label>邮件主题</label>
            <input v-model="settings.mailSubject" class="gn-input" />
          </div>
          <div class="gn-field-row">
            <label>邮件正文（支持 HTML）</label>
            <textarea v-model="settings.mailBody" class="gn-textarea" rows="8"
              placeholder="写下今晚想对大家说的话，可使用 HTML 标签…" />
          </div>

          <h3 class="gn-card-title gn-mt">退订设置</h3>
          <p class="gn-help">邮件正文里放 <code>&#123;&#123;UNSUB_URL&#125;&#125;</code> 即可生成带令牌的退订链接，文案用 <code>&#123;&#123;UNSUB_TEXT&#125;&#125;</code>。</p>
          <div class="gn-two-col">
            <div class="gn-field-row">
              <label>站点根地址</label>
              <input v-model="settings.siteBaseUrl" class="gn-input" placeholder="必填，例如 https://nucma.cn（留空时候补确认链接无法发出）" />
            </div>
            <div class="gn-field-row">
              <label>签名密钥（改后旧链接失效）</label>
              <input v-model="settings.unsubscribeSecret" class="gn-input" placeholder="留空自动生成随机密钥（存 Halo Secret）" />
            </div>
          </div>
          <div class="gn-field-row">
            <label>退订提示（按钮上方）</label>
            <input v-model="settings.unsubscribeHint" class="gn-input" />
          </div>
          <div class="gn-field-row">
            <label>退订按钮文字</label>
            <input v-model="settings.unsubscribeMailText" class="gn-input" />
          </div>
          <div class="gn-two-col">
            <div class="gn-field-row">
              <label>确认页标题</label>
              <input v-model="settings.unsubscribePageTitle" class="gn-input" />
            </div>
            <div class="gn-field-row">
              <label>确认按钮 / 取消按钮</label>
              <div class="gn-field-row">
                <input v-model="settings.unsubscribeConfirmButton" class="gn-input gn-input--sm" />
                <input v-model="settings.unsubscribeCancelButton" class="gn-input gn-input--sm" />
              </div>
            </div>
          </div>
          <div class="gn-field-row">
            <label>确认页说明（支持 HTML，{email} 替换邮箱）</label>
            <textarea v-model="settings.unsubscribePageBody" class="gn-textarea" rows="3" />
          </div>
          <div class="gn-two-col">
            <div class="gn-field-row">
              <label>二次提醒标题</label>
              <input v-model="settings.unsubscribeWarnTitle" class="gn-input" />
            </div>
            <div class="gn-field-row">
              <label>最终确认按钮</label>
              <input v-model="settings.unsubscribeFinalButton" class="gn-input" />
            </div>
          </div>
          <div class="gn-field-row">
            <label>二次提醒正文（支持 HTML）</label>
            <textarea v-model="settings.unsubscribeWarnBody" class="gn-textarea" rows="3" />
          </div>
          <div class="gn-field-row">
            <label>完成页标题</label>
            <input v-model="settings.unsubscribeDoneTitle" class="gn-input" />
          </div>
          <div class="gn-field-row">
            <label>完成页正文（支持 HTML）</label>
            <textarea v-model="settings.unsubscribeDoneBody" class="gn-textarea" rows="3" />
          </div>

          <h3 class="gn-card-title gn-mt">测试发信</h3>
          <div class="gn-test-row">
            <input v-model="testEmail" class="gn-input" type="email" placeholder="测试邮箱" />
            <input v-model="testSchool" class="gn-input" placeholder="学校（可选，用于匹配账号）" />
            <VButton :loading="testing" @click="handleTestMail">发送测试邮件</VButton>
          </div>
        </div>
        <p class="gn-hint">提示：所有设置需点击右上角「保存设置」后生效。</p>
      </div>
      <VEmpty v-else title="未加载到设置" description="请确认插件已正常启用" />
    </section>

    <!-- 定时发信设置 -->
    <section v-show="tab === 'schedule'" class="gn-panel">
      <div class="gn-schedule">
        <div class="gn-letter-toolbar">
          <div>
            <h3 class="gn-card-title" style="margin-bottom: 4px">定时发信任务</h3>
            <p class="gn-help">每条任务默认带第一封信，可在下面继续加信。一封 = 所有人收到同一封；两封及以上 = 系统自动随机分配。时区为北京时间。</p>
          </div>
          <VButton type="primary" @click="addLetter">+ 新增任务</VButton>
        </div>

        <VLoading v-if="lettersLoading" />
        <VEmpty v-else-if="letters.length === 0" title="暂无定时任务"
          description="点右上角「新增任务」创建第一封定时晚安信" />

        <div v-else class="gn-form-card gn-letter-card" v-for="(letter, idx) in letters" :key="taskUiKey(letter)">
          <button type="button" class="gn-letter-head" :aria-expanded="isTaskExpanded(letter)" @click="toggleTask(letter)">
            <span class="gn-letter-caret" :class="{ open: isTaskExpanded(letter) }">›</span>
            <strong>第 {{ idx + 1 }} 条 · {{ letter.title || "未命名" }}</strong>
            <span class="gn-letter-summary">{{ letter.date && letter.time ? `${letter.date} ${letter.time}` : "待设置时间" }}</span>
            <span v-if="letter.sent" class="gn-letter-badge">已发送</span>
            <span v-else-if="letter.enabled" class="gn-letter-badge active">已启用</span>
            <span v-else class="gn-letter-badge">已停用</span>
          </button>

          <div v-show="isTaskExpanded(letter)" class="gn-letter-body">
            <div class="gn-two-col">
              <div class="gn-field-row">
                <label>任务名称</label>
                <input v-model="letter.title" class="gn-input" placeholder="例如：第一晚 · 告别" />
              </div>
              <div class="gn-field-row">
                <label>启用</label>
                <span class="gn-switch-line">
                  <input :checked="letter.enabled" :disabled="letterSaving.has(letter.name || 'new') || letterToggling.has(letter.name || 'new')" type="checkbox"
                    @change="toggleLetterEnabled(letter, $event)" />
                  <span>{{ letter.enabled ? "已开启" : "已关闭" }}</span>
                </span>
              </div>
            </div>
            <div class="gn-two-col">
              <div class="gn-field-row">
                <label>发送日期</label>
                <input v-model="letter.date" class="gn-input" type="date" />
              </div>
              <div class="gn-field-row">
                <label>发送时间</label>
                <input v-model="letter.time" class="gn-input" type="time" />
              </div>
            </div>
            <div class="gn-field-row">
              <label>HTML 原样发送</label>
              <label class="gn-switch-line">
                <input v-model="letter.html" type="checkbox" />
                <span>{{ letter.html ? "开启（正文完全采用填入的 HTML，不套信封）" : "关闭（套用插件信封外壳）" }}</span>
              </label>
            </div>

            <div class="gn-multi-dist">
              <div class="gn-multi-head">
                <strong>本任务要发的信（共 {{ (letter.letters || []).filter(x => x.enabled).length }} 封）</strong>
                <VButton size="sm" @click="addTaskLetter(letter)">+ 加一封</VButton>
              </div>
              <p class="gn-help">一封 = 所有人收到同一封；两封及以上 = 系统自动随机分配（每人只收一封）。第一封始终生效；可继续加信，每封单独设置标题和上传正文。</p>

              <div v-for="(one, idx) in letter.letters" :key="idx" class="gn-task-letter">
                <div class="gn-task-letter-head">
                  <strong>第 {{ idx + 1 }} 封{{ one.title ? ' · ' + one.title : '' }}</strong>
                  <span v-if="idx === 0" class="gn-first-letter-tag">首封 · 始终生效</span>
                  <VButton v-else size="sm" type="danger" @click="letter.letters.splice(idx, 1)">删除</VButton>
                </div>

                <div class="gn-field-row">
                  <label>信件标题（用户可见，作为邮件主题）</label>
                  <input v-model="one.title" class="gn-input" placeholder="如：第一晚 · 告别" />
                </div>

                <div class="gn-field-row">
                  <label>正文文件（HTML / TXT，可选）</label>
                  <div class="gn-upload-zone" :class="{ busy: uploadBusy.has(letter.name || letter.uiId || 'new') }">
                    <input class="gn-upload-file" type="file" accept=".html,.htm,.txt,text/html,text/plain"
                      @change="onTaskLetterUpload($event, letter, one)" />
                    <span class="gn-upload-btn">{{ one.uploadedFileName ? '重新选择' : '选择文件' }}</span>
                    <span class="gn-upload-name">{{ one.uploadedFileName || '上传后自动解析为该封正文，未选择则手动填写' }}</span>
                  </div>
                </div>

                <div class="gn-field-row">
                  <label>正文（HTML，支持 &#123;&#123;NAME&#125;&#125; 等报名者变量）</label>
                  <div v-if="isBodyRef(one.body)" class="gn-help" style="margin-bottom: 4px">
                    正文较大，正在按需加载完整内容…若长时间未显示，<a style="cursor: pointer; text-decoration: underline" @click.prevent="loadLetterBodies(letter)">点击重新加载</a>（未加载时直接保存也会保留原正文）
                  </div>
                  <textarea v-model.lazy="one.body" class="gn-textarea" rows="6"
                    placeholder="<p>亲爱的 &#123;&#123;NAME&#125;&#125;，晚安。</p>" />
                  <span class="gn-help">署名、城市等由你在 HTML/TXT 正文里自己写，后台不再单独设置。</span>
                </div>
              </div>

              <div class="gn-two-col">
                <div class="gn-field-row">
                  <label>指定报名者收哪一封</label>
                  <div class="gn-assign-row">
                    <GnSelect v-model="assignEmailKey[taskKey(letter)]" :options="emailOptions"
                      placeholder="选择报名者" searchable class="gn-sel-wrap"
                      @keyword-change="onSuggestKeyword('email', $event)" />
                    <GnSelect v-model="assignEmailIdx[taskKey(letter)]" :options="letterOptions(letter)"
                      placeholder="第几封" class="gn-sel-wrap-short" />
                    <VButton size="sm" type="primary" class="gn-add-btn" @click="addEmailAssign(letter)">＋ 添加</VButton>
                  </div>
                  <div class="gn-assign-list">
                    <span v-for="(idx, email) in (letter.assignByEmail || {})" :key="email" class="gn-assign-chip">
                      {{ email }} → {{ letterLabel(letter, Number(idx)) }}
                      <button type="button" @click="removeEmailAssign(letter, email)">×</button>
                    </span>
                    <span v-if="!letter.assignByEmail || Object.keys(letter.assignByEmail).length === 0" class="gn-help">未指定，全部自动分配</span>
                  </div>
                </div>
                <div class="gn-field-row">
                  <label>指定学校收哪一封</label>
                  <div class="gn-assign-row">
                    <GnSelect v-model="assignSchoolKey[taskKey(letter)]" :options="schoolSelectOptions"
                      placeholder="选择学校" searchable class="gn-sel-wrap"
                      @keyword-change="onSuggestKeyword('school', $event)" />
                    <GnSelect v-model="assignSchoolIdx[taskKey(letter)]" :options="letterOptions(letter)"
                      placeholder="第几封" class="gn-sel-wrap-short" />
                    <VButton size="sm" type="primary" class="gn-add-btn" @click="addSchoolAssign(letter)">＋ 添加</VButton>
                  </div>
                  <div class="gn-assign-list">
                    <span v-for="(idx, sch) in (letter.assignBySchool || {})" :key="sch" class="gn-assign-chip">
                      {{ sch }} → {{ letterLabel(letter, Number(idx)) }}
                      <button type="button" @click="removeSchoolAssign(letter, sch)">×</button>
                    </span>
                    <span v-if="!letter.assignBySchool || Object.keys(letter.assignBySchool).length === 0" class="gn-help">未指定，全部自动分配</span>
                  </div>
                </div>
              </div>
              <p class="gn-help">邮箱指定优先于学校；没指定的报名者由系统自动分配。</p>
            </div>

            <div v-if="letter.name" class="gn-send-preview">
              <div class="gn-preview-head">
                <div>
                  <strong>发信方案</strong>
                  <span class="gn-help">预计 {{ letterPreviews[letter.name]?.total ?? '—' }} 人收到；{{ enabledCount(letter) > 1 ? '多人自动分配' : '所有人同一封' }}</span>
                </div>
                <VButton size="sm" :loading="previewLoading.has(letter.name)" @click="loadLetterPreview(letter)">刷新方案</VButton>
              </div>
              <div v-if="letterPreviews[letter.name]" class="gn-preview-list">
                <div v-for="row in letterPreviews[letter.name].assignments" :key="row.email" class="gn-preview-row">
                  <span class="gn-preview-who">{{ row.nickname || row.email }}</span>
                  <span class="gn-preview-school">{{ row.school || '—' }}</span>
                  <strong>第 {{ row.letterIndex + 1 }} 封 · {{ row.letterTitle || '未命名' }}</strong>
                </div>
                <p v-if="letterPreviews[letter.name].assignments.length === 0" class="gn-help">当前没有可接收的报名者。</p>
              </div>
              <p v-else class="gn-help">点「刷新方案」查看每个人会收到哪一封。</p>
              <div v-if="letterPreviews[letter.name]?.warnings?.length" class="gn-preview-warnings">
                <b>发信前提醒</b>
                <span v-for="warning in letterPreviews[letter.name].warnings" :key="warning">{{ warning }}</span>
              </div>
            </div>

            <div v-if="letter.message || letter.nextRunAt || letter.lastRunAt" class="gn-status-box">
              <div v-if="letter.message"><strong>状态：</strong>{{ letter.message }}</div>
              <div v-if="letter.nextRunAt">计划发送：{{ formatDatetime(letter.nextRunAt) }}</div>
              <div v-if="letter.lastRunAt">上次执行：{{ formatDatetime(letter.lastRunAt) }}</div>
            </div>

            <div class="gn-letter-actions">
              <div class="gn-letter-test">
                <input v-model="testEmails[letter.name]" class="gn-input" placeholder="测试收件邮箱" />
                <input v-model="testNames[letter.name]" class="gn-input" placeholder="测试称呼（预览抬头）" />
                <VButton :loading="letterTesting.has(letter.name)" @click="testOneLetter(letter)">测试发送</VButton>
              </div>
              <div class="gn-letter-buttons">
                <VButton v-if="letter.name && !letter.sent" :loading="letterSendingNow.has(letter.name)"
                  :disabled="isLetterDirty(letter)"
                  :title="isLetterDirty(letter) ? '有未保存修改，请先保存任务再发送' : ''"
                  @click="sendOneNow(letter)">立即发送</VButton>
                <VButton type="primary" :loading="letterSaving.has(letter.name || 'new')" @click="saveOneLetter(letter)">{{ letterSaveStage[letter.name || 'new'] || "保存任务" }}</VButton>
                <VButton @click="removeLetter(letter)">删除</VButton>
              </div>
            </div>
          </div>
        </div>
      </div>
    </section>



    <!-- 上传正文试发确认 -->
    <div v-if="uploadCheck" class="gn-modal-mask" @click.self="uploadCheck = null">
      <div class="gn-modal gn-upload-modal">
        <div class="gn-modal-head">
          <h3>{{ uploadCheck.step === 'ask' ? '试发是否收到并显示正常？' : '试发未完成' }}</h3>
          <button type="button" class="gn-modal-x" @click="uploadCheck = null">×</button>
        </div>
        <p class="gn-help">已将「{{ uploadCheck.fileName }}」试发到 admin@nucma.cn 与 support@nucma.cn。系统只确认是否投递给 SMTP，无法替你判断邮箱是否收到、样式是否正常。</p>
        <div class="gn-upload-test">
          <span>admin@nucma.cn：{{ uploadCheck.admin ? '已投递 SMTP' : '投递失败' }}</span>
          <span>support@nucma.cn：{{ uploadCheck.support ? '已投递 SMTP' : '投递失败' }}</span>
        </div>
        <div v-if="uploadCheck.step === 'ask'" class="gn-modal-actions">
          <VButton type="primary" @click="confirmUploadedOk">收到且显示正常</VButton>
          <VButton type="danger" @click="uploadCheck.step = 'failed'">没收到 / 显示不正常</VButton>
        </div>
        <div v-else class="gn-fallback-path">
          <p>请选择解决路径：</p>
          <div class="gn-modal-actions">
            <VButton @click="fallbackUploadedToHalo">1. 落回 Halo 本身发件系统</VButton>
            <VButton type="danger" @click="closeUploadedSend">2. 关闭本次发信并修改内容</VButton>
          </div>
        </div>
      </div>
    </div>

    <!-- 报名记录编辑弹窗 -->

    <div v-if="editingSignup" class="gn-modal-mask" @click.self="closeSignupEditor">

      <div class="gn-modal gn-edit-modal">

        <div class="gn-modal-head">

          <h3>编辑报名信息</h3>

          <button type="button" class="gn-modal-x" @click="closeSignupEditor">×</button>

        </div>

        <p class="gn-help">可直接修正邮箱等填写错误；晚安内容可全选复制，用于编写信件。</p>

        <div class="gn-two-col">

          <div class="gn-field-row">

            <label>称呼</label>

            <input v-model="signupForm.nickname" class="gn-input" />

          </div>

          <div class="gn-field-row">

            <label>邮箱</label>

            <input v-model="signupForm.email" class="gn-input" type="email" />

          </div>

        </div>

        <div class="gn-two-col">

          <div class="gn-field-row">

            <label>学校</label>

            <input v-model="signupForm.school" class="gn-input" />

          </div>

          <div class="gn-field-row">

            <label>校墙</label>

            <GnSelect v-model="signupForm.wall" :options="wallSelectOptions" placeholder="选择校墙" searchable
              @keyword-change="onSuggestKeyword('wall', $event)" />

          </div>

        </div>

        <div class="gn-field-row">

          <label>

            晚安内容

            <button type="button" class="gn-copy-btn" @click="copyWish(signupForm.wish)">复制内容</button>

          </label>

          <textarea v-model="signupForm.wish" class="gn-textarea" rows="9" />

        </div>

        <div class="gn-modal-actions">

          <VButton @click="closeSignupEditor">取消</VButton>

          <VButton type="primary" :loading="signupSaving" @click="saveSignupEditor">保存</VButton>

        </div>

      </div>

    </div>

  </div>

</template>



<style scoped>

/* 报名记录：可点击的单元格与编辑弹窗 */

.gn-cell-link { display: block; width: 100%; max-width: 100%; padding: 0; border: 0; background: none;

  color: inherit; font: inherit; text-align: left; text-overflow: ellipsis; overflow: hidden;

  white-space: nowrap; cursor: pointer; }

.gn-cell-link:hover { color: #6d4f96; text-decoration: underline; }

.gn-wish-link { white-space: nowrap; }

.gn-modal-mask { position: fixed; inset: 0; z-index: 1000; display: flex; align-items: center;

  justify-content: center; padding: 20px; background: rgba(30,22,45,.45); }

.gn-modal { width: 100%; max-width: 620px; max-height: 88vh; overflow: auto; padding: 22px 24px;

  border: 1px solid #e5dcf0; border-radius: 14px; background: #fff; box-shadow: 0 24px 70px rgba(40,25,70,.28); }

.gn-edit-modal h3 { margin: 0; font-size: 16px; color: #4a3a6a; }

.gn-modal-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }

.gn-modal-x { width: 28px; height: 28px; border: 0; border-radius: 50%; background: #f4eefb;

  color: #8f8298; font-size: 18px; line-height: 28px; cursor: pointer; }

.gn-modal-x:hover { background: #e8ddf5; color: #6d4f96; }

.gn-copy-btn { margin-left: 10px; padding: 2px 9px; border: 1px solid #d8cbec; border-radius: 5px;

  background: #faf7fd; color: #6d4f96; font-size: 11px; font-weight: 400; cursor: pointer; }

.gn-copy-btn:hover { background: #f2ebfa; }

.gn-modal-actions { display: flex; justify-content: flex-end; gap: 10px; margin-top: 18px; }

.gn-admin { padding: 8px 26px 32px; max-width: 1232px; box-sizing: border-box; }

.gn-titlebar { margin-bottom: 20px; }

.gn-titlebar h2 { margin: 0; font-size: 23px; font-weight: 650; letter-spacing: .3px; }

.gn-sub { margin: 6px 0 0; color: #9a8fae; font-size: 12px; letter-spacing: .2px; }

.gn-sub i { font-style: normal; margin: 0 7px; color: #d3cbe0; }



.gn-stats { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; margin-bottom: 20px; }

.gn-stat { display: flex; align-items: center; gap: 15px; padding: 18px 20px; border-radius: 12px;

  min-height: 84px; box-sizing: border-box;

  background: linear-gradient(135deg, #faf7fd, #fff); border: 1px solid #efe9f6; }

.gn-stat-icon { flex: none; width: 44px; height: 44px; border-radius: 12px; display: flex;

  align-items: center; justify-content: center; font-size: 22px; color: #fff; }

.gn-stat-people { background: linear-gradient(135deg, #8b6fb5, #6d4f96); }

.gn-stat-sent { background: linear-gradient(135deg, #e08a6a, #c96f52); }

.gn-stat-quota-icon { background: linear-gradient(135deg, #dd6b6b, #c24747); }

.gn-stat-body { min-width: 0; flex: 1; }

.gn-stat-num { font-size: 26px; font-weight: 700; color: #4a3a6a; line-height: 1.1; }

.gn-stat-num--quota { font-size: 21px; }

.gn-quota-slash { margin: 0 3px; color: #c9bed7; font-weight: 400; }

.gn-stat-label { font-size: 12px; color: #9a8fae; margin-top: 4px; }

.gn-progress { margin-top: 9px; height: 6px; background: #efe9f6; border-radius: 6px; overflow: hidden; }

.gn-progress-fill { height: 100%; background: linear-gradient(90deg, #d13e43, #e08a6a); border-radius: 6px; transition: width .3s; }



.gn-tabs { display: flex; gap: 4px; border-bottom: 1px solid #eae5f0; margin-bottom: 18px; }

.gn-tab { appearance: none; border: none; background: transparent; padding: 10px 18px; cursor: pointer;

  font: inherit; font-size: 14px; color: #8a7fa8; border-bottom: 2px solid transparent; }

.gn-tab.active { color: #6d4f96; font-weight: 600; border-bottom-color: #6d4f96; }

.gn-tab-badge { display: inline-block; margin-left: 6px; padding: 1px 7px; border-radius: 10px;

  background: #f0eaf7; color: #6d4f96; font-size: 12px; }



.gn-panel { background: #fff; border-radius: 12px; padding: 20px 22px; border: 1px solid #efe9f6; }

.gn-overview-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; }
.gn-overview-card { display: flex; flex-direction: column; gap: 6px; padding: 18px 20px;
  border: 1px solid #e5dcf0; border-radius: 12px; background: #faf7fd; }
.gn-overview-card span { font-size: 12px; color: #8f8298; }
.gn-overview-card strong { font-size: 24px; color: #4a3a6a; }
.gn-overview-card small { font-size: 11px; color: #9a8fae; }

.gn-toolbar { display: flex; gap: 10px; align-items: center; margin-bottom: 16px; flex-wrap: wrap; }

.gn-spacer { flex: 1; }

.gn-search-wrap { position: relative; }

.gn-search-icon { position: absolute; left: 11px; top: 50%; transform: translateY(-50%); color: #b6aec6; font-size: 16px; }

.gn-search { padding-left: 30px; }

.gn-search, .gn-select, .gn-input, .gn-textarea {

  font: inherit; font-size: 14px; padding: 8px 12px; border: 1px solid #ddd6e8;

  border-radius: 8px; background: #fff; color: #3b3450; outline: none; transition: border-color .15s;

}

.gn-search:focus, .gn-input:focus, .gn-textarea:focus, .gn-select:focus { border-color: #a98fc7; }

.gn-search { min-width: 250px; }

.gn-input { min-width: 240px; }

.gn-textarea { width: 100%; max-width: 760px; resize: vertical; line-height: 1.7; }

.gn-hint { color: #047857; font-size: 13px; margin: 0 0 12px; }

.gn-table-wrap { overflow-x: auto; }

.gn-table { width: 100%; border-collapse: collapse; font-size: 13px; }

.gn-table th, .gn-table td { padding: 11px 12px; text-align: left; border-bottom: 1px solid #f1edf6; vertical-align: top; }

.gn-table th { color: #9a8fae; font-weight: 600; white-space: nowrap; }

.gn-table tbody tr:hover { background: #fbf9fd; }

.gn-nick { font-weight: 600; white-space: nowrap; color: #4a3a6a; }

.gn-email { color: #6d4f96; word-break: break-all; }

.gn-school { font-weight: 500; }

.gn-wall { color: #a193b8; font-size: 12px; margin-top: 2px; }

.gn-wish { max-width: 260px; color: #6b6478; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.gn-time { color: #9a8fae; white-space: nowrap; }

.gn-pager { margin-top: 16px; display: flex; justify-content: flex-end; }



/* 设置面板 */

.gn-subtabs { display: flex; gap: 6px; align-items: center; border-bottom: 1px solid #eae5f0;

  padding-bottom: 12px; margin-bottom: 18px; flex-wrap: wrap; }

.gn-subtab { appearance: none; border: none; background: #f5f1fa; padding: 7px 14px; border-radius: 8px;

  cursor: pointer; font: inherit; font-size: 13px; color: #7a6e94; }

.gn-subtab.active { background: #6d4f96; color: #fff; }

.gn-schedule { max-width: 900px; }

.gn-letter-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 16px; margin-bottom: 18px; }

.gn-letter-toolbar .gn-card-title { margin-bottom: 4px; }

.gn-letter-card { padding: 16px 20px; }

.gn-letter-head { display: flex; align-items: center; gap: 8px; width: 100%; padding: 0; border: none;

  background: none; font: inherit; font-size: 15px; text-align: left; color: #4a3a6a; cursor: pointer; }

.gn-letter-head:hover strong { color: #6d4f96; }

.gn-letter-caret { flex: none; font-size: 20px; line-height: 1; color: #6d4f96; transition: transform .15s; }

.gn-letter-caret.open { transform: rotate(90deg); }

.gn-letter-summary { flex: 1; font-size: 12px; font-weight: 400; color: #9a8fae; }

.gn-letter-body { padding-top: 16px; }

.gn-letter-badge { padding: 2px 9px; border-radius: 999px; background: #f0ecf5; color: #8b7fa0; font-size: 12px; }

.gn-letter-badge.active { background: #e7f7ef; color: #12805d; }

.gn-letter-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-top: 18px; flex-wrap: wrap; }

.gn-letter-test, .gn-letter-buttons { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.gn-letter-test .gn-input { min-width: 220px; }

.gn-settings { max-width: 1000px; }

.gn-form-card { padding: 20px 22px; margin-bottom: 16px; border: 1px solid #efe9f6; border-radius: 12px;

  background: linear-gradient(180deg, #fdfbff, #fff); }

.gn-card-title { margin: 0 0 16px; font-size: 15px; color: #4a3a6a; font-weight: 600; }

.gn-card-title.gn-mt { margin-top: 26px; }

.gn-field-row { display: flex; flex-direction: column; gap: 7px; margin-bottom: 16px; }

.gn-field-row > label:first-child { font-weight: 600; font-size: 13px; color: #6b5a80; }

.gn-unit { font-weight: 400; color: #b6aec6; }

.gn-switch-line { display: flex !important; align-items: center; gap: 7px; font-weight: 400 !important;

  font-size: 13px !important; color: #9a8fae !important; cursor: pointer; }

.gn-switch-line input { width: 16px; height: 16px; accent-color: #6d4f96; margin: 0; }

.gn-switch-line span.on { color: #4a3a6a; font-weight: 600; }

.gn-field-row input[type="checkbox"] { width: 16px; height: 16px; }

.gn-help { color: #9a8fae; font-size: 12px; line-height: 1.6; }
.gn-upload-zone { position: relative; display: inline-flex; align-items: center; gap: 10px;
  max-width: 100%; padding: 7px 10px; border: 1px dashed #cbb9e0; border-radius: 10px;
  background: #faf7fd; color: #4a3a6a; }
.gn-upload-zone:hover { border-color: #9e83c4; background: #f6f0fc; }
.gn-upload-zone.busy { opacity: .7; cursor: wait; }
.gn-upload-file { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer; z-index: 2; }
.gn-upload-btn { flex: none; padding: 6px 12px; border-radius: 8px; background: #6d4f96; color: #fff; font-size: 12px; font-weight: 600; }
.gn-upload-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12px; }
.gn-upload-status { flex: none; font-size: 11px; color: #9a8fae; }
.gn-upload-test { display: flex; flex-direction: column; gap: 6px; margin: 14px 0;
  padding: 12px 14px; border-radius: 10px; background: #faf7fd; color: #4a3a6a; font-size: 13px; }
.gn-fallback-path { margin-top: 14px; padding-top: 12px; border-top: 1px solid #efe9f6; }
.gn-fallback-path p { margin: 0; color: #6d4f96; font-size: 13px; font-weight: 600; }



/* 开关卡片：两个开关并排，各自说明 */

.gn-switch-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-bottom: 18px; }

.gn-switch-cell { display: flex; align-items: center; justify-content: space-between; gap: 12px;

  padding: 13px 15px; border: 1px solid #ebe4f3; border-radius: 10px; background: #fcfaff; }

.gn-switch-meta { display: flex; flex-direction: column; gap: 3px; }

.gn-switch-meta b { font-size: 13px; color: #4a3a6a; font-weight: 600; }

.gn-switch-meta span { font-size: 11px; color: #a79bb9; }

.gn-quota-row { margin-top: 2px; }

.gn-input--sm { max-width: 320px; }

/* 名额模式切换 */

.gn-mode-switch { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }

.gn-mode-btn { display: flex; flex-direction: column; gap: 4px; align-items: flex-start; text-align: left;

  padding: 13px 15px; border: 1px solid #e7dff0; border-radius: 10px; background: #fff;

  cursor: pointer; transition: border-color .15s, background .15s; }

.gn-mode-btn b { font-size: 13px; color: #4a3a6a; }

.gn-mode-btn span { font-size: 11px; color: #a79bb9; }

.gn-mode-btn:hover { border-color: #b9a5d1; }

.gn-mode-btn.active { border-color: #6d4f96; background: #f5f0fb; box-shadow: inset 0 0 0 1px #6d4f96; }

.gn-mode-btn.active b { color: #6d4f96; }

/* 白名单标题旁：已报名人数 + 名额总数 */

.gn-quota-total { display: inline-block; vertical-align: middle; margin-left: 8px;

  font-size: 12px; font-weight: 500; color: #6d4f96;

  background: #f0eaf7; padding: 3px 11px; border-radius: 12px; }

.gn-quota-total--ghost { color: #8a7fa8; background: #f7f3fb; }

.gn-warn { color: #c24747; }
.gn-alert--error { margin: 10px 0; padding: 10px 12px; border: 1px solid #f3c6c6;
  border-radius: 8px; background: #fff5f5; color: #b42318; font-size: 13px; }



/* 内容交换：与设置页共用同一套卡片语言 */

.gn-swap-help { margin: 0; flex: 1 1 320px; min-width: 0; }

.gn-swap-bar { display: flex; align-items: center; gap: 12px; margin: 0 0 14px; flex-wrap: wrap; }

.gn-swap-stat { font-size: 12px; color: #6d4f96; background: #f0eaf7; padding: 4px 11px; border-radius: 12px; }

.gn-swap-stat b { font-size: 14px; margin: 0 2px; }

.gn-swap-note { font-size: 12px; color: #a79bb9; }

.gn-swap-list { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; }

.gn-swap-card { display: flex; flex-direction: column; padding: 15px 16px; border: 1px solid #e7ddf2;

  border-radius: 11px; background: linear-gradient(160deg, #fcfaff, #fff);

  box-shadow: 0 1px 3px rgba(80, 50, 120, .04); }

.gn-swap-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; margin-bottom: 10px; }

.gn-swap-who { display: flex; flex-direction: column; gap: 3px; min-width: 0; }

.gn-swap-to { font-size: 13px; font-weight: 600; color: #4a3a6a; }

.gn-swap-meta { font-size: 11px; color: #a79bb9; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.gn-swap-input { width: 100%; box-sizing: border-box; font: inherit; font-size: 13px; line-height: 1.75;

  color: #3b3450; padding: 10px 11px; border: 1px solid #ddd6e8; border-radius: 9px; background: #fff;

  outline: none; resize: vertical; transition: border-color .15s; }

.gn-swap-input:focus { border-color: #a98fc7; box-shadow: 0 0 0 3px rgba(169,143,199,.14); }

.gn-swap-foot { display: flex; align-items: center; gap: 10px; margin-top: 10px; }

.gn-swap-state { font-size: 11px; color: #a79bb9; }

.gn-swap-state.dirty { color: #c24747; }

@media (max-width: 900px) { .gn-swap-list { grid-template-columns: 1fr; } }



/* 发信邮箱「负责的学校」下拉多选 */

.gn-school-dd { position: relative; max-width: 520px; }

.gn-dd-trigger { display: flex; align-items: center; justify-content: space-between; gap: 10px;

  width: 100%; height: 38px; padding: 0 12px; font: inherit; font-size: 13px; text-align: left;

  border: 1px solid #ddd6e8; border-radius: 8px; background: #fff; color: #3b3450; cursor: pointer; }

.gn-dd-trigger:hover { border-color: #b9a5d1; }

.gn-dd-trigger.open { border-color: #a98fc7; box-shadow: 0 0 0 3px rgba(169,143,199,.14); }

.gn-dd-text { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.gn-dd-text.muted { color: #a79bb9; }

.gn-dd-arrow { flex: none; color: #a79bb9; font-size: 12px; transition: transform .15s; }

.gn-dd-trigger.open .gn-dd-arrow { transform: rotate(180deg); }

.gn-dd-panel { position: absolute; z-index: 30; left: 0; right: 0; top: calc(100% + 6px);

  background: #fff; border: 1px solid #e5ddef; border-radius: 10px; padding: 10px;

  box-shadow: 0 16px 44px rgba(74,58,106,.16); }

.gn-dd-panel--up { top: auto; bottom: calc(100% + 6px); }

.gn-dd-search { width: 100%; min-width: 0; margin-bottom: 8px; }

.gn-dd-chosen { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 8px; }

.gn-dd-tag { display: inline-flex; align-items: center; gap: 4px; padding: 3px 8px; border-radius: 12px;

  background: #f0eaf7; color: #6d4f96; font-size: 12px; }

.gn-dd-tag-x { border: none; background: none; padding: 0; color: #8a7fa8; cursor: pointer; font-size: 13px; line-height: 1; }

.gn-dd-tag-x:hover { color: #d13e43; }

.gn-dd-list { max-height: 240px; overflow-y: auto; }

.gn-dd-item { display: flex; align-items: center; gap: 8px; padding: 7px 8px; border-radius: 7px; cursor: pointer; }

.gn-dd-item:hover { background: #faf7fd; }

.gn-dd-item.sel { background: #f5f0fb; }

.gn-dd-item input { width: 14px; height: 14px; margin: 0; flex: none; accent-color: #6d4f96; }

.gn-dd-label { font-size: 13px; color: #4a3a6a; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.gn-dd-sub { font-size: 11px; color: #a79bb9; margin-left: auto; white-space: nowrap;

  overflow: hidden; text-overflow: ellipsis; max-width: 45%; }

.gn-school-quota.is-off { opacity: .45; }

.gn-school-progress .gn-progress.is-off { opacity: .3; }

.gn-console-link { display: inline-flex; align-items: center; height: 38px; font-size: 13px; color: #6d4f96; font-weight: 600; }

.gn-console-link:hover { text-decoration: underline; }

.gn-console-url { font-size: 11px; color: #8a7fa8; word-break: break-all; }

.gn-status-box { margin-top: 20px; padding: 14px 16px; background: #f7f3fb; border-radius: 8px;

  font-size: 13px; line-height: 2; color: #5b5270; }

.gn-test-row { display: flex; gap: 10px; margin-top: 14px; flex-wrap: wrap; }

.gn-two-col, .gn-three-col { display: grid; gap: 16px; }

.gn-two-col { grid-template-columns: 1fr 1fr; }

.gn-three-col { grid-template-columns: 1.4fr 0.6fr 1fr; }

.gn-mt { margin-top: 18px; }

.gn-wall-toolbar { display: flex; align-items: center; justify-content: space-between;

  gap: 12px; margin-bottom: 12px; }

.gn-search-member { width: 340px; max-width: 70%; margin-bottom: 0; }

.gn-wall-count { font-size: 12px; color: #9a8fae; white-space: nowrap; }

.gn-wall-count b { color: #6d4f96; font-size: 15px; margin: 0 2px; }

.gn-wall-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(212px, 1fr)); gap: 8px;

  margin-bottom: 4px; max-height: 264px; overflow-y: auto; padding-right: 2px; }

.gn-wall-grid--sm { max-height: 180px; grid-template-columns: repeat(auto-fill, minmax(190px, 1fr)); }

.gn-wall-chip { display: flex; align-items: center; gap: 7px; padding: 8px 10px;

  border-radius: 9px; border: 1px solid #e5ddef; background: #fff; cursor: pointer;

  min-width: 0; box-sizing: border-box; transition: border-color .15s, background .15s; }

.gn-wall-chip:hover { border-color: #b9a5d1; background: #fdfbff; }

.gn-wall-chip.sel { border-color: #6d4f96; background: #f5f0fb; }

.gn-wall-chip input { width: 14px; height: 14px; margin: 0; flex: none; accent-color: #6d4f96; }

.gn-wall-chip span { font-size: 12px; font-weight: 500; color: #4a3a6a;

  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; flex: 0 1 auto; }

.gn-wall-chip small { font-size: 11px; color: #a79bb9; text-align: right;

  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; flex: 1 1 auto; min-width: 0; }



/* 已选学校卡片：名额 + 报名进度 */

.gn-school-list { display: grid; grid-template-columns: repeat(auto-fill, minmax(280px, 1fr));

  gap: 12px; margin-bottom: 18px; }

.gn-school-card { padding: 14px 15px; border: 1px solid #e7ddf2; border-radius: 11px;

  background: linear-gradient(160deg, #fcfaff, #fff); box-shadow: 0 1px 3px rgba(80, 50, 120, .04); }

.gn-school-card-top { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }

.gn-school-info { display: flex; flex-direction: column; gap: 2px; min-width: 0; }

.gn-school-name { font-size: 14px; font-weight: 600; color: #4a3a6a;

  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.gn-school-full { font-size: 11px; color: #a79bb9;

  white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.gn-school-remove { flex: none; width: 22px; height: 22px; line-height: 20px; text-align: center;

  border: none; border-radius: 6px; background: #f5f0fa; color: #9a8fae;

  font-size: 16px; cursor: pointer; transition: background .15s, color .15s; }

.gn-school-remove:hover { background: #fbe9e9; color: #c24747; }

.gn-school-quota { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin: 12px 0 10px; }

.gn-school-quota label { font-size: 12px; color: #6b5a80; font-weight: 600; white-space: nowrap; }

.gn-quota-input { width: 110px; padding: 6px 10px; text-align: right; }

.gn-school-progress { display: flex; align-items: center; gap: 10px; }

.gn-school-progress .gn-progress { flex: 1; margin-top: 0; }

.gn-school-count { flex: none; font-size: 11px; color: #8a7fa8; white-space: nowrap; }

.gn-school-count b { color: #6d4f96; font-size: 13px; }

.gn-school-empty { grid-column: 1 / -1; padding: 14px; border: 1px dashed #e0d6ec;

  border-radius: 10px; margin: 0; }



/* 添加学校选择器 */

.gn-add-school { padding: 14px 15px; border: 1px dashed #ddd2ec; border-radius: 11px; background: #fcfbfe; }

.gn-add-label { display: block; font-size: 13px; font-weight: 600; color: #6b5a80; margin-bottom: 10px; }

.gn-add-controls { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }

.gn-search-member { width: 240px; max-width: 100%; }

.gn-school-select { flex: 1; min-width: 220px; }

/* 添加学校：与发信邮箱同款下拉，替换原生 select 的系统弹层 */

.gn-add-dd { flex: 1; min-width: 260px; max-width: none; }

.gn-dd-item--btn { width: 100%; border: none; background: none; font: inherit; text-align: left; cursor: pointer; }

.gn-dd-item--btn.sel { background: #f5f0fb; }

.gn-text-section { margin: 12px 0; border: 1px solid #e9e2f2; border-radius: 12px;
  background: #fcfaff; overflow: hidden; }
.gn-text-section-head { display: flex; align-items: center; justify-content: space-between;
  padding: 12px 14px; cursor: pointer; list-style: none; color: #4a3a6a;
  font-size: 13.5px; font-weight: 600; }
.gn-text-section-head::-webkit-details-marker { display: none; }
.gn-text-section-head::before { content: "›"; margin-right: 8px; color: #9a8fae; transition: transform .18s; }
.gn-text-section[open] .gn-text-section-head::before { transform: rotate(90deg); }
.gn-text-section-head span { flex: 1; }
.gn-text-section-head small { font-size: 11px; font-weight: 400; color: #a193b8; }
.gn-text-section[open] .gn-text-section-head { border-bottom: 1px solid #f1edf6; }
.gn-text-section-body { padding: 4px 14px 12px; }
.gn-text-row { display: grid; grid-template-columns: 170px 1fr 62px; gap: 12px; padding: 10px 0;
  border-bottom: 1px solid #f4f0f8; align-items: start; }
.gn-text-row:last-child { border-bottom: 0; }
.gn-text-row--wide .gn-text-input { line-height: 1.7; font-size: 12.5px; }
.gn-text-label { padding-top: 9px; }
.gn-text-label span { font-size: 13px; font-weight: 600; color: #6b5a80; }
.gn-link { align-self: flex-start; margin-top: 10px; padding: 0; border: none; background: none;
  color: #6d4f96; font-size: 11px; cursor: pointer; white-space: nowrap; }

.gn-text-input { min-height: 34px; line-height: 1.7; font-size: 12.5px; overflow-y: hidden; }

.gn-text-label { display: flex; flex-direction: column; gap: 3px; }

.gn-text-label span { font-size: 13px; font-weight: 600; color: #6b5a80; }

.gn-text-label code { font-size: 11px; color: #a193b8; }

.gn-link { align-self: flex-start; padding: 0; border: none; background: none; color: #6d4f96;

  font-size: 11px; cursor: pointer; }

.gn-text-input { width: 100%; font: inherit; font-size: 13px; padding: 8px 10px; border: 1px solid #ddd6e8;

  border-radius: 8px; outline: none; resize: vertical; color: #3b3450; }

.gn-text-input:focus { border-color: #a98fc7; }

.gn-school-stats { display: flex; flex-direction: column; gap: 10px; margin: 12px 0 4px; }
.gn-school-stat { box-sizing: border-box; width: 100%; border: 1px solid #e5dcf0;
  border-radius: 10px; background: #faf7fd; }
.gn-school-stat-summary { display: flex; align-items: center; gap: 12px; padding: 10px 14px;
  cursor: pointer; list-style: none; }
.gn-school-stat-summary::-webkit-details-marker { display: none; }
.gn-school-stat-name { display: flex; flex: 1 1 auto; align-items: center; gap: 8px; min-width: 0; }
.gn-school-stat-avatar { width: 28px; height: 28px; flex: none; display: flex; align-items: center;
  justify-content: center; border-radius: 8px; font-size: 12px; font-weight: 700; color: #6d4f96;
  background: #eee6f7; border: 1px solid #ddd0ee; }
.gn-school-stat-avatar-img { object-fit: cover; border-radius: 50%; }
.gn-school-stat-name strong { max-width: 180px; font-size: 13px; color: #4a3a6a;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-school-stat-metrics { display: flex; gap: 18px; flex: none; }
.gn-school-stat-metrics div { min-width: 48px; display: flex; flex-direction: column;
  align-items: flex-end; gap: 2px; }
.gn-school-stat-metrics span { font-size: 10.5px; color: #9a8fae; white-space: nowrap; }
.gn-school-stat-metrics b { font-size: 16px; line-height: 1; color: #4a3a6a;
  font-variant-numeric: tabular-nums; }
.gn-school-stat-caret { flex: none; font-size: 20px; line-height: 1; color: #9a8fae;
  transition: transform .15s; }
.gn-school-stat[open] .gn-school-stat-caret { transform: rotate(90deg); }
.gn-school-stat-members { padding: 0 14px 14px; border-top: 1px solid #efe9f6; }
.gn-school-stat-members .gn-table { margin-top: 10px; }
.gn-account { padding: 16px; margin-bottom: 14px; border: 1px solid #e5dcf0; border-radius: 10px;

  background: #faf7fd; }

.gn-account-head { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; color: #4a3a6a; }

/* 邮箱容量自动清理 */
.gn-mailbox-head { flex-wrap: wrap; }
.gn-mailbox-title { flex: 0 0 auto; white-space: nowrap; }
.gn-mailbox-tips { margin: 0 0 12px; padding-left: 18px; color: #6b6478; font-size: 12.5px; line-height: 1.85; }
.gn-mailbox-detail { margin-top: 14px; border-top: 1px dashed #e3dcef; padding-top: 12px; }
.gn-mailbox-detail-head { display: flex; flex-wrap: wrap; gap: 6px; align-items: baseline; font-size: 13.5px; color: #3c3350; }
.gn-mailbox-switch { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.gn-msg-pill { border: 1px solid #ddd3ec; background: #fff; color: #5c4c7a; border-radius: 999px; padding: 4px 11px; font-size: 12px; cursor: pointer; }
.gn-msg-pill.active { background: #6d4f96; color: #fff; border-color: #6d4f96; }
.gn-msg-toolbar { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin: 10px 0; }
.gn-msg-ctrl { display: inline-flex; align-items: center; gap: 5px; font-size: 12.5px; color: #5d556b; white-space: nowrap; flex: 0 0 auto; }
.gn-input-sm { width: auto; min-width: 118px; max-width: 140px; padding: 5px 8px; font-size: 12.5px; }
.gn-msg-summary { background: #f8f5fc; border-radius: 8px; padding: 9px 11px; font-size: 12.5px; margin: 8px 0; display: flex; flex-direction: column; gap: 4px; }
.gn-msg-summary-line { display: flex; flex-wrap: wrap; gap: 6px 22px; font-size: 13px; color: #3d3256; }
.gn-msg-err { color: #b02a2a; font-size: 12.5px; }
.gn-msg-banner { padding: 8px 11px; border-radius: 6px; font-size: 12.5px; margin: 8px 0; background: #fdf0ee; color: #b02a2a; border: 1px solid #f6d5d0; }
.gn-msg-banner.ok { background: #effaf1; color: #23733a; border-color: #cdeed5; }
.gn-msg-banner-logs { margin: 5px 0 0; padding-left: 18px; font-size: 12px; line-height: 1.7; }
.gn-msg-selectbar { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; padding: 4px 2px; font-size: 12.5px; }
.gn-msg-checkall { display: inline-flex; align-items: center; gap: 6px; cursor: pointer; color: #4a3f5e; }
.gn-msg-empty { padding: 14px 4px; }
.gn-msg-list { max-height: 460px; overflow-y: auto; border: 1px solid #ece6f4; border-radius: 8px; display: flex; flex-direction: column; background: #fff; }
.gn-msg-item { display: flex; gap: 10px; padding: 9px 12px; border-bottom: 1px solid #f3eff8; cursor: pointer; align-items: flex-start; }
.gn-msg-item:last-child { border-bottom: none; }
.gn-msg-item:hover { background: #faf7fd; }
.gn-msg-item.checked { background: #f3ecfb; }
.gn-msg-item input[type="checkbox"] { margin-top: 3px; flex: 0 0 auto; width: 15px; height: 15px; }
.gn-msg-body { flex: 1; min-width: 0; }
.gn-msg-top { display: flex; flex-wrap: wrap; gap: 6px 12px; align-items: center; font-size: 12px; }
.gn-msg-folder { background: #fdf1ec; color: #b5532a; border-radius: 4px; padding: 1px 6px; font-size: 11.5px; }
.gn-msg-folder.sent { background: #eef3ff; color: #3c5bb5; }
.gn-msg-size { font-weight: 600; color: #4a3a6a; }
.gn-msg-date { color: #8a8494; }
.gn-msg-subject { font-size: 13px; font-weight: 600; color: #2e2a36; margin: 3px 0 2px; word-break: break-word; }
.gn-msg-addr { font-size: 12px; color: #7c7688; word-break: break-word; }
@media (max-width: 640px) {
  .gn-input-sm { min-width: 96px; }
  .gn-msg-toolbar .gn-spacer { display: none; }
}
.gn-mailbox-tips b { color: #4a3a6a; font-weight: 600; }
.gn-mailbox-list { display: flex; flex-direction: column; gap: 10px; margin-top: 8px; }
.gn-mailbox-item { padding: 12px 14px; border: 1px solid #ece4f5; border-radius: 10px; background: #fff; }
.gn-mailbox-line { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 13px; color: #4a3a6a; }
.gn-mailbox-id { display: flex; flex-direction: column; gap: 2px; min-width: 110px; }
.gn-mailbox-id small { color: #9a8fae; font-size: 12px; font-weight: 400; }
.gn-mailbox-usage { display: flex; flex-direction: column; gap: 4px; min-width: 175px; }
.gn-mailbox-mb { font-weight: 600; color: #2f7d4a; font-size: 13px; }
.gn-mailbox-mb em { font-style: normal; font-weight: 400; color: #8f8298; font-size: 12px; }
.gn-mailbox-mb.over { color: #c0392b; }
.gn-mailbox-mb.warn { color: #b9770e; }
.gn-mailbox-mb.err { color: #c0392b; }
.gn-mailbox-mb.muted { color: #9a8fae; font-weight: 400; }
.gn-mailbox-bar { height: 5px; border-radius: 999px; background: #efe9f6; overflow: hidden; }
.gn-mailbox-bar i { display: block; height: 100%; border-radius: 999px; background: #4caf7d; transition: width .25s; }
.gn-mailbox-bar i.warn { background: #e6a23c; }
.gn-mailbox-bar i.over { background: #d13e43; }
.gn-mailbox-badge { padding: 2px 8px; border-radius: 999px; background: #eaf3ff; color: #2b6cb0; font-size: 12px; }
.gn-mailbox-del { margin-left: auto; }
.gn-mailbox-meta { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 6px; }
.gn-mailbox-tag { padding: 1px 8px; border-radius: 999px; background: #f3ecfb; color: #6d4f96; font-size: 12px; }
.gn-mailbox-time { color: #9a8fae; font-size: 12px; }
.gn-mailbox-msg { margin: 6px 0 0; }
.gn-mailbox-msg.err { color: #c0392b; }
.gn-mailbox-logs { margin: 6px 0 0; padding-left: 18px; color: #6b6478; font-size: 12px; line-height: 1.7; }
@media (max-width: 640px) {
  .gn-mailbox-usage { flex: 1 1 100%; order: 3; min-width: 0; }
  .gn-mailbox-del { order: 2; }
}



/* 交换信件池与分发配置 */

.gn-stat-cards { display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; margin: 14px 0; }

.gn-stat-card { display: flex; flex-direction: column; gap: 6px; padding: 16px; border: 1px solid #e5dcf0;

  border-radius: 10px; background: #faf7fd; }

.gn-stat-card span { font-size: 12px; color: #8f8298; }

.gn-stat-card strong { font-size: 24px; color: #4a3a6a; }

.gn-assign-row { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; flex-wrap: wrap; }

.gn-select-ex { min-width: 0; flex: 1 1 60%; height: 34px; padding: 0 10px; border: 1px solid #d8cbec;

  border-radius: 7px; background: #fff; color: #4a3a6a; font-size: 12px; outline: none;

  appearance: none; -webkit-appearance: none;

  background-image: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='12' height='12' viewBox='0 0 12 12'%3E%3Cpath d='M2 4.5 L6 8.5 L10 4.5' stroke='%236d4f96' stroke-width='1.6' fill='none' stroke-linecap='round'/%3E%3C/svg%3E");

  background-repeat: no-repeat; background-position: right 10px center; padding-right: 28px;

  transition: border-color .15s, box-shadow .15s; }

.gn-select-ex:hover { border-color: #b9a5d1; }

.gn-select-ex:focus { border-color: #6d4f96; box-shadow: 0 0 0 3px rgba(109,79,150,.12); }

.gn-select-ex--short { flex: 0 0 116px; }

.gn-assign-row .gn-add-btn { flex: 0 0 auto; }

.gn-assign-row .gn-sel-wrap { flex: 1 1 55%; min-width: 120px; }

.gn-assign-row .gn-sel-wrap-short { flex: 0 0 116px; min-width: 116px; }

.gn-assign-list { display: flex; flex-wrap: wrap; gap: 6px; }

.gn-assign-chip { display: inline-flex; align-items: center; gap: 6px; padding: 3px 8px;

  border: 1px solid #d8cbec; border-radius: 12px; background: #f5f0fb;

  font-size: 11px; color: #5a4a72; }

.gn-assign-chip button { border: none; background: none; color: #a88fb5; cursor: pointer; font-size: 14px; line-height: 1; }



.gn-mode-row { display: flex; gap: 8px; margin-bottom: 6px; }

.gn-mode-btn { padding: 6px 14px; border: 1px solid #d8cbec; border-radius: 6px; background: #fff;

  color: #6b5b83; cursor: pointer; font-size: 12px; }

.gn-mode-btn.active { border-color: #6d4f96; background: #f2ebfa; color: #6d4f96; font-weight: 600; }

.gn-send-preview { margin-top: 14px; padding: 14px; border: 1px solid #e5dcf0; border-radius: 10px; background: #fdfbff; }
.gn-preview-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px; }
.gn-preview-head > div { display: flex; flex-direction: column; gap: 4px; }
.gn-preview-list { display: flex; flex-direction: column; gap: 6px; max-height: 220px; overflow: auto; }
.gn-preview-row { display: grid; grid-template-columns: 1fr 1fr auto; gap: 10px; align-items: center;
  padding: 8px 10px; border-radius: 8px; background: #f7f3fb; font-size: 12px; }
.gn-preview-who { color: #4a3a6a; font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-preview-school { color: #8f8298; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-preview-row strong { color: #6d4f96; white-space: nowrap; }
.gn-preview-warnings { display: flex; flex-direction: column; gap: 4px; margin-top: 10px;
  padding: 10px 12px; border-radius: 8px; background: #fff7e6; color: #8a5a00; font-size: 12px; }
.gn-preview-warnings b { font-size: 12px; }
.gn-multi-dist { padding: 14px; border: 1px dashed #d8cbec; border-radius: 10px; background: #fcfaff; }

.gn-multi-head { display: flex; align-items: center; gap: 12px; margin-bottom: 8px; color: #4a3a6a; font-size: 13px; }

.gn-task-letter { padding: 12px 14px; margin: 10px 0; border: 1px solid #e5dcf0; border-radius: 10px; background: #fff; }

.gn-task-letter-head { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; color: #4a3a6a; font-size: 13px; }
.gn-first-letter-tag { margin-left: auto; padding: 2px 9px; border-radius: 999px; background: #f0eaf7; color: #6d4f96; font-size: 11px; }

.gn-row-actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
/* 操作列很窄：文字按钮会被挤成竖排，改用图标按钮（title 提示用途） */
.gn-row-actions--icon { gap: 4px; flex-wrap: nowrap; }
.gn-icon-btn { display: inline-flex; align-items: center; justify-content: center;
  width: 32px; height: 32px; padding: 0; border: 1px solid #e6e0ee; border-radius: 8px;
  background: #fff; color: #6e5f8c; cursor: pointer; flex: none; }
.gn-icon-btn svg { width: 16px; height: 16px; }
.gn-icon-btn:hover { background: #f7f4fb; border-color: #cfc0e0; }
.gn-icon-btn--danger { color: #c23b3b; }
.gn-icon-btn--danger:hover { background: #fdf1f1; border-color: #e8b8b8; }
.gn-icon-btn:focus-visible { outline: 2px solid #6e5f8c; outline-offset: 2px; }

/* 单独发邮件弹窗 */
.gn-mail-mask { position: fixed; inset: 0; z-index: 200; display: flex; align-items: center;
  justify-content: center; padding: 24px; background: rgba(12, 9, 28, .52); }
.gn-mail-dialog { width: min(560px, 100%); max-height: 90vh; overflow-y: auto; padding: 24px;
  border-radius: 14px; background: #fff; box-shadow: 0 24px 64px rgba(0,0,0,.28); }
.gn-mail-head { display: flex; align-items: center; justify-content: space-between;
  font-size: 16px; color: #1a1230; }
.gn-mail-x { border: 0; background: transparent; font-size: 22px; line-height: 1;
  color: #8e7fa0; cursor: pointer; }
.gn-mail-to { margin-top: 8px; padding: 8px 12px; border-radius: 8px;
  background: #f7f4fb; font-size: 12px; color: #6e5f8c; word-break: break-all; }
.gn-mail-label { display: block; margin-top: 16px; font-size: 12px; color: #8e7fa0; }
.gn-mail-input, .gn-mail-textarea { display: block; width: 100%; margin-top: 8px; padding: 10px 12px;
  border: 1px solid #e6e0ee; border-radius: 8px; font: inherit; font-size: 13px; color: #1a1230;
  box-sizing: border-box; }
.gn-mail-textarea { resize: vertical; line-height: 1.6; }
.gn-mail-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 24px; }

code { padding: 1px 5px; border-radius: 4px; background: #f2ebfa; color: #6d4f96; font-size: 11px; }



/* 窄屏自适应：后台侧栏宽度有限，两/三列栅格与固定最小宽会撑破容器。

   宽屏（>900px）保持原布局不变，只在窄下来时收敛为单列 + 弹性宽。 */

@media (max-width: 900px) {

  .gn-two-col, .gn-three-col { grid-template-columns: 1fr; }

  .gn-search, .gn-input { min-width: 0; width: 100%; }

  .gn-text-row, .gn-text-row--wide { grid-template-columns: 1fr; gap: 6px; }

  .gn-letter-head { flex-wrap: wrap; }

  .gn-letter-summary { order: 3; flex-basis: 100%; padding-left: 28px; }

}

/* 发信失败补发卡片 */
.gn-resend-card { background: #fffdfb; border-color: #eadff3; scroll-margin-top: 20px; }
.gn-resend-head { align-items: center; margin-bottom: 12px; }
.gn-resend-title-wrap .gn-help { margin: 0; }
.gn-resend-badge { display: inline-flex; align-items: center; padding: 4px 10px; border-radius: 999px;
  background: #fdecec; color: #b42318; font-size: 12px; font-weight: 600; white-space: nowrap; }
.gn-resend-source-row { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; margin-bottom: 12px; }
.gn-resend-label { font-size: 13px; color: #5c4f70; font-weight: 600; white-space: nowrap; }
.gn-resend-letter-select { min-width: 240px; max-width: 460px; flex: 0 1 auto; }
.gn-resend-custom { display: flex; flex-direction: column; gap: 10px; margin-bottom: 14px; padding: 12px 14px;
  background: #faf8fd; border: 1px dashed #e5dcf0; border-radius: 10px; }
.gn-resend-html-check { display: flex; align-items: center; gap: 8px; font-size: 12px; color: #6d607d; }
.gn-resend-progress { margin: 12px 0; padding: 12px 14px; border-radius: 10px; background: #f6f2fb; border: 1px solid #ece4f7; }
.gn-resend-progress.is-running { background: #fff8ec; border-color: #f5dfb8; }
.gn-resend-progress-top { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; font-size: 12px; color: #5c4f70; }
.gn-resend-progress-top strong { color: #4a3a6a; font-size: 13px; }
.gn-resend-bar { height: 6px; margin-top: 10px; background: rgba(74, 58, 106, .1); border-radius: 999px; overflow: hidden; }
.gn-resend-bar i { display: block; height: 100%; background: linear-gradient(90deg, #8b62b8, #c8786a); border-radius: 999px; transition: width .3s ease; }
.gn-resend-recent { list-style: none; margin: 8px 0 0; padding: 0; display: flex; flex-direction: column; gap: 4px; font-size: 12px; }
.gn-resend-recent li { display: flex; align-items: baseline; gap: 8px; overflow: hidden; }
.gn-resend-recent small { color: #b42318; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-ok-text { color: #16803c; }
.gn-fail-text { color: #c2352b; }
.gn-resend-table-wrap { max-height: 360px; overflow-y: auto; border: 1px solid #f1edf6; border-radius: 8px; }
.gn-resend-table-wrap thead th { position: sticky; top: 0; background: #fbf9fd; z-index: 1; }
.gn-resend-reason { max-width: 260px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.gn-link-btn { margin-left: 6px; padding: 0; border: 0; background: none; color: #6d4f96; font-size: 12px; font-weight: 600; cursor: pointer; text-decoration: underline; }
.gn-link-btn:disabled { opacity: .5; cursor: not-allowed; }

</style>

