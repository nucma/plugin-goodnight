<script lang="ts" setup>
import { computed, onMounted, ref, watch } from "vue";
import { VButton } from "@halo-dev/components";
import {
  deleteEvaluation,
  exportEvaluationsCsv,
  getEvaluationAnalytics,
  getEvaluationForm,
  listEvaluations,
  resetEvaluationForm,
  saveEvaluationForm,
  EVALUATION_FORM_PUBLIC_URL,
  type EvaluationAnalytics,
  type EvaluationFormConfig,
  type EvaluationItem,
  type RankItem,
} from "@/api/signups";

const emit = defineEmits<{ (e: "total-change", total: number): void }>();

const TEXT_LABELS: Record<string, string> = {
  kicker: "首屏顶部小字",
  heroLine1: "首屏主标题第一行",
  heroLine2: "首屏主标题第二行",
  heroLine3: "首屏主标题第三行",
  heroEn: "首屏英文短句",
  heroLead: "首屏引导语（可换行）",
  cardTag: "评价卡顶部英文标签",
  cardTitle: "评价卡主标题",
  cardSub: "评价卡副标题",
  progressDone: "进度后缀",
  q1Title: "01 题目",
  q1Hint: "01 说明",
  q2Title: "02 题目",
  q2Hint: "02 说明（自动跟随最多可选数）",
  q3Title: "03 题目",
  q3Hint: "03 说明",
  q3WordsLabel: "03 温度词小标题",
  q4Title: "04 题目",
  q4Hint: "04 说明",
  q4CommentLabel: "04 评语输入框标签",
  q4CommentPlaceholder: "04 评语占位提示",
  q4SignatureLabel: "04 署名标签",
  q4SignaturePlaceholder: "04 署名占位提示",
  q5Title: "05 题目",
  submitLabel: "提交按钮文字",
  resetLabel: "重填按钮文字",
  signoffHand: "页尾手写句",
  signoffEn: "页尾英文",
  receiptTag: "回执顶部标签",
  receiptTitle: "回执标题",
  receiptThanks: "回执感谢语",
  receiptDemoNote: "本地演示回执提示",
  formIncomplete: "未填完提示",
  tempPending: "未点星提示",
  maxMomentsHint: "超出瞬间上限提示（自动跟随上限）",
};

const section = ref<"data" | "form">("data");
const formCfg = ref<EvaluationFormConfig>();
const formTexts = ref<Record<string, string>>({});
const nightsText = ref("");
const momentsText = ref("");
const wordsText = ref("");
const starsText = ref("");
const nextText = ref("");
const formSaving = ref(false);
const formMessage = ref("");

const loading = ref(false);
const analytics = ref<EvaluationAnalytics>();
const items = ref<EvaluationItem[]>([]);
const total = ref(0);
const page = ref(1);
const size = 15;
const keyword = ref("");
const night = ref("");
const rating = ref("");
const next = ref("");
const sort = ref("newest");
const detail = ref<EvaluationItem | null>(null);
const error = ref("");

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size)));

function pct(a: number, b: number): number {
  return b ? Math.round((a * 1000) / b) / 10 : 0;
}
function n(v: unknown): number {
  return Number(v || 0);
}

async function loadAnalytics() {
  try {
    analytics.value = await getEvaluationAnalytics();
    emit("total-change", analytics.value.total);
  } catch (e) {
    error.value = "评价分析读取失败：" + (e as Error).message;
  }
}

async function loadList() {
  loading.value = true;
  try {
    const res = await listEvaluations({
      page: page.value,
      size,
      q: keyword.value.trim(),
      night: night.value,
      rating: rating.value,
      next: next.value,
      sort: sort.value,
    });
    total.value = res.total;
    items.value = res.items || [];
    if (page.value > totalPages.value) {
      page.value = totalPages.value;
      return loadList();
    }
  } catch (e) {
    error.value = "评价明细读取失败：" + (e as Error).message;
  } finally {
    loading.value = false;
  }
}

async function refresh() {
  error.value = "";
  await Promise.all([loadAnalytics(), loadList()]);
}

async function doExport() {
  try {
    await exportEvaluationsCsv();
  } catch (e) {
    error.value = "导出失败：" + (e as Error).message;
  }
}

async function doDelete(item: EvaluationItem) {
  if (!window.confirm("确定删除这条评价吗？删除后综合分数分析会同步更新。")) return;
  try {
    await deleteEvaluation(item.id);
    await refresh();
  } catch (e) {
    error.value = "删除失败：" + (e as Error).message;
  }
}

function maxCount(rows: RankItem[]): number {
  return Math.max(1, ...rows.map((r) => n(r.count)));
}

watch([night, rating, next, sort], () => {
  page.value = 1;
  loadList();
});
let timer: number | undefined;
watch(keyword, () => {
  if (timer) window.clearTimeout(timer);
  timer = window.setTimeout(() => {
    page.value = 1;
    loadList();
  }, 250);
});

function fillForm(cfg: EvaluationFormConfig) {
  formCfg.value = cfg;
  formTexts.value = { ...(cfg.texts || {}) };
  nightsText.value = (cfg.nights || [])
    .map((n) => [n.name, n.shortName, n.line1, n.line2].join("|"))
    .join("\n");
  momentsText.value = (cfg.moments || []).join("\n");
  wordsText.value = (cfg.words || []).join("\n");
  starsText.value = (cfg.starLabels || []).slice(1, 6).join("|");
  nextText.value = (cfg.nextOptions || [])
    .map((n) => [n.label, n.subtitle, n.score].join("|"))
    .join("\n");
}

async function loadForm() {
  try {
    fillForm(await getEvaluationForm());
  } catch (e) {
    error.value = "表单配置读取失败：" + (e as Error).message;
  }
}

function buildForm(): EvaluationFormConfig {
  const base = formCfg.value;
  const lines = (text: string) =>
    text.split(/\r?\n/).map((s) => s.trim()).filter(Boolean);
  return {
    texts: { ...formTexts.value },
    nights: lines(nightsText.value).map((line) => {
      const p = line.split("|");
      return { name: p[0] || "", shortName: p[1] || "", line1: p[2] || "", line2: p[3] || "" };
    }),
    moments: lines(momentsText.value),
    words: lines(wordsText.value),
    starLabels: ["", ...starsText.value.split("|").map((s) => s.trim()).filter(Boolean)],
    nextOptions: lines(nextText.value).map((line) => {
      const p = line.split("|");
      return { label: p[0] || "", subtitle: p[1] || "", score: Number(p[2]) || 0 };
    }),
    maxMoments: Number(base?.maxMoments) || 3,
    maxWords: Number(base?.maxWords) || 2,
    commentMaxLength: Number(base?.commentMaxLength) || 240,
  };
}

async function doSaveForm() {
  formSaving.value = true;
  formMessage.value = "";
  try {
    fillForm(await saveEvaluationForm(buildForm()));
    formMessage.value = "已保存，前台表单刷新后立即生效";
  } catch (e) {
    formMessage.value = "保存失败：" + (e as Error).message;
  } finally {
    formSaving.value = false;
  }
}

async function doResetForm() {
  if (!window.confirm("确定恢复默认表单文案与标签吗？当前自定义内容会被覆盖。")) return;
  formSaving.value = true;
  formMessage.value = "";
  try {
    fillForm(await resetEvaluationForm());
    formMessage.value = "已恢复默认配置";
  } catch (e) {
    formMessage.value = "恢复失败：" + (e as Error).message;
  } finally {
    formSaving.value = false;
  }
}

function copyFormUrl() {
  const url = window.location.origin + EVALUATION_FORM_PUBLIC_URL;
  if (navigator.clipboard?.writeText) {
    navigator.clipboard.writeText(url).then(
      () => { formMessage.value = "已复制表单网址：" + url; },
      () => { formMessage.value = "表单网址：" + url; }
    );
  } else {
    formMessage.value = "表单网址：" + url;
  }
}

watch(section, (s) => {
  if (s === "form" && !formCfg.value) loadForm();
});

onMounted(() => {
  refresh();
  loadForm();
});
</script>

<template>
  <div class="ev-wrap">
    <div class="ev-toolbar">
      <div>
        <h3 class="ev-title">活动评价 · 综合分数分析</h3>
        <p class="ev-help">第五晚「新生」活动评价数据，服务端按星级、意愿、瞬间、词语与评语长度综合计分（满分 100）。</p>
      </div>
      <div class="ev-actions">
        <VButton size="sm" :loading="loading" @click="refresh">刷新</VButton>
        <VButton size="sm" @click="doExport">导出 CSV</VButton>
      </div>
    </div>

    <div class="ev-subtabs">
      <button :class="['ev-subtab', { active: section === 'data' }]" @click="section = 'data'">分数分析与评价数据</button>
      <button :class="['ev-subtab', { active: section === 'form' }]" @click="section = 'form'">表单配置（改字 / 增删标签）</button>
      <span class="ev-spacer"></span>
      <a class="ev-form-link" :href="EVALUATION_FORM_PUBLIC_URL" target="_blank" rel="noopener">↗ 打开评价表单</a>
      <button class="ev-link" @click="copyFormUrl">复制表单网址</button>
    </div>

    <p v-if="error" class="ev-error">{{ error }}</p>

    <div v-show="section === 'data'">
    <div v-if="analytics" class="ev-kpis">
      <div class="ev-kpi">
        <span>收集评价</span>
        <strong>{{ analytics.total }}<em> 份</em></strong>
        <small>最新一份提交后自动汇总</small>
      </div>
      <div class="ev-kpi">
        <span>平均综合分数</span>
        <strong>{{ analytics.avgComposite }}<em> / 100</em></strong>
        <small>温暖满分占比 {{ analytics.bands?.[0]?.pct || 0 }}%</small>
      </div>
      <div class="ev-kpi">
        <span>平均温度星级</span>
        <strong>{{ analytics.avgRating }}<em> / 5 星</em></strong>
        <small>5 星占比 {{ analytics.ratingDist?.[0]?.pct || 0 }}%</small>
      </div>
      <div class="ev-kpi">
        <span>愿意再来</span>
        <strong>{{ analytics.nextRank?.[0]?.pct || 0 }}<em>%</em></strong>
        <small>选「一定来」的占比</small>
      </div>
    </div>

    <div v-if="analytics" class="ev-grid-2">
      <div class="ev-card">
        <h4 class="ev-card-title">综合分数画像</h4>
        <div class="ev-score-row">
          <div class="ev-gauge" :style="{ '--pct': analytics.avgComposite }">
            <div class="ev-gauge-inner">
              <b>{{ analytics.avgComposite }}</b>
              <span>综合分 / 100</span>
            </div>
          </div>
          <div class="ev-bars">
            <div v-for="b in analytics.bands || []" :key="b.name" class="ev-bar-row">
              <span class="ev-bar-name">{{ b.name }}</span>
              <span class="ev-bar-track"><i :style="{ width: b.pct + '%' }" class="ev-bar-fill gold"></i></span>
              <span class="ev-bar-num">{{ b.count }} 份 · {{ b.pct }}%</span>
            </div>
          </div>
        </div>
        <div class="ev-formula">
          分项均分（满分 100）：星级 {{ analytics.scoreParts?.rating || 0 }}/60 · 意愿
          {{ analytics.scoreParts?.next || 0 }}/20 · 瞬间 {{ analytics.scoreParts?.moments || 0 }}/10 · 词
          {{ analytics.scoreParts?.words || 0 }}/5 · 评语 {{ analytics.scoreParts?.comment || 0 }}/5
        </div>
      </div>

      <div class="ev-card">
        <h4 class="ev-card-title">温度星级分布</h4>
        <div v-for="r in analytics.ratingDist || []" :key="r.name" class="ev-bar-row">
          <span class="ev-bar-name">{{ r.name }}</span>
          <span class="ev-bar-track"><i :style="{ width: pct(r.count, analytics.total) + '%' }" class="ev-bar-fill"></i></span>
          <span class="ev-bar-num">{{ r.count }} 份 · {{ r.pct }}%</span>
        </div>
        <h4 class="ev-card-title" style="margin-top: 20px">下一个五晚意愿</h4>
        <div v-for="r in analytics.nextRank || []" :key="r.name" class="ev-bar-row">
          <span class="ev-bar-name">{{ r.name }}</span>
          <span class="ev-bar-track"><i :style="{ width: r.pct + '%' }" class="ev-bar-fill gold"></i></span>
          <span class="ev-bar-num">{{ r.count }} 份 · {{ r.pct }}%</span>
        </div>
      </div>
    </div>

    <div v-if="analytics" class="ev-grid-3">
      <div class="ev-card">
        <h4 class="ev-card-title">最舍不得的五晚</h4>
        <div v-for="(r, i) in analytics.nightRank || []" :key="r.name" class="ev-bar-row">
          <span class="ev-bar-name">{{ i + 1 }}. {{ r.name }}</span>
          <span class="ev-bar-track"><i :style="{ width: pct(r.count, maxCount(analytics.nightRank || [])) + '%' }" class="ev-bar-fill"></i></span>
          <span class="ev-bar-num">{{ r.count }} 份</span>
        </div>
      </div>
      <div class="ev-card">
        <h4 class="ev-card-title">被接住的瞬间 TOP</h4>
        <div v-for="(r, i) in (analytics.momentsRank || []).slice(0, 6)" :key="r.name" class="ev-bar-row">
          <span class="ev-bar-name">{{ i + 1 }}. {{ r.name }}</span>
          <span class="ev-bar-track"><i :style="{ width: pct(r.count, maxCount(analytics.momentsRank || [])) + '%' }" class="ev-bar-fill"></i></span>
          <span class="ev-bar-num">{{ r.count }} 份</span>
        </div>
        <p v-if="!(analytics.momentsRank || []).length" class="ev-empty">暂无数据</p>
      </div>
      <div class="ev-card">
        <h4 class="ev-card-title">形容这五晚的词</h4>
        <div v-for="(r, i) in (analytics.wordsRank || []).slice(0, 6)" :key="r.name" class="ev-bar-row">
          <span class="ev-bar-name">{{ i + 1 }}. {{ r.name }}</span>
          <span class="ev-bar-track"><i :style="{ width: pct(r.count, maxCount(analytics.wordsRank || [])) + '%' }" class="ev-bar-fill"></i></span>
          <span class="ev-bar-num">{{ r.count }} 份</span>
        </div>
        <p v-if="!(analytics.wordsRank || []).length" class="ev-empty">暂无数据</p>
      </div>
    </div>

    <div v-if="analytics" class="ev-grid-2">
      <div class="ev-card">
        <h4 class="ev-card-title">每日提交趋势</h4>
        <div class="ev-trend">
          <div v-for="d in (analytics.dailyTrend || []).slice(-14)" :key="d.date" class="ev-trend-col">
            <small>{{ d.count }}</small>
            <i :style="{ height: Math.max(4, Math.round((d.count / Math.max(1, ...(analytics.dailyTrend || []).map((x) => x.count))) * 86)) + 'px' }"></i>
            <small>{{ d.date.slice(5) }}</small>
          </div>
        </div>
        <p v-if="!(analytics.dailyTrend || []).length" class="ev-empty">暂无数据</p>
      </div>
      <div class="ev-card">
        <h4 class="ev-card-title">最新评价摘选</h4>
        <div v-for="(r, i) in (analytics.recentComments || []).slice(0, 6)" :key="i" class="ev-recent">
          <div class="ev-recent-meta">{{ r.createdAt }} · {{ r.signature || "匿名" }} · <span class="ev-pill">{{ r.compositeScore }} 分</span></div>
          <div>{{ r.comment.length > 72 ? r.comment.slice(0, 72) + "…" : r.comment }}</div>
        </div>
        <p v-if="!(analytics.recentComments || []).length" class="ev-empty">暂无评价</p>
      </div>
    </div>

    <div class="ev-card">
      <h4 class="ev-card-title">大家填写的数据</h4>
      <div class="ev-filters">
        <input v-model="keyword" class="ev-search" type="search" placeholder="搜索评语或署名…" />
        <select v-model="night">
          <option value="">全部夜晚</option>
          <option>第一晚 · 告别</option>
          <option>第二晚 · 陪伴</option>
          <option>第三晚 · 想念</option>
          <option>第四晚 · 勇气</option>
          <option>第五晚 · 新生</option>
        </select>
        <select v-model="rating">
          <option value="">全部星级</option>
          <option value="5">5 星</option>
          <option value="4">4 星</option>
          <option value="3">3 星</option>
          <option value="2">2 星</option>
          <option value="1">1 星</option>
        </select>
        <select v-model="next">
          <option value="">全部意愿</option>
          <option>一定来</option>
          <option>看心情</option>
          <option>先道别</option>
        </select>
        <select v-model="sort">
          <option value="newest">最新提交</option>
          <option value="scoreDesc">综合分高→低</option>
          <option value="scoreAsc">综合分低→高</option>
          <option value="ratingDesc">星级高→低</option>
        </select>
      </div>
      <div class="ev-table-wrap">
        <table class="ev-table">
          <thead>
            <tr>
              <th>提交时间</th>
              <th>署名</th>
              <th>最舍不得</th>
              <th>温度</th>
              <th>综合分</th>
              <th>下一个五晚</th>
              <th>文字评价</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in items" :key="item.id">
              <td style="white-space: nowrap">{{ item.createdAt }}</td>
              <td>{{ item.signature || "匿名" }}</td>
              <td>{{ item.night }}</td>
              <td><span class="ev-stars">★</span>{{ item.rating }}</td>
              <td><span class="ev-pill">{{ item.compositeScore }}</span></td>
              <td>{{ item.next }}</td>
              <td class="ev-comment">{{ item.comment.length > 90 ? item.comment.slice(0, 90) + "…" : item.comment }}</td>
              <td style="white-space: nowrap">
                <button class="ev-link" @click="detail = item">详情</button>
                <button class="ev-link ev-danger" @click="doDelete(item)">删除</button>
              </td>
            </tr>
            <tr v-if="!items.length">
              <td colspan="8" class="ev-empty">暂无符合条件的评价</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="ev-pager">
        <span>共 {{ total }} 份 · 第 {{ page }} / {{ totalPages }} 页</span>
        <div>
          <VButton size="xs" :disabled="page <= 1" @click="page--; loadList()">上一页</VButton>
          <VButton size="xs" style="margin-left: 6px" :disabled="page >= totalPages" @click="page++; loadList()">下一页</VButton>
        </div>
      </div>
    </div>
    </div>

    <!-- 表单配置：改字、增减标签，保存后公开表单立即生效 -->
    <div v-if="section === 'form' && formCfg" class="ev-form-config">
      <div class="ev-config-bar">
        <div>
          <h4 class="ev-card-title">表单文案与标签</h4>
          <p class="ev-help">修改后点「保存配置」，前台表单刷新即生效；服务端校验与计分同步使用这里的选项。</p>
        </div>
        <div class="ev-actions">
          <VButton size="sm" :loading="formSaving" @click="doSaveForm">保存配置</VButton>
          <VButton size="sm" :loading="formSaving" @click="doResetForm">恢复默认</VButton>
        </div>
      </div>
      <p v-if="formMessage" class="ev-ok-text">{{ formMessage }}</p>

      <div class="ev-card ev-config-card">
        <h4 class="ev-card-title">页面与题目文字</h4>
        <div class="ev-text-grid">
          <label v-for="(label, key) in TEXT_LABELS" :key="key" class="ev-field">
            <span>{{ label }} <em>{{ key }}</em></span>
            <textarea
              v-if="key === 'heroLead' || key === 'q4CommentPlaceholder'"
              v-model="formTexts[key]"
              rows="2"
            ></textarea>
            <input v-else v-model="formTexts[key]" type="text" />
          </label>
        </div>
      </div>

      <div class="ev-card ev-config-card">
        <h4 class="ev-card-title">五晚选项（每行一项：正式名|简称|第一行手写|第二行手写）</h4>
        <textarea v-model="nightsText" rows="5" class="ev-wide"></textarea>
        <p class="ev-help">例如：第一晚 · 告别|告别|是苦是乐|都要过去了。可增删行，最多 12 项。</p>
      </div>

      <div class="ev-grid-2">
        <div class="ev-card ev-config-card">
          <h4 class="ev-card-title">被接住的瞬间（每行一个标签）</h4>
          <textarea v-model="momentsText" rows="8"></textarea>
          <label class="ev-inline-field">最多可选 <input v-model.number="formCfg.maxMoments" type="number" min="1" max="5" /> 个</label>
        </div>
        <div class="ev-card ev-config-card">
          <h4 class="ev-card-title">温度词（每行一个标签）</h4>
          <textarea v-model="wordsText" rows="8"></textarea>
          <label class="ev-inline-field">最多可选 <input v-model.number="formCfg.maxWords" type="number" min="1" max="5" /> 个</label>
          <label class="ev-inline-field">评语上限 <input v-model.number="formCfg.commentMaxLength" type="number" min="20" max="1000" /> 字</label>
        </div>
      </div>

      <div class="ev-grid-2">
        <div class="ev-card ev-config-card">
          <h4 class="ev-card-title">星级名称（1–5 星，用 | 分隔）</h4>
          <input v-model="starsText" type="text" class="ev-wide" />
          <p class="ev-help">例如：微光|温和|刚刚好|暖烘烘|滚烫</p>
        </div>
        <div class="ev-card ev-config-card">
          <h4 class="ev-card-title">下一个五晚意愿（每行：标签|副标题|分值）</h4>
          <textarea v-model="nextText" rows="3"></textarea>
          <p class="ev-help">分值最高 20；例：一定来|还想再收五封信|20。可增删行。</p>
        </div>
      </div>
    </div>

    <div v-if="detail" class="ev-modal-mask" @click.self="detail = null">
      <div class="ev-modal">
        <div class="ev-modal-head">
          <h3>评价详情</h3>
          <button class="ev-modal-x" @click="detail = null">×</button>
        </div>
        <dl class="ev-dl">
          <dt>提交时间</dt><dd>{{ detail.createdAt }}</dd>
          <dt>署名</dt><dd>{{ detail.signature || "匿名" }}</dd>
          <dt>最舍不得</dt><dd>{{ detail.night }}</dd>
          <dt>温度星级</dt><dd><span class="ev-stars">★</span> {{ detail.rating }} / 5</dd>
          <dt>接住的瞬间</dt><dd><span v-for="m in detail.moments" :key="m" class="ev-tag">{{ m }}</span></dd>
          <dt>温度词</dt><dd><span v-for="w in detail.words" :key="w" class="ev-tag">{{ w }}</span></dd>
          <dt>下一个五晚</dt><dd>{{ detail.next }}</dd>
          <dt>综合分数</dt><dd><span class="ev-pill">{{ detail.compositeScore }} / 100</span></dd>
          <dt>来源</dt><dd>{{ [detail.province, detail.city, detail.ip].filter(Boolean).join(" · ") || "未知" }}</dd>
        </dl>
        <blockquote class="ev-quote">{{ detail.comment }}</blockquote>
        <div class="ev-formula" v-if="detail.scoreParts">
          分项：星级 {{ detail.scoreParts.rating }}/60 · 意愿 {{ detail.scoreParts.next }}/20 · 瞬间
          {{ detail.scoreParts.moments }}/10 · 词 {{ detail.scoreParts.words }}/5 · 评语
          {{ detail.scoreParts.comment }}/5
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ev-wrap { color: #4a3a6a; }
.ev-subtabs { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 14px; padding-bottom: 10px; border-bottom: 1px solid #ece4f7; }
.ev-subtab { border: 1px solid #e7def1; background: #faf8fd; color: #6e5f88; border-radius: 999px; padding: 6px 14px; font-size: 12.5px; font-weight: 600; cursor: pointer; }
.ev-subtab.active { background: #6d4f96; border-color: #6d4f96; color: #fff; }
.ev-spacer { flex: 1; }
.ev-form-link { font-size: 12.5px; color: #6d4f96; font-weight: 600; text-decoration: none; }
.ev-form-link:hover { text-decoration: underline; }
.ev-config-bar { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
.ev-config-card { margin-bottom: 14px; }
.ev-config-card textarea, .ev-config-card input[type="text"], .ev-config-card input[type="number"] {
  width: 100%; box-sizing: border-box; padding: 7px 10px; border: 1px solid #e7e0f0; border-radius: 8px;
  background: #fffdfd; color: #4a3a6a; font-size: 12.5px; line-height: 1.5; font-family: inherit;
}
.ev-config-card textarea { resize: vertical; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.ev-wide { display: block; }
.ev-text-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px 14px; }
.ev-field { display: flex; flex-direction: column; gap: 4px; font-size: 12px; color: #6d5f86; }
.ev-field em { font-style: normal; color: #b4a9c4; font-size: 10.5px; }
.ev-inline-field { display: inline-flex; align-items: center; gap: 6px; margin-top: 8px; margin-right: 14px; font-size: 12px; color: #6d5f86; }
.ev-inline-field input { width: 72px !important; }
.ev-toolbar { display: flex; align-items: flex-start; justify-content: space-between; gap: 14px; flex-wrap: wrap; margin-bottom: 14px; }
.ev-title { margin: 0; font-size: 16px; font-weight: 650; }
.ev-help { margin: 4px 0 0; font-size: 12px; color: #9a8fae; }
.ev-actions { display: flex; gap: 8px; }
.ev-error { color: #c9483a; font-size: 12px; background: #fff5f4; border: 1px solid #f3d4d0; border-radius: 8px; padding: 8px 12px; }
.ev-kpis { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; margin-bottom: 14px; }
.ev-kpi { background: linear-gradient(135deg, #faf7fd, #fff); border: 1px solid #efe9f6; border-radius: 12px; padding: 15px 17px; }
.ev-kpi span { display: block; font-size: 12px; color: #9a8fae; }
.ev-kpi strong { display: block; font-size: 26px; line-height: 1.25; margin-top: 5px; color: #4a3a6a; }
.ev-kpi em { font-style: normal; font-size: 12px; font-weight: 500; color: #9a8fae; }
.ev-kpi small { display: block; font-size: 11px; color: #8b70b3; margin-top: 3px; }
.ev-grid-2 { display: grid; grid-template-columns: 1.1fr .9fr; gap: 14px; margin-bottom: 14px; }
.ev-grid-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 14px; margin-bottom: 14px; }
.ev-card { background: #fff; border: 1px solid #efe9f6; border-radius: 12px; padding: 16px 18px; }
.ev-card-title { margin: 0 0 12px; font-size: 13.5px; font-weight: 650; color: #4a3a6a; display: flex; align-items: center; gap: 7px; }
.ev-card-title::before { content: ""; width: 3px; height: 13px; border-radius: 2px; background: #8b6fb5; }
.ev-score-row { display: flex; align-items: center; gap: 18px; flex-wrap: wrap; }
.ev-gauge { width: 98px; height: 98px; border-radius: 50%; flex: none; display: grid; place-items: center;
  background: conic-gradient(#8b6fb5 calc(var(--pct, 0) * 1%), #efe9f6 0); }
.ev-gauge-inner { width: 78px; height: 78px; border-radius: 50%; background: #fff; display: flex; flex-direction: column; align-items: center; justify-content: center; }
.ev-gauge-inner b { font-size: 23px; line-height: 1.1; }
.ev-gauge-inner span { font-size: 10px; color: #9a8fae; }
.ev-bars { flex: 1; min-width: 200px; }
.ev-bar-row { display: flex; align-items: center; gap: 9px; margin: 7px 0; font-size: 12px; }
.ev-bar-name { width: 108px; flex: none; color: #8a7fa8; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ev-bar-track { flex: 1; height: 7px; border-radius: 99px; background: #f0eaf6; overflow: hidden; }
.ev-bar-fill { display: block; height: 100%; border-radius: 99px; background: #8b6fb5; transition: width .3s; }
.ev-bar-fill.gold { background: linear-gradient(90deg, #e5a845, #d97e5b); }
.ev-bar-num { width: 82px; flex: none; text-align: right; font-variant-numeric: tabular-nums; }
.ev-formula { font-size: 11px; color: #9a8fae; margin-top: 12px; padding-top: 9px; border-top: 1px dashed #eae3f2; }
.ev-trend { display: flex; align-items: flex-end; gap: 6px; height: 120px; padding-top: 8px; }
.ev-trend-col { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: flex-end; height: 100%; gap: 3px; }
.ev-trend-col i { width: 100%; max-width: 30px; min-height: 3px; border-radius: 4px 4px 0 0; background: linear-gradient(180deg, #a88ad4, #7c5da9); }
.ev-trend-col small { font-size: 10px; color: #9a8fae; }
.ev-recent { padding: 7px 0; border-bottom: 1px dashed #efe9f6; font-size: 12.5px; }
.ev-recent:last-child { border-bottom: 0; }
.ev-recent-meta { font-size: 11px; color: #9a8fae; margin-bottom: 3px; }
.ev-pill { display: inline-block; padding: 1px 8px; border-radius: 99px; background: #f3edfa; color: #6d4f96; font-weight: 650; font-size: 11.5px; }
.ev-filters { display: flex; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.ev-filters input, .ev-filters select { height: 32px; padding: 0 10px; border: 1px solid #e7e0f0; border-radius: 8px; background: #fff; font-size: 12.5px; color: #4a3a6a; }
.ev-search { flex: 1; min-width: 180px; }
.ev-table-wrap { overflow-x: auto; }
.ev-table { width: 100%; border-collapse: collapse; font-size: 12.5px; }
.ev-table th, .ev-table td { text-align: left; padding: 9px 8px; border-bottom: 1px solid #f1ecf7; vertical-align: top; }
.ev-table th { font-size: 11px; color: #9a8fae; font-weight: 600; white-space: nowrap; }
.ev-comment { max-width: 340px; line-height: 1.55; }
.ev-stars { color: #e5a845; margin-right: 3px; }
.ev-link { border: 0; background: none; color: #6d4f96; cursor: pointer; font-size: 12px; padding: 0 3px; }
.ev-link:hover { text-decoration: underline; }
.ev-danger { color: #c9483a; }
.ev-pager { display: flex; align-items: center; justify-content: space-between; margin-top: 12px; font-size: 12px; color: #9a8fae; }
.ev-empty { text-align: center; color: #9a8fae; padding: 18px 0; font-size: 12px; }
.ev-modal-mask { position: fixed; inset: 0; z-index: 1000; display: flex; align-items: center; justify-content: center; padding: 20px; background: rgba(30,22,45,.45); }
.ev-modal { width: 100%; max-width: 560px; max-height: 88vh; overflow: auto; padding: 22px 24px; border: 1px solid #e5dcf0; border-radius: 14px; background: #fff; box-shadow: 0 24px 70px rgba(40,25,70,.28); }
.ev-modal-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; }
.ev-modal-head h3 { margin: 0; font-size: 16px; }
.ev-modal-x { width: 28px; height: 28px; border: 0; border-radius: 50%; background: #f4eefb; color: #8f8298; font-size: 18px; cursor: pointer; }
.ev-dl { display: grid; grid-template-columns: 86px 1fr; gap: 7px 12px; font-size: 13px; margin: 0; }
.ev-dl dt { color: #9a8fae; }
.ev-dl dd { margin: 0; }
.ev-tag { display: inline-block; padding: 2px 8px; border-radius: 99px; background: #f5f0fa; color: #6d4f96; font-size: 11px; margin: 0 4px 4px 0; }
.ev-quote { background: #faf7fd; border-left: 3px solid #8b6fb5; border-radius: 0 8px 8px 0; padding: 11px 14px; font-size: 13.5px; line-height: 1.8; margin: 14px 0; }
@media (max-width: 980px) { .ev-kpis { grid-template-columns: repeat(2, minmax(0, 1fr)); } .ev-grid-2, .ev-grid-3 { grid-template-columns: 1fr; } }
</style>
