package skorimako.api

import sbirds.db.*
import cats.effect.*
import cats.effect.std.Queue
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import skorimako.core.*
import skorimako.db.*
import skorimako.engine.*
import skorimako.shared.*

import scala.concurrent.duration.*

/**
 * エラーの集約。取り込んだ行（変換の後）を待ち行列に入れるだけにして（取り込みの応答を遅くしない）、
 * Interval ごとに取り出してエラーを取り出し、種類ごとに足し合わせてから DB に書く。新しい種類・再発・急増は通知先に知らせる。
 *
 * トレースの例外は、同じトレースのエラーのログ（コード付きで、より詳しい）と重ならないよう、1 回分遅らせて、
 * その間に同じトレースの ID のエラーのログを見ていたら数えない。
 */
final class ErrorService private (store: ErrorStore,
                                  notifier: Notifier,
                                  cfg: ErrorConfig,
                                  publicUrl: String,
                                  stats: Stats,
                                  queue: Queue[IO, (String, Batch)],
                                  held: Ref[IO, Vector[ErrorOccurrence]],
                                  logTraces: Ref[IO, Map[String, Long]],
                                  setting: Ref[IO, (Long, ErrorNotifyDto)],
                                  rumNotices: Ref[IO, (Long, Int)]) {

  /** 取り込んだ行を渡す（待ち行列があふれていたら捨てて数える。取り込みは止めない）。 */
  def offer(streamType: String, batch: Batch): IO[Unit] =
    if !cfg.enabled || streamType == StreamType.Metrics || batch.rows.isEmpty then IO.unit
    else
      queue.tryOffer((streamType, batch)).flatMap(ok =>
        IO.whenA(!ok)(IO(stats.inc("skorimako_errors_dropped_batches_total")))
      )

  /** 待ち行列の中身をすべて処理する（テストからも呼ぶ）。処理した種類の数を返す。 */
  def tick: IO[Int] =
    for {
      batches <- queue.tryTakeN(None)
      found = batches.toVector.flatMap((t, b) => ErrorExtract(t, b.rows))
      (spans, others) = found.partition(_.source == ErrorSource.Span)
      now <- IO.realTime.map(_.toMillis)
      // エラーのログのトレースの ID を 5 分覚える
      _ <- logTraces.update(m =>
        (m.filter(_._2 > now - 300000L) ++ others.flatMap(_.traceId).map(_ -> now)).take(100000)
      )
      prev <- held.getAndSet(spans)
      seen <- logTraces.get
      spansNow = prev.filterNot(o => o.traceId.exists(seen.contains))
      all = others ++ spansNow
      _ = if all.nonEmpty then stats.inc("skorimako_errors_occurrences_total", Map.empty, all.size.toDouble)
      n <- ErrorAggregate(all).traverse(s => store.record(s).flatMap(r => notifyIfNeeded(s, r))).map(_.size)
    } yield n

  def loop: IO[Nothing] = Periodic.run(5.seconds, ErrorService.Interval, ErrorCode.ErrorAggregationFailed)(tick)

  // ---------------------------------------------------------------- 通知

  private def currentSetting: IO[ErrorNotifyDto] =
    IO.monotonic.flatMap { now =>
      setting.get.flatMap {
        (at, s) =>
          if at > 0 && now.toMillis - at < 30000 then IO.pure(s)
          else store.notifySetting.flatTap(x => setting.set((now.toMillis, x)))
      }
    }

  /** 設定を変えたらすぐ読み直す。 */
  def invalidate: IO[Unit] = setting.update((_, s) => (0L, s))

  /**
   * RUM（だれでも送れる入口）の「新しい種類」の通知を、1 時間に RumNewPerHour 件までにする（文言を変えて送り続けて、通知先にあふれさせない）。
   * 上限を超えたものは通知せず、数だけ数える（エラーの種類の記録はする）.
   */
  private def rumQuota(s: ErrorSummary, k: ErrorRules.Notice): IO[Boolean] =
    if k != ErrorRules.Notice.New || s.latest.source != ErrorSource.Rum then IO.pure(true)
    else
      IO.realTime.map(_.toHours).flatMap { hour =>
        rumNotices.modify { (h, n) =>
          val used = if h == hour then n else 0
          if used >= ErrorService.RumNewPerHour then ((hour, used), false) else ((hour, used + 1), true)
        }
      }.flatTap(ok => IO.whenA(!ok)(IO(stats.inc("skorimako_errors_notices_suppressed_total"))))

  private def notifyIfNeeded(s: ErrorSummary, r: ErrorRecorded): IO[Unit] =
    currentSetting.flatMap { st =>
      val kind =
        if r.inserted && st.notifyNew then Some(ErrorRules.Notice.New)
        else if r.regressed && st.notifyRegression then Some(ErrorRules.Notice.Regression)
        else if !r.inserted && st.notifySpike &&
          ErrorRules.spike(r.lastHour, r.previousDay, cfg.spikeMin, cfg.spikeFactor)
        then Some(ErrorRules.Notice.Spike)
        else None
      val target = st.destinationIds.nonEmpty && (st.services.isEmpty || st.services.contains(r.service))
      kind.filter(k =>
        target && ErrorRules.shouldNotify(k, r.status, None, 0L, st.intervalMinutes)
      ).filterA(rumQuota(s, _)).flatMap(_.traverse_ { k =>
        val (title, body) = ErrorService.content(k, s, r)
        store.enqueue(
          r.id,
          ErrorRules.kindName(k),
          title,
          body.noSpaces,
          st.destinationIds,
          st.intervalMinutes
        ).flatMap(n =>
          IO.whenA(n > 0)(IO(stats.inc("skorimako_errors_notices_total", Map("event" -> ErrorRules.kindName(k)))))
        )
      })
    }

  /** 送信待ちの行から、通知の中身を作り直す。 */
  def notice(d: ErrorDeliveryRow): Notice = {
    val b = io.circe.parser.parse(d.body).getOrElse(Json.obj()).hcursor
    val kind = d.event match {
      case "regression" => ErrorRules.Notice.Regression
      case "spike" => ErrorRules.Notice.Spike
      case _ => ErrorRules.Notice.New
    }
    val (icon, label) = ErrorRules.label(kind)
    val url = s"$publicUrl/errors/${d.groupId}"
    Notice(
      s"error.${d.event}",
      icon,
      label,
      d.title,
      b.get[String]("detail").getOrElse(""),
      b.get[String]("where").getOrElse(""),
      url,
      "詳しく見る",
      b.downField("webhook").focus.getOrElse(Json.obj()).deepMerge(Json.obj("url" -> url.asJson)),
      "エラー"
    )
  }

  def send(d: ErrorDeliveryRow): IO[OutboxResult] =
    notifier.send(NoticeTarget(d.id, d.destinationId, d.kind, d.url, d.urlEnc, d.secret, d.targetUserId), notice(d))

  def deliveryLoop: IO[Nothing] =
    Periodic.run(10.seconds, 5.seconds, ErrorCode.ErrorDeliveryFailed)(store.processDeliveries(50)(send))
}

object ErrorService {

  /** 待ち行列から取り出して書く間隔。 */
  val Interval: FiniteDuration = 5.seconds

  /** 待ち行列に置ける取り込みの回数（あふれたら捨てる）。 */
  val QueueSize = 5000

  /** RUM の「新しい種類」の通知の、1 時間あたりの上限（ノードごと）。 */
  val RumNewPerHour = 10

  def create(store: ErrorStore,
             notifier: Notifier,
             cfg: ErrorConfig,
             publicUrl: String,
             stats: Stats): IO[ErrorService] =
    for {
      q <- Queue.bounded[IO, (String, Batch)](QueueSize)
      h <- Ref.of[IO, Vector[ErrorOccurrence]](Vector.empty)
      t <- Ref.of[IO, Map[String, Long]](Map.empty)
      s <- Ref.of[IO, (Long, ErrorNotifyDto)]((0L, ErrorNotifyDto(Nil, true, true, true, 60, Nil)))
      rn <- Ref.of[IO, (Long, Int)]((0L, 0))
    } yield new ErrorService(store, notifier, cfg, publicUrl.stripSuffix("/"), stats, q, h, t, s, rn)

  /** 通知の見出しと本文（本文は detail・where・Webhook の JSON。送るときに Notice に戻す）。 */
  def content(kind: ErrorRules.Notice, s: ErrorSummary, r: ErrorRecorded): (String, Json) = {
    val o = s.latest
    val env = if o.environment.isEmpty then "" else s"（${o.environment}）"
    val what = List(o.code, Option(o.exceptionType).filter(_.nonEmpty)).flatten.mkString("・")
    val ver = if ErrorVersion.unknown(o.version) then "版が不明" else s"版 ${o.version}"
    val detail = kind match {
      case ErrorRules.Notice.New => s"${o.service}$env で新しい種類のエラーが出ました（$ver）"
      case ErrorRules.Notice.Regression => s"${o.service}$env で、対応済みにしたエラーが再び出ました（$ver）"
      case ErrorRules.Notice.Spike =>
        s"${o.service}$env でエラーが増えています（今の 1 時間で ${r.lastHour} 回。それまでの 1 時間あたり ${AlertLogic.fmt(r.previousDay / 24.0)} 回）"
    }
    val where = List(what, ErrorFingerprint.culprit(o)).filter(_.nonEmpty).mkString(" / ")
    val webhook = Json.obj(
      "event" -> s"error.${ErrorRules.kindName(kind)}".asJson,
      "error" -> Json.obj(
        "id" -> r.id.asJson,
        "service" -> o.service.asJson,
        "environment" -> o.environment.asJson,
        "code" -> o.code.asJson,
        "exceptionType" -> o.exceptionType.asJson,
        "title" -> r.title.asJson,
        "culprit" -> ErrorFingerprint.culprit(o).asJson,
        "version" -> o.version.asJson,
        "lastHour" -> r.lastHour.asJson
      ),
      "message" -> detail.asJson,
      "at" -> java.time.Instant.now().asJson
    )
    (r.title.take(150), Json.obj("detail" -> detail.asJson, "where" -> where.asJson, "webhook" -> webhook))
  }
}
