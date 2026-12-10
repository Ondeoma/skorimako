package skorimako.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import doobie.postgres.circe.jsonb.implicits.*
import io.circe.Json
import io.circe.syntax.*
import skorimako.shared.*

import java.time.{Instant, LocalDate}
import java.util.UUID

/** allowedGroups は閲覧できるグループ（空なら全員）、maxRowsPerMinute は取り込みの上限。 */
final case class StreamRow(id: UUID,
                           streamType: String,
                           name: String,
                           retentionDays: Option[Int],
                           allowedGroups: List[String] = Nil,
                           maxRowsPerMinute: Option[Int] = None)

/** tags は文字列の列ごとの値の一覧（種類が少ない列だけ。列 = 値 の条件で読まないファイルを決める）。 */
final case class FileRow(id: Long,
                         streamId: UUID,
                         key: String,
                         minTs: Long,
                         maxTs: Long,
                         rows: Long,
                         size: Long,
                         level: Int,
                         tags: Map[String, List[String]] = Map.empty)

/** 圧縮の束ね方（DB を使わない部分）。 */
object Compaction {
  val HourMicros = 3600000000L

  /**
   * ファイルをストリーム・時間ごとに束ね、まとめた結果が maxBytes・maxFiles を超えないところまでにする（古い順）。
   * 2 つに満たない束は捨てる。ファイルの多い束から並べる。
   */
  def groups(files: List[FileRow], maxBytes: Long, maxFiles: Int): List[List[FileRow]] =
    files.groupBy(f => (f.streamId, f.minTs / HourMicros)).values.toList
      .map { g =>
        g.sortBy(f => (f.minTs, f.id)).foldLeft((List.empty[FileRow], 0L)) { case ((acc, total), f) =>
          if acc.size >= maxFiles || total + f.size > maxBytes then (acc, total) else (f :: acc, total + f.size)
        }._1.reverse
      }
      .filter(_.size >= 2)
      .sortBy(g => -g.size)
}

/** 取り込んだファイルの登録の内容。 */
final case class NewFile(streamId: UUID,
                         key: String,
                         minTs: Long,
                         maxTs: Long,
                         rows: Long,
                         size: Long,
                         level: Int,
                         node: String,
                         tags: Map[String, List[String]] = Map.empty)

/** トレースの索引に足す内容（1回の書き出しの中のトレースごと）。 */
final case class TracePart(traceId: String,
                           minTs: Long,
                           maxTs: Long,
                           rootService: String,
                           rootName: String,
                           services: List[String],
                           spans: Int,
                           errors: Int)

/** ストリーム・列の型・データのファイル・トレースの索引・取り込みの量。 */
final class StreamStore(xa: Transactor[IO]) extends TxStore(xa) {

  /**
   * ファイルのタグ（jsonb）を全件展開する問い合わせ（ラベルの値・サービス名・メトリクスの送り元）の結果を、少しの間だけ覚える
   * （画面や Grafana が続けて呼ぶたびに data_file を全件走査しないように。新しい値は最長 StreamStore.TagCacheTtl 遅れて出る）.
   */
  private val tagCache = new java.util.concurrent.ConcurrentHashMap[Any, (Long, Any)]()

  private def cachedTags[A](key: Any)(load: IO[A]): IO[A] =
    IO.monotonic.map(_.toMillis).flatMap { now =>
      Option(tagCache.get(key)).filter(_._1 > now) match {
        case Some((_, v)) => IO.pure(v.asInstanceOf[A])
        case None =>
          load.flatTap(v =>
            IO {
              if tagCache.size > 1000 then tagCache.clear()
              tagCache.put(key, (now + StreamStore.TagCacheTtl.toMillis, v))
            }
          )
      }
    }

  private val dtoCols =
    fr"""s.id, s.name, s.stream_type, s.retention_days, s.doc_count, s.stored_bytes, s.file_count, s.min_ts, s.max_ts,
                             s.description, s.unit, s.metric_type, s.updated_at, s.allowed_groups, s.max_rows_per_minute"""

  private def toDto(defaultRetention: Int)(r: DtoRow) = {
    val (id, n, t, ret, dc, sb, fc, mi, ma, d, u, mt, up, ag, mr) = r
    StreamDto(id, n, t, ret.getOrElse(defaultRetention), dc, sb, fc, mi, ma, d, u, mt, up, ag, mr)
  }

  private type DtoRow = (
    UUID,
    String,
    String,
    Option[Int],
    Long,
    Long,
    Long,
    Option[Long],
    Option[Long],
    String,
    String,
    String,
    Instant,
    List[String],
    Option[Int]
  )

  private val rowCols = fr"id, stream_type, name, retention_days, allowed_groups, max_rows_per_minute"

  // ---------------------------------------------------------------- ストリーム

  /** なければ作る。 */
  def ensure(streamType: String, name: String): IO[StreamRow] = tx(
    sql"""insert into stream (id, stream_type, name) values (${UUID.randomUUID()}, $streamType, $name)
          on conflict (stream_type, name) do nothing""".update.run *>
      (fr"select" ++ rowCols ++ fr"from stream where stream_type = $streamType and name = $name").query[StreamRow].unique
  )

  /** いくつかのストリームをまとめて登録する（すでにあるものはそのまま。1 文で）。 */
  def ensureAll(streamType: String, names: List[String]): IO[Unit] =
    if names.isEmpty then IO.unit
    else
      tx(sql"""insert into stream (id, stream_type, name)
               select gen_random_uuid(), $streamType, n from unnest(${names.toArray}) n
               on conflict (stream_type, name) do nothing""".update.run.void)

  def find(streamType: String, name: String): IO[Option[StreamRow]] = tx((fr"select" ++ rowCols ++
    fr"from stream where stream_type = $streamType and name = $name").query[StreamRow].option)

  /** 名前の一覧のストリーム（あるものだけ。1 文で読む）。 */
  def findMany(streamType: String, names: List[String]): IO[List[StreamRow]] =
    if names.isEmpty then IO.pure(Nil)
    else
      tx((fr"select" ++ rowCols ++ fr"from stream where stream_type = $streamType and name = any(${names.toArray})")
        .query[StreamRow].to[List])

  def byId(id: UUID): IO[Option[StreamRow]] =
    tx((fr"select" ++ rowCols ++ fr"from stream where id = $id").query[StreamRow].option)

  def all: IO[List[StreamRow]] = tx((fr"select" ++ rowCols ++ fr"from stream").query[StreamRow].to[List])

  def names(streamType: String): IO[List[String]] =
    tx(sql"select name from stream where stream_type = $streamType order by name".query[String].to[List])

  def list(streamType: Option[String],
           q: Option[String],
           defaultRetention: Int,
           limit: Int = 5000): IO[List[StreamDto]] = tx {
    val where = List(
      streamType.map(t => fr"s.stream_type = $t"),
      q.map(_.trim).filter(_.nonEmpty).map(x => fr"s.name ilike ${"%" + x + "%"}")
    ).flatten
    (fr"select" ++ dtoCols ++ fr"from stream s" ++ Sql.whereAnd(where) ++
      fr"order by s.stream_type, s.name limit $limit")
      .query[DtoRow].map(toDto(defaultRetention)).to[List]
  }

  def dto(id: UUID, defaultRetention: Int): IO[Option[StreamDto]] =
    tx((fr"select" ++ dtoCols ++ fr"from stream s where s.id = $id").query[DtoRow].map(toDto(defaultRetention)).option)

  def update(id: UUID,
             retentionDays: Option[Option[Int]],
             description: Option[String],
             allowedGroups: Option[List[String]] = None,
             maxRows: Option[Option[Int]] = None): IO[Unit] = tx {
    val sets = List(
      retentionDays.map(r => fr"retention_days = $r"),
      description.map(d => fr"description = ${d.take(1000)}"),
      allowedGroups.map(g => fr"allowed_groups = ${g.toArray}"),
      maxRows.map(m => fr"max_rows_per_minute = $m")
    ).flatten
    if sets.isEmpty then ().pure[ConnectionIO]
    else (fr"update stream" ++ Sql.set(fr"updated_at = now()" :: sets) ++ fr"where id = $id").update.run.void
  }

  /** メトリクスの説明・単位・種類（取り込みのたびに最新にする。空なら変えない）。 */
  def setMetricMeta(id: UUID, description: String, unit: String, metricType: String): IO[Unit] = tx(
    sql"""update stream set description = case when $description <> '' then $description else description end,
            unit = case when $unit <> '' then $unit else unit end,
            metric_type = case when $metricType <> '' then $metricType else metric_type end
          where id = $id and (description <> $description or unit <> $unit or metric_type <> $metricType)""".update.run.void
  )

  /** ストリームを消す（ファイルのキーは object_trash に移し、片付けが S3 から消す）。移したファイルの数。 */
  def delete(id: UUID): IO[Int] = tx(
    for {
      n <- sql"""insert into object_trash (s3_key) select s3_key from data_file where stream_id = $id
                 on conflict do nothing""".update.run
      _ <- sql"delete from stream where id = $id".update.run
    } yield n
  )

  /** 消したストリームのファイルのキー（古いものから limit 個）。 */
  def trashed(limit: Int): IO[List[String]] =
    tx(sql"select s3_key from object_trash order by created_at limit $limit".query[String].to[List])

  /** S3 から消せたキーを object_trash から消す。 */
  def forgetTrash(keys: List[String]): IO[Unit] =
    if keys.isEmpty then IO.unit
    else tx(sql"delete from object_trash where s3_key = any(${keys.toArray})".update.run.void)

  /** keys のうち、今も使っている（削除の印のない）ファイルのキー。キャッシュの掃除に使う。 */
  def liveKeys(keys: List[String]): IO[Set[String]] =
    if keys.isEmpty then IO.pure(Set.empty)
    else
      tx(sql"select s3_key from data_file where s3_key = any(${keys.toArray}) and deleted_at is null".query[
        String
      ].to[Set])

  // ---------------------------------------------------------------- 列の型

  /** いくつかのストリームの列（ストリームの ID ごと。1 文で読む）。 */
  def fieldsOf(streamIds: List[UUID]): IO[Map[UUID, List[FieldDto]]] =
    if streamIds.isEmpty then IO.pure(Map.empty)
    else
      tx(sql"select stream_id, name, field_type from stream_field where stream_id = any(${streamIds.toArray}) order by name"
        .query[(UUID, String, String)].to[List]).map(_.groupMap(_._1)((_, n, t) => FieldDto(n, t)))

  def fields(streamId: UUID): IO[List[FieldDto]] = tx(
    sql"select name, field_type from stream_field where stream_id = $streamId order by name".query[FieldDto].to[List]
  )

  /**
   * 列の型を登録し、確定した型を返す（すでにあれば食い違いを広げる: 整数と小数は小数、ほかは文字列）。
   * ストリームの列の数が maxFields に達していれば、新しい列は登録しない（返す型にも入らない＝書き出さない）。
   */
  def mergeFields(streamId: UUID,
                  inferred: Map[String, String],
                  maxFields: Int = Int.MaxValue): IO[Map[String, String]] =
    if inferred.isEmpty then IO.pure(Map.empty)
    else
      tx {
        val ins = Update[(UUID, String, String)](
          """insert into stream_field (stream_id, name, field_type) values (?, ?, ?)
           on conflict (stream_id, name) do update set field_type =
             case when stream_field.field_type = excluded.field_type then stream_field.field_type
                  when stream_field.field_type in ('int64', 'float64') and excluded.field_type in ('int64', 'float64') then 'float64'
                  else 'utf8' end
           where stream_field.field_type <> excluded.field_type"""
        )
        for {
          existing <- sql"select name from stream_field where stream_id = $streamId".query[String].to[Set]
          (known, fresh) = inferred.toList.sortBy(_._1).partition((n, _) => existing.contains(n))
          kept = known ++ fresh.take(math.max(0, maxFields - existing.size))
          names = kept.map(_._1)
          _ <- ins.updateMany(kept.map((n, t) => (streamId, n, t)))
          types <-
            sql"select name, field_type from stream_field where stream_id = $streamId and name = any(${names.toArray})"
              .query[(String, String)].to[List]
        } yield types.toMap
      }

  // ---------------------------------------------------------------- ファイル

  /** 取り込んだファイルを登録し、ストリームの統計と取り込みの量を増やす。 */
  def addFile(f: NewFile, traces: List[TracePart]): IO[Unit] = tx(
    insertFile(f) *> bump(f.streamId, f.rows, f.size, 1, f.minTs, f.maxTs) *>
      sql"""insert into ingest_stat (day, stream_id, rows, bytes) values (${LocalDate.now()}, ${f.streamId}, ${f.rows}, ${f.size})
            on conflict (day, stream_id) do update set rows = ingest_stat.rows + excluded.rows, bytes = ingest_stat.bytes + excluded.bytes""".update.run *>
      upsertTraces(f.streamId, traces).void
  )

  private def insertFile(f: NewFile): ConnectionIO[Int] =
    sql"""insert into data_file (stream_id, s3_key, min_ts, max_ts, row_count, size_bytes, level, node, tags)
          values (${f.streamId}, ${f.key}, ${f.minTs}, ${f.maxTs}, ${f.rows}, ${f.size}, ${f.level}, ${f.node}, ${f.tags.asJson})""".update.run

  private def bump(id: UUID, rows: Long, size: Long, files: Long, minTs: Long, maxTs: Long): ConnectionIO[Int] =
    sql"""update stream set doc_count = doc_count + $rows, stored_bytes = stored_bytes + $size, file_count = file_count + $files,
            min_ts = least(coalesce(min_ts, $minTs), $minTs), max_ts = greatest(coalesce(max_ts, $maxTs), $maxTs), updated_at = now()
          where id = $id""".update.run

  private def fileRow(r: (Long, UUID, String, Long, Long, Long, Long, Int, Json)): FileRow =
    FileRow(r._1, r._2, r._3, r._4, r._5, r._6, r._7, r._8, r._9.as[Map[String, List[String]]].getOrElse(Map.empty))

  /** 時間の範囲に重なるファイル。 */
  def filesFor(streamIds: List[UUID], start: Long, end: Long): IO[List[FileRow]] =
    if streamIds.isEmpty then IO.pure(Nil)
    else
      tx(
        sql"""select id, stream_id, s3_key, min_ts, max_ts, row_count, size_bytes, level, tags from data_file
            where stream_id = any(${streamIds.toArray}) and deleted_at is null and max_ts >= $start and min_ts <= $end
            order by min_ts""".query[(Long, UUID, String, Long, Long, Long, Long, Int, Json)].map(fileRow).to[List]
      )

  /**
   * 圧縮の候補を、ファイルの多い束から limit 束まで選ぶ。束はストリーム・時間（1時間ごと）。
   *   - 終わった時間（その時間の終わりから closeGraceSeconds たった）: 小さいファイルが 2 つ以上あれば、すべてを 1 つにまとめる。
   *   - まだ続いている時間: 取り込んだままのファイル（レベル 0）が openMinFiles 個たまったら、それだけをまとめる
   *     （まとめた結果を、新しいファイルが来るたびにまとめ直さないように）。
   * 束は SQL で選ぶ（先頭の何件かだけを読んで束ねると、後ろのストリームの番が来ない）。
   */
  def compactionGroups(minAgeSeconds: Int,
                       maxBytes: Long,
                       limit: Int,
                       nowMicros: Long,
                       closeGraceSeconds: Int = 900,
                       openMinFiles: Int = 60,
                       maxFiles: Int = 1000): IO[List[List[FileRow]]] = {
    // 時間の番号（group by と同じ式にするため、定数は SQL に直接書く）
    val hour = Fragment.const(s"(min_ts / ${Compaction.HourMicros})")
    val closedBefore = (nowMicros - closeGraceSeconds.toLong * 1000000L) / Compaction.HourMicros // これより前の時間は終わっている
    val candidate =
      fr"deleted_at is null and size_bytes < $maxBytes and created_at < now() - make_interval(secs => $minAgeSeconds)"
    tx(
      (fr"with picked as (select stream_id," ++ hour ++ fr"as hour, bool_and(" ++ hour ++
        fr"< $closedBefore) as closed" ++
        fr"from data_file where" ++ candidate ++ fr"group by stream_id," ++ hour ++
        fr"having (bool_and(" ++ hour ++ fr"< $closedBefore) and count(*) >= 2)" ++
        fr"or count(*) filter (where level = 0) >= $openMinFiles" ++
        fr"order by count(*) desc limit $limit)" ++
        fr"""select f.id, f.stream_id, f.s3_key, f.min_ts, f.max_ts, f.row_count, f.size_bytes, f.level, f.tags
             from data_file f join picked p on p.stream_id = f.stream_id and p.hour =""" ++ hour ++
        fr"where (p.closed or f.level = 0) and" ++ candidate)
        .query[(Long, UUID, String, Long, Long, Long, Long, Int, Json)].map(fileRow).to[List]
    ).map(Compaction.groups(_, maxBytes, maxFiles))
  }

  /** 圧縮したファイルに置き換える（元のファイルには削除の印を付ける。すでに消えていたら何もしない）。 */
  def replaceFiles(old: List[FileRow], f: NewFile): IO[Boolean] = tx(
    sql"""update data_file set deleted_at = now() where id = any(${old.map(
        _.id
      ).toArray}) and deleted_at is null""".update.run.flatMap { n =>
      if n != old.size then FC.rollback.as(false)
      else
        insertFile(f) *> bump(
          f.streamId,
          f.rows - old.map(_.rows).sum,
          f.size - old.map(_.size).sum,
          1 - old.size,
          f.minTs,
          f.maxTs
        ).as(true)
    }
  )

  /** 保持期間を過ぎたファイルに削除の印を付け、統計を引く。古いトレースの索引も消す。 */
  def expire(defaultRetention: Int, nowMicros: Long): IO[Int] = tx(
    for {
      // 全ストリームの期限切れのファイルに 1 文で印を付け、ストリームの統計から引く（ストリームごとに文を流さない）
      gone <- sql"""with gone as (
                      update data_file f set deleted_at = now() from stream s
                      where f.stream_id = s.id and f.deleted_at is null
                        and f.max_ts < $nowMicros - coalesce(s.retention_days, $defaultRetention)::bigint * 86400000000
                      returning f.stream_id, f.row_count, f.size_bytes),
                    sums as (select stream_id, sum(row_count)::bigint r, sum(size_bytes)::bigint b, count(*)::bigint n
                             from gone group by stream_id)
                    update stream s set doc_count = greatest(0, s.doc_count - sums.r),
                      stored_bytes = greatest(0, s.stored_bytes - sums.b), file_count = greatest(0, s.file_count - sums.n)
                    from sums where s.id = sums.stream_id
                    returning s.id, sums.n""".query[(UUID, Long)].to[List]
      ids = gone.map(_._1).toArray
      // 最も古い時刻は、印を付けた後の残りから（同じ文の中では印を付ける前の行が見えるので、文を分ける）
      _ <- if ids.isEmpty then 0.pure[ConnectionIO]
      else
        sql"""update stream s set min_ts = (select min(min_ts) from data_file d where d.stream_id = s.id and d.deleted_at is null)
              where s.id = any($ids)""".update.run
      _ <- sql"""delete from trace_index t using stream s
                 where t.stream_id = s.id and t.max_ts < $nowMicros - coalesce(s.retention_days, $defaultRetention)::bigint * 86400000000"""
        .update.run
      _ <- sql"delete from ingest_stat where day < current_date - 400".update.run
    } yield gone.map(_._2).sum.toInt
  )

  /** 削除の印を付けてから graceSeconds たったファイル（S3 から消してから forget で行を消す）。 */
  def deletedFiles(graceSeconds: Int, limit: Int): IO[List[(Long, String)]] = tx(
    sql"""select id, s3_key from data_file where deleted_at is not null and deleted_at < now() - make_interval(secs => $graceSeconds)
          order by deleted_at limit $limit""".query[(Long, String)].to[List]
  )

  def forget(ids: List[Long]): IO[Unit] =
    if ids.isEmpty then IO.unit else tx(sql"delete from data_file where id = any(${ids.toArray})".update.run.void)

  /** 今日の取り込みの行数。 */
  def ingestedToday: IO[Long] =
    tx(sql"select coalesce(sum(rows), 0)::bigint from ingest_stat where day = ${LocalDate.now()}".query[Long].unique)

  // ---------------------------------------------------------------- トレースの索引

  private def upsertTraces(streamId: UUID, ts: List[TracePart]): ConnectionIO[Int] =
    if ts.isEmpty then 0.pure[ConnectionIO]
    else
      Update[(UUID, String, Long, Long, String, String, List[String], Int, Int)](
        """insert into trace_index (stream_id, trace_id, min_ts, max_ts, root_service, root_name, services, span_count, error_count)
         values (?, ?, ?, ?, ?, ?, ?, ?, ?)
         on conflict (stream_id, trace_id) do update set
           min_ts = least(trace_index.min_ts, excluded.min_ts), max_ts = greatest(trace_index.max_ts, excluded.max_ts),
           root_service = case when excluded.root_name <> '' then excluded.root_service else trace_index.root_service end,
           root_name = case when excluded.root_name <> '' then excluded.root_name else trace_index.root_name end,
           services = array(select distinct x from unnest(trace_index.services || excluded.services) x order by x),
           span_count = trace_index.span_count + excluded.span_count, error_count = trace_index.error_count + excluded.error_count"""
      ).updateMany(ts.map(t =>
        (streamId, t.traceId, t.minTs, t.maxTs, t.rootService, t.rootName, t.services, t.spans, t.errors)
      ))

  def searchTraces(r: TraceSearchReq, streamIds: List[(UUID, String)], limit: Int): IO[List[TraceSummaryDto]] =
    if streamIds.isEmpty then IO.pure(Nil)
    else
      tx {
        val names = streamIds.toMap
        val where = List(
          Some(fr"t.stream_id = any(${streamIds.map(_._1).toArray})"),
          Some(fr"t.min_ts >= ${r.start} and t.min_ts <= ${r.end}"),
          r.service.map(_.trim).filter(_.nonEmpty).map(s => fr"${s} = any(t.services)"),
          r.name.map(_.trim).filter(_.nonEmpty).map(n => fr"t.root_name ilike ${"%" + n + "%"}"),
          r.minDurationMs.filter(_ > 0).map(ms => fr"(t.max_ts - t.min_ts) >= ${(ms * 1000).toLong}"),
          Option.when(r.errorsOnly.contains(true))(fr"t.error_count > 0")
        ).flatten
        (fr"""select t.stream_id, t.trace_id, t.root_service, t.root_name, t.min_ts, t.max_ts - t.min_ts, t.span_count, t.error_count, t.services
            from trace_index t""" ++ Sql.whereAnd(where) ++ fr"order by t.min_ts desc limit $limit")
          .query[(UUID, String, String, String, Long, Long, Int, Int, List[String])]
          .map((sid, id, svc, n, st, d, sc, ec, ss) =>
            TraceSummaryDto(id, names.getOrElse(sid, ""), svc, n, st, d, sc, ec, ss)
          ).to[List]
      }

  /** 1 つのトレースの要約（ストリームとトレース ID で引く）。 */
  def traceSummary(streamId: UUID, traceId: String): IO[Option[TraceSummaryDto]] = tx(
    sql"""select trace_id, root_service, root_name, min_ts, max_ts - min_ts, span_count, error_count, services
          from trace_index where stream_id = $streamId and trace_id = $traceId"""
      .query[(String, String, String, Long, Long, Int, Int, List[String])]
      .map((id, svc, n, st, d, sc, ec, ss) => TraceSummaryDto(id, "", svc, n, st, d, sc, ec, ss)).option
  )

  /** トレース ID から、ストリームと時間の範囲。 */
  def findTrace(traceId: String): IO[List[(UUID, Long, Long)]] =
    tx(sql"select stream_id, min_ts, max_ts from trace_index where trace_id = $traceId".query[(
      UUID,
      Long,
      Long
    )].to[List])

  def services(streamIds: List[UUID], start: Long, end: Long): IO[List[ServiceDto]] =
    if streamIds.isEmpty then IO.pure(Nil)
    else
      tx(
        sql"""select s, count(*)::bigint, count(*) filter (where error_count > 0)::bigint
            from trace_index, unnest(services) s where stream_id = any(${streamIds.toArray}) and min_ts >= $start and min_ts <= $end
            group by s order by s limit 1000""".query[ServiceDto].to[List]
      )

  // ---------------------------------------------------------------- ノード

  /** 自分を登録する（30秒ごと）。 */
  def heartbeat(id: String, url: String): IO[Unit] = tx(
    sql"""insert into node (id, url, last_seen) values ($id, $url, now())
          on conflict (id) do update set url = excluded.url, last_seen = now()""".update.run *>
      sql"delete from node where last_seen < now() - interval '1 day'".update.run.void
  )

  /** 直近に動いていたほかのノード（id, url）。 */
  def peers(self: String): IO[List[(String, String)]] =
    tx(sql"select id, url from node where id <> $self and last_seen > now() - interval '90 seconds' order by id".query[(
      String,
      String
    )].to[List])

  def leaveNode(id: String): IO[Unit] = tx(sql"delete from node where id = $id".update.run.void)

  // ---------------------------------------------------------------- 取り込みの変換・上限

  def ingestRules: IO[List[IngestRuleDto]] = tx(
    sql"""select id, stream_type, stream, position, kind, field, pattern, replacement, ratio, enabled from ingest_rule
          order by stream_type, stream, position, created_at""".query[IngestRuleDto].to[List]
  )

  def createIngestRule(r: IngestRuleReq): IO[UUID] = {
    val id = UUID.randomUUID()
    tx(sql"""insert into ingest_rule (id, stream_type, stream, position, kind, field, pattern, replacement, ratio, enabled)
             values ($id, ${r.streamType}, ${r.stream}, ${r.position}, ${r.kind}, ${r.field}, ${r.pattern}, ${r.replacement}, ${r.ratio}, ${r.enabled})"""
      .update.run).as(id)
  }

  def updateIngestRule(id: UUID, r: IngestRuleReq): IO[Boolean] = tx(
    sql"""update ingest_rule set stream_type = ${r.streamType}, stream = ${r.stream}, position = ${r.position}, kind = ${r.kind}, field = ${r.field},
            pattern = ${r.pattern}, replacement = ${r.replacement}, ratio = ${r.ratio}, enabled = ${r.enabled} where id = $id""".update.run.map(
      _ > 0
    )
  )

  def deleteIngestRule(id: UUID): IO[Boolean] = tx(sql"delete from ingest_rule where id = $id".update.run.map(_ > 0))

  /** 取り込みの上限のあるストリーム（種類, 名前, 1分あたりの行）。 */
  def limits: IO[List[(String, String, Int)]] =
    tx(sql"select stream_type, name, max_rows_per_minute from stream where max_rows_per_minute is not null".query[(
      String,
      String,
      Int
    )].to[List])

  /** 閲覧を制限しているストリーム（種類, 名前, グループ）。 */
  def restricted: IO[List[(String, String, List[String])]] =
    tx(sql"select stream_type, name, allowed_groups from stream where cardinality(allowed_groups) > 0".query[(
      String,
      String,
      List[String]
    )].to[List])

  /**
   * ファイルに記録した値の一覧から、列の値（Prometheus のラベルの値の候補）。
   * hidden はその人が見られないストリーム（種類, 名前）。そのストリームのファイルの値は返さない。
   */
  def tagValues(streamType: String,
                column: String,
                limit: Int,
                hidden: List[(String, String)] = Nil): IO[List[String]] =
    cachedTags(("tagValues", streamType, column, limit, hidden.sorted))(tx(
      sql"""select distinct v from data_file f join stream s on s.id = f.stream_id, jsonb_array_elements_text(f.tags -> $column) v
            where s.stream_type = $streamType and f.deleted_at is null
              and (s.stream_type || '/' || s.name) <> all(${StreamStore.keys(hidden)})
            order by v limit $limit""".query[String].to[List]
    ))

  /** メトリクスごとの送り元のサービス（書き出したファイルの service_name のタグ）。メトリクスの画面で、どのサービスのものかを出す。 */
  def metricServices: IO[Map[String, List[String]]] = cachedTags("metricServices")(tx(
    sql"""select s.name, v from data_file f join stream s on s.id = f.stream_id, jsonb_array_elements_text(f.tags -> 'service_name') v
          where s.stream_type = ${StreamType.Metrics} and f.deleted_at is null group by s.name, v""".query[(
      String,
      String
    )].to[List]
  ).map(_.groupMap(_._1)(_._2).view.mapValues(_.sorted).toMap))

  /** 1つのストリームの列の値（書き出したファイルのタグ. 種類の少ない文字列の列だけ）. ダッシュボードの条件の値の候補に使う。 */
  def tagValuesOf(streamId: UUID, column: String, limit: Int): IO[List[String]] = tx(
    sql"""select distinct v from data_file f, jsonb_array_elements_text(f.tags -> $column) v
          where f.stream_id = $streamId and f.deleted_at is null order by v limit $limit""".query[String].to[List]
  )

  /**
   * データを送ってきたサービスの名前（ログ・メトリクス・トレースの書き出したファイルの service_name）。画面のサービスの絞り込みに使う。
   * hidden はその人が見られないストリーム（種類, 名前）。そのストリームにだけ出てくる名前は返さない。
   */
  def serviceNames(hidden: List[(String, String)] = Nil): IO[List[String]] =
    cachedTags(("serviceNames", hidden.sorted))(tx(
      sql"""select distinct v from data_file f join stream s on s.id = f.stream_id, jsonb_array_elements_text(f.tags -> 'service_name') v
            where f.deleted_at is null and s.stream_type <> 'rum'
              and (s.stream_type || '/' || s.name) <> all(${StreamStore.keys(hidden)})
            order by v limit 500""".query[String].to[List]
    ))

  /** その種類のすべてのストリームの列の名前（hidden のストリームの列は除く）。 */
  def fieldNames(streamType: String, hidden: List[(String, String)] = Nil): IO[List[String]] = tx(
    sql"""select distinct f.name from stream_field f join stream s on s.id = f.stream_id
          where s.stream_type = $streamType and (s.stream_type || '/' || s.name) <> all(${StreamStore.keys(hidden)})
          order by 1""".query[String].to[List]
  )
}

object StreamStore {

  /** タグの一覧（ラベルの値・サービス名）を覚えておく時間。 */
  val TagCacheTtl: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.FiniteDuration(30, "seconds")

  /** ストリーム（種類, 名前）を SQL で比べる形（種類/名前）に。 */
  def keys(xs: List[(String, String)]): Array[String] = xs.map((t, n) => s"$t/$n").toArray
}
