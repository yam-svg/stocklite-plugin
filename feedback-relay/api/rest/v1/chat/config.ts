/**
 * 聊天室远程配置（GET /api/rest/v1/chat/config）。
 *
 * 设置页与启动时读取开关/协议版本；CDN 缓存 10 秒。
 * 已打开聊天页的客户端还会在每次快照轮询里拿到配置（列表响应自带），
 * 因此远程关闭最迟在一个轮询周期内生效，这里只负责冷启动与设置页。
 */

import {
  loadConfig,
  methodNotAllowed,
  publicConfig,
  upstreamError,
} from "./_shared";

export const config = { runtime: "edge" };

export default async function handler(req: Request): Promise<Response> {
  if (req.method !== "GET") return methodNotAllowed();

  try {
    const cfg = await loadConfig();
    return new Response(JSON.stringify({ config: publicConfig(cfg) }), {
      status: 200,
      headers: {
        "content-type": "application/json; charset=utf-8",
        // 与 list 相同：不能带 private/no-store，否则 CDN 不缓存
        "Cache-Control": "public, s-maxage=10, stale-while-revalidate=10",
      },
    });
  } catch (e) {
    return upstreamError(e);
  }
}
