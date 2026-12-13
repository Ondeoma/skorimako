package skorimako.api

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import sbirds.auth.Crypto
import skorimako.auth.SecretBox
import skorimako.core.*
import skorimako.shared.*

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/**
 * stui（チャット）との連携のクライアント側: 各ユーザーが stui と OAuth で連携すると、アラートをその人の stui の DM や、
 * その人が参加しているチャンネルに送れる（stui の POST /api/apps/notify。stui のボット「skorimako」からの投稿になる）。
 * stui 側の OAUTH_CLIENTS に skorimako を登録する（redirectUri は {PUBLIC_URL}/api/integrations/stui/callback、scopes は read・write）。
 * active は連携の持ち主が今も使える人か（管理者が無効にした・IdP で止めた人の連携では送らない。連携は消さないので、戻せばまた送れる）。
 */
final class StuiClient(cfg: Option[LinkService],
                       tokens: sbirds.links.IntegrationTokenStore,
                       http: Client[IO],
                       box: SecretBox,
                       publicUrl: String,
                       active: UUID => IO[Boolean] = _ => IO.pure(true)) {

  val Provider = "stui"

  def configured: Boolean = cfg.isDefined

  private def redirectUri: String = s"${publicUrl.stripSuffix("/")}/api/integrations/stui/callback"

  def connected(userId: UUID): IO[Boolean] = tokens.token(userId, Provider).map(_.isDefined)

  private def token(userId: UUID): IO[Option[String]] =
    tokens.token(
      userId,
      Provider
    ).map(_.flatMap(box.decrypt(_, sbirds.links.LinkClient.tokenContext(userId, Provider))))

  /** その人の stui の DM に送る。 */
  def notify(userId: UUID, text: String): IO[OutboxResult] =
    post(userId, Json.obj("text" -> text.asJson), "宛先の人")

  /**
   * その人の連携で、その人が参加しているチャンネルに投稿する（通知先の stui_channel）。title は見出し（url があればリンク）、text は Markdown。
   */
  def notifyChannel(userId: UUID, channel: String, title: String, text: String, url: String): IO[OutboxResult] =
    post(
      userId,
      Json.obj(
        "title" -> title.take(300).asJson,
        "text" -> text.take(2000).asJson,
        "url" -> url.asJson,
        "channel" -> channel.asJson
      ),
      "通知先を作った人"
    )

  /** who は連携の持ち主（エラーの文言に使う）。 */
  private def post(userId: UUID, body: Json, who: String): IO[OutboxResult] =
    cfg match {
      case None => IO.pure(OutboxResult.Skip("stui との連携が設定されていません（STUI_URL など）"))
      case Some(c) =>
        (active(userId), token(userId)).tupled.flatMap {
          case (false, _) => IO.pure(OutboxResult.Skip(s"${who}は使えなくなっています（無効・IdP で停止中）"))
          case (_, None) => IO.pure(OutboxResult.Skip(s"${who}が stui と連携していません"))
          case (_, Some(t)) =>
            val req = Request[IO](Method.POST, Uri.unsafeFromString(c.apiUrl + "/api/apps/notify"))
              .withEntity(body)
              .putHeaders(bearer(t), "User-Agent" -> "skorimako")
            http.run(req).use(r => IO.pure(r.status.code)).timeout(15.seconds).attempt.flatMap {
              case Right(code) if code >= 200 && code < 300 => IO.pure(OutboxResult.Sent)
              // トークンが失効している: 連携を外し、送るのをやめる（その人が連携し直す）
              case Right(401) =>
                tokens.deleteToken(userId, Provider).as(OutboxResult.Skip(s"${who}の stui との連携が切れています（連携し直してください）"))
              case Right(403) =>
                IO.pure(OutboxResult.Skip("このチャンネルには投稿できません（チャンネルを抜けたか、アーカイブされたかもしれません）"))
              case Right(404) => IO.pure(OutboxResult.Skip("チャンネルが見つかりません"))
              case Right(code) => IO.pure(OutboxResult.Retry(s"HTTP $code"))
              case Left(_) => IO.pure(OutboxResult.Retry("stui に接続できませんでした"))
            }
        }
    }

  /** 投稿先に選べるチャンネル（その人が参加している公開・非公開のもの。アーカイブしたものは除く。名前の順）。 */
  def channels(userId: UUID): IO[Either[ErrorCode, List[StuiChannelDto]]] =
    cfg match {
      case None => IO.pure(Left(ErrorCode.StuiNotConfigured))
      case Some(c) =>
        token(userId).flatMap {
          case None => IO.pure(Left(ErrorCode.StuiNotConnected))
          case Some(t) =>
            val req = Request[IO](Method.GET, Uri.unsafeFromString(c.apiUrl + "/api/channels"))
              .putHeaders(bearer(t), "User-Agent" -> "skorimako")
            http.run(req).use { r =>
              if r.status == Status.Unauthorized then
                tokens.deleteToken(userId, Provider).as(Left(ErrorCode.StuiConnectionExpired))
              else if !r.status.isSuccess then IO.pure(Left(ErrorCode.StuiChannelsUnreadable))
              else
                r.as[Json].map(j =>
                  Right(j.asArray.getOrElse(Vector.empty).toList.flatMap { x =>
                    val h = x.hcursor
                    for {
                      id <- h.get[String]("id").toOption
                      name <- h.get[String]("name").toOption
                      kind <- h.get[String]("kind").toOption if kind == "public" || kind == "private"
                      if !h.get[Boolean]("archived").getOrElse(false) && h.get[Boolean]("member").getOrElse(true)
                    } yield StuiChannelDto(id, name, kind, h.get[String]("role").toOption.contains("admin"))
                  }.sortBy(_.name.toLowerCase))
                )
            }.timeout(10.seconds).handleError(_ => Left(ErrorCode.StuiUnreachable))
        }
    }

  private def bearer(t: String): Authorization = Authorization(Credentials.Token(AuthScheme.Bearer, t))

  private def basic(c: LinkService): Authorization = Authorization(BasicCredentials(c.clientId, c.clientSecret))

  /** 連携を始める: state を保存し、stui の認可の画面の URL を返す（連携が設定されていなければ None）。 */
  def connectUrl(userId: UUID, returnTo: Option[String]): IO[Option[String]] =
    cfg.traverse { c =>
      val state = Crypto.randomToken(); val verifier = Crypto.randomToken(48)
      val back = sbirds.shared.SafePath.orElse(returnTo, "/settings")
      tokens.saveState(state, userId, Provider, verifier, back, Instant.now().plusSeconds(600)).as(
        Uri.unsafeFromString(c.url + "/oauth/authorize").withQueryParams(Map(
          "response_type" -> "code",
          "client_id" -> c.clientId,
          "redirect_uri" -> redirectUri,
          "scope" -> "read write",
          "state" -> state,
          "code_challenge" -> Crypto.pkceChallenge(verifier),
          "code_challenge_method" -> "S256"
        )).renderString
      )
    }

  /**
   * stui から戻ってきたとき: state を確かめ、code をトークンに換えて保存する。戻り先の URL を返す（state がなければ None）。
   * owner はその要求が連携を始めた本人のブラウザーからか（他人に state を踏ませて、その人の stui のトークンを自分に結び付けるのを防ぐ）。
   */
  def callback(state: Option[String], code: Option[String], owner: UUID => IO[Boolean]): IO[Option[String]] =
    (cfg, state).tupled.traverse { (c, st) =>
      tokens.takeState(st, Provider).flatMap {
        case None => IO.pure("/settings?integration=stui&result=expired")
        case Some((userId, verifier, back)) =>
          owner(userId).flatMap {
            case false => IO.pure("/settings?integration=stui&result=expired")
            case true => exchange(c, code, userId, verifier).map(r => s"$back?integration=stui&result=$r")
          }
      }
    }

  /** code をトークンに換えて保存する。結果（connected・denied・error）。 */
  private def exchange(c: LinkService, code: Option[String], userId: UUID, verifier: String): IO[String] =
    code match {
      case None => IO.pure("denied")
      case Some(code) =>
        val form = UrlForm(
          "grant_type" -> "authorization_code",
          "code" -> code,
          "redirect_uri" -> redirectUri,
          "code_verifier" -> verifier
        )
        val tr = Request[IO](Method.POST, Uri.unsafeFromString(c.apiUrl + "/oauth/token")).withEntity(form)
          .putHeaders(basic(c))
        http.expect[Json](tr).timeout(15.seconds).attempt.flatMap {
          case Right(j) =>
            j.hcursor.get[String]("access_token").toOption match {
              case Some(t) => tokens.saveToken(
                  userId,
                  Provider,
                  box.encrypt(t, sbirds.links.LinkClient.tokenContext(userId, Provider))
                ).as("connected")
              case None => IO.pure("error")
            }
          case Left(_) => IO.pure("error")
        }
    }

  /** 連携を外す（stui のトークンを取り消してから消す）。 */
  def disconnect(userId: UUID): IO[Unit] =
    cfg.traverse_ { c =>
      token(userId).flatMap(_.traverse_ { t =>
        http.run(Request[IO](Method.POST, Uri.unsafeFromString(c.apiUrl + "/oauth/revoke"))
          .withEntity(UrlForm("token" -> t)).putHeaders(basic(c)))
          .use(_ => IO.unit).timeout(10.seconds).handleError(_ => ())
      }) *> tokens.deleteToken(userId, Provider)
    }

  /** 連携の画面に出すもの（設定されていなければ None）。 */
  def link: Option[LinkService] = cfg
}
