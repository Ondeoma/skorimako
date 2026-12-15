package skorimako.api

import cats.effect.*
import doobie.*
import io.circe.Json
import org.http4s.*
import sbirds.db.AgentSql
import sbirds.http.AgentAdminRoutes
import skorimako.auth.ApiKeys
import skorimako.core.*
import skorimako.db.*

import java.util.UUID

/**
 * 管理画面の「エージェント」（エージェント専用アカウントとキー. 枠は sbirds-lib の AgentAdminRoutes）.
 * システム管理者が画面（Cookie のセッション）からだけ扱える. キーは参照のみ（api_key.scopes = {read}）で、
 * ログ・メトリクス・トレース・エラーを読める（閲覧できるグループを決めたストリームは見えない. グループを持たないため）.
 */
final class AgentRoutes(db: Transactor[IO], users: UserStore, val sessions: SessionAuth) extends RouteSupport {

  val routes: HttpRoutes[IO] = new AgentAdminRoutes(new AgentAdminRoutes.Host[AuthSession] {
    val xa = db
    val sql = AgentSql()
    val apiKeys = ApiKeys
    val codes = AgentAdminRoutes.Codes(
      ErrorCode.RequestBodyInvalid,
      ErrorCode.AgentNotFound,
      ErrorCode.AgentNameInvalid,
      ErrorCode.AgentKeyNotFound,
      ErrorCode.AgentKeyForDisabled
    )

    def admin(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
      sessionOnly(req)(s => if s.canAdmin then f(s) else err(ErrorCode.AdminOnly))

    def audit(s: AuthSession, action: String, agent: UUID, detail: Json): IO[Unit] =
      users.audit(Some(s.user.id), s.viaString, action, Some(agent.toString), detail)
  }).routes
}
