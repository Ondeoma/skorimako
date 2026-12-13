package skorimako.api

import cats.effect.IO
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import sbirds.auth.{Crypto, OidcClient, OidcConfig}
import sbirds.devidp.FakeIdp
import sbirds.http.UserEventRoutes
import sbirds.db.{Database, DbConfig}
import sbirds.db.OutboxResult
import skorimako.auth.{ApiKeys, SecretBox}
import skorimako.db.UserStore

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.{Base64, UUID}
import scala.concurrent.duration.*

/**
 * IdP（sruru）で使えなくなった利用者を止める・戻す。DB を使うテストは TEST_DATABASE_URL がなければ飛ばす
 * （例: jdbc:postgresql://localhost:54383/skorimako_test）。
 */
class IdpRevokeSpec extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 2.minutes

  private val db = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "skorimako"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "skorimako")
    )
  )

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "http://localhost")

  private final case class Env(xa: doobie.Transactor[IO],
                               users: UserStore,
                               sess: SessionAuth,
                               oauth: sbirds.oauth.OAuthKeyStore,
                               h: IdpUserEvents)

  private def withEnv(name: String)(f: Env => IO[Unit]): Unit =
    test(name) {
      assume(db.isDefined, "TEST_DATABASE_URL がない")
      Database.migrate(db.get) *> Database.transactor(db.get, telemetry = false).use { xa =>
        val users = new UserStore(xa)
        f(Env(
          xa,
          users,
          new SessionAuth(users, cfg),
          new sbirds.oauth.OAuthKeyStore(xa, revokeOnReuse = true),
          new IdpUserEvents(users)
        ))
      }
    }

  private def newSub = s"idp-test:${UUID.randomUUID()}"

  /** 画面のセッションを作り、その Cookie の値のハッシュを返す。 */
  private def session(env: Env, userId: UUID): IO[Array[Byte]] = {
    val hash = Crypto.sha256(UUID.randomUUID().toString)
    env.users.createSession(hash, userId, Instant.now().plusSeconds(3600)).as(hash)
  }

  /** 取り込みのキー（ingest）と、兄弟のサービスに出した OAuth のキーを作る。 */
  private def keys(env: Env, userId: UUID): IO[(String, String)] = {
    val (ingest, p1) = ApiKeys.generate()
    val (linked, p2) = ApiKeys.generate()
    env.users.createKey(userId, "取り込み", p1, Crypto.sha256(ingest), List("ingest"), None) *>
      env.oauth.replaceKey(userId, "stui", "stui 連携", p2, Crypto.sha256(linked), List("read")).as((ingest, linked))
  }

  private def usable(env: Env, userId: UUID, hash: Array[Byte], ingest: String, linked: String) =
    for {
      s <- env.users.findSession(hash, Instant.now())
      i <- env.sess.fromKey(ingest)
      l <- env.sess.fromKey(linked, mcp = true)
      o <- env.sess.sessionFor(userId)
    } yield (s.isDefined, i.isDefined, l.isDefined, o.isDefined)

  private def audits(env: Env, userId: UUID, action: String): IO[Int] =
    env.users.auditLog(1000).map(_.count(a => a.actor.exists(_.id == userId) && a.action == action))

  withEnv("止めると、セッションが消え、セッション・取り込みのキー・OAuth の連携のキー・MCP・所有者の権限が断られる。戻すとキーはそのまま使える") {
    env =>
      val sub = newSub
      for {
        u <- env.users.upsert(sub, "止める人", None, None)
        hash <- session(env, u.id)
        (ingest, linked) <- keys(env, u.id)
        before <- usable(env, u.id, hash, ingest, linked)
        _ <- env.h.revoked(sub, "disabled")
        _ <- env.h.revoked(sub, "access_removed") // 送り直し・照らし合わせで何度呼ばれても同じ
        after <- usable(env, u.id, hash, ingest, linked)
        listed <- env.users.list(Some("止める人")).map(_.find(_.id == u.id).map(_.idpRevoked))
        revokedLogs <- audits(env, u.id, "user.idp_revoked")
        _ <- env.h.restored(sub)
        _ <- env.h.restored(sub)
        back <- usable(env, u.id, hash, ingest, linked)
        restoredLogs <- audits(env, u.id, "user.idp_restored")
      } yield {
        assertEquals(before, (true, true, true, true))
        assertEquals(after, (false, false, false, false))
        assertEquals(listed, Some(true))
        assertEquals(revokedLogs, 1)
        // セッションは消したので戻らない（ログインし直す）。キーは消していないので、そのまま使える
        assertEquals(back, (false, true, true, true))
        assertEquals(restoredLogs, 1)
      }
  }

  withEnv("管理者が手で付けた disabled は、IdP で戻しても外れない") { env =>
    val sub = newSub
    for {
      u <- env.users.upsert(sub, "無効の人", None, None)
      (ingest, _) <- keys(env, u.id)
      _ <- env.users.update(u.id, None, Some(true))
      _ <- env.h.revoked(sub, "disabled")
      _ <- env.h.restored(sub)
      user <- env.users.find(u.id)
      key <- env.sess.fromKey(ingest)
    } yield {
      assertEquals(user.map(x => (x.disabled, x.idpRevoked)), Some((true, false)))
      assertEquals(key, None)
    }
  }

  withEnv("OIDC のログインに成功すると、IdP で止めた印が外れる（管理者の disabled は残す）") { env =>
    val sub = newSub
    for {
      u <- env.users.upsert(sub, "戻る人", None, None)
      _ <- env.h.revoked(sub, "consent_revoked")
      stopped <- env.users.find(u.id).map(_.map(_.active))
      again <- env.users.upsert(sub, "戻る人", None, None)
      _ <- env.users.update(u.id, None, Some(true))
      _ <- env.h.revoked(sub, "disabled")
      still <- env.users.upsert(sub, "戻る人", None, None)
    } yield {
      assertEquals(stopped, Some(false))
      assertEquals((again.active, again.idpRevoked), (true, false))
      assertEquals((still.disabled, still.idpRevoked), (true, false))
    }
  }

  withEnv("知らない sub は何もしない。照らし合わせの sub の一覧は止めた人を含み、開発用のログインの人を除く") { env =>
    val sub = newSub
    for {
      _ <- env.h.revoked(newSub, "deleted")
      _ <- env.h.restored(newSub)
      _ <- env.users.upsert(sub, "一覧の人", None, None)
      _ <- env.h.revoked(sub, "deleted")
      dev <- env.users.upsert(s"dev:${UUID.randomUUID()}", "開発", None, None)
      subs <- env.users.oidcSubs
    } yield {
      assert(subs.contains(sub))
      assert(!subs.contains(dev.sub))
    }
  }

  withEnv("連携の持ち主が使えなくなっていれば、stui に送らない") { env =>
    for {
      calls <- cats.effect.Ref.of[IO, Int](0)
      http = Client.fromHttpApp(HttpApp[IO](_ => calls.update(_ + 1) *> Ok()))
      stui = new StuiClient(
        Some(LinkService("stui", "http://stui.test", "skorimako", "secret")),
        new sbirds.links.IntegrationTokenStore(env.xa),
        http,
        SecretBox("0123456789abcdef0123456789abcdef"),
        cfg.publicUrl,
        _ => IO.pure(false)
      )
      r <- stui.notify(UUID.randomUUID(), "x")
      n <- calls.get
    } yield {
      assert(r.isInstanceOf[OutboxResult.Skip], r.toString)
      assertEquals(n, 0)
    }
  }

  // ---------------------------------------------------------------- 受け口

  withEnv("/auth/user-events がつながっていて、偽の JWT は 401 で、止めない（OIDC が無ければ受け口も無い）") { env =>
    val sub = newSub
    for {
      oidc <- FakeIdp.oidc
      u <- env.users.upsert(sub, "偽の知らせ", None, None)
      req = FakeIdp.post(FakeIdp.revoked(sub, forged = true))
      res <- UserEventRoutes.optional(Some(oidc), env.h).orNotFound.run(req)
      none <- UserEventRoutes.optional(None, env.h).orNotFound.run(req)
      user <- env.users.find(u.id)
    } yield {
      assertEquals(res.status, Status.Unauthorized)
      assertEquals(none.status, Status.NotFound)
      assertEquals(user.map(_.active), Some(true))
    }
  }

  test("/auth/user-events: 確かめた知らせで、止める・戻すが呼ばれる") {
    assume(db.isDefined, "TEST_DATABASE_URL がない")
    Database.migrate(db.get) *> Database.transactor(db.get, telemetry = false).use { xa =>
      val users = new UserStore(xa)
      val h = new IdpUserEvents(users)
      val sub = newSub
      def post(ev: sbirds.auth.UserEvent) =
        sbirds.http.UserEventRoutes.of(_ => IO.pure(Right(ev)), h).orNotFound.run(
          Request[IO](Method.POST, uri"/auth/user-events").withEntity(UrlForm("user_update_token" -> "x"))
        )
      for {
        u <- users.upsert(sub, "知らせの人", None, None)
        r1 <- post(sbirds.auth.UserEvent.Revoked(sub, "access_removed"))
        stopped <- users.find(u.id).map(_.map(_.idpRevoked))
        reason <-
          sql"select idp_revoked_reason from app_user where id = ${u.id}".query[Option[String]].unique.transact(xa)
        r2 <- post(sbirds.auth.UserEvent.Updated(sub, Json.obj()))
        back <- users.find(u.id).map(_.map(_.idpRevoked))
      } yield {
        assertEquals((r1.status, r2.status), (Status.NoContent, Status.NoContent))
        assertEquals(stopped, Some(true))
        assertEquals(reason, Some("access_removed"))
        assertEquals(back, Some(false))
      }
    }
  }
}
