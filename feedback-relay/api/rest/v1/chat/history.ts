/**
 * 历史消息（GET /api/rest/v1/chat/history?before=<ISO 时间>）。
 *
 * 向上翻页专用：URL 带游标，无法 CDN 缓存，但只在用户主动加载更早消息时调用，
 * 频率远低于快照轮询，直接查库。
 */

import {
  HISTORY_LIMIT,
  fail,
  formatMessage,
  loadConfig,
  methodNotAllowed,
  sbJson,
  upstreamError,
  type ChatMessageRow,
} from "./_shared";

export const config = { runtime: "edge" };

export default async function handler(req: Request): Promise<Response> {
  if (req.method !== "GET") return methodNotAllowed();

  const url = new URL(req.url);
  const before = url.searchParams.get("before") || "";
  // 只接受 ISO 时间，防止把任意内容拼进 PostgREST 过滤表达式
  if (!/^\d{4}-\d{2}-\d{2}T[\d:.]+(Z|[+-]\d{2}:?\d{2})$/.test(before)) {
    return fail(400, "invalid_cursor");
  }

  try {
    const cfg = await loadConfig();
    if (!cfg.enabled) {
      return fail(403, "chat_disabled", { reason: cfg.disabled_reason || "" });
    }

    const rows = (await sbJson(
      `chat_messages?select=id,username,avatar_seed,content,created_at` +
        `&status=eq.visible&created_at=lt.${encodeURIComponent(before)}` +
        `&order=created_at.desc&limit=${HISTORY_LIMIT}`
    )) as ChatMessageRow[];

    return new Response(
      JSON.stringify({
        messages: Array.isArray(rows) ? rows.reverse().map(formatMessage) : [],
      }),
      {
        status: 200,
        headers: {
          "content-type": "application/json; charset=utf-8",
          "cache-control": "no-store",
        },
      }
    );
  } catch (e) {
    return upstreamError(e);
  }
}
