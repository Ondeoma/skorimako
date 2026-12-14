package skorimako.shared

import io.circe.*

import java.util.UUID

// バックエンド(JVM)と画面(Scala.js)の両方で使う API の型（共通の型と利用者・設定。ほかは種類ごとの *Dto.scala）。
// 日時は Timestamp（JVM では Instant）。観測データの時刻は UNIX エポックからのマイクロ秒（Long）。

/** ストリーム（データの入れ物）の種類. */
object StreamType {
  val Logs = "logs"
  val Metrics = "metrics"
  val Traces = "traces"
  val Rum = "rum"
  val all: List[String] = List(Logs, Metrics, Traces, Rum)
  def label(t: String): String = t match {
    case Logs => "ログ"
    case Metrics => "メトリクス"
    case Traces => "トレース"
    case Rum => "フロントエンド"
    case _ => t
  }
}

/** 列の型（Parquet・DuckDB の型に対応する）. */
object FieldType {
  val Utf8 = "utf8"
  val Int64 = "int64"
  val Float64 = "float64"
  val Boolean = "boolean"
  val all: List[String] = List(Utf8, Int64, Float64, Boolean)
}

/** どの種類のストリームにもある列. */
object Columns {

  /** 時刻（マイクロ秒）. */
  val Timestamp = "_timestamp"
}

// ------------------------------------------------------------------ 利用者・設定

/** stui は stui との連携（DM への通知）を設定しているか、grpcPort は OTLP/gRPC の待ち受け（0 は止めている）. */
final case class ClientConfigDto(devLogin: Boolean,
                                 version: String,
                                 publicUrl: String,
                                 flushSeconds: Int,
                                 stui: Boolean,
                                 grpcPort: Int)
  derives Encoder.AsObject, Decoder

final case class MeDto(id: UUID,
                       name: String,
                       email: Option[String],
                       avatarUrl: Option[String],
                       isAdmin: Boolean,
                       timezone: String,
                       appNames: Map[String, String] = Map.empty)
  derives Encoder.AsObject, Decoder

final case class UpdateMeReq(name: Option[String], timezone: Option[String]) derives Encoder.AsObject, Decoder

final case class UserBrief(id: UUID, name: String, avatarUrl: Option[String]) derives Encoder.AsObject, Decoder

final case class UserDto(id: UUID,
                         name: String,
                         email: Option[String],
                         avatarUrl: Option[String],
                         isAdmin: Boolean,
                         disabled: Boolean,
                         lastLoginAt: Option[Timestamp],
                         groups: List[String],
                         idpRevoked: Boolean = false) derives Encoder.AsObject, Decoder

final case class UpdateUserReq(isAdmin: Option[Boolean], disabled: Option[Boolean]) derives Encoder.AsObject, Decoder

/** APIキーのスコープ. ingest は観測データの送信（OTLP など）だけ. */
object KeyScope {
  val Read = "read"
  val Write = "write"
  val Admin = "admin"
  val Ingest = "ingest"
  val all: List[String] = List(Read, Write, Admin, Ingest)
  def label(s: String): String = s match {
    case Read => "参照（検索・一覧）"
    case Write => "更新（アラート・ダッシュボードの編集）"
    case Admin => "管理（管理者だけ）"
    case Ingest => "取り込み（OTLP・JSON の送信）"
    case _ => s
  }
}

final case class ApiKeyDto(id: UUID,
                           name: String,
                           prefix: String,
                           scopes: List[String],
                           createdAt: Timestamp,
                           expiresAt: Option[Timestamp],
                           lastUsedAt: Option[Timestamp],
                           streams: List[String]) derives Encoder.AsObject, Decoder

/** streams: 書けるストリームの名前の前方一致の並び（省略・空ならどのストリームにも書ける）。 */
final case class CreateKeyReq(name: String,
                              scopes: List[String],
                              expiresInDays: Option[Int],
                              streams: Option[List[String]] = None) derives Encoder.AsObject, Decoder

/** キーの変更（省略した項目は変えない. streams を空にすると範囲なし）。 */
final case class UpdateKeyReq(name: Option[String], streams: Option[List[String]]) derives Encoder.AsObject, Decoder

/** 作ったときだけ key（平文）を返す. */
final case class CreatedKeyDto(key: String, info: ApiKeyDto) derives Encoder.AsObject, Decoder

final case class AuditDto(id: Long,
                          at: Timestamp,
                          actor: Option[UserBrief],
                          via: String,
                          action: String,
                          target: Option[String],
                          detail: Json)
  derives Encoder.AsObject, Decoder
