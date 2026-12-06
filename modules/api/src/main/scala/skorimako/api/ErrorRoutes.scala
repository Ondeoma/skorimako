package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skorimako.core.*
import skorimako.db.*
import skorimako.engine.*
import skorimako.shared.*

import java.time.Instant
import java.util.UUID

/** エラーの集約（種類の一覧・詳細・状態の変更・通知の設定）。種類は、見つけたストリームを見られる人だけが見られる。 */
final class ErrorRoutes(store: ErrorStore,
                        svc: ErrorService,
                        links: ErrorLinks,
                        users: UserStore,
                        alerts: AlertStore,
                        val sessions: SessionAuth,
                        acl: Acl) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ GET -> Root / "api" / "errors" => getErrors(req)
    case req @ GET -> Root / "api" / "errors" / "facets" => getErrorsFacets(req)
    case req @ GET -> Root / "api" / "errors" / "notify" => getErrorsNotify(req)
    case req @ PUT -> Root / "api" / "errors" / "notify" => putErrorsNotify(req)
    case req @ GET -> Root / "api" / "errors" / "deliveries" => getErrorsDeliveries(req)
    case req @ GET -> Root / "api" / "errors" / UuidVar(id) => getError(req, id)
    case req @ PUT -> Root / "api" / "errors" / UuidVar(id) / "status" => putErrorStatus(req, id)
  }

  /** 期間（start・end はマイクロ秒。省略時は直近の 24 時間）。 */
  private def period(req: Request[IO]): (Instant, Instant) = {
    def at(us: Long) = Instant.ofEpochMilli(us / 1000)
    val now = System.currentTimeMillis() * 1000
    val end = longParam(req, "end").getOrElse(now)
    (at(longParam(req, "start").getOrElse(end - 24L * 3600 * 1000000)), at(end))
  }

  private def getErrors(req: Request[IO]): IO[Response[IO]] =
    authed(req) { s =>
      val (start, end) = period(req)
      val f = ErrorFilter(
        param(req, "service"),
        param(req, "environment"),
        param(req, "status").filter(ErrorStatus.all.contains),
        param(req, "q"),
        param(req, "sort").getOrElse("count"),
        intParam(req, "limit", 100, 500)
      )
      acl.hidden(s.viewer).flatMap(h => store.list(f, h, start, end)).flatMap(Ok(_))
    }

  private def getErrorsFacets(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => acl.hidden(s.viewer).flatMap(store.facets).flatMap(Ok(_)))

  /** 見られる種類だけ（見られないものは、ないものと同じ 404）。 */
  private def withGroup(s: AuthSession, id: UUID)(f: ErrorGroupRow => IO[Response[IO]]): IO[Response[IO]] =
    store.group(id).flatMap {
      case Some(g) => acl.visible(s.viewer, g.streamType, g.stream).ifM(f(g), err(ErrorCode.ErrorGroupNotFound))
      case None => err(ErrorCode.ErrorGroupNotFound)
    }

  private def getError(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req) { s =>
      val (start, end) = period(req)
      withGroup(s, id)(_ =>
        store.detail(id, start, end).flatMap {
          case None => err(ErrorCode.ErrorGroupNotFound)
          case Some((g, x, rangeCount, hourly, bucket, versions, samples)) =>
            g.errorCode.flatTraverse(c => links.codeUrl(g.service, c, g.lastVersion)).flatMap(codeUrl =>
              Ok(ErrorDetailDto(
                g.toDto(rangeCount, hourly.map(_.count)),
                x.message,
                x.stacktrace,
                x.frames,
                codeUrl,
                hourly,
                bucket,
                versions.map(v =>
                  ErrorVersionDto(
                    v.version,
                    v.count,
                    v.firstSeen,
                    v.lastSeen,
                    ErrorVersion.commit(v.version),
                    links.commitUrl(g.service, v.version)
                  )
                ),
                samples,
                (x.statusById, x.statusByName).mapN((i, n) => UserBrief(i, n, x.statusByAvatar)),
                x.statusAt,
                x.resolvedVersions,
                ErrorRoutes.logsUrl(g)
              ))
            )
        }
      )
    }

  private def putErrorStatus(req: Request[IO], id: UUID): IO[Response[IO]] =
    authed(req)(s =>
      body[ErrorStatusReq](req)(r =>
        if !ErrorStatus.all.contains(r.status) then err(ErrorCode.ErrorStatusInvalid)
        else
          withGroup(s, id)(_ =>
            store.setStatus(id, r.status, s.user.id) *>
              audit(users, s, s"error.${r.status}", Some(id.toString)) *>
              store.group(id).flatMap(g => Ok(g.map(_.toDto(0, Nil))))
          )
      )
    )

  private def getErrorsNotify(req: Request[IO]): IO[Response[IO]] =
    authed(req)(_ => store.notifySetting.flatMap(Ok(_)))

  private def putErrorsNotify(req: Request[IO]): IO[Response[IO]] =
    admin(req)(s =>
      body[ErrorNotifyDto](req) { r =>
        val v = r.copy(
          destinationIds = r.destinationIds.distinct,
          services = r.services.map(_.trim).filter(_.nonEmpty).distinct.take(100)
        )
        if v.intervalMinutes < 1 || v.intervalMinutes > 7 * 24 * 60 then
          err(ErrorCode.ErrorNotifyInvalid, "通知の間隔は 1分〜7日 にしてください")
        else
          alerts.destinations.flatMap { ds =>
            if !v.destinationIds.forall(id => ds.exists(_.id == id)) then err(ErrorCode.ChannelNotFound)
            else
              store.saveNotifySetting(v, s.user.id) *> svc.invalidate *>
                audit(users, s, "error.notify", None) *> store.notifySetting.flatMap(Ok(_))
          }
      }
    )

  private def getErrorsDeliveries(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => store.deliveries(intParam(req, "limit", 100, 1000)).flatMap(Ok(_)))
}

object ErrorRoutes {

  private def lit(s: String): String = "'" + s.replace("'", "''") + "'"

  /** ログの画面で同じエラーを探すリンク（ログから見つけた種類だけ。コードがあれば本文の先頭、なければ例外の型）。 */
  def logsUrl(g: ErrorGroupRow): Option[String] =
    Option.when(g.source == ErrorSource.Log) {
      val cond = g.errorCode.map(c => s"body LIKE ${lit(s"[$c]%")}").orElse(
        Option(g.exceptionType).filter(_.nonEmpty).map(t => s"exception_type = ${lit(t)}")
      )
      val where = (s"service_name = ${lit(g.service)}" :: cond.toList).mkString(" AND ")
      val q =
        Uri(path = Uri.Path.unsafeFromString("/logs")).withQueryParam("stream", g.stream).withQueryParam("where", where)
      q.renderString
    }
}
