package skorimako.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import sbirds.auth.Crypto
import skorimako.auth.ApiKeys
import skorimako.core.{ErrorCode, Names}
import skorimako.db.*
import skorimako.shared.*

import java.time.Instant

import java.util.UUID

/** 自分の情報・APIキー、管理画面（ユーザー・監査ログ）。 */
final class UserRoutes(users: UserStore, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "me" => getMe(req)
    case req @ PATCH -> Root / "api" / "me" => patchMe(req)
    case req @ GET -> Root / "api" / "me" / "keys" => getMeKeys(req)
    case req @ POST -> Root / "api" / "me" / "keys" => postMeKeys(req)
    case req @ PATCH -> Root / "api" / "me" / "keys" / UuidVar(id) => patchMeKey(req, id)
    case req @ DELETE -> Root / "api" / "me" / "keys" / UuidVar(id) => deleteMeKey(req, id)
    case req @ GET -> Root / "api" / "admin" / "users" => getAdminUsers(req)
    case req @ PATCH -> Root / "api" / "admin" / "users" / UuidVar(id) => patchAdminUser(req, id)
    case req @ GET -> Root / "api" / "admin" / "audit" => getAdminAudit(req)
  }

  private def getMe(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => sessions.appNames(req).flatMap(n => Ok(me(s).copy(appNames = n))))

  private def patchMe(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      body[UpdateMeReq](req) { r =>
        val tz = r.timezone.map(_.trim).filter(_.nonEmpty)
        if tz.exists(z => scala.util.Try(java.time.ZoneId.of(z)).isFailure) then
          err(ErrorCode.TimezoneInvalid)
        else
          users.updateMe(s.user.id, r.name, tz) *>
            users.find(s.user.id).flatMap(u => Ok(me(s.copy(user = u.getOrElse(s.user)))))
      }
    )

  private def getMeKeys(req: Request[IO]): IO[Response[IO]] =
    sessionOnly(req)(s => users.keys(s.user.id).flatMap(Ok(_)))

  /**
   * API キーを作る. ふつうは画面（Cookie のセッション）からだけ作れる.
   * 例外として、管理者の admin スコープのキーからは、取り込みだけ（ingest）のキーを作れる（構築の道具が各サービスの送り先を登録するため）.
   */
  private def postMeKeys(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      body[CreateKeyReq](req) { r =>
        val scopes = r.scopes.map(_.trim.toLowerCase).distinct.filter(KeyScope.all.contains)
        if !s.isSession && !(s.canAdmin && scopes == List(KeyScope.Ingest)) then err(ErrorCode.ApiKeyIngestOnlyByToken)
        else if r.name.trim.isEmpty then err(ErrorCode.NameRequired)
        else if scopes.isEmpty then err(ErrorCode.ApiKeyScopeRequired)
        else if scopes.contains(KeyScope.Admin) && !s.isAdmin then err(ErrorCode.ApiKeyAdminScopeAdminOnly)
        else
          streamsOf(r.streams.getOrElse(Nil)) { streams =>
            val (key, prefix) = ApiKeys.generate()
            val exp = r.expiresInDays.filter(_ > 0).map(d => Instant.now().plusSeconds(d.toLong * 86400))
            users.createKey(
              s.user.id,
              r.name.trim.take(100),
              prefix,
              Crypto.sha256(key),
              scopes,
              exp,
              streams
            ).flatMap {
              k =>
                audit(
                  users,
                  s,
                  "key.create",
                  Some(k.id.toString),
                  Json.obj("scopes" -> scopes.asJson, "streams" -> streams.asJson)
                ) *> Created(CreatedKeyDto(key, k))
            }
          }
      }
    )

  /** キーの名前・書けるストリームを変える（画面から. 自分のキーだけ）。監査には前後の範囲を残す。 */
  private def patchMeKey(req: Request[IO], id: UUID): IO[Response[IO]] =
    sessionOnly(req)(s =>
      body[UpdateKeyReq](req) { r =>
        val name = r.name.map(_.trim.take(100))
        val streams = r.streams match {
          case Some(raw) => Names.streamPrefixes(raw).map(Some(_))
          case None => Right(None)
        }
        (name, streams) match {
          case (Some(""), _) => err(ErrorCode.NameRequired)
          case (_, Left(e)) => err(ErrorCode.ApiKeyStreamsInvalid, e)
          case (_, Right(ps)) =>
            users.keys(s.user.id).map(_.find(_.id == id)).flatMap {
              case None => err(ErrorCode.ApiKeyNotFound)
              case Some(before) =>
                users.updateKey(s.user.id, id, name, ps).flatMap {
                  case None => err(ErrorCode.ApiKeyNotFound)
                  case Some(k) =>
                    val detail = Json.obj(
                      "name" -> name.asJson,
                      "streams" -> ps.asJson,
                      "streamsBefore" -> ps.map(_ => before.streams).asJson
                    ).dropNullValues
                    audit(users, s, "key.update", Some(id.toString), detail) *> Ok(k)
                }
            }
        }
      }
    )

  /** 書けるストリームの範囲を確かめて揃える。 */
  private def streamsOf(raw: List[String])(f: List[String] => IO[Response[IO]]): IO[Response[IO]] =
    Names.streamPrefixes(raw).fold(e => err(ErrorCode.ApiKeyStreamsInvalid, e), f)

  private def deleteMeKey(req: Request[IO], id: UUID): IO[Response[IO]] =
    sessionOnly(req)(s =>
      users.revokeKey(s.user.id, id).flatMap {
        case true => audit(users, s, "key.revoke", Some(id.toString)) *> NoContent()
        case false => err(ErrorCode.ApiKeyNotFound)
      }
    )

  private def getAdminUsers(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => users.list(param(req, "q")).flatMap(Ok(_)))

  private def patchAdminUser(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(s =>
      body[UpdateUserReq](req) { r =>
        if id == s.user.id then err(ErrorCode.CannotChangeOwnRole)
        else
          users.update(id, r.isAdmin, r.disabled).flatMap {
            case true => audit(users, s, "user.update", Some(id.toString), r.asJson) *> NoContent()
            case false => err(ErrorCode.UserNotFound)
          }
      }
    )

  private def getAdminAudit(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => users.auditLog(intParam(req, "limit", 200, 1000)).flatMap(Ok(_)))

  private def me(s: skorimako.core.AuthSession): MeDto =
    MeDto(s.user.id, s.user.name, s.user.email, s.user.avatarUrl, s.isAdmin, s.user.timezone)

}
