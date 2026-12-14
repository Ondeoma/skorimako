package skorimako.api

import cats.effect.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import sbirds.auth.Crypto
import sbirds.oauth.{OAuthCode, OAuthKeyStore, OAuthProvider}
import sbirds.oauth.OAuthProvider.escape
import skorimako.auth.ApiKeys
import skorimako.core.AuthSession
import skorimako.db.*

import java.util.UUID

/**
 * 兄弟のサービス（stui など）への認可（OAuth 2.0 の認可コード + PKCE。流れは sbirds.oauth.OAuthProvider）。
 * 発行するトークンは、そのユーザーの API キー（「<クライアント名> 連携」。スコープはクライアントに許したもののうち求められたもの。
 * API キーの画面から失効できる）。連携サービスはこのトークンでリンクの要約を読む（POST /api/links/lookup）。
 */
final class OAuthRoutes(oauth: OAuthKeyStore, users: UserStore, sessions: SessionAuth, cfg: ApiConfig) {

  private val host = new OAuthProvider.Host[AuthSession] {
    val settings = OAuthProvider.Settings("skorimako", cfg.cookieSecure)
    val codes = oauth

    def client(id: String): IO[Option[OAuthClient]] = IO.pure(cfg.oauthClients.find(_.id == id))

    // API キーでは許可できない（同意の画面を経ずにスコープを広げられるため）
    def browserSession(req: Request[IO]): IO[Option[AuthSession]] = sessions.fromRequest(req).map(_.filter(_.isSession))

    def userId(s: AuthSession): UUID = s.user.id

    // 許可の画面に出す名前と、連携元の login_hint と照らす IdP の sub
    def account(uid: UUID): IO[Option[OAuthProvider.Account]] = oauth.account(uid)

    def tokenOwner(req: Request[IO], c: OAuthClient, token: String): IO[Option[UUID]] =
      oauth.keyOwner(Crypto.sha256(token), c.id)

    def consent(req: Request[IO], c: OAuthClient, s: AuthSession, scopes: List[String]): IO[OAuthProvider.Consent] = {
      val name = escape(c.name)
      val items =
        if scopes.contains("write") then "<li>アラート・ダッシュボードを、あなたとして変えることがあります</li>"
        else "<li>読み取りだけです（トレース・アラート・ダッシュボードの名前と概要を読みます）</li>"
      IO.pure(OAuthProvider.Consent(
        s"$name との連携",
        s"""<h1>$name との連携</h1>
           |<p><b>$name</b> が、あなた（${escape(s.user.name)}）の権限で skorimako を使います。</p>
           |<ul class="muted">$items<li>あなたが見られるストリームだけが対象です</li>
           |<li>個人設定の「APIキー」から、いつでも連携をやめられます</li></ul>""".stripMargin
      ))
    }

    override def authorized(req: Request[IO], s: AuthSession, c: OAuthClient, scopes: List[String]): IO[Unit] =
      users.audit(Some(s.user.id), "web", "oauth.authorize", Some(c.id), Json.obj())

    def issue(req: Request[IO], c: OAuthClient, oc: OAuthCode): IO[OAuthProvider.Token] = {
      val (key, prefix) = ApiKeys.generate()
      oauth.replaceKey(
        oc.userId,
        c.id,
        s"${c.name} 連携",
        prefix,
        Crypto.sha256(key),
        oc.scope.split(' ').toList.filter(_.nonEmpty)
      ) *>
        users.audit(Some(oc.userId), "oauth", "api_key.create", Some(c.id), Json.obj("client" -> c.id.asJson))
          .as(OAuthProvider.Token(key, oc.scope))
    }

    def revoke(req: Request[IO], c: OAuthClient, token: String): IO[Unit] =
      oauth.revokeKey(Crypto.sha256(token), c.id)
  }

  val routes: HttpRoutes[IO] = new OAuthProvider(host).routes
}
