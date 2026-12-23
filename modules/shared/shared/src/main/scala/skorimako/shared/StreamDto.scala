package skorimako.shared

import io.circe.*

import java.util.UUID

// API の型: ストリーム・検索・フロントエンドの観測（RUM）。

// ------------------------------------------------------------------ ストリーム

/** allowedGroups は閲覧できる IdP のグループ（空ならログインした全員）、maxRowsPerMinute は取り込みの上限（ノードごと）. */
final case class StreamDto(id: UUID,
                           name: String,
                           streamType: String,
                           retentionDays: Int,
                           docCount: Long,
                           storedBytes: Long,
                           fileCount: Long,
                           minTs: Option[Long],
                           maxTs: Option[Long],
                           description: String,
                           unit: String,
                           metricType: String,
                           updatedAt: Timestamp,
                           allowedGroups: List[String],
                           maxRowsPerMinute: Option[Int]) derives Encoder.AsObject, Decoder

/** 管理画面のストリーム（見られないものも. visible: 自分も通常の画面で見られるか）. */
final case class AdminStreamDto(id: UUID,
                                name: String,
                                streamType: String,
                                docCount: Long,
                                storedBytes: Long,
                                allowedGroups: List[String],
                                visible: Boolean) derives Encoder.AsObject, Decoder

final case class FieldDto(name: String, fieldType: String) derives Encoder.AsObject, Decoder

final case class StreamDetailDto(stream: StreamDto, fields: List[FieldDto]) derives Encoder.AsObject, Decoder

/** maxRowsPerMinute は 0 で上限なし. */
final case class UpdateStreamReq(retentionDays: Option[Int],
                                 description: Option[String],
                                 allowedGroups: Option[List[String]] = None,
                                 maxRowsPerMinute: Option[Int] = None) derives Encoder.AsObject, Decoder

/** 取り込みの変換. kind: mask・drop_field・drop_rows・sample・rename. */
object IngestRuleKind {
  val Mask = "mask"
  val DropField = "drop_field"
  val DropRows = "drop_rows"
  val Sample = "sample"
  val Rename = "rename"
  val all: List[String] = List(Mask, DropField, DropRows, Sample, Rename)
  def label(k: String): String = k match {
    case Mask => "値を伏せる"
    case DropField => "列を落とす"
    case DropRows => "行を捨てる"
    case Sample => "間引く"
    case Rename => "列の名前を変える"
    case _ => k
  }

  /** mask の既定の型. */
  val presets: List[(String, String)] = List(
    "email" -> "メールアドレス",
    "card" -> "カード番号",
    "phone" -> "電話番号",
    "ipv4" -> "IPv4 アドレス",
    "token" -> "トークン・パスワードらしい値"
  )
}

final case class IngestRuleDto(id: UUID,
                               streamType: String,
                               stream: String,
                               position: Int,
                               kind: String,
                               field: String,
                               pattern: String,
                               replacement: String,
                               ratio: Double,
                               enabled: Boolean) derives Encoder.AsObject, Decoder

final case class IngestRuleReq(streamType: String,
                               stream: String,
                               position: Int,
                               kind: String,
                               field: String,
                               pattern: String,
                               replacement: String,
                               ratio: Double,
                               enabled: Boolean) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ 検索

/** SQL で検索する. FROM にはストリームの名前を書く（例: SELECT * FROM "default"）. start・end はマイクロ秒. */
final case class SqlQueryReq(streamType: String, sql: String, start: Long, end: Long, limit: Option[Int])
  derives Encoder.AsObject, Decoder

final case class ColumnDto(name: String, columnType: String) derives Encoder.AsObject, Decoder

final case class QueryResultDto(columns: List[ColumnDto],
                                rows: List[List[Json]],
                                tookMs: Long,
                                scannedFiles: Int,
                                scannedBytes: Long,
                                truncated: Boolean) derives Encoder.AsObject, Decoder

/** ログの検索. where は SQL の条件（例: severity_text = 'ERROR'）、keyword は本文などの部分一致. order は desc（新しい順）か asc. */
final case class LogSearchReq(stream: String,
                              start: Long,
                              end: Long,
                              where: Option[String],
                              keyword: Option[String],
                              limit: Option[Int],
                              offset: Option[Int],
                              order: Option[String],
                              streamType: Option[String] = None) derives Encoder.AsObject, Decoder

final case class BucketDto(t: Long, count: Long) derives Encoder.AsObject, Decoder

final case class LogSearchDto(result: QueryResultDto,
                              total: Long,
                              histogram: List[BucketDto],
                              intervalMicros: Long,
                              sql: String)
  derives Encoder.AsObject, Decoder

/** メトリクスの検索. agg: avg・sum・min・max・count・last・rate（カウンターの毎秒の増え方）・p50・p90・p95・p99. */
final case class MetricQueryReq(metric: String,
                                start: Long,
                                end: Long,
                                agg: String,
                                groupBy: List[String],
                                where: Option[String],
                                stepSeconds: Option[Int]) derives Encoder.AsObject, Decoder

final case class PointDto(t: Long, v: Option[Double]) derives Encoder.AsObject, Decoder

final case class SeriesDto(labels: Map[String, String], points: List[PointDto]) derives Encoder.AsObject, Decoder

final case class MetricResultDto(series: List[SeriesDto], stepSeconds: Int, sql: String, truncated: Boolean)
  derives Encoder.AsObject, Decoder

object MetricAgg {
  val all: List[String] = List("avg", "sum", "min", "max", "count", "last", "rate", "p50", "p90", "p95", "p99")
  def label(a: String): String = a match {
    case "avg" => "平均"
    case "sum" => "合計"
    case "min" => "最小"
    case "max" => "最大"
    case "count" => "件数"
    case "last" => "最後の値"
    case "rate" => "毎秒の増加（カウンター）"
    case p => p
  }
}

/** トレースの検索（トレースの索引から）. */
final case class TraceSearchReq(start: Long,
                                end: Long,
                                service: Option[String],
                                name: Option[String],
                                minDurationMs: Option[Double],
                                errorsOnly: Option[Boolean],
                                stream: Option[String],
                                limit: Option[Int]) derives Encoder.AsObject, Decoder

final case class TraceSummaryDto(traceId: String,
                                 stream: String,
                                 service: String,
                                 rootName: String,
                                 start: Long,
                                 durationMicros: Long,
                                 spanCount: Int,
                                 errorCount: Int,
                                 services: List[String]) derives Encoder.AsObject, Decoder

final case class TraceDto(traceId: String, spans: List[Json]) derives Encoder.AsObject, Decoder

final case class ServiceDto(name: String, traceCount: Long, errorCount: Long) derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ フロントエンドの観測（RUM）

final case class RumAppDto(id: UUID,
                           name: String,
                           token: String,
                           origins: List[String],
                           stream: String,
                           createdAt: Timestamp)
  derives Encoder.AsObject, Decoder

final case class RumAppReq(name: String, origins: List[String], stream: Option[String]) derives Encoder.AsObject,
    Decoder
