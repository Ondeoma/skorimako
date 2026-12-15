package skorimako.api

import cats.effect.*
import org.http4s.*
import org.http4s.headers.Authorization
import sbirds.auth.Crypto
import sbirds.shared.AgentAccounts
import sbirds.http.{SessionAuthBase, SessionCookie}
import skorimako.auth.ApiKeys
import skorimako.core.*
import skorimako.db.*

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64

/** 認証: Cookie のセッション、または `Authorization: Bearer <APIキー>`（取り込みは Basic のパスワードにキーを入れてもよい）。 */
final class SessionAuth(users: UserStore, cfg: ApiConfig)
  extends SessionAuthBase[AuthSession](
    new SessionCookie(cfg.cookieName, cfg.cookieSecure, cfg.sessionTtl),
    ApiKeys.looksLike
  ) {

  /** 管理者か（エージェント専用アカウントは、印やグループがあっても管理者にしない）. */
  private def isAdmin(u: User, gs: List[Group]) =
    !AgentAccounts.isAgent(u.sub) && (u.isAdmin || gs.exists(g => cfg.adminGroups.contains(g.name)))

  /** MCP 経由の印は、サーバーの中で付けた属性だけを信用する（外から付けられるヘッダーは見ない）. */
  protected def findKey(hash: Array[Byte], req: Request[IO], now: Instant): IO[Option[AuthSession]] =
    keyHolder(hash, now, req.pathInfo.renderString.startsWith("/mcp") || req.attributes.contains(SessionAuth.McpCall))

  /** APIキー（gRPC のメタデータなど、HTTP の要求でないところから）。 */
  def fromKey(token: String, mcp: Boolean = false): IO[Option[AuthSession]] =
    if !ApiKeys.looksLike(token) then IO.pure(None) else keyHolder(Crypto.sha256(token), Instant.now(), mcp)

  private def keyHolder(hash: Array[Byte], now: Instant, mcp: Boolean): IO[Option[AuthSession]] =
    users.findKey(hash, now).map(_.map { (u, gs, kid, scopes, streams) =>
      AuthSession(u, gs, isAdmin(u, gs), AuthVia.ApiKey(kid, scopes.flatMap(Scope.parse).toSet, mcp, streams))
    })

  protected def findSession(hash: Array[Byte], now: Instant): IO[Option[AuthSession]] =
    users.findSession(hash, now).map(_.map((u, gs) => AuthSession(u, gs, isAdmin(u, gs))))

  protected def sessionClaims(hash: Array[Byte]): IO[Option[String]] = users.sessionClaims(hash)

  protected def deleteSession(hash: Array[Byte]): IO[Unit] = users.deleteSession(hash)

  /** 別のユーザーとしての権限（stui の DM の宛先など）。 */
  def sessionFor(userId: java.util.UUID): IO[Option[AuthSession]] =
    users.withGroups(userId).map(_.map((u, gs) => AuthSession(u, gs, isAdmin(u, gs))))

  /** Bearer のキー、または Basic のパスワード（ユーザー名は何でもよい）のキー。 */
  override protected def keyOf(req: Request[IO]): Option[String] =
    req.headers.get[Authorization].collect {
      case Authorization(Credentials.Token(AuthScheme.Bearer, t)) => t
      case Authorization(Credentials.Token(AuthScheme.Basic, t)) =>
        scala.util.Try(new String(
          Base64.getDecoder.decode(t),
          StandardCharsets.UTF_8
        )).toOption.map(_.split(":", 2)).collect { case Array(_, p) => p }.getOrElse("")
    }.filter(ApiKeys.looksLike)

  /** claims: OIDC でログインしたときの LoginResult.sessionClaims（ID トークンそのものは持たない）. */
  def issue(user: User, claims: Option[String] = None): IO[ResponseCookie] =
    cookie.issue((hash, expires) => users.createSession(hash, user.id, expires, claims))
}

object SessionAuth {

  /** MCP のツールが REST API を内部から呼んだ印（監査の経路を mcp にする）。要求の属性なので、外からは付けられない。 */
  val McpCall: org.typelevel.vault.Key[Unit] = org.typelevel.vault.Key.newKey[SyncIO, Unit].unsafeRunSync()
}
