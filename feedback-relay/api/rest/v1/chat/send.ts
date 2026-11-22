/**
 * 发消息（POST /api/rest/v1/chat/send）。
 *
 * 永不缓存。每次请求都直连 Supabase 完成以下校验，确保远程开关、
 * 封禁与 5 秒发言间隔无法被客户端绕过：
 *   1. 聊天室是否开启（chat_config.enabled）
 *   2. device_id / IP 是否被封禁（chat_bans）
 *   3. 发言间隔（条件更新 chat_profiles.last_sent_at，原子判定）
 *   4. 内容长度与联系方式/引流话术拦截
 *
 * 幂等：客户端带 client_msg_id，超时重发不会产生重复消息。
 * 用户名与头像从 profile 读取，忽略请求体里的任何身份字段。
 */

import {
  deviceIdOf,
  fail,
  findBan,
  formatMessage,
  getProfile,
  hashIp,
  isUuid,
  json,
  loadConfig,
  methodNotAllowed,
  sanitizeContent,
  sbJson,
  upstreamError,
  type ChatMessageRow,
} from "./_shared";

export const config = { runtime: "edge" };

export default async function handler(req: Request): Promise<Response> {
  if (req.method !== "POST") return methodNotAllowed();

  const deviceId = deviceIdOf(req);
  if (!deviceId) return fail(400, "invalid_device");

  let body: { content?: unknown; client_msg_id?: unknown };
  try {
    body = await req.json();
  } catch {
    return fail(400, "invalid_json");
  }
  const clientMsgId =
    typeof body.client_msg_id === "string" ? body.client_msg_id.trim() : "";
  if (!isUuid(clientMsgId)) return fail(400, "invalid_message_id");

  try {
    const cfg = await loadConfig();
    if (!cfg.enabled) {
      return fail(403, "chat_disabled", {
        reason: cfg.disabled_reason || "",
      });
    }

    const ipHash = await hashIp(req);
    const banned = await findBan(deviceId, ipHash);
    if (banned) {
      return fail(403, "banned", { reason: banned.reason || "" });
    }

    const profile = await getProfile(deviceId);
    if (!profile) return fail(400, "no_profile");

    // 幂等：同一条消息重试直接回放，不重复入库、不消耗发言间隔
    const existed = await sbJson(
      `chat_messages?client_msg_id=eq.${clientMsgId}&device_id=eq.${deviceId}&select=*`
    );
    if (Array.isArray(existed) && existed.length > 0) {
      return json({ message: formatMessage(existed[0]) });
    }

    const sanitized = sanitizeContent(body.content, cfg);
    if (!sanitized.ok || typeof sanitized.content !== "string") {
      return fail(422, sanitized.error || "blocked");
    }
    const content = sanitized.content;

    // 原子限流：只有 last_sent_at 早于截止时间才允许更新成功
    const now = new Date();
    const cutoff = new Date(now.getTime() - cfg.interval_sec * 1000).toISOString();
    const updated = await sbJson(
      `chat_profiles?device_id=eq.${deviceId}` +
        `&or=(last_sent_at.is.null,last_sent_at.lt.${encodeURIComponent(cutoff)})`,
      {
        method: "PATCH",
        headers: { Prefer: "return=representation" },
        body: JSON.stringify({ last_sent_at: now.toISOString() }),
      }
    );
    if (!Array.isArray(updated) || updated.length === 0) {
      return rateLimited(profile.last_sent_at, cfg.interval_sec);
    }

    let inserted: ChatMessageRow;
    try {
      const rows = await sbJson("chat_messages", {
        method: "POST",
        headers: { Prefer: "return=representation" },
        body: JSON.stringify({
          client_msg_id: clientMsgId,
          device_id: deviceId,
          username: profile.username,
          avatar_seed: profile.avatar_seed,
          content: content,
          status: "visible",
        }),
      });
      inserted = rows[0];
    } catch (e) {
      // 并发重试撞唯一键：回放已有消息
      const err = e as { status?: number };
      if (err.status === 409) {
        const again = await sbJson(
          `chat_messages?client_msg_id=eq.${clientMsgId}&device_id=eq.${deviceId}&select=*`
        );
        if (Array.isArray(again) && again.length > 0) {
          return json({ message: formatMessage(again[0]) });
        }
      }
      throw e;
    }

    return json({ message: formatMessage(inserted) });
  } catch (e) {
    return upstreamError(e);
  }
}

/** 距下一次可发言还有多少秒：以服务端记录的时间为准，客户端时钟不可信 */
function rateLimited(lastSentAt: string | null, intervalSec: number): Response {
  const last = lastSentAt ? Date.parse(lastSentAt) : NaN;
  const remain = Number.isNaN(last)
    ? intervalSec
    : Math.max(1, Math.ceil((last + intervalSec * 1000 - Date.now()) / 1000));
  return json({ error: "rate_limited", retry_after: remain }, 429, {
    "Retry-After": String(remain),
  });
}
