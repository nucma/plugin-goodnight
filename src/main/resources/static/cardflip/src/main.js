import { PACK_BRAND, PACK_THEMES, RARITY_META, MASCOT_CONFIG, CARD_POOL, PACKS, POOL_EMPTY, POOL_EMPTY_REASON, deviceId, loadDrawState, recordDraw } from './cards-config.js';
import { CARD_PALETTE_POOL } from './goodnight-content.js';
import { createSoundController } from './sound.js';
// 全站 header 改由主题模板渲染（page_cardflip.html 套 modules/layout），
// 插件不再注入 header、不再自带 header 样式 —— 与 goodnight 的做法一致。

const CARD_BY_ID = new Map(CARD_POOL.map((c) => [c.id, c]));
// 已解锁数：只统计当前卡池内的 id
function countOwnedInPool() {
  let n = 0;
  for (const id of Object.keys(binderState.owned)) {
    if (CARD_BY_ID.has(id)) n += 1;
  }
  return n;
}
let activePack = null; // 当前在首页选中的卡包
const packGallery = document.getElementById('packGallery');
const packGrid = document.getElementById('packGrid');
const galleryTotal = document.getElementById('galleryTotal');
const backToGalleryBtn = document.getElementById('backBtn');
const packFan = document.getElementById('packFan');
const fanCaption = document.getElementById('fanCaption');
const fanPrevBtn = document.getElementById('fanPrev');
const fanNextBtn = document.getElementById('fanNext');
const FAN_COUNT_DESKTOP = 22; // 桌面端半圆弧上的卡包数
const FAN_COUNT_NARROW = 34; // 手机端卡包数：窄屏要更密才铺得出「两端出屏的大扇子」
let fanOffset = 0; // 阵列滚动偏移（单位：张）
let fanTarget = 0; // 目标偏移，便于平滑吸附
let fanItems = [];
let fanIntroT = 1; // 首屏入场进度：0 = 卡包还没亮起，1 = 全部就位
let fanIntroRaf = 0;
let fanRevealT = 1; // 入场淡入进度（按槽位从左到右依次亮起）
let fanHoverId = ''; // 当前被指向的卡包 id（抽出动效）
const fanHoverPull = new Map(); // 每张卡包的抽出进度 0~1（做缓动过渡）
let fanAutoRotate = true; // 首屏卡包常驻自转（转盘感）
let fanHoverStop = false; // 鼠标悬停在卡包上时暂停自转
let fanRotateRaf = 0;

const $ = (sel) => document.querySelector(sel);
const clamp = (v, min, max) => Math.min(max, Math.max(min, v));
const rand = (min, max) => min + Math.random() * (max - min);
const pickOne = (arr) => arr[Math.floor(Math.random() * arr.length)];
const easeOutCubic = (t) => 1 - Math.pow(1 - t, 3);

const stageEl = $('#stage');
const scene = $('#scene');
const pack = $('#pack');
const packAura = $('#packAura');
const tearFlap = $('#tearFlap');
const grabZone = $('#grabZone');
const groundShadow = $('#groundShadow');
const flipAllBtn = $('#flipAllBtn');
const againBtn = $('#againBtn');
const controlConsole = $('#controlConsole');
const muteBtn = $('#muteBtn');
// 暗夜切换已移除：统一由全站 header 控制，cardflip 不再自带日/夜切换
const gestureHint = $('#gestureHint');
const zoomHint = $('#zoomHint');
const liveStatus = $('#liveStatus');
const lightJet = $('#lightJet');
const jetAnchor = $('#jetAnchor');
const confettiCanvas = $('#confettiCanvas');
const ctx2d = confettiCanvas.getContext('2d');

const binderBtn = $('#binderBtn');
const binderCountEl = $('#binderCount');
const pullBanner = $('#pullBanner');
const bannerKicker = $('#bannerKicker');
const bannerTitle = $('#bannerTitle');

const binderModal = $('#binderModal');
const binderBackdrop = $('#binderBackdrop');
const binderGrid = $('#binderGrid');
const binderStatsText = $('#binderStatsText');
const closeBinderBtn = $('#closeBinderBtn');
const resetBinderBtn = $('#resetBinderBtn');

const pouchFaces = [...pack.querySelectorAll(':scope > .pouch-face')];
const bodyLip = $('#bodyLip');
const editionTag = $('#editionTag');
const mascotSlot = $('#mascotSlot');
const tearLabel = $('#tearLabel');

// 初始化品牌文案（已删除的元素不再赋值，避免 null 报错）
const _setTxt = (sel, txt) => { const el = $(sel); if (el) el.textContent = txt; };
_setTxt('#brandLogo', PACK_BRAND.logo);
_setTxt('#backLogo', PACK_BRAND.logo);
_setTxt('#tearLabel', PACK_BRAND.tearHint);
_setTxt('#footLeft', PACK_BRAND.footerLeft);
_setTxt('#footRight', PACK_BRAND.footerRight);
_setTxt('#microSpec', PACK_BRAND.microSpec);
const _backBlurbEl = $('#backBlurb');
if (_backBlurbEl) _backBlurbEl.innerHTML = PACK_BRAND.backHeadline.replace(/\n/g, '<br>');
_setTxt('#backSpec', PACK_BRAND.backSpec);

const sound = createSoundController();
muteBtn.setAttribute('aria-pressed', String(sound.isMuted));
muteBtn.addEventListener('click', () => {
  const nowMuted = sound.toggleMute();
  muteBtn.setAttribute('aria-pressed', String(nowMuted));
});

/* ---------- 舞台灯光主题（暗夜切换已移除：统一由全站 header 控制，cardflip 固定暗房聚光） ---------- */
const LIGHT_STORAGE_KEY = 'smkt-pack-lighting';
function applyStudioLight(mode) {
  const next = mode === 'day' ? 'day' : 'dark';
  document.documentElement.dataset.studioLight = next;
  try {
    localStorage.setItem(LIGHT_STORAGE_KEY, next);
  } catch {}
}
try {
  const savedLight = localStorage.getItem(LIGHT_STORAGE_KEY);
  applyStudioLight(savedLight === 'day' ? 'day' : 'dark');
} catch {
  applyStudioLight('dark');
}

const prefersReducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
const isCoarsePointer = window.matchMedia('(pointer: coarse)').matches;

/* ---------- 图鉴存档与保底状态（localStorage 持久化） ---------- */
const STORAGE_KEY = 'goodnight-pack-binder-v3';
const PITY_THRESHOLD = 3; // 每 3 包必出 Ultra / Secret

const FOIL_VARIANTS = [
  { key: 'reverse', label: '浅紫虹光' },
  { key: 'prism', label: '朱红印鉴' },
];

// 全部卡牌统一「欧皇卡面」：不再分稀有度，一律最高档黑金幻彩（rarity-secret）+ 棱镜异画（variant-prism）
const GOD_FOIL = { key: 'prism', label: '欧皇全息' };
const GOD_AURA = 'rgba(255, 214, 122, 0.6)';

/* ---------- 卡面配色：完全随机套色，不再按 night / kind 区分 ---------- */
// 色板池 = 原 goodnight-content 的 6 套配色（都自带可读的文字/底纹对比），随机取一套；
// 同一次加载内同一张卡固定（避免翻开瞬间变色），刷新页面即重新随机，与晚次/类型毫无关系
const CARD_COLOR_POOL = CARD_PALETTE_POOL && CARD_PALETTE_POOL.length
  ? CARD_PALETTE_POOL
  : [{ frameBg: 'linear-gradient(155deg, #efe8fb 0%, #d5c6ee 48%, #9d8ac4 100%)', plaqueBg: 'linear-gradient(180deg, rgba(252,249,255,0.96), rgba(240,233,251,0.97))', edgeColor: '#8b76b0', textColor: '#2b2340', windowBg: 'linear-gradient(170deg, #f3edfc 0%, #dcd0f0 100%)' }];
const CARD_PALETTE_BY_ID = new Map();
function paletteForCard(def) {
  const key = (def && def.id) || 'anon';
  if (!CARD_PALETTE_BY_ID.has(key)) CARD_PALETTE_BY_ID.set(key, pickOne(CARD_COLOR_POOL));
  return CARD_PALETTE_BY_ID.get(key);
}

function loadBinderState() {
  try {
    const raw = JSON.parse(localStorage.getItem(STORAGE_KEY) || 'null');
    if (raw && typeof raw === 'object' && raw.owned) {
      return {
        packsOpened: Number(raw.packsOpened) || 0,
        pitySinceUltra: Number(raw.pitySinceUltra) || 0,
        owned: raw.owned,
      };
    }
  } catch {}
  return { packsOpened: 0, pitySinceUltra: 0, owned: {} };
}

let binderState = loadBinderState();
let luckArmed = false;
let collectingCard = null; // 正在飞向右上角卡包「收下卡片」的那张卡
let currentPackRoll = null; // { entries: [{ def, foilVariant }], isGodPack, maxRank, topRarity, isOwnCard? }
let forcedPackDef = null; // 「想抽自己的」邮箱匹配后指定下一包必出这张，且不计入每日额度
let bannerHideTimer = null;
let peekAuraTimer = null;

// 抽卡规则（后端 /api/state）：dailyDrawLimit / allowDuplicates / remaining 等；无后端时 null = 不限
let drawState = null;
let drawLimitExhausted = false;
// 后台开关：是否允许前台用户点击「重置存档」（默认 true 兼容旧行为，/api/state 下发后生效）
let allowResetArchive = true;

function updateResetArchiveUi() {
  if (!resetBinderBtn) return;
  resetBinderBtn.style.display = allowResetArchive ? '' : 'none';
  resetBinderBtn.disabled = !allowResetArchive;
  resetBinderBtn.setAttribute('aria-hidden', allowResetArchive ? 'false' : 'true');
}
// 前台文案（后端 /api/state.copy），无后端时用代码默认值
const copyTexts = {
  tearHint: '撕开今晚的信',
  hintEnter: '撕开这包抽 1 封晚安信，翻开后点开可滚动读全文',
  hintZoom: '点击卡片可放大',
  btnFlip: '翻开这封信',
  btnCollect: '收下卡片',
  btnBack: '返回陈列',
  bannerKicker: '2027晚安计划',
  bannerTitle: '点击卡片翻转',
  packTag: '晚安计划',
};
async function refreshDrawState() {
  const s = await loadDrawState();
  if (!s) {
    // fail-closed：状态接口不可用时不把 null 当作「不限次」，直接按额度耗尽拦住抽卡
    drawState = {
      dailyDrawLimit: 1,
      remaining: 0,
      usedToday: 1,
      allowDuplicates: false,
      quotaExhaustedMessage: '抽卡服务暂时不可用，请稍后刷新重试',
    };
    drawLimitExhausted = true;
    allowResetArchive = false;
    updateResetArchiveUi();
    updateDrawLimitUi();
    return drawState;
  }
  drawState = s;
  drawLimitExhausted = Boolean(s && s.dailyDrawLimit > 0 && s.remaining <= 0);
  allowResetArchive = !(s && s.allowResetArchive === false);
  updateResetArchiveUi();
  if (s && s.copy) {
    for (const k of Object.keys(copyTexts)) {
      if (s.copy[k] != null && String(s.copy[k]).trim() !== '') copyTexts[k] = String(s.copy[k]);
    }
    applyCopyTexts();
  }
  updateDrawLimitUi();
  return s;
}

/**
 * 设置底部按钮文案：按钮里带了图标（.dock-btn-icon），文案挂在 .dock-btn-label 上，
 * 直接写 btn.textContent 会把图标一起抹掉。
 */
function setDockLabel(btn, text) {
  const label = btn.querySelector('.dock-btn-label');
  if (label) {
    label.textContent = text;
  } else {
    btn.textContent = text;
  }
}

/** 把 copyTexts 文案应用到 DOM（静态元素一次性填；动态文案在各自赋值点读 copyTexts）。 */
function applyCopyTexts() {
  if (zoomHint) zoomHint.textContent = copyTexts.hintZoom;
  if (flipAllBtn) setDockLabel(flipAllBtn, copyTexts.btnFlip);
  if (againBtn) setDockLabel(againBtn, copyTexts.btnCollect);
  if (backToGalleryBtn) setDockLabel(backToGalleryBtn, copyTexts.btnBack);
  if (editionTag) editionTag.textContent = copyTexts.packTag;
  if (tearLabel) tearLabel.textContent = copyTexts.tearHint;
}

function saveBinderState() {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(binderState));
  } catch {}
}

function recordCardUnlock(def, foilVariant) {
  const prev = binderState.owned[def.id];
  const isNew = !prev;
  const entry = prev || { count: 0, foils: [] };
  if (isNew && !entry.firstAt) entry.firstAt = Date.now(); // 首次抽中时间：图鉴按抽中先后排前
  entry.count += 1;
  if (foilVariant && !entry.foils.includes(foilVariant.label)) {
    entry.foils.push(foilVariant.label);
  }
  binderState.owned[def.id] = entry;
  saveBinderState();
  updateHud();
  return isNew;
}

let hudAnimRaf = 0;
let hudDisplayedUnlocked = 0; // 胶囊上当前显示出的分子（已收录数）
let hudDisplayedTotal = 0; // 胶囊上当前显示出的分母（卡池总数，也走增长动效）

function updateHud({ animate = true } = {}) {
  const unlockedCount = countOwnedInPool();
  const total = CARD_POOL.length || 0;
  const pct = total ? Math.round((unlockedCount / total) * 100) : 0;
  binderBtn.style.setProperty('--binder-pct', `${pct}%`);
  // 首帧前隐藏数值（样式表默认 #binderCount 隐藏，即使旧模板写死 0 / 28 也不会露出），就绪后显式放开
  binderCountEl.style.visibility = 'visible';
  if (hudAnimRaf) {
    cancelAnimationFrame(hudAnimRaf);
    hudAnimRaf = 0;
  }
  const dirty = hudDisplayedUnlocked !== unlockedCount || hudDisplayedTotal !== total;
  if (!animate || prefersReducedMotion || typeof requestAnimationFrame !== 'function' || !dirty) {
    hudDisplayedUnlocked = unlockedCount;
    hudDisplayedTotal = total;
    binderCountEl.textContent = `${unlockedCount} / ${total}`;
  } else {
    const fromU = hudDisplayedUnlocked;
    const toU = unlockedCount;
    const fromT = hudDisplayedTotal;
    const toT = total;
    const spanU = Math.abs(toU - fromU);
    const spanT = Math.abs(toT - fromT);
    // 分子、分母同屏同步均分步进（各自把整数均分到同一段时长里），分子 +1 的小变化也能看清；
    // 大跨度（如总数 0→149）滚动更久，像计数器往上滚
    const maxSpan = Math.max(spanU, spanT);
    const dur = Math.min(2600, Math.max(960, 900 + maxSpan * 10));
    binderCountEl.classList.remove('is-bumping');
    void binderCountEl.offsetWidth; // 重启动画
    binderCountEl.classList.add('is-bumping');
    const start = performance.now();
    const step = (now) => {
      // 首帧 rAF 时间戳可能早于 start，必须夹住下限防负数
      const t = Math.min(1, Math.max(0, (now - start) / dur));
      const valU = toU >= fromU
        ? fromU + Math.min(spanU, Math.floor(t * (spanU + 2)))
        : fromU - Math.min(spanU, Math.floor(t * (spanU + 2)));
      const valT = toT >= fromT
        ? fromT + Math.min(spanT, Math.floor(t * (spanT + 2)))
        : fromT - Math.min(spanT, Math.floor(t * (spanT + 2)));
      hudDisplayedUnlocked = valU;
      hudDisplayedTotal = valT;
      binderCountEl.textContent = `${valU} / ${valT}`;
      if (t < 1) {
        hudAnimRaf = requestAnimationFrame(step);
      } else {
        hudAnimRaf = 0;
        hudDisplayedUnlocked = toU;
        hudDisplayedTotal = toT;
        binderCountEl.textContent = `${toU} / ${toT}`;
      }
    };
    hudAnimRaf = requestAnimationFrame(step);
  }

  renderGalleryProgress();
}

/* ---------- 首页卡包陈列台：22 个统一金箔卡包沿半圆弧多叠横滑，无预选，点任意卡包即抽 ---------- */
let fanDragMoved = false;
let fanWheelAt = 0;

// 拆包舞台 #pack 与首页静态包共用「原版 GOD PACK」黑金幻彩镀膜外观（配色/压纹写在 styles.css 的 .pouch-face）
// 全站统一欧皇卡后不再按 4 包主题换色；这里只保留金色内框强度
function applyColorFoil(el) {
  el.style.setProperty('--frame-gold', '0.62'); // 金色内框
}

// 首页 22 个卡包改用一张预渲染静态图（同款彩色铝箔 + 去包面文字 + 无眼嘴，由 .pack-static 页面一次性 3x 截图产出）。
// 不再 cloneNode(#pack) 实时渲染 22 份 DOM / CSS 渐变滤镜——那是首屏卡顿的来源；拆包舞台仍用真实 #pack
const PACK_IMAGE_URL = 'assets/packs/pack-foil.webp';

function buildStaticPackImage() {
  const img = document.createElement('img');
  img.className = 'pack-img';
  img.src = PACK_IMAGE_URL;
  img.alt = '';
  img.draggable = false;
  img.decoding = 'async';
  return img;
}

/** 按视口决定卡包数量（手机端更密，桌面端保持原样） */
function fanCount() {
  const vw = window.innerWidth;
  const vh = window.innerHeight;
  return vw <= 520 || vh > vw * 1.15 ? FAN_COUNT_NARROW : FAN_COUNT_DESKTOP;
}

function renderPackGallery() {
  if (!packGrid) return;
  packGrid.replaceChildren();
  fanItems = [];
  const total = fanCount();
  for (let i = 0; i < total; i += 1) {
    const pack = PACKS[i % PACKS.length];
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'fan-item pack-host';
    btn.dataset.packId = pack.id;
    btn.style.setProperty('--i', String(i));
    btn.setAttribute('aria-label', `${pack.name}，点击直接抽出并撕开`);

    btn.append(buildStaticPackImage());

    btn.addEventListener('click', (e) => {
      e.stopPropagation();
      if (fanDragMoved) {
        fanDragMoved = false;
        return;
      }
      if (flyBusy) return;
      sound.call('click');
      selectPack(pack, btn);
    });
    packGrid.append(btn);
    // uid 用索引（pack.id 在 22 个槽位里会重复，不能当唯一键）
    fanItems.push({ btn, pack, uid: `fan-${i}` });
  }
  layoutFan();
  renderGalleryProgress();
}

function layoutFan() {
  if (!fanItems.length) return;
  const vw = packGrid.clientWidth || window.innerWidth;
  const h = packGrid.clientHeight || 520;
  const first = fanItems[0].btn;
  const itemW = first.offsetWidth || 118;
  const itemH = first.offsetHeight || Math.round(itemW * 1.449);
  // 竖屏（手机）单独一套几何：底部居中的大扇形拱 —— 拱顶约屏高 62%，
  // 两端大幅伸出屏幕外（用户参考图：一个大扇子摊在屏幕底部，两端出屏）
  const isNarrow = vw <= 520 || (window.innerHeight > window.innerWidth * 1.15);
  const topLimit = h * (isNarrow ? 0.62 : 0.55);
  const bottomCenter = h + itemH * 0.32; // 两端卡包中心落到容器底边之下，从屏幕底边自然升起/出屏
  const hEff = bottomCenter - topLimit;
  // 手机端两端大幅出屏（halfSpan 拉到 1.25 屏宽）⇒ 弧更陡更宽、像一把摊满屏幕的扇子
  const halfSpan = isNarrow ? vw * 1.25 : vw / 2 + itemW * 0.38;

  // 解几何：两端落在底边 (y=bottomCenter) 且横向铺到 halfSpan，弧顶刚好不低于 topLimit
  const rFull = (halfSpan * halfSpan + hEff * hEff) / (2 * Math.max(1, hEff));
  const thetaFull = Math.atan2(halfSpan, Math.max(1, rFull - hEff));
  const thetaCap = (78 * Math.PI) / 180;
  let R;
  let thetaMax;
  if (thetaFull > thetaCap) {
    // 竖屏窄屏：限制张角，弧线更紧凑地贴近屏幕底部
    thetaMax = thetaCap;
    R = halfSpan / Math.sin(thetaMax);
  } else {
    thetaMax = thetaFull;
    R = rFull;
  }
  const cy = topLimit + R; // 圆心：弧顶中心恒定落在 topLimit（窄屏被限角时也不上飘/下沉）

  // 弧上取点：u 为「归一化弧位」(-1 = 弧左端, 0 = 弧顶, 1 = 弧右端)。
  // u 超出 [-1,1] 时沿该端点的切线方向直线延伸（像一排牌从弧外侧被抽出来）。
  const arcPoint = (u) => {
    const t = clamp(u, -1, 1);
    const th = t * thetaMax;
    let x = vw / 2 + R * Math.sin(th);
    let y = cy - R * Math.cos(th);
    const over = (u - t) * R * thetaMax; // 超出部分的弧长
    if (over !== 0) {
      x += Math.cos(th) * over;
      y += Math.sin(th) * over;
    }
    return { x, y, th };
  };

  // 卡包尺寸沿用 CSS 的 --fan-w（弧长间距与卡包宽度的关系已由几何自然保证：
  // 22 张卡铺满 156° 弧，相邻中心距远小于卡包宽 ⇒ 整排天然重叠、边缘相接）
  const packW = itemW;
  const packH = itemH;

  // 弧位 p：每张卡在弧线上的位置（取模回绕）。
  // 卡包外观完全一致 ⇒ 从弧线一端退出、另一端进入时视觉无缝，整排始终是「一直接上」的完整扇面
  const total = fanItems.length || fanCount();
  const slotP = new Array(total);
  for (let i = 0; i < total; i += 1) {
    let p = (i - fanOffset) % total;
    if (p > total / 2) p -= total;
    if (p < -total / 2) p += total;
    slotP[i] = p;
  }
  // 叠压名次 = 视觉上「从左到右」的次序 ⇒ 相邻卡包恒定「右侧压左侧」，整排叠压关系连续一致，
  // 不会出现某一张突然跳到最前 / 翘起。
  // 名次只在「卡包换圈」那一帧变化（换圈瞬间该卡已换到弧线另一端），自转逐帧不变 ⇒ 不闪烁。
  const rankOf = new Array(total);
  {
    const order = fanItems.map((_, i) => i).sort((a, b) => slotP[a] - slotP[b]);
    for (let r = 0; r < order.length; r += 1) rankOf[order[r]] = r;
  }

  fanItems.forEach((item, i) => {
    const { btn, uid } = item;
    item.rank = rankOf[i]; // 叠压名次（越大越靠上），供悬停拾取用
    const p = slotP[i];
    // 入场：整排卡包沿圆弧从左往右**逐张轮进来** —— 起始时弧线是「空的」，
    // 卡包按视觉顺序（从左到右）依次从自己位置的左侧外滑入就位，
    // 全部就位后转入常驻自转循环。（不做淡入/淡出，只做位置运动）
    const uTarget = p / (total / 2);
    // 每张的入场进度：按视觉名次依次延迟 ⇒ 左边先到
    const myRank = rankOf[i]; // 0 = 最左
    const slotDelay = (myRank / Math.max(1, total - 1)) * 0.62; // 依次错开
    const myK = clamp((fanRevealT - slotDelay) / 0.38, 0, 1);
    const enterK = fanRevealT >= 1 ? 1 : fanRevealT;
    // 未入场：停在自己位置左侧外（屏幕外），且不可见 ⇒ 初始弧线是空的
    const uFrom = uTarget - 0.62;
    const uNow = uFrom + (uTarget - uFrom) * myK;
    const pt = arcPoint(uNow);
    const x = pt.x;
    const y = pt.y;
    const theta = pt.th;
    // 鼠标指向的卡包：沿弧线外法线方向抽出（往外抬 + 放大），像从一排里抽出一张
    // （只改位移与缩放，不提层 ⇒ 抽出的卡不会从整排里"跳"出来压住邻居）
    const pull = fanHoverPull.get(uid) || 0;
    const nx = Math.sin(theta); // 弧线外法线（水平分量）
    const ny = -Math.cos(theta); // 弧线外法线（垂直分量）
    const out = pull * packH * 0.42;
    btn.style.transform =
      `translate3d(${(x - packW / 2 + nx * out).toFixed(1)}px, ${(y - packH / 2 + ny * out).toFixed(1)}px, 0) ` +
      `rotate(${((theta * 180) / Math.PI).toFixed(2)}deg) scale(${(1 + pull * 0.1).toFixed(3)})`;
    btn.style.opacity = '1';
    // 层级：按视觉名次递增（右侧压左侧）⇒ 整排叠压关系恒定、连续一致；
    // 正在滑入的卡包临时提层，保证它从邻居后面"抽"出来时不被盖住
    const z = myK <= 0 ? 0 : (myK < 1 ? 100 + rankOf[i] : 10 + rankOf[i]);
    if (btn.__z !== z) { btn.style.zIndex = String(z); btn.__z = z; }
    // 还没开始滑入的卡包不可见（⇒ 弧线初始是空的）
    btn.style.visibility = myK > 0 ? '' : 'hidden';
  });
}

// 首屏卡包阵列摆转盘入场：卡包沿弧线自左向右**逐张轮进来**。
// 起始时弧线是空的，随后按视觉顺序从左到右依次滑入就位，全部就位后转入常驻自转循环。
function playFanIntro() {
  cancelAnimationFrame(fanIntroRaf);
  if (prefersReducedMotion) {
    fanRevealT = 1;
    layoutFan();
    return;
  }
  fanRevealT = 0;
  const t0 = performance.now();
  const dur = 1500; // 整排轮入约 1.5s（每张错开 0.62 比例 + 单张滑入 0.38 比例）
  const step = (now) => {
    const k = clamp((now - t0) / dur, 0, 1);
    fanRevealT = k;
    layoutFan();
    if (k < 1) fanIntroRaf = requestAnimationFrame(step);
    else {
      fanRevealT = 1;
      layoutFan();
    }
  };
  fanIntroRaf = requestAnimationFrame(step);
}

function animateFanTo(target) {
  fanTarget = target;
  const start = fanOffset;
  const delta = fanTarget - start;
  if (Math.abs(delta) < 0.002) return;
  const t0 = performance.now();
  const dur = 260;
  clearTimeout(animateFanTo._timer);
  const step = (now) => {
    const k = clamp((now - t0) / dur, 0, 1);
    const e = 1 - Math.pow(1 - k, 3);
    fanOffset = start + delta * e;
    layoutFan();
    if (k < 1) animateFanTo._raf = requestAnimationFrame(step);
  };
  cancelAnimationFrame(animateFanTo._raf);
  animateFanTo._raf = requestAnimationFrame(step);
}

function stepFan(dir) {
  if (!fanItems.length) return;
  sound.call('click');
  animateFanTo(Math.round(fanTarget) + dir);
}

/* ---------- 首屏卡包常驻自转（转盘感） ----------
   整排卡包沿弧线同步流动（像素级横向滑行 + 槽位循环），保持等间距不散架；
   鼠标悬停在卡包上时暂停自转，用户拖动时由拖动接管。 */
const FAN_ROTATE_SPEED = 1.1; // 每秒推进槽位数（很慢，像转盘在轻轻转）
function startFanRotate() {
  cancelAnimationFrame(fanRotateRaf);
  if (prefersReducedMotion) return;
  let last = performance.now();
  const step = (now) => {
    const dt = Math.min(0.05, (now - last) / 1000);
    last = now;
    const galleryOpen = packGallery && !packGallery.hidden;
    // 指针落在任一卡包上 ⇒ 暂停自转（用户想点/看某一张时让它定住，且不会抖动），
    // 同时记录是哪一张 ⇒ 它做「抽出」动效
    // ⚠️ 触摸设备不做悬浮抽出：手指按住会同时触发 pointerenter，与左右拖动互相打架
    let hovered = null;
    const canHover = !pointer.isTouch && !isCoarsePointer;
    if (galleryOpen && canHover && pointer.inside && fanItems.length) {
      // 在所有压住指针的卡包里挑「叠压名次最大」的那张 = 视觉上最靠上的那张
      // （层级现在按视觉名次给，不能再按 DOM 序取最后一张）
      let best = null;
      for (const item of fanItems) {
        const { btn, uid } = item;
        const r = btn.getBoundingClientRect();
        if (
          pointer.x >= r.left && pointer.x <= r.right &&
          pointer.y >= r.top && pointer.y <= r.bottom
        ) {
          if (!best || item.rank > best.rank) best = { uid, rank: item.rank };
        }
      }
      hovered = best;
    }
    fanHoverId = hovered ? hovered.uid : '';
    fanHoverStop = Boolean(hovered);

    // 抽出进度缓动：被指向的卡包伸出，其余收回
    let pullChanged = false;
    for (const { uid } of fanItems) {
      const cur = fanHoverPull.get(uid) || 0;
      const target = uid === fanHoverId ? 1 : 0;
      if (Math.abs(cur - target) < 0.002) {
        if (cur !== target) { fanHoverPull.set(uid, target); pullChanged = true; }
        continue;
      }
      const next = cur + (target - cur) * clamp(dt * 11, 0, 1); // 约 90ms 到位
      fanHoverPull.set(uid, next);
      pullChanged = true;
    }

    if (galleryOpen && fanAutoRotate && !fanHoverStop && !fanDrag && fanRevealT >= 1) {
      // 槽位连续推进：整排卡包沿弧线平滑滑动（p 连续变化 ⇒ 等间距、不分块、不跳变）
      // 方向与入场一致（自左向右）：fanOffset 递减 ⇒ p 增大 ⇒ theta 增大 ⇒ x 增大
      fanOffset -= FAN_ROTATE_SPEED * dt;
      fanTarget = fanOffset;
      layoutFan();
    } else if (pullChanged) {
      layoutFan(); // 抽出/收回动画需要逐帧更新
    }
    fanRotateRaf = requestAnimationFrame(step);
  };
  fanRotateRaf = requestAnimationFrame(step);
}
function stopFanRotate() {
  cancelAnimationFrame(fanRotateRaf);
  fanRotateRaf = 0;
}

function renderGalleryProgress() {
  if (!packGrid) return;
  if (galleryTotal) {
    const dup = Boolean(drawState && drawState.allowDuplicates);
    const limitNote = drawState && drawState.dailyDrawLimit > 0
      ? ` · 今日剩 ${drawState.remaining} 包` : '';
    galleryTotal.textContent = `总图鉴 ${countOwnedInPool()} / ${CARD_POOL.length} · 4 种卡包铺满半圆 · 每次拆 1 张${limitNote}${dup ? ' · 可重复' : ''}`;
  }
}

// 抽卡额度 UI：用尽时卡包置灰提示
function updateDrawLimitUi() {
  if (!packGrid) return;
  const exhausted = POOL_EMPTY || drawLimitExhausted;
  for (const item of fanItems) {
    item.btn.classList.toggle('is-exhausted', exhausted);
  }
  renderGalleryProgress();
}

function showPackGallery({ withIntro = false } = {}) {
  if (!packGallery) return;
  packGallery.classList.remove('pack-gallery--fading');
  pullBanner.hidden = true;
  packGallery.hidden = false;
  document.body.classList.add('gallery-open');
  pauseStageLoop();
  startFanRotate();
  if (withIntro) {
    // 返回陈列台：重播摆转盘入场动画（与首屏一致）
    playFanIntro();
  }
}

function hidePackGallery() {
  if (!packGallery) return;
  packGallery.hidden = true;
  document.body.classList.remove('gallery-open');
  resumeStageLoop();
}

function resetStageCards() {
  for (const c of cards) c.el.remove();
  cards = [];
  zoomedCard = null;
  dismissShowcaseCard();
  flipAllBtn.hidden = true;
  againBtn.hidden = true;
  if (backToGalleryBtn) backToGalleryBtn.hidden = true;
  if (controlConsole) controlConsole.hidden = true;
}

/* ---------- 首页卡包 → 拆包舞台：升起 → FLIP 落位 → 交叉淡入真实 #pack ---------- */
let flyBusy = false;
let skipEnterSwing = false;

function flyPackToStage(btn, pack) {
  const img = btn.querySelector('.pack-img');
  const stagePack = document.getElementById('pack');
  if (!img || !stagePack) {
    resetStageCards();
    hidePackGallery();
    enterFreshPack();
    return;
  }
  flyBusy = true;
  const from = img.getBoundingClientRect();
  const cx0 = from.left + from.width / 2;
  const cy0 = from.top + from.height / 2;

  // 抽走的卡包：原位立即空出（原按钮隐藏），只留飞起的复制图
  btn.style.visibility = 'hidden';

  const fly = document.createElement('div');
  fly.className = 'pack-fly';
  const flyImg = new Image();
  flyImg.src = PACK_IMAGE_URL;
  flyImg.alt = '';
  flyImg.draggable = false;
  fly.append(flyImg);
  fly.style.left = `${from.left}px`;
  fly.style.top = `${from.top}px`;
  fly.style.width = `${from.width}px`;
  fly.style.height = `${from.height}px`;
  document.body.append(fly);

  let stageFade = null;
  const finish = () => {
    fly.remove();
    if (stageFade) stageFade.cancel();
    stagePack.style.opacity = '';
    packGallery.classList.remove('pack-gallery--fading');
    flyBusy = false;
  };

  // 1) 升起：原位向上浮起并略放大（只动 transform，约 320ms ease-out）；
  //    同时弧面淡出，让「抽走 → 切拆包台」连续不硬切
  packGallery.classList.add('pack-gallery--fading');
  const lift = fly.animate(
    [
      { transform: 'translateY(0) scale(1)' },
      { transform: 'translateY(-22px) scale(1.07)' },
    ],
    { duration: 320, easing: 'cubic-bezier(.2,.8,.2,1)', fill: 'forwards' }
  );

  lift.finished.catch(() => {}).then(() => {
    if (!fly.isConnected) return;
    // 2) 切到拆包舞台、量真实 #pack 的落位，再把这只会飞的图上 FLIP 过去
    packGallery.classList.remove('pack-gallery--fading');
    resetStageCards();
    hidePackGallery();
    skipEnterSwing = true; // 抑制舞台卡包自带的右侧飞入，避免和 FLIP 打架
    enterFreshPack();
    skipEnterSwing = false;

    const to = stagePack.getBoundingClientRect();
    const dx = (to.left + to.width / 2) - cx0;
    const dy = (to.top + to.height / 2) - cy0;
    const sx = Math.max(0.2, to.width / from.width);
    const sy = Math.max(0.2, to.height / from.height);

    stagePack.style.opacity = '0';
    stageFade = stagePack.animate([{ opacity: 0 }, { opacity: 1 }], {
      duration: 240,
      delay: 200,
      easing: 'ease-out',
      fill: 'both',
    });

    const flyAcross = fly.animate(
      [
        { transform: 'translateY(-22px) scale(1.07)', opacity: 1 },
        { transform: `translate(${dx}px, ${dy}px) scale(${sx}, ${sy})`, opacity: 1 },
      ],
      { duration: 420, easing: 'cubic-bezier(.22,.75,.2,1)', fill: 'forwards' }
    );
    fly.animate([{ opacity: 1 }, { opacity: 1 }, { opacity: 0 }], {
      duration: 420,
      easing: 'linear',
      fill: 'forwards',
    });
    flyAcross.finished.catch(() => {}).then(finish);
  });
}

function selectPack(pack, sourceBtn) {
  // HALO-353：公开卡池为空时明确告知原因并阻止抽卡，绝不回退内置假卡冒充真抽
  if (POOL_EMPTY) {
    sound.call('click');
    showPullBanner('暂无可抽的晚安信', POOL_EMPTY_REASON || '当前交换卡池为空，请联系站长确认发信与同意补录', 5000);
    return;
  }
  if (drawLimitExhausted) {
    sound.call('click');
    const msg = (drawState && drawState.quotaExhaustedMessage) || '今日抽卡次数已用完，明天再来吧。';
    showPullBanner('抽卡次数已用完', msg, 3200);
    return;
  }
  activePack = pack;
  // 归一化槽位偏移（自转/拖动会让它持续增长，这里折回最近的整槽位，保持数值稳定）
  fanOffset = Math.round(fanOffset);
  fanTarget = fanOffset;
  if (sourceBtn && !prefersReducedMotion && !flyBusy) {
    flyPackToStage(sourceBtn, pack);
    return;
  }
  resetStageCards();
  hidePackGallery();
  enterFreshPack();
}

function returnToGallery() {
  resetStageCards();
  showPackGallery({ withIntro: true });
  layoutFan();
  renderGalleryProgress();
}

/* 扇面横滑交互：左右箭头 / 键盘 / 滚轮 / 触摸与鼠标横向拖 */
window.addEventListener('resize', () => { if (fanItems.length) layoutFan(); });
if (fanPrevBtn) fanPrevBtn.addEventListener('click', (e) => { e.stopPropagation(); stepFan(-1); });
if (fanNextBtn) fanNextBtn.addEventListener('click', (e) => { e.stopPropagation(); stepFan(1); });
if (packFan) {
  packFan.addEventListener('keydown', (e) => {
    if (e.key === 'ArrowLeft') { e.preventDefault(); stepFan(-1); }
    else if (e.key === 'ArrowRight') { e.preventDefault(); stepFan(1); }
  });
  packFan.addEventListener('wheel', (e) => {
    if (!packGallery || packGallery.hidden) return;
    const horizontal = Math.abs(e.deltaX) > Math.abs(e.deltaY);
    const canPageScroll = packGallery.scrollHeight > packGallery.clientHeight + 4;
    if (!horizontal && canPageScroll) return;
    const delta = horizontal ? e.deltaX : e.deltaY;
    if (Math.abs(delta) < 4 || clockSec - fanWheelAt < 0.24) return;
    fanWheelAt = clockSec;
    e.preventDefault();
    stepFan(delta > 0 ? 1 : -1);
  }, { passive: false });
}

let fanDrag = null;
function onFanPointerMove(e) {
  if (!fanDrag || e.pointerId !== fanDrag.id) return;
  const dx = e.clientX - fanDrag.x;
  if (Math.abs(dx) > 8) fanDrag.moved = true;
  if (!fanDrag.moved) return;
  const itemW = fanItems[0]?.btn.offsetWidth || 118;
  const perItem = Math.max(56, itemW * 0.82);
  // 左右拖 = 沿弧线推整排：只改槽位偏移（p 变化 ⇒ 卡包沿弧线换位，等间距）
  fanOffset = fanDrag.startOffset - dx / perItem;
  fanTarget = fanOffset;
  layoutFan();
}
function onFanPointerEnd(e) {
  if (!fanDrag || e.pointerId !== fanDrag.id) return;
  const moved = fanDrag.moved;
  fanDrag = null;
  window.removeEventListener('pointermove', onFanPointerMove);
  window.removeEventListener('pointerup', onFanPointerEnd);
  window.removeEventListener('pointercancel', onFanPointerEnd);
  if (moved) {
    fanDragMoved = true;
    // 归位到整数槽位（转盘停稳），随后自转从新位置继续
    animateFanTo(Math.round(fanOffset));
    setTimeout(() => { fanDragMoved = false; }, 80);
  }
}
if (packGrid) {
  packGrid.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 && e.pointerType === 'mouse') return;
    fanDrag = { id: e.pointerId, x: e.clientX, startOffset: fanOffset, moved: false };
    fanDragMoved = false;
    // 不用 setPointerCapture，避免 click 落到容器导致点卡包失效
    window.addEventListener('pointermove', onFanPointerMove);
    window.addEventListener('pointerup', onFanPointerEnd);
    window.addEventListener('pointercancel', onFanPointerEnd);
  });
}

function showPullBanner(kicker, title, durationMs = 2900) {
  clearTimeout(bannerHideTimer);
  bannerKicker.textContent = kicker;
  bannerTitle.textContent = title;
  pullBanner.hidden = false;
  bannerHideTimer = setTimeout(() => {
    pullBanner.hidden = true;
  }, durationMs);
}

/* ---------- 单抽规则：每次拆包只出 1 张，全卡池严格等概率、不按卡包分范围 ---------- */
// 首页不同颜色/款式的卡包只是外观皮肤，候选池永远是 CARD_POOL；
// 不再按第一晚/第二晚切割抽卡范围，也不再按稀有度加权（所有交换晚安同为 common）。
function activePackPool() {
  return CARD_POOL;
}

function generatePackRoll({ forceGod = false } = {}) {
  const pool = CARD_POOL;
  const isGodPack = forceGod || Math.random() < 0.08;
  const allowDuplicates = Boolean(drawState && drawState.allowDuplicates);
  let candidates = pool;
  if (!allowDuplicates) {
    // 关闭重复时：在全卡池「未收录」集合内等概率抽（与点了哪个外观卡包无关）；
    // 只有全卡池都集齐后，才回到全卡池等概率抽（允许重复）。
    const unowned = pool.filter((c) => !binderState.owned[c.id]);
    if (unowned.length) candidates = unowned;
  }
  const def = pickOne(candidates);
  return { entries: [{ def, foilVariant: GOD_FOIL }], isGodPack, maxRank: 5, topRarity: 'secret' };
}

/* ---------- 角色表情矢量生成 ---------- */
function eyeSvg() {
  return `<svg class="rig-pupil" viewBox="0 0 24 28" aria-hidden="true">
    <ellipse cx="12" cy="14" rx="9.5" ry="11.5" fill="#1b1417"/>
    <circle cx="8.5" cy="9.5" r="3.3" fill="#ffffff"/>
    <circle cx="15.5" cy="18.2" r="1.4" fill="#ffffff" fill-opacity="0.85"/>
  </svg>`;
}

function mouthSvg() {
  return `<svg viewBox="0 0 28 14" width="100%" height="100%" aria-hidden="true">
    <path d="M4 4.5 Q14 13 24 4.5" fill="none" stroke="#1b1417" stroke-width="3.2" stroke-linecap="round"/>
  </svg>`;
}

function joyOverlaySvg(rig) {
  const lx = rig.eyeLeft.x + rig.eyeLeft.size * 0.5;
  const ly = rig.eyeLeft.y + rig.eyeLeft.size * 0.55;
  const rx = rig.eyeRight.x + rig.eyeRight.size * 0.5;
  const ry = rig.eyeRight.y + rig.eyeRight.size * 0.55;
  const mx = rig.mouth.x + rig.mouth.width * 0.5;
  const my = rig.mouth.y + 1.5;
  const r = rig.eyeLeft.size * 0.48;
  return `<svg class="rig-joy" viewBox="0 0 100 100" aria-hidden="true">
    <ellipse cx="${(lx - r * 0.9).toFixed(1)}" cy="${(ly + r * 1.05).toFixed(1)}" rx="${(r * 0.85).toFixed(1)}" ry="${(r * 0.48).toFixed(1)}" fill="#ff6b8b" fill-opacity="0.45"/>
    <ellipse cx="${(rx + r * 0.9).toFixed(1)}" cy="${(ry + r * 1.05).toFixed(1)}" rx="${(r * 0.85).toFixed(1)}" ry="${(r * 0.48).toFixed(1)}" fill="#ff6b8b" fill-opacity="0.45"/>
    <path d="M${(lx - r).toFixed(1)} ${(ly + r * 0.2).toFixed(1)} Q${lx.toFixed(1)} ${(ly - r * 1.05).toFixed(1)} ${(lx + r).toFixed(1)} ${(ly + r * 0.2).toFixed(1)}" fill="none" stroke="#1b1417" stroke-width="2.4" stroke-linecap="round"/>
    <path d="M${(rx - r).toFixed(1)} ${(ry + r * 0.2).toFixed(1)} Q${rx.toFixed(1)} ${(ry - r * 1.05).toFixed(1)} ${(rx + r).toFixed(1)} ${(ry + r * 0.2).toFixed(1)}" fill="none" stroke="#1b1417" stroke-width="2.4" stroke-linecap="round"/>
    <path d="M${(mx - 4.2).toFixed(1)} ${my.toFixed(1)} Q${mx.toFixed(1)} ${(my + 6.2).toFixed(1)} ${(mx + 4.2).toFixed(1)} ${my.toFixed(1)} Z" fill="#d9385a" stroke="#1b1417" stroke-width="1.8" stroke-linejoin="round"/>
  </svg>`;
}

function ouchOverlaySvg(rig) {
  const lx = rig.eyeLeft.x + rig.eyeLeft.size * 0.5;
  const ly = rig.eyeLeft.y + rig.eyeLeft.size * 0.55;
  const rx = rig.eyeRight.x + rig.eyeRight.size * 0.5;
  const ry = rig.eyeRight.y + rig.eyeRight.size * 0.55;
  const mx = rig.mouth.x + rig.mouth.width * 0.5;
  const my = rig.mouth.y + 2.2;
  const s = rig.eyeLeft.size * 0.46;
  return `<svg class="rig-ouch" viewBox="0 0 100 100" aria-hidden="true">
    <path d="M${(lx - s).toFixed(1)} ${(ly - s * 0.75).toFixed(1)} L${(lx + s * 0.85).toFixed(1)} ${ly.toFixed(1)} L${(lx - s).toFixed(1)} ${(ly + s * 0.75).toFixed(1)}" fill="none" stroke="#1b1417" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"/>
    <path d="M${(rx + s).toFixed(1)} ${(ry - s * 0.75).toFixed(1)} L${(rx - s * 0.85).toFixed(1)} ${ry.toFixed(1)} L${(rx + s).toFixed(1)} ${(ry + s * 0.75).toFixed(1)}" fill="none" stroke="#1b1417" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"/>
    <path d="M${(mx - 4.6).toFixed(1)} ${(my + 1.2).toFixed(1)} Q${(mx - 2.3).toFixed(1)} ${(my - 1.6).toFixed(1)} ${mx.toFixed(1)} ${(my + 1.2).toFixed(1)} T${(mx + 4.6).toFixed(1)} ${(my + 1.2).toFixed(1)}" fill="none" stroke="#1b1417" stroke-width="2.2" stroke-linecap="round"/>
  </svg>
  <svg class="rig-sweat" style="left:${rig.sweat.x}%;top:${rig.sweat.y}%;width:${rig.sweat.width}%" viewBox="0 0 20 28" aria-hidden="true">
    <path d="M10 1 C10 1 18 12 18 18.5 A8 8 0 1 1 2 18.5 C2 12 10 1 10 1 Z" fill="#5ce1ff" stroke="#1b6ca8" stroke-width="1.4"/>
    <ellipse cx="7.2" cy="17" rx="2" ry="3.2" fill="#ffffff" fill-opacity="0.8"/>
  </svg>`;
}

function buildRigMarkup(rig, { withShadow = false, withOuch = false, withJoy = false } = {}) {
  const shadow = withShadow ? `<img class="char-drop-shadow" src="${rig.image}" alt="">` : '';
  const body = `<img class="char-body" src="${rig.image}" alt="">`;
  if (rig.rigged === false) return shadow + body;

  const eyeL = `<i class="rig-eye" style="left:${rig.eyeLeft.x}%;top:${rig.eyeLeft.y}%;width:${rig.eyeLeft.size}%">${eyeSvg()}</i>`;
  const eyeR = `<i class="rig-eye" style="left:${rig.eyeRight.x}%;top:${rig.eyeRight.y}%;width:${rig.eyeRight.size}%">${eyeSvg()}</i>`;
  const mouth = `<i class="rig-mouth" style="left:${rig.mouth.x}%;top:${rig.mouth.y}%;width:${rig.mouth.width}%">${mouthSvg()}</i>`;
  const joy = withJoy ? joyOverlaySvg(rig) : '';
  const ouch = withOuch ? ouchOverlaySvg(rig) : '';
  return shadow + body + eyeL + eyeR + mouth + joy + ouch;
}

function triggerBlink(eyeElements, count = 1) {
  for (const el of eyeElements) {
    el.animate(
      [{ scale: '1 1' }, { scale: '1 0.08' }, { scale: '1 1' }],
      { duration: 165, iterations: count, easing: 'cubic-bezier(0.77, 0, 0.175, 1)' }
    );
  }
}

// 装配封面吉祥物并预解码全部贴图
mascotSlot.innerHTML = buildRigMarkup(MASCOT_CONFIG, { withShadow: true, withOuch: true });
const packEyes = [...mascotSlot.querySelectorAll('.rig-eye')];
const packPupils = [...mascotSlot.querySelectorAll('.rig-pupil')];

const preloadedImages = [
  'assets/brand/stage-optical-dark.webp',
  'assets/brand/stage-optical-light.webp',
  MASCOT_CONFIG.image,
  ...CARD_POOL.flatMap((c) => [c.fullArtImage, c.character?.image].filter(Boolean)),
].filter(Boolean).map((src) => {
  const img = new Image();
  img.src = src;
  img.decode?.().catch(() => {});
  return img;
});
void preloadedImages;

/* ---------- 阻尼弹簧求解器 ---------- */
class SpringValue {
  constructor(initial = 0, response = 0.5, bounce = 0) {
    this.x = initial;
    this.to = initial;
    this.v = 0;
    this.configure(response, bounce);
  }
  configure(response, bounce = 0) {
    const omega = (2 * Math.PI) / response;
    this.k = omega * omega;
    this.c = (4 * Math.PI * (1 - bounce)) / response;
    return this;
  }
  step(dt) {
    this.v += (this.k * (this.to - this.x) - this.c * this.v) * dt;
    this.x += this.v * dt;
  }
}

function createSpringGroup(initObj, response, bounce) {
  const out = {};
  for (const [k, val] of Object.entries(initObj)) {
    out[k] = new SpringValue(val, response, bounce);
  }
  return out;
}

/* ---------- 袋身圆润侧边切片 ---------- */
const polyFromPoints = (pts) => `polygon(${pts.map(([x, y]) => `${(+x).toFixed(2)}% ${(+y).toFixed(2)}%`).join(',')})`;
const mirrorPointsX = (pts) => pts.map(([x, y]) => [100 - x, y]);

const gussetSlices = [];
for (const sideSign of [-1, 1]) {
  for (const angleDeg of [80, 60, 40, 20, 0, -20, -40, -60, -80]) {
    const rad = (angleDeg * Math.PI) / 180;
    const depthRatio = (1 - Math.sin(rad)) / 2;
    const baseW = 4;
    const bulgeW = 5 * Math.cos(rad);
    const el = document.createElement('i');
    const curve = Array.from({ length: 13 }, (_, i) => [
      ((baseW + bulgeW * Math.pow(Math.sin((Math.PI * i) / 12), 0.8)) / (baseW + bulgeW)) * 100,
      (i / 12) * 100,
    ]);
    const shape = [[0, 0], ...curve, [0, 100]];
    const mixTone = sideSign > 0 ? `#000 ${(10 + depthRatio * 40).toFixed(0)}%` : `#fff ${(45 * (1 - depthRatio)).toFixed(0)}%`;
    const topInset = 11.5 + depthRatio * 13;

    el.className = 'gusset-slice';
    el.style.cssText =
      `${sideSign > 0 ? 'left' : 'right'}:calc(50% + var(--pack-w)*0.476 - ${baseW}px);` +
      `width:${(baseW + bulgeW).toFixed(2)}px;` +
      `top:${topInset.toFixed(2)}%;bottom:${topInset.toFixed(2)}%;` +
      `transform:translateZ(calc(var(--pack-depth)*${(Math.sin(rad) / 2).toFixed(3)}));` +
      `clip-path:${polyFromPoints(sideSign > 0 ? shape : mirrorPointsX(shape))};` +
      `background:color-mix(in srgb, var(--pack-color), ${mixTone});`;

    pack.insertBefore(el, tearFlap);
    gussetSlices.push({ el, sideSign, defaultTop: topInset });
  }
}

/* ---------- 封口随机反光折痕与底部褶皱阴影 ---------- */
const inlineSvgUrl = (inner) =>
  `url("data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100' preserveAspectRatio='none'>${inner}</svg>")`;

function randomizeFoilShading(styleTarget) {
  const fmt = (n) => n.toFixed(2);
  let streaks = '';
  for (let x = 0; x < 100; ) {
    const w = rand(0.5, 2.5);
    streaks += `<rect x='${fmt(x)}' y='6.8' width='${fmt(w)}' height='${fmt(rand(3.2, 8.4))}' fill='url(%23g)' fill-opacity='${fmt(rand(0.08, 0.42))}'/>`;
    x += w + rand(0, 1.4);
  }
  let foldPath = 'M0 93.2V91.6';
  for (let x = 0; x < 100; ) {
    const w = rand(2.5, 6.8);
    const peak = x + w * rand(0.35, 0.65);
    x = Math.min(100, x + w);
    foldPath += `Q${fmt(peak)} ${fmt(rand(86.6, 90.0))} ${fmt(x)} ${fmt(rand(91.1, 91.7))}`;
  }

  styleTarget.setProperty(
    '--foil-shine',
    inlineSvgUrl(
      `<linearGradient id='g' x2='0' y2='1'><stop stop-color='%23fff' stop-opacity='.72'/><stop offset='1' stop-color='%23fff' stop-opacity='0'/></linearGradient>` +
      `<filter id='b'><feGaussianBlur stdDeviation='.28 .5'/></filter><g filter='url(%23b)'>${streaks}</g>`
    )
  );
  styleTarget.setProperty(
    '--foil-shade',
    inlineSvgUrl(`<filter id='b'><feGaussianBlur stdDeviation='.35 .24'/></filter><path d='${foldPath}V93.2Z' fill-opacity='.11' filter='url(%23b)'/>`)
  );
}

/* ---------- 96 段可偏折锯齿撕裂几何 + 12 段卷曲封条 ---------- */
const TEAR_BASE_Y = 10.6;
const TEAR_SEGMENTS = 96;
const STRIP_SLICES = isCoarsePointer ? 8 : 12;
const TEAR_MIN_Y = 8.0;
const TEAR_MAX_Y = 19.5;

const stripSegments = Array.from({ length: STRIP_SLICES }, () => {
  const el = document.createElement('div');
  el.className = 'strip-segment';
  el.hidden = true;
  el.innerHTML =
    `<div class="pouch-face front"><span class="tear-label">${copyTexts.tearHint}</span><i class="foil-lip"></i><i class="curl-shade"></i></div>` +
    `<div class="pouch-face foil-lining"><i class="curl-shade"></i></div>`;
  tearFlap.append(el);
  const [frontEl, liningEl] = el.children;
  return {
    el,
    frontEl,
    liningEl,
    lipEl: frontEl.querySelector('.foil-lip'),
    frontShade: frontEl.querySelector('.curl-shade'),
    backShade: liningEl.querySelector('.curl-shade'),
    locked: false,
  };
});

let tearVertices = [];
let curlTightness = 1;

function applyVertexBend(vert, bendOffset) {
  vert[5] = bendOffset;
  vert[1] = clamp(vert[2] + bendOffset, TEAR_MIN_Y, TEAR_MAX_Y) + vert[3];
}

function generateTearLine() {
  curlTightness = rand(0.7, 1.38);
  const slope = rand(-7.0, 7.0);
  const arch = rand(-2.8, 2.8);
  const waveFreq = rand(1.6, 3.4);
  const wavePhase = rand(0, Math.PI * 2);
  const waveAmp = rand(0.3, 1.05);
  const startY = rand(10.6, 13.8);
  let drift = 0;

  tearVertices = Array.from({ length: TEAR_SEGMENTS + 1 }, (_, i) => {
    const x = (i / TEAR_SEGMENTS) * 100;
    const normX = x / 50 - 1;
    drift = clamp(drift + rand(-0.24, 0.24) + (Math.random() < 0.05 ? rand(-1.4, 1.4) : 0), -2.1, 2.1);
    const px = i > 0 && i < TEAR_SEGMENTS ? x + rand(-0.28, 0.28) : x;
    const baseY = startY + slope * normX + arch * (1 - normX * normX) + waveAmp * Math.sin(normX * waveFreq * Math.PI + wavePhase) + drift;
    const microTooth = rand(-0.4, 0.4) + (Math.random() < 0.14 ? rand(-1.15, 1.15) : 0);
    const lipWidth = Math.random() < 0.12 ? rand(1.2, 2.05) : rand(0.36, 1.08);
    const v = [px, 0, baseY, microTooth, lipWidth, 0];
    applyVertexBend(v, 0);
    return v;
  });
}

function tearYAt(xPercent) {
  const f = (clamp(xPercent, 0, 100) / 100) * TEAR_SEGMENTS;
  const idx = Math.min(TEAR_SEGMENTS - 1, Math.floor(f));
  return tearVertices[idx][1] + (tearVertices[idx + 1][1] - tearVertices[idx][1]) * (f - idx);
}

function steerRemainingTear(steerSlope, progress, dir) {
  const pivotIdx = clamp(Math.round((dir > 0 ? progress : 1 - progress) * TEAR_SEGMENTS), 0, TEAR_SEGMENTS);
  for (let i = pivotIdx + dir; i >= 0 && i <= TEAR_SEGMENTS; i += dir) {
    const dist = (Math.abs(i - pivotIdx) * 100) / TEAR_SEGMENTS;
    applyVertexBend(tearVertices[i], tearVertices[pivotIdx][5] + steerSlope * dist);
  }
}

const buildLipBand = (pts, dirSign) => [
  ...pts,
  ...pts.slice().reverse().map((q) => [q[0], q[1] + dirSign * q[4]]),
];

/* ---------- 舞台状态变量 ---------- */
const packPose = createSpringGroup({ x: 0, y: 0, rx: 0, ry: 0, rz: 0 }, 0.7, 0.28);
const pupilOffset = createSpringGroup({ x: 0, y: 0 }, 0.18, 0.3);
const tearState = {
  p: new SpringValue(0, 0.1),
  zAngle: new SpringValue(0, 0.28, 0.35),
  xAngle: new SpringValue(0, 0.3, 0.2),
  dir: 1,
  prevP: 0,
};
const squeezeSpring = new SpringValue(0, 0.3, 0.45);
const jetGlowSpring = new SpringValue(0, 0.5);

const pointer = {
  x: window.innerWidth / 2,
  y: window.innerHeight / 2,
  prevX: window.innerWidth / 2,
  inside: false,
  down: false,
  isTouch: false,
  tapped: false,
};

let stageState = 'enter';
let currentTheme = null;
let enterTimer = null;
let dragSession = null;
let didDragMove = false;
let openedByKeyboard = false;
let packFall = null;
let stripFlight = null;
let jetAnchorFrozen = { y: 0, rx: 0, ry: 0, rz: 0, sq: 0 };
let cards = [];
let zoomedCard = null;
let showcaseCard = null;
let zoomHintDismissed = false; // 本次拆包内用户是否已放大过卡片（放大一次后不再显示「点击卡片可放大」提示）
let confettiBits = [];
let sparkParticles = [];
let shockRings = [];
let confettiDirty = false;
let clockSec = 0;
let lastFrameMs = performance.now();
let openedAtSec = 0;
let orbitStartedAt = 0;
let nextBlinkSec = 2.4;
let nextIdleNudgeSec = 5.0;
let lastShakeAtSec = -2;
let pointerShakeEnergy = 0;
let sparkCarry = 0;
let packWidth = 280;
let packHeight = 406;

function measureStage() {
  packWidth = pack.offsetWidth || 280;
  packHeight = pack.offsetHeight || 406;
  const dpr = Math.min(isCoarsePointer ? 1.5 : 2, window.devicePixelRatio || 1);
  confettiCanvas.width = Math.floor(window.innerWidth * dpr);
  confettiCanvas.height = Math.floor(window.innerHeight * dpr);
}

function updateTearClips(p) {
  const d = tearState.dir;
  const tipX = d > 0 ? p * 100 : 100 - p * 100;
  const tipY = tearYAt(tipX);
  const tipVert = [tipX, tipY, 0, 0, 0];

  const tornPart = tearVertices.filter(([x]) => (d > 0 ? x < tipX : x > tipX));
  const bodyPoly =
    d > 0
      ? [[tipX, 0], [100, 0], [100, 100], [0, 100], ...tornPart, [tipX, tipY]]
      : [[0, 0], [tipX, 0], [tipX, tipY], ...tornPart, [100, 100], [0, 100]];

  pouchFaces[0].style.clipPath = polyFromPoints(bodyPoly);
  pouchFaces[1].style.clipPath = polyFromPoints(mirrorPointsX(bodyPoly));
  bodyLip.style.clipPath = polyFromPoints(buildLipBand(d > 0 ? [...tornPart, tipVert] : [tipVert, ...tornPart], 1));

  for (const g of gussetSlices) {
    const edgeX = g.sideSign > 0 ? 100 : 0;
    if (d > 0 ? edgeX <= tipX : edgeX >= tipX) {
      g.el.style.top = Math.max(g.defaultTop, tearYAt(edgeX) + 1.4).toFixed(2) + '%';
    }
  }

  tearFlap.style.transformOrigin = `${tipX}% ${tipY}%`;
  const sliceW = 100 / STRIP_SLICES;
  const seamOverlap = 0.25;

  stripSegments.forEach((seg, idx) => {
    const lo = d > 0 ? idx * sliceW : Math.max(idx * sliceW, tipX);
    const hi = d > 0 ? Math.min((idx + 1) * sliceW, tipX) : (idx + 1) * sliceW;
    if (hi <= lo) {
      seg.el.hidden = true;
      return;
    }
    seg.el.hidden = false;
    if (!seg.locked) {
      const leftEdge = d < 0 && lo === tipX ? lo : Math.max(0, lo - seamOverlap);
      const rightEdge = d > 0 && hi === tipX ? hi : Math.min(100, hi + seamOverlap);
      const span = [
        [leftEdge, tearYAt(leftEdge), 0, 0, 0.8],
        ...tearVertices.filter((q) => q[0] > leftEdge && q[0] < rightEdge),
        [rightEdge, tearYAt(rightEdge), 0, 0, 0.8],
      ];
      const flapPoly = [[leftEdge, 0], [rightEdge, 0], ...span.slice().reverse()];
      seg.frontEl.style.clipPath = polyFromPoints(flapPoly);
      seg.liningEl.style.clipPath = polyFromPoints(mirrorPointsX(flapPoly));
      seg.lipEl.style.clipPath = polyFromPoints(buildLipBand(span, -1));
      seg.locked = d > 0 ? hi < tipX || tipX >= 100 : lo > tipX || tipX <= 0;
    }
  });

  const activeSlice = clamp(Math.floor((d > 0 ? tipX - 1e-6 : tipX) / sliceW), 0, STRIP_SLICES - 1);
  const curlBase = (2.6 + 2.6 * p) * curlTightness;
  const flutter = Math.min(1, Math.abs(tearState.p.v) * 0.4) * 1.6;
  let matrixChain = '';
  let totalAngle = 0;

  for (let n = 0, k = activeSlice; k >= 0 && k < STRIP_SLICES; n++, k -= d) {
    const hingePx = (((n ? (d > 0 ? k + 1 : k) * sliceW : tipX) / 100) * packWidth).toFixed(2);
    const degY = d * (curlBase * (0.4 + 0.3 * n) + Math.sin(clockSec * 16 + n * 0.9) * flutter);
    const degZ = (d * 0.9 * n) / 4;
    totalAngle += degY;
    matrixChain += `translateX(${hingePx}px) rotateY(${degY.toFixed(2)}deg) rotateZ(${degZ.toFixed(2)}deg) translateX(-${hingePx}px) `;

    const seg = stripSegments[k];
    seg.el.style.transform = matrixChain;
    seg.frontShade.style.opacity = Math.min(0.5, Math.abs(totalAngle) / 200).toFixed(2);
    seg.backShade.style.opacity = Math.max(0, 0.34 - Math.abs(totalAngle) / 420).toFixed(2);
  }
}

/* ---------- 袋口 32 道矢量彩虹流光 ---------- */
const RAINBOW_PALETTE = ['#ff3d6e', '#ff8a3d', '#ffd34d', '#4fd9a0', '#4fb2ff', '#8b6cff', '#ff5cc8'];
const RIBBON_COUNT = 32;
const JET_ORIGIN_Y = 107.5;
const JET_SPAN = 1500;
const JET_TIP = 36;
const JET_STEP = isCoarsePointer ? 3.5 : 2.5;

let jetEdges = [];
let jetRibbons = [];
let jetMotes = [];
let bandPaths = [];
let seamPaths = [];
let fadeStops = [];
let jetReach = 0;
let jetDrained = false;
let jetStartY = 62.5;
let jetRadius0 = 45;

const lightenHex = (hex, ratio) =>
  '#' +
  [1, 3, 5]
    .map((i) => Math.round(parseInt(hex.slice(i, i + 2), 16) * (1 - ratio) + 255 * ratio).toString(16).padStart(2, '0'))
    .join('');

function initLightJet() {
  const colorOffset = Math.floor(rand(0, 7));
  const unit = packWidth / 100;
  jetStartY = 62.5 + (((TEAR_MAX_Y - TEAR_BASE_Y) / 100) * packHeight) / unit;
  jetRadius0 = JET_ORIGIN_Y - jetStartY;

  jetEdges = Array.from({ length: RIBBON_COUNT + 1 }, (_, j) => {
    const ox = 3 + (94 * j) / RIBBON_COUNT;
    const x = 50 + ((ox - 50) * jetRadius0) / 45;
    const angle = Math.atan2(x - 50, jetRadius0) + rand(-0.012, 0.012);
    return { ox, x, ux: Math.sin(angle), uy: -Math.cos(angle), phase: j * 0.35 + rand(-0.1, 0.1), r: Math.hypot(x - 50, jetRadius0) };
  });

  jetRibbons = Array.from({ length: RIBBON_COUNT }, (_, j) => {
    const r = (jetEdges[j].r + jetEdges[j + 1].r) / 2;
    return {
      midX: (jetEdges[j].ox + jetEdges[j + 1].ox) / 2,
      gradX: (jetEdges[j].x + jetEdges[j + 1].x) / 2,
      r,
      maxLen: 0,
      color: RAINBOW_PALETTE[(j + colorOffset) % 7],
      active: false,
      len: 0,
      growth: new SpringValue(0, 0.4, prefersReducedMotion ? 0 : 0.3),
    };
  });

  lightJet.innerHTML = `<defs>
    <radialGradient id="jetMote"><stop offset=".2" stop-color="#fff"/><stop offset=".45" stop-color="#fff" stop-opacity=".55"/><stop offset="1" stop-color="#fff" stop-opacity="0"/></radialGradient>
    ${jetRibbons
      .map((b, j) => {
        const ux = (jetEdges[j].ux + jetEdges[j + 1].ux) / 2;
        const uy = (jetEdges[j].uy + jetEdges[j + 1].uy) / 2;
        const hotDist = 26 + jetStartY - 62.5;
        return `<linearGradient id="jb${j}" gradientUnits="userSpaceOnUse" x1="${b.gradX.toFixed(2)}" y1="${jetStartY}" x2="${(b.gradX + ux * hotDist).toFixed(2)}" y2="${(jetStartY + uy * hotDist).toFixed(2)}"><stop stop-color="${lightenHex(b.color, 0.7)}"/><stop offset="1" stop-color="${b.color}"/></linearGradient>`;
      })
      .join('')}
    <radialGradient id="jetFadeGrad" gradientUnits="userSpaceOnUse" cx="50" cy="${jetStartY + jetRadius0}" r="${JET_SPAN}">
      <stop stop-color="#fff" stop-opacity="0"/><stop stop-color="#fff"/><stop stop-color="#fff"/><stop stop-color="#fff" stop-opacity="0"/>
    </radialGradient>
    <mask id="jetFadeMask" maskUnits="userSpaceOnUse"><rect fill="url(#jetFadeGrad)"/></mask>
    <filter id="jetBloom" filterUnits="userSpaceOnUse"><feGaussianBlur stdDeviation="2.4"/><feMerge><feMergeNode/><feMergeNode in="SourceGraphic"/></feMerge></filter>
  </defs>
  <g${isCoarsePointer ? '' : ' filter="url(#jetBloom)"'}>
    <g${isCoarsePointer ? '' : ' mask="url(#jetFadeMask)"'}>
      ${jetRibbons.map((_, j) => `<path class="jet-band" fill="url(#jb${j})"/>`).join('')}
      ${isCoarsePointer ? '' : `<g fill="none" stroke="#fff" stroke-opacity=".68" stroke-width=".4">${'<path class="jet-seam"/>'.repeat(RIBBON_COUNT + 1)}</g>`}
      ${'<circle class="jet-spark" fill="url(#jetMote)"/>'.repeat(10)}
    </g>
  </g>`;

  bandPaths = [...lightJet.querySelectorAll('.jet-band')];
  seamPaths = [...lightJet.querySelectorAll('.jet-seam')];
  fadeStops = [...lightJet.querySelectorAll('#jetFadeGrad stop')];
  jetMotes = [...lightJet.querySelectorAll('.jet-spark')].map((el) => ({
    el,
    bandIdx: -1,
    u: Math.random(),
    v: rand(0.2, 0.8),
    speed: rand(0.3, 0.5),
    radius: rand(1.6, 3.0),
  }));

  fitLightJetBounds();
}

function fitLightJetBounds() {
  const unit = packWidth / 100;
  const topRoom = 2.5 + (window.innerHeight / 2 - packHeight * (0.5 - TEAR_BASE_Y / 100)) / unit;
  const halfSpanW = Math.min(window.innerWidth / 2 / unit, topRoom * 1.2 + 60) + 20;
  jetReach = prefersReducedMotion ? 45 + topRoom * 0.6 : (45 + topRoom) * Math.hypot(47 / 45, 1) + JET_TIP + 20;
  for (const b of jetRibbons) b.maxLen = jetReach - b.r;

  const bbox = { x: 50 - halfSpanW, y: 32.5 - topRoom, width: 2 * halfSpanW, height: topRoom + 60 };
  for (const el of lightJet.querySelectorAll('#jetFadeMask, #jetFadeMask rect, #jetBloom')) {
    for (const [k, val] of Object.entries(bbox)) el.setAttribute(k, val.toFixed(1));
  }
}

function stepLightJet(dt) {
  const animT = prefersReducedMotion ? 0 : clockSec;
  const tipX = tearState.dir > 0 ? tearState.p.x * 100 : 100 - tearState.p.x * 100;
  const sway = Math.sin(animT * 0.9) * 1.5;
  const released = !prefersReducedMotion && (stageState === 'open' || stageState === 'spread');
  const elapsed = clockSec - openedAtSec;
  const unit = packWidth / 100;
  const rzRad = (jetAnchorFrozen.rz * Math.PI) / 180;
  const screenRoof = 60 + ((-window.innerHeight / 2 - jetAnchorFrozen.y) / Math.cos(rzRad) + packHeight * (0.5 - TEAR_BASE_Y / 100)) / unit;

  const fullThrow = ((jetStartY + jetRadius0 - screenRoof) * jetRibbons[0].r) / jetRadius0 + JET_TIP + 20;
  const farDist = released ? jetReach + (fullThrow - jetReach) * (1 - Math.pow(1 - Math.min(1, elapsed / 0.5), 2)) : jetReach;
  const tailDist = jetRadius0 - 5 + (released ? (fullThrow + 21 - jetRadius0) * Math.pow(clamp((elapsed - 0.35) / 0.55, 0, 1), 2) : 0);
  const waveCarry = released ? (45 * elapsed * elapsed) / (elapsed + 0.25) : 0;

  for (const b of jetRibbons) {
    if (stageState === 'idle' && tearState.p.x > 0 && (tearState.dir > 0 ? b.midX < tipX : b.midX > tipX)) {
      b.active = true;
    }
    b.growth.to = b.active ? 1 : 0;
    b.len = b.maxLen * Math.max(0, b.growth.x) + farDist - jetReach;
  }

  if (!isCoarsePointer) {
    [tailDist - 16, tailDist, farDist - JET_TIP, farDist].forEach((val, idx) => {
      fadeStops[idx]?.setAttribute('offset', clamp(Math.min(val, farDist) / JET_SPAN, 0, 1).toFixed(4));
    });
  }

  const pointAlongEdge = (edgeIdx, dist) => {
    const e = jetEdges[edgeIdx];
    const k = Math.min(1, dist / 90);
    const wave = (0.4 + 2 * k) * Math.sin(((dist - waveCarry) / 22 - animT * 1.4) * Math.PI * 2 + e.phase) + sway * k;
    return [e.x + e.ux * dist - e.uy * wave, jetStartY + e.uy * dist + e.ux * wave];
  };

  const leadPad = isCoarsePointer ? 0 : 20;
  const maxSide = window.innerWidth / 2 / unit + 14;
  const snap = (n) => Math.round(n * 20) / 20;

  const sampledEdges = jetEdges.map((e, j) => {
    const stopLimit = Math.min((jetStartY - screenRoof) / -e.uy, (maxSide - Math.abs(e.x - 50)) / Math.abs(e.ux)) + 24;
    const len = Math.min(Math.max(jetRibbons[j - 1]?.len || 0, jetRibbons[j]?.len || 0), stopLimit);
    const iStart = Math.max(0, Math.floor((tailDist - leadPad - e.r) / JET_STEP));
    const pts = [];
    if (len > iStart * JET_STEP) {
      for (let i = iStart; ; i++) {
        const d = Math.min(i * JET_STEP, len);
        const [px, py] = pointAlongEdge(j, d);
        pts.push(`${snap(px)} ${snap(py)}`);
        if (d >= len) break;
      }
    }
    return { iStart, pts };
  });

  const slicePts = (edgeObj, len) => edgeObj.pts.slice(0, Math.max(0, Math.ceil(len / JET_STEP) - edgeObj.iStart + 1));

  jetRibbons.forEach((b, j) => {
    const leftPts = slicePts(sampledEdges[j], b.len);
    const rightPts = slicePts(sampledEdges[j + 1], b.len);
    bandPaths[j].setAttribute('d', leftPts.length > 1 && rightPts.length > 1 ? `M${leftPts.join('L')}L${rightPts.slice().reverse().join('L')}Z` : '');
  });

  seamPaths.forEach((el, j) => {
    el.setAttribute('d', sampledEdges[j].pts.length > 1 ? `M${sampledEdges[j].pts.join('L')}` : '');
  });

  jetDrained = released && elapsed > 0.92;

  const activeIndices = jetRibbons.flatMap((b, j) => (b.active ? [j] : []));
  for (const m of jetMotes) {
    if (!prefersReducedMotion) m.u += dt * m.speed;
    if (m.u > 1 || !jetRibbons[m.bandIdx]?.active) {
      if (m.u > 1) m.u -= 1;
      if (!activeIndices.length) {
        m.el.setAttribute('opacity', '0');
        continue;
      }
      m.bandIdx = activeIndices[Math.floor(rand(0, activeIndices.length))];
    }
    const len = jetRibbons[m.bandIdx].len;
    const d0 = Math.max(0, tailDist - jetEdges[m.bandIdx].r);
    const dist = d0 + m.u * (len - d0);
    const [x1, y1] = pointAlongEdge(m.bandIdx, dist);
    const [x2, y2] = pointAlongEdge(m.bandIdx + 1, dist);
    m.el.setAttribute('cx', (x1 + (x2 - x1) * m.v).toFixed(2));
    m.el.setAttribute('cy', (y1 + (y2 - y1) * m.v).toFixed(2));
    m.el.setAttribute('r', (m.radius * (0.6 + m.u * 0.7)).toFixed(2));
    m.el.setAttribute('opacity', (Math.sin(Math.PI * m.u) * Math.min(1, len / 20)).toFixed(2));
  }
}

/* ---------- Canvas 2D 纸屑、撕口火花与翻牌冲击波 ---------- */
const CONFETTI_SHAPES = [new Path2D(), new Path2D(), new Path2D('M0-6 1.3-1.3 6 0 1.3 1.3 0 6-1.3 1.3-6 0-1.3-1.3Z')];
CONFETTI_SHAPES[0].arc(0, 0, 4.4, 0, Math.PI * 2);
CONFETTI_SHAPES[1].roundRect(-3.4, -6, 6.8, 12, 2);

const STAR_SPARK_PATH = new Path2D('M0-7 1.4-1.4 7 0 1.4 1.4 0 7-1.4 1.4-7 0-1.4-1.4Z');

function stageToScreen(x, y, z = 0) {
  const persp = 1400 / Math.max(200, 1400 - z);
  return [
    window.innerWidth / 2 + x * persp,
    window.innerHeight * 0.4 + (window.innerHeight * 0.1 + y) * persp,
    persp,
  ];
}

function preloadConfettiPool(isGodPack = false) {
  confettiBits = [];
  const count = isCoarsePointer ? 120 : isGodPack ? 260 : 210;
  const colors = isGodPack
    ? ['#ffd454', '#fff4b8', '#ff66dc', '#5ce6ff', '#a288ff', '#ffffff']
    : [...RAINBOW_PALETTE, '#ffffff'];
  for (let i = 0; i < count; i++) {
    confettiBits.push({ shapeIdx: i % 3, color: colors[i % colors.length] });
  }
}

function packLocalToStage(lx, ly, lz) {
  const deg = Math.PI / 180;
  const cx = Math.cos(packPose.rx.x * deg), sx = Math.sin(packPose.rx.x * deg);
  const cy = Math.cos(packPose.ry.x * deg), sy = Math.sin(packPose.ry.x * deg);
  const cz = Math.cos(packPose.rz.x * deg), sz = Math.sin(packPose.rz.x * deg);
  const x0 = ((lx - 50) / 100) * packWidth;
  const y0 = ((ly - 50) / 100) * packHeight;
  const x1 = x0 * cz - y0 * sz;
  const y1 = x0 * sz + y0 * cz;
  const x2 = x1 * cy + lz * sy;
  const z2 = -x1 * sy + lz * cy;
  return [x2 + packPose.x.x, y1 * cx - z2 * sx + packPose.y.x + (packFall ? packFall.y : 0), y1 * sx + z2 * cx];
}

function launchConfetti() {
  confettiBits.forEach((bit, i) => {
    if (bit.age !== undefined) return;
    const lx = rand(6, 94);
    const termVel = 260 + 400 * Math.pow(Math.random(), 1.5);
    Object.assign(bit, {
      insidePouch: true,
      lx,
      ly: tearYAt(lx) + rand(1, 16),
      lz: rand(4.5, 7.0),
      upSpeed: rand(900, 2550),
      spreadAngle: ((lx - 50) / 50 + rand(-0.5, 0.5)) * clamp(window.innerWidth / 1000, 0.5, 1),
      burstSpeed: rand(520, 2650),
      rot: rand(0, 360),
      spin: rand(-700, 700),
      dragCoeff: 2600 / (termVel * termVel),
      flutterAmp: rand(900, 2500),
      driftX: Math.sign(lx - 50) * rand(-180, 880),
      scale: rand(0.9, 1.85),
      phase: rand(0, Math.PI * 2),
      age: i < 48 ? 0 : -rand(0, 0.22),
      x: 0,
      y: 0,
      z: 0,
    });
  });
}

function emitScreenSparks(sx, sy, { count = 12, colors = ['#ffffff'], speedMin = 120, speedMax = 420, gravity = 680, lifeMin = 0.28, lifeMax = 0.62, scaleMin = 0.55, scaleMax = 1.25 } = {}) {
  if (prefersReducedMotion) return;
  for (let i = 0; i < count; i++) {
    const ang = rand(0, Math.PI * 2);
    const spd = rand(speedMin, speedMax);
    sparkParticles.push({
      x: sx,
      y: sy,
      vx: Math.cos(ang) * spd,
      vy: Math.sin(ang) * spd - rand(20, 90),
      gravity,
      age: 0,
      life: rand(lifeMin, lifeMax),
      scale: rand(scaleMin, scaleMax),
      rot: rand(0, Math.PI * 2),
      spin: rand(-8, 8),
      color: pickOne(colors),
    });
  }
}

function spawnFlipBurst(cardObj) {
  if (prefersReducedMotion) return;
  const rarity = cardObj.def.rarity;
  const meta = RARITY_META[rarity];
  if (meta.rank <= 1 && !cardObj.foilVariant) return;

  const [sx, sy, persp] = stageToScreen(cardObj.pose.x.x, cardObj.pose.y.x, cardObj.pose.z.x + 24);
  const baseRadius = packWidth * 0.34 * persp;

  if (rarity === 'secret') {
    ['#ff5cd6', '#ffd454', '#5ce6ff'].forEach((col, i) => {
      shockRings.push({ x: sx, y: sy, r0: baseRadius * 0.35, r1: baseRadius * (2.5 + i * 0.45), age: -i * 0.055, life: 0.58, color: col, width: 4.5 - i * 0.8 });
    });
    emitScreenSparks(sx, sy, {
      count: isCoarsePointer ? 34 : 58,
      colors: ['#ffd454', '#ff66dc', '#5ce6ff', '#ffffff', '#a98cff'],
      speedMin: 180,
      speedMax: 660,
      gravity: 520,
      lifeMin: 0.42,
      lifeMax: 0.88,
      scaleMin: 0.8,
      scaleMax: 1.65,
    });
  } else if (rarity === 'ultra') {
    ['#ffd454', '#ffffff'].forEach((col, i) => {
      shockRings.push({ x: sx, y: sy, r0: baseRadius * 0.35, r1: baseRadius * (2.15 + i * 0.35), age: -i * 0.05, life: 0.5, color: col, width: 4 - i });
    });
    emitScreenSparks(sx, sy, {
      count: isCoarsePointer ? 24 : 40,
      colors: ['#ffd454', '#fff3b0', '#ff9e44', '#ffffff'],
      speedMin: 160,
      speedMax: 540,
      gravity: 560,
      lifeMin: 0.36,
      lifeMax: 0.75,
      scaleMin: 0.7,
      scaleMax: 1.45,
    });
  } else {
    const col = meta.shockColor || '#5ce6ff';
    shockRings.push({ x: sx, y: sy, r0: baseRadius * 0.35, r1: baseRadius * 1.75, age: 0, life: 0.42, color: col, width: 3 });
    emitScreenSparks(sx, sy, {
      count: rarity === 'holo' ? 24 : 15,
      colors: [col, '#ffffff'],
      speedMin: 120,
      speedMax: 400,
      gravity: 620,
      lifeMin: 0.3,
      lifeMax: 0.6,
      scaleMin: 0.6,
      scaleMax: 1.2,
    });
  }
}

function triggerStageImpact(rarity) {
  if (prefersReducedMotion) return;
  const cls = rarity === 'secret' ? 'impact-secret' : rarity === 'ultra' ? 'impact-ultra' : '';
  if (!cls) return;
  stageEl.classList.remove('impact-ultra', 'impact-secret');
  void stageEl.offsetWidth;
  stageEl.classList.add(cls);
}

/* ---------- 摇一摇验包（拆封前透视最高稀有度气息） ---------- */
const PEEK_RARITY_NAMES = {
  common: '常规卡包',
  rare: '稀有微光',
  holo: '全息虹彩',
  ultra: '超稀有金光',
  secret: '秘藏幻彩神迹',
};

function shakePackPeek() {
  if ((stageState !== 'idle' && stageState !== 'enter') || tearState.p.to > 0.05 || !currentPackRoll) return;
  if (clockSec - lastShakeAtSec < 0.32) return;
  lastShakeAtSec = clockSec;

  if (stageState === 'enter') {
    clearTimeout(enterTimer);
    stageState = 'idle';
  }

  const { maxRank, topRarity, isGodPack } = currentPackRoll;
  const auraColor = isGodPack ? 'rgba(255, 198, 58, 0.78)' : RARITY_META[topRarity].aura || 'rgba(130, 175, 255, 0.45)';

  // 给卡包物理摇晃冲量
  packPose.rz.v += (Math.random() < 0.5 ? -1 : 1) * (210 + maxRank * 35);
  packPose.x.v += (Math.random() < 0.5 ? -1 : 1) * 320;
  packPose.y.v -= 180;
  squeezeSpring.v += 11;

  sound.call('shake', maxRank);

  // 点亮封口光晕与顶部缝隙星火
  packAura.style.setProperty('--peek-aura', auraColor);
  packAura.classList.add('active');
  clearTimeout(peekAuraTimer);
  peekAuraTimer = setTimeout(() => {
    packAura.classList.remove('active');
  }, 1350);

  const sparkColor = isGodPack ? '#ffd454' : RARITY_META[topRarity].shockColor;
  for (let i = 0; i < 4; i++) {
    const [wx, wy, wz] = packLocalToStage(rand(18, 82), 8, 8);
    const [sx, sy] = stageToScreen(wx, wy, wz);
    emitScreenSparks(sx, sy, {
      count: 4 + maxRank,
      colors: isGodPack ? ['#ffd454', '#ff66dc', '#5ce6ff', '#ffffff'] : [sparkColor, '#ffffff'],
      speedMin: 80,
      speedMax: 280 + maxRank * 35,
      gravity: 420,
      lifeMin: 0.3,
      lifeMax: 0.68,
    });
  }
}

/* ---------- 双面卡牌构建、螺旋出包与悬念翻牌 ---------- */
const ORBIT_DURATION = 1.22;
const smoothStep = (a, b, x) => {
  const k = clamp((x - a) / (b - a), 0, 1);
  return k * k * (3 - 2 * k);
};

function buildCardBackMarkup() {
  return (
    `<div class="card-back" aria-hidden="true">` +
    `<svg class="card-back-guilloche" viewBox="0 0 200 280" aria-hidden="true">` +
    `<rect x="14" y="14" width="172" height="252" rx="10" fill="none" stroke="currentColor" stroke-opacity="0.26" stroke-width="0.9"/>` +
    `<rect x="20" y="20" width="160" height="240" rx="7" fill="none" stroke="currentColor" stroke-opacity="0.14" stroke-width="0.65" stroke-dasharray="2.5 3"/>` +
    `<path d="M14 34 L34 14 M166 14 L186 34 M14 246 L34 266 M166 266 L186 246" fill="none" stroke="currentColor" stroke-opacity="0.32" stroke-width="0.85"/>` +
    `<circle cx="100" cy="132" r="64" fill="none" stroke="currentColor" stroke-opacity="0.16" stroke-width="0.7"/>` +
    `<circle cx="100" cy="132" r="53" fill="none" stroke="currentColor" stroke-opacity="0.26" stroke-width="0.8" stroke-dasharray="2 3.5"/>` +
    `<ellipse cx="100" cy="132" rx="62" ry="25" transform="rotate(-32 100 132)" fill="none" stroke="currentColor" stroke-opacity="0.22" stroke-width="0.75"/>` +
    `<ellipse cx="100" cy="132" rx="62" ry="25" transform="rotate(32 100 132)" fill="none" stroke="currentColor" stroke-opacity="0.22" stroke-width="0.75"/>` +
    `<path d="M100 62 L110 122 L170 132 L110 142 L100 202 L90 142 L30 132 L90 122 Z" fill="currentColor" fill-opacity="0.07" stroke="currentColor" stroke-opacity="0.36" stroke-width="0.85"/>` +
    `<path d="M100 84 L106 126 L148 132 L106 138 L100 180 L94 138 L52 132 L94 126 Z" fill="none" stroke="currentColor" stroke-opacity="0.28" stroke-width="0.7"/>` +
    `</svg>` +
    `<div class="card-back-crest"><span class="card-back-gem">◆</span></div>` +
    `<span class="card-back-top">GOODNIGHT · 2027</span>` +
    `<span class="card-back-sub">晚安计划 · 抽卡翻信</span>` +
    `</div>`
  );
}

function buildCardMarkup(cardDef, { foilVariant = null, showNew = false } = {}) {
  const edges = '<i class="card-edge"></i><i class="card-edge"></i><i class="card-edge"></i>';
  const back = buildCardBackMarkup();
  const newHtml = showNew ? `<span class="new-badge">NEW</span>` : `<span class="new-badge" hidden>NEW</span>`;

  // 晚安计划 28 张定稿信卡：全息画窗 + 哑光信纸正文区（文字由 applyGoodnightText 用 textContent 填充）
  if (cardDef.kind) {
    return (
      edges +
      back +
      `<div class="card-face gn-card">` +
      `${newHtml}` +
      `<i class="card-inner-bevel"></i>` +
      `<div class="gn-art-window"><i class="art-vignette"></i><span class="gn-art-mark"></span></div>` +
      `<i class="foil-holo"></i>` +
      `<i class="foil-glare"></i>` +
      `<div class="gn-letter">` +
      `<div class="gn-head"><span class="gn-from">来自</span><span class="gn-wall"></span><span class="gn-from gn-from-de">的</span><span class="gn-author"></span><span class="gn-tail">来信：</span></div>` +
      `<div class="gn-body" tabindex="0"></div>` +
      `<div class="gn-highlights"></div>` +
      `<div class="gn-foot"><span class="gn-serial"></span></div>` +
      `</div>` +
      `<i class="foil-clearcoat"></i>` +
      `</div>`
    );
  }

  if (cardDef.fullArtImage) {
    return (
      edges +
      back +
      `<div class="card-face">${newHtml}<img class="card-full-art" src="${cardDef.fullArtImage}" alt="${cardDef.name}">` +
      `<i class="foil-holo"></i><i class="foil-glare"></i><i class="foil-clearcoat"></i></div>`
    );
  }
  return (
    edges +
    back +
    `<div class="card-face">` +
    `${newHtml}` +
    `<i class="card-inner-bevel"></i>` +
    `<div class="art-window"><i class="art-vignette"></i><i class="art-floor-shadow"></i></div>` +
    `<i class="foil-holo"></i>` +
    `<i class="foil-glare"></i>` +
    `<div class="card-plaque">` +
    `<div class="card-head-row">` +
    `<b class="card-title">${cardDef.name}</b>` +
    `<span class="card-tag">${cardDef.tag}</span>` +
    `</div>` +
    `<p class="card-trait">${cardDef.trait || ''}</p>` +
    `<div class="card-foot-row">` +
    `<span class="card-serial">NO. ${cardDef.serial}</span>` +
    `<span class="card-rarity"><i class="rarity-gems">${cardDef.rarityMark}</i> ${cardDef.rarityLabel}</span>` +
    `</div>` +
    `</div>` +
    `<i class="foil-clearcoat"></i>` +
    `</div>` +
    `<div class="char-pop">${buildRigMarkup(cardDef.character, { withJoy: true })}</div>`
  );
}

// 报名防伪码（goodnight Signup 的 metadata.name，报名时生成的 UUID）：卡面只展示前 8 位 4-4 分组，完整值挂 aria-label/data-code
function shortAntiFakeCode(code) {
  const raw = String(code || '').replace(/[^0-9a-zA-Z]/g, '').toUpperCase();
  return raw.length > 8 ? `${raw.slice(0, 4)}-${raw.slice(4, 8)}` : raw;
}

// 所有晚安文案一律经 textContent 写入，杜绝 HTML 注入
function applyGoodnightText(cardEl, def) {
  if (!def?.kind) return;
  const set = (sel, text) => {
    const node = cardEl.querySelector(sel);
    if (node) node.textContent = text;
  };
  set('.gn-body', def.body || '');
  // 顶部署名条：来自{校墙}的{署名}来信：；底部居中防伪码
  const author = String(def.signer || '').split(' · ')[0].trim() || '匿名同学';
  const wall = def.wall || def.school || '';
  set('.gn-author', author);
  set('.gn-wall', wall);
  if (!wall) cardEl.querySelectorAll('.gn-from').forEach((n) => { n.style.display = 'none'; });
  const serialNode = cardEl.querySelector('.gn-serial');
  if (serialNode) {
    const code = shortAntiFakeCode(def.code);
    serialNode.textContent = code || `NO. ${def.serial}`;
    if (code) { serialNode.setAttribute('aria-label', `防伪码 ${code}`); serialNode.dataset.code = def.code; }
  }
  const artMark = cardEl.querySelector('.gn-art-mark');
  if (artMark) {
    const markLabel = def.paragraph ? `P${String(def.paragraph).padStart(2, '0')}` : (def.displayNo || def.no) ? String(def.displayNo || def.no).padStart(2, '0') : (def.theme || '晚安');
    artMark.textContent = `✦ ${markLabel} ✦`;
  }

  const hlBox = cardEl.querySelector('.gn-highlights');
  if (hlBox) {
    hlBox.replaceChildren();
    const list = Array.isArray(def.highlight) ? def.highlight : def.highlight ? [def.highlight] : [];
    for (const text of list.slice(0, 2)) {
      const span = document.createElement('span');
      span.className = 'gn-highlight';
      span.textContent = text;
      hlBox.append(span);
    }
  }
}

function computeFanSlot(cardObj) {
  const total = cards.length || 5;
  const offsetIdx = cardObj.slot - (total - 1) / 2;
  const baseW = cardObj.el.offsetWidth || packWidth * 0.84;
  const vw = window.innerWidth;
  const vh = window.innerHeight;

  if (vh > vw * 1.15) {
    // 单卡（单抽模式）：居中放大，占屏宽约 82%，不再用多卡网格的左上角位
    if (total <= 1) {
      const targetW = Math.min((vw - 28) / 0.82, (vh - 250) / 1.4, baseW);
      return {
        x: 0,
        y: -vh * 0.06,
        z: 40,
        rz: 0,
        s: targetW / baseW,
      };
    }
    const targetW = Math.min((vw - 34) / 2, (vh - 170) / 2.72 / 1.4, baseW);
    const grid = [
      [-1, -1, -4],
      [1, -1, 4],
      [0, 0, 0],
      [-1, 1, 3],
      [1, 1, -3],
    ][cardObj.slot];
    return {
      x: grid[0] * (targetW / 2 + 5),
      y: -12 + grid[1] * targetW * 1.4 * 0.85,
      z: grid[0] || grid[1] ? 0 : 40,
      rz: grid[2],
      s: targetW / baseW,
    };
  }

  const s = clamp((vw - 48) / (baseW * (1 + (total - 1) * 1.08)), 0.6, 1);
  const scaledW = baseW * s;
  const idealStep = Math.min(scaledW * 1.08, (vw - 40 - scaledW) / (total - 1));
  const isTight = idealStep < scaledW;
  const halfEnds = (total - 1) / 2;
  const leanRad = (halfEnds * 7 * Math.PI) / 180;
  const perspBoost = 1400 / (1400 - halfEnds * 40);
  const stepX = isTight
    ? Math.max(6, Math.min(idealStep, (vw / 2 - 8 - (scaledW * 0.5 * Math.cos(leanRad) + scaledW * 0.7 * Math.sin(leanRad)) * perspBoost) / (halfEnds * perspBoost)))
    : idealStep;

  return {
    x: offsetIdx * stepX,
    y: -vh * 0.025 + offsetIdx * offsetIdx * (isTight ? 9 : 5) * s,
    z: isTight ? offsetIdx * 40 : 0,
    rz: offsetIdx * (isTight ? 7 : 2),
    s,
  };
}

function updateDockButtons() {
  if (stageState !== 'spread') return;
  const unrevealed = cards.filter((c) => !c.revealed);
  const allRevealed = unrevealed.length === 0;
  flipAllBtn.hidden = allRevealed;
  if (!allRevealed) setDockLabel(flipAllBtn, copyTexts.btnFlip);
  againBtn.hidden = !allRevealed;
  if (allRevealed) {
    setDockLabel(againBtn, copyTexts.btnCollect);
    againBtn.classList.remove('secondary');
    againBtn.classList.add('primary');
  }
  if (backToGalleryBtn) backToGalleryBtn.hidden = false;
  if (controlConsole) controlConsole.hidden = false;
}

function flipCard(cardObj, { silentBanner = false } = {}) {
  if (!cardObj || cardObj.revealed) return;
  cardObj.revealed = true;
  cardObj.flippedAt = clockSec;
  cardObj.el.classList.remove('unrevealed');
  cardObj.el.classList.add('revealed');

  const { def, foilVariant } = cardObj;
  const isNew = recordCardUnlock(def, foilVariant);

  if (isNew && cardObj.newBadgeEl) {
    cardObj.newBadgeEl.hidden = false;
  }

  cardObj.el.setAttribute('aria-label', `${def.name}，欧皇卡面，编号 ${def.serial}。点击可放大检视。`);

  cardObj.flip.configure(0.58, 0.25);
  cardObj.flip.to = 0;

  if (!prefersReducedMotion) {
    cardObj.pose.z.v += 540;
    cardObj.pose.y.v -= 250;
  } else {
    cardObj.flip.x = 0;
    cardObj.el.classList.add('front-visible');
  }

  sound.call('cardFlip', 'secret', cardObj.slot);
  spawnFlipBurst(cardObj);
  triggerStageImpact('secret');

  if (!silentBanner) {
    const shortName = String(def.signer || '').split(' · ')[0].trim() || '匿名同学';
    showPullBanner(copyTexts.bannerKicker, `您抽到来自 ${shortName} 写的信`);
  }

  updateDockButtons();

  // 翻牌后、且本次拆包还没放大过：显示「点击卡片可放大」呼吸提示
  if (zoomHint && !zoomHintDismissed) {
    zoomHint.hidden = false;
  }
}

function spawnPackCards() {
  zoomedCard = null;
  dismissShowcaseCard();

  const entries = currentPackRoll.entries;
  const maxTearY = Math.max(...tearVertices.map((q) => q[1]));

  cards = entries.map((entry, idx) => {
    const { def, foilVariant } = entry;
    const meta = RARITY_META[def.rarity];
    const el = document.createElement('div');
    el.className = 'card rarity-secret variant-prism unrevealed'; // 统一欧皇卡面
    const pal = paletteForCard(def); // 随机套色：与 night / kind 无关
    el.style.setProperty('--card-frame-bg', pal.frameBg);
    el.style.setProperty('--card-plaque-bg', pal.plaqueBg || 'rgba(20, 20, 28, 0.92)');
    el.style.setProperty('--card-edge-color', pal.edgeColor);
    el.style.setProperty('--card-text-color', pal.textColor);
    el.style.setProperty('--card-window-bg', pal.windowBg);
    el.style.setProperty('--aura-color', GOD_AURA);
    el.innerHTML = buildCardMarkup(def, { foilVariant });
    applyGoodnightText(el, def);
    el.setAttribute('role', 'button');
    el.setAttribute('aria-label', '未翻开的晚安信卡，点击翻开揭晓。');
    el.style.zIndex = String(entries.length - idx);
    el.tabIndex = 0;

    const cardObj = {
      el,
      def,
      foilVariant,
      idx,
      slot: entries.length - 1 - idx,
      faceEl: el.querySelector('.card-face'),
      newBadgeEl: el.querySelector('.new-badge'),
      eyes: [...el.querySelectorAll('.rig-eye')],
      nextBlink: clockSec + rand(0.8, 3.2),
      phase: 'inside',
      revealed: false,
      frontShown: false,
      flippedAt: -10,
      autoFlipScheduled: false,
      hovered: false,
      wasHovered: false,
      kbFocused: false,
      hx: 0.5,
      hy: 0.5,
      touchHoldUntil: 0,
      flip: new SpringValue(180, 0.46, 0.24),
      pose: createSpringGroup(
        {
          x: packPose.x.x,
          y: packPose.y.x + packHeight * ((maxTearY + 39.0) / 100 - 0.5),
          z: 3.5 - idx * 1.75,
          rx: 0,
          ry: 0,
          rz: packPose.rz.x,
          s: 0.94,
        },
        0.55,
        0.22
      ),
    };

    el.addEventListener('focus', () => {
      cardObj.kbFocused = el.matches(':focus-visible');
    });
    el.addEventListener('blur', () => {
      cardObj.kbFocused = false;
    });
    el.addEventListener('click', (e) => {
      if (cardObj.phase !== 'fanned') return;
      e.stopPropagation();
      if (!cardObj.revealed) {
        flipCard(cardObj);
        return;
      }
      if (clockSec - cardObj.flippedAt < 0.24) return;
      sound.call('click');
      zoomedCard = zoomedCard === cardObj ? null : cardObj;
      // 首次放大后隐藏「点击卡片可放大」提示，本次拆包内不再显示
      if (zoomedCard && zoomHint) {
        zoomHintDismissed = true;
        zoomHint.hidden = true;
      }
    });

    return cardObj;
  });

  for (const c of cards.slice().reverse()) scene.append(c.el);

  if (prefersReducedMotion) {
    for (const c of cards) {
      c.phase = 'fanned';
      c.fan = computeFanSlot(c);
      c.el.classList.add('settled');
      for (const [k, val] of Object.entries(c.fan)) {
        c.pose[k].x = c.pose[k].to = val;
      }
      if (RARITY_META[c.def.rarity].autoFlip && !c.foilVariant) {
        flipCard(c, { silentBanner: true });
      }
    }
  }
}

function scheduleCardAutoFlipIfCommon(c) {
  if (c.autoFlipScheduled) return;
  c.autoFlipScheduled = true;
  // 普通无异画卡自动轻盈翻开，把交互焦点留给发光高罕悬念卡
  if (RARITY_META[c.def.rarity].autoFlip && !c.foilVariant) {
    setTimeout(() => {
      if (cards.includes(c) && !c.revealed) {
        flipCard(c, { silentBanner: true });
      }
    }, 110 + c.slot * 85);
  }
}

function beginCardOrbit() {
  orbitStartedAt = clockSec;
  scene.classList.add('flat');
  sound.call('swirl', ORBIT_DURATION);

  for (const c of cards) {
    const p = c.pose;
    const f = (c.fan = computeFanSlot(c));
    Object.assign(c, {
      phase: 'orbit',
      orbitStart: clockSec + c.idx * 0.03,
      startX: p.x.x,
      startY: p.y.x,
      ejectVy: p.y.v,
      startRz: p.rz.x,
      ringAngle: (-c.slot * 2 * Math.PI) / cards.length,
      endAngle: Math.PI / 2 - (c.slot - (cards.length - 1) / 2) * 0.55,
    });
    c.landAt = c.orbitStart + ORBIT_DURATION;
    p.s.to = f.s;
    for (const k of Object.keys(p)) {
      if (k !== 's') p[k].k = p[k].c = p[k].v = 0;
    }
  }
}

function stepCardOrbit(c) {
  const p = c.pose;
  const f = c.fan;
  const u = clamp((clockSec - c.orbitStart) / ORBIT_DURATION, 0, 1);
  const easeTurn = 1 - Math.pow(1 - u, 2);
  const blendFan = smoothStep(0.52, 1, u);
  const ringWeight = Math.sin(Math.min(1, u / 0.42) * (Math.PI / 2)) * (1 - blendFan);

  const angle = c.endAngle + (1 - easeTurn) * (c.ringAngle - c.endAngle + Math.PI * 2.5);
  const sinA = Math.sin(angle);
  const cosA = Math.cos(angle);
  const radiusX = Math.min(window.innerWidth * 0.33, 430);
  const decelY = c.startY + (c.ejectVy / 9) * (1 - Math.exp(-9 * Math.max(0, clockSec - c.orbitStart)));
  const centerY = decelY + (-window.innerHeight * 0.025 - decelY) * smoothStep(0, 0.42, u);

  p.x.x = c.startX * (1 - blendFan) + f.x * blendFan + cosA * radiusX * ringWeight;
  p.y.x = centerY * (1 - blendFan) + f.y * blendFan + sinA * radiusX * 0.2 * ringWeight;
  p.z.x = f.z * blendFan + sinA * 300 * ringWeight;
  p.rz.x = c.startRz * (1 - blendFan) + f.rz * blendFan - cosA * 8 * ringWeight;
  p.ry.x = -cosA * 26 * ringWeight;
  p.rx.x = 7 * ringWeight;

  if (u === 1) {
    c.phase = 'fanned';
    c.el.classList.add('settled');
    for (const k of Object.keys(p)) p[k].configure(0.5, 0.22);
    sound.call('cardLand', c.slot);
    scheduleCardAutoFlipIfCommon(c);
  }
}

function hitTestHoveredCard() {
  if (showcaseCard) {
    const cardW = packWidth * 0.84 * 1.35;
    const cardH = cardW * 1.4;
    showcaseCard.hx = clamp((pointer.x - window.innerWidth / 2) / cardW + 0.5, 0, 1);
    showcaseCard.hy = clamp((pointer.y - window.innerHeight * 0.46) / cardH + 0.5, 0, 1);
    return showcaseCard;
  }

  if (zoomedCard) {
    const cardW = packWidth * 0.84 * 1.38;
    const cardH = cardW * 1.4;
    const hx = (pointer.x - window.innerWidth / 2) / cardW + 0.5;
    const hy = (pointer.y - window.innerHeight * 0.46) / cardH + 0.5;
    zoomedCard.hx = clamp(hx, 0, 1);
    zoomedCard.hy = clamp(hy, 0, 1);
    return zoomedCard;
  }

  let picked = null;
  for (const c of cards) {
    if (c.phase !== 'fanned') continue;
    const f = c.fan;
    const persp = 1400 / (1400 - f.z);
    const rad = (f.rz * Math.PI) / 180;
    const cos = Math.cos(rad);
    const sin = Math.sin(rad);
    const w = packWidth * 0.84 * f.s * persp;
    const h = w * 1.4;
    const dx = pointer.x - (window.innerWidth / 2 + f.x * persp);
    const dy = pointer.y - (window.innerHeight * 0.4 + (window.innerHeight * 0.1 + f.y) * persp);
    const hx = (dx * cos + dy * sin) / w + 0.5;
    const hy = (dy * cos - dx * sin) / h + 0.5;
    if (hx >= 0 && hx <= 1 && hy >= 0 && hy <= 1 && (!picked || f.z >= picked.fan.z)) {
      picked = c;
      c.hx = hx;
      c.hy = hy;
    }
  }
  return picked;
}

/* ---------- 图鉴弹窗渲染与 3D 独立检视 ---------- */
function spawnShowcaseCard(def, foilLabel = null) {
  dismissShowcaseCard();
  const foilVariant = GOD_FOIL; // 放大检视也统一欧皇卡面
  const el = document.createElement('div');
  el.className = 'card rarity-secret variant-prism settled revealed front-visible is-showcase';
  const pal = paletteForCard(def); // 放大检视沿用该卡本次加载随机到的那套配色
  el.style.setProperty('--card-frame-bg', pal.frameBg);
  el.style.setProperty('--card-plaque-bg', pal.plaqueBg || 'rgba(20, 20, 28, 0.92)');
  el.style.setProperty('--card-edge-color', pal.edgeColor);
  el.style.setProperty('--card-text-color', pal.textColor);
  el.style.setProperty('--card-window-bg', pal.windowBg);
  el.innerHTML = buildCardMarkup(def, { foilVariant });
  applyGoodnightText(el, def);
  el.style.zIndex = '45';
  // 挂在 body 上：陈列台状态下 .stage 整体 visibility:hidden，挂到 scene 会看不见
  el.classList.add('showcase-card');
  document.body.append(el);

  showcaseCard = {
    el,
    def,
    faceEl: el.querySelector('.card-face'),
    hx: 0.5,
    hy: 0.5,
    pose: createSpringGroup({ x: 0, y: 24, z: 60, rx: 0, ry: -24, rz: 0, s: 0.85 }, 0.48, 0.24),
  };
  showcaseCard.pose.y.to = -window.innerHeight * 0.03;
  showcaseCard.pose.z.to = 270;
  showcaseCard.pose.ry.to = 0;
  showcaseCard.pose.s.to = Math.min(1.42, (window.innerWidth * 0.86) / (packWidth * 0.84));

  // 陈列台状态下主循环是暂停的（首页零逐帧开销），但检视卡要靠 tick 更新 3D 姿态 ⇒ 临时恢复
  resumeStageLoop();

  el.addEventListener('click', (e) => {
    e.stopPropagation();
    // 全文滚动区内的点击不关闭检视，避免阅读长信时误触
    if (e.target.closest('.gn-body')) return;
    sound.call('click');
    dismissShowcaseCard();
  });
}

function dismissShowcaseCard() {
  if (!showcaseCard) return;
  showcaseCard.el.remove();
  showcaseCard = null;
  // 检视卡关闭后，若仍在陈列台（首页）则把主循环重新暂停，恢复零逐帧开销
  if (document.body.classList.contains('gallery-open')) pauseStageLoop();
}

/* ---------- 图鉴点卡 → 跳到拆包台单卡检视 ----------
   需求：点卡册里的已解锁卡片 ⇒ 关闭卡册、切到拆包台、把该卡铺在拆卡台上展示完整卡面
   （可滚动读全文、可点开放大），但不执行拆包流程（不播撕开动画、不进 idle→tear）。 */
function showCardOnStage(def) {
  dismissShowcaseCard();
  resetStageCards(); // 清场：旧卡、旧按钮
  hidePackGallery(); // 离开陈列台（移除 body.gallery-open ⇒ #stage 可见）+ 恢复主循环

  const foilVariant = GOD_FOIL; // 检视卡与拆包出卡统一欧皇卡面
  const el = document.createElement('div');
  el.className = 'card rarity-secret variant-prism settled revealed front-visible';
  const pal = paletteForCard(def); // 沿用该卡本次加载随机到的那套配色
  el.style.setProperty('--card-frame-bg', pal.frameBg);
  el.style.setProperty('--card-plaque-bg', pal.plaqueBg || 'rgba(20, 20, 28, 0.92)');
  el.style.setProperty('--card-edge-color', pal.edgeColor);
  el.style.setProperty('--card-text-color', pal.textColor);
  el.style.setProperty('--card-window-bg', pal.windowBg);
  el.style.setProperty('--aura-color', GOD_AURA);
  el.innerHTML = buildCardMarkup(def, { foilVariant });
  applyGoodnightText(el, def);
  el.setAttribute('role', 'button');
  el.setAttribute('aria-label', `${def.name}，点击可放大检视。`);
  el.tabIndex = 0;

  const cardObj = {
    el,
    def,
    foilVariant,
    idx: 0,
    slot: 0,
    faceEl: el.querySelector('.card-face'),
    newBadgeEl: el.querySelector('.new-badge'),
    eyes: [...el.querySelectorAll('.rig-eye')],
    nextBlink: clockSec + rand(0.8, 3.2),
    phase: 'fanned',
    revealed: true,
    frontShown: true,
    flippedAt: -10,
    autoFlipScheduled: false,
    hovered: false,
    wasHovered: false,
    kbFocused: false,
    hx: 0.5,
    hy: 0.5,
    touchHoldUntil: 0,
    flip: new SpringValue(0, 0.46, 0.24),
    pose: createSpringGroup({ x: 0, y: 0, z: 0, rx: 0, ry: 0, rz: 0, s: 1 }, 0.5, 0.22),
  };

  el.addEventListener('click', (e) => {
    e.stopPropagation();
    // 全文滚动区内的点击不放大，避免阅读长信时误触
    if (e.target.closest('.gn-body')) return;
    sound.call('click');
    zoomedCard = zoomedCard === cardObj ? null : cardObj;
    if (zoomedCard && zoomHint) {
      zoomHintDismissed = true;
      zoomHint.hidden = true;
    }
  });

  cards = [cardObj];
  scene.classList.add('flat'); // 舞台进入平面透视，和拆包后卡牌铺在台面上同一套 3D 姿态
  scene.append(el);
  cardObj.fan = computeFanSlot(cardObj);
  for (const [k, val] of Object.entries(cardObj.fan)) {
    cardObj.pose[k].x = cardObj.pose[k].to = val;
  }
  el.style.zIndex = '10';

  // 拆包台形态：卡包本体不参与、不播撕开动画，只留这一张可读可放大的信卡
  stageState = 'spread';
  pack.style.visibility = 'hidden';
  jetAnchor.style.visibility = 'hidden';
  pullBanner.hidden = true;
  zoomHintDismissed = false;
  if (zoomHint) zoomHint.hidden = false;
  gestureHint.textContent = '';
  gestureHint.classList.add('hidden');
  flipAllBtn.hidden = true;
  againBtn.hidden = true;
  if (backToGalleryBtn) backToGalleryBtn.hidden = false;
  if (controlConsole) controlConsole.hidden = false;

  resumeStageLoop(); // 拆包台视图下主循环必须跑（3D 姿态逐帧更新）
}

function renderBinderGrid() {
  const unlockedCount = countOwnedInPool();
  binderStatsText.textContent = `图鉴 ${unlockedCount} / ${CARD_POOL.length}`;

  binderGrid.replaceChildren();
  // 第 1 格固定放「想抽自己的？」按钮，不放卡片
  binderGrid.append(buildSelfDrawSlot());
  const poolOrder = new Map(CARD_POOL.map((c, i) => [c.id, i]));
  // 已抽中的卡从第 2 格开始按编号从小到大依次排（✦4、✦21、✦49…），未抽中的排在后面保持原顺序
  const orderedPool = [...CARD_POOL].sort((a, b) => {
    const ra = binderState.owned[a.id];
    const rb = binderState.owned[b.id];
    if (Boolean(ra) !== Boolean(rb)) return ra ? -1 : 1;
    if (ra && rb) {
      const na = Number(a.displayNo || a.no) || 0;
      const nb = Number(b.displayNo || b.no) || 0;
      if (na !== nb) return na - nb;
    }
    return poolOrder.get(a.id) - poolOrder.get(b.id);
  });
  for (const def of orderedPool) {
    const rec = binderState.owned[def.id];
    const unlocked = Boolean(rec);
    const btn = document.createElement('button');
    btn.className = `binder-slot ${unlocked ? 'unlocked is-god' : 'locked'}`;
    btn.type = 'button';
    btn.dataset.cardId = def.id;
    btn.disabled = !unlocked;
    if (unlocked) {
      const pal = paletteForCard(def); // 图鉴格也用同一套随机配色
      btn.style.setProperty('--slot-bg', pal.frameBg);
      btn.style.setProperty('--slot-plaque', pal.plaqueBg);
      btn.style.setProperty('--slot-ink', pal.textColor);
      btn.style.setProperty('--slot-win', pal.windowBg);
    }

    const art = document.createElement('div');
    art.className = 'binder-art';
    if (unlocked) {
      const foil = document.createElement('span');
      foil.className = 'binder-foil-pill';
      // 顶部金色胶囊：统一显示「2027晚安计划」（取后台可配的横幅主标文案）
      foil.textContent = copyTexts.bannerKicker;
      art.append(foil);
    }
    const mark = document.createElement('span');
    mark.className = 'binder-art-mark';
    mark.textContent = unlocked ? (def.paragraph ? `P${String(def.paragraph).padStart(2, '0')}` : (def.displayNo || def.no) ? `✦ ${def.displayNo || def.no}` : def.theme || '晚安') : '?';
    art.append(mark);
    btn.append(art);

    const plaque = document.createElement('div');
    plaque.className = 'binder-plaque';
    const name = document.createElement('span');
    name.className = 'binder-meta-name';
    // 铭牌上排：谁写的（署名第一截，去掉「· 校墙」后缀；没有署名时退回卡片名）
    const author = String(def.signer || def.name || '').split(' · ')[0].trim() || def.name || '匿名同学';
    // 铭牌下排：所属校墙（没有校墙就不显示这一行，不拿「晚安计划」占位）
    const wall = String(def.wall || def.school || '').trim();
    name.textContent = unlocked ? author : 'UNREVEALED';
    name.title = unlocked ? author : '';
    const sub = document.createElement('div');
    sub.className = 'binder-meta-sub';
    const serial = document.createElement('span');
    serial.textContent = unlocked ? wall : '';
    serial.title = unlocked ? wall : '';
    sub.append(serial); // 不再显示稀有度标记
    sub.style.display = !unlocked || wall ? '' : 'none';
    plaque.append(name, sub);
    btn.append(plaque);
    binderGrid.append(btn);
  }
}

const SELF_DRAW_NOT_FOUND = '没有查询到您的报名信息';

function buildSelfDrawSlot() {
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'binder-slot binder-self-slot';
  btn.setAttribute('aria-label', '想抽自己的？');
  btn.innerHTML =
    '<span class="binder-self-pill">' + copyTexts.bannerKicker + '</span>' +
    '<span class="binder-self-body">' +
      '<svg class="binder-self-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
        '<rect x="3" y="5.5" width="18" height="13" rx="2.2"></rect><path d="M3.6 6.8 12 13l8.4-6.2"></path>' +
      '</svg>' +
      '<span class="binder-self-text">想抽自己的？</span>' +
    '</span>' +
    '<span class="binder-self-foot">填写报名邮箱</span>';
  btn.addEventListener('click', (e) => {
    e.stopPropagation();
    sound.call('click');
    openSelfMailModal();
  });
  return btn;
}

/* ---------- 想抽自己的？：邮箱匹配报名信息 → 跳拆包台拆自己的卡（不占每日额度） ---------- */
let selfMailModal = null;
let selfMailInput = null;
let selfMailCodeInput = null;
let selfMailMsg = null;
let selfMailSubmitBtn = null;
let selfMailQuerying = false;

function ensureSelfMailModal() {
  if (selfMailModal) return;
  const wrap = document.createElement('div');
  wrap.className = 'self-mail-backdrop';
  wrap.hidden = true;
  wrap.innerHTML =
    '<div class="self-mail-dialog" role="dialog" aria-modal="true" aria-labelledby="selfMailTitle">' +
      '<button type="button" class="self-mail-close" aria-label="关闭">×</button>' +
      '<p class="self-mail-kicker">想抽自己的？</p>' +
      '<h3 class="self-mail-title" id="selfMailTitle">凭邮箱拆开属于你的晚安信</h3>' +
      '<p class="self-mail-desc">输入报名时填写的邮箱，匹配到报名信息就会跳到拆包台拆你自己的那张信，不计入每日抽卡次数。</p>' +
      '<form class="self-mail-form" novalidate>' +
        '<label class="self-mail-label" for="selfMailEmailInput">报名邮箱</label>' +
        '<input class="self-mail-input" id="selfMailEmailInput" type="email" inputmode="email" autocomplete="email" placeholder="请输入报名时填写的邮箱">' +
        '<label class="self-mail-label" for="selfMailCodeInput">邮箱验证码（证明邮箱所有权）</label>' +
        '<div class="self-mail-code-row">' +
          '<input class="self-mail-input" id="selfMailCodeInput" type="text" inputmode="numeric" maxlength="6" autocomplete="one-time-code" placeholder="6 位验证码">' +
          '<button type="button" class="self-mail-btn secondary" id="selfMailSendCodeBtn">获取验证码</button>' +
        '</div>' +
        '<p class="self-mail-msg" aria-live="polite"></p>' +
        '<div class="self-mail-actions">' +
          '<button type="button" class="self-mail-btn secondary">取消</button>' +
          '<button type="submit" class="self-mail-btn primary">查询并拆包</button>' +
        '</div>' +
      '</form>' +
    '</div>';
  document.body.append(wrap);
  selfMailModal = wrap;
  selfMailInput = wrap.querySelector('#selfMailEmailInput');
  selfMailCodeInput = wrap.querySelector('#selfMailCodeInput');
  selfMailMsg = wrap.querySelector('.self-mail-msg');
  selfMailSubmitBtn = wrap.querySelector('button[type="submit"]');
  wrap.querySelector('#selfMailSendCodeBtn').addEventListener('click', sendSelfMailCode);

  wrap.addEventListener('click', (e) => {
    if (e.target === wrap || e.target.closest('.self-mail-close') || e.target.closest('.self-mail-btn.secondary')) {
      closeSelfMailModal();
    }
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && selfMailModal && !selfMailModal.hidden) {
      e.stopPropagation();
      closeSelfMailModal();
    }
  }, true);
  wrap.querySelector('form').addEventListener('submit', (e) => {
    e.preventDefault();
    submitSelfMail();
  });
}

function openSelfMailModal() {
  ensureSelfMailModal();
  selfMailMsg.textContent = '';
  selfMailMsg.className = 'self-mail-msg';
  selfMailSubmitBtn.disabled = false;
  selfMailQuerying = false;
  selfMailModal.hidden = false;
  window.setTimeout(() => selfMailInput && selfMailInput.focus(), 40);
}

function closeSelfMailModal() {
  if (selfMailModal) selfMailModal.hidden = true;
}

async function sendSelfMailCode() {
  const email = (selfMailInput.value || '').trim();
  if (!email || !email.includes('@')) {
    selfMailMsg.textContent = '请先输入有效的报名邮箱';
    selfMailMsg.className = 'self-mail-msg is-error';
    selfMailInput.focus();
    return;
  }
  selfMailMsg.textContent = '正在发送验证码…';
  selfMailMsg.className = 'self-mail-msg is-loading';
  try {
    const url = new URL('/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/my-card/send-code', location.origin);
    const res = await fetch(url, {
      method: 'POST',
      headers: { accept: 'application/json', 'content-type': 'application/json' },
      body: JSON.stringify({ email }),
      cache: 'no-store',
    });
    const data = res.ok ? await res.json() : null;
    if (data && data.ok === false && data.reason) {
      selfMailMsg.textContent = data.message || '验证码发送失败';
      selfMailMsg.className = 'self-mail-msg is-error';
      return;
    }
    selfMailMsg.textContent = res.ok ? '验证码已发送到报名邮箱，请在 10 分钟内填写' : '验证码发送失败，请稍后再试';
    selfMailMsg.className = res.ok ? 'self-mail-msg' : 'self-mail-msg is-error';
    if (res.ok && selfMailCodeInput) selfMailCodeInput.focus();
  } catch (err) {
    selfMailMsg.textContent = '验证码发送失败，请稍后再试';
    selfMailMsg.className = 'self-mail-msg is-error';
  }
}

async function submitSelfMail() {
  if (selfMailQuerying) return;
  const email = (selfMailInput.value || '').trim();
  if (!email || !email.includes('@')) {
    selfMailMsg.textContent = '请输入有效的邮箱地址';
    selfMailMsg.className = 'self-mail-msg is-error';
    selfMailInput.focus();
    return;
  }
  const code = (selfMailCodeInput && selfMailCodeInput.value || '').trim();
  if (!/^\d{6}$/.test(code)) {
    selfMailMsg.textContent = '请先获取并填写 6 位邮箱验证码';
    selfMailMsg.className = 'self-mail-msg is-error';
    if (selfMailCodeInput) selfMailCodeInput.focus();
    return;
  }
  selfMailQuerying = true;
  selfMailSubmitBtn.disabled = true;
  selfMailMsg.textContent = '正在验证邮箱并查询报名信息…';
  selfMailMsg.className = 'self-mail-msg is-loading';
  try {
    const url = new URL('/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/my-card', location.origin);
    const res = await fetch(url, {
      method: 'POST',
      headers: { accept: 'application/json', 'content-type': 'application/json' },
      body: JSON.stringify({ email, code }),
      cache: 'no-store',
    });
    const data = res.ok ? await res.json() : null;
    const row = data && data.found && data.card ? data.card : null;
    const def = row ? CARD_BY_ID.get(row.id) : null;
    if (def) {
      closeSelfMailModal();
      closeBinder();
      startOwnCardDraw(def);
      return;
    }
    selfMailMsg.textContent = data && data.error === 'invalid_code'
      ? '验证码错误或已过期，请重新获取'
      : (res.ok ? SELF_DRAW_NOT_FOUND : '查询失败，请稍后再试');
    selfMailMsg.className = 'self-mail-msg is-error';
  } catch (err) {
    selfMailMsg.textContent = '查询失败，请稍后再试';
    selfMailMsg.className = 'self-mail-msg is-error';
  } finally {
    selfMailQuerying = false;
    selfMailSubmitBtn.disabled = false;
  }
}

function startOwnCardDraw(def) {
  activePack = PACKS.find((p) => (p.ids || []).includes(def.id)) || activePack || PACKS[0];
  forcedPackDef = def;
  luckArmed = false;
  resetStageCards();
  hidePackGallery();
  enterFreshPack();
  const author = String(def.signer || def.name || '').split(' · ')[0].trim() || def.name || copyTexts.packTag;
  if (gestureHint) {
    gestureHint.textContent = `${author} · 这是你自己的信，撕开看看（不计入每日次数）`;
  }
  liveStatus.textContent = '已定位到你自己的晚安信卡包，撕开卡包即可拆信（不计入每日抽卡次数）。';
}

/* 顶部工具簇：在声音按钮（#muteBtn）前面插入「抽自己的」按钮，点击直接弹邮箱查询 */
function ensureSelfTopBtn() {
  const muteBtn = document.getElementById('muteBtn');
  if (!muteBtn || document.getElementById('selfDrawTopBtn')) return;
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.id = 'selfDrawTopBtn';
  btn.className = 'util-btn util-self-btn';
  btn.setAttribute('aria-label', '想抽自己的？');
  btn.title = '想抽自己的？';
  btn.innerHTML =
    '<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">' +
      '<rect x="3" y="5.5" width="18" height="13" rx="2.2"></rect><path d="M3.6 6.8 12 13l8.4-6.2"></path>' +
    '</svg><span>抽自己的</span>';
  btn.addEventListener('click', (e) => {
    e.stopPropagation();
    sound.call('click');
    openSelfMailModal();
  });
  muteBtn.parentNode.insertBefore(btn, muteBtn);
}
ensureSelfTopBtn();

function openBinder() {
  sound.call('click');
  renderBinderGrid();
  binderModal.hidden = false;
}

function closeBinder() {
  if (binderModal.hidden) return;
  binderModal.hidden = true;
}

binderBtn.addEventListener('click', (e) => {
  e.stopPropagation();
  dismissShowcaseCard();
  openBinder();
});

closeBinderBtn.addEventListener('click', () => {
  sound.call('click');
  closeBinder();
});

binderBackdrop.addEventListener('click', closeBinder);

resetBinderBtn.addEventListener('click', () => {
  if (!allowResetArchive) return;
  sound.call('click');
  binderState = { packsOpened: 0, pitySinceUltra: 0, owned: {} };
  saveBinderState();
  updateHud();
  renderBinderGrid();
});

binderGrid.addEventListener('click', (e) => {
  const slotBtn = e.target.closest('.binder-slot.unlocked');
  if (!slotBtn) return;
  const def = CARD_POOL.find((c) => c.id === slotBtn.dataset.cardId);
  if (!def) return;
  sound.call('click');
  closeBinder();

  const onStage = stageState === 'spread' && cards.find((c) => c.def.id === def.id && c.revealed);
  if (onStage) {
    zoomedCard = onStage;
  } else {
    // 跳到拆包台展示该卡（不拆包、不播撕开动画）
    showCardOnStage(def);
  }
});

function syncPackGodVisual() {
  const isGod = Boolean(currentPackRoll?.isGodPack);
  pack.classList.toggle('god-pack', isGod);
  packAura.classList.toggle('god-mode', isGod && (stageState === 'enter' || stageState === 'idle'));
  // 金色胶囊文案（后台可配）
  if (editionTag) editionTag.textContent = copyTexts.packTag;
}

/* ---------- 新卡包入场与撕包事件 ---------- */
function enterFreshPack() {
  stageState = 'enter';
  zoomedCard = null;
  dismissShowcaseCard();
  pullBanner.hidden = true;
  // 重置「点击卡片可放大」提示：本次拆包重新显示，放大一次后再隐藏
  zoomHintDismissed = false;
  if (zoomHint) zoomHint.hidden = true;

  currentTheme = activePack?.theme || PACK_THEMES[0];

  if (forcedPackDef) {
    const ownDef = forcedPackDef;
    forcedPackDef = null;
    currentPackRoll = {
      entries: [{ def: ownDef, foilVariant: GOD_FOIL }],
      isGodPack: false,
      maxRank: (RARITY_META[ownDef.rarity] && RARITY_META[ownDef.rarity].rank) || 1,
      topRarity: ownDef.rarity || 'common',
      isOwnCard: true,
    };
  } else {
    currentPackRoll = generatePackRoll({ forceGod: luckArmed });
  }

  // 拆包舞台卡包统一用彩色铝箔主题（不再跟 4 个包主题换色），与首页陈列台同款
  applyColorFoil(pack);
  randomizeFoilShading(pack.style);
  generateTearLine();
  syncPackGodVisual();
  updateHud();

  gestureHint.textContent = `${activePack?.name || copyTexts.packTag} · ${copyTexts.hintEnter}`;
  gestureHint.classList.remove('hidden');
  flipAllBtn.hidden = true;
  againBtn.hidden = true;
  if (backToGalleryBtn) backToGalleryBtn.hidden = true;
  if (controlConsole) controlConsole.hidden = true;

  for (const f of pouchFaces) f.style.clipPath = '';
  bodyLip.style.clipPath = '';
  for (const seg of stripSegments) {
    seg.el.hidden = true;
    seg.locked = false;
    seg.el.style.transform = '';
  }
  for (const g of gussetSlices) g.el.style.top = g.defaultTop + '%';

  tearFlap.className = 'tear-flap';
  tearFlap.style.transform = '';
  lightJet.style.cssText = '';
  pack.style.visibility = '';
  jetAnchor.style.visibility = '';
  pack.classList.remove('tearing', 'wincing', 'tugging');
  scene.classList.remove('flat');

  initLightJet();
  if (!prefersReducedMotion) {
    preloadConfettiPool(currentPackRoll.isGodPack);
    sound.call('packArrive');
  }

  grabZone.disabled = false;
  packFall = null;
  stripFlight = null;
  dragSession = null;
  orbitStartedAt = 0;
  tearState.prevP = 0;
  tearState.dir = 1;

  for (const s of [tearState.p, tearState.zAngle, tearState.xAngle, squeezeSpring, jetGlowSpring, ...Object.values(packPose)]) {
    s.x = s.to = s.v = 0;
  }
  for (const s of Object.values(packPose)) s.configure(0.7, 0.28);

  if (!prefersReducedMotion && !skipEnterSwing) {
    packPose.x.x = window.innerWidth * 0.62;
    packPose.y.x = -50;
    packPose.ry.x = -200;
    packPose.rz.x = 16;
  }

  clearTimeout(enterTimer);
  enterTimer = setTimeout(() => {
    stageState = 'idle';
  }, prefersReducedMotion ? 0 : 900);
}

function activateTearingFeedback() {
  gestureHint.classList.add('hidden');
  packAura.classList.remove('active', 'god-mode');
  if (!pack.classList.contains('wincing')) sound.call('ouch');
  tearFlap.classList.add('visible');
  pack.classList.remove('tugging');
  pack.classList.add('tearing', 'wincing');
}

function autoCompleteTear(responseSec) {
  tearState.p.configure(responseSec);
  tearState.p.to = 1;
  tearState.zAngle.to = rand(14, 30);
  tearState.xAngle.to = -rand(20, 44);
}

function triggerPackBurst() {
  if (dragSession && grabZone.hasPointerCapture(dragSession.id)) {
    grabZone.releasePointerCapture(dragSession.id);
  }
  stageState = 'open';
  openedAtSec = clockSec;
  dragSession = null;
  packAura.classList.remove('active', 'god-mode');

  // 结算开包计数与保底进度
  binderState.packsOpened += 1;
  if (currentPackRoll.maxRank >= 4) {
    binderState.pitySinceUltra = 0;
  } else {
    binderState.pitySinceUltra += 1;
  }
  luckArmed = false;
  saveBinderState();
  updateHud();

  // 上报服务端扣减每日额度（无后端时静默忽略），并同步本地 remaining；
  // 「想抽自己的」拆自己的卡不计入每日额度，直接跳过上报（服务端自然也不加计数）
  const drawnDef = currentPackRoll.entries[0].def;
  if (!currentPackRoll.isOwnCard) recordDraw(drawnDef.id).then((r) => {
    if (r && r.ok) {
      drawState = drawState || {};
      drawState.remaining = r.remaining;
      drawState.usedToday = r.usedToday;
      drawLimitExhausted = Boolean(drawState.dailyDrawLimit > 0 && drawState.remaining <= 0);
      updateDrawLimitUi();
    } else if (r && r.reason === 'quota_exhausted') {
      // 额度已用尽：拉一次最新状态，让卡包置灰
      refreshDrawState();
    } else if (r && r.reason === 'invalid_card') {
      // HALO-353：后端明确告知卡已不在公开池，给出可懂提示而不是笼统「额度可能不扣」
      showPullBanner('卡片已失效', r.message || '这张卡已不在公开交换卡池中，请刷新页面后重试', 4200);
    } else if (r && (r.reason === 'duplicate_card' || r.reason === 'duplicate_request')) {
      showPullBanner('提示', r.message || '重复抽卡请求，请重新抽卡', 3200);
    } else if (drawState && drawState.dailyDrawLimit > 0 && pullBanner.hidden) {
      // 上报失败（403/500/网络）：别让用户以为额度已扣 —— 提示一次
      showPullBanner('提示', '抽卡记录上报失败，今日额度可能不会扣减', 3200);
    }
  });

  tearState.p.x = tearState.p.to = 1;
  updateTearClips(1);
  grabZone.disabled = true;

  if (currentPackRoll.isGodPack) {
    showPullBanner(copyTexts.bannerKicker, copyTexts.bannerTitle, 3200);
  }

  liveStatus.textContent = `${activePack?.name || currentTheme.name} 已拆开，点击卡背揭晓这 1 封晚安信。`;
  packPose.rx.configure(0.3);
  packPose.ry.configure(0.3);
  packPose.rx.to = 0;
  packPose.ry.to = 0;

  if (prefersReducedMotion) {
    pack.style.visibility = 'hidden';
    jetAnchor.style.visibility = 'hidden';
    tearFlap.className = 'tear-flap';
  } else {
    stripFlight = {
      x: 0,
      y: 0,
      vx: tearState.dir * 245,
      vy: -1880,
      rz: tearState.zAngle.x,
      vrz: 520,
      rx: tearState.xAngle.x,
      vrx: -320,
    };
    packPose.y.v += 320;
    packPose.rz.v -= tearState.dir * 40;
    launchConfetti();

    const [mx, my] = stageToScreen(packPose.x.x, packPose.y.x - packHeight * 0.34, 20);
    shockRings.push(
      { x: mx, y: my, r0: packWidth * 0.22, r1: packWidth * 1.35, age: 0, life: 0.46, color: currentPackRoll.isGodPack ? '#ffd454' : '#5ce6ff', width: 4.2 },
      { x: mx, y: my, r0: packWidth * 0.18, r1: packWidth * 1.65, age: -0.05, life: 0.52, color: '#ff66dc', width: 2.8 }
    );
    emitScreenSparks(mx, my, {
      count: isCoarsePointer ? 24 : 42,
      colors: ['#ffd454', '#ffffff', '#5ce6ff', '#ff66dc', '#4fd9a0'],
      speedMin: 180,
      speedMax: 620,
      gravity: 540,
      lifeMin: 0.36,
      lifeMax: 0.78,
      scaleMin: 0.75,
      scaleMax: 1.5,
    });
    triggerStageImpact(currentPackRoll.isGodPack ? 'secret' : 'ultra');
  }

  spawnPackCards();
  sound.call('setRip', 0);
  sound.call('burst', currentPackRoll.isGodPack);
  if (prefersReducedMotion) {
    for (const c of cards) sound.call('cardLand', c.slot);
  }
}

/* ---------- 指针、横扫翻牌与键盘交互 ---------- */
flipAllBtn.addEventListener('click', (e) => {
  e.stopPropagation();
  sound.call('click');
  const pending = cards
    .filter((c) => !c.revealed)
    .sort((a, b) => RARITY_META[a.def.rarity].rank - RARITY_META[b.def.rarity].rank);
  pending.forEach((c, idx) => {
    setTimeout(() => {
      if (cards.includes(c) && !c.revealed) flipCard(c);
    }, idx * 145);
  });
});

grabZone.addEventListener('pointerdown', (e) => {
  openedByKeyboard = false;
  dismissShowcaseCard();
  if (e.button !== 0 || dragSession) return;
  if (stageState === 'enter') {
    clearTimeout(enterTimer);
    stageState = 'idle';
    squeezeSpring.v -= 6;
    for (const s of Object.values(packPose)) s.configure(0.28, 0.25);
  }
  if (stageState !== 'idle') return;
  grabZone.setPointerCapture(e.pointerId);
  sound.call('grab');
  dragSession = {
    id: e.pointerId,
    x0: e.clientX,
    y0: e.clientY,
    p0: tearState.p.to,
    moved: false,
    dy: 0,
    steer: 0,
  };
});

grabZone.addEventListener('pointermove', (e) => {
  if (!dragSession || e.pointerId !== dragSession.id || stageState !== 'idle') return;
  if (e.pointerType === 'mouse' && !e.buttons) {
    endDrag(e);
    return;
  }

  const dx = e.clientX - dragSession.x0;
  let dy = e.clientY - dragSession.y0;

  if (!dragSession.moved) {
    if (Math.hypot(dx, dy) < 6) return;
    dragSession.moved = true;
    tearState.p.configure(0.1);
    pack.classList.add('tugging');
  }

  if (tearState.p.to === 0) {
    dragSession.dy = dy;
    if (Math.abs(dx) < 8 || Math.abs(dx) < Math.abs(dy) * 0.5) return;
    tearState.dir = dx < 0 ? -1 : 1;
    dragSession.y0 = e.clientY;
    dy = 0;
  }

  activateTearingFeedback();
  const deltaP = (dragSession.p0 ? Math.abs(dx) : dx * tearState.dir) / (packWidth * 0.85);
  tearState.p.to = clamp(dragSession.p0 + deltaP, tearState.p.to, 1);
  tearState.zAngle.to = 6 + tearState.p.to * 14 + clamp(-dy * 0.16, -6, 22);
  tearState.xAngle.to = -(8 + tearState.p.to * 22) - clamp(-dy * 0.2, 0, 24);

  const targetSteer = clamp(dy / Math.max(60, Math.abs(dx)), -0.7, 0.7) * (packWidth / packHeight);
  dragSession.steer += (targetSteer - dragSession.steer) * 0.3;
  steerRemainingTear(dragSession.steer, tearState.p.x, tearState.dir);
});

function endDrag(e) {
  if (!dragSession || (e.pointerId !== undefined && e.pointerId !== dragSession.id)) return;
  didDragMove = dragSession.moved;
  dragSession = null;
  if (!didDragMove || stageState !== 'idle') return;

  if (tearState.p.to > 0.54) {
    autoCompleteTear(0.18);
    return;
  }
  sound.call(pack.classList.contains('wincing') ? 'relief' : 'boing');
  pack.classList.remove('tearing', 'wincing', 'tugging');
  tearState.zAngle.to = 3 + tearState.p.to * 10;
  tearState.xAngle.to = -tearState.p.to * 14;
}

for (const evt of ['pointerup', 'pointercancel', 'lostpointercapture']) {
  grabZone.addEventListener(evt, endDrag);
}

grabZone.addEventListener('click', (e) => {
  if (didDragMove && e.detail) {
    didDragMove = false;
    return;
  }
  if (stageState !== 'idle') return;
  openedByKeyboard = e.detail === 0;
  if (!tearState.p.to) tearState.dir = Math.random() < 0.5 ? -1 : 1;
  activateTearingFeedback();
  autoCompleteTear(tearState.p.to ? 0.18 : 0.52);
});

window.addEventListener('click', (e) => {
  // 图鉴弹窗里点开的检视卡：事件会继续冒泡到 window，
  // 若此处无条件关闭会把刚生成的检视卡立刻移除 ⇒ 这里跳过由图鉴触发的点击
  if (e.target.closest && e.target.closest('#binderGrid, #binderModal')) return;
  if (showcaseCard) dismissShowcaseCard();
  if (zoomedCard) zoomedCard = null;
});

window.addEventListener('pointermove', (e) => {
  const vx = Math.abs(e.clientX - pointer.prevX);
  pointer.prevX = e.clientX;
  pointer.x = e.clientX;
  pointer.y = e.clientY;
  pointer.inside = true;
  pointer.isTouch = e.pointerType !== 'mouse';

  // 未拆封时快速左右晃动指针自动触发摇包验包
  if (stageState === 'idle' && !dragSession && tearState.p.to === 0 && binderModal.hidden) {
    if (vx > 34) {
      pointerShakeEnergy += vx;
      if (pointerShakeEnergy > 290) {
        pointerShakeEnergy = 0;
        shakePackPeek();
      }
    }
  }

  // 扇形阶段按住指针横扫滑过未翻开卡牌即可丝滑连翻
  if (stageState === 'spread' && pointer.down && !zoomedCard && binderModal.hidden) {
    const hit = hitTestHoveredCard();
    if (hit && hit.phase === 'fanned' && !hit.revealed) {
      flipCard(hit);
    }
  }
});

window.addEventListener('pointerdown', (e) => {
  pointer.x = e.clientX;
  pointer.y = e.clientY;
  pointer.prevX = e.clientX;
  pointer.inside = true;
  pointer.down = true;
  pointer.isTouch = e.pointerType !== 'mouse';
  pointer.tapped = true;
});

window.addEventListener('pointerup', () => {
  pointer.down = false;
});
window.addEventListener('pointercancel', () => {
  pointer.down = false;
});

document.documentElement.addEventListener('pointerleave', () => {
  pointer.inside = false;
  pointer.down = false;
});

window.addEventListener('blur', (e) => {
  endDrag(e);
  pointer.inside = false;
  pointer.down = false;
});

window.addEventListener('resize', () => {
  if (!window.innerWidth || !window.innerHeight) return;
  measureStage();
  fitLightJetBounds();
  if (stageState === 'idle' && tearState.p.x > 0) {
    updateTearClips(Math.min(1, tearState.p.x));
  }
  for (const c of cards) {
    if (c.fan) c.fan = computeFanSlot(c);
  }
});

window.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') {
    if (!binderModal.hidden) {
      closeBinder();
      return;
    }
    if (showcaseCard) {
      dismissShowcaseCard();
      return;
    }
    if (zoomedCard) {
      zoomedCard = null;
      return;
    }
  }
  if (stageState !== 'spread' || (e.key !== 'ArrowLeft' && e.key !== 'ArrowRight')) return;
  const step = e.key === 'ArrowLeft' ? -1 : 1;
  const focused = cards.find((c) => c.el === document.activeElement);
  const nextSlot = focused ? clamp(focused.slot + step, 0, cards.length - 1) : step > 0 ? 0 : cards.length - 1;
  cards.find((c) => c.slot === nextSlot)?.el.focus({ preventScroll: true });
  e.preventDefault();
});

/* 收下卡片：右上角「晚安信册」胶囊先浮现 → 卡片飞向它被收纳 → 再打开收纳台 */
function collectCardToBinder(cardObj) {
  if (!cardObj || collectingCard) return;
  const finish = () => {
    collectingCard = null;
    document.body.classList.remove('collecting');
    resetStageCards();
    showPackGallery({ withIntro: true });
    layoutFan();
    renderGalleryProgress();
    openBinder();
  };
  if (prefersReducedMotion) { finish(); return; }
  collectingCard = cardObj;
  cardObj.collecting = true;
  pullBanner.hidden = true;
  if (controlConsole) controlConsole.hidden = true;

  // 1) 右上角胶囊先浮现（拆包页原本隐藏了整条 top-bar，这里临时显示并等它淡入完成）
  document.body.classList.add('collecting');
  const el = cardObj.el;
  requestAnimationFrame(() => {
    window.setTimeout(() => {
      if (!collectingCard) return;
      // 2) 量胶囊真实位置后，把卡片飞过去
      const target = binderBtn.getBoundingClientRect();
      if (!target.width) { finish(); return; }
      // 卡片是 left:50%/top:50% 绝对定位，transform 的 translate 以 stage 中心为原点；
      // 目标必须换算成「binderBtn 中心相对 stage 中心」的偏移，否则卡片会飞向错误方向
      const stageRect = stageEl.getBoundingClientRect();
      const tx = target.left + target.width / 2 - (stageRect.left + stageRect.width / 2);
      const ty = target.top + target.height / 2 - (stageRect.top + stageRect.height / 2);
      el.style.zIndex = '90';
      el.classList.add('is-collecting');
      void el.offsetWidth;
      el.style.transform = `translate3d(${tx}px, ${ty}px, 0px) rotateZ(0deg) rotateX(0deg) rotateY(0deg) scale(0.06)`;
      // 3) 落位：胶囊接收动效 + 音效
      window.setTimeout(() => {
        binderBtn.classList.add('is-receiving');
        sound.call('cardLand', 0);
        window.setTimeout(() => binderBtn.classList.remove('is-receiving'), 480);
      }, 540);
      // 4) 收纳完成 → 打开收纳台
      window.setTimeout(finish, 730);
    }, 340);
  });
}

againBtn.addEventListener('click', (e) => {
  e.stopPropagation();
  sound.call('click');
  if (collectingCard) return;
  const cardObj = cards.find((c) => c.revealed && c.phase === 'fanned') || cards.find((c) => c.revealed) || cards[0];
  collectCardToBinder(cardObj);
});

if (backToGalleryBtn) {
  backToGalleryBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    sound.call('click');
    returnToGallery();
  });
}

/* ---------- 主渲染循环 ---------- */
/* 陈列台打开时暂停拆卡台主循环（首页不再盖在持续渲染的拆卡台上，背后零逐帧开销） */
let stageLoopPaused = false;
let stageRaf = 0;
function pauseStageLoop() {
  stageLoopPaused = true;
  if (stageRaf) { cancelAnimationFrame(stageRaf); stageRaf = 0; }
}
function resumeStageLoop() {
  if (!stageLoopPaused) return;
  stageLoopPaused = false;
  lastFrameMs = performance.now();
  if (!stageRaf) stageRaf = requestAnimationFrame(tick);
}

function tick(nowMs) {
  const dt = Math.min(0.05, (nowMs - lastFrameMs) / 1000);
  lastFrameMs = nowMs;
  clockSec += dt;
  pointerShakeEnergy *= Math.exp(-dt * 4.5);

  const motionScale = prefersReducedMotion ? 0 : 1;
  const isBeingTorn = pack.classList.contains('tearing');
  const verticalTug =
    motionScale && dragSession?.moved && !tearState.p.to
      ? Math.sign(dragSession.dy) * 170 * (1 - 1 / (1 + Math.abs(dragSession.dy) / 170))
      : 0;

  squeezeSpring.to = verticalTug ? -Math.abs(verticalTug) / 90 : isBeingTorn && stageState === 'idle' ? motionScale : 0;

  if (stageState === 'enter' || stageState === 'idle') {
    const dragDamp = dragSession?.moved ? 0.25 : 1;
    const tiltFactor = dragDamp * (prefersReducedMotion ? 0.5 : 1);
    const nx = pointer.inside ? clamp((pointer.x / window.innerWidth) * 2 - 1, -1, 1) : 0;
    const ny = pointer.inside ? clamp((pointer.y / window.innerHeight) * 2 - 1, -1, 1) : 0;

    packPose.y.to = Math.sin(clockSec * 1.4) * 7 * motionScale + verticalTug;
    packPose.ry.to = nx * 22 * tiltFactor;
    packPose.rx.to = -ny * 16 * tiltFactor - squeezeSpring.x * 6;
    packPose.rz.to = Math.sin(clockSec * 0.9) * 1.6 * motionScale - (isBeingTorn && tearState.p.x > 0 ? tearState.dir * tearState.p.x * 3 : 0);

    if (stageState === 'idle' && !dragSession && tearState.p.to < 1 && motionScale && clockSec > nextIdleNudgeSec) {
      packPose.rz.v += (Math.random() < 0.5 ? -1 : 1) * 68;
      if (tearState.p.to > 0) tearState.zAngle.v += 115;
      nextIdleNudgeSec = clockSec + rand(4.2, 7.0);
    }
  }

  if (clockSec > nextBlinkSec) {
    nextBlinkSec = clockSec + rand(2.2, 5.4);
    if (motionScale && !isBeingTorn) triggerBlink(packEyes);
  }

  // 吉祥物瞳孔跟随指针
  {
    const dx = pointer.x - (window.innerWidth / 2 + packPose.x.x);
    const dy = pointer.y - (window.innerHeight / 2 + packPose.y.x - packHeight * 0.02);
    const dist = Math.hypot(dx, dy) || 1;
    const maxShift = pointer.inside ? Math.min(1, dist / 260) * packWidth * 0.035 : 0;
    pupilOffset.x.to = (dx / dist) * maxShift;
    pupilOffset.y.to = (dy / dist) * maxShift;
  }

  // 240Hz 子步进更新全部弹簧
  const allSprings = [
    ...Object.values(packPose),
    ...Object.values(pupilOffset),
    tearState.p,
    tearState.zAngle,
    tearState.xAngle,
    squeezeSpring,
    jetGlowSpring,
    ...jetRibbons.map((r) => r.growth),
    ...cards.flatMap((c) => [...Object.values(c.pose), c.flip]),
    ...(showcaseCard ? Object.values(showcaseCard.pose) : []),
  ];
  const substeps = Math.max(1, Math.ceil(dt * 240));
  const subDt = dt / substeps;
  for (let s = 0; s < substeps; s++) {
    for (const sp of allSprings) sp.step(subDt);
  }

  // 撕裂推进、铝箔裂口星火与音效联动
  if (stageState === 'idle' && tearState.p.x > 0) {
    const p = Math.min(1, tearState.p.x);
    const dp = p - tearState.prevP;
    tearState.prevP = p;

    sound.call('setRip', dp > 0 ? Math.pow(dp / Math.max(dt, 0.004) / 4, 0.6) : 0);

    if (dp > 0 && motionScale) {
      packPose.rz.v += rand(-1, 1) * Math.min(dp, 0.02) * 880;
      packPose.y.v += dp * 410;
      tearState.zAngle.v += dp * 290;
      squeezeSpring.v += dp * 19;
      for (const b of jetRibbons) if (b.active) b.growth.v += dp * 6;

      // 沿撕裂尖端实时迸射铝箔金属与虹彩火花
      sparkCarry += dp * 46;
      const emitCount = Math.min(6, Math.floor(sparkCarry));
      if (emitCount > 0) {
        sparkCarry -= emitCount;
        const tipX = tearState.dir > 0 ? p * 100 : 100 - p * 100;
        const tipY = tearYAt(tipX);
        const [wx, wy, wz] = packLocalToStage(tipX, tipY, 8);
        const [sx, sy] = stageToScreen(wx, wy, wz);
        emitScreenSparks(sx, sy, {
          count: emitCount,
          colors: ['#ffffff', '#dce8ff', '#ffd454', '#5ce6ff', '#ff66dc'],
          speedMin: 70,
          speedMax: 250,
          gravity: 640,
          lifeMin: 0.18,
          lifeMax: 0.42,
          scaleMin: 0.45,
          scaleMax: 0.95,
        });
      }
    }

    if (dp > 0 || Math.abs(tearState.p.v) > 0.001) {
      updateTearClips(p);
    }

    const breeze = dragSession ? 0 : motionScale * (Math.sin(clockSec * 5.3) + Math.sin(clockSec * 8.7) * 0.5);
    tearFlap.style.transform = `rotateZ(${(tearState.zAngle.x + breeze) * tearState.dir}deg) rotateX(${tearState.xAngle.x + breeze * 1.5}deg)`;

    if (p > 0.985 && tearState.p.to >= 1) {
      triggerPackBurst();
    }
  }

  // 彩虹光流步进
  jetGlowSpring.to =
    (stageState === 'idle' && tearState.p.x > 0) || ((stageState === 'open' || stageState === 'spread') && !prefersReducedMotion && !jetDrained)
      ? 1
      : 0;
  if (jetGlowSpring.x > 0.003 || jetGlowSpring.to) {
    lightJet.style.opacity = jetGlowSpring.x.toFixed(3);
    stepLightJet(dt);
  }

  // 撕断封口条抛物线飞走
  if (stripFlight) {
    stripFlight.vy += 2600 * dt;
    stripFlight.x += stripFlight.vx * dt;
    stripFlight.y += stripFlight.vy * dt;
    stripFlight.rz += stripFlight.vrz * dt;
    stripFlight.rx += stripFlight.vrx * dt;
    tearFlap.style.transform = `translate3d(${stripFlight.x}px, ${stripFlight.y}px, 0) rotateZ(${stripFlight.rz * tearState.dir}deg) rotateX(${stripFlight.rx}deg)`;
    if (clockSec - openedAtSec > 1.6) {
      stripFlight = null;
      tearFlap.className = 'tear-flap';
    }
  }

  // 空铝箔袋反冲坠落
  if (stageState === 'open' && !packFall && !prefersReducedMotion && clockSec - openedAtSec > 0.02) {
    packFall = { y: 0, v: (1500 * packHeight) / 420 };
  }
  if (packFall && packFall.y < window.innerHeight) {
    packFall.v += 2800 * dt;
    packFall.y += packFall.v * dt;
    packPose.rz.to = tearState.dir * 9;
  }

  if (pack.style.visibility !== 'hidden') {
    const fallY = packFall ? packFall.y : 0;
    pack.style.transform =
      `translate3d(${packPose.x.x}px, ${packPose.y.x + fallY}px, 0) ` +
      `rotateX(${packPose.rx.x}deg) rotateY(${packPose.ry.x}deg) rotateZ(${packPose.rz.x}deg) ` +
      `scale3d(${1 + 0.03 * squeezeSpring.x}, ${1 - 0.06 * squeezeSpring.x}, 1)`;

    if (!packFall) {
      pack.style.setProperty('--glint-x', clamp(-packPose.ry.x * 0.12, -1.5, 3).toFixed(2));
      pack.style.setProperty('--glint-op', clamp(0.8 - packPose.ry.x * 0.012, 0.45, 1).toFixed(2));
      pack.style.setProperty('--shine-pos', clamp(50 + packPose.ry.x * 1.2, 20, 80).toFixed(1));
      pack.style.setProperty('--shine-op', clamp(0.85 + packPose.rx.x * 0.015, 0.5, 1).toFixed(2));
      pack.style.setProperty('--hue-shift', clamp(packPose.ry.x * 1.2 + packPose.rx.x * 0.8, -22, 22).toFixed(1));
      for (const pEl of packPupils) {
        pEl.style.transform = `translate(${pupilOffset.x.x}px, ${pupilOffset.y.x}px)`;
      }
    }
    if (fallY > window.innerHeight) pack.style.visibility = 'hidden';
  }

  if (!packFall) {
    jetAnchorFrozen = { y: packPose.y.x, rx: packPose.rx.x, ry: packPose.ry.x, rz: packPose.rz.x, sq: squeezeSpring.x };
    jetAnchor.style.transform = pack.style.transform;
  } else if (Math.abs(jetAnchorFrozen.rz) + Math.abs(jetAnchorFrozen.rx) + Math.abs(jetAnchorFrozen.sq) > 0.01) {
    const decay = Math.exp(-dt / 0.05);
    jetAnchorFrozen.rz *= decay;
    jetAnchorFrozen.rx *= decay;
    jetAnchorFrozen.ry *= decay;
    jetAnchorFrozen.sq *= decay;
    jetAnchor.style.transform =
      `translate3d(${packPose.x.x}px, ${jetAnchorFrozen.y}px, 0) ` +
      `rotateX(${jetAnchorFrozen.rx}deg) rotateY(${jetAnchorFrozen.ry}deg) rotateZ(${jetAnchorFrozen.rz}deg) ` +
      `scale3d(${1 + 0.03 * jetAnchorFrozen.sq}, ${1 - 0.06 * jetAnchorFrozen.sq}, 1)`;
  }

  groundShadow.style.transform = `translate3d(${packPose.x.x}px, ${packHeight / 2 + 26}px, 0) scale(${1 - packPose.y.x / 300})`;
  groundShadow.style.opacity = String(
    stageState === 'enter' || stageState === 'idle'
      ? clamp(1 - Math.abs(packPose.x.x) / 300, 0, 1)
      : packFall
        ? clamp(1 - packFall.y / 160, 0, 1)
        : 0
  );

  // 卡牌出包、螺旋与扇形交互
  if (stageState === 'open' && !orbitStartedAt && prefersReducedMotion) {
    orbitStartedAt = clockSec;
    scene.classList.add('flat');
  }
  if (stageState === 'open' && !orbitStartedAt && !prefersReducedMotion && cards.length && cards.every((c) => c.phase === 'ejected')) {
    const mouthY = packPose.y.x + (packFall ? packFall.y : 0) + packHeight * (Math.max(...tearVertices.map((q) => q[1])) / 100 - 0.5);
    const cardHeightApprox = packWidth * 1.176;
    if (cards.every((c) => c.pose.y.x + cardHeightApprox * 0.36 < mouthY)) {
      beginCardOrbit();
    }
  }

  for (const c of cards) {
    if (c.phase === 'orbit') stepCardOrbit(c);
  }

  [...cards].sort((a, b) => a.pose.z.x - b.pose.z.x).forEach((c, rankIdx) => {
    c.depthRank = rankIdx + 1;
  });

  const hoveredTarget = binderModal.hidden && (pointer.inside || pointer.tapped) ? hitTestHoveredCard() : null;
  const isPortraitLayout = window.innerHeight > window.innerWidth * 1.15;
  pointer.tapped = false;

  for (const c of cards) {
    if (c.collecting) continue;
    const p = c.pose;
    const sinceOpen = clockSec - openedAtSec;

    if (c.phase === 'inside' && !prefersReducedMotion && sinceOpen > c.idx * 0.022) {
      c.phase = 'ejected';
      p.s.to = 1;
      p.y.k = 0;
      p.y.c = 1.2;
      p.y.v = (-rand(1260, 1450) * packHeight) / 420;
    }

    // 翻面跨过 90 度瞬间弹出 3D 角色立绘
    if (!c.frontShown && c.flip.x < 90) {
      c.frontShown = true;
      c.el.classList.add('front-visible');
    }

    if (c.phase === 'fanned') {
      const isZoomed = zoomedCard === c;
      if (c === hoveredTarget) {
        c.touchHoldUntil = clockSec + (pointer.isTouch ? 1.1 : 0);
      }
      const active = isZoomed || c === hoveredTarget || clockSec < c.touchHoldUntil || c.kbFocused;
      c.hovered = active;

      if (c.kbFocused && c !== hoveredTarget) {
        c.hx = 0.5 + Math.sin(clockSec * 1.7) * 0.22 * motionScale;
        c.hy = 0.5 + Math.cos(clockSec * 1.3) * 0.16 * motionScale;
      }

      if (active !== c.wasHovered) {
        c.wasHovered = active;
        c.el.classList.toggle('hovered', active);
        if (active) {
          if (!c.revealed && RARITY_META[c.def.rarity].rank >= 2) {
            sound.call('cardTease', c.def.rarity, c.slot);
          } else {
            sound.call('cardHover', c.slot);
          }
        }
      }

      if (motionScale && c.revealed && clockSec > c.nextBlink) {
        c.nextBlink = clockSec + rand(2.2, 5.4);
        triggerBlink(c.eyes, Math.random() < 0.25 ? 2 : 1);
      }

      const f = c.fan;
      const idleWave = clockSec * 0.8 + c.idx * 1.9;
      // 未翻开高罕卡在悬停时带有细微蓄力震颤
      const suspenseTremor =
        !c.revealed && active && motionScale && RARITY_META[c.def.rarity].rank >= 3
          ? Math.sin(clockSec * 44) * (RARITY_META[c.def.rarity].rank - 1.5) * 0.55
          : 0;

      if (isZoomed) {
        p.x.to = 0;
        p.y.to = -window.innerHeight * 0.04;
        p.z.to = 260;
        p.rz.to = 0;
        p.s.to = Math.min(1.32, (window.innerWidth * 0.78) / (packWidth * 0.84));
        p.rx.to = (0.5 - c.hy) * 32;
        p.ry.to = (c.hx - 0.5) * 36;
      } else if (zoomedCard || showcaseCard) {
        p.x.to = f.x * 1.06;
        p.y.to = f.y + 18;
        p.z.to = f.z - 80;
        p.rz.to = f.rz;
        p.s.to = f.s * 0.92;
        p.rx.to = 0;
        p.ry.to = 0;
      } else {
        const tiltSign = c.revealed ? 1 : -1;
        p.x.to = f.x;
        p.s.to = f.s;
        p.y.to = f.y + (active ? -18 : Math.sin(idleWave * 1.2) * 5 * motionScale);
        p.z.to = f.z + (active ? 115 : 0);
        p.rz.to = (active ? f.rz * 0.3 : f.rz) + suspenseTremor;
        p.rx.to = active ? (0.5 - c.hy) * 32 : Math.cos(idleWave * 0.9) * 4 * motionScale;
        p.ry.to = active ? (c.hx - 0.5) * 36 * tiltSign : Math.sin(idleWave) * 8 * motionScale;
      }
    }

    const isFree = c.phase === 'fanned' || c.phase === 'orbit';
    const rx = isFree ? p.rx.x - clamp(p.y.v * 0.006, -8, 8) : packPose.rx.x;
    const tiltRy = isFree ? p.ry.x + clamp(p.x.v * 0.008, -12, 12) : packPose.ry.x;
    const totalRy = tiltRy + c.flip.x;

    c.el.style.transform =
      `translate3d(${p.x.x}px, ${p.y.x}px, ${p.z.x}px) ` +
      `rotateZ(${p.rz.x}deg) rotateX(${rx}deg) rotateY(${totalRy}deg) scale(${p.s.x})`;

    if (isFree) {
      c.elevated = zoomedCard === c || (!zoomedCard && (c.hovered || (c.elevated && p.z.x > c.fan.z + 30)));
    }
    c.el.style.zIndex = String(zoomedCard === c ? 20 : c.elevated ? 10 : c.phase === 'orbit' || isPortraitLayout ? c.depthRank : cards.length - c.idx);

    if (c.phase === 'fanned' && c.frontShown) {
      const nx = clamp(tiltRy / 24, -1, 1);
      const ny = clamp(rx / 24, -1, 1);
      c.faceEl.style.setProperty('--px', (50 + nx * 50).toFixed(1));
      c.faceEl.style.setProperty('--py', (50 - ny * 50).toFixed(1));
      c.faceEl.style.setProperty('--hyp', Math.min(1, Math.hypot(nx, ny)).toFixed(3));
    }
  }

  // 图鉴独立 3D 展示卡更新
  if (showcaseCard) {
    const sp = showcaseCard.pose;
    const active = hoveredTarget === showcaseCard;
    sp.rx.to = active ? (0.5 - showcaseCard.hy) * 32 : Math.cos(clockSec * 1.1) * 6 * motionScale;
    sp.ry.to = active ? (showcaseCard.hx - 0.5) * 36 : Math.sin(clockSec * 0.9) * 14 * motionScale;
    showcaseCard.el.style.transform =
      `translate3d(${sp.x.x}px, ${sp.y.x}px, ${sp.z.x}px) ` +
      `rotateX(${sp.rx.x}deg) rotateY(${sp.ry.x}deg) scale(${sp.s.x})`;
    const nx = clamp(sp.ry.x / 24, -1, 1);
    const ny = clamp(sp.rx.x / 24, -1, 1);
    showcaseCard.faceEl.style.setProperty('--px', (50 + nx * 50).toFixed(1));
    showcaseCard.faceEl.style.setProperty('--py', (50 - ny * 50).toFixed(1));
    showcaseCard.faceEl.style.setProperty('--hyp', Math.min(1, Math.hypot(nx, ny)).toFixed(3));
  }

  if (stageState === 'open' && orbitStartedAt && clockSec > orbitStartedAt + (prefersReducedMotion ? 0.1 : ORBIT_DURATION + 0.22)) {
    stageState = 'spread';
    updateDockButtons();
    if (openedByKeyboard) (flipAllBtn.hidden ? againBtn : flipAllBtn).focus();
  }

  // 绘制纸屑、火花与翻牌冲击波
  if (confettiDirty) {
    ctx2d.setTransform(1, 0, 0, 1, 0, 0);
    ctx2d.clearRect(0, 0, confettiCanvas.width, confettiCanvas.height);
    confettiDirty = false;
  }

  const dpr = confettiCanvas.width / window.innerWidth;
  const originX = window.innerWidth / 2;
  const originY = window.innerHeight * 0.4;
  const deg = Math.PI / 180;

  // 1. 冲击波扩散光环
  if (shockRings.length) {
    ctx2d.setTransform(dpr, 0, 0, dpr, 0, 0);
    shockRings = shockRings.filter((ring) => {
      ring.age += dt;
      if (ring.age < 0) return true;
      const u = ring.age / ring.life;
      if (u >= 1) return false;
      const ease = 1 - Math.pow(1 - u, 3);
      const r = ring.r0 + (ring.r1 - ring.r0) * ease;
      ctx2d.save();
      ctx2d.globalAlpha = Math.pow(1 - u, 1.6) * 0.9;
      ctx2d.strokeStyle = ring.color;
      ctx2d.lineWidth = Math.max(0.5, ring.width * (1 - u * 0.7));
      ctx2d.beginPath();
      ctx2d.arc(ring.x, ring.y, r, 0, Math.PI * 2);
      ctx2d.stroke();
      ctx2d.restore();
      confettiDirty = true;
      return true;
    });
  }

  // 2. 四芒星火花粒子
  if (sparkParticles.length) {
    sparkParticles = sparkParticles.filter((sp) => {
      sp.age += dt;
      if (sp.age >= sp.life) return false;
      sp.vy += sp.gravity * dt;
      sp.vx *= 1 - Math.min(0.9, 2.4 * dt);
      sp.x += sp.vx * dt;
      sp.y += sp.vy * dt;
      sp.rot += sp.spin * dt;
      const u = sp.age / sp.life;
      const k = dpr * sp.scale * (1 - u * 0.65);
      const cr = Math.cos(sp.rot);
      const sr = Math.sin(sp.rot);
      ctx2d.setTransform(k * cr, k * sr, -k * sr, k * cr, sp.x * dpr, sp.y * dpr);
      ctx2d.globalAlpha = Math.pow(1 - u, 1.25);
      ctx2d.fillStyle = sp.color;
      ctx2d.fill(STAR_SPARK_PATH);
      ctx2d.globalAlpha = 1;
      confettiDirty = true;
      return true;
    });
  }

  // 3. 3D 翻滚彩纸屑
  confettiBits = confettiBits.filter((b) => {
    if (b.age === undefined || (b.age += dt) < 0) return true;
    if (b.insidePouch) {
      b.ly -= (b.upSpeed * dt / packHeight) * 100;
      b.rot += b.spin * dt;
      if (b.ly > tearYAt(b.lx)) return true;
      [b.x, b.y, b.z] = packLocalToStage(b.lx, b.ly, b.lz);
      b.insidePouch = false;
      b.age = 0;
      b.rot0 = b.rot;
      b.vx = Math.sin(b.spreadAngle) * b.burstSpeed;
      b.vy = -Math.cos(b.spreadAngle) * b.burstSpeed;
      b.vz = rand(0, 160);
    }

    b.z += b.vz * dt;
    b.vy += 2600 * dt;
    b.vx += (Math.sin(b.phase) * b.flutterAmp + b.driftX) * dt;

    const speed = Math.hypot(b.vx, b.vy);
    const dragFactor = 1 / (1 + b.dragCoeff * Math.min(1, 0.06 + b.age / 0.45) * speed * dt);
    const tumbleRate = 0.35 + speed / 800;

    b.vx *= dragFactor;
    b.vy *= dragFactor;
    b.x += b.vx * dt;
    b.y += b.vy * dt;
    b.rot += b.spin * tumbleRate * dt;
    b.phase += 7 * tumbleRate * dt;

    if (b.y >= window.innerHeight / 2 + 40) return false;

    const persp = 1400 / (1400 - b.z);
    const k = dpr * persp * b.scale;
    const cr = Math.cos(b.rot * deg);
    const sr = Math.sin(b.rot * deg);
    const foreshorten = Math.cos((b.rot - b.rot0) * 0.7 * deg);

    ctx2d.setTransform(k * cr, k * sr, -k * sr * foreshorten, k * cr * foreshorten, (originX + b.x * persp) * dpr, (originY + (window.innerHeight * 0.1 + b.y) * persp) * dpr);
    ctx2d.fillStyle = b.color;
    ctx2d.fill(CONFETTI_SHAPES[b.shapeIdx]);
    confettiDirty = true;
    return true;
  });

  if (stageLoopPaused) { stageRaf = 0; return; }
  stageRaf = requestAnimationFrame(tick);
}

measureStage();
activePack = PACKS[0];
renderPackGallery();
// 晚安信册按钮的无障碍文案：按实际卡池数量动态写入（不再硬编码 28 —— 8090 可能只有 1 封）
binderBtn.setAttribute('aria-label', `晚安信册（查看已收录的晚安信，共 ${CARD_POOL.length} 封）`);
enterFreshPack();
showPackGallery();
if (POOL_EMPTY) {
  // HALO-353：空池首屏即给出明确原因，防止用户误以为卡包可抽
  showPullBanner('暂无可抽的晚安信', POOL_EMPTY_REASON || '当前交换卡池为空，请联系站长确认发信与同意补录', 6000);
}
playFanIntro(); // 首屏摆转盘入场：卡包从弧线左端沿弧线向右依次扫入
if (!stageLoopPaused) stageRaf = requestAnimationFrame(tick);

// 拉取抽卡规则（每日额度 / 是否可重复）；无后端时回退默认不限
refreshDrawState();
