package skorimako.api

import cats.effect.IO
import doobie.implicits.*
import doobie.postgres.implicits.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.client.Client
import org.http4s.dsl.io.*
import sbirds.db.{Database, DbConfig}
import skorimako.auth.SecretBox
import skorimako.core.*
import skorimako.db.*
import skorimako.engine.*
import skorimako.shared.*

import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/**
 * エラーの集約: 待ち行列から DB へ（足し合わせ・再発・通知の間隔・トレースとログの重なり）と、エラーコードの定義へのリンク。
 * DB を使うテストは TEST_DATABASE_URL がなければ飛ばす。
 */
class ErrorServiceSpec extends CatsEffectSuite {

  override def munitIOTimeout: Duration = 2.minutes

  private val db = sys.env.get("TEST_DATABASE_URL").map(url =>
    DbConfig(
      url,
      sys.env.getOrElse("TEST_DATABASE_USER", "skorimako"),
      sys.env.getOrElse("TEST_DATABASE_PASSWORD", "skorimako")
    )
  )

  private val nowUs = System.currentTimeMillis() * 1000

  private def stack(line: Int): String =
    s"java.lang.IllegalStateException: boom $line\n\tat svc.api.Routes.get(Routes.scala:$line)\n\tat cats.effect.IO.run(IO.scala:1)"

  private def log(service: String, version: String, line: Int, trace: Option[String] = None): Row =
    Row(
      System.currentTimeMillis() * 1000,
      Map[String, Value](
        "body" -> Value.Str(s"[SVC-9001] 500 サーバーでエラーが起きました: item $line"),
        "severity_number" -> Value.Int(17),
        "service_name" -> Value.Str(service),
        "service_version" -> Value.Str(version),
        "exception_type" -> Value.Str("java.lang.IllegalStateException"),
        "exception_stacktrace" -> Value.Str(stack(line))
      ) ++ trace.map(t => "trace_id" -> Value.Str(t)).toMap
    )

  private def span(service: String, trace: String): Row = Row(
    nowUs,
    Map(
      "status_code" -> Value.Str("ERROR"),
      "service_name" -> Value.Str(service),
      "trace_id" -> Value.Str(trace),
      "events" -> Value.Str(
        s"""[{"time":$nowUs,"name":"exception","attributes":{"exception.type":"java.io.IOException","exception.message":"x","exception.stacktrace":"java.io.IOException: x\\n\\tat svc.db.Store.q(Store.scala:3)"}}]"""
      )
    )
  )

  private val noHttp: Client[IO] = Client.fromHttpApp(HttpApp[IO](_ => Ok()))

  test("待ち行列から種類ごとに足し合わせ、再発を判定し、通知は間隔をあける") {
    assume(db.isDefined, "TEST_DATABASE_URL がない")
    Database.migrate(db.get) *> Database.transactor(db.get, telemetry = false).use { xa =>
      val store = new ErrorStore(xa)
      val alerts = new AlertStore(xa)
      val users = new UserStore(xa)
      val box = SecretBox("0123456789abcdef0123456789abcdef")
      val cfg = ApiConfig(Set.empty, cookieSecure = false, "http://localhost")
      val stui = new StuiClient(None, new sbirds.links.IntegrationTokenStore(xa), noHttp, box, cfg.publicUrl)
      val notifier = new Notifier(noHttp, box, cfg, stui, new Stats, None)
      val svcName = s"svc-${UUID.randomUUID().toString.take(8)}"
      def deliveries(id: UUID): IO[List[String]] =
        sql"select event from error_delivery where group_id = $id order by created_at".query[String].to[List].transact(
          xa
        )
      def one: IO[ErrorGroupDto] =
        store.list(
          ErrorFilter(service = Some(svcName)),
          Nil,
          Instant.now().minusSeconds(7200),
          Instant.now().plusSeconds(60)
        )
          .map(_.filter(_.exceptionType.contains("IllegalState")).head)
      for {
        u <- users.upsert(s"test:${UUID.randomUUID()}", "テスト", None, None)
        dest <- alerts.createDestination(
          UUID.randomUUID(),
          DestinationReq("試験", DestinationKind.Webhook, "http://127.0.0.1:9/h", None),
          None,
          None,
          u.id
        )
        _ <- store.saveNotifySetting(ErrorNotifyDto(List(dest), true, true, true, 60, List(svcName)), u.id)
        svc <- ErrorService.create(store, notifier, ErrorConfig(spikeMin = 1000), cfg.publicUrl, new Stats)
        // 1 回目: 行番号・メッセージの ID が違う 2 件は同じ種類
        _ <- svc.offer(
          StreamType.Logs,
          Batch(Map("default" -> Vector(log(svcName, "aaaaaaa1", 10), log(svcName, "aaaaaaa1", 20))))
        )
        _ <- svc.tick
        g1 <- one
        _ =
          assertEquals((g1.count, g1.rangeCount, g1.errorCode, g1.status), (2L, 2L, Some("SVC-9001"), ErrorStatus.Open))
        _ = assertEquals(g1.culprit, "svc.api.Routes.get")
        d1 <- deliveries(g1.id)
        _ = assertEquals(d1, List("new"))
        // 2 回目: 足し合わさる。新しい種類の通知は 1 回だけ
        _ <- svc.offer(StreamType.Logs, Batch(Map("default" -> Vector(log(svcName, "aaaaaaa1", 30)))))
        _ <- svc.tick
        g2 <- one
        _ = assertEquals(g2.count, 3L)
        _ <- deliveries(g1.id).map(assertEquals(_, List("new")))
        // 対応済みにする。同じ版で出ても再発にしない
        _ <- store.setStatus(g1.id, ErrorStatus.Resolved, u.id)
        _ <- IO.sleep(1.second)
        _ <- svc.offer(StreamType.Logs, Batch(Map("default" -> Vector(log(svcName, "aaaaaaa1", 40)))))
        _ <- svc.tick
        _ <- one.map(g => assertEquals(g.status, ErrorStatus.Resolved))
        // 新しい版で出たら再発（未対応に戻る）。前の通知（new）からまだ間隔がたっていないので、再発の通知は送らない
        _ <- svc.offer(StreamType.Logs, Batch(Map("default" -> Vector(log(svcName, "bbbbbbb2", 50)))))
        _ <- svc.tick
        g3 <- one
        _ = assertEquals((g3.status, g3.regressionCount, g3.lastVersion), (ErrorStatus.Open, 1, "bbbbbbb2"))
        _ <- deliveries(g1.id).map(assertEquals(_, List("new")))
        // 間隔がたった後の再発は知らせる
        _ <-
          sql"update error_group set last_notified_at = now() - interval '2 hours' where id = ${g1.id}".update.run.transact(
            xa
          )
        _ <- store.setStatus(g1.id, ErrorStatus.Resolved, u.id)
        _ <- IO.sleep(1.second)
        _ <- svc.offer(StreamType.Logs, Batch(Map("default" -> Vector(log(svcName, "ccccccc3", 60)))))
        _ <- svc.tick
        _ <- deliveries(g1.id).map(assertEquals(_, List("new", "regression")))
        // 詳細: 版ごとの回数・例
        det <- store.detail(g1.id, Instant.now().minusSeconds(7200), Instant.now().plusSeconds(60))
        _ = assertEquals(det.map(_._6.map(_.version).toSet), Some(Set("aaaaaaa1", "bbbbbbb2", "ccccccc3")))
        _ = assert(det.exists(_._7.nonEmpty))
        // トレースの例外は、同じトレースのエラーのログがあれば数えない（1 回遅れて処理する）
        _ <- svc.offer(
          StreamType.Traces,
          Batch(Map("default" -> Vector(span(svcName, "trace-dup"), span(svcName, "trace-only"))))
        )
        _ <-
          svc.offer(StreamType.Logs, Batch(Map("default" -> Vector(log(svcName, "ccccccc3", 70, Some("trace-dup"))))))
        _ <- svc.tick
        _ <- svc.tick
        spans <- store.list(
          ErrorFilter(service = Some(svcName)),
          Nil,
          Instant.now().minusSeconds(7200),
          Instant.now().plusSeconds(60)
        )
          .map(_.filter(_.source == ErrorSource.Span))
        _ = assertEquals(spans.map(_.count), List(1L))
        // 見られないストリームの種類は一覧に出ない
        hidden <- store.list(
          ErrorFilter(service = Some(svcName)),
          List(StreamType.Logs -> "default"),
          Instant.now().minusSeconds(7200),
          Instant.now().plusSeconds(60)
        )
        _ = assert(hidden.forall(_.streamType != StreamType.Logs))
        _ <- store.saveNotifySetting(ErrorNotifyDto(Nil, true, true, true, 60, Nil), u.id)
      } yield ()
    }
  }

  test("エラーコードの定義へのリンク: トークンがあれば該当行、なければリポジトリの検索") {
    val src =
      "enum ErrorCode {\n  case A extends ErrorCode(\"SKEA-1001\", 401, \"x\")\n  case B extends ErrorCode(\"SKEA-2005\", 404, \"y\")\n}\n"
    assertEquals(ErrorLinks.codeLines(src), Map("SKEA-1001" -> 2, "SKEA-2005" -> 3))
    val git = Client.fromHttpApp(HttpApp[IO] { req =>
      if req.uri.path.renderString == "/api/repos/ondeoma/skea/raw" && req.params.get("ref").contains("abc1234") then
        Ok(src)
      else NotFound()
    })
    val base = ErrorConfig(repoUrl = Some("https://git.example.com/ondeoma/{repo}"))
    for {
      withToken <- ErrorLinks.create(base.copy(repoToken = Some("t")), git)
      a <- withToken.codeUrl("skea", "SKEA-2005", "abc1234")
      _ = assertEquals(
        a,
        Some(
          "https://git.example.com/ondeoma/skea/blob/abc1234/modules/core/src/main/scala/skea/core/ErrorCode.scala#L3"
        )
      )
      noToken <- ErrorLinks.create(base, git)
      b <- noToken.codeUrl("skea", "SBL-9001", "abc1234")
      _ = assertEquals(
        b,
        Some(
          "https://git.example.com/ondeoma/sbirds-lib/search?q=SBL-9001&ref=main&path=modules%2Fshared%2Fshared%2Fsrc%2Fmain%2Fscala%2Fsbirds%2Fshared%2FErrorCode.scala"
        )
      )
      _ = assertEquals(
        noToken.commitUrl("skea", "0.1.0-abc1234"),
        Some("https://git.example.com/ondeoma/skea/commit/abc1234")
      )
      _ = assertEquals(noToken.commitUrl("skea", "dev"), None)
      none <- ErrorLinks.create(ErrorConfig(), git)
      c <- none.codeUrl("skea", "SKEA-2005", "abc1234")
      _ = assertEquals(c, None)
    } yield ()
  }
}
