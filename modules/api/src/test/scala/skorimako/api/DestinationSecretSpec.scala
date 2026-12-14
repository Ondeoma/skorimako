package skorimako.api

import cats.effect.{IO, Ref}
import doobie.implicits.*
import doobie.postgres.implicits.*
import io.circe.syntax.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import sbirds.auth.Crypto
import sbirds.db.{Database, DbConfig, JobLock}
import skorimako.auth.SecretBox
import skorimako.db.*
import skorimako.engine.*
import skorimako.shared.*
import skorimako.storage.ObjectStore

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.UUID
import scala.concurrent.duration.*

/**
 * 通知先の秘密の値（受信 Webhook の URL・Webhook の署名の鍵・stui の連携のトークン）を DB に暗号化して持つ。
 * DB を使うテストは TEST_DATABASE_URL がなければ飛ばす（例: jdbc:postgresql://localhost:54383/skorimako_test）。
 */
class DestinationSecretSpec extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 2.minutes

  private val db = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "skorimako"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "skorimako")
    )
  )

  private val appSecret = "destination-secret-spec-0123456789abcdef"
  private val box = SecretBox(appSecret)
  private val cfg = ApiConfig(Set.empty, cookieSecure = false, "http://localhost")

  /** 前の形式（v1: 鍵は SHA-256(salt + APP_SECRET)、AAD なし）の暗号文を作る（書き直しを確かめるため）。 */
  private def v1(plain: String): String = {
    import javax.crypto.Cipher
    import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}
    val key = java.security.MessageDigest.getInstance("SHA-256")
      .digest(("skorimako-secret-box:" + appSecret).getBytes(StandardCharsets.UTF_8))
    val iv = new Array[Byte](12)
    new java.security.SecureRandom().nextBytes(iv)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv))
    "v1:" + java.util.Base64.getEncoder.encodeToString(iv ++ c.doFinal(plain.getBytes(StandardCharsets.UTF_8)))
  }

  private val noObjects: ObjectStore = new ObjectStore {
    def put(key: String, file: Path): IO[Unit] = IO.unit
    def download(key: String, dest: Path): IO[Boolean] = IO.pure(false)
    def delete(key: String): IO[Unit] = IO.unit
  }

  /** 送った要求（URL・署名の見出し）. */
  private final case class Env(xa: doobie.Transactor[IO],
                               alerts: AlertStore,
                               svc: AlertService,
                               app: HttpApp[IO],
                               cookie: RequestCookie,
                               sent: Ref[IO, List[(String, Option[String], String)]])

  private def withEnv(name: String)(f: Env => IO[Unit]): Unit =
    test(name) {
      assume(db.isDefined, "TEST_DATABASE_URL がない")
      Database.migrate(db.get) *> Database.transactor(db.get, telemetry = false).use { xa =>
        val dir = Files.createTempDirectory("skorimako-dest")
        val streams = new StreamStore(xa)
        val users = new UserStore(xa)
        val alerts = new AlertStore(xa, DestinationSecrets.shownUrl(box))
        val sess = new SessionAuth(users, cfg)
        for {
          sent <- Ref.of[IO, List[(String, Option[String], String)]](Nil)
          hooks = Client.fromHttpApp(HttpApp[IO](r =>
            r.bodyText.compile.string.flatMap(b =>
              sent.update(
                _ :+
                  (
                    r.uri.renderString,
                    r.headers.get(org.typelevel.ci.CIString("X-Skorimako-Signature")).map(
                      _.head.value
                    ),
                    b
                  )
              )
            ) *> Ok()
          ))
          acl <- Acl.create(streams)
          engine <- QueryEngine.create(
            streams,
            noObjects,
            DuckConfig("256MB", 2, dir.resolve("tmp")),
            QueryConfig(dir.resolve("cache")),
            acl,
            new Stats
          )
          push <- PushService.create(new sbirds.push.PushStore(xa, None), hooks, cfg.publicUrl, _ => IO.unit)
          stui = new StuiClient(None, new sbirds.links.IntegrationTokenStore(xa), hooks, box, cfg.publicUrl)
          svc = new AlertService(alerts, engine, hooks, box, cfg, stui, new Stats, push)
          u <- users.upsert(s"test:${UUID.randomUUID()}", "通知先の管理者", None, None)
          _ <- users.update(u.id, Some(true), None)
          c <- sess.issue(u)
          app = new AlertRoutes(alerts, svc, users, box, sess, acl).routes.orNotFound
          _ <- f(Env(xa, alerts, svc, app, RequestCookie(c.name, c.content), sent))
        } yield ()
      }
    }

  private def call(env: Env, m: Method, path: String, body: Option[io.circe.Json] = None): IO[Response[IO]] = {
    val req = Request[IO](m, Uri.unsafeFromString(path)).addCookie(env.cookie)
    env.app.run(body.fold(req)(req.withEntity(_)))
  }

  private def dest(env: Env, r: DestinationReq): IO[DestinationDto] =
    call(env, Method.POST, "/api/destinations", Some(r.asJson)).flatMap(res =>
      if res.status.isSuccess then res.as[DestinationDto]
      else res.bodyText.compile.string.flatMap(t => IO(fail(s"${res.status}: $t")))
    )

  private def row(env: Env, id: UUID): IO[(Option[String], Option[String], Option[String])] =
    sql"select url, url_enc, secret from alert_destination where id = $id"
      .query[(Option[String], Option[String], Option[String])].unique.transact(env.xa)

  withEnv("受信 Webhook の URL は暗号化して持ち、伏せて返す。伏せたまま保存すると今の URL のまま") { env =>
    val url = "http://10.0.0.5/hooks/abcdefgh1234"
    val masked = "http://10.0.0.5/…1234"
    for {
      d <- dest(env, DestinationReq("チャットの受信 Webhook", DestinationKind.Slack, url, None))
      _ = assertEquals(d.url, masked)
      // DB には平文を残さない（v2 の暗号文だけ）
      (plain, enc, _) <- row(env, d.id)
      _ = assertEquals(plain, None)
      _ = assert(enc.exists(e => e.startsWith(box.currentPrefix) && !e.contains("10.0.0.5")), enc)
      list <- call(env, Method.GET, "/api/destinations").flatMap(_.as[List[DestinationDto]])
      _ = assertEquals(list.find(_.id == d.id).map(_.url), Some(masked))
      // 伏せたまま保存（名前だけ変える）: URL は今のまま
      put <- call(
        env,
        Method.PUT,
        s"/api/destinations/${d.id}",
        Some(DestinationReq("名前を変えた", DestinationKind.Slack, masked, None).asJson)
      )
      _ = assertEquals(put.status, Status.Ok)
      (_, enc2, _) <- row(env, d.id)
      _ = assertEquals(enc2.flatMap(box.decrypt(_, SecretBox.destinationUrl(d.id))), Some(url))
      // 伏せた URL のまま新しく作るのは断る
      bad <- call(
        env,
        Method.POST,
        "/api/destinations",
        Some(DestinationReq("写し", DestinationKind.Slack, masked, None).asJson)
      )
      _ = assertEquals(bad.status, Status.BadRequest)
      // 送るときは開いた URL へ送る
      r <- env.svc.test(d.id)
      _ = assert(r.isRight, r.toString)
      sent <- env.sent.get
      _ = assertEquals(sent.lastOption.map(_._1), Some(url))
      // 別の通知先に写した暗号文は開けない
      other <- dest(env, DestinationReq("別の受信 Webhook", DestinationKind.Slack, "http://10.0.0.6/hooks/zzzz9999", None))
      _ <- sql"update alert_destination set url_enc = $enc2 where id = ${other.id}".update.run.transact(env.xa)
      shown <- env.alerts.destination(other.id)
      _ = assert(shown.exists(_.url.contains("読めません")), shown.toString)
      failed <- env.svc.test(other.id)
      _ = assert(failed.isLeft, failed.toString)
      _ <- env.alerts.deleteDestination(d.id) *> env.alerts.deleteDestination(other.id)
    } yield ()
  }

  withEnv("起動のときの書き直し: 平文の URL・v1 の署名の鍵と連携のトークンを、今の鍵の v2 にして同じ値として使う") { env =>
    val url = "http://10.0.0.7/hooks/plain-url-0001"
    val key = "webhook-signing-key"
    val slack = UUID.randomUUID()
    val hook = UUID.randomUUID()
    for {
      // 前の版で作った形（受信 Webhook の URL は平文、署名の鍵とトークンは v1）
      _ <- sql"""insert into alert_destination (id, name, kind, url, secret)
                 values ($slack, '前の受信 Webhook', 'slack', $url, null),
                        ($hook, '前の Webhook', 'webhook', 'http://10.0.0.8/hook', ${v1(
          key
        )})""".update.run.transact(env.xa)
      uid <- sql"select id from app_user limit 1".query[UUID].unique.transact(env.xa)
      _ <-
        sql"""insert into integration_token (user_id, provider, token_enc) values ($uid, 'rewrap-test', ${v1("tok-1")})
                 on conflict (user_id, provider) do update set token_enc = excluded.token_enc""".update.run.transact(
          env.xa
        )
      // 移す前でも、平文の URL は伏せて返す
      before <- env.alerts.destination(slack)
      _ = assertEquals(before.map(_.url), Some("http://10.0.0.7/…0001"))
      lock = new JobLock(env.xa, "destination-secret-spec")
      _ <- DestinationSecrets.run(env.xa, lock, box)
      (plain, enc, _) <- row(env, slack)
      _ = assertEquals(plain, None)
      _ = assert(enc.exists(_.startsWith(box.currentPrefix)), enc)
      _ = assertEquals(enc.flatMap(box.decrypt(_, SecretBox.destinationUrl(slack))), Some(url))
      (_, _, sec) <- row(env, hook)
      _ = assert(sec.exists(_.startsWith(box.currentPrefix)), sec)
      _ = assertEquals(sec.flatMap(box.decrypt(_, SecretBox.destinationSecret(hook))), Some(key))
      tok <- sql"select token_enc from integration_token where user_id = $uid and provider = 'rewrap-test'"
        .query[String].unique.transact(env.xa)
      _ = assert(tok.startsWith(box.currentPrefix), tok)
      _ = assertEquals(box.decrypt(tok, sbirds.links.LinkClient.tokenContext(uid, "rewrap-test")), Some("tok-1"))
      // 同じ値として使える: 移した URL へ送り、書き直した鍵で署名する
      _ <- env.svc.test(slack).map(r => assert(r.isRight, r.toString))
      _ <- env.svc.test(hook).map(r => assert(r.isRight, r.toString))
      sent <- env.sent.get
      _ = assertEquals(sent.takeRight(2).map(_._1), List(url, "http://10.0.0.8/hook"))
      (_, sig, body) = sent.last
      _ = assertEquals(sig, Some("sha256=" + Crypto.hmacHex(key, body.getBytes(StandardCharsets.UTF_8))))
      // 何度動かしても同じ（書き直した値は対象にならない）
      _ <- DestinationSecrets.run(env.xa, lock, box)
      _ <- row(env, slack).map(r => assertEquals(r._2, enc))
      _ <- sql"delete from integration_token where provider = 'rewrap-test'".update.run.transact(env.xa)
      _ <- env.alerts.deleteDestination(slack) *> env.alerts.deleteDestination(hook)
    } yield ()
  }
}
