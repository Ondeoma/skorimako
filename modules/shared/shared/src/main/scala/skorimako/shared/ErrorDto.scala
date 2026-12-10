package skorimako.shared

import io.circe.*

import java.util.UUID

// API の型: エラーの集約。

// ------------------------------------------------------------------ エラーの集約

/** エラーを見つけたところ. */
object ErrorSource {
  val Log = "log"
  val Span = "span"
  val Rum = "rum"
  def label(s: String): String = s match {
    case Log => "ログ"
    case Span => "トレース"
    case Rum => "フロントエンド"
    case x => x
  }
}

/** エラーの種類の状態. */
object ErrorStatus {
  val Open = "open"
  val Resolved = "resolved"
  val Ignored = "ignored"
  val all: List[String] = List(Open, Resolved, Ignored)
  def label(s: String): String = s match {
    case Open => "未対応"
    case Resolved => "対応済み"
    case Ignored => "無視"
    case x => x
  }
}

/**
 * エラーの種類（一覧の 1 行）. count はこれまでの全体、rangeCount と spark は指定した期間の回数（spark は区切りごとの回数）.
 * version は最後に見た版（service.version）. regressedAt は最後に再発した時刻.
 */
final case class ErrorGroupDto(id: UUID,
                               service: String,
                               environment: String,
                               source: String,
                               streamType: String,
                               stream: String,
                               errorCode: Option[String],
                               exceptionType: String,
                               title: String,
                               culprit: String,
                               status: String,
                               firstSeen: Timestamp,
                               lastSeen: Timestamp,
                               count: Long,
                               rangeCount: Long,
                               spark: List[Long],
                               firstVersion: String,
                               lastVersion: String,
                               regressedAt: Option[Timestamp],
                               regressionCount: Int)
  derives Encoder.AsObject, Decoder

/** 版ごとの回数. commit は版に含まれるコミット、commitUrl はリポジトリのコミットの画面（設定があるとき）. */
final case class ErrorVersionDto(version: String,
                                 count: Long,
                                 firstSeen: Timestamp,
                                 lastSeen: Timestamp,
                                 commit: Option[String],
                                 commitUrl: Option[String])
  derives Encoder.AsObject, Decoder

/** 発生の例（新しい順に一定の数だけ残す）. */
final case class ErrorSampleDto(at: Timestamp,
                                source: String,
                                version: String,
                                message: String,
                                traceId: Option[String],
                                spanId: Option[String])
  derives Encoder.AsObject, Decoder

/**
 * エラーの種類の詳細. message・stacktrace は代表（最後に見たもの）. frames は鍵に使った正規化したフレーム.
 * codeUrl はエラーコードの定義（ErrorCode.scala の該当行、行が分からなければリポジトリの検索）へのリンク.
 * hourly は期間の区切りごとの回数（t はマイクロ秒）. logsUrl はログの画面で同じエラーを探すリンク（ログから見つけたものだけ）.
 */
final case class ErrorDetailDto(group: ErrorGroupDto,
                                message: String,
                                stacktrace: String,
                                frames: List[String],
                                codeUrl: Option[String],
                                hourly: List[BucketDto],
                                bucketSeconds: Int,
                                versions: List[ErrorVersionDto],
                                samples: List[ErrorSampleDto],
                                statusBy: Option[UserBrief],
                                statusAt: Option[Timestamp],
                                resolvedVersions: List[String],
                                logsUrl: Option[String])
  derives Encoder.AsObject, Decoder

final case class ErrorStatusReq(status: String) derives Encoder.AsObject, Decoder

/** 絞り込みの候補. */
final case class ErrorFacetsDto(services: List[String], environments: List[String]) derives Encoder.AsObject, Decoder

/**
 * エラーの通知の設定（全体で 1 つ）. destinationIds はアラートの通知先、services は対象のサービス（空ならすべて）.
 * 再発・急増は、同じ種類について intervalMinutes に 1 回まで.
 */
final case class ErrorNotifyDto(destinationIds: List[UUID],
                                notifyNew: Boolean,
                                notifyRegression: Boolean,
                                notifySpike: Boolean,
                                intervalMinutes: Int,
                                services: List[String])
  derives Encoder.AsObject, Decoder

/** エラーの通知の送信の記録. event は new・regression・spike. */
final case class ErrorDeliveryDto(id: UUID,
                                  destination: String,
                                  groupId: UUID,
                                  event: String,
                                  title: String,
                                  status: String,
                                  attempts: Int,
                                  lastError: Option[String],
                                  createdAt: Timestamp,
                                  sentAt: Option[Timestamp])
  derives Encoder.AsObject, Decoder
