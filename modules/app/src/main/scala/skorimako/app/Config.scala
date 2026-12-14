package skorimako.app

import sbirds.http.Env.*
import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import skorimako.api.*
import sbirds.auth.OidcConfig
import sbirds.mail.SmtpConfig
import sbirds.net.NetGuard
import skorimako.engine.*
import skorimako.storage.S3Config

import java.nio.file.Paths
import scala.concurrent.duration.*

/** 設定は環境変数から読む。 */
object Config {

  /** エラーの集約（ERROR_*）。リポジトリ（spiwakawaka）の URL があれば、エラーコードの定義・コミットへのリンクを出す。 */
  private def errorConfig: ErrorConfig = {
    val d = ErrorConfig()
    def pairs(k: String): Map[String, String] =
      opt(k).toList.flatMap(_.split(',').toList).flatMap(_.split('=').toList match {
        case List(a, b) if a.trim.nonEmpty && b.trim.nonEmpty => Some(a.trim -> b.trim)
        case _ => None
      }).toMap
    ErrorConfig(
      enabled = !opt("ERROR_GROUPING").contains("false"),
      repoUrl = opt("ERROR_REPO_URL").map(_.stripSuffix("/")),
      codePath = opt("ERROR_CODE_PATH").getOrElse(d.codePath),
      codeRepos = d.codeRepos ++ pairs("ERROR_CODE_REPOS"),
      codePaths = d.codePaths ++ pairs("ERROR_CODE_PATHS"),
      defaultRef = opt("ERROR_REPO_BRANCH").getOrElse(d.defaultRef),
      repoToken = opt("ERROR_REPO_TOKEN"),
      spikeMin = int("ERROR_SPIKE_MIN").filter(_ > 0).getOrElse(d.spikeMin),
      spikeFactor = opt("ERROR_SPIKE_FACTOR").flatMap(_.toDoubleOption).filter(_ >= 1).getOrElse(d.spikeFactor)
    )
  }

  def load: IO[AppConfig] = IO.fromEither(
    (for {
      dbUrl <- required("DATABASE_URL")
      dbUser <- required("DATABASE_USER")
      dbPass <- required("DATABASE_PASSWORD")
      pub <- required("PUBLIC_URL")
      devLogin <- devLogin(pub)
      // 待ち受けるアドレス（HTTP と OTLP/gRPC. BIND_HOST. 既定 0.0.0.0. 開発用のログインのときは 127.0.0.1）
      bind <- bindHost(devLogin)
      oidc <- (opt("OIDC_ISSUER"), opt("OIDC_CLIENT_ID"), opt("OIDC_CLIENT_SECRET")) match {
        case (Some(_), Some(_), Some(_)) if devLogin =>
          Left("DEV_LOGIN（開発用のログイン）は OIDC と同時には使えません。本番では DEV_LOGIN を外してください")
        case (Some(i), Some(c), Some(s)) =>
          Right(Some(OidcConfig(
            i,
            c,
            s,
            s"${pub.stripSuffix("/")}/auth/callback",
            opt("OIDC_GROUPS_CLAIM").getOrElse("groups")
          )))
        case (None, None, None) if devLogin => Right(None)
        case _ => Left("OIDC_ISSUER・OIDC_CLIENT_ID・OIDC_CLIENT_SECRET を設定してください（開発中は DEV_LOGIN=true で省略できます）")
      }
      secret <- opt("APP_SECRET") match {
        case Some(s) => sbirds.auth.SecretBox.checkSecret(s)
        case None if devLogin => Right("skorimako-development-secret-0123456789")
        case None => Left("APP_SECRET（32文字以上の乱数）を設定してください")
      }
      _ <- Either.cond(
        opt("S3_ENDPOINT").isDefined || opt("STORAGE_DIR").isDefined,
        (),
        "S3_ENDPOINT（S3 互換ストレージ）か STORAGE_DIR（1台だけで動かすときのローカルのディレクトリ）を設定してください"
      )
      clients <- sbirds.oauth.OAuthClient.fromEnv()
      // RATE_LIMIT_AUTH・RATE_LIMIT_PUBLIC（IP ごとの1分あたりの回数. 0 で制限しない）・TRUSTED_PROXIES
      rate <- sbirds.http.RateLimitConfig.fromEnv()
      // 通知先へつなぐ決まり: 既定は社内のネットワークまで（loopback・リンクローカルは断る）. WEBHOOK_DENY_PRIVATE=true なら外だけ.
      // WEBHOOK_ALLOW（ホスト名・IP・CIDR のカンマ区切り）は、それに加えて許す相手（同じホストの stui など）
      hookPolicy <- NetGuard.Policy.allowList(
        list("WEBHOOK_ALLOW"),
        if enabled("WEBHOOK_DENY_PRIVATE") then NetGuard.Allow.PublicOnly else NetGuard.Allow.Private
      ).left.map(e => s"WEBHOOK_ALLOW: $e")
    } yield {
      val base = pub.stripSuffix("/")
      val dataDir = Paths.get(opt("DATA_DIR").getOrElse("data")).toAbsolutePath.normalize()
      val nodeId = opt("NODE_ID").getOrElse(java.net.InetAddress.getLocalHost.getHostName + "-" +
        java.util.UUID.randomUUID().toString.take(8))
      val flush = int("FLUSH_SECONDS").filter(_ > 0).getOrElse(10)
      val retention = int("RETENTION_DAYS").filter(_ > 0).getOrElse(30)
      val duck =
        DuckConfig(opt("DUCKDB_MEMORY").getOrElse("2GB"), int("DUCKDB_THREADS").getOrElse(4), dataDir.resolve("duck"))
      AppConfig(
        port = int("HTTP_PORT").getOrElse(8080),
        bindHost = bind,
        db = DbConfig(dbUrl, dbUser, dbPass, int("DATABASE_POOL_SIZE").getOrElse(10)),
        oidc = oidc,
        api = ApiConfig(
          adminGroups = opt("ADMIN_GROUPS").map(_.split(',').map(_.trim).filter(_.nonEmpty).toSet).getOrElse(Set.empty),
          cookieSecure = base.startsWith("https://"),
          publicUrl = base,
          devLogin = devLogin,
          timezone = opt("TIMEZONE").getOrElse(sbirds.http.TimeZones.Default),
          retentionDays = retention,
          flushSeconds = flush,
          maxIngestBytes = int("MAX_INGEST_MB").getOrElse(32).toLong * 1024 * 1024,
          webhookPolicy = hookPolicy,
          oauthClients = clients,
          rateLimit = rate,
          // RUM（だれでも送れる入口）の IP ごとの1分あたりの回数. 0 で制限しない
          rumPerMinute = int("RATE_LIMIT_RUM").filter(_ >= 0).getOrElse(RateLimit.DefaultRumPerMinute),
          // STUI_URL・STUI_CLIENT_ID・STUI_CLIENT_SECRET（STUI_INTERNAL_URL はサーバーから呼ぶ URL）
          stui = (opt("STUI_URL"), opt("STUI_CLIENT_ID"), opt("STUI_CLIENT_SECRET")).mapN((u, id, sec) =>
            sbirds.links.LinkConfig(
              "stui",
              u.stripSuffix("/"),
              opt("STUI_INTERNAL_URL").getOrElse(u).stripSuffix("/"),
              id,
              sec,
              "read write"
            )
          ),
          internalSecret = secret,
          grpcPort = int("GRPC_PORT").getOrElse(4317)
        ),
        staticDir = opt("STATIC_DIR"),
        s3 = opt("S3_ENDPOINT").map(ep =>
          S3Config(
            ep,
            opt("S3_REGION").getOrElse("us-east-1"),
            opt("S3_BUCKET").getOrElse("skorimako"),
            opt("S3_ACCESS_KEY").getOrElse(""),
            opt("S3_SECRET_KEY").getOrElse(""),
            !opt("S3_PATH_STYLE").contains("false"),
            opt("S3_PREFIX").getOrElse("")
          )
        ),
        storageDir = opt("STORAGE_DIR"),
        dataDir = dataDir,
        // アラートのメールの通知（SMTP）. 送り先を skereru にすれば skereru から送る
        smtp = opt("SMTP_HOST").map { h =>
          val tls = opt("SMTP_TLS").getOrElse("starttls").toLowerCase
          SmtpConfig(
            h,
            int("SMTP_PORT").getOrElse(if tls == "ssl" then 465 else if tls == "none" then 25 else 587),
            opt("SMTP_USER"),
            opt("SMTP_PASSWORD"),
            tls,
            opt("MAIL_FROM").getOrElse(s"skorimako@$h")
          )
        },
        appSecret = secret,
        nodeId = nodeId,
        ingest = IngestConfig(
          dataDir,
          nodeId,
          flush.seconds,
          int("FLUSH_ROWS").getOrElse(200000),
          int("MAX_BUFFERED_ROWS").getOrElse(2000000).toLong,
          enabled("WAL_SYNC"),
          maxBufferedBytes = int("MAX_BUFFERED_MB").filter(_ > 0).getOrElse(512).toLong * 1024 * 1024,
          maxStreamFields = int("MAX_STREAM_FIELDS").filter(_ > 0).getOrElse(1000)
        ),
        query = QueryConfig(
          dataDir.resolve("cache"),
          int("CACHE_MAX_GB").getOrElse(10).toLong << 30,
          int("QUERY_TIMEOUT_SECONDS").getOrElse(60).seconds,
          int("QUERY_CONCURRENCY").getOrElse(4),
          int("QUERY_PER_USER").getOrElse(2)
        ),
        duck = duck,
        maintenance =
          MaintenanceConfig(
            retention,
            compactParallel = int("COMPACT_PARALLEL").filter(_ > 0).getOrElse(3),
            compactMaxFiles = int("COMPACT_MAX_FILES").filter(_ >= 2).getOrElse(1000)
          ),
        nodeUrl = opt("NODE_URL").map(_.stripSuffix("/")),
        selfMonitor = !opt("SELF_MONITOR").contains("false"),
        errors = errorConfig
      )
    }).left.map(new IllegalArgumentException(_))
  )
}
