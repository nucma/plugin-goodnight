<script lang="ts" setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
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
  deleteSignup,
  exportCsv,
  getPublicConfig,
  getSchedule,
  getSettings,
  getTextLabels,
  listMembers,
  getSwapPairs,
  listSignups,
  saveSettings,
  getPageTemplate,
  savePageTemplate,
  sendNow,
  testMail,
  updateSchedule,
  updateSignupWish,
  type MemberItem,
  type PublicConfig,
  type SwapPair,
} from "@/api/signups";
import type {
  Signup,
  GoodnightSettings,
  MailAccount,
  ScheduleSpec,
} from "@/types/signup";

type Tab = "list" | "swap" | "schedule" | "settings";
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
  fetchSchedule();
  refreshStats();
  loadSettings();
  loadPageTemplate();
  document.addEventListener("click", closeSchoolDropOnOutside);
});
watch(tab, (value) => {
  if (value === "swap" && swapPairs.value.length === 0) loadSwap();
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

// ===== 定时发信设置 =====
const scheduleLoading = ref(false);
const scheduleSaving = ref(false);
const schedule = ref<{ metadata: { name: string; resourceVersion?: string }; spec: ScheduleSpec; status?: any } | null>(null);

// 日期 + 时间拆开绑定（避免手填 cron）
const sendDate = ref("");
const sendTime = ref("21:00");

function splitSendAt(sendAt?: string) {
  if (!sendAt) {
    sendDate.value = "";
    sendTime.value = "21:00";
    return;
  }
  const [d, t] = sendAt.split("T");
  sendDate.value = d || "";
  sendTime.value = (t || "21:00").slice(0, 5);
}
function combineSendAt(): string {
  return sendDate.value && sendTime.value ? `${sendDate.value}T${sendTime.value}` : "";
}

async function fetchSchedule() {
  scheduleLoading.value = true;
  try {
    const data = await getSchedule();
    if (data) {
      schedule.value = {
        metadata: {
          name: data.metadata.name,
          resourceVersion: (data as any).metadata?.resourceVersion,
        },
        spec: {
          enabled: !!data.spec?.enabled,
          sendAt: data.spec?.sendAt || "",
          cron: data.spec?.cron || "0 0 21 * * *",
          mailSubject: data.spec?.mailSubject || "",
          mailBody: data.spec?.mailBody || "",
        },
        status: data.status,
      };
      splitSendAt(schedule.value.spec.sendAt);
    }
  } finally {
    scheduleLoading.value = false;
  }
}

async function saveSchedule() {
  if (!schedule.value) return;
  if (!sendDate.value) {
    Toast.warning("请选择发送日期");
    return;
  }
  schedule.value.spec.sendAt = combineSendAt();
  schedule.value.spec.cron = ""; // sendAt 优先，清空 cron 避免混淆
  scheduleSaving.value = true;
  try {
    await updateSchedule(schedule.value.spec, schedule.value.metadata.resourceVersion);
    Toast.success("定时发信设置已保存，到点将自动发送一次并停用");
    await fetchSchedule();
  } catch (error) {
    console.error("保存定时设置失败", error);
    Toast.error("保存失败，请稍后重试");
  } finally {
    scheduleSaving.value = false;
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
    await Promise.all([refreshStats(), fetchSchedule()]);
  } catch (error) {
    console.error("保存设置失败", error);
    Toast.error("保存失败，请稍后重试");
  } finally {
    settingsSaving.value = false;
  }
}

// ===== 页面模板（切换 /goodnight 单页使用的主题模板）=====
type TemplateKey = "original" | "heytea" | "starry";
const TEMPLATE_FILES: Record<TemplateKey, string> = {
  original: "page_goodnight.html",
  heytea: "page_goodnight_heytea.html",
  starry: "page_goodnight_starry.html",
};
const TEMPLATE_OPTIONS: { key: TemplateKey; name: string; desc: string }[] = [
  { key: "original", name: "原版晚安计划", desc: "默认的报名页，简洁暖心" },
  { key: "heytea", name: "喜茶拙趣风", desc: "手绘稚笔、月亮升起的浅色海报页" },
  { key: "starry", name: "星夜手记", desc: "深空夜景融合手绘的报名页" },
];
const currentTemplate = ref<TemplateKey | "">("");
const templateSaving = ref(false);
async function loadPageTemplate() {
  try {
    const info = await getPageTemplate();
    const hit = (Object.keys(TEMPLATE_FILES) as TemplateKey[]).find(
      (k) => TEMPLATE_FILES[k] === info.template
    );
    currentTemplate.value = hit || "";
  } catch (error) {
    console.error("读取页面模板失败", error);
  }
}
async function chooseTemplate(key: TemplateKey) {
  if (templateSaving.value || currentTemplate.value === key) return;
  templateSaving.value = true;
  try {
    await savePageTemplate(TEMPLATE_FILES[key]);
    currentTemplate.value = key;
    Toast.success("页面模板已切换，刷新前台即可看到新样式");
  } catch (error) {
    console.error("切换页面模板失败", error);
    Toast.error("切换失败，请确认主题已安装且模板文件存在");
  } finally {
    templateSaving.value = false;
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
      <button :class="['gn-tab', { active: tab === 'settings' }]" @click="tab = 'settings'">
        设置
      </button>
      <button :class="['gn-tab', { active: tab === 'schedule' }]" @click="tab = 'schedule'">
        定时发信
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
              <th>晚安内容</th>
              <th>状态</th>
              <th>提交时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="signup in filteredItems" :key="signup.metadata.name">
              <td class="gn-nick">{{ signup.spec.nickname }}</td>
              <td class="gn-email">{{ signup.spec.email }}</td>
              <td>
                <div class="gn-school">{{ signup.spec.school }}</div>
                <div class="gn-wall">{{ signup.spec.wall }}</div>
              </td>
              <td class="gn-wish" :title="signup.spec.wish">{{ signup.spec.wish || "—" }}</td>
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
          <h3 class="gn-card-title">页面模板</h3>
          <p class="gn-help">选择「晚安计划」主页面（/goodnight）使用的样式。切换后前台刷新即可看到，原版可随时切回。</p>
          <div class="gn-tpl-grid">
            <button
              v-for="opt in TEMPLATE_OPTIONS"
              :key="opt.key"
              type="button"
              :class="['gn-tpl-card', { active: currentTemplate === opt.key }]"
              :disabled="templateSaving"
              @click="chooseTemplate(opt.key)"
            >
              <span class="gn-tpl-radio"></span>
              <b>{{ opt.name }}</b>
              <span class="gn-tpl-desc">{{ opt.desc }}</span>
            </button>
          </div>
          <p v-if="!currentTemplate" class="gn-help">当前模板不在可选范围内（可能主题尚未升级），请主题更新后再切换。</p>

          <h3 class="gn-card-title gn-mt">报名开关与名额</h3>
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
      <VLoading v-if="scheduleLoading" />
      <div v-else-if="schedule" class="gn-schedule">
        <div class="gn-form-card">
          <h3 class="gn-card-title">发送计划</h3>
          <div class="gn-field-row">
            <label>启用定时发信</label>
            <label class="gn-switch-line">
              <input v-model="schedule.spec.enabled" type="checkbox" />
              <span>{{ schedule.spec.enabled ? "已开启" : "已关闭" }}</span>
            </label>
          </div>
          <div class="gn-two-col">
            <div class="gn-field-row">
              <label>发送日期</label>
              <input v-model="sendDate" class="gn-input" type="date" />
            </div>
            <div class="gn-field-row">
              <label>发送时间</label>
              <input v-model="sendTime" class="gn-input" type="time" />
            </div>
          </div>
          <p class="gn-help">选择某一天的某个时间，到点自动发送一次，发完自动关闭。时区为北京时间。</p>
          <div class="gn-field-row">
            <label>邮件主题</label>
            <input v-model="schedule.spec.mailSubject" class="gn-input" />
          </div>
          <div class="gn-field-row">
            <label>邮件正文（支持 HTML）</label>
            <textarea v-model="schedule.spec.mailBody" class="gn-textarea" rows="8"
              placeholder="写下今晚想对大家说的话，可使用 HTML 标签…" />
          </div>
          <div class="gn-field-row">
            <label></label>
            <VButton type="primary" :loading="scheduleSaving" @click="saveSchedule">保存设置</VButton>
          </div>

          <div v-if="schedule.status" class="gn-status-box">
            <div><strong>运行状态：</strong>{{ schedule.status.message || "—" }}</div>
            <div v-if="schedule.status.lastRunAt">上次执行：{{ formatDatetime(schedule.status.lastRunAt) }}</div>
            <div v-if="schedule.status.nextRunAt">计划发送：{{ formatDatetime(schedule.status.nextRunAt) }}</div>
          </div>
        </div>
      </div>
      <VEmpty v-else title="未找到定时任务配置" description="请确认插件已正常启用" />
    </section>
  </div>
</template>

<style scoped>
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
.gn-wish { max-width: 260px; color: #6b6478; overflow: hidden; text-overflow: ellipsis;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.gn-time { color: #9a8fae; white-space: nowrap; }
.gn-pager { margin-top: 16px; display: flex; justify-content: flex-end; }

/* 设置面板 */
.gn-subtabs { display: flex; gap: 6px; align-items: center; border-bottom: 1px solid #eae5f0;
  padding-bottom: 12px; margin-bottom: 18px; flex-wrap: wrap; }
.gn-subtab { appearance: none; border: none; background: #f5f1fa; padding: 7px 14px; border-radius: 8px;
  cursor: pointer; font: inherit; font-size: 13px; color: #7a6e94; }
.gn-subtab.active { background: #6d4f96; color: #fff; }
.gn-schedule { max-width: 820px; }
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

/* 页面模板选择卡片 */
.gn-tpl-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 12px; margin-top: 10px; }
.gn-tpl-card { position: relative; display: flex; flex-direction: column; gap: 5px; align-items: flex-start;
  text-align: left; padding: 14px 14px 12px 34px; border: 1px solid #e5dcf0; border-radius: 10px;
  background: #fff; cursor: pointer; transition: border-color .15s, background .15s, box-shadow .15s; }
.gn-tpl-card:hover:not(:disabled) { border-color: #b9a5d1; }
.gn-tpl-card:disabled { cursor: wait; opacity: .7; }
.gn-tpl-card.active { border-color: #6d4f96; background: #f5f0fb; box-shadow: inset 0 0 0 1px #6d4f96; }
.gn-tpl-card b { font-size: 13px; color: #4a3a6a; }
.gn-tpl-card.active b { color: #6d4f96; }
.gn-tpl-desc { font-size: 11px; color: #a79bb9; line-height: 1.5; }
.gn-tpl-radio { position: absolute; left: 12px; top: 17px; width: 14px; height: 14px;
  border: 1.5px solid #c7bad9; border-radius: 50%; }
.gn-tpl-card.active .gn-tpl-radio { border-color: #6d4f96; box-shadow: inset 0 0 0 3px #fff; background: #6d4f96; }

/* 窄屏自适应：后台侧栏宽度有限，两/三列栅格与固定最小宽会撑破容器。
   宽屏（>900px）保持原布局不变，只在窄下来时收敛为单列 + 弹性宽。 */
@media (max-width: 900px) {
  .gn-two-col, .gn-three-col { grid-template-columns: 1fr; }
  .gn-search, .gn-input { min-width: 0; width: 100%; }
  .gn-text-row, .gn-text-row--wide { grid-template-columns: 1fr; gap: 6px; }
  .gn-tpl-grid { grid-template-columns: 1fr; }
}
</style>
