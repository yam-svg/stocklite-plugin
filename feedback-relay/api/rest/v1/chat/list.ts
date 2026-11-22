/**
 * 聊天快照列表（GET /api/rest/v1/chat/list）。
 *
 * 缓存策略：固定 URL、固定条数，响应头下发 Vercel CDN 缓存 5 秒。
 * 同一时刻所有客户端的轮询由 CDN 命中，Supabase 最多每 5 秒被读一次；
 * 客户端 5 秒轮询 + 5 秒缓存，最坏约 10 秒看到新消息，通常 5 秒。
 *
 * 响应同时携带当前配置（远程开关），关闭聊天室后已打开的客户端
 * 会在一个缓存周期内收到 enabled=false 并撤下标签页。
 * ETag 包含消息游标与配置字段，未变化时返回 304，进一步压低流量。
 */

import {
  SNAPSHOT_LIMIT,
  formatMessage,
  loadConfig,
  methodNotAllowed,
  publicConfig,
  sbJson,
  upstreamError,
  type ChatMessageRow,
} from "./_shared";

export const config = { runtime: "edge" };

// 不能同时下发 private/no-store：Vercel 会因此完全跳过 CDN 缓存（x-vercel-cache 恒为 MISS）。
// 直接给 Cache-Control 加 s-maxage，Vercel 会消费它并在回源时把 s-maxage 从浏览器响应里去掉。
const CACHE_CONTROL = "public, s-maxage=5, stale-while-revalidate=5";

export default async function handler(req: Request): Promise<Response> {
  if (req.method !== "GET") return methodNotAllowed();

  try {
    const cfg = await loadConfig();

    let rows: ChatMessageRow[] = [];
    if (cfg.enabled) {
      rows = await fetchMessages();
    }

    const etag = `W/"${hash(JSON.stringify([
      rows.length,
      rows[0]?.id ?? "-",
      cfg.enabled,
      cfg.interval_sec,
      cfg.notice_version,
      cfg.notice_text,
      cfg.disabled_reason,
    ]))}"`;

    const headers: Record<string, string> = {
      "Cache-Control": CACHE_CONTROL,
      ETag: etag,
    };

    if (req.headers.get("if-none-match") === etag) {
      return new Response(null, { status: 304, headers });
    }

    return new Response(
      JSON.stringify({
        config: publicConfig(cfg),
        messages: rows.map(formatMessage),
      }),
      {
        status: 200,
        headers: {
          ...headers,
          "content-type": "application/json; charset=utf-8",
        },
      }
    );
  } catch (e) {
    return upstreamError(e);
  }
}

async function fetchMessages(): Promise<ChatMessageRow[]> {
  const rows = (await sbJson(
    `chat_messages?select=id,username,avatar_seed,content,created_at` +
      `&status=eq.visible&order=created_at.desc&limit=${SNAPSHOT_LIMIT}`
  )) as ChatMessageRow[];
  // 以时间正序返回，客户端直接追加即可
  return Array.isArray(rows) ? rows.reverse() : [];
}

/** ETag 只能放可见 ASCII：配置文案含中文，先做 FNV-1a 双路散列 */
function hash(s: string): string {
  let a = 0x811c9dc5;
  let b = 0x01000193;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    a = Math.imul(a ^ c, 16777619);
    b = Math.imul(b + c, 2246822519);
  }
  return (a >>> 0).toString(16) + (b >>> 0).toString(16);
}
