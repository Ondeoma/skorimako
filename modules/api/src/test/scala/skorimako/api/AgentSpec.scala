package skorimako.api

import cats.effect.IO
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.{Authorization, Cookie}
import org.http4s.implicits.*
import sbirds.auth.Crypto
import sbirds.shared.*
import skorimako.db.*

import java.time.Instant
import java.util.UUID

/** エージェント専用アカウント（管理画面の「エージェント」と、そのキーでの MCP）. TEST_DATABASE_URL がなければ飛ばす. */
class AgentSpec extends sbirds.testkit.DbSuite("skorimako") {

  private val cfg = ApiConfig(Set("ops-admin"), cookieSecure = false, "http://localhost")

  private def rpc(method: String): Json =
    Json.obj("jsonrpc" -> "2.0".asJson, "id" -> 1.asJson, "method" -> method.asJson, "params" -> Json.obj())

  test("管理者だけが作り、参照のみのキーで MCP の読むツールだけを使える. 経路は agent-mcp. 止める・失効でキーは使えない") {
    assume(dbCfg.isDefined, "TEST_DATABASE_URL がない")
    IO(xaFixture()).flatMap { xa =>
      val users = new UserStore(xa)
      val sess = new SessionAuth(users, cfg)
      val app =
        (new AgentRoutes(xa, users, sess).routes <+>
          new McpRoutes(HttpRoutes.empty[IO], sess, "http://localhost").routes)
          .orNotFound
      def cookieOf(uid: UUID): IO[String] = {
        val v = UUID.randomUUID().toString
        users.createSession(Crypto.sha256(v), uid, Instant.now().plusSeconds(3600)).as(v)
      }
      def as(c: String, m: Method, path: String, body: Option[Json] = None) = {
        val r = Request[IO](m, Uri.unsafeFromString(path)).putHeaders(Cookie(RequestCookie(cfg.cookieName, c)))
        app.run(body.fold(r)(r.withEntity(_)))
      }
      def mcp(key: String, method: String) =
        app.run(Request[IO](Method.POST, uri"/mcp").putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, key)))
          .withEntity(rpc(method)))
      for {
        admin <- users.upsert(s"test:${UUID.randomUUID()}", "管理者", None, None)
        _ <- users.update(admin.id, Some(true), None)
        plain <- users.upsert(s"test:${UUID.randomUUID()}", "一般", None, None)
        ac <- cookieOf(admin.id)
        pc <- cookieOf(plain.id)
        denied <- as(pc, Method.POST, "/api/admin/agents", Some(CreateAgentReq("x").asJson))
        _ = assertEquals(denied.status, Status.Forbidden)
        a <- as(
          ac,
          Method.POST,
          "/api/admin/agents",
          Some(CreateAgentReq("skakapo").asJson)
        ).flatMap(_.as[AgentAccountDto])
        k <- as(ac, Method.POST, s"/api/admin/agents/${a.id}/keys", Some(CreateAgentKeyReq("予備の環境").asJson))
          .flatMap(_.as[CreatedAgentKeyDto])
        _ = assert(k.key.startsWith("sko_"), k.key)
        // 専用アカウントは利用者の一覧に出ず、管理者にもできない
        listed <- users.list(None)
        _ = assert(!listed.exists(_.id == a.id))
        promoted <- users.update(a.id, Some(true), None)
        _ = assert(!promoted)
        s <- sess.fromKey(k.key, mcp = true)
        _ = assertEquals(
          s.map(x => (x.viaString, x.canWrite, x.canAdmin, x.isAdmin)),
          Some(("agent-mcp", false, false, false))
        )
        tl <- mcp(k.key, "tools/list").flatMap(_.as[Json])
        names = tl.hcursor.downField("result").downField("tools").as[List[Json]].getOrElse(Nil)
          .flatMap(_.hcursor.get[String]("name").toOption)
        _ = assert(names.contains("list_errors") && names.contains("search_logs"), names)
        _ = assert(!names.contains("set_error_status") && !names.contains("call_api"), names)
        // キーで管理の API は使えない
        viaKey <- app.run(Request[IO](Method.GET, uri"/api/admin/agents")
          .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, k.key))))
        _ = assertEquals(viaKey.status, Status.Forbidden)
        _ <- as(ac, Method.PATCH, s"/api/admin/agents/${a.id}", Some(UpdateAgentReq(disabled = Some(true)).asJson))
        off <- mcp(k.key, "tools/list")
        _ = assertEquals(off.status, Status.Unauthorized)
        _ <- as(ac, Method.PATCH, s"/api/admin/agents/${a.id}", Some(UpdateAgentReq(disabled = Some(false)).asJson))
        back <- mcp(k.key, "tools/list")
        _ = assertEquals(back.status, Status.Ok)
        rv <- as(ac, Method.DELETE, s"/api/admin/agents/${a.id}/keys/${k.info.id}")
        _ = assertEquals(rv.status, Status.NoContent)
        gone <- mcp(k.key, "tools/list")
        _ = assertEquals(gone.status, Status.Unauthorized)
        log <- users.auditLog(100)
        _ = assert(
          List("agent.create", "agent.key.create", "agent.update", "agent.key.revoke").forall(x =>
            log.exists(_.action == x)
          ),
          log.map(_.action)
        )
        subs <- users.oidcSubs
        _ = assert(!subs.exists(_.startsWith("agent:")))
        login <- users.upsert("agent:" + UUID.randomUUID(), "なりすまし", None, None).attempt
        _ = assert(login.isLeft)
      } yield ()
    }
  }
}
