<script lang="ts" setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { axiosInstance } from "@halo-dev/api-client";
import { Toast, VButton, VLoading } from "@halo-dev/components";

const BASE = "/apis/api.cardflip.halo.run/v1alpha1";

const DEFAULT_COPY: Record<string, string> = {
  tearHint: "撕开今晚的信",
  hintEnter: "撕开这包抽 1 封晚安信，翻开后点开可滚动读全文",
  hintZoom: "点击卡片可放大",
  btnFlip: "翻开这封信",
  btnCollect: "收下卡片",
  btnBack: "返回陈列",
  bannerKicker: "2027晚安计划",
  bannerTitle: "点击卡片翻转",
  packTag: "晚安计划",
};

const COPY_FIELDS: { key: string; label: string }[] = [
  { key: "tearHint", label: "卡包撕开提示" },
  { key: "hintEnter", label: "拆包台手势提示" },
  { key: "hintZoom", label: "卡片放大提示" },
  { key: "btnFlip", label: "翻开按钮文字" },
  { key: "btnCollect", label: "收下按钮文字" },
  { key: "btnBack", label: "返回按钮文字" },
  { key: "bannerKicker", label: "出货横幅金色字" },
  { key: "bannerTitle", label: "出货横幅白色字" },
  { key: "packTag", label: "卡包胶囊文字" },
];

const activeTab = ref<"stats" | "settings">("stats");
const settingsSubTab = ref<"basic" | "copy">("basic");

// ===== 统计（自动刷新只改这里，绝不动正在编辑的表单） =====
const statsLoading = ref(false);
const totalDrawCount = ref(0);
const displayTotal = ref(0);
const todayDrawCount = ref(0);
const serverAllowReset = ref(true);
const updatedAt = ref("");
const autoRefresh = ref(true);
const resetting = ref(false);
const showResetConfirm = ref(false);

let animRaf: number | null = null;
function animateTotalTo(target: number) {
  const from = displayTotal.value;
  if (from === target) return;
  if (animRaf !== null) cancelAnimationFrame(animRaf);
  const start = performance.now();
  const dur = 650;
  const tick = (now: number) => {
    const t = Math.min(1, (now - start) / dur);
    const eased = 1 - Math.pow(1 - t, 3);
    displayTotal.value = Math.round(from + (target - from) * eased);
    if (t < 1) {
      animRaf = requestAnimationFrame(tick);
    } else {
      displayTotal.value = target;
      animRaf = null;
    }
  };
  animRaf = requestAnimationFrame(tick);
}

watch(totalDrawCount, (v) => animateTotalTo(v));

// ===== 设置表单（与晚安计划后台一致：改完后点「保存设置」统一生效） =====
const settingsLoading = ref(false);
const savingSettings = ref(false);
const savedSnapshot = ref("");

const form = reactive({
  dailyDrawLimit: 5 as number,
  allowDuplicates: false,
  allowResetArchive: true,
  quotaExhaustedMessage: "今日抽卡次数已用完，明天再来吧。",
  tearHint: DEFAULT_COPY.tearHint,
  hintEnter: DEFAULT_COPY.hintEnter,
  hintZoom: DEFAULT_COPY.hintZoom,
  btnFlip: DEFAULT_COPY.btnFlip,
  btnCollect: DEFAULT_COPY.btnCollect,
  btnBack: DEFAULT_COPY.btnBack,
  bannerKicker: DEFAULT_COPY.bannerKicker,
  bannerTitle: DEFAULT_COPY.bannerTitle,
  packTag: DEFAULT_COPY.packTag,
});

const isDirty = computed(() => JSON.stringify({ ...form }) !== savedSnapshot.value);

function applyFormFromServer(basic: any, copy: any) {
  if (basic) {
    form.dailyDrawLimit = Number(basic.dailyDrawLimit ?? 5);
    if (Number.isNaN(form.dailyDrawLimit) || form.dailyDrawLimit < 0) form.dailyDrawLimit = 0;
    form.allowDuplicates = basic.allowDuplicates === true;
    form.allowResetArchive = basic.allowResetArchive !== false;
    form.quotaExhaustedMessage = String(basic.quotaExhaustedMessage || "今日抽卡次数已用完，明天再来吧。");
  }
  if (copy) {
    for (const f of COPY_FIELDS) {
      (form as any)[f.key] = String(copy[f.key] || DEFAULT_COPY[f.key]);
    }
  }
  savedSnapshot.value = JSON.stringify({ ...form });
}

function formatTime(raw: string) {
  if (!raw) return "暂无记录";
  try {
    const d = new Date(raw);
    if (Number.isNaN(d.getTime())) return raw;
    return d.toLocaleString("zh-CN", { hour12: false });
  } catch {
    return raw;
  }
}

async function fetchStats(silent = false) {
  if (!silent) statsLoading.value = true;
  try {
    const { data } = await axiosInstance.get(`${BASE}/draw-stats`);
    if (data && typeof data.totalDrawCount !== "undefined") {
      totalDrawCount.value = Number(data.totalDrawCount || 0);
      todayDrawCount.value = Number(data.todayDrawCount || 0);
      serverAllowReset.value = data.allowResetArchive !== false;
      updatedAt.value = data.updatedAt || "";
    }
  } catch (e: any) {
    if (!silent) {
      Toast.error("读取统计失败：" + (e?.response?.data?.error || e?.message || "请稍后重试"));
    }
  } finally {
    if (!silent) statsLoading.value = false;
  }
}

async function fetchSettings() {
  settingsLoading.value = true;
  try {
    const { data } = await axiosInstance.get(`${BASE}/settings`);
    applyFormFromServer(data?.basic, data?.copy);
    if (data?.basic) serverAllowReset.value = form.allowResetArchive;
  } catch (e: any) {
    Toast.error("读取设置失败：" + (e?.response?.data?.error || e?.message || "请稍后重试"));
  } finally {
    settingsLoading.value = false;
  }
}

async function saveAllSettings() {
  if (savingSettings.value) return;
  savingSettings.value = true;
  try {
    const payload = {
      basic: {
        dailyDrawLimit: Math.max(0, Number(form.dailyDrawLimit) || 0),
        allowDuplicates: form.allowDuplicates,
        allowResetArchive: form.allowResetArchive,
        quotaExhaustedMessage: form.quotaExhaustedMessage,
      },
      copy: {
        tearHint: form.tearHint,
        hintEnter: form.hintEnter,
        hintZoom: form.hintZoom,
        btnFlip: form.btnFlip,
        btnCollect: form.btnCollect,
        btnBack: form.btnBack,
        bannerKicker: form.bannerKicker,
        bannerTitle: form.bannerTitle,
        packTag: form.packTag,
      },
    };
    const { data } = await axiosInstance.put(`${BASE}/settings`, payload, {
      headers: { "Content-Type": "application/json" },
    });
    applyFormFromServer(data?.basic, data?.copy);
    serverAllowReset.value = form.allowResetArchive;
    Toast.success("设置已保存，前台刷新页面后生效");
    fetchStats(true);
  } catch (e: any) {
    Toast.error("保存设置失败：" + (e?.response?.data?.error || e?.message || "请稍后重试"));
  } finally {
    savingSettings.value = false;
  }
}

function resetCopyDefaults() {
  for (const f of COPY_FIELDS) {
    (form as any)[f.key] = DEFAULT_COPY[f.key];
  }
  Toast.success("已填入默认文案，点击「保存设置」后生效");
}

async function resetCounterNow() {
  resetting.value = true;
  try {
    await axiosInstance.delete(`${BASE}/draw-stats`);
    totalDrawCount.value = 0;
    showResetConfirm.value = false;
    await fetchStats(true);
    Toast.success("累计抽卡计数已清零，用户今日剩余次数未受影响");
  } catch (e: any) {
    Toast.error("重置失败：" + (e?.response?.data?.error || e?.message || "请稍后重试"));
  } finally {
    resetting.value = false;
  }
}

// ===== 卡池计数与空池原因（HALO-353） =====
const poolStats = reactive({
  signups: 0,
  sent: 0,
  pending: 0,
  consent: 0,
  eligible: 0,
  sentNoConsent: 0,
  consentNotSent: 0,
  emptyReason: "",
  poolRule: "",
});
const poolLoading = ref(false);
const backfilling = ref(false);
const showBackfillConfirm = ref(false);

async function fetchPoolStats(silent = false) {
  if (!silent) poolLoading.value = true;
  try {
    const { data } = await axiosInstance.get(`${BASE}/pool-stats`);
    if (data) Object.assign(poolStats, data);
  } catch (e: any) {
    if (!silent) {
      Toast.error("读取卡池诊断失败：" + (e?.response?.data?.error || e?.message || "请稍后重试"));
    }
  } finally {
    if (!silent) poolLoading.value = false;
  }
}

async function batchBackfillConsent() {
  if (backfilling.value) return;
  backfilling.value = true;
  try {
    const { data } = await axiosInstance.post(
      "/apis/goodnight.plugin.halo.run/v1alpha1/signups/-/exchange-consent/batch",
      { exchangeSelected: true, scope: "SENT" },
      { headers: { "Content-Type": "application/json" } }
    );
    showBackfillConfirm.value = false;
    Toast.success(`已补录同意 ${data?.updated ?? 0} 条（扫描已发信 ${data?.scanned ?? 0} 条，失败 ${data?.failed ?? 0} 条）`);
    await fetchPoolStats(true);
  } catch (e: any) {
    Toast.error("批量补录失败：" + (e?.response?.data?.message || e?.message || "请稍后重试"));
  } finally {
    backfilling.value = false;
  }
}

let timer: ReturnType<typeof setInterval> | null = null;
onMounted(() => {
  fetchStats();
  fetchPoolStats();
  fetchSettings();
  timer = setInterval(() => {
    if (autoRefresh.value && !document.hidden) {
      fetchStats(true);
      fetchPoolStats(true);
    }
  }, 8000);
});

onBeforeUnmount(() => {
  if (timer) clearInterval(timer);
  if (animRaf !== null) cancelAnimationFrame(animRaf);
});
</script>

<template>
  <div class="cf-admin">
    <div class="cf-titlebar">
      <h2>抽卡</h2>
      <p class="cf-sub">抽卡统计 <i>·</i> 抽卡设置 <i>·</i> 前台文案</p>
    </div>

    <!-- 顶部三统计卡：与晚安计划后台一致 -->
    <div class="cf-stats">
      <div class="cf-stat">
        <div class="cf-stat-icon cf-stat-purple">✦</div>
        <div class="cf-stat-body">
          <div class="cf-stat-num">{{ displayTotal.toLocaleString() }}</div>
          <div class="cf-stat-label">累计抽卡次数</div>
        </div>
      </div>
      <div class="cf-stat">
        <div class="cf-stat-icon cf-stat-orange">✓</div>
        <div class="cf-stat-body">
          <div class="cf-stat-num">{{ todayDrawCount.toLocaleString() }}</div>
          <div class="cf-stat-label">今日已记录抽卡</div>
        </div>
      </div>
      <div class="cf-stat">
        <div class="cf-stat-icon cf-stat-green">↺</div>
        <div class="cf-stat-body">
          <div class="cf-stat-num cf-stat-num--text">{{ serverAllowReset ? "已开启" : "已关闭" }}</div>
          <div class="cf-stat-label">前台「重置存档」当前状态</div>
        </div>
      </div>
    </div>

    <!-- 下划线标签页：与晚安计划后台一致 -->
    <div class="cf-tabs">
      <button :class="['cf-tab', { active: activeTab === 'stats' }]" type="button" @click="activeTab = 'stats'">统计与计数</button>
      <button :class="['cf-tab', { active: activeTab === 'settings' }]" type="button" @click="activeTab = 'settings'">
        设置 <span v-if="isDirty" class="cf-tab-badge">未保存</span>
      </button>
    </div>

    <!-- 统计与计数 -->
    <section v-show="activeTab === 'stats'" class="cf-panel">
      <div class="cf-toolbar">
        <div>
          <h3 class="cf-card-title" style="margin-bottom:4px">全站抽卡计数</h3>
          <p class="cf-help">一眼看清累计抽卡、今日抽卡与前台存档重置权限。</p>
        </div>
        <div class="cf-spacer"></div>
        <label class="cf-switch-line" style="margin-right:6px">
          <input v-model="autoRefresh" type="checkbox" />
          <span>每 8 秒自动刷新</span>
        </label>
        <VButton size="sm" :loading="statsLoading" @click="fetchStats(false)">刷新</VButton>
      </div>

      <div class="cf-overview-grid">
        <div class="cf-overview-card cf-counter-main">
          <span>累计用户抽卡总次数</span>
          <strong class="cf-big-number">{{ displayTotal.toLocaleString() }}</strong>
          <small>最后变动：{{ formatTime(updatedAt) }} · 保存在服务端，不受用户重置存档或清缓存影响</small>
        </div>
        <div class="cf-overview-card">
          <span>今日已记录抽卡</span>
          <strong>{{ todayDrawCount }}</strong>
          <small>北京时间当日 0 点重新计数</small>
        </div>
        <div class="cf-overview-card">
          <span>前台「重置存档」</span>
          <strong>{{ serverAllowReset ? "允许" : "禁止" }}</strong>
          <small>可在「设置 → 抽卡设置」中修改</small>
        </div>
      </div>

      <div class="cf-divider"></div>

      <!-- 卡池诊断与存量同意批量补录（HALO-353） -->
      <div class="cf-pool-card">
        <div class="cf-toolbar" style="margin-bottom:12px">
          <div>
            <h3 class="cf-card-title" style="margin-bottom:4px">公开交换卡池诊断</h3>
            <p class="cf-help">{{ poolStats.poolRule || "仅收录 status=SENT 且 exchangeSelected=true 且有寄语的报名" }}</p>
          </div>
          <div class="cf-spacer"></div>
          <VButton size="sm" :loading="poolLoading" @click="fetchPoolStats(false)">刷新卡池</VButton>
        </div>
        <div class="cf-pool-grid">
          <div class="cf-pool-item"><span>报名总数</span><strong>{{ poolStats.signups }}</strong></div>
          <div class="cf-pool-item"><span>已发信 SENT</span><strong>{{ poolStats.sent }}</strong></div>
          <div class="cf-pool-item"><span>待发信 PENDING</span><strong>{{ poolStats.pending }}</strong></div>
          <div class="cf-pool-item"><span>已同意交换</span><strong>{{ poolStats.consent }}</strong></div>
          <div class="cf-pool-item"><span>已发信未同意</span><strong>{{ poolStats.sentNoConsent }}</strong></div>
          <div class="cf-pool-item cf-pool-eligible"><span>实际入池</span><strong>{{ poolStats.eligible }}</strong></div>
        </div>
        <div v-if="poolStats.emptyReason" class="cf-pool-reason" role="status">
          空池原因：{{ poolStats.emptyReason }}
        </div>
        <div v-if="!showBackfillConfirm" class="cf-actions" style="margin-top:12px">
          <VButton size="sm" type="primary" :disabled="poolStats.sentNoConsent === 0"
            @click="showBackfillConfirm = true">批量补录已发信同意</VButton>
          <span class="cf-muted">把 status=SENT 且未同意的存量报名补录为同意交换（仅改同意字段，逐条写审计日志）</span>
        </div>
        <div v-else class="cf-confirm-box">
          <div class="cf-confirm-title">确认为已发信的 {{ poolStats.sentNoConsent }} 条报名补录「同意进入交换卡池」吗？</div>
          <div class="cf-confirm-desc">此操作仅将已发信报名的 exchangeSelected 置为 true，不修改邮箱、寄语或其它字段；每条变更都会写入审计日志。补录完成后前台刷新即可抽到真卡。</div>
          <div class="cf-actions" style="margin-top:12px">
            <VButton size="sm" type="primary" :loading="backfilling" @click="batchBackfillConsent">确认补录</VButton>
            <VButton size="sm" :disabled="backfilling" @click="showBackfillConfirm = false">取消</VButton>
          </div>
        </div>
      </div>

      <div class="cf-divider"></div>

      <div v-if="!showResetConfirm" class="cf-actions">
        <VButton size="sm" type="danger" @click="showResetConfirm = true">重置统计计数</VButton>
        <span class="cf-muted">仅把上方累计抽卡次数清零为 0，不清除用户今日已抽次数和各自图鉴</span>
      </div>
      <div v-else class="cf-confirm-box">
        <div class="cf-confirm-title">确认把累计抽卡计数清零为 0 吗？</div>
        <div class="cf-confirm-desc">此操作只重置累计统计数字，不会修改任何用户的今日剩余抽卡次数，也不会清空用户的图鉴存档。清零后无法找回旧计数。</div>
        <div class="cf-actions" style="margin-top:12px">
          <VButton size="sm" type="danger" :loading="resetting" @click="resetCounterNow">确认清零</VButton>
          <VButton size="sm" :disabled="resetting" @click="showResetConfirm = false">取消</VButton>
        </div>
      </div>

      <p class="cf-help" style="margin-top:16px">
        统计口径：每次拆包产生有效抽卡（未被每日限额拦截）时服务端累加 1；通过邮箱查询「抽自己的」专属信不计入。
        首次升级到带统计的版本时，会自动把今日已记录抽卡作为初始基数计入一次；手动清零后不会再自动回填。
      </p>
    </section>

    <!-- 设置：全部配置统一在这里保存 -->
    <section v-show="activeTab === 'settings'" class="cf-panel">
      <div class="cf-subtabs">
        <button :class="['cf-subtab', { active: settingsSubTab === 'basic' }]" type="button" @click="settingsSubTab = 'basic'">抽卡设置</button>
        <button :class="['cf-subtab', { active: settingsSubTab === 'copy' }]" type="button" @click="settingsSubTab = 'copy'">前台文案</button>
        <div class="cf-spacer"></div>
        <span v-if="isDirty" class="cf-dirty-tip">有未保存的修改</span>
        <VButton size="sm" type="primary" :loading="savingSettings" @click="saveAllSettings">保存设置</VButton>
      </div>

      <VLoading v-if="settingsLoading" />

      <div v-else class="cf-settings">
        <!-- 抽卡设置 -->
        <div v-show="settingsSubTab === 'basic'" class="cf-form-card">
          <h3 class="cf-card-title">抽卡与存档开关</h3>
          <div class="cf-switch-grid">
            <div class="cf-switch-cell">
              <div class="cf-switch-meta">
                <b>允许前台用户重置存档</b>
                <span>关闭后前台图鉴隐藏「重置存档」按钮</span>
              </div>
              <label class="cf-switch-line">
                <input v-model="form.allowResetArchive" type="checkbox" />
                <span :class="{ on: form.allowResetArchive }">{{ form.allowResetArchive ? "已开启" : "已关闭" }}</span>
              </label>
            </div>
            <div class="cf-switch-cell">
              <div class="cf-switch-meta">
                <b>允许重复抽到相同卡片</b>
                <span>关闭时优先抽未收录卡片，全部抽过后才可能重复</span>
              </div>
              <label class="cf-switch-line">
                <input v-model="form.allowDuplicates" type="checkbox" />
                <span :class="{ on: form.allowDuplicates }">{{ form.allowDuplicates ? "已开启" : "已关闭" }}</span>
              </label>
            </div>
          </div>

          <h3 class="cf-card-title cf-mt">次数与提示</h3>
          <div class="cf-two-col">
            <div class="cf-field-row">
              <label>每天可抽卡包次数</label>
              <input v-model.number="form.dailyDrawLimit" type="number" min="0" max="100000" class="cf-input cf-input--sm" />
              <span class="cf-help">填 0 表示不限制；默认每天 5 次。</span>
            </div>
            <div class="cf-field-row">
              <label>次数用尽提示文案</label>
              <input v-model="form.quotaExhaustedMessage" type="text" maxlength="200" class="cf-input" placeholder="今日抽卡次数已用完，明天再来吧。" />
              <span class="cf-help">用户当天抽卡次数用完后前台显示的提示。</span>
            </div>
          </div>

          <p class="cf-help" style="margin-top:8px">
            提示：开关与输入项修改后点击右上角「保存设置」生效，前台刷新页面后应用。用户手动重置存档只清空其自己浏览器里的记录，后台累计抽卡计数不受影响。
          </p>
        </div>

        <!-- 前台文案 -->
        <div v-show="settingsSubTab === 'copy'" class="cf-form-card">
          <div class="cf-toolbar" style="margin-bottom:6px">
            <div>
              <h3 class="cf-card-title" style="margin-bottom:4px">前台文案</h3>
              <p class="cf-help">自定义抽卡页各提示语、按钮与横幅文字；留空保存会自动使用默认文案。</p>
            </div>
            <div class="cf-spacer"></div>
            <VButton size="sm" @click="resetCopyDefaults">恢复默认文案</VButton>
          </div>
          <div class="cf-two-col" style="margin-top:16px">
            <div v-for="f in COPY_FIELDS" :key="f.key" class="cf-field-row">
              <label>{{ f.label }}</label>
              <input v-model="(form as any)[f.key]" type="text" maxlength="200" class="cf-input" :placeholder="DEFAULT_COPY[f.key]" />
            </div>
          </div>
          <p class="cf-help">修改后点击右上角「保存设置」，前台刷新页面后生效。</p>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.cf-admin { padding: 8px 26px 32px; max-width: 1232px; box-sizing: border-box; }
.cf-titlebar { margin-bottom: 20px; }
.cf-titlebar h2 { margin: 0; font-size: 23px; font-weight: 650; letter-spacing: .3px; color: #1f2937; }
.cf-sub { margin: 6px 0 0; color: #9a8fae; font-size: 12px; letter-spacing: .2px; }
.cf-sub i { font-style: normal; margin: 0 7px; color: #d3cbe0; }

.cf-stats { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; margin-bottom: 20px; }
.cf-stat { display: flex; align-items: center; gap: 15px; padding: 18px 20px; border-radius: 12px;
  min-height: 84px; box-sizing: border-box; background: linear-gradient(135deg, #faf7fd, #fff); border: 1px solid #efe9f6; }
.cf-stat-icon { flex: none; width: 44px; height: 44px; border-radius: 12px; display: flex;
  align-items: center; justify-content: center; font-size: 22px; color: #fff; }
.cf-stat-purple { background: linear-gradient(135deg, #8b6fb5, #6d4f96); }
.cf-stat-orange { background: linear-gradient(135deg, #e08a6a, #c96f52); }
.cf-stat-green { background: linear-gradient(135deg, #7c64a8, #5c4684); }
.cf-stat-body { min-width: 0; flex: 1; }
.cf-stat-num { font-size: 26px; font-weight: 700; color: #4a3a6a; line-height: 1.1; font-variant-numeric: tabular-nums; }
.cf-stat-num--text { font-size: 24px; }
.cf-stat-label { font-size: 12px; color: #9a8fae; margin-top: 4px; }

.cf-tabs { display: flex; gap: 4px; border-bottom: 1px solid #eae5f0; margin-bottom: 18px; }
.cf-tab { appearance: none; border: none; background: transparent; padding: 10px 18px; cursor: pointer;
  font: inherit; font-size: 14px; color: #8a7fa8; border-bottom: 2px solid transparent; }
.cf-tab.active { color: #6d4f96; font-weight: 600; border-bottom-color: #6d4f96; }
.cf-tab-badge { display: inline-block; margin-left: 6px; padding: 1px 7px; border-radius: 10px;
  background: #f0eaf7; color: #6d4f96; font-size: 12px; }

.cf-panel { background: #fff; border-radius: 12px; padding: 20px 22px; border: 1px solid #efe9f6; }
.cf-toolbar { display: flex; gap: 10px; align-items: center; margin-bottom: 16px; flex-wrap: wrap; }
.cf-spacer { flex: 1; }
.cf-card-title { margin: 0 0 16px; font-size: 15px; color: #4a3a6a; font-weight: 600; }
.cf-card-title.cf-mt { margin-top: 26px; }
.cf-help { margin: 0; color: #9a8fae; font-size: 12px; line-height: 1.6; }
.cf-muted { color: #9a8fae; font-size: 12px; }

.cf-overview-grid { display: grid; grid-template-columns: 1.3fr 1fr 1fr; gap: 14px; }
.cf-overview-card { display: flex; flex-direction: column; gap: 6px; padding: 18px 20px;
  border: 1px solid #e5dcf0; border-radius: 12px; background: #faf7fd; }
.cf-overview-card span { font-size: 12px; color: #8f8298; }
.cf-overview-card strong { font-size: 24px; color: #4a3a6a; }
.cf-overview-card small { font-size: 11px; color: #9a8fae; line-height: 1.5; }
.cf-counter-main strong.cf-big-number { font-size: 44px; font-weight: 750; color: #6d4f96; line-height: 1.15;
  font-variant-numeric: tabular-nums; letter-spacing: -.5px; }

.cf-pool-card { padding: 16px 18px; border: 1px solid #e5dcf0; border-radius: 12px; background: #faf8fe; }
.cf-pool-grid { display: grid; grid-template-columns: repeat(6, 1fr); gap: 10px; }
.cf-pool-item { display: flex; flex-direction: column; gap: 4px; padding: 10px 12px; border-radius: 8px;
  border: 1px solid #ece6f5; background: #fff; }
.cf-pool-item span { font-size: 11px; color: #8f8298; }
.cf-pool-item strong { font-size: 19px; color: #4a3a6a; font-variant-numeric: tabular-nums; }
.cf-pool-eligible { border-color: #bbf7d0; background: #f0fdf4; }
.cf-pool-reason { margin-top: 12px; padding: 10px 12px; border-radius: 8px; background: #fffbeb;
  border: 1px solid #fde68a; color: #92400e; font-size: 12px; line-height: 1.6; }
@media (max-width: 900px) { .cf-pool-grid { grid-template-columns: repeat(3, 1fr); } }

.cf-divider { height: 1px; background: #efe9f6; margin: 20px 0; }
.cf-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 12px; }
.cf-confirm-box { background: #fff7f7; border: 1px solid #fecaca; border-radius: 10px; padding: 14px 16px; }
.cf-confirm-title { font-size: 14px; font-weight: 600; color: #b91c1c; margin-bottom: 6px; }
.cf-confirm-desc { font-size: 12px; color: #7f1d1d; line-height: 1.7; }

.cf-subtabs { display: flex; align-items: center; gap: 8px; padding-bottom: 12px; margin-bottom: 18px;
  border-bottom: 1px solid #efe9f6; flex-wrap: wrap; }
.cf-subtab { appearance: none; border: none; background: #f5f1fa; padding: 7px 14px; border-radius: 8px;
  cursor: pointer; font: inherit; font-size: 13px; color: #7a6e94; }
.cf-subtab.active { background: #6d4f96; color: #fff; }
.cf-dirty-tip { font-size: 12px; color: #c96f52; }

.cf-settings { max-width: 100%; }
.cf-form-card { padding: 20px 22px; margin-bottom: 16px; border: 1px solid #efe9f6; border-radius: 12px;
  background: linear-gradient(180deg, #fdfbff, #fff); }
.cf-switch-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; margin-bottom: 18px; }
.cf-switch-cell { display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 13px 15px; border: 1px solid #ebe4f3; border-radius: 10px; background: #fcfaff; }
.cf-switch-meta { display: flex; flex-direction: column; gap: 3px; }
.cf-switch-meta b { font-size: 13px; color: #4a3a6a; font-weight: 600; }
.cf-switch-meta span { font-size: 11px; color: #a79bb9; }

.cf-field-row { display: flex; flex-direction: column; gap: 7px; margin-bottom: 16px; }
.cf-field-row > label:first-child { font-weight: 600; font-size: 13px; color: #6b5a80; }
.cf-input { font: inherit; font-size: 14px; padding: 8px 12px; border: 1px solid #ddd6e8;
  border-radius: 8px; background: #fff; color: #3b3450; outline: none; transition: border-color .15s; width: 100%; box-sizing: border-box; }
.cf-input:focus { border-color: #a98fc7; }
.cf-input--sm { max-width: 240px; }

.cf-switch-line { display: flex !important; align-items: center; gap: 7px; font-weight: 400 !important;
  font-size: 13px !important; color: #9a8fae !important; cursor: pointer; white-space: nowrap; }
.cf-switch-line input { width: 16px; height: 16px; accent-color: #6d4f96; margin: 0; }
.cf-switch-line span.on { color: #4a3a6a; font-weight: 600; }

.cf-two-col { display: grid; grid-template-columns: 1fr 1fr; gap: 0 16px; }

@media (max-width: 960px) {
  .cf-stats, .cf-overview-grid, .cf-switch-grid, .cf-two-col { grid-template-columns: 1fr; }
}
</style>
