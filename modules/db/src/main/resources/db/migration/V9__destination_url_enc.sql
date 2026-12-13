-- 通知先の URL のうち、URL そのものが鍵のもの（stui の受信 Webhook・Slack 互換の Webhook）は、APP_SECRET の鍵で暗号化して url_enc に持つ
-- （平文の url からの移し替えは、起動のときにコードで行う〔APP_SECRET は DB から分からないため〕. 移したら url は null にする.
--   url の列は、移し終えたことを確かめられる次の版で、暗号化する種類の分を消す）
alter table alert_destination add column url_enc text, alter column url drop not null;
