/**
 * 晚安计划 · 抽卡翻信 —— 唯一数据入口
 * 卡池只抽交换晚安：运行时由 /cardflip/api/cards 从 PluginGoodnight 只读拉取 wish，
 * 官方来信不进卡池；只有接口不可用时回退 ./goodnight-content.js 的 10 张交换晚安兜底。
 * 其余字段仅控制卡包外观与稀有度光环，原仓库角色名与品牌文案已全部替换。
 */

import { buildRemoteCardPool } from './goodnight-content.js';

export const PACK_BRAND = {
  logo: '晚安计划',
  seriesCode: 'GOODNIGHT · ARCHIVE',
  tearHint: '◀ 撕开今晚的信 ⟶',
  footerLeft: '全国高校自媒体联盟 · 跨年特别企划 2027',
  footerRight: '每次拆 1 张晚安信',
  microSpec: '自选卡包 · 单抽翻信 · 晚安信',
  backHeadline: '每一封晚安信\n都写给今晚的你',
  backSpec: 'GOODNIGHT PLAN · LETTERS',
};

export const PACK_THEMES = [
  { name: 'LAVENDER', code: 'LAV-01', color: '#6e5f8c', highlight: '#c9bcd9', shadow: '#2b2340' },
  { name: 'PLUM', code: 'PLM-02', color: '#8d6c77', highlight: '#efd4bf', shadow: '#2b1d28' },
  { name: 'DUSK', code: 'DSK-03', color: '#5c4c82', highlight: '#b594ff', shadow: '#1a132c' },
  { name: 'VERMILION', code: 'VRM-04', color: '#b34b53', highlight: '#ffb3a7', shadow: '#3d0e16' },
  { name: 'INK', code: 'INK-05', color: '#2b2340', highlight: '#8b76b0', shadow: '#120d1e' },
  { name: 'AMBER', code: 'AMB-06', color: '#a97b3d', highlight: '#ffe1ad', shadow: '#3a2610' },
];

// 稀有度视觉与悬念光环定义（浅紫 / 朱红 / 金棕点缀）
export const RARITY_META = {
  common: { rank: 1, aura: 'rgba(180, 195, 220, 0.0)', shockColor: '#ffffff', autoFlip: true },
  rare: { rank: 2, aura: '#9b8cff', shockColor: '#b594ff', autoFlip: false },
  holo: { rank: 3, aura: '#c9a6ff', shockColor: '#d8c7ff', autoFlip: false },
  ultra: { rank: 4, aura: '#d4af5a', shockColor: '#ffd98a', autoFlip: false },
  secret: { rank: 5, aura: '#e07a8c', shockColor: '#ff9fae', autoFlip: false },
};

// 卡包封面的装饰吉祥物（MIT 角色素材，非品牌字标）
export const MASCOT_CONFIG = {
  image: 'assets/characters/mascot.png',
  eyeLeft: { x: 37.5, y: 45.5, size: 7.4 },
  eyeRight: { x: 54.5, y: 44.5, size: 7.4 },
  mouth: { x: 46.2, y: 52.5, width: 7.2 },
  sweat: { x: 63.0, y: 34.0, width: 6.2 },
};

/* ---------- 卡池：只读拉取 PluginGoodnight 的真实数据；空池禁止回退内置假卡冒充真抽（HALO-353） ---------- */
async function loadRemotePool() {
  try {
    // 本文件位于 /cardflip/src/ 下，接口在 /cardflip/api/cards，故用 ../api/cards
    const res = await fetch(new URL('../api/cards', import.meta.url), { headers: { accept: 'application/json' } });
    if (!res.ok) return { cards: [], error: `卡池接口返回 HTTP ${res.status}`, reason: '' };
    const data = await res.json();
    const cards = buildRemoteCardPool(Array.isArray(data?.cards) ? data.cards : []);
    return {
      cards,
      error: cards.length ? '' : '公开交换卡池为空',
      reason: data?.pool?.emptyReason || '',
    };
  } catch (err) {
    console.warn('[cardflip] 远程卡池不可用：', err && err.message ? err.message : err);
    return { cards: [], error: '卡池接口不可用，请稍后刷新重试', reason: '' };
  }
}

const remotePool = await loadRemotePool();

export const CARD_SOURCE = 'goodnight';
export const CARD_POOL = remotePool.cards;
export const POOL_ERROR = remotePool.error;
export const POOL_EMPTY_REASON = remotePool.reason || remotePool.error;
export const POOL_EMPTY = CARD_POOL.length === 0;

/* ---------- 抽卡规则与额度（后端 /api/state，前端回退默认） ---------- */
const DEVICE_KEY = 'cardflip.deviceId';
/** localStorage 不可用时的进程内固定标识：同一页面多次调用必须一致，不能每次新生成。 */
let memoryDeviceId = null;

function randomId() {
  try {
    if (globalThis.crypto && crypto.getRandomValues) {
      const buf = new Uint8Array(12);
      crypto.getRandomValues(buf);
      return 'dev-' + Array.from(buf, (b) => b.toString(16).padStart(2, '0')).join('');
    }
  } catch {
    // 继续走下面的兜底
  }
  return 'dev-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);
}

/** 客户端设备标识：首次生成高熵 ID 存 localStorage；localStorage 不可用时进程内缓存同一个 ID。 */
export function deviceId() {
  try {
    let id = localStorage.getItem(DEVICE_KEY);
    if (!id) {
      id = randomId();
      localStorage.setItem(DEVICE_KEY, id);
    }
    return id;
  } catch {
    if (!memoryDeviceId) {
      memoryDeviceId = randomId();
    }
    return memoryDeviceId;
  }
}

/** 读取抽卡规则（失败/无后端时回退：不限次、可重复）。 */
export async function loadDrawState() {
  try {
    // 必须带 device：服务端按 device（回退 IP）统计额度，
    // 不带的话查的是 IP 的额度，而上报记在 device 上 ⇒ 永远显示没用完
    const url = new URL('../api/state', import.meta.url);
    url.searchParams.set('device', deviceId());
    const res = await fetch(url, { headers: { accept: 'application/json' }, cache: 'no-store' });
    if (!res.ok) return null;
    return await res.json();
  } catch {
    return null;
  }
}

/** 上报一次抽卡（扣减每日额度）；走 /apis 前缀 POST 端点，避开 CSRF 拦截与 GET 副作用。 */
export async function recordDraw(cardId) {
  const url = new URL('/apis/api.plugin.halo.run/v1alpha1/plugins/PluginGoodnight/records', location.origin);
  const nonce = (globalThis.crypto && crypto.randomUUID)
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2)}`;
  try {
    const res = await fetch(url, {
      method: 'POST',
      headers: { accept: 'application/json', 'content-type': 'application/json' },
      body: JSON.stringify({ cardId, nonce }),
      cache: 'no-store',
    });
    if (!res.ok) {
      console.warn('[cardflip] 抽卡上报失败：HTTP', res.status);
      return null;
    }
    return await res.json();
  } catch (err) {
    console.warn('[cardflip] 抽卡上报失败：', err && err.message ? err.message : err);
    return null;
  }
}

// 内置回退卡包：只覆盖内嵌的 10 张交换晚安（首页自选）；官方来信仅随远程卡池分组建包
const BUILTIN_PACKS = [
  {
    id: 'night1-exchange',
    name: '晚安信卡包',
    subtitle: '全卡池 10 张等概率',
    theme: PACK_THEMES[0],
    ids: ['n1-card-1', 'n1-card-2', 'n1-card-3', 'n1-card-4', 'n1-card-5'],
  },
  {
    id: 'night2-exchange',
    name: '晚安信卡包',
    subtitle: '全卡池 10 张等概率',
    theme: PACK_THEMES[2],
    ids: ['n2-card-1', 'n2-card-2', 'n2-card-3', 'n2-card-4', 'n2-card-5'],
  },
];

/**
 * 生成首页卡包外观：按晚次保留两款配色皮肤，但抽卡不读这里的 ids（见 main.js activePackPool 返回全 CARD_POOL），
 * 不管点到哪个卡包，都是从全卡池严格等概率抽。
 */
function buildPacksFromPool(pool) {
  const packs = [];
  let cursor = 0;
  const totalExchange = pool.filter((c) => c.kind !== 'letter').length;
  for (const night of [1, 2]) {
    const label = night === 1 ? '第一晚' : '第二晚';
    const scoped = pool.filter((c) => String(c.night || '').includes(label));
    const exchange = scoped.filter((c) => c.kind === 'exchange');
    if (exchange.length) {
      packs.push({
        id: `night${night}-exchange`,
        name: '晚安信卡包',
        subtitle: `全卡池 ${totalExchange} 张等概率`,
        theme: PACK_THEMES[cursor % PACK_THEMES.length],
        ids: exchange.map((c) => c.id),
      });
      cursor += 1;
    }
  }
  return packs.length ? packs : BUILTIN_PACKS;
}

// 空池时只保留外观皮肤，ids 全空并标记 empty，绝不把内置假卡用于抽卡
export const PACKS = POOL_EMPTY
  ? BUILTIN_PACKS.map((p) => ({ ...p, ids: [], empty: true }))
  : buildPacksFromPool(remotePool.cards);
