#!/usr/bin/env bash
# 複数台の構成（scripts/ha-up.sh）の試験: ノードを止めながら、ダッシュボードの作成・読み出しが続けられるか（流れは lib.sh の ha_check）.
# 加えて、ノードごとに取り込んだログが、書き出す前（各ノードのバッファ）も書き出した後（S3）も、どのノードからも読めるかを確かめる
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib.sh
RUN="HA $(date +%H%M%S)"
ha_create() { ha_api POST /api/dashboards "{\"name\":\"$RUN $1\",\"description\":\"\",\"panels\":[]}" | ha_json "d['id']"; }
ha_read() { ha_api GET "/api/dashboards/$1"; }
ha_count() { ha_api GET /api/dashboards | ha_json "len([x for x in d if x['name'].startswith('$RUN ')])"; }
# ストリーム $STREAM の件数を、続けて 3 回（ラウンドロビンで 3 台）数えて並べる
ha_counts() {
  local end i
  end=$(python3 -c 'import time; print(int(time.time() * 1e6) + 60_000_000)')
  for i in 1 2 3; do
    ha_api POST /api/query/sql "{\"streamType\":\"logs\",\"sql\":\"SELECT count(*) AS n FROM \\\"$STREAM\\\"\",\"start\":0,\"end\":$end}" \
      | ha_json "list(d['rows'][0].values())[0] if isinstance(d['rows'][0], dict) else d['rows'][0][0]"
  done | tr '\n' ' ' | sed 's/ $//'
}
ha_extra() {
  echo "== 取り込んだログが、どのノードからも読めるか"
  local key i now got
  STREAM="ha$(date +%H%M%S)"
  key=$(ha_api POST /api/me/keys '{"name":"ha","scopes":["read","write","ingest"]}' | ha_json "d['key']")
  # 6 回に分けて送る（ラウンドロビンで 3 台に 2 回ずつ）
  for i in 1 2 3 4 5 6; do
    now=$(python3 -c 'import time; print(int(time.time() * 1e9))')
    curl -sf -X POST "$HA_BASE/v1/logs" -H "Authorization: Bearer $key" -H 'Content-Type: application/json' \
      -H "X-Skorimako-Stream: $STREAM" \
      -d "{\"resourceLogs\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":\"ha-test\"}}]},\"scopeLogs\":[{\"logRecords\":[{\"timeUnixNano\":\"$now\",\"severityNumber\":9,\"body\":{\"stringValue\":\"HA の試験 $i\"}}]}]}]}" >/dev/null
  done
  # 書き出す前: 取り込んだノードのバッファを、検索したノードが集める
  got=$(ha_counts)
  echo "直後の件数（3 台）: $got"
  [ "$got" = "6 6 6" ] || { echo "NG: 書き出す前の行が揃わない"; return 1; }
  # 書き出した後（FLUSH_SECONDS の後）: S3 の Parquet から読む
  sleep 12
  got=$(ha_counts)
  echo "書き出し後の件数（3 台）: $got"
  [ "$got" = "6 6 6" ] || { echo "NG: 書き出した後の行が揃わない"; return 1; }
  echo "OK: 6 件のログが、書き出す前も後も、どのノードからも読めた"
}
ha_check
