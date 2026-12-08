<script lang="ts" setup>
import { computed, onBeforeUnmount, onMounted, ref, watch, type Ref } from "vue";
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
  getPublicConfig,
  getSettings,
  getTextLabels,
  listMembers,
  getSwapPairs,
  listLetters,
  listSignups,
  saveLetter,
  saveSettings,
  sendNow,
  testLetter,
  testMail,
  updateSignupWish,
  updateSignup,
  listUnsubscribes,
  removeUnsubscribe,
  getSendStats,
  type MemberItem,
  type PublicConfig,
  type SwapPair,
} from "@/api/signups";
import GnSelect, { type Option } from "@/components/GnSelect.vue";
import type {
  Signup,
  GoodnightSettings,
  MailAccount,
  GoodnightLetter,
  UnsubscribeView,
  SendStats,
} from "@/types/signup";

type Tab = "list" | "swap" | "schedule" | "unsubscribe" | "stats" | "settings";
const tab = ref<Tab>("list");

// ===== 统计 =====
const config = ref<PublicConfig>();
const total = ref(0);
async function refreshStats() {
  try {
    config.value = await getPublicConfig();
  } catch { /* 名额卡片读不到不影响主流程 */ }
}
const quotaMode = computed<"total" | "perSchool">(() => config.value?.quotaMode || "total");
const quotaPercent = computed(() => {
  const q = config.value?.totalQuota || 0;
  const used = config.value?.totalUsed ?? total.value;
  return q > 0 ? Math.min(100, Math.round((used / q) * 100)) : 0;
});
const consoleUrl = "/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/console";
/** 白名单已报名总人数（所有学校合计，来自公开统计） */
const registeredTotal = computed(() =>
  config.value?.totalUsed ?? total.value
);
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

// ===== 内容交换 =====
const swapPairs = ref<SwapPair[]>([]);
const swapLoading = ref(false);
async function loadSwap() {
  swapLoading.value = true;
  try {
    swapPairs.value = await getSwapPairs();
    swapOriginal.value = swapPairs.value.map((p) => p.wish || "");
  } catch (error) {
    console.error("生成交换配对失败", error);
    Toast.error("生成交换配对失败，请稍后重试");
  } finally {
    swapLoading.value = false;
  }
}
function copySwap() {
  if (swapPairs.value.length === 0) {
    Toast.warning("暂无可交换的内容");
    return;
  }
  const text = swapPairs.value
    .map((p) => `致 ${p.to}（${p.school || "—"}）：\n${p.wish}`)
    .join("\n\n");
  copyText(text, "配对结果已复制");
}
function copyText(text: string, okMsg: string) {
  if (navigator.clipboard?.writeText) {
    navigator.clipboard.writeText(text).then(
      () => Toast.success(okMsg),
      () => fallbackCopy(text, okMsg)
    );
  } else {
    fallbackCopy(text, okMsg);
  }
}
function fallbackCopy(text: string, okMsg: string) {
  const ta = document.createElement("textarea");
  ta.value = text;
  ta.style.position = "fixed";
  ta.style.opacity = "0";
  document.body.appendChild(ta);
  ta.select();
  try {
    document.execCommand("copy");
    Toast.success(okMsg);
  } catch {
    Toast.error("复制失败，请手动选择");
  }
  ta.remove();
}
function copyOne(p: SwapPair) {
  copyText(p.wish, `已复制 ${p.to} 的晚安内容`);
}

// 逐条编辑：保存时写回「这条晚安的作者」对应的报名记录
const swapOriginal = ref<string[]>([]);
const swapSaving = ref<number | null>(null);
function swapDirty(i: number): boolean {
  return swapPairs.value[i]?.wish !== (swapOriginal.value[i] ?? "");
}
async function saveSwapWish(i: number) {
  const pair = swapPairs.value[i];
  if (!pair?.name) {
    Toast.error("这条晚安没有关联到报名记录，无法保存");
    return;
  }
  swapSaving.value = i;
  try {
    await updateSignupWish(pair.name, pair.wish || "");
    swapOriginal.value[i] = pair.wish || "";
    Toast.success("已保存到该同学的报名记录");
    await fetchList();
  } catch (error) {
    console.error("保存晚安内容失败", error);
    Toast.error("保存失败，请稍后重试");
  } finally {
    swapSaving.value = null;
  }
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
  const p = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}
function statusText(status?: string): string {
  return status === "SENT" ? "已发信" : status === "FAILED" ? "发信失败" : "待处理";
}
function statusState(status?: string): "success" | "warning" | "error" {
  return status === "SENT" ? "success" : status === "FAILED" ? "error" : "warning";
}

async function fetchList() {
  loading.value = true;
  try {
    const data = await listSignups(page.value, size.value);
    items.value = data.items || [];
    total.value = data.total || 0;
  } catch (error) {
    console.error("加载报名列表失败", error);
    Toast.error("加载报名列表失败，请稍后重试");
  } finally {
    loading.value = false;
  }
}

const filteredItems = computed(() => {
  let result = items.value;
  if (statusFilter.value) {
    result = result.filter((s) => s.spec.status === statusFilter.value);
  }
  const kw = keyword.value.trim().toLowerCase();
  if (kw) {
    result = result.filter((s) =>
      [s.spec.nickname, s.spec.email, s.spec.school, s.spec.wall]
        .some((v) => (v || "").toLowerCase().includes(kw))
    );
  }
  return result;
});

watch([page, size], fetchList);
watch([statusFilter, keyword], () => { page.value = 1; });
onMounted(() => {
  fetchList();
  fetchLetters();
  loadExtras();
  refreshStats();
  loadSettings();
  document.addEventListener("click", closeSchoolDropOnOutside);
});
watch(tab, (value) => {
  if (value === "swap" && swapPairs.value.length === 0) loadSwap();
  if (value === "schedule") {
    fetchLetters();
  }
  if (value === "unsubscribe") void fetchUnsubscribes();
  if (value === "stats") void fetchStats();
});
onBeforeUnmount(() => {
  document.removeEventListener("click", closeSchoolDropOnOutside);
});

function removeSignup(signup: Signup) {
  Dialog.warning({
    title: "删除这条报名？",
    description: `将删除「${signup.spec.nickname}（${signup.spec.school}）」的报名，此操作不可恢复。`,
    confirmType: "danger",
    onConfirm: async () => {
      try {
        await deleteSignup(signup.metadata.name);
        Toast.success("删除成功");
        await Promise.all([fetchList(), refreshStats()]);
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

const sending = ref(false);
const sendResult = ref<{ sent: number; failed: number; total: number } | null>(null);
function handleSendNow() {
  Dialog.warning({
    title: "立即给全部报名者发晚安信？",
    description: "将按「发信设置」里配置的主题与正文，给所有报名者各发一封。请确认邮件内容与收件名单无误。",
    confirmText: "确认发送",
    onConfirm: async () => {
      sending.value = true;
      try {
        const result = await sendNow();
        sendResult.value = result;
        Toast.success(`发送完成：成功 ${result.sent} 封，失败 ${result.failed} 封`);
        await fetchList();
      } catch (error) {
        console.error("发送失败", error);
        Toast.error("发送失败，请检查发信配置");
      } finally {
        sending.value = false;
      }
    },
  });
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
const lettersLoading = ref(false);
const letterSaving = ref<Set<string>>(new Set());
const letterToggling = ref<Set<string>>(new Set());
const letterTesting = ref<Set<string>>(new Set());
const testEmails = ref<Record<string, string>>({});
const testNames = ref<Record<string, string>>({});

function splitSendAt(sendAt?: string): { date: string; time: string } {
  if (!sendAt) return { date: "", time: "21:00" };
  const [d, t] = sendAt.split("T");
  return { date: d || "", time: (t || "21:00").slice(0, 5) };
}
function combineSendAt(letter: GoodnightLetter): string {
  return letter.date && letter.time ? `${letter.date}T${letter.time}` : "";
}

async function fetchLetters() {
  lettersLoading.value = true;
  try {
    const list = await listLetters();
    letters.value = list.map((item, i) => {
      const parts = splitSendAt(item.sendAt);
      return { ...item, date: parts.date, time: parts.time, uiId: item.name || `task-${i}` };
    });
  } catch (error) {
    console.error("加载定时发信任务失败", error);
    Toast.error("加载定时任务失败");
  } finally {
    lettersLoading.value = false;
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
    letters: [],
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
      Toast.success("已恢复发信");
      await fetchUnsubscribes();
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
    title: `第 ${letter.letters.length + 1} 封`,
    subject: "",
    body: "",
    sourceNickname: "",
    sourceProvince: "",
    sourceCity: "",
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
function letterLabel(letter: GoodnightLetter, idx: number): string {
  const one = letter.letters?.[idx];
  return `第 ${idx + 1} 封 · ${one?.title || (one?.sourceNickname || '')}`;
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
/** 报名者的去重学校列表，供学校下拉用 */
/** 自定义选择器选项 */
const emailOptions = computed<Option[]>(() =>
  (items.value || []).map((s) => ({
    label: `${s.spec?.nickname || '未命名'} · ${s.spec?.email || ''}`,
    value: s.spec?.email || '',
  }))
);
/** 校墙选项（来自成员校墙，含当前报名里已填但不在名单里的值） */
const wallSelectOptions = computed<Option[]>(() => {
  const map = new Map<string, string>();
  for (const m of members.value) {
    const wall = (m.spec?.displayName || "").trim();
    if (wall) map.set(wall, wall);
  }
  for (const item of items.value) {
    const wall = (item.spec?.wall || "").trim();
    if (wall && !map.has(wall)) map.set(wall, wall);
  }
  return Array.from(map.keys()).sort().map((w) => ({ label: w, value: w }));
});

const schoolSelectOptions = computed<Option[]>(() =>
  schoolOptions.value.map((sch) => ({ label: sch, value: sch }))
);
function letterOptions(letter: GoodnightLetter): Option[] {
  return Array.from({ length: enabledCount(letter) }, (_, i) => ({
    label: letterLabel(letter, i),
    value: i,
  }));
}

const schoolOptions = computed(() => {
  const set = new Set<string>();
  for (const item of items.value) {
    const s = item.spec?.school;
    if (s) set.add(s);
  }
  return Array.from(set).sort();
});

// ===== 发信统计 =====
const stats = ref<SendStats | null>(null);
const statsLoading = ref(false);
async function fetchStats() {
  statsLoading.value = true;
  try {
    stats.value = await getSendStats();
  } catch (error) {
    console.error("加载发信统计失败", error);
  } finally {
    statsLoading.value = false;
  }
}

function loadExtras() {
  void fetchUnsubscribes();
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
    await saveLetter({
      name: letter.name,
      title: letter.title,
      enabled,
      sendAt: combineSendAt(letter),
      subject: letter.subject,
      body: letter.body,
      html: letter.html,
      distributionMode: letter.distributionMode || "all",
      letters: letter.letters || [],
      assignByEmail: letter.assignByEmail || {},
      assignBySchool: letter.assignBySchool || {},
    });
    Toast.success(enabled ? "任务已启用" : "任务已停用");
    await fetchLetters();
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

async function saveOneLetter(letter: GoodnightLetter) {
  if (!letter.date) {
    Toast.warning("请选择发送日期");
    return;
  }
  const key = letter.name || "new";
  const oldKey = taskUiKey(letter);
  const wasNew = !letter.name;
  markBusy(letterSaving, key, true);
  try {
    await saveLetter({
      ...(letter.name ? { name: letter.name } : {}),
      title: letter.title,
      enabled: letter.enabled,
      sendAt: combineSendAt(letter),
      subject: letter.subject,
      body: letter.body,
      html: letter.html,
      distributionMode: letter.distributionMode || "all",
      letters: letter.letters || [],
      assignByEmail: letter.assignByEmail || {},
      assignBySchool: letter.assignBySchool || {},
    });
    Toast.success("任务已保存");
    await fetchLetters();
    if (letter.name) {
      expandedTasks.value[letter.name] = wasNew || expandedTasks.value[oldKey] === true;
      if (oldKey !== letter.name) delete expandedTasks.value[oldKey];
    }
  } catch (error) {
    console.error("保存任务失败", error);
    Toast.error("保存失败，请稍后重试");
  } finally {
    markBusy(letterSaving, key, false);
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
        Toast.success("任务已删除");
        await fetchLetters();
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

// ===== 设置面板 =====
type SettingsTab = "basic" | "texts" | "mail";
const settingsTab = ref<SettingsTab>("basic");
const settingsLoading = ref(false);
const settingsSaving = ref(false);
const settings = ref<GoodnightSettings | null>(null);
const textLabels = ref<Record<string, string>>({});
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

async function loadSettings() {
  settingsLoading.value = true;
  try {
    const [s, labels, ms] = await Promise.all([
      getSettings(),
      getTextLabels(),
      listMembers(),
    ]);
    settings.value = s;
    textLabels.value = labels;
    members.value = ms;
    if (!s.mailAccounts || s.mailAccounts.length === 0) {
      s.mailAccounts = [newAccount()];
    }
    if (!s.schoolQuotas) {
      s.schoolQuotas = {};
    }
  } catch (error) {
    console.error("加载设置失败", error);
    Toast.error("加载设置失败，请检查插件是否正常启用");
  } finally {
    settingsLoading.value = false;
  }
}

async function handleSaveSettings() {
  if (!settings.value) return;
  settingsSaving.value = true;
  try {
    await saveSettings(settings.value);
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
  };
}
function addAccount() {
  settings.value?.mailAccounts.push(newAccount());
}
function removeAccount(index: number) {
  settings.value?.mailAccounts.splice(index, 1);
}
function toggleAccountSchool(acc: MailAccount, school: string) {
  const i = acc.schools.indexOf(school);
  if (i >= 0) acc.schools.splice(i, 1);
  else acc.schools.push(school);
}

const textKeys = computed(() => Object.keys(textLabels.value));
/** 隐私说明相关键单独成组：全文较长，放在文案面板最上方 */
const privacyKeys = computed(() => textKeys.value.filter((k) => k.startsWith("privacy.")));
const otherTextKeys = computed(() => textKeys.value.filter((k) => !k.startsWith("privacy.")));
function resetText(key: string) {
  // 从公开配置里拿默认值做兜底重置（后台未存时为默认）
  const def = config.value?.texts?.[key];
  if (settings.value && def !== undefined) settings.value.texts[key] = def;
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
            <template v-if="config?.totalQuota && config.totalQuota > 0">{{ config.totalUsed }}<span class="gn-quota-slash">/</span>{{ config.totalQuota }}</template>
            <template v-else>不限</template>
          </div>
          <div class="gn-stat-label">总名额使用</div>
          <div class="gn-progress">
            <div class="gn-progress-fill" :style="{ width: quotaPercent + '%' }"></div>
          </div>
        </div>
      </div>
    </div>

    <!-- Tab -->
    <div class="gn-tabs">
      <button :class="['gn-tab', { active: tab === 'list' }]" @click="tab = 'list'">
        报名列表 <span class="gn-tab-badge">{{ total }}</span>
      </button>
      <button :class="['gn-tab', { active: tab === 'swap' }]" @click="tab = 'swap'">
        内容交换
      </button>
      <button :class="['gn-tab', { active: tab === 'schedule' }]" @click="tab = 'schedule'">
        定时发信
      </button>
      <button :class="['gn-tab', { active: tab === 'unsubscribe' }]" @click="tab = 'unsubscribe'">
        退订名单 <span class="gn-tab-badge">{{ validUnsubscribes.length }}</span>
      </button>
      <button :class="['gn-tab', { active: tab === 'stats' }]" @click="tab = 'stats'">
        发信统计
      </button>
      <button :class="['gn-tab', { active: tab === 'settings' }]" @click="tab = 'settings'">
        设置
      </button>
    </div>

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
        <VButton size="sm" type="primary" :loading="sending" @click="handleSendNow">立即发信</VButton>
      </div>

      <p v-if="sendResult" class="gn-hint">
        上次发送：共 {{ sendResult.total }} 人，成功 {{ sendResult.sent }} 封，失败 {{ sendResult.failed }} 封。
      </p>

      <VLoading v-if="loading" />
      <VEmpty v-else-if="filteredItems.length === 0" title="暂无报名" description="报名后会显示在这里" />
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
            <tr v-for="signup in filteredItems" :key="signup.metadata.name">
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
                <VButton size="sm" type="danger" @click="removeSignup(signup)">删除</VButton>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="gn-pager">
        <VPagination v-model:page="page" v-model:size="size" :total="total" />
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
        <p class="gn-help">统计每天发出的邮件数与每位报名者参与的次数，便于后期数据分析。成功投递才计入。</p>
        <div class="gn-spacer"></div>
        <VButton size="sm" :loading="statsLoading" @click="fetchStats"><IconRefreshLine /></VButton>
      </div>
      <VLoading v-if="statsLoading" />
      <template v-else-if="stats">
        <div class="gn-stat-cards">
          <div class="gn-stat-card"><span>成功送达</span><strong>{{ stats.totalSent }}</strong></div>
          <div class="gn-stat-card"><span>投递失败</span><strong>{{ stats.totalFailed }}</strong></div>
          <div class="gn-stat-card"><span>记录总数</span><strong>{{ stats.totalRecords }}</strong></div>
        </div>
        <h3 class="gn-card-title gn-mt">每日发信量</h3>
        <VEmpty v-if="stats.byDay.length === 0" title="暂无发信记录" description="发信后这里会按天汇总" />
        <table v-else class="gn-table">
          <thead><tr><th>日期</th><th>成功发信数</th></tr></thead>
          <tbody>
            <tr v-for="row in stats.byDay" :key="row.day">
              <td>{{ row.day }}</td><td>{{ row.sent }} 封</td>
            </tr>
          </tbody>
        </table>
        <h3 class="gn-card-title gn-mt">每人参与次数</h3>
        <VEmpty v-if="stats.byUser.length === 0" title="暂无参与记录" />
        <table v-else class="gn-table">
          <thead><tr><th>报名者</th><th>参与次数</th></tr></thead>
          <tbody>
            <tr v-for="row in stats.byUser" :key="row.user">
              <td>{{ row.user }}</td><td>{{ row.count }} 次</td>
            </tr>
          </tbody>
        </table>
      </template>
      <VEmpty v-else title="未加载到统计" description="点刷新重试" />
    </section>

    <!-- 内容交换 -->
    <section v-show="tab === 'swap'" class="gn-panel">
      <div class="gn-toolbar">
        <p class="gn-help gn-swap-help">
          把大家写下的晚安随机打乱后重新配对：每条卡片是「收件人」，下面的内容会发给 TA。内容可直接修改，保存后写回原作者的报名记录。
        </p>
        <div class="gn-spacer"></div>
        <VButton size="sm" :loading="swapLoading" @click="loadSwap">重新随机配对</VButton>
        <VButton size="sm" type="primary" @click="copySwap">复制全部配对</VButton>
      </div>
      <VLoading v-if="swapLoading" />
      <VEmpty v-else-if="swapPairs.length === 0" title="暂无可交换的内容" description="有报名内容后可在这里配对" />
      <div v-else>
        <div class="gn-swap-bar">
          <span class="gn-swap-stat">共 <b>{{ swapPairs.length }}</b> 组配对</span>
          <span class="gn-swap-note">配对的晚安来自其他学校，点「保存修改」才会改动报名记录</span>
        </div>
        <div class="gn-swap-list">
          <article v-for="(p, i) in swapPairs" :key="i" class="gn-swap-card">
            <header class="gn-swap-head">
              <div class="gn-swap-who">
                <span class="gn-swap-to">收件人 · {{ p.to }}</span>
                <span class="gn-swap-meta">
                  {{ p.school || "—" }}<template v-if="p.from"> · 晚安来自 {{ p.from }}</template>
                </span>
              </div>
              <button type="button" class="gn-link" @click="copyOne(p)">复制</button>
            </header>
            <textarea
              v-model="p.wish"
              class="gn-swap-input"
              rows="3"
              placeholder="这条晚安是空的，可以补一句…"
            ></textarea>
            <footer class="gn-swap-foot">
              <span :class="['gn-swap-state', { dirty: swapDirty(i) }]">
                {{ swapDirty(i) ? "已修改，待保存" : "与报名记录一致" }}
              </span>
              <div class="gn-spacer"></div>
              <VButton
                size="sm"
                :disabled="!swapDirty(i)"
                :loading="swapSaving === i"
                @click="saveSwapWish(i)"
              >保存修改</VButton>
            </footer>
          </article>
        </div>
      </div>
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
          <p class="gn-help">报名页上的所有文字都可以在这里修改，支持 HTML 的项已标注。修改后前台立即生效。</p>

          <template v-if="privacyKeys.length">
            <h4 class="gn-text-group-title">隐私说明（报名页弹层全文）</h4>
            <p class="gn-help">
              报名页「我已阅读并同意《隐私说明》」与表单下方链接点开的弹层，正文即下方的 privacy.html。
              支持 HTML，建议沿用 h4 分节、ul 列点、b 加粗；留空则弹层正文为空。
            </p>
            <div
              v-for="key in privacyKeys"
              :key="key"
              :class="['gn-text-row', { 'gn-text-row--wide': key === 'privacy.html' }]"
            >
              <div class="gn-text-label">
                <span>{{ textLabels[key] || key }}</span>
                <code>{{ key }}</code>
                <button class="gn-link" type="button" @click="resetText(key)">还原默认</button>
              </div>
              <textarea
                v-model="settings.texts[key]"
                class="gn-text-input"
                :rows="key === 'privacy.html' ? 16 : 2"
                :placeholder="key"
              ></textarea>
            </div>
          </template>

          <h4 class="gn-text-group-title">页面其他文案</h4>
          <div class="gn-text-row" v-for="key in otherTextKeys" :key="key">
            <div class="gn-text-label">
              <span>{{ textLabels[key] || key }}</span>
              <code>{{ key }}</code>
              <button class="gn-link" type="button" @click="resetText(key)">还原默认</button>
            </div>
            <textarea
              v-model="settings.texts[key]"
              class="gn-text-input"
              rows="2"
              :placeholder="key"
            ></textarea>
          </div>
        </div>

        <!-- 发信邮箱 -->
        <div v-show="settingsTab === 'mail'" class="gn-form-card">
          <h3 class="gn-card-title">发信方式</h3>
          <div class="gn-field-row">
            <label>使用独立邮箱发信（不依赖 Halo 邮件插件）</label>
            <label class="gn-switch-line">
              <input v-model="settings.smtpEnabled" type="checkbox" />
              <span>{{ settings.smtpEnabled ? "已开启" : "已关闭（回退 Halo 通知中心）" }}</span>
            </label>
            <span class="gn-help">开启后使用下方配置的 QQ 等邮箱发信，可配置多个账号按校墙分配。</span>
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
              <input v-model="settings.siteBaseUrl" class="gn-input" placeholder="https://nucma.cn（留空用默认值）" />
            </div>
            <div class="gn-field-row">
              <label>签名密钥（改后旧链接失效）</label>
              <input v-model="settings.unsubscribeSecret" class="gn-input" placeholder="留空用内置密钥" />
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
            <p class="gn-help">每条任务独立设置时间、主题与内容，到点发一次后自动停用。时区为北京时间。</p>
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
            <label>邮件主题</label>
            <input v-model="letter.subject" class="gn-input" />
          </div>
          <div class="gn-field-row">
            <label>邮件正文（支持 HTML）</label>
            <textarea v-model="letter.body" class="gn-textarea" rows="7"
              placeholder="写下这封信想对大家说的话…" />
            <div class="gn-help">可用占位符：&#123;&#123;NAME&#125;&#125; 称呼、&#123;&#123;SCHOOL&#125;&#125; 学校、&#123;&#123;EMAIL&#125;&#125; 邮箱、&#123;&#123;WALL&#125;&#125; 校墙、&#123;&#123;WISH&#125;&#125; 晚安内容</div>
          </div>
          <div class="gn-field-row">
            <label>HTML 原样发送</label>
            <label class="gn-switch-line">
              <input v-model="letter.html" type="checkbox" />
              <span>{{ letter.html ? "开启（正文完全采用填入的 HTML，不套信封）" : "关闭（套用插件信封外壳）" }}</span>
            </label>
          </div>

          <div class="gn-field-row">
            <label>分发方式</label>
            <div class="gn-mode-row">
              <button type="button" :class="['gn-mode-btn', { active: (letter.distributionMode || 'all') === 'all' }]"
                @click="letter.distributionMode = 'all'">所有人同一封</button>
              <button type="button" :class="['gn-mode-btn', { active: letter.distributionMode === 'multi' }]"
                @click="letter.distributionMode = 'multi'">多封自动分配</button>
            </div>
            <span class="gn-help">「多封自动分配」= 一个任务里写几封不同的信，每位报名者只收到其中一封；你指定的人收指定那封，其余人系统按顺序轮流分配。</span>
          </div>

          <div v-if="letter.distributionMode === 'multi'" class="gn-multi-dist">
            <div class="gn-multi-head">
              <strong>本任务要发的信（共 {{ (letter.letters || []).filter(x => x.enabled).length }} 封）</strong>
              <VButton size="sm" @click="addTaskLetter(letter)">+ 加一封</VButton>
            </div>
            <p class="gn-help">一天想发几封就加几封。每封可单独写正文和「来自谁」；关闭开关则不参与分配。</p>

            <div v-for="(one, idx) in letter.letters" :key="idx" class="gn-task-letter">
              <div class="gn-task-letter-head">
                <strong>第 {{ idx + 1 }} 封 · {{ one.title || '未命名' }}</strong>
                <label class="gn-switch-line">
                  <input v-model="one.enabled" type="checkbox" />
                  <span>参与分配</span>
                </label>
                <VButton size="sm" type="danger" @click="letter.letters.splice(idx, 1)">删除</VButton>
              </div>
              <div class="gn-field-row">
                <label>信件标题（后台识别用）</label>
                <input v-model="one.title" class="gn-input" placeholder="如：来自北京的阿舟来信" />
              </div>
              <div class="gn-two-col">
                <div class="gn-field-row">
                  <label>署名 · 昵称</label>
                  <input v-model="one.sourceNickname" class="gn-input" placeholder="如：阿舟" />
                </div>
                <div class="gn-field-row">
                  <label>署名 · 省份 / 城市</label>
                  <div class="gn-field-row">
                    <input v-model="one.sourceProvince" class="gn-input gn-input--sm" placeholder="省" />
                    <input v-model="one.sourceCity" class="gn-input gn-input--sm" placeholder="市" />
                  </div>
                </div>
              </div>
              <div class="gn-field-row">
                <label>正文（HTML，支持 &#123;&#123;NAME&#125;&#125; 与 &#123;&#123;SOURCE&#125;&#125;）</label>
                <textarea v-model="one.body" class="gn-textarea" rows="6"
                  placeholder="<p>&#123;&#123;SOURCE&#125;&#125;</p><p>亲爱的 &#123;&#123;NAME&#125;&#125;，晚安。</p>" />
              </div>
            </div>

            <div class="gn-two-col">
              <div class="gn-field-row">
                <label>指定报名者收哪一封</label>
                <div class="gn-assign-row">
                  <GnSelect v-model="assignEmailKey[taskKey(letter)]" :options="emailOptions"
                    placeholder="选择报名者" searchable class="gn-sel-wrap" />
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
                    placeholder="选择学校" searchable class="gn-sel-wrap" />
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
            <p class="gn-help">用下拉选人和信件，点「添加」即固定；已添加的显示在下方，点 × 移除。没指定的报名者系统按顺序轮流分配，邮箱指定优先于学校。</p>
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
              <VButton type="primary" :loading="letterSaving.has(letter.name || 'new')" @click="saveOneLetter(letter)">保存任务</VButton>
              <VButton @click="removeLetter(letter)">删除</VButton>
            </div>
          </div>
          </div>
        </div>
      </div>
    </section>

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
            <GnSelect v-model="signupForm.wall" :options="wallSelectOptions" placeholder="选择校墙" searchable />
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
.gn-text-row { display: grid; grid-template-columns: 220px 1fr; gap: 14px; padding: 12px 0;
  border-bottom: 1px solid #f1edf6; align-items: start; }
/* 隐私说明整段正文：独占一行，方便长文编辑 */
.gn-text-group-title { margin: 18px 0 4px; font-size: 14px; font-weight: 600; color: #4a3a6a; }
.gn-text-group-title:first-of-type { margin-top: 4px; }
.gn-text-row--wide { grid-template-columns: 180px 1fr; }
.gn-text-row--wide .gn-text-input { min-height: 300px; line-height: 1.7; font-size: 12.5px; }
.gn-text-label { display: flex; flex-direction: column; gap: 3px; }
.gn-text-label span { font-size: 13px; font-weight: 600; color: #6b5a80; }
.gn-text-label code { font-size: 11px; color: #a193b8; }
.gn-link { align-self: flex-start; padding: 0; border: none; background: none; color: #6d4f96;
  font-size: 11px; cursor: pointer; }
.gn-text-input { width: 100%; font: inherit; font-size: 13px; padding: 8px 10px; border: 1px solid #ddd6e8;
  border-radius: 8px; outline: none; resize: vertical; color: #3b3450; }
.gn-text-input:focus { border-color: #a98fc7; }
.gn-account { padding: 16px; margin-bottom: 14px; border: 1px solid #e5dcf0; border-radius: 10px;
  background: #faf7fd; }
.gn-account-head { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; color: #4a3a6a; }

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
.gn-multi-dist { padding: 14px; border: 1px dashed #d8cbec; border-radius: 10px; background: #fcfaff; }
.gn-multi-head { display: flex; align-items: center; gap: 12px; margin-bottom: 8px; color: #4a3a6a; font-size: 13px; }
.gn-task-letter { padding: 12px 14px; margin: 10px 0; border: 1px solid #e5dcf0; border-radius: 10px; background: #fff; }
.gn-task-letter-head { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; color: #4a3a6a; font-size: 13px; }
.gn-row-actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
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
</style>
