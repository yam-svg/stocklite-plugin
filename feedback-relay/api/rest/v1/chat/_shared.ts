/**
 * StockLite 聊天室反代共享逻辑（Vercel Edge Function）。
 *
 * 设计要点：
 * - 聊天室是公开 UGC，写路径必须走服务端（service_role），不能给 anon 直插权限，
 *   否则限流、封禁、内容过滤都可以用公开 key 绕过。
 * - 读写分离：list 接口响应加 CDN 缓存（Vercel-CDN-Cache-Control），同一时刻的
 *   并发请求由 CDN 直接返回、不打 Supabase；send 接口永远不缓存，每次直连数据库校验。
 * - device_id 可伪造、可重置，只作为匿名身份参与限流与封禁，不能当作可信凭据；
 *   封禁同时匹配 device_id 与 IP 哈希。
 *
 * 环境变量（Vercel Project Settings → Environment Variables）：
 *   SUPABASE_SERVICE_ROLE_KEY  必填，Supabase service_role / secret key（切勿下发客户端）
 *   SUPABASE_URL               选填，默认指向 StockLite 的 Supabase 项目
 *   CHAT_IP_SALT               选填，IP 哈希盐，默认 stocklite-chat
 *
 * 找不到以 _ 开头的文件不会被 Vercel 注册为路由，可安全存放共享代码。
 */

/**
 * Edge runtime 提供 process.env，但 Vercel 内置 TypeScript 不带 node 类型声明，
 * 这里做最小声明，避免部署时 TS2580。
 */
declare const process: { env: Record<string, string | undefined> };

export const SUPABASE_URL =
  process.env.SUPABASE_URL || "https://wudikstpbcpfkbonmfxp.supabase.co";

const SERVICE_KEY = process.env.SUPABASE_SERVICE_ROLE_KEY || "";

/** 单条消息最长长度上限（config.max_len 不得高于它，防止误配置撑爆界面） */
export const MAX_LEN_LIMIT = 500;
/** 列表快照条数：固定值保证所有客户端请求同一 URL，CDN 缓存才有意义 */
export const SNAPSHOT_LIMIT = 50;
export const HISTORY_LIMIT = 50;
/** 同一 IP 每 24 小时可新建的匿名身份数（NAT 环境下留足余量） */
const PROFILE_PER_IP_PER_DAY = 30;

export interface ChatConfigRow {
  enabled: boolean;
  interval_sec: number;
  max_len: number;
  notice_version: string;
  notice_text: string;
  disabled_reason: string;
  blocked_patterns: string[] | null;
}

export interface ChatMessageRow {
  id: string;
  device_id: string;
  username: string;
  avatar_seed: string;
  content: string;
  created_at: string;
}

export const DEFAULT_CONFIG: ChatConfigRow = {
  enabled: true,
  interval_sec: 5,
  max_len: 300,
  notice_version: "1",
  notice_text: "",
  disabled_reason: "",
  blocked_patterns: null,
};

/** 下发给客户端的配置（绝不包含 blocked_patterns，避免被研究绕过） */
export function publicConfig(c: ChatConfigRow) {
  return {
    enabled: c.enabled,
    interval_sec: c.interval_sec,
    max_len: c.max_len,
    notice_version: c.notice_version,
    notice_text: c.notice_text,
    disabled_reason: c.disabled_reason,
  };
}

export function json(
  data: unknown,
  status = 200,
  headers: Record<string, string> = {}
): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      ...headers,
    },
  });
}

export function fail(
  status: number,
  error: string,
  extra: Record<string, unknown> = {}
): Response {
  return json({ error, ...extra }, status);
}

const UUID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isUuid(v: string | null | undefined): v is string {
  return !!v && UUID_RE.test(v);
}

/** 客户端身份头：本地生成的匿名 UUID，只用于限流/封禁，服务端不把它当登录态 */
export function deviceIdOf(req: Request): string | null {
  const raw = req.headers.get("x-device-id")?.trim();
  return isUuid(raw) ? raw.toLowerCase() : null;
}

function clientIp(req: Request): string {
  const xff = req.headers.get("x-forwarded-for") || "";
  return xff.split(",")[0].trim() || req.headers.get("x-real-ip") || "unknown";
}

/** IP 只以加盐哈希形式落库，用于封禁与新建身份限额 */
export async function hashIp(req: Request): Promise<string> {
  const salt = process.env.CHAT_IP_SALT || "stocklite-chat";
  const bytes = new TextEncoder().encode(`${salt}:${clientIp(req)}`);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

interface SbError extends Error {
  status?: number;
  data?: unknown;
}

export async function sbJson(path: string, init: RequestInit = {}): Promise<any> {
  if (!SERVICE_KEY) {
    const err: SbError = new Error("SUPABASE_SERVICE_ROLE_KEY is not configured");
    err.status = 503;
    throw err;
  }
  const res = await fetch(`${SUPABASE_URL}/rest/v1/${path}`, {
    ...init,
    headers: {
      apikey: SERVICE_KEY,
      "content-type": "application/json",
      ...(init.headers || {}),
    },
  });
  const text = await res.text();
  let data: any = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = text;
  }
  if (!res.ok) {
    const err: SbError = new Error(`supabase ${res.status}`);
    err.status = res.status;
    err.data = data;
    throw err;
  }
  return data;
}

/** 读取配置行；表不存在/网络失败都会抛出，由调用方返回 503（失败关闭） */
export async function loadConfig(): Promise<ChatConfigRow> {
  const rows = await sbJson("chat_config?id=eq.1&select=*");
  if (!Array.isArray(rows) || rows.length === 0) return { ...DEFAULT_CONFIG };
  const r = rows[0];
  return {
    enabled: r.enabled === true,
    interval_sec: clampInt(r.interval_sec, 5, 3600, 5),
    max_len: clampInt(r.max_len, 1, MAX_LEN_LIMIT, 300),
    notice_version: String(r.notice_version || "1"),
    notice_text: String(r.notice_text || ""),
    disabled_reason: String(r.disabled_reason || ""),
    blocked_patterns: Array.isArray(r.blocked_patterns)
      ? r.blocked_patterns.filter((p: unknown) => typeof p === "string")
      : null,
  };
}

function clampInt(v: unknown, min: number, max: number, fallback: number): number {
  const n = Number(v);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.floor(n)));
}

const DEFAULT_BLOCKED = [
  "微信",
  "威信",
  "薇信",
  "v信",
  "加我",
  "私聊",
  "扣扣",
  "q群",
  "qq群",
  "公众号",
  "二维码",
  "扫码",
  "进群",
  "拉群",
  "带单",
  "代客理财",
  "代操盘",
  "荐股",
  "老师带",
  "收益截图",
  "稳赚",
  "包赚",
  "内部消息",
  "联系方式",
];

const URL_RE = /(https?:\/\/|www\.)/i;
const DOMAIN_RE =
  /\b[a-z0-9][a-z0-9-]{0,62}\.(com|cn|net|org|io|xyz|top|vip|cc|me|co)\b/i;
const PHONE_RE = /\b1[3-9]\d{9}\b/;

/**
 * 不依赖结构化联合收窄：不同 TS 版本对可选字段的收窄表现不一致，
 * 用单对象 + 可选字段，调用方显式判断 ok 与 content 是否存在。
 */
export interface SanitizeResult {
  ok: boolean;
  content?: string;
  error?: "empty" | "too_long" | "blocked";
}

/**
 * 内容规整与最小拦截：纯文本、长度限制、控制字符清理、联系方式/链接/引流话术。
 * 命中规则只返回统一错误码，不告诉用户具体命中了哪条。
 */
export function sanitizeContent(
  raw: unknown,
  cfg: ChatConfigRow
): SanitizeResult {
  if (typeof raw !== "string") return { ok: false, error: "empty" };
  let text = raw
    .replace(/\r\n?/g, "\n")
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, "")
    .replace(/\n{3,}/g, "\n\n")
    .trim();
  if (!text) return { ok: false, error: "empty" };
  if ([...text].length > cfg.max_len) return { ok: false, error: "too_long" };

  const lower = text.toLowerCase();
  const patterns = [...DEFAULT_BLOCKED, ...(cfg.blocked_patterns || [])];
  for (const p of patterns) {
    const needle = p.trim().toLowerCase();
    if (needle && lower.includes(needle)) {
      return { ok: false, error: "blocked" };
    }
  }
  if (URL_RE.test(text) || DOMAIN_RE.test(text) || PHONE_RE.test(text)) {
    return { ok: false, error: "blocked" };
  }
  return { ok: true, content: text };
}

export function formatMessage(row: ChatMessageRow) {
  // 注意：不下发 device_id。设备号是写路径的身份凭据（x-device-id），
  // 公开后会被人拿来冒充发言或恶意触发封禁；客户端用唯一的 username 判断"是我"。
  return {
    id: row.id,
    username: row.username,
    avatar_seed: row.avatar_seed,
    content: row.content,
    created_at: row.created_at,
  };
}

/** 查询当前是否被禁言/封禁（device_id 或 IP 任一命中且未过期即生效） */
export async function findBan(
  deviceId: string,
  ipHash: string
): Promise<{ reason: string; until: string | null } | null> {
  const rows = await sbJson(
    `chat_bans?select=reason,until,device_id,ip_hash` +
      `&or=(device_id.eq.${deviceId},ip_hash.eq.${ipHash})` +
      `&order=created_at.desc&limit=10`
  );
  if (!Array.isArray(rows)) return null;
  const now = Date.now();
  for (const r of rows) {
    const until = r.until ? Date.parse(r.until) : NaN;
    if (!r.until || Number.isNaN(until) || until > now) {
      return { reason: String(r.reason || ""), until: r.until || null };
    }
  }
  return null;
}

const ADJECTIVES = [
  "沉稳", "机敏", "冷静", "从容", "低调", "敏锐", "坚定", "灵巧",
  "温和", "果断", "专注", "清醒", "稳健", "好学", "乐观", "谨慎",
  "独立", "敏捷", "踏实", "洒脱", "平和", "远见", "细腻", "爽朗",
];
const NOUNS = [
  "海豚", "松树", "灯塔", "游隼", "山雀", "溪流", "长帆", "星图",
  "罗盘", "青竹", "雪原", "白鲸", "沙丘", "孤舟", "晨光", "夜航",
  "苔原", "麦田", "风车", "岩羊", "孔雀", "云杉", "渡鸦", "琥珀",
];

function randomUsername(): string {
  const a = ADJECTIVES[Math.floor(Math.random() * ADJECTIVES.length)];
  const n = NOUNS[Math.floor(Math.random() * NOUNS.length)];
  const suffix = Math.random() < 0.35 ? String(Math.floor(Math.random() * 90) + 10) : "";
  return `${a}的${n}${suffix}`;
}

export interface ProfileRow {
  device_id: string;
  username: string;
  avatar_seed: string;
  last_sent_at: string | null;
}

/**
 * 幂等创建/返回本机身份。用户名由服务端生成且写入后不可修改，
 * 客户端每发一条消息都从 profile 取用户名，防止冒充他人。
 */
export async function ensureProfile(
  deviceId: string,
  ipHash: string
): Promise<ProfileRow | "rate_limited" | null> {
  const existing = await sbJson(
    `chat_profiles?device_id=eq.${deviceId}&select=*`
  );
  if (Array.isArray(existing) && existing.length > 0) return existing[0];

  // 同一 IP 24 小时内新建身份数限额：抬高批量刷号成本
  const since = new Date(Date.now() - 24 * 3600_000).toISOString();
  const recent = await sbJson(
    `chat_profiles?ip_hash=eq.${ipHash}&created_at=gt.${since}&select=device_id`
  );
  if (Array.isArray(recent) && recent.length >= PROFILE_PER_IP_PER_DAY) {
    return "rate_limited";
  }

  for (let i = 0; i < 6; i++) {
    const username = randomUsername();
    const avatarSeed = crypto.randomUUID().replace(/-/g, "").slice(0, 12);
    try {
      const rows = await sbJson("chat_profiles", {
        method: "POST",
        headers: { Prefer: "return=representation" },
        body: JSON.stringify({
          device_id: deviceId,
          username,
          avatar_seed: avatarSeed,
          ip_hash: ipHash,
        }),
      });
      if (Array.isArray(rows) && rows.length > 0) return rows[0];
    } catch (e) {
      const err = e as SbError;
      if (err.status === 409) {
        // 并发创建同一 device_id 或用户名撞车：若是本机已存在则直接返回
        const again = await sbJson(
          `chat_profiles?device_id=eq.${deviceId}&select=*`
        );
        if (Array.isArray(again) && again.length > 0) return again[0];
        continue;
      }
      throw e;
    }
  }
  return null;
}

export async function getProfile(deviceId: string): Promise<ProfileRow | null> {
  const rows = await sbJson(
    `chat_profiles?device_id=eq.${deviceId}&select=*`
  );
  return Array.isArray(rows) && rows.length > 0 ? rows[0] : null;
}

export function methodNotAllowed(): Response {
  return fail(405, "method_not_allowed");
}

export function upstreamError(_e: unknown): Response {
  // 配置表缺失或 Supabase 不可达时失败关闭，避免远程开关失效
  return fail(503, "unavailable");
}
