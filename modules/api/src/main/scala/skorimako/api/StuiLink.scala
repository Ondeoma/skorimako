package skorimako.api

import sbirds.db.*
import sbirds.links.{IntegrationTokenStore, LinkClient, LinkConfig, LinkFailure, StuiClient, StuiMessage}
import cats.effect.*
import org.http4s.client.Client
import skorimako.auth.SecretBox
import skorimako.core.*
import skorimako.shared.*

import java.util.UUID
import scala.concurrent.duration.*

/**
 * stui（チャット）との連携のクライアント側: 各ユーザーが stui と OAuth で連携すると、アラートをその人の stui の DM や、
 * その人が参加しているチャンネルに送れる（stui の POST /api/apps/notify。stui のボット「skorimako」からの投稿になる）。
 * stui 側の OAUTH_CLIENTS に skorimako を登録する（redirectUri は {PUBLIC_URL}/api/integrations/stui/callback、scopes は read・write）。
 * 呼び出しは sbirds.links の LinkClient・StuiClient。
 * active は連携の持ち主が今も使える人か（管理者が無効にした・IdP で止めた人の連携では送らない。連携は消さないので、戻せばまた送れる）。
 */
final class StuiLink(val cfg: Option[LinkConfig],
                     tokens: IntegrationTokenStore,
                     http: Client[IO],
                     box: SecretBox,
                     active: UUID => IO[Boolean] = _ => IO.pure(true)) {

  val Provider = "stui"

  val link: Option[LinkClient] = cfg.map(new LinkClient(_, http, tokens, box))

  private val client: Option[StuiClient] = link.map(new StuiClient(_))

  def connected(userId: UUID): IO[Boolean] = tokens.token(userId, Provider).map(_.isDefined)

  /** その人の stui の DM に送る。 */
  def notify(userId: UUID, text: String): IO[OutboxResult] = post(userId, StuiMessage("", text, ""), None, "宛先の人")

  /**
   * その人の連携で、その人が参加しているチャンネルに投稿する（通知先の stui_channel）。title は見出し（url があればリンク）、text は Markdown。
   */
  def notifyChannel(userId: UUID, channel: String, title: String, text: String, url: String): IO[OutboxResult] =
    post(userId, StuiMessage(title, text, url), Some(channel), "通知先を作った人")

  /** who は連携の持ち主（エラーの文言に使う）。 */
  private def post(userId: UUID, m: StuiMessage, channel: Option[String], who: String): IO[OutboxResult] =
    client match {
      case None => IO.pure(OutboxResult.Skip("stui との連携が設定されていません（STUI_URL など）"))
      case Some(c) =>
        active(userId).flatMap {
          case false => IO.pure(OutboxResult.Skip(s"${who}は使えなくなっています（無効・IdP で停止中）"))
          case true =>
            c.send(userId, m, channel).map {
              case Right(_) => OutboxResult.Sent
              case Left(LinkFailure.NotConnected) => OutboxResult.Skip(s"${who}が stui と連携していません")
              // トークンが失効している: 連携を外し（LinkClient）、送るのをやめる（その人が連携し直す）
              case Left(LinkFailure.Expired) => OutboxResult.Skip(s"${who}の stui との連携が切れています（連携し直してください）")
              case Left(LinkFailure.Unreachable(_)) => OutboxResult.Retry("stui に接続できませんでした")
              case Left(f) => StuiClient.outcome(f)._1
            }
        }
    }

  /** 投稿先に選べるチャンネル（その人が参加している公開・非公開のもの。アーカイブしたものは除く。名前の順）。 */
  def channels(userId: UUID): IO[Either[ErrorCode, List[StuiChannelDto]]] =
    client match {
      case None => IO.pure(Left(ErrorCode.StuiNotConfigured))
      case Some(c) =>
        c.channels(userId, 10.seconds).map {
          case Right(cs) => Right(cs.map(x => StuiChannelDto(x.id, x.name, x.kind, x.admin)))
          case Left(LinkFailure.NotConnected) => Left(ErrorCode.StuiNotConnected)
          case Left(LinkFailure.Expired) => Left(ErrorCode.StuiConnectionExpired)
          case Left(LinkFailure.Rejected(_)) => Left(ErrorCode.StuiChannelsUnreadable)
          case Left(LinkFailure.Unreachable(_)) => Left(ErrorCode.StuiUnreachable)
        }
    }
}
