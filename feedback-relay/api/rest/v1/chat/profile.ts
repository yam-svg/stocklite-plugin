/**
 * 聊天室身份（POST /api/rest/v1/chat/profile）。
 *
 * 匿名身份 = 本机 UUID（x-device-id 头）+ 服务端生成的随机用户名/头像种子。
 * 用户名写入后不可修改；之后发消息时服务端只认 profile 里的用户名，
 * 客户端无法通过改请求体冒充他人。
 */

import {
  deviceIdOf,
  ensureProfile,
  fail,
  hashIp,
  json,
  methodNotAllowed,
  upstreamError,
} from "./_shared";

export const config = { runtime: "edge" };

export default async function handler(req: Request): Promise<Response> {
  if (req.method !== "POST") return methodNotAllowed();

  const deviceId = deviceIdOf(req);
  if (!deviceId) return fail(400, "invalid_device");

  try {
    const ipHash = await hashIp(req);
    const profile = await ensureProfile(deviceId, ipHash);
    if (profile === "rate_limited") {
      return fail(429, "too_many_profiles");
    }
    if (!profile) return fail(503, "profile_unavailable");

    return json({
      profile: {
        device_id: profile.device_id,
        username: profile.username,
        avatar_seed: profile.avatar_seed,
      },
    });
  } catch (e) {
    return upstreamError(e);
  }
}
