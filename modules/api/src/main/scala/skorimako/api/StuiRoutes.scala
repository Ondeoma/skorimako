package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.Location
import skorimako.core.*
import skorimako.db.*
import skorimako.shared.*

/** stui との連携の画面の API（連携の開始・戻り・解除と、投稿先に選べるチャンネル）。処理は StuiClient。 */
final class StuiRoutes(stui: StuiClient, val sessions: SessionAuth, users: UserStore) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "integrations" => getIntegrations(req)
    case req @ GET -> Root / "api" / "integrations" / "stui" / "connect" => getIntegrationsStuiConnect(req)
    case req @ GET -> Root / "api" / "integrations" / "stui" / "channels" => getIntegrationsStuiChannels(req)
    case req @ GET -> Root / "api" / "integrations" / "stui" / "callback" => getIntegrationsStuiCallback(req)
    case req @ DELETE -> Root / "api" / "integrations" / "stui" / "connection" => deleteIntegrationsStuiConnection(req)
  }

  private def getIntegrations(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      stui.link match {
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

  private def getIntegrationsStuiConnect(req: Request[IO]): IO[Response[IO]] =
    sessionOnly(req)(s =>
      stui.connectUrl(s.user.id, param(req, "returnTo")).flatMap(_.fold(err(ErrorCode.StuiNotConfigured))(found))
    )

  private def getIntegrationsStuiCallback(req: Request[IO]): IO[Response[IO]] =
    stui.callback(
      param(req, "state"),
      param(req, "code"),
      userId => sessions.fromRequest(req).map(_.exists(s => s.isSession && s.user.id == userId))
    ).flatMap {
      case None => err(ErrorCode.StuiStateMissing)
      case Some(to) =>
        IO.whenA(to.endsWith("result=connected"))(
          sessions.fromRequest(req).flatMap(_.traverse_(s =>
            users.audit(Some(s.user.id), "web", "integration.connect", Some(stui.Provider), Json.obj())
          ))
        ) *> found(to)
    }

  private def deleteIntegrationsStuiConnection(req: Request[IO]): IO[Response[IO]] =
    sessionOnly(req)(s =>
      stui.disconnect(s.user.id) *> IO.whenA(stui.link.isDefined)(
        users.audit(Some(s.user.id), "web", "integration.disconnect", Some(stui.Provider), Json.obj())
      ) *> NoContent()
    )

  private def found(to: String): IO[Response[IO]] =
    IO.pure(Response[IO](Status.Found).putHeaders(Location(Uri.unsafeFromString(to))))
}
