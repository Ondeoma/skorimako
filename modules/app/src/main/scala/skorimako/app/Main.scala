package skorimako.app

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import org.http4s.*
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import sbirds.http.ServerTls.buildWithTls
import skorimako.api.*
import sbirds.auth.{OidcClient, OidcConfig}
import skorimako.auth.SecretBox
import skorimako.db.*
import skorimako.engine.*
import skorimako.core.ErrorCode
import sbirds.http.{Errors, Health, Spa, UserEventRoutes, UserReconciler}
import sbirds.net.NetGuard
import skorimako.storage.{LocalObjectStore, ObjectStore, S3Config, S3ObjectStore}

import java.nio.file.Paths
import scala.concurrent.duration.*

final case class AppConfig(port: Int,
                           bindHost: com.comcast.ip4s.Host,
                           db: DbConfig,
                           oidc: Option[OidcConfig],
                           api: ApiConfig,
                           staticDir: Option[String],
                           s3: Option[S3Config],
                           storageDir: Option[String],
                           dataDir: java.nio.file.Path,
                           smtp: Option[sbirds.mail.SmtpConfig],
                           appSecret: String,
                           nodeId: String,
                           ingest: IngestConfig,
                           query: QueryConfig,
                           duck: DuckConfig,
                           maintenance: MaintenanceConfig,
                           nodeUrl: Option[String],
                           selfMonitor: Boolean,
                           errors: ErrorConfig)

object Main extends IOApp.Simple {

  private given org.typelevel.log4cats.LoggerFactory[IO] = org.typelevel.log4cats.slf4j.Slf4jFactory.create[IO]

  def run: IO[Unit] =
    for {
      _ <- IO(java.security.Security.setProperty("networkaddress.cache.ttl", "30"))
      cfg <- Config.load
      n <- Database.migrateWithRetry(cfg.db)
      _ <- sbirds.observe.Log.println(s"[skorimako] database migrated ($n migration(s) applied); node ${cfg.nodeId}")
      _ <- (for {
        // skorimako は観測の受け口なので、SQL ごとのトレースは残さない
        xa <- Database.transactor(cfg.db, telemetry = false)
        http <- EmberClientBuilder.default[IO].withTimeout(30.seconds).build
        // 利用者が決めた宛先（アラートの通知先）へ送るクライアント. 確かめた IP にそのままつなぐ（loopback・メタデータには届かない）
        hookHttp <- NetGuard.client(cfg.api.webhookPolicy)
        users = new UserStore(xa)
        streams = new StreamStore(xa)
        box = SecretBox(cfg.appSecret, sbirds.auth.SecretBox.previous(sys.env.get("APP_SECRET_PREVIOUS")))
        alerts = new AlertStore(xa, DestinationSecrets.shownUrl(box))
        apps = new AppStore(xa)
        lock = new JobLock(xa, cfg.nodeId)
        oidc <- Resource.eval(cfg.oidc.traverse(OidcClient.create(_, http)))
        objects <- objectStore(cfg)
        stats = new Stats
        acl <- Resource.eval(Acl.create(streams))
        transform <- Resource.eval(Transform.create(streams))
        // 落ちたときに残った DuckDB の一時ファイルを片付ける（自分のノードの DATA_DIR だけ。DuckDB を使い始める前に）
        _ <- Resource.eval(IO.blocking(Duck.cleanStale(cfg.duck)).flatMap(n =>
          IO.whenA(n > 0)(sbirds.observe.Log.println(s"[skorimako] removed $n stale DuckDB temp file(s)"))
        ))
        engine <- Resource.eval(QueryEngine.create(streams, objects, cfg.duck, cfg.query, acl, stats))
        // 止めるときは、たまっている行を書き出してから
        ingester <- Resource.make(Ingester.create(cfg.ingest, cfg.duck, streams, objects, stats))(_.shutdown)
        peers = new PeerRoutes(ingester, streams, http, cfg.nodeId, cfg.nodeUrl, cfg.api.internalSecret)
        _ <- Resource.eval(engine.setLive(peers.live))
        _ <- peers.heartbeat
        maint = new Maintenance(
          streams,
          objects,
          engine,
          cfg.duck,
          cfg.maintenance,
          lock,
          cfg.nodeId,
          cfg.dataDir.resolve("tmp")
        )
        // MCP の OAuth（sruru が resource を指定されて出した JWT）. リソースの URL は sruru のアプリの「MCP のリソースの URL」と同じ値
        mcpResource = cfg.api.publicUrl.stripSuffix("/") + "/mcp"
        sess = new SessionAuth(users, cfg.api, oidc.map(new sbirds.auth.McpAccessTokens(_, mcpResource)))
        idpEvents = new IdpUserEvents(users)
        stuiCli = new StuiLink(
          cfg.api.stui,
          new sbirds.links.IntegrationTokenStore(xa),
          http,
          box,
          id => users.find(id).map(_.exists(_.active))
        )
        pushStore = new sbirds.push.PushStore(xa, Some(box))
        push <- Resource.eval(PushService.create(
          pushStore,
          http,
          cfg.api.publicUrl,
          r => IO(stats.inc("skorimako_push_sent_total", Map("result" -> r)))
        ))
        alertSvc = new AlertService(
          alerts,
          engine,
          hookHttp,
          box,
          cfg.api,
          stuiCli,
          stats,
          push,
          cfg.smtp.map(new sbirds.mail.SmtpMailer(_)),
          // 時刻が来たときの評価は、ルールを作った人の今の権限で（同時実行の枠は利用者ごとに数えない）
          id => sess.sessionFor(id).map(_.map(_.viewer.copy(key = None)))
        )
        // エラーの集約: 取り込んだ行を待ち行列に入れ、裏で種類ごとにまとめる
        errorStore = new ErrorStore(xa)
        errorSvc <-
          Resource.eval(ErrorService.create(errorStore, alertSvc.notifier, cfg.errors, cfg.api.publicUrl, stats))
        errorLinks <- Resource.eval(ErrorLinks.create(cfg.errors, http))
        ingest = new IngestService(ingester, transform, acl, errorSvc.offer)
        selfMon = new SelfMonitor(ingest, stats, apps, streams, lock, cfg.nodeId)
        _ <- Resource.eval(startupNotes(cfg))
        _ <- Resource.eval(IO.whenA(cfg.selfMonitor)(selfMon.ensureDashboard.handleErrorWith(e =>
          sbirds.observe.Log.report(ErrorCode.SelfDashboardFailed, e.toString, e)
        )))
        loops = List[IO[Unit]](
          ingester.loop,
          alertSvc.loop,
          alertSvc.deliveryLoop,
          errorSvc.loop,
          errorSvc.deliveryLoop,
          maint.compactLoop,
          maint.retentionLoop,
          maint.purgeLoop,
          maint.cacheLoop,
          purgeLoop(users, alerts, lock),
          // 保存した秘密の値を今の形にする（平文の受信 Webhook の URL を暗号化し、前の形式・前の鍵の値を書き直す. 1 回だけ）
          DestinationSecrets.run(xa, lock, box),
          errorPurgeLoop(errorStore, lock, cfg.api.retentionDays),
          transform.loop,
          // 保存した連携のトークンが、連携を始めた利用者のものかを確かめる（別のアカウントで許可されたものを消す）
          stuiCli.link.fold(IO.never)(l => sbirds.links.LinkAccountCheck.run(List(l), l.store.subOf(_), Some(lock)))
        ) ++ Option.when(cfg.selfMonitor)(selfMon.loop).toList :+
          // IdP（sruru）との 1 日 1 回の照らし合わせ（知らせの取りこぼしの保険. OIDC を使うときだけ）
          UserReconciler.optional(oidc, http, lock, idpEvents)(users.oidcSubs)
        _ <- loops.traverse_(_.background)
        ingestRoutes = new IngestRoutes(ingest, apps, sess, cfg.api)
        _ <- if cfg.api.grpcPort > 0 then
          GrpcIngest.resource(cfg.bindHost.toString, cfg.api.grpcPort, ingest, sess, cfg.api.maxIngestBytes.toInt)
        else Resource.unit[IO]
        rest =
          Health.routes(Database.isPrimary(xa), s"ok ${cfg.nodeId}", errorDetail = false) <+>
            // IdP（sruru）からの利用者の変更の知らせ（署名付きの JWT で確かめる. Cookie を使わないので CSRF の対象外）
            UserEventRoutes.optional(oidc, idpEvents) <+>
            new AuthRoutes(oidc, users, sess, cfg.api).routes <+>
            new UserRoutes(users, sess).routes <+>
            new AgentRoutes(xa, users, sess).routes <+>
            ingestRoutes.routes <+>
            new PromRoutes(ingest, engine, streams, sess, cfg.api).routes <+>
            new DataRoutes(streams, alerts, engine, ingester, transform, users, sess, cfg.api).routes <+>
            new AlertRoutes(alerts, alertSvc, users, box, sess, acl).routes <+>
            new ErrorRoutes(errorStore, errorSvc, errorLinks, users, alerts, sess, acl).routes <+>
            new AppRoutes(apps, streams, users, sess).routes <+>
            new OAuthRoutes(new sbirds.oauth.OAuthKeyStore(xa, revokeOnReuse = true), users, sess, cfg.api).routes <+>
            new StuiRoutes(stuiCli, cfg.api.publicUrl, sess, users).routes <+>
            new LinkRoutes(streams, alertSvc.access, apps, acl, sess, cfg.api).routes <+>
            new PushRoutes(pushStore, push.publicKey, sess).routes <+>
            peers.routes
        mcpOAuth = cfg.oidc.map(o =>
          sbirds.mcp.McpServer.OAuthResource(mcpResource, o.issuer, List("skorimako:read", "skorimako:write"))
        )
        app = rest <+> new McpRoutes(rest, sess, cfg.api.publicUrl, mcpOAuth).routes
        all = cfg.staticDir.fold(app)(d => app <+> spa(d, sess.appNames))
        _ <- EmberServerBuilder.default[IO]
          .withHost(cfg.bindHost)
          .withPort(Port.fromInt(cfg.port).getOrElse(port"8080"))
          .withShutdownTimeout(5.seconds)
          .withMaxHeaderSize(64 * 1024)
          .withHttpApp(Errors.handle(
            Guards(RateLimit(all, cfg.api.rateLimit, rumPerMinute = cfg.api.rumPerMinute), cfg.api).orNotFound,
            ErrorCode.Unexpected
          ))
          // HTTP_TLS_CERT_FILE・HTTP_TLS_KEY_FILE があれば TLS で待ち受ける（sbirds-lib の ServerTls. 無ければ build と同じ）
          .buildWithTls
        _ <- Resource.eval(sbirds.observe.Log.println(s"[skorimako] listening on :${cfg.port} (${cfg.api.publicUrl})"))
      } yield ()).useForever
    } yield ()

  private def objectStore(cfg: AppConfig): Resource[IO, ObjectStore] = cfg.s3 match {
    case Some(c) => S3ObjectStore.resource(c).evalTap(_.ensureBucket).widen[ObjectStore]
    case None =>
      val dir = Paths.get(cfg.storageDir.getOrElse("storage")).toAbsolutePath.normalize()
      Resource.eval(sbirds.observe.Log.println(
        s"[skorimako] WARNING: S3_ENDPOINT が未設定のため、データを $dir に置きます（1台だけの構成。冗長化には S3 互換ストレージが必要です）"
      )
        .as(new LocalObjectStore(dir)))
  }

  private def startupNotes(cfg: AppConfig): IO[Unit] =
    IO.whenA(
      cfg.oidc.isEmpty
    )(sbirds.observe.Log.println("[skorimako] WARNING: OIDC が未設定です。開発用のログイン（DEV_LOGIN）を使います。本番では使わないでください"))

  /** 期限切れのセッション・古い監査ログ・アラートの履歴と送信の記録を消す（1ノードだけ）。 */
  private def purgeLoop(users: UserStore, alerts: AlertStore, lock: JobLock): IO[Unit] =
    Periodic.run(10.minutes, 1.hour, ErrorCode.PurgeFailed)(lock.exclusive("purge", 50.minutes)(
      IO.realTimeInstant.flatMap(users.purgeExpired) *> users.purgeAudit(730).void *> alerts.purgeEvents(180).void *>
        alerts.purgeDeliveries(30).void
    ))

  /** 保持期間（RETENTION_DAYS）を過ぎたエラーの集約を消す（1ノードだけ）。 */
  private def errorPurgeLoop(store: ErrorStore, lock: JobLock, days: Int): IO[Unit] =
    Periodic.run(
      15.minutes,
      1.hour,
      ErrorCode.ErrorPurgeFailed
    )(lock.exclusive("error-purge", 50.minutes)(store.purge(days).void))

  /** ビルド済みの画面の配信。存在しないパスは index.html（SPA）。/rum.js はほかのサイトから読み込まれる。 */
  private def spa(dir: String, names: Request[IO] => IO[Map[String, String]]): HttpRoutes[IO] =
    Spa.routes(
      dir,
      Spa.startsWith("api", "auth", "mcp", "v1", "rum/", "oauth", "internal"),
      Errors.respond(ErrorCode.PageNotFound),
      (req, r) =>
        if req.pathInfo.renderString == "/rum.js" then
          r.putHeaders(
            "Cache-Control" -> "public, max-age=3600",
            "Access-Control-Allow-Origin" -> "*",
            "Cross-Origin-Resource-Policy" -> "cross-origin"
          )
        else r,
      names
    )
}
