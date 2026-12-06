package skorimako.api

import cats.effect.*
import sbirds.observe.{Log, Telemetry}

/**
 * 開発用の送り手: sbirds-lib の Telemetry・Log.report（各サービスと同じ仕組み）で、エラーのログとスパンの例外を OTLP で送る。
 * 使い方（API キーは ingest スコープ）:
 * {{{
 * OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost:8101 OTEL_EXPORTER_OTLP_HEADERS="Authorization=Bearer <APIキー>" \
 *   sbt "api/Test/runMain skorimako.api.ErrorSmoke <版> [回数]"
 * }}}
 * 版（service.version）は Telemetry.resource の引数（各サービスでは jar の Implementation-Version か APP_VERSION）。
 */
object ErrorSmoke extends IOApp {

  Telemetry.prepare()

  /** 試験用のエラーコード（サービス名 smoke）。 */
  enum SmokeCode(val code: String, val status: Int, val message: String) extends sbirds.shared.ErrorCode {
    case OrderFailed extends SmokeCode("SMOKE-9101", 500, "注文の確定に失敗しました")
  }

  private def lookup(id: Int): Int =
    if id >= 0 then throw new IllegalStateException(s"order $id not found (user 5f0c3f0e-1d2b-4c3a-9e8f-0123456789ab)")
    else id

  private def checkout(id: Int): IO[Int] = IO(lookup(id))

  /** logback の root に OpenTelemetry の appender を付ける（各サービスでは logback.xml に書いてある）。 */
  private def attachAppender(): Unit = {
    val ctx = org.slf4j.LoggerFactory.getILoggerFactory.asInstanceOf[ch.qos.logback.classic.LoggerContext]
    val a = new io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender()
    a.setContext(ctx)
    a.setName("OTEL")
    a.setCaptureExperimentalAttributes(true)
    a.start()
    val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    root.setLevel(ch.qos.logback.classic.Level.INFO)
    root.addAppender(a)
  }

  def run(args: List[String]): IO[ExitCode] = {
    val version = args.headOption.getOrElse("dev")
    val n = args.lift(1).flatMap(_.toIntOption).getOrElse(3)
    IO(attachAppender()) *> Telemetry.resource("smoke", version, runtime).use { _ =>
      (1 to n).toList.foldLeft(IO.unit) { (acc, i) =>
        acc *>
          // 各サービスの Errors.respond と同じ: コード付きの 1 行と例外（スパンの中なのでトレースの ID が付く）
          Telemetry.span("order.checkout", "order.id" -> i.toString)(
            checkout(i).onError(e => Log.report(SmokeCode.OrderFailed, s"order $i (POST /api/orders/{id})", e))
          ).attempt.void *>
          // コードのない例外（スパンの例外のイベントだけ）
          Telemetry.span(
            "stock.sync"
          )(IO.raiseError[Unit](new java.io.IOException(s"stock server refused (attempt $i)")))
            .attempt.void
      } *> Log.error("payment gateway timeout after 3000 ms") *>
        IO.sleep(scala.concurrent.duration.DurationInt(2).seconds)
    }.as(ExitCode.Success)
  }
}
