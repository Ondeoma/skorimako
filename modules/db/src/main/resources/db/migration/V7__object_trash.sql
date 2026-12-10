-- 消したストリームのファイル（S3 のキー）. ストリームの行と一緒にファイルの行も消えるので、キーをここに移し、
-- 片付け（purgeLoop）が S3 から消せたものから行を消す（S3 の削除に失敗しても、次の片付けで消し直す）
create table object_trash (
  s3_key     text primary key,
  created_at timestamptz not null default now()
);
