export interface SignupSpec {
  email: string;
  nickname: string;
  school: string;
  wall: string;
  wish: string;
  status: string;
  ip?: string;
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
  metadata: { name: string; resourceVersion?: string };
  spec: ScheduleSpec;
  status?: ScheduleStatus;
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
  texts: Record<string, string>;
  smtpEnabled: boolean;
  mailAccounts: MailAccount[];
  defaultMailAccountId: string;
  mailSubject: string;
  mailBody: string;
}
