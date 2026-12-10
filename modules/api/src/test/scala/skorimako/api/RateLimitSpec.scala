package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import munit.CatsEffectSuite
import org.http4s.*
import org.http4s.dsl.io.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString
import sbirds.http.RateLimitConfig

import scala.concurrent.duration.*

/** IP ごとの回数の制限: どの入口を数えるか。DB は使わない。 */
class RateLimitSpec extends CatsEffectSuite {

  private val ok = HttpRoutes.of[IO] { case _ => Ok("ok") }
  private val clock = IO.pure(10.minutes)

  private def from(ip: String, method: Method, path: Uri): Request[IO] =
    Request[IO](method, path).withAttribute(
      Request.Keys.ConnectionInfo,
      Request.Connection(
        SocketAddress(ipv4"10.0.0.2", port"8080"),
        SocketAddress(IpAddress.fromString(ip).get, port"50000"),
        false
      )
    )

  private def statuses(app: HttpApp[IO], n: Int, req: Request[IO]): IO[List[Status]] =
    List.fill(n)(app.run(req)).sequence.map(_.map(_.status))

  test("ログインと OAuth の入口は IP ごとに数え、観測データの取り込み（RUM のほか）は数えない") {
    val app = RateLimit(ok, RateLimitConfig(authPerMinute = 2, publicPerMinute = 3), clock).orNotFound
    for {
      login <- List.fill(3)(app.run(from("203.0.113.5", Method.GET, uri"/auth/login"))).sequence
      other <- app.run(from("203.0.113.6", Method.GET, uri"/auth/login"))
      // 認可の画面はログインと同じカウンタ、トークンの発行は別の（緩い）カウンタ
      authorize <- statuses(app, 3, from("203.0.113.7", Method.GET, uri"/oauth/authorize"))
      token <- statuses(app, 4, from("203.0.113.7", Method.POST, uri"/oauth/token"))
      // 取り込みは、同じ IP から大量に来るのが正常
      ingest <-
        List(uri"/v1/logs", uri"/v1/metrics", uri"/api/ingest/default/_json", uri"/api/prom/push")
          .flatTraverse(u => statuses(app, 10, from("203.0.113.5", Method.POST, u)))
      api <- statuses(app, 10, from("203.0.113.5", Method.GET, uri"/api/me"))
      mcp <- statuses(app, 10, from("203.0.113.5", Method.POST, uri"/mcp"))
    } yield {
      assertEquals(login.map(_.status), List(Status.Ok, Status.Ok, Status.TooManyRequests))
      assert(login.last.headers.get(CIString("Retry-After")).isDefined)
      assertEquals(other.status, Status.Ok) // 別の IP は別に数える
      assertEquals(authorize, List(Status.Ok, Status.Ok, Status.TooManyRequests))
      assertEquals(token, List(Status.Ok, Status.Ok, Status.Ok, Status.TooManyRequests))
      assert(ingest.forall(_ == Status.Ok))
      assert(api.forall(_ == Status.Ok) && mcp.forall(_ == Status.Ok)) // ログインした人・APIキーの API には掛けない
    }
  }

  test("RUM（だれでも送れる入口）は IP ごとに数える（事前確認の OPTIONS は数えない）") {
    val app = RateLimit(ok, RateLimitConfig(), clock, rumPerMinute = 3).orNotFound
    for {
      rum <- statuses(app, 4, from("203.0.113.8", Method.POST, uri"/rum/v1/abc"))
      other <- app.run(from("203.0.113.9", Method.POST, uri"/rum/v1/abc"))
      pre <- statuses(app, 5, from("203.0.113.8", Method.OPTIONS, uri"/rum/v1/abc"))
      otlp <- statuses(app, 5, from("203.0.113.8", Method.POST, uri"/v1/logs"))
    } yield {
      assertEquals(rum, List(Status.Ok, Status.Ok, Status.Ok, Status.TooManyRequests))
      assertEquals(other.status, Status.Ok)
      assert(pre.forall(_ == Status.Ok) && otlp.forall(_ == Status.Ok))
    }
  }

  test("0 なら制限しない") {
    val app = RateLimit(ok, RateLimitConfig(authPerMinute = 0, publicPerMinute = 0), clock).orNotFound
    statuses(app, 30, from("203.0.113.5", Method.GET, uri"/auth/login")).map(rs => assert(rs.forall(_ == Status.Ok)))
  }
}
