package skorimako.api

import cats.effect.IO
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.*
import sbirds.auth.{AppNames, Crypto}
import skorimako.db.UserStore

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.{Base64, UUID}
import scala.concurrent.duration.*

/** セッションには ID トークンそのものを持たず、アプリの一覧・アカウントの確かめに要る項目だけを持つ。 */
class SessionClaimsSpec extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 2.minutes

  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "http://localhost")

  private def b64(j: Json) =
    Base64.getUrlEncoder.withoutPadding.encodeToString(j.noSpaces.getBytes(StandardCharsets.UTF_8))

  /** 署名の部分は読まないので、形だけの JWT。 */
  private def jwt(sub: String) = List(
    b64(Json.obj("alg" -> "ML-DSA-65".asJson)),
    b64(Json.obj(
      "iss" -> "http://idp.test".asJson,
      "aud" -> "skorimako".asJson,
      "sub" -> sub.asJson,
      "email" -> "someone@example.test".asJson,
      "nonce" -> "n".asJson,
      "sbirds_apps" -> Json.obj("stui" -> "チャット".asJson),
      "sbirds_app" -> "観測".asJson
    )),
    "c2ln"
  ).mkString(".")

  private def stored(xa: doobie.Transactor[IO], hash: Array[Byte]) =
    sql"select sso_claims from session where token_hash = $hash".query[Option[String]].unique.transact(xa)

  private def withCookie(c: ResponseCookie) = Request[IO]().addCookie(c.name, c.content)

  test("ログインのときは要る項目だけを持ち、アプリの一覧が読める。ログアウトでセッションを消す") {
    TestDb.use(this) { xa =>
      val users = new UserStore(xa)
      val sess = new SessionAuth(users, cfg)
      val sub = s"claims-test:${UUID.randomUUID()}"
      for {
        u <- users.upsert(sub, "利用者", None, None)
        c <- sess.issue(u, Some(AppNames.claimsOf(jwt(sub))))
        hash = Crypto.sha256(c.content)
        v <- stored(xa, hash)
        _ = assert(v.exists(_.startsWith("{")), v)
        _ = assert(!v.exists(x => x.contains("email") || x.contains("nonce") || x.contains("c2ln")), v)
        names <- sess.appNames(withCookie(c))
        _ = assertEquals(names.get("stui"), Some("チャット"))
        _ = assertEquals(names.get(AppNames.SelfKey), Some("観測"))
        _ = assertEquals(names.get(AppNames.SsoSubject), Some(sub))
        _ <- sess.revoke(withCookie(c))
        _ <- users.findSession(hash, Instant.now()).map(s => assert(s.isEmpty))
      } yield ()
    }
  }

  test("前の版が持った ID トークンも、移し替えで要る項目だけになり、移す前の値のままでも読める") {
    TestDb.use(this) { xa =>
      val users = new UserStore(xa)
      val sess = new SessionAuth(users, cfg)
      val sub = s"claims-old:${UUID.randomUUID()}"
      val token = Crypto.randomToken()
      val hash = Crypto.sha256(token)
      // V10 の移し替えの本体（列の追加を除く）
      val convert = scala.io.Source.fromResource("db/migration/V10__session_sso_claims.sql").mkString
        .linesIterator.filterNot(l => l.startsWith("--") || l.startsWith("alter table")).mkString("\n")
      for {
        u <- users.upsert(sub, "前の版", None, None)
        _ <- users.createSession(hash, u.id, Instant.now().plusSeconds(3600), Some(jwt(sub)))
        // 移す前の値（ID トークンそのもの）でも読める
        before <- sess.appNames(Request[IO]().addCookie(cfg.cookieName, token))
        _ = assertEquals(before.get("stui"), Some("チャット"))
        // 前の版は id_token の列に持っていた
        _ <-
          sql"update session set id_token = sso_claims, sso_claims = null where token_hash = $hash".update.run.transact(
            xa
          )
        _ <- doobie.Update0(convert, None).run.transact(xa)
        v <- stored(xa, hash)
        _ = assert(v.exists(x => x.startsWith("{") && !x.contains("email") && x.contains(sub)), v)
        old <- sql"select id_token from session where token_hash = $hash".query[Option[String]].unique.transact(xa)
        _ = assertEquals(old, None)
        after <- sess.appNames(Request[IO]().addCookie(cfg.cookieName, token))
        _ = assertEquals(after, before)
        _ <- users.deleteSession(hash)
      } yield ()
    }
  }
}
