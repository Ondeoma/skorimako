-- キーごとの書けるストリームの範囲（名前の前方一致の並び. 空ならどのストリームにも書ける）
alter table api_key add column streams text[] not null default '{}';
