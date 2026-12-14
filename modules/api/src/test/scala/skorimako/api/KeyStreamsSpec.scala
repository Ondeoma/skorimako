package skorimako.api

import cats.effect.IO
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.implicits.*
import skorimako.core.*
import skorimako.db.UserStore
import skorimako.engine.*
import skorimako.shared.*

import java.util.UUID
import scala.concurrent.duration.*

/** 取り込みのキーに決めた、書けるストリームの範囲（前方一致）。 */
class KeyStreamsSpec extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 2.minutes

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "http://localhost")

  test("範囲は発行・変更の API で決められ、監査に残り、範囲の外のストリームへの取り込みは要求ごと断る") {
    TestDb.use(this) { xa =>
      val users = new UserStore(xa)
      val sess = new SessionAuth(users, cfg)
      val app = new UserRoutes(users, sess).routes.orNotFound
      val sub = s"key-streams:${UUID.randomUUID()}"
      def call(c: ResponseCookie, m: Method, path: String, body: Json) =
        app.run(Request[IO](m, Uri.unsafeFromString(path)).addCookie(c.name, c.content).withEntity(body))
      for {
        u <- users.upsert(sub, "送り手", None, None)
        c <- sess.issue(u)
        // 発行: 名前の規則で揃える（infra. → infra_）
        r1 <- call(
          c,
          Method.POST,
          "/api/me/keys",
          CreateKeyReq("収集", List("ingest"), None, Some(List("app-", "Infra."))).asJson
        )
        _ = assertEquals(r1.status, Status.Created)
        created <- r1.as[CreatedKeyDto]
        _ = assertEquals(created.info.streams, List("app-", "infra_"))
        // 範囲を省いた発行（構築の道具など今までの呼び方）は範囲なし
        r2 <- call(c, Method.POST, "/api/me/keys", Json.obj("name" -> "全部".asJson, "scopes" -> List("ingest").asJson))
        _ = assertEquals(r2.status, Status.Created)
        _ <- r2.as[CreatedKeyDto].map(k => assertEquals(k.info.streams, Nil))
        // 正しくない範囲は 400
        bad <- call(c, Method.POST, "/api/me/keys", CreateKeyReq("x", List("ingest"), None, Some(List("a b"))).asJson)
        _ = assertEquals(bad.status, Status.BadRequest)
        _ <- bad.as[Json].map(j => assertEquals(j.hcursor.get[String]("code").toOption, Some("SKORIMAKO-1209")))
        // キーで認証すると範囲が付く
        s1 <- sess.fromKey(created.key).map(_.get)
        _ = assert(s1.canIngestTo("app-web") && s1.canIngestTo("infra_db") && !s1.canIngestTo("default"))
        // 範囲の外が 1 つでもあれば、バッファに入れる前に断る（ingester・transform には触らない）
        acl <- Acl.create(new skorimako.db.StreamStore(xa))
        svc = new IngestService(null, null, acl)
        rows = Vector(Row(1L, Map.empty))
        res <- svc.ingestAs(s1, StreamType.Logs, Batch(Map("app-web" -> rows, "default" -> rows)))
        _ = assertEquals(res.left.map(_.code.code), Left("SKORIMAKO-2008"))
        // 変更: 範囲を変えるとすぐ効き、監査に前後が残る
        r3 <-
          call(c, Method.PATCH, s"/api/me/keys/${created.info.id}", UpdateKeyReq(None, Some(List("default"))).asJson)
        _ = assertEquals(r3.status, Status.Ok)
        _ <- r3.as[ApiKeyDto].map(k => assertEquals((k.name, k.streams), ("収集", List("default"))))
        s2 <- sess.fromKey(created.key).map(_.get)
        _ = assert(s2.canIngestTo("default") && !s2.canIngestTo("app-web"))
        log <- users.auditLog(50)
        upd = log.find(a => a.action == "key.update" && a.target.contains(created.info.id.toString))
        _ = assertEquals(
          upd.flatMap(_.detail.hcursor.get[List[String]]("streamsBefore").toOption),
          Some(List("app-", "infra_"))
        )
        _ = assertEquals(upd.flatMap(_.detail.hcursor.get[List[String]]("streams").toOption), Some(List("default")))
        crt = log.find(a => a.action == "key.create" && a.target.contains(created.info.id.toString))
        _ = assertEquals(
          crt.flatMap(_.detail.hcursor.get[List[String]]("streams").toOption),
          Some(List("app-", "infra_"))
        )
        // 空にすると範囲なし
        r4 <- call(c, Method.PATCH, s"/api/me/keys/${created.info.id}", UpdateKeyReq(None, Some(Nil)).asJson)
        _ <- r4.as[ApiKeyDto].map(k => assertEquals(k.streams, Nil))
        // ほかの人のキーは変えられない
        other <- users.upsert(s"$sub-other", "別の人", None, None)
        oc <- sess.issue(other)
        r5 <- call(oc, Method.PATCH, s"/api/me/keys/${created.info.id}", UpdateKeyReq(Some("乗っ取り"), None).asJson)
        _ = assertEquals(r5.status, Status.NotFound)
        // キーからは変えられない（画面のセッションだけ）
        r6 <- app.run(
          Request[IO](Method.PATCH, Uri.unsafeFromString(s"/api/me/keys/${created.info.id}"))
            .putHeaders(org.http4s.headers.Authorization(Credentials.Token(AuthScheme.Bearer, created.key)))
            .withEntity(UpdateKeyReq(None, Some(Nil)).asJson)
        )
        _ = assertEquals(r6.status, Status.Forbidden)
      } yield ()
    }
  }
}
