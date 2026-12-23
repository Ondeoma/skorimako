package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import skorimako.core.*
import skorimako.db.*
import skorimako.engine.*
import skorimako.shared.*

import java.util.UUID

/** ストリームの一覧・設定・取り込みのルールと、検索（SQL・ログ・メトリクス・トレース・サービス）。見られないストリームは出さない。 */
final class DataRoutes(streams: StreamStore,
                       alerts: AlertStore,
                       engine: QueryEngine,
                       ingester: Ingester,
                       transform: Transform,
                       users: UserStore,
                       val sessions: SessionAuth,
                       cfg: ApiConfig) extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    // ---------------------------------------------------------------- ホーム

    case req @ GET -> Root / "api" / "overview" => getOverview(req)
    case req @ GET -> Root / "api" / "streams" => getStreams(req)
    case req @ GET -> Root / "api" / "service-names" => getServiceNames(req)
    case req @ GET -> Root / "api" / "metrics" / "services" => getMetricsServices(req)
    case req @ GET -> Root / "api" / "streams" / TypeVar(t) / name / "values" => getStreamValues(req, t, name)
    case req @ POST -> Root / "api" / "panels" / "sql" => postPanelsSql(req)
    case req @ GET -> Root / "api" / "streams" / TypeVar(t) / name => getStream(req, t, name)
    case req @ PATCH -> Root / "api" / "streams" / TypeVar(t) / name => patchStream(req, t, name)
    case req @ DELETE -> Root / "api" / "streams" / TypeVar(t) / name => deleteStream(req, t, name)
    case req @ GET -> Root / "api" / "admin" / "streams" => getAdminStreams(req)
    case req @ PATCH -> Root / "api" / "admin" / "streams" / TypeVar(t) / name => patchAdminStream(req, t, name)
    case req @ DELETE -> Root / "api" / "admin" / "streams" / TypeVar(t) / name => deleteAdminStream(req, t, name)
    case req @ GET -> Root / "api" / "ingest" / "pending" => getIngestPending(req)
    case req @ GET -> Root / "api" / "nodes" => getNodes(req)
    case req @ GET -> Root / "api" / "ingest" / "rules" => getIngestRules(req)
    case req @ POST -> Root / "api" / "ingest" / "rules" => postIngestRules(req)
    case req @ PUT -> Root / "api" / "ingest" / "rules" / UuidVar(id) => putIngestRule(req, id)
    case req @ DELETE -> Root / "api" / "ingest" / "rules" / UuidVar(id) => deleteIngestRule(req, id)
    case req @ POST -> Root / "api" / "query" / "sql" => postQuerySql(req)
    case req @ POST -> Root / "api" / "query" / "logs" => postQueryLogs(req)
    case req @ POST -> Root / "api" / "query" / "metrics" => postQueryMetrics(req)
    case req @ POST -> Root / "api" / "traces" / "search" => postTracesSearch(req)
    case req @ GET -> Root / "api" / "traces" / "services" => getTracesServices(req)
    case req @ GET -> Root / "api" / "services" / "map" => getServicesMap(req)
    case req @ GET -> Root / "api" / "services" / "series" => getServicesSeries(req)
    case req @ GET -> Root / "api" / "traces" / id => getTrace(req, id)
  }

  private def getOverview(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      (
        visibleStreams(s, None, None),
        alerts.firing.flatMap(alertAccess.filter(s.viewer, _)),
        alertAccess.events(s.viewer, None, 20),
        streams.ingestedToday
      ).tupled.flatMap {
        (ss, f, ev, today) =>
          Ok(OverviewDto(
            ss.filter(_.streamType != StreamType.Metrics) ++
              ss.filter(_.streamType == StreamType.Metrics).sortBy(-_.docCount).take(20),
            f.map(_.toDto),
            ev,
            today
          ))
      }
    )

  private def getStreams(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      visibleStreams(s, param(req, "type").filter(StreamType.all.contains), param(req, "q")).flatMap(Ok(_))
    )

  private def getServiceNames(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => acl.hidden(s.viewer).flatMap(streams.serviceNames).flatMap(Ok(_)))

  private def getMetricsServices(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      streams.metricServices.flatMap(m => acl.filter(s.viewer, StreamType.Metrics, m.toList)(_._1)).flatMap(xs =>
        Ok(xs.toMap)
      )
    )

  private def getStreamValues(req: Request[IO], t: String, name: String): IO[Response[IO]] =
    authed(req)(s =>
      withStream(s, t, name)(st =>
        param(req, "field").filter(_.nonEmpty) match {
          case None => err(ErrorCode.FieldRequired)
          case Some(f) => streams.tagValuesOf(st.id, f, 200).flatMap(Ok(_))
        }
      )
    )

  private def postPanelsSql(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      body[PanelSqlReq](req)(r =>
        if !StreamType.all.contains(r.spec.streamType) then err(ErrorCode.StreamTypeInvalid)
        else
          // 見られないストリームは、ないものとして扱う（列の名前を出さない）
          streams.find(r.spec.streamType, r.spec.stream.trim).flatMap(_.filterA(st =>
            acl.visible(s.viewer, st.streamType, st.name)
          )).flatMap {
            case None => err(ErrorCode.MetricStreamNotFound)
            case Some(st) =>
              streams.fields(st.id).flatMap { fs =>
                val labels = fs.map(_.name).filterNot(QueryBuilder.notLabels)
                val numeric = fs.filter(f => f.fieldType == "int64" || f.fieldType == "float64").map(_.name).toSet
                QueryBuilder.panel(r.spec, r.kind, labels, numeric) match {
                  case Left(e) => err(ErrorCode.InvalidInput, e)
                  case Right((sql, u)) => Ok(PanelSqlDto(sql, u))
                }
              }
          }
      )
    )

  private def getStream(req: Request[IO], t: String, name: String): IO[Response[IO]] =
    authed(req)(s =>
      withStream(s, t, name)(st =>
        (streams.dto(st.id, cfg.retentionDays), streams.fields(st.id)).tupled.flatMap {
          case (Some(d), fs) => Ok(StreamDetailDto(d, fs))
          case _ => err(ErrorCode.StreamNotFound)
        }
      )
    )

  private def patchStream(req: Request[IO], t: String, name: String): IO[Response[IO]] =
    admin(req)(s => withStream(s, t, name)(updateStream(req, s, _)))

  private def updateStream(req: Request[IO], s: AuthSession, st: StreamRow): IO[Response[IO]] =
    body[UpdateStreamReq](req) { r =>
      if r.retentionDays.exists(d => d < 0 || d > 3650) then err(ErrorCode.RetentionDaysInvalid)
      else if r.maxRowsPerMinute.exists(_ < 0) then err(ErrorCode.IngestLimitInvalid)
      else
        streams.update(
          st.id,
          r.retentionDays.map(d => Option.when(d > 0)(d)),
          r.description,
          r.allowedGroups.map(_.map(_.trim).filter(_.nonEmpty).distinct),
          r.maxRowsPerMinute.map(m => Option.when(m > 0)(m))
        ) *>
          acl.invalidate *> transform.reload *>
          audit(users, s, "stream.update", Some(s"${st.streamType}/${st.name}"), r.asJson) *> NoContent()
    }

  private def deleteStream(req: Request[IO], t: String, name: String): IO[Response[IO]] =
    admin(req)(s => withStream(s, t, name)(removeStream(s, _)))

  private def removeStream(s: AuthSession, st: StreamRow): IO[Response[IO]] =
    // S3 のファイルは片付け（purgeLoop）が消す（失敗しても消し直す。検索からはすぐに見えなくなる）
    streams.delete(st.id).flatMap { n =>
      audit(users, s, "stream.delete", Some(s"${st.streamType}/${st.name}"), Json.obj("files" -> n.asJson)) *>
        NoContent()
    }

  // ---------------------------------------------------------------- 管理画面（見られないストリームも. 列・データは返さない）

  private def getAdminStreams(req: Request[IO]): IO[Response[IO]] =
    admin(req)(s =>
      for {
        all <- streams.list(None, param(req, "q"), cfg.retentionDays)
        hidden <- acl.hidden(s.viewer).map(_.toSet)
        r <- Ok(all.map(x =>
          AdminStreamDto(
            x.id,
            x.name,
            x.streamType,
            x.docCount,
            x.storedBytes,
            x.allowedGroups,
            !hidden((x.streamType, x.name))
          )
        ))
      } yield r
    )

  private def patchAdminStream(req: Request[IO], t: String, name: String): IO[Response[IO]] =
    withAnyStream(req, t, name)(updateStream(req, _, _))

  private def deleteAdminStream(req: Request[IO], t: String, name: String): IO[Response[IO]] =
    withAnyStream(req, t, name)(removeStream)

  private def withAnyStream(req: Request[IO], t: String, name: String)(
    f: (AuthSession, StreamRow) => IO[Response[IO]]): IO[Response[IO]] =
    admin(req)(s => streams.find(t, name).flatMap(_.fold(err(ErrorCode.StreamNotFound))(f(s, _))))

  private def getIngestPending(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => ingester.pending.flatMap(Ok(_)))

  private def getNodes(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ =>
      streams.peers("").flatMap(ns =>
        Ok(ns.map((id, url) => Json.obj("id" -> id.asJson, "url" -> url.asJson)))
      )
    )

  private def getIngestRules(req: Request[IO]): IO[Response[IO]] =
    admin(req)(_ => streams.ingestRules.flatMap(Ok(_)))

  private def postIngestRules(req: Request[IO]): IO[Response[IO]] =
    admin(req)(s =>
      body[IngestRuleReq](req)(r =>
        ruleOk(r) match {
          case Left(e) => err(ErrorCode.InvalidInput, e)
          case Right(v) => streams.createIngestRule(v).flatMap(id =>
              transform.reload *> audit(users, s, "ingest_rule.create", Some(id.toString), v.asJson) *>
                Created(Json.obj("id" -> id.asJson))
            )
        }
      )
    )

  private def putIngestRule(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(s =>
      body[IngestRuleReq](req)(r =>
        ruleOk(r) match {
          case Left(e) => err(ErrorCode.InvalidInput, e)
          case Right(v) => streams.updateIngestRule(id, v).flatMap {
              case false => err(ErrorCode.RuleNotFound)
              case true => transform.reload *> audit(users, s, "ingest_rule.update", Some(id.toString), v.asJson) *>
                  NoContent()
            }
        }
      )
    )

  private def deleteIngestRule(req: Request[IO], id: UUID): IO[Response[IO]] =
    admin(req)(s =>
      streams.deleteIngestRule(id).flatMap {
        case false => err(ErrorCode.RuleNotFound)
        case true => transform.reload *> audit(users, s, "ingest_rule.delete", Some(id.toString)) *> NoContent()
      }
    )

  private def postQuerySql(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      body[SqlQueryReq](req)(r =>
        if !StreamType.all.contains(r.streamType) then
          err(ErrorCode.QueryStreamTypeInvalid)
        else query(engine.sql(s.viewer, r))
      )
    )

  private def postQueryLogs(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => body[LogSearchReq](req)(r => query(engine.logs(s.viewer, r))))

  private def postQueryMetrics(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s => body[MetricQueryReq](req)(r => query(engine.metrics(s.viewer, r))))

  private def postTracesSearch(req: Request[IO]): IO[Response[IO]] =
    authed(req)(s =>
      body[TraceSearchReq](req) { r =>
        traceStreams(s, r.stream).flatMap(ids =>
          streams.searchTraces(r, ids, math.max(1, math.min(r.limit.getOrElse(100), 1000)))
        ).flatMap(Ok(_))
      }
    )

  private def getTracesServices(req: Request[IO]): IO[Response[IO]] =
    authed(req) { s =>
      val (start, end) = range(req)
      traceStreams(s, param(req, "stream")).flatMap(ids => streams.services(ids.map(_._1), start, end)).flatMap(Ok(_))
    }

  private def getServicesMap(req: Request[IO]): IO[Response[IO]] =
    authed(req) { s =>
      val (start, end) = range(req)
      query(engine.serviceMap(s.viewer, param(req, "stream").getOrElse("default"), start, end))
    }

  private def getServicesSeries(req: Request[IO]): IO[Response[IO]] =
    authed(req) { s =>
      val (start, end) = range(req)
      param(req, "service") match {
        case None => err(ErrorCode.ServiceRequired)
        case Some(svc) =>
          query(engine.serviceSeries(s.viewer, param(req, "stream").getOrElse("default"), svc, start, end))
      }
    }

  private def getTrace(req: Request[IO], id: String): IO[Response[IO]] =
    authed(req)(s => engine.trace(s.viewer, id).flatMap(_.fold(e => err(ErrorCode.TraceNotFound, e), Ok(_))))

  private object TypeVar {
    def unapply(s: String): Option[String] = Option.when(StreamType.all.contains(s))(s)
  }

  private val acl = engine.acl

  /** アラートのルールの閲覧権限（ホームの発生中のルールと履歴を、見られるものに絞る）。 */
  private val alertAccess = new AlertAccess(alerts, engine)

  /** 見られるストリームだけ（見られなければ 404）。 */
  private def withStream(s: AuthSession, t: String, name: String)(f: StreamRow => IO[Response[IO]]): IO[Response[IO]] =
    streams.find(t, name).flatMap {
      case None => err(ErrorCode.StreamNotFound)
      case Some(st) => acl.visible(s.viewer, t, name).ifM(f(st), err(ErrorCode.StreamNotFound))
    }

  private def visibleStreams(s: AuthSession, t: Option[String], q: Option[String]): IO[List[StreamDto]] =
    streams.list(t, q, cfg.retentionDays).flatMap(ss => acl.filterTyped(s.viewer, ss)(x => (x.streamType, x.name)))

  private def ruleOk(r: IngestRuleReq): Either[String, IngestRuleReq] = Transform.validate(r)

  private def traceStreams(s: AuthSession, name: Option[String]): IO[List[(java.util.UUID, String)]] =
    visibleStreams(s, Some(StreamType.Traces), None).map(_.filter(x => name.forall(_ == x.name)).map(x =>
      x.id -> x.name
    ))
}
