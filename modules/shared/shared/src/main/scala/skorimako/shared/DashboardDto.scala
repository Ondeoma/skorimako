package skorimako.shared

import io.circe.*

import java.util.UUID

// API の型: ダッシュボード・ホーム・サービス・リンクの要約。

// ------------------------------------------------------------------ ダッシュボード

object PanelKind {
  val Line = "line"
  val Bar = "bar"
  val Stat = "stat"
  val Table = "table"
  val all: List[String] = List(Line, Bar, Stat, Table)
  def label(k: String): String = k match {
    case Line => "折れ線"
    case Bar => "棒"
    case Stat => "数値"
    case Table => "表"
    case _ => k
  }
}

/**
 * パネル. sql の結果の1列目を時刻（マイクロ秒）、残りの数値の列を系列として描く（line・bar）.
 * stat は1行目の最初の数値、table は結果をそのまま. sql の中の $__interval は区切りの長さ（マイクロ秒）に置き換える.
 */
/** spec: かんたん作成（選んで組み立てる）で作ったパネルの指定. あれば編集のときにかんたん作成で開き直せる（SQL はそこから作ったもの）. */
final case class PanelDto(id: String,
                          title: String,
                          kind: String,
                          streamType: String,
                          sql: String,
                          width: Int,
                          unit: String,
                          spec: Option[PanelSpec] = None) derives Encoder.AsObject, Decoder

/** パネルの条件の1行. op は PanelOp のどれか. */
final case class PanelFilter(field: String, op: String, value: String) derives Encoder.AsObject, Decoder

/**
 * かんたん作成のパネルの指定. measure は集計（count・avg・sum・min・max・last・p50〜p99・rate）、field は集計する列（count・メトリクスでは不要）.
 * groupBy で系列（表なら行）を分け、多いときは上位 topN だけにする. service は service_name の絞り込み.
 */
final case class PanelSpec(streamType: String,
                           stream: String,
                           measure: String,
                           field: Option[String],
                           groupBy: Option[String],
                           filters: List[PanelFilter],
                           service: Option[String],
                           topN: Option[Int]) derives Encoder.AsObject, Decoder

final case class PanelSqlReq(spec: PanelSpec, kind: String) derives Encoder.AsObject, Decoder

/** 組み立てた SQL と、単位の目安（トレースの所要時間なら ms）. */
final case class PanelSqlDto(sql: String, unit: String) derives Encoder.AsObject, Decoder

object PanelOp {
  val all: List[String] = List("=", "!=", "contains", ">", ">=", "<", "<=", "exists")
  def label(o: String): String = o match {
    case "contains" => "を含む"
    case "exists" => "がある"
    case x => x
  }
}

final case class DashboardDto(id: UUID,
                              name: String,
                              description: String,
                              panels: List[PanelDto],
                              createdBy: Option[UserBrief],
                              updatedAt: Timestamp) derives Encoder.AsObject, Decoder

final case class DashboardBrief(id: UUID, name: String, description: String, panelCount: Int, updatedAt: Timestamp)
  derives Encoder.AsObject, Decoder

final case class DashboardReq(name: String, description: String, panels: List[PanelDto]) derives Encoder.AsObject,
    Decoder

// ------------------------------------------------------------------ ホーム

final case class OverviewDto(streams: List[StreamDto],
                             firing: List[AlertRuleDto],
                             recentEvents: List[AlertEventDto],
                             ingestedToday: Long)
  derives Encoder.AsObject, Decoder

// ------------------------------------------------------------------ サービス（トレースから）

/** サービスごとの要求の数・エラー・所要時間（ルートのスパンではなく、サービスの入口のスパン: SERVER・CONSUMER）. */
final case class ServiceStatDto(name: String,
                                requests: Long,
                                errors: Long,
                                rps: Double,
                                p50Ms: Double,
                                p95Ms: Double,
                                p99Ms: Double)
  derives Encoder.AsObject, Decoder

/** サービス間の呼び出し（親のスパンのサービス → 子のスパンのサービス）. */
final case class ServiceEdgeDto(from: String, to: String, calls: Long, errors: Long, p95Ms: Double)
  derives Encoder.AsObject, Decoder

final case class ServiceMapDto(services: List[ServiceStatDto], edges: List[ServiceEdgeDto]) derives Encoder.AsObject,
    Decoder

/** サービスの時系列（区切りごとの要求・エラー・p95）. */
final case class ServiceSeriesDto(name: String, points: List[ServicePointDto]) derives Encoder.AsObject, Decoder
final case class ServicePointDto(t: Long, requests: Long, errors: Long, p95Ms: Option[Double]) derives Encoder.AsObject,
    Decoder

// ------------------------------------------------------------------ リンクの要約（stui などから）

final case class LinkLookupReq(urls: List[String]) derives Encoder.AsObject, Decoder

/** kind: trace・alert・dashboard・logs・metric. status は alert の状態など. */
final case class LinkInfoDto(url: String, kind: String, title: String, summary: String, status: Option[String])
  derives Encoder.AsObject, Decoder
