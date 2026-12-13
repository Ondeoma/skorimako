package skorimako.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import skorimako.core.*
import skorimako.shared.*

import java.time.Instant
import java.util.UUID

/** エラーの種類（DB の行）。 */
final case class ErrorGroupRow(id: UUID,
                               service: String,
                               environment: String,
                               source: String,
                               streamType: String,
                               stream: String,
                               errorCode: Option[String],
                               exceptionType: String,
                               title: String,
                               culprit: String,
                               status: String,
                               firstSeen: Instant,
                               lastSeen: Instant,
                               count: Long,
                               firstVersion: String,
                               lastVersion: String,
                               regressedAt: Option[Instant],
                               regressionCount: Int) {
  def toDto(rangeCount: Long, spark: List[Long]): ErrorGroupDto = ErrorGroupDto(
    id,
    service,
    environment,
    source,
    streamType,
    stream,
    errorCode,
    exceptionType,
    title,
    culprit,
    status,
    firstSeen,
    lastSeen,
    count,
    rangeCount,
    spark,
    firstVersion,
    lastVersion,
    regressedAt,
    regressionCount
  )
}

/** 代表のメッセージ・スタックトレースと、状態を変えた人など（詳細だけに出すもの）。 */
final case class ErrorExtraRow(message: String,
                               stacktrace: String,
                               frames: List[String],
                               statusById: Option[UUID],
                               statusByName: Option[String],
                               statusByAvatar: Option[String],
                               statusAt: Option[Instant],
                               resolvedVersions: List[String])

/** 一覧の絞り込み。sort は count（期間の回数の多い順）・recent（最後に見た順）・new（初めて見た順）。 */
final case class ErrorFilter(service: Option[String] = None,
                             environment: Option[String] = None,
                             status: Option[String] = None,
                             q: Option[String] = None,
                             sort: String = "count",
                             limit: Int = 100)

/** 1 つの種類を書いた結果。lastHour・previousDay は急増の判定に使う（今の 1 時間・その前の 24 時間の回数）。 */
final case class ErrorRecorded(id: UUID,
                               inserted: Boolean,
                               regressed: Boolean,
                               status: String,
                               service: String,
                               title: String,
                               lastHour: Long,
                               previousDay: Long)

/** 送信待ちのエラーの通知。 */
final case class ErrorDeliveryRow(id: UUID,
                                  attempts: Int,
                                  kind: String,
                                  url: String,
                                  secret: Option[String],
                                  targetUserId: Option[UUID],
                                  groupId: UUID,
                                  event: String,
                                  title: String,
                                  body: String,
                                  destinationId: UUID,
                                  urlEnc: Option[String])

/** エラーの集約の保存（種類・時間ごとの回数・版ごとの回数・例・通知）。 */
final class ErrorStore(xa: Transactor[IO]) extends TxStore(xa) {

  /** 種類ごとに残す例の数。 */
  val MaxSamples = 20

  private def instant(us: Long): Instant =
    Instant.ofEpochSecond(Math.floorDiv(us, 1000000L), Math.floorMod(us, 1000000L) * 1000L)
  private def micros(i: Instant): Long = i.getEpochSecond * 1000000L + i.getNano / 1000

  private val groupCols =
    fr"""g.id, g.service, g.environment, g.source, g.stream_type, g.stream, g.error_code, g.exception_type, g.title, g.culprit,
    g.status, g.first_seen, g.last_seen, g.count, g.first_version, g.last_version, g.regressed_at, g.regression_count"""

  // ---------------------------------------------------------------- 書き込み

  /** まとめた発生を書く（1 つの種類を 1 つのトランザクションで。ほかのノードと同じ種類を同時に書いても足し合わさる）。 */
  def record(s: ErrorSummary): IO[ErrorRecorded] = tx {
    val f = s.first
    val l = s.latest
    val newId = UUID.randomUUID()
    for {
      ins <-
        sql"""insert into error_group (id, fingerprint, service, environment, source, stream_type, stream, error_code,
                 exception_type, title, culprit, frames, message, stacktrace, first_seen, last_seen, count, first_version, last_version)
               values ($newId, ${s.fingerprint}, ${f.service}, ${f.environment}, ${f.source}, ${f.streamType}, ${f.stream}, ${f.code},
                 ${f.exceptionType}, ${f.title}, ${ErrorFingerprint.culprit(
            f
          )}, ${f.frames}, ${l.message}, ${l.stacktrace},
                 ${instant(f.ts)}, ${instant(l.ts)}, ${s.count}, ${f.version}, ${l.version})
               on conflict (fingerprint) do nothing returning id""".query[UUID].option
      res <- ins match {
        case Some(id) => (id, true, false, ErrorStatus.Open, f.title).pure[ConnectionIO]
        case None => existing(s)
      }
      (id, inserted, regressed, status, title) = res
      _ <- Update[(UUID, Instant, Long)](
        """insert into error_hourly (group_id, hour, count) values (?, ?, ?)
           on conflict (group_id, hour) do update set count = error_hourly.count + excluded.count"""
      ).updateMany(s.hourly.toList.map((h, n) => (id, instant(h), n)))
      _ <- Update[(UUID, String, Long, Instant, Instant)](
        """insert into error_version (group_id, version, count, first_seen, last_seen) values (?, ?, ?, ?, ?)
           on conflict (group_id, version) do update set count = error_version.count + excluded.count,
             first_seen = least(error_version.first_seen, excluded.first_seen), last_seen = greatest(error_version.last_seen, excluded.last_seen)"""
      ).updateMany(s.versions.toList.map((v, c) => (id, v, c.count, instant(c.firstTs), instant(c.lastTs))))
      _ <- Update[(UUID, Instant, String, String, String, Option[String], Option[String])](
        "insert into error_sample (group_id, at, source, version, message, trace_id, span_id) values (?, ?, ?, ?, ?, ?, ?)"
      ).updateMany(s.samples.map(o => (id, instant(o.ts), o.source, o.version, o.message, o.traceId, o.spanId)))
      _ <- sql"""delete from error_sample where group_id = $id and id not in
                 (select id from error_sample where group_id = $id order by at desc, id desc limit $MaxSamples)""".update.run
      counts <- sql"""select coalesce(sum(count) filter (where hour >= date_trunc('hour', now())), 0)::bigint,
                        coalesce(sum(count) filter (where hour < date_trunc('hour', now())
                          and hour >= date_trunc('hour', now()) - interval '24 hours'), 0)::bigint
                      from error_hourly where group_id = $id""".query[(Long, Long)].unique
    } yield ErrorRecorded(id, inserted, regressed, status, f.service, title, counts._1, counts._2)
  }

  /** 既にある種類に足す。対応済みの種類が新しい版（または版が分からない発生が対応済みの後）で出たら、未対応に戻す（再発）。 */
  private def existing(s: ErrorSummary): ConnectionIO[(UUID, Boolean, Boolean, String, String)] =
    sql"""select id, status, status_at, resolved_versions, last_seen, title from error_group where fingerprint = ${s.fingerprint} for update"""
      .query[(UUID, String, Option[Instant], List[String], Instant, String)].unique.flatMap {
        (id, status, statusAt, resolvedVersions, lastSeen, title) =>
          val regressed = ErrorRules.regressed(
            status,
            statusAt.map(micros),
            resolvedVersions.toSet,
            s.versions.toList.map((v, c) => (c.lastTs, v))
          )
          val l = s.latest
          val newer = micros(lastSeen) <= l.ts
          val sets = List(
            fr"count = count + ${s.count}",
            fr"last_seen = greatest(last_seen, ${instant(l.ts)})",
            fr"first_seen = least(first_seen, ${instant(s.first.ts)})"
          ) ++
            (if newer then
               List(
                 fr"last_version = ${l.version}",
                 fr"message = ${l.message}",
                 fr"stacktrace = ${l.stacktrace}"
               )
             else Nil) ++
            (if regressed then
               List(
                 fr"status = ${ErrorStatus.Open}",
                 fr"regressed_at = now()",
                 fr"regression_count = regression_count + 1",
                 fr"status_at = now()",
                 fr"status_by = null"
               )
             else Nil)
          (fr"update error_group" ++ Sql.set(sets) ++ fr"where id = $id").update.run.as(
            (id, false, regressed, if regressed then ErrorStatus.Open else status, title)
          )
      }

  /**
   * 通知の送信待ちを作る。前の通知から intervalMinutes たっていない（新しい種類は、既に知らせた）なら作らない（ほかのノードと重ならないよう、
   * last_notified_at の更新に成功したときだけ）。作った数を返す。
   */
  def enqueue(groupId: UUID,
              event: String,
              title: String,
              body: String,
              destinations: List[UUID],
              intervalMinutes: Int): IO[Int] =
    if destinations.isEmpty then IO.pure(0)
    else
      tx {
        val due =
          if event == "new" then fr"last_notified_at is null"
          else fr"(last_notified_at is null or last_notified_at <= now() - make_interval(mins => $intervalMinutes))"
        (fr"update error_group set last_notified_at = now() where id = $groupId and" ++ due).update.run.flatMap {
          case 0 => 0.pure[ConnectionIO]
          case _ =>
            sql"select id from alert_destination where id = any(${destinations.toArray})".query[UUID].to[List].flatMap(
              ds =>
                Update[(UUID, UUID, UUID, String, String, String)](
                  "insert into error_delivery (id, group_id, destination_id, event, title, body) values (?, ?, ?, ?, ?, ?)"
                ).updateMany(ds.map(d => (UUID.randomUUID(), groupId, d, event, title, body)))
            )
        }
      }

  /** 状態を変える。対応済みにするときは、それまでに見た版を覚える（その版での発生は再発にしない）。 */
  def setStatus(id: UUID, status: String, by: UUID): IO[Boolean] = tx {
    val versions =
      if status == ErrorStatus.Resolved then
        fr"array(select version from error_version where group_id = $id order by version)"
      else fr"'{}'::text[]"
    (fr"update error_group set status = $status, status_by = $by, status_at = now(), resolved_versions =" ++ versions ++
      fr"where id = $id").update.run.map(_ > 0)
  }

  // ---------------------------------------------------------------- 読み取り

  /** 見られないストリーム（種類, 名前）の種類を除く条件。 */
  private def notHidden(hidden: List[(String, String)]): List[Fragment] =
    hidden.map((t, n) => fr"not (g.stream_type = $t and g.stream = $n)")

  private def filters(f: ErrorFilter, hidden: List[(String, String)]): List[Fragment] =
    f.service.map(s => fr"g.service = $s").toList ++
      f.environment.map(e => fr"g.environment = $e").toList ++
      f.status.map(s => fr"g.status = $s").toList ++
      f.q.map(q =>
        fr"(g.title ilike ${Sql.like(q)} or g.exception_type ilike ${Sql.like(q)} or coalesce(g.error_code, '') ilike ${Sql.like(q)} or g.culprit ilike ${Sql.like(q)})"
      ).toList ++
      notHidden(hidden)

  /** 区切りの長さ（秒。1 時間以上で、期間を buckets 個ほどに分ける）。 */
  def bucketSeconds(start: Instant, end: Instant, buckets: Int = 24): Long = {
    val secs = math.max(3600L, end.getEpochSecond - start.getEpochSecond)
    math.max(3600L, ((secs + buckets - 1) / buckets + 3599) / 3600 * 3600)
  }

  private def hourFloor(i: Instant): Instant = Instant.ofEpochSecond(Math.floorDiv(i.getEpochSecond, 3600L) * 3600L)

  /** 区切りごとの回数（ids の種類ごと）。 */
  private def buckets(ids: List[UUID],
                      start: Instant,
                      end: Instant,
                      bucket: Long): ConnectionIO[Map[UUID, Map[Long, Long]]] =
    if ids.isEmpty then Map.empty.pure[ConnectionIO]
    else {
      val s = hourFloor(start)
      sql"""select group_id, floor(extract(epoch from hour - $s) / $bucket)::bigint, sum(count)::bigint from error_hourly
            where group_id = any(${ids.toArray}) and hour >= $s and hour < $end group by 1, 2"""
        .query[(UUID, Long, Long)].to[List].map(_.groupMap(_._1)(r => r._2 -> r._3).view.mapValues(_.toMap).toMap)
    }

  private def nBuckets(start: Instant, end: Instant, bucket: Long): Int =
    math.max(1, ((end.getEpochSecond - hourFloor(start).getEpochSecond + bucket - 1) / bucket).toInt)

  /** 期間に出た種類の一覧（期間の回数と、区切りごとの回数付き）。 */
  def list(f: ErrorFilter, hidden: List[(String, String)], start: Instant, end: Instant): IO[List[ErrorGroupDto]] = tx {
    val s = hourFloor(start)
    val order = f.sort match {
      case "recent" => fr"g.last_seen desc"
      case "new" => fr"g.first_seen desc"
      case _ => fr"h.n desc, g.last_seen desc"
    }
    val bucket = bucketSeconds(start, end)
    for {
      rows <-
      (fr"with h as (select group_id, sum(count)::bigint as n from error_hourly where hour >= $s and hour < $end group by group_id)" ++
        fr"select" ++ groupCols ++ fr", h.n from error_group g join h on h.group_id = g.id" ++
        Sql.whereAnd(filters(f, hidden)) ++ fr"order by" ++ order ++ fr"limit ${f.limit}")
        .query[(ErrorGroupRow, Long)].to[List]
      bs <- buckets(rows.map(_._1.id), start, end, bucket)
    } yield {
      val n = nBuckets(start, end, bucket)
      rows.map((g, c) => g.toDto(c, List.tabulate(n)(i => bs.get(g.id).flatMap(_.get(i.toLong)).getOrElse(0L))))
    }
  }

  def group(id: UUID): IO[Option[ErrorGroupRow]] =
    tx((fr"select" ++ groupCols ++ fr"from error_group g where g.id = $id").query[ErrorGroupRow].option)

  /** 詳細（代表のメッセージ・版ごとの回数・区切りごとの回数・例）。 */
  def detail(id: UUID, start: Instant, end: Instant)
    : IO[Option[(
      ErrorGroupRow,
      ErrorExtraRow,
      Long,
      List[BucketDto],
      Int,
      List[ErrorVersionRow],
      List[ErrorSampleDto]
    )]] =
    tx {
      (fr"select" ++ groupCols ++
        fr""", g.message, g.stacktrace, g.frames, u.id, u.name, u.avatar_url, g.status_at, g.resolved_versions
       from error_group g left join app_user u on u.id = g.status_by where g.id = $id""").query[(
        ErrorGroupRow,
        ErrorExtraRow
      )].option
        .flatMap {
          case None => None.pure[ConnectionIO]
          case Some((g, x)) =>
            val bucket = bucketSeconds(start, end, 60)
            val s = hourFloor(start)
            for {
              bs <- buckets(List(id), start, end, bucket)
              vs <- sql"""select version, count, first_seen, last_seen from error_version where group_id = $id
                          order by last_seen desc limit 50""".query[ErrorVersionRow].to[List]
              ss <- sql"""select at, source, version, message, trace_id, span_id from error_sample where group_id = $id
                          order by at desc, id desc limit $MaxSamples""".query[ErrorSampleDto].to[List]
            } yield {
              val m = bs.getOrElse(id, Map.empty)
              val n = nBuckets(start, end, bucket)
              val hourly =
                List.tabulate(n)(i => BucketDto(micros(s) + i * bucket * 1000000L, m.getOrElse(i.toLong, 0L)))
              Some((g, x, m.values.sum, hourly, bucket.toInt, vs, ss))
            }
        }
    }

  /** 絞り込みの候補（見られる種類のサービス・環境）。 */
  def facets(hidden: List[(String, String)]): IO[ErrorFacetsDto] = tx(
    (fr"select distinct g.service, g.environment from error_group g" ++ Sql.whereAnd(notHidden(hidden)))
      .query[(String, String)].to[List].map(xs =>
        ErrorFacetsDto(xs.map(_._1).distinct.sorted, xs.map(_._2).filter(_.nonEmpty).distinct.sorted)
      )
  )

  // ---------------------------------------------------------------- 通知の設定・送信

  def notifySetting: IO[ErrorNotifyDto] = tx(
    sql"""select destination_ids, notify_new, notify_regression, notify_spike, interval_minutes, services
          from error_notify_setting where id = 1""".query[(
      List[UUID],
      Boolean,
      Boolean,
      Boolean,
      Int,
      List[String]
    )].option
      .map(_.fold(ErrorNotifyDto(Nil, true, true, true, 60, Nil))((d, n, r, s, i, sv) =>
        ErrorNotifyDto(d, n, r, s, i, sv)
      ))
  )

  def saveNotifySetting(n: ErrorNotifyDto, by: UUID): IO[Unit] = tx(
    sql"""insert into error_notify_setting (id, destination_ids, notify_new, notify_regression, notify_spike, interval_minutes, services, updated_by, updated_at)
          values (1, ${n.destinationIds.toArray}, ${n.notifyNew}, ${n.notifyRegression}, ${n.notifySpike}, ${n.intervalMinutes}, ${n.services}, $by, now())
          on conflict (id) do update set destination_ids = excluded.destination_ids, notify_new = excluded.notify_new,
            notify_regression = excluded.notify_regression, notify_spike = excluded.notify_spike,
            interval_minutes = excluded.interval_minutes, services = excluded.services, updated_by = excluded.updated_by,
            updated_at = now()""".update.run.void
  )

  /** 送信待ちを取り出して送り、結果を記録する（アラートの送信待ちと同じ再試行）。 */
  def processDeliveries(limit: Int)(send: ErrorDeliveryRow => IO[OutboxResult]): IO[Int] =
    processEach(
      sql"""select d.id, d.attempts, x.kind, coalesce(x.url, ''), x.secret, x.target_user_id, d.group_id, d.event, d.title, d.body,
                   x.id, x.url_enc
            from error_delivery d join alert_destination x on x.id = d.destination_id
            where d.status = 'pending' and d.next_at <= now() order by d.next_at limit $limit for update of d skip locked"""
        .query[ErrorDeliveryRow].to[List]
    )(send) {
      (d, res) =>
        res match {
          case OutboxResult.Sent =>
            sql"update error_delivery set status = 'sent', attempts = attempts + 1, sent_at = now(), last_error = null where id = ${d.id}".update.run
          case OutboxResult.Skip(r) =>
            sql"update error_delivery set status = 'skipped', attempts = attempts + 1, last_error = $r where id = ${d.id}".update.run
          case OutboxResult.Retry(e) =>
            if d.attempts + 1 >= 8 then
              sql"update error_delivery set status = 'failed', attempts = attempts + 1, last_error = $e where id = ${d.id}".update.run
            else {
              val secs = Outbox.backoffSeconds(d.attempts)
              sql"""update error_delivery set attempts = attempts + 1, last_error = $e, next_at = now() + make_interval(secs => $secs)
                  where id = ${d.id}""".update.run
            }
        }
    }

  def deliveries(limit: Int): IO[List[ErrorDeliveryDto]] = tx(
    sql"""select d.id, x.name, d.group_id, d.event, d.title, d.status, d.attempts, d.last_error, d.created_at, d.sent_at
          from error_delivery d join alert_destination x on x.id = d.destination_id order by d.created_at desc limit $limit"""
      .query[ErrorDeliveryDto].to[List]
  )

  // ---------------------------------------------------------------- 保持期間

  /** 保持期間（日）を過ぎた回数・版・例と、その間に出ていない種類を消す。送信の記録は 30 日。 */
  def purge(days: Int): IO[Int] = tx(
    for {
      a <- sql"delete from error_hourly where hour < now() - make_interval(days => $days)".update.run
      b <- sql"delete from error_sample where at < now() - make_interval(days => $days)".update.run
      v <- sql"delete from error_version where last_seen < now() - make_interval(days => $days)".update.run
      c <- sql"delete from error_group where last_seen < now() - make_interval(days => $days)".update.run
      _ <-
        sql"delete from error_delivery where status <> 'pending' and created_at < now() - interval '30 days'".update.run
    } yield a + b + v + c
  )
}

/** 版ごとの回数（DB の行）。 */
final case class ErrorVersionRow(version: String, count: Long, firstSeen: Instant, lastSeen: Instant)
