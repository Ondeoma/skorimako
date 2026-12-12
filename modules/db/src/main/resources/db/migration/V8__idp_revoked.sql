-- IdP（sruru）で使えなくなった利用者の印（管理者が手で付ける disabled とは分ける）。
-- 印がある間は、画面のセッション・API キー（取り込み・OAuth の連携・MCP を含む）を断る。キーは消さないので、IdP で戻せばそのまま使える。
alter table app_user add column idp_revoked_at timestamptz, add column idp_revoked_reason text;
