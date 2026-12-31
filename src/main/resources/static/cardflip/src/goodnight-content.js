/**
 * 晚安计划 · 卡面视觉与交换晚安回退数据。
 * 卡池只抽交换晚安（PluginGoodnight 报名时写的 wish，由 /cardflip/api/cards 只读拉取）；
 * 官方来信（GoodnightLetter 定时发信正文）既不内嵌也不进卡池。
 * 这里保留 10 张公开交换晚安作为离线回退 + 卡面配色/稀有度定义。
 */

export const NIGHT_1 = '第一晚 · 告别';
export const NIGHT_2 = '第二晚 · 陪伴';

// 10 张交换晚安卡：两晚各 5 张，正文一字不删
export const EXCHANGE_CARDS = [
  {
    id: 'n1-card-1',
    night: NIGHT_1,
    no: 1,
    body: '日子像缓缓流淌的河，很多相逢最后都悄悄走散。那些陪我走过一程的人，都是我生命里散落的碎片。前路还长，我仍要捧着热忱往前走。愿我们都能与过往和解，在漫长岁月里寻得安宁。晚安。',
    signer: '李宣睿 · 礼嘉中学表白墙',
    wall: '礼嘉中学表白墙',
    highlight: ['愿我们都能与过往和解，在漫长岁月里寻得安宁。'],
    rarity: 'rare',
  },
  {
    id: 'n1-card-2',
    night: NIGHT_1,
    no: 2,
    body: '或许上天真的有最好的安排。2026年高考后，我来到了一个之前从来没有想过也没有了解过的城市，读了一所没有想过也没有了解过的大学。遇到了很好的舍友，参加了学校的赛艇队。是时候，与高三时走在南开林间小路的自己道别了。那时候的坚持，回头看，让我觉得既遗憾又坦然。不知道读这封信的你多大了？又来自哪里？如果你比我小的话，希望这几行字能让你对未来多一点期待；如果你比我大的话，希望能勾起你一点点值得留恋的回忆。不管怎样，祝你新的一年，心想事成，万事顺意。',
    signer: '游晟 · 南开万能墙',
    wall: '南开万能墙',
    highlight: ['既遗憾又坦然'],
    rarity: 'holo',
  },
  {
    id: 'n1-card-3',
    night: NIGHT_1,
    no: 3,
    body: '2026年很差也很好。在这一年，或许你有过很多烦恼，或许你也时常感到幸福，不管好或坏，都过去了。希望你能像那太阳一样，永远炽热美好；也愿你能像月亮一样，拥有面对一切的勇气，安然入睡。',
    signer: '然 · 一中万能墙',
    wall: '一中万能墙',
    highlight: ['永远炽热美好', '拥有面对一切的勇气'],
    rarity: 'holo',
  },
  {
    id: 'n1-card-4',
    night: NIGHT_1,
    no: 4,
    body: '2026这一年，你辛苦了。不过，这有什么呢？你很棒，你挺过来了，你很了不起，你是一个在好好生活的人！我懂你，你有很多自豪的时刻，也有很多不甘与泪水。6个月前的高考，让我流下了悔恨的眼泪。我读了一个曾经完全没有想过的专业。可这有什么呢？如今想想，或许你该走什么路、遇到什么样的人，一切都在数亿年前宇宙诞生之初已经确定。没关系，一切都结束了。比录取结果更重要的是，那些数不清的卷子、或高或低的分数所带来的坚韧、乐观，已经化为了你的眼睛和心——塑造了一个全新的你。一切都已过去。关上手机，好好地爱屏幕上的那个人——是的，你自己。',
    signer: 'Caekuu · 凤中小白墙',
    wall: '凤中小白墙',
    highlight: ['你是一个在好好生活的人！', '是的，你自己。'],
    rarity: 'ultra',
  },
  {
    id: 'n1-card-5',
    night: NIGHT_1,
    no: 5,
    body: '今天又是很累的一天，你已经很厉害了，何必还要和这样完美的自己置气呢？放过自己，迎接这仅属于自己的时光吧。',
    signer: '风故先生 · 礼嘉中学表白墙',
    wall: '礼嘉中学表白墙',
    highlight: ['放过自己，迎接这仅属于自己的时光吧。'],
    rarity: 'rare',
  },
  {
    id: 'n2-card-1',
    night: NIGHT_2,
    no: 1,
    body: '你好呀，我们是来自重庆八中云校的广西学子，很高兴在这里与你相遇。跟着云校学习的这一年，压力从四面八方涌来：试卷叠了又添，时间紧了又赶，科任老师天天说“我们考这么差还笑得出来”，可我们依旧愿意笑着往前走。不必害怕眼下的疲惫与失意，笑容不代表松懈，那是我们不肯认输的底气。山高路远，也请守住自己的那份乐观，慢慢沉淀，稳步向前。愿新的一年，你好好吃饭，好好睡觉，好好生活，天天开心，我们一起做生活的高手。晚安。',
    signer: '广西民师院附中云校98班 · 八中万能墙',
    wall: '八中万能墙',
    highlight: ['笑容不代表松懈，那是我们不肯认输的底气。'],
    rarity: 'ultra',
  },
  {
    id: 'n2-card-2',
    night: NIGHT_2,
    no: 2,
    body: '你好啊，未曾谋面的陌生人。26年我高考发挥得不算理想，但还是考到了喜欢的城市，也因此遇到了很多很好的人。不管你是将要高考，还是已经走进大学，都别因为一点失利就全盘否定自己，新的生活会更美好的。最后送你一句歌词：人间唯有相伴最难得。',
    signer: '折耳根 · 爱一中的墙',
    wall: '爱一中的墙',
    highlight: ['人间唯有相伴最难得。'],
    rarity: 'holo',
  },
  {
    id: 'n2-card-3',
    night: NIGHT_2,
    no: 3,
    body: '你好啊！我是来自重庆的WHT，今年刚上高一。感觉2026年过得很慢，上半年和下半年像是被切成了两半——但没关系啊，人生总有很多第一次。我们要敢于去尝试、去奔跑，要有面对困难不退缩的勇气。那你呢？最近过得好不好，开心吗？一定要记得好好吃饭，好好睡觉，好好放松呀🫶。在你的身边总有人一直牵挂着你，祝你每天开心啊！😃晚安，好梦……',
    signer: '小文同学 · 八中万能墙',
    wall: '八中万能墙',
    highlight: ['那你呢？最近过得好不好，开心吗？'],
    rarity: 'holo',
  },
  {
    id: 'n2-card-4',
    night: NIGHT_2,
    no: 4,
    body: 'Hi，陌生人，今天过得怎么样？2026年对我来说很意外，没想到已经是我独自在外求学的第二年了，幸好遇到一位良师益友，带我在专业的路上不断进步。在外求学的日子难免孤独，但我们都要好好学习、好好生活、好好睡觉。新的一年，愿你永远有试错的勇气，每天都能睡个好觉。晚安。',
    signer: '星期一 · 重庆天中万能墙',
    wall: '重庆天中万能墙',
    highlight: ['愿你永远有试错的勇气，每天都能睡个好觉。'],
    rarity: 'ultra',
  },
  {
    id: 'n2-card-5',
    night: NIGHT_2,
    no: 5,
    body: '晚安，同为高三的大家。桌上的卷子先放着吧，今天就先到这里。不用逼自己再多写几题，也不用因为还有不会的地方跟自己较劲。累了就好好睡一觉，把今天的疲惫留在被窝里。明天醒来，我们再接着刷题、接着往前走。这段日子很难熬，但我们都在各自努力，别把自己逼得太紧啦。',
    signer: '唯妮 · 重庆田中万能墙',
    wall: '重庆田中万能墙',
    highlight: ['桌上的卷子先放着吧，今天就先到这里。'],
    rarity: 'ultra',
  },
];

const RARITY_MARKS = {
  common: { mark: '◆', label: 'COMMON' },
  rare: { mark: '◆◆', label: 'RARE' },
  holo: { mark: '◆◆◆', label: 'HOLO RARE' },
  ultra: { mark: '★★★', label: 'ULTRA RARE' },
  secret: { mark: '✦✦✦', label: 'SECRET RARE' },
};

const PALETTES = {
  'exchange-1': {
    frameBg: 'linear-gradient(155deg, #efe8fb 0%, #d5c6ee 48%, #9d8ac4 100%)',
    plaqueBg: 'linear-gradient(180deg, rgba(252, 249, 255, 0.96), rgba(240, 233, 251, 0.97))',
    edgeColor: '#8b76b0',
    textColor: '#2b2340',
    windowBg: 'linear-gradient(170deg, #f3edfc 0%, #dcd0f0 100%)',
  },
  'exchange-2': {
    frameBg: 'linear-gradient(155deg, #fff1e2 0%, #efd4bf 48%, #c79a7a 100%)',
    plaqueBg: 'linear-gradient(180deg, rgba(255, 251, 246, 0.96), rgba(250, 238, 226, 0.97))',
    edgeColor: '#a9785c',
    textColor: '#33211a',
    windowBg: 'linear-gradient(170deg, #fff5ea 0%, #f3dfd0 100%)',
  },
  'letter-1': {
    frameBg: 'linear-gradient(155deg, #5c4c82 0%, #33284f 50%, #1a132c 100%)',
    plaqueBg: 'linear-gradient(180deg, rgba(39, 30, 60, 0.96), rgba(23, 17, 38, 0.98))',
    edgeColor: '#1a132c',
    textColor: '#f2ecff',
    windowBg: 'linear-gradient(170deg, #4c3d70 0%, #231a39 100%)',
  },
  'letter-2': {
    frameBg: 'linear-gradient(155deg, #8d6c77 0%, #563f4c 50%, #2b1d28 100%)',
    plaqueBg: 'linear-gradient(180deg, rgba(62, 45, 55, 0.96), rgba(37, 26, 34, 0.98))',
    edgeColor: '#2b1d28',
    textColor: '#fff3ea',
    windowBg: 'linear-gradient(170deg, #7d5c68 0%, #3d2b35 100%)',
  },
  'theme-1': {
    frameBg: 'linear-gradient(135deg, #eef2ff 0%, #c9d6ff 26%, #ffffff 50%, #dfd1ff 74%, #e6ecff 100%)',
    plaqueBg: 'linear-gradient(180deg, rgba(250, 250, 255, 0.96), rgba(235, 238, 253, 0.98))',
    edgeColor: '#7b8ec4',
    textColor: '#1d1838',
    windowBg: 'linear-gradient(135deg, #5b4bb0 0%, #9a83e8 50%, #c9a6d8 100%)',
  },
  'theme-2': {
    frameBg: 'linear-gradient(135deg, #2d243d 0%, #4a355c 28%, #191322 52%, #5d4354 76%, #241a2c 100%)',
    plaqueBg: 'linear-gradient(180deg, rgba(32, 24, 44, 0.96), rgba(19, 14, 27, 0.98))',
    edgeColor: '#d4af5a',
    textColor: '#fff5dd',
    windowBg: 'linear-gradient(135deg, #6d4d78 0%, #c1916a 50%, #3a2747 100%)',
  },
};

// 卡面配色池：随机池只留三套暗色卡面（letter-1 / letter-2 / theme-2），卡面整体保持暗色质感
const DARK_PALETTE_KEYS = ['letter-1', 'letter-2', 'theme-2'];
export const CARD_PALETTE_POOL = DARK_PALETTE_KEYS.map((k) => ({ ...PALETTES[k] }));

function withVisual(def, kind, paletteKey) {
  const r = RARITY_MARKS[def.rarity];
  return {
    ...def,
    ...PALETTES[paletteKey],
    kind,
    rarityMark: r.mark,
    rarityLabel: r.label,
    character: { image: '', rigged: false },
  };
}

/* 内置回退池只保留交换晚安（10 张）；官方来信一律不进卡池，也不随插件打包 */
export const GOODNIGHT_CARD_POOL = EXCHANGE_CARDS.map((c, idx) => {
  const isFirst = c.night === NIGHT_1;
  const shortName = c.signer.split(' · ')[0];
  return withVisual({
    ...c,
    displayNo: idx + 1,
    name: shortName,
    serial: `${isFirst ? '01' : '02'}-C${String(c.no).padStart(2, '0')}`,
  }, 'exchange', isFirst ? 'exchange-1' : 'exchange-2');
});


/**
 * 把只读接口 /cardflip/api/cards 返回的行数据组装成与内置池同结构的卡对象
 * （视觉/稀有度标记复用同一套 withVisual 与 PALETTES；字段缺失时按现有规则兜底）。
 * 只收交换晚安：row.kind === 'letter' 的官方来信行一律跳过。
 */
export function buildRemoteCardPool(rows) {
  const list = [];
  for (const row of rows || []) {
    if (!row || !row.body) continue;
    // 官方来信（后端 GoodnightLetter 定时发信正文）不进卡池，即使旧接口仍下发也直接忽略
    if (row.kind === 'letter') continue;
    const isFirst = Number(row.night) !== 2;
    const night = isFirst ? NIGHT_1 : NIGHT_2;
    const no = Number(row.no) || list.length + 1;
    const signer = `${row.signer || '匿名同学'}${row.wall ? ' · ' + row.wall : (row.school ? ' · ' + row.school : '')}`;
    list.push(withVisual({
      id: row.id,
      night,
      no,
      // 全卡池统一唯一序号（1..N）：不再用每晚各自从 1 数的 no，避免两晚撞出两个「49」
      displayNo: list.length + 1,
      body: String(row.body),
      signer,
      wall: row.wall || row.school || '',
      rarity: row.rarity || 'common',
      name: row.signer || '匿名同学',
      serial: `${isFirst ? '01' : '02'}-C${String(no).padStart(2, '0')}`,
      code: row.code || '',
    }, 'exchange', isFirst ? 'exchange-1' : 'exchange-2'));
  }
  return list;
}
