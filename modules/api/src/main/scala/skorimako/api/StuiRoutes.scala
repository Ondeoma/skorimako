package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.links.{LinkClient, LinkRoutes, LinkSite}
import skorimako.core.*
import skorimako.db.*
import skorimako.shared.*

import java.util.UUID

/**
 * stui との連携の画面の API（連携の開始・戻り・解除と、投稿先に選べるチャンネル）。
 * 開始・戻り・解除は sbirds.links の LinkRoutes（画面のセッションだけ）、送るのは StuiLink。
 */
final class StuiRoutes(stui: StuiLink, publicUrl: String, val sessions: SessionAuth, users: UserStore)
  extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "integrations" => getIntegrations(req)
    case req @ GET -> Root / "api" / "integrations" / "stui" / "channels" => getIntegrationsStuiChannels(req)
  } <+> new LinkRoutes(site, _ == stui.Provider).routes

  /** 連携の入口のうち skorimako で決めること（画面のセッションだけ・連携した・やめたことを監査ログに残す）。 */
  private object site extends LinkSite {

    // 連携を始めた利用者の IdP の sub（相手に login_hint で渡し、トークンの持ち主と照らす）
    def subOf(uid: UUID): IO[Option[String]] = stui.link.fold(IO.pure(Option.empty[String]))(_.store.subOf(uid))
    def publicUrl: String = StuiRoutes.this.publicUrl
    def link(p: String): Option[LinkClient] = stui.link
    def withUser(req: Request[IO])(f: UUID => IO[Response[IO]]): IO[Response[IO]] = sessionOnly(req)(s => f(s.user.id))
    def notConfigured(p: String): IO[Response[IO]] = err(ErrorCode.StuiNotConfigured)
    override def expiredResult: String = "expired"
    override def onConnected(uid: UUID, p: String): IO[Unit] =
      users.audit(Some(uid), "web", "integration.connect", Some(p), Json.obj())
    override def onDisconnected(uid: UUID, p: String): IO[Unit] =
      users.audit(Some(uid), "web", "integration.disconnect", Some(p), Json.obj())
  }

  private def getIntegrations(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      stui.cfg match {
        case None => Ok(List.empty[IntegrationDto])
        case Some(c) =>
          // 名前は sruru に登録した表示名（なければサービスの名前）
          (stui.connected(s.user.id), sessions.appNames(req)).flatMapN((on, names) =>
            Ok(List(IntegrationDto(stui.Provider, names.getOrElse(stui.Provider, stui.Provider), c.url, on)))
          )
      }
    )

  /** 本人が投稿先に選べる stui のチャンネル（通知先の stui_channel を作るとき）。 */
  private def getIntegrationsStuiChannels(req: Request[IO]): IO[Response[IO]] =
    sessionOnly(req)(s => stui.channels(s.user.id).flatMap(_.fold(err(_), Ok(_))))
}
