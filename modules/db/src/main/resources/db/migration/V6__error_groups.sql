-- エラーの集約（例外の種類ごとのまとめ）
-- 取り込んだログ（ERROR 以上・例外の列があるもの）・トレース（ERROR のスパンの例外のイベント）・RUM（error）から、
-- フィンガープリント（サービス・環境・エラーコード・例外の型・自分のコードの上位のフレーム）ごとに 1 行にまとめる

create table error_group (
  id               uuid primary key,
  fingerprint      text not null unique,
  service          text not null,
  environment      text not null default '',
  source           text not null,                     -- 最初に見たところ: log・span・rum
  stream_type      text not null,                     -- 閲覧の権限はこのストリームで決める
  stream           text not null,
  error_code       text,                              -- SKEA-2005 など（あれば）
  exception_type   text not null default '',
  title            text not null,                     -- 最初に見たメッセージの 1 行目
  culprit          text not null default '',          -- 最上位の自分のコードのフレーム
  frames           text[] not null default '{}',      -- 鍵に使った正規化したフレーム
  message          text not null default '',          -- 代表（最後に見たもの）のメッセージ
  stacktrace       text not null default '',          -- 代表のスタックトレース
  first_seen       timestamptz not null,
  last_seen        timestamptz not null,
  count            bigint not null default 0,
  first_version    text not null default '',
  last_version     text not null default '',
  status           text not null default 'open' check (status in ('open', 'resolved', 'ignored')),
  status_by        uuid references app_user(id) on delete set null,
  status_at        timestamptz,
  resolved_versions text[] not null default '{}',     -- 対応済みにしたときに見ていた版（その版での発生は再発にしない）
  regressed_at     timestamptz,
  regression_count int not null default 0,
  last_notified_at timestamptz,
  created_at       timestamptz not null default now()
);
create index error_group_last_seen_idx on error_group (last_seen desc);
create index error_group_service_idx on error_group (service, last_seen desc);

-- 時間（1 時間）ごとの回数
create table error_hourly (
  group_id uuid not null references error_group(id) on delete cascade,
  hour     timestamptz not null,
  count    bigint not null default 0,
  primary key (group_id, hour)
);
create index error_hourly_hour_idx on error_hourly (hour);

-- 版（service.version）ごとの回数
create table error_version (
  group_id   uuid not null references error_group(id) on delete cascade,
  version    text not null,
  count      bigint not null default 0,
  first_seen timestamptz not null,
  last_seen  timestamptz not null,
  primary key (group_id, version)
);

-- 発生の例（種類ごとに新しいものを一定の数だけ残す）
create table error_sample (
  id       bigserial primary key,
  group_id uuid not null references error_group(id) on delete cascade,
  at       timestamptz not null,
  source   text not null,
  version  text not null default '',
  message  text not null default '',
  trace_id text,
  span_id  text
);
create index error_sample_group_idx on error_sample (group_id, at desc);

-- エラーの通知の設定（全体で 1 行）
create table error_notify_setting (
  id                int primary key default 1 check (id = 1),
  destination_ids   uuid[] not null default '{}',
  notify_new        boolean not null default true,
  notify_regression boolean not null default true,
  notify_spike      boolean not null default true,
  interval_minutes  int not null default 60,
  services          text[] not null default '{}',
  updated_by        uuid references app_user(id) on delete set null,
  updated_at        timestamptz not null default now()
);
insert into error_notify_setting (id) values (1);

-- エラーの通知の送信待ち（アラートと同じく、全ノードが SKIP LOCKED で取り合う）
create table error_delivery (
  id             uuid primary key,
  group_id       uuid not null references error_group(id) on delete cascade,
  destination_id uuid not null references alert_destination(id) on delete cascade,
  event          text not null check (event in ('new', 'regression', 'spike')),
  title          text not null,
  body           text not null,
  status         text not null default 'pending' check (status in ('pending', 'sent', 'failed', 'skipped')),
  attempts       int not null default 0,
  next_at        timestamptz not null default now(),
  last_error     text,
  created_at     timestamptz not null default now(),
  sent_at        timestamptz
);
create index error_delivery_pending_idx on error_delivery (next_at) where status = 'pending';
