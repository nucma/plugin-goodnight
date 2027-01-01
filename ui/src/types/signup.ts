export interface SignupSpec {
  email: string;
  nickname: string;
  school: string;
  wall: string;
  wish: string;
  status: string;
  ip?: string;
  province?: string;
  city?: string;
  /** 是否明示同意公开交换寄语进入卡池；存量 null 视为未同意，可由站长补录 */
  exchangeSelected?: boolean;
  sentAt?: string;
  failReason?: string;
  deviceId?: string;
}

export interface Signup {
  apiVersion?: string;
  kind?: string;
  metadata: {
    name: string;
    creationTimestamp?: string;
  };
  spec: SignupSpec;
}

export interface SignupList {
  items: Signup[];
  total: number;
}

export interface ScheduleSpec {
  enabled: boolean;
  sendAt?: string;
  cron?: string;
  mailSubject: string;
  mailBody: string;
}

export interface ScheduleStatus {
  lastRunAt?: string;
  nextRunAt?: string;
  lastSentCount?: number;
  lastFailedCount?: number;
  message?: string;
}

export interface GoodnightSchedule {
  // Halo 2.27 扩展版本号字段是 metadata.version；resourceVersion 是旧版遗留字段。
  metadata: { name: string; version?: number; resourceVersion?: string };
  spec: ScheduleSpec;
  status?: ScheduleStatus;
}

/** 后台「定时发信」列表里的一条独立晚安信任务 */
export interface GoodnightLetter {
  name: string;
  title: string;
  enabled: boolean;
  sendAt: string;
  subject: string;
  body: string;
  html: boolean;
  bodySource?: string;
  uploadedFileName?: string;
  dedicatedSender?: boolean;
  sent: boolean;
  message: string;
  nextRunAt: string;
  lastRunAt: string;
  distributionMode: "all" | "multi";
  /** 本任务内的多封信（每人收一封，按顺序轮询；定向者保留指定） */
  letters: TaskLetter[];
  assignByEmail: Record<string, number>;
  assignBySchool: Record<string, number>;
  /** 前端编辑用：拆开的日期与时间（北京时间） */
  date?: string;
  time?: string;
  /** 前端编辑用：折叠菜单的稳定标识，不提交给后端 */
  uiId?: string;
}

/** 发信方案预览：预计人数 + 每人收到哪一封 */
export interface LetterPreview {
  total: number;
  mode: "all" | "multi";
  assignments: {
    email: string;
    nickname: string;
    school: string;
    letterIndex: number;
    letterTitle: string;
  }[];
  warnings: string[];
}

/** 任务内的一封信 */
export interface TaskLetter {
  title: string;
  subject?: string;
  body: string;
  uploadedFileName?: string;
  enabled: boolean;
}

/** 候补通知登记 */
export interface WaitlistView {
  name: string;
  email: string;
  createdAt: string;
  source: string;
  /** 待确认（未点击确认链接），群发通知与默认 CSV 导出均排除 */
  pendingConfirmation: boolean;
}

/** 退订记录 */
export interface UnsubscribeView {
  email: string;
  unsubscribedAt: string;
  source: string;
}

/** 单个发信邮箱账号 */
export interface MailAccount {
  id: string;
  label: string;
  host: string;
  port: number;
  ssl: boolean;
  username: string;
  password: string;
  fromName: string;
  schools: string[];
  enabled: boolean;
  /** 是否作为插件自有备用发信通道（未配置时发信返回 NOT_CONFIGURED，不借用 Halo 系统凭据） */
  fallback?: boolean;
}

/** 插件全部设置 */
export interface GoodnightSettings {
  signupOpen: boolean;
  /** 报名开始/结束时间（Asia/Shanghai，yyyy-MM-ddTHH:mm），留空不限制 */
  signupStartAt: string;
  signupEndAt: string;
  allowedSchools: string[];
  notAllowedMessage: string;
  contactEmail: string;
  /** 名额模式：total=只按总名额；perSchool=按各校名额（总名额失效） */
  quotaMode: "total" | "perSchool";
  totalQuota: number;
  perSchoolQuota: number;
  /** 单校名额覆盖：学校全称 → 名额（<=0 表示该校不限） */
  schoolQuotas: Record<string, number>;
  quotaFullMessage: string;
  schoolQuotaFullMessage: string;
  /** 发信台授权码 */
  consoleCode: string;
  deviceDedupe: boolean;
  deviceDuplicateMessage: string;
  /** 参与成员跑马灯一圈秒数（8-120） */
  marqueeDuration: number;
  texts: Record<string, string>;
  smtpEnabled: boolean;
  mailAccounts: MailAccount[];
  defaultMailAccountId: string;
  /** 显式授权的 SMTP 主机白名单（逗号分隔主机名或 *.suffix；命中时仍固定已校验 IP） */
  allowedSmtpHosts: string;
  /** 五晚信件随机打乱：同一人五晚不重复，且不发送本人报名寄语 */
  shuffleLetters: boolean;
  mailSubject: string;
  mailBody: string;
  unsubscribeSecret: string;
  siteBaseUrl: string;
  unsubscribeMailText: string;
  unsubscribeHint: string;
  unsubscribePageTitle: string;
  unsubscribePageBody: string;
  unsubscribeConfirmButton: string;
  unsubscribeCancelButton: string;
  unsubscribeWarnTitle: string;
  unsubscribeWarnBody: string;
  unsubscribeFinalButton: string;
  unsubscribeDoneTitle: string;
  unsubscribeDoneBody: string;
}

/** 发信统计 */
export interface SendStats {
  totalSent: number;
  totalFailed: number;
  totalRecords: number;
  byDay: { day: string; sent: number }[];
  byUser: { user: string; count: number }[];
  bySchool: { school: string; signups: number; sent: number }[];
}

/** 统计成员明细（manage 专属，按学校分页懒加载，不随聚合 stats 返回） */
export interface StatsMember {
  school: string;
  nickname: string;
  email: string;
  status: string;
}

export interface StatsMembersView {
  items: StatsMember[];
  total: number;
  page: number;
  size: number;
}

/** 待补发的失败人员（按邮箱去重） */
export interface FailurePerson {
  email: string;
  nickname: string;
  school: string;
  failReason: string;
  lastFailedAt: string;
  lastSubject: string;
  resendSubject: string;
}

export interface FailureListView {
  total: number;
  unsubscribedExcluded: number;
  items: FailurePerson[];
}

export interface ResendAttemptView {
  email: string;
  success: boolean;
  error: string;
  at: string;
}

export interface ResendProgress {
  running: boolean;
  state: string;
  sourceLabel: string;
  total: number;
  done: number;
  sent: number;
  failed: number;
  currentEmail: string;
  message: string;
  startedAt: string;
  finishedAt: string;
  recent: ResendAttemptView[];
}

export interface ResendRequest {
  sourceType: "letter" | "schedule" | "custom";
  letterName?: string | null;
  subject?: string | null;
  body?: string | null;
  html?: boolean;
  emails?: string[] | null;
}
