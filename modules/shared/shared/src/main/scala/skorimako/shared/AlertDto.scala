package skorimako.shared

import io.circe.*

import java.util.UUID

// API の型: アラート・ミュート・通知先。

// ------------------------------------------------------------------ アラート

object AlertMode {

  /** 集計した値と閾値を比べる. */
  val Threshold = "threshold"

  /** SQL の結果の value（または最初の数値の列）と閾値を比べる. */
  val Sql = "sql"

  /** 以前は来ていたデータ（groupBy の値ごと）が来なくなったら発生する. */
  val Absence = "absence"
}

object AlertState {
  val Ok = "ok"
  val Firing = "firing"
  val Error = "error"
  def label(s: String): String = s match {
    case Ok => "正常"
    case Firing => "発生中"
    case Error => "評価できない"
    case _ => s
  }
}

object AlertOp {
  val all: List[String] = List(">", ">=", "<", "<=", "==", "!=")
}

object AlertAgg {
  val all: List[String] = List("count", "avg", "sum", "min", "max", "p50", "p90", "p95", "p99")
}

final case class AlertRuleReq(name: String,
                              description: String,
                              enabled: Boolean,
                              streamType: String,
                              stream: String,
                              mode: String,
                              where: Option[String],
                              agg: String,
                              field: Option[String],
                              groupBy: Option[String],
                              sql: Option[String],
                              op: String,
                              threshold: Double,
                              periodMinutes: Int,
                              everyMinutes: Int,
                              silenceMinutes: Int,
                              destinationIds: List[UUID],
                              lookbackMinutes: Option[Int] = None)
  derives Encoder.AsObject, Decoder

/** 確認済み（対応中）の印. */
final case class AckDto(by: Option[UserBrief], at: Timestamp, note: String) derives Encoder.AsObject, Decoder

final case class AckReq(note: String) derives Encoder.AsObject, Decoder

final case class AlertRuleDto(id: UUID,
                              name: String,
                              description: String,
                              enabled: Boolean,
                              streamType: String,
                              stream: String,
                              mode: String,
                              where: Option[String],
                              agg: String,
                              field: Option[String],
                              groupBy: Option[String],
                              sql: Option[String],
                              op: String,
                              threshold: Double,
                              periodMinutes: Int,
                              everyMinutes: Int,
                              silenceMinutes: Int,
                              destinationIds: List[UUID],
                              state: String,
                              lastValue: Option[Double],
                              lastEvalAt: Option[Timestamp],
                              lastFiredAt: Option[Timestamp],
                              lastError: Option[String],
                              createdBy: Option[UserBrief],
                              createdAt: Timestamp,
                              lookbackMinutes: Int,
                              ack: Option[AckDto],
                              silencedUntil: Option[Timestamp]) derives Encoder.AsObject, Decoder {
  def toReq: AlertRuleReq = AlertRuleReq(
    name,
    description,
    enabled,
    streamType,
    stream,
    mode,
    where,
    agg,
    field,
    groupBy,
    sql,
    op,
    threshold,
    periodMinutes,
    everyMinutes,
    silenceMinutes,
    destinationIds,
    Some(lookbackMinutes)
  )
}

/** ミュート（メンテナンスの時間帯）. ruleId がなければすべてのルール. */
final case class SilenceDto(id: UUID,
                            ruleId: Option[UUID],
                            ruleName: Option[String],
                            reason: String,
                            startsAt: Timestamp,
                            endsAt: Timestamp,
                            createdBy: Option[UserBrief]) derives Encoder.AsObject, Decoder

/** minutes を指定すると今から minutes 分（startsAt・endsAt より優先）. */
final case class SilenceReq(ruleId: Option[UUID],
                            reason: String,
                            startsAt: Option[Timestamp],
                            endsAt: Option[Timestamp],
                            minutes: Option[Int])
  derives Encoder.AsObject, Decoder

/** 条件に当てはまった値（groupBy の値ごと）. */
final case class AlertHitDto(group: Option[String], value: Double) derives Encoder.AsObject, Decoder

final case class AlertEventDto(id: UUID,
                               ruleId: UUID,
                               ruleName: String,
                               state: String,
                               value: Option[Double],
                               hits: List[AlertHitDto],
                               message: String,
                               at: Timestamp,
                               silenced: Boolean) derives Encoder.AsObject, Decoder

/** 試しに評価した結果（通知は送らない）. */
final case class AlertTestDto(firing: Boolean,
                              hits: List[AlertHitDto],
                              values: List[AlertHitDto],
                              sql: String,
                              error: Option[String])
  derives Encoder.AsObject, Decoder

/** 通知先の種類. stui は stui の受信 Webhook（Slack と同じ形の JSON）. */
object DestinationKind {
  val Stui = "stui"
  val Slack = "slack"
  val Webhook = "webhook"

  /** stui の DM（宛先の人が stui と連携している必要がある）. */
  val StuiDm = "stui_dm"

  /** stui のチャンネル（通知先を作った人の stui の連携で、その人が参加しているチャンネルに投稿する. url はチャンネルの ID）. */
  val StuiChannel = "stui_channel"

  /** メール（url は宛先のアドレス. 複数はカンマ区切り）. */
  val Email = "email"
  val all: List[String] = List(StuiChannel, Stui, StuiDm, Email, Slack, Webhook)

  /** メールの宛先の数の上限. */
  val MaxEmails = 10

  /** メールアドレスの形（ざっくり. 空白・カンマ・山括弧を含まない）. */
  private val emailRe = "^[^\\s\\p{Cntrl}@,<>\"]+@[^\\s\\p{Cntrl}@,<>\"]+\\.[^\\s\\p{Cntrl}@,<>\"]+$".r

  /** メールの宛先を読む（カンマ・空白・改行で区切る. 重なりは除く）. 正しくないアドレスがあれば Left. */
  def emails(s: String): Either[String, List[String]] = {
    val xs = s.split("[,;\\s]+").map(_.trim).filter(_.nonEmpty).distinct.toList
    xs.find(x => !emailRe.matches(x) || x.length > 254) match {
      case Some(bad) => Left(s"メールアドレスが正しくありません: $bad")
      case None if xs.isEmpty => Left("メールアドレスを入力してください")
      case None if xs.size > MaxEmails => Left(s"メールの宛先は $MaxEmails 件までです")
      case None => Right(xs)
    }
  }

  /** URL そのものが鍵の種類（受信 Webhook）. URL は暗号化して持ち、一覧・詳細では伏せて返す（sbirds.auth.SecretBox.maskUrl）. */
  def secretUrl(k: String): Boolean = k == Stui || k == Slack

  /** 種類の名前. stui は stui の表示名（画面では AppNames.nameOf("stui")）. */
  def label(k: String, stui: String = "stui"): String = k match {
    case Stui => s"$stui（受信 Webhook）"
    case StuiDm => s"$stui の DM"
    case StuiChannel => s"$stui のチャンネル"
    case Email => "メール"
    case Slack => "Slack・Mattermost 互換の Webhook"
    case Webhook => "Webhook（JSON・署名付き）"
    case _ => k
  }
}

final case class DestinationDto(id: UUID,
                                name: String,
                                kind: String,
                                url: String,
                                hasSecret: Boolean,
                                createdAt: Timestamp,
                                targetUser: Option[UserBrief]) derives Encoder.AsObject, Decoder

/** secret は webhook の署名の鍵（省略時は署名しない. 変更時に None なら変えない）. */
/** stui_dm は targetUserId の人の DM へ（url は使わない. 管理者でなければ自分だけ）. */
/** stui_channel は url がチャンネルの ID（作った人の連携で投稿する）. email は url が宛先のアドレス. */
final case class DestinationReq(name: String,
                                kind: String,
                                url: String,
                                secret: Option[String],
                                targetUserId: Option[UUID] = None)
  derives Encoder.AsObject, Decoder

/** 通知先に選べる stui のチャンネル（admin はチャンネルの管理者か）. */
final case class StuiChannelDto(id: String, name: String, kind: String, admin: Boolean) derives Encoder.AsObject,
    Decoder

/** 外部のサービスとの連携（stui）. */
final case class IntegrationDto(provider: String, name: String, url: String, connected: Boolean)
  derives Encoder.AsObject, Decoder

final case class DeliveryDto(id: UUID,
                             destination: String,
                             ruleName: String,
                             state: String,
                             status: String,
                             attempts: Int,
                             lastError: Option[String],
                             createdAt: Timestamp,
                             sentAt: Option[Timestamp]) derives Encoder.AsObject, Decoder
