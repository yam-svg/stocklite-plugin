# 聊天室后端部署说明

聊天室沿用反馈通道的 Supabase 项目，但**读写全部走 Vercel Edge Function**（service_role），
anon key 对聊天相关表既不能读也不能写。这样限流、封禁、敏感词拦截才不会被客户端绕过。

```
插件 ──HTTPS──> fb.fanshu.xyz/api/rest/v1/chat/*（Vercel Edge Function）
                                  │
                                  └── service_role ──> Supabase PostgREST
```

## 1. 建表与权限（Supabase SQL Editor）

```sql
-- 单行配置：远程开关、发言间隔、长度、协议与屏蔽词
create table if not exists public.chat_config (
  id               int primary key default 1 check (id = 1),
  enabled          boolean not null default true,
  interval_sec     int  not null default 5  check (interval_sec between 5 and 3600),
  max_len          int  not null default 300 check (max_len between 1 and 500),
  notice_version   text not null default '1',
  notice_text      text not null default '',
  disabled_reason  text not null default '',
  blocked_patterns text[] not null default '{}',
  updated_at       timestamptz not null default now()
);
insert into public.chat_config (id) values (1) on conflict (id) do nothing;

-- 匿名身份：device_id 由客户端生成，用户名/头像由服务端生成且不可修改
create table if not exists public.chat_profiles (
  device_id    uuid primary key,
  username     text not null unique check (char_length(username) between 1 and 24),
  avatar_seed  text not null,
  ip_hash      text,
  created_at   timestamptz not null default now(),
  last_sent_at timestamptz
);
create index if not exists chat_profiles_ip_idx
  on public.chat_profiles (ip_hash, created_at desc);

create table if not exists public.chat_messages (
  id            uuid primary key default gen_random_uuid(),
  client_msg_id uuid not null unique,
  device_id     uuid not null references public.chat_profiles(device_id) on delete cascade,
  username      text not null,
  avatar_seed   text not null,
  content       text not null check (char_length(content) between 1 and 500),
  status        text not null default 'visible' check (status in ('visible', 'hidden')),
  created_at    timestamptz not null default now()
);
create index if not exists chat_messages_time_idx
  on public.chat_messages (created_at desc) where status = 'visible';

create table if not exists public.chat_bans (
  id         uuid primary key default gen_random_uuid(),
  device_id  uuid,
  ip_hash    text,
  reason     text not null default '',
  until      timestamptz,          -- null = 永久
  created_at timestamptz not null default now()
);
create index if not exists chat_bans_device_idx on public.chat_bans (device_id);
create index if not exists chat_bans_ip_idx     on public.chat_bans (ip_hash);

-- 只通过 service_role 访问：开启 RLS 且不建任何 anon 策略 = 匿名 key 全部拒绝
alter table public.chat_config   enable row level security;
alter table public.chat_profiles enable row level security;
alter table public.chat_messages enable row level security;
alter table public.chat_bans     enable row level security;

revoke all on public.chat_config   from anon, authenticated;
revoke all on public.chat_profiles from anon, authenticated;
revoke all on public.chat_messages from anon, authenticated;
revoke all on public.chat_bans     from anon, authenticated;
```

> 反馈表 `feedback` 的 RLS 策略保持不变，聊天室不依赖它。

## 2. Vercel 环境变量

在 Vercel 项目（`feedback-relay` 所在项目）的 Settings → Environment Variables 添加：

| 变量 | 必填 | 说明 |
|---|---|---|
| `SUPABASE_SERVICE_ROLE_KEY` | 是 | Supabase → Settings → API Keys 的 service_role / secret key，**绝不能下发客户端** |
| `SUPABASE_URL` | 否 | 默认已指向 StockLite 项目 |
| `CHAT_IP_SALT` | 否 | IP 哈希盐，建议设置一个随机字符串 |

## 3. 部署与验证

```bash
cd feedback-relay
npx vercel --prod
```

验证（应返回 200 和 `{"config":...,"messages":[]}`）：

```bash
curl -s -H 'x-device-id: 00000000-0000-0000-0000-000000000000' \
  https://fb.fanshu.xyz/api/rest/v1/chat/list

# 5 秒内重复请求应命中 CDN 缓存（x-vercel-cache: HIT）
curl -sI https://fb.fanshu.xyz/api/rest/v1/chat/list | grep -i x-vercel-cache
```

临时把插件指向测试域名可免重编译：

```
-Dstocklite.chat.baseUrl=https://fb.fanshu.xyz/api
```

## 4. 日常管理（Supabase SQL Editor）

**远程关闭聊天室（tab 与设置项同时置灰）**

```sql
update public.chat_config
set enabled = false, disabled_reason = '临时维护，稍后恢复', updated_at = now()
where id = 1;
```

**恢复**

```sql
update public.chat_config
set enabled = true, disabled_reason = '', updated_at = now()
where id = 1;
```

已打开聊天页的用户最迟在一个轮询周期内看到“已暂停”并撤下标签页；
发言接口每次都查库，关闭后立即拒发。

**封禁设备（可指定到期时间，不写 until 为永久）**

```sql
insert into public.chat_bans (device_id, reason, until)
values ('<device_id>', '广告引流', now() + interval '7 days');
```

**按 IP 封禁**（先从消息/身份表查哈希，再封）

```sql
select username, device_id, ip_hash, created_at
from public.chat_profiles
where username = '<用户名>';

insert into public.chat_bans (ip_hash, reason, until)
values ('<ip_hash>', '同 IP 批量刷号', now() + interval '1 day');
```

**隐藏违规消息**（保留原始记录，前台不再展示）

```sql
update public.chat_messages set status = 'hidden' where id = '<消息 id>';
-- 可按设备批量隐藏：
update public.chat_messages set status = 'hidden' where device_id = '<device_id>';
```

**追加屏蔽词**（只匹配服务端，不下发客户端）

```sql
update public.chat_config
set blocked_patterns = blocked_patterns || array['新词1', '新词2'], updated_at = now()
where id = 1;
```

**更新协议/合规提示**（客户端检测到 version 变化会强制重新同意）

```sql
update public.chat_config
set notice_version = '2',
    notice_text = '新的协议内容……',
    updated_at = now()
where id = 1;
```

**调整发言间隔 / 最大长度**

```sql
update public.chat_config
set interval_sec = 8, max_len = 200, updated_at = now()
where id = 1;
```

**数据留存**：合规要求日志留存不少于 6 个月，建议按 180 天清理消息：

```sql
delete from public.chat_messages where created_at < now() - interval '180 days';
```

## 5. 缓存与及时性

- `GET /chat/list`：`Vercel-CDN-Cache-Control: public, s-maxage=5, stale-while-revalidate=5`，
  固定 URL、固定 50 条，所有客户端共享同一份缓存；带 ETag（配置文案含中文，先散列成 ASCII），未变化返回 304。
  响应不下发 `device_id`：设备号是写路径的身份凭据，公开后可被拿来冒充发言或恶意触发封禁；
  客户端用服务端唯一生成的用户名判断「这条是我发的」。
- 客户端 5 秒轮询，最坏约 10 秒看到新消息，通常 5 秒；自己发送的消息本地立即上屏。
- `GET /chat/config`：缓存 10 秒，仅冷启动/设置页使用；聊天页轮询的列表响应本身带配置，
  因此远程开关的生效延迟等于轮询周期。
- `POST /chat/send`、`POST /chat/profile`：不缓存，永远直连数据库校验开关、封禁与间隔。
- `GET /chat/history`：不缓存，按游标向上翻页，频率低。

## 6. 已知限制

- 匿名 `device_id` 可删除本地状态后重生成，封禁只能提高成本，不能绝对阻止换号；
  IP 哈希封禁与单 IP 每日新建身份上限（30）用于抬高成本。
- 同一 NAT 下多个用户共用 IP，按 IP 封禁会误伤，建议优先按 device_id 封禁。
- 5 秒间隔由服务端原子判定（条件更新 `last_sent_at`），多开窗口也无法绕过。
