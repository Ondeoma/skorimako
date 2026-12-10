package skorimako.api

import cats.effect.*
import io.circe.Json
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString
import skorimako.core.*
import skorimako.db.*
import skorimako.engine.*
import skorimako.shared.*
import sbirds.shared.AppError

import fs2.Chunk

import java.io.ByteArrayInputStream
import java.util.zip.{GZIPInputStream, InflaterInputStream}

object IngestRoutes {
  private val Protobuf = MediaType.unsafeParse("application/x-protobuf")

  /**
   * OTLP の応答（protobuf なら空のメッセージ＝本文 0 バイト、JSON なら {}）。
   * 本文に Array[Byte] を渡すと circe の EntityEncoder で JSON の配列 [] になり、Collector が protobuf として読めないので、本文は付けない.
   */
  def otlpOk(json: Boolean): IO[Response[IO]] =
    if json then IO.pure(Response[IO](Status.Ok).withEntity(Json.obj()))
    else IO.pure(Response[IO](Status.Ok).withContentType(`Content-Type`(Protobuf)))

  /** 取り込めなかったときの応答（429・503 には Retry-After を付ける。送り手が待ってから再送する）。 */
  def rejected(e: AppError): IO[Response[IO]] =
    sbirds.http.Errors.respond(e).map(r =>
      if r.status == Status.TooManyRequests || r.status == Status.ServiceUnavailable then
        r.putHeaders("Retry-After" -> "5")
      else r
    )

  /** 圧縮率（展開後 ÷ 圧縮前）の上限。これを超えるものは観測データではなく、展開でメモリを使わせる本文として断る. */
  val MaxRatio: Long = 200

  /** 圧縮率の上限を当てない大きさ（小さな本文は、よく縮んでも断らない）. */
  val RatioFloor: Long = 1L << 20

  /** 最初に取る配列の大きさの目安（圧縮前の大きさの何倍まで）. */
  private val FirstFactor = 16L
  private val FirstMin = 64L * 1024

  /**
   * gzip・deflate の本文を展開する（展開後が max か、圧縮率の上限を超えたら Left）.
   * 末尾の ISIZE（展開後の大きさ）は送り手が自由に書けるので、最初の配列は「ISIZE・圧縮前の大きさの数倍・上限」の小さいほうにし、
   * 足りなければ倍々で広げる（数十バイトの本文で大きな配列を取らせない）. ISIZE は 4GiB で一周し、複数のメンバーをつないだ gzip では合わないので、目安にだけ使う.
   */
  def inflate(raw: Array[Byte], gzip: Boolean, max: Long): Either[String, Array[Byte]] =
    try {
      val in = if gzip then new GZIPInputStream(new ByteArrayInputStream(raw), 65536)
      else new InflaterInputStream(new ByteArrayInputStream(raw), new java.util.zip.Inflater(), 65536)
      val byRatio = math.max(RatioFloor, raw.length.toLong * MaxRatio)
      val cap = math.min(math.min(max, byRatio), Int.MaxValue - 8L)
      val hint =
        if gzip && raw.length >= 4 then
          (raw(raw.length - 4) & 0xff) | (raw(raw.length - 3) & 0xff) << 8 | (raw(raw.length - 2) & 0xff) << 16 |
            (raw(raw.length - 1) & 0xff).toLong << 24
        else raw.length.toLong * 4
      val first = math.min(math.min(hint, math.max(FirstMin, raw.length.toLong * FirstFactor)), cap)
      var out = new Array[Byte](math.max(1L, first).toInt)
      var total = 0
      var n = 0
      var tooLarge = false
      while {
        if total == out.length then {
          if total >= cap then tooLarge = in.read() >= 0
          else out = java.util.Arrays.copyOf(out, math.min(cap, math.max(total.toLong * 2, 1L)).toInt)
        }
        !tooLarge && { n = in.read(out, total, out.length - total); n > 0 }
      } do total += n
      in.close()
      if tooLarge then Left(if cap < max then "圧縮率が高すぎます（展開できる大きさを超えました）" else "展開した本文が大きすぎます")
      else Right(if total == out.length then out else java.util.Arrays.copyOf(out, total))
    } catch { case _: java.io.IOException => Left("圧縮された本文を展開できません") }
}

/**
 * 観測データの取り込み。
 *  - OTLP/HTTP: POST /v1/logs・/v1/metrics・/v1/traces（protobuf または JSON、gzip 可）。ストリームは stream-name ヘッダー（既定 default）
 *  - JSON: POST /api/ingest/{ストリーム}/_json（オブジェクトかその配列）・/_multi（NDJSON）
 *  - ブラウザ（RUM）: POST /rum/v1/{アプリのトークン}（/rum.js が送る。CORS）
 * 認証は ingest（または write）スコープの APIキー（Bearer、または Basic のパスワード）。RUM はアプリのトークン（公開の値なので、上限を小さくする）。
 */
final class IngestRoutes(ingest: IngestService, apps: AppStore, val sessions: SessionAuth, cfg: ApiConfig)
  extends RouteSupport {

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "v1" / "logs" => postV1Logs(req)
    case req @ POST -> Root / "v1" / "traces" => postV1Traces(req)
    case req @ POST -> Root / "v1" / "metrics" => postV1Metrics(req)
    case req @ POST -> Root / "api" / "ingest" / name / kind if kind == "_json" || kind == "_multi" =>
      postIngest(req, name, kind)
    case req @ OPTIONS -> Root / "rum" / "v1" / _ => optionsRumV1(req)
    case req @ POST -> Root / "rum" / "v1" / token => postRumV1(req, token)
  }

  private def postV1Logs(req: Request[IO]): IO[Response[IO]] =
    otlp(req, StreamType.Logs)((b, j, s, now) => Otlp.logs(b, j, s, now))

  private def postV1Traces(req: Request[IO]): IO[Response[IO]] =
    otlp(req, StreamType.Traces)((b, j, s, now) => Otlp.traces(b, j, s, now))

  private def postV1Metrics(req: Request[IO]): IO[Response[IO]] =
    otlp(req, StreamType.Metrics)((b, j, _, now) => Otlp.metrics(b, j, now))

  private def postIngest(req: Request[IO], name: String, kind: String): IO[Response[IO]] =
    ingestAuth(req) { s =>
      Names.stream(name) match {
        case Left(e) => err(ErrorCode.IngestPayloadInvalid, e)
        case Right(stream) =>
          parsed(req, cfg.maxInflatedBytes) { (b, now) =>
            val text = new String(b, java.nio.charset.StandardCharsets.UTF_8)
            if kind == "_multi" then JsonRows.ndjson(text, now, cfg.maxIngestRows)
            else
              io.circe.parser.parse(text).left.map(e => s"JSON として読めません: ${e.message}")
                .flatMap(JsonRows.logs(_, now, cfg.maxIngestRows))
          } { rows =>
            accept(ingest.ingestAs(s, StreamType.Logs, Batch(Map(stream -> rows))))(n =>
              Ok(Json.obj("accepted" -> Json.fromInt(n)))
            )
          }
      }
    }

  private def optionsRumV1(req: Request[IO]): IO[Response[IO]] =
    IO.pure(Response[IO](Status.NoContent).putHeaders(cors(req.headers.get(CIString("Origin")).map(_.head.value))*))

  /** RUM: トークンはページに埋め込む公開の値なので、本文・展開後・件数の上限を小さくし、列と値を絞る（JsonRows.rum）。 */
  private def postRumV1(req: Request[IO], token: String): IO[Response[IO]] = {
    val origin = req.headers.get(CIString("Origin")).map(_.head.value)
    apps.rumApp(token).flatMap {
      case None => err(ErrorCode.RumAppNotFound)
      case Some(app) if !originAllowed(app, origin) => err(ErrorCode.RumOriginNotAllowed)
      case Some(app) =>
        val ua = req.headers.get(CIString("User-Agent")).map(_.head.value).getOrElse("")
        parsed(req, cfg.maxRumInflatedBytes) { (b, now) =>
          io.circe.parser.parse(new String(b, java.nio.charset.StandardCharsets.UTF_8)).left.map(_ => "JSON として読めません")
            .flatMap(JsonRows.rum(_, app.name, ua, now, cfg.maxRumEvents))
        } { rows =>
          accept(ingest.ingest(StreamType.Rum, Batch(Map(app.stream -> rows))))(_ =>
            IO.pure(Response[IO](Status.NoContent))
          )
        }.map(_.putHeaders(cors(origin)*))
    }
  }

  /** 本文（gzip・deflate なら展開する。展開後の大きさにも上限）。 */
  def bytes(req: Request[IO], maxInflated: Long): IO[Either[String, Array[Byte]]] =
    // Array への collect は配列を倍々に作り直すので、Chunk に集めてから 1 回だけ配列にする（大きな配列の確保を減らし、GC を軽くする）
    req.body.compile.to(Chunk).map(_.toArray).flatMap { raw =>
      val enc = req.headers.get(CIString("Content-Encoding")).map(_.head.value.trim.toLowerCase).getOrElse("")
      if enc.isEmpty || enc == "identity" then IO.pure(Right(raw))
      else if enc != "gzip" && enc != "deflate" then IO.pure(Left(s"Content-Encoding $enc には対応していません（gzip・deflate）"))
      else IO.blocking(IngestRoutes.inflate(raw, enc == "gzip", maxInflated))
    }

  /** 本文を読み、parse で行にしてから f に渡す（読めなければ 400）。 */
  private def parsed[A](req: Request[IO], maxInflated: Long)(parse: (Array[Byte], Long) => Either[String, A])(
    f: A => IO[Response[IO]]): IO[Response[IO]] =
    bytes(req, maxInflated).flatMap {
      case Left(e) => err(ErrorCode.IngestPayloadInvalid, e)
      case Right(b) =>
        IO.realTime.map(_.toMicros).flatMap(now => IO(parse(b, now))).flatMap {
          case Left(e) => err(ErrorCode.IngestPayloadInvalid, e)
          case Right(a) => f(a)
        }
    }

  private def isJson(req: Request[IO]): Boolean =
    req.contentType.exists(ct => ct.mediaType.subType.contains("json"))

  private def streamName(req: Request[IO]): Either[String, String] =
    Names.stream(req.headers.get(
      CIString("stream-name")
    ).orElse(req.headers.get(CIString("X-Skorimako-Stream"))).map(_.head.value).getOrElse("default"))

  /** 取り込める人だけ。 */
  private def ingestAuth(req: Request[IO])(f: AuthSession => IO[Response[IO]]): IO[Response[IO]] =
    sessions.fromRequest(req).flatMap(s => ingest.authorize(s).fold(fail, f))

  /** 取り込みの結果。たまりすぎていたら 503（Retry-After を付ける。送り手が再送する）。 */
  private def accept(r: IO[Either[AppError, Int]])(ok: Int => IO[Response[IO]]): IO[Response[IO]] =
    r.flatMap {
      case Right(n) => ok(n)
      case Left(e) => IngestRoutes.rejected(e)
    }

  private def otlp(
    req: Request[IO],
    streamType: String)(parse: (Array[Byte], Boolean, String, Long) => Either[String, Batch]): IO[Response[IO]] =
    ingestAuth(req) { s =>
      streamName(req) match {
        case Left(e) => err(ErrorCode.IngestPayloadInvalid, e)
        case Right(stream) =>
          val json = isJson(req)
          parsed(req, cfg.maxInflatedBytes)((b, now) => parse(b, json, stream, now))(batch =>
            accept(ingest.ingestAs(s, streamType, batch))(_ => IngestRoutes.otlpOk(json))
          )
      }
    }

  private def cors(origin: Option[String]): List[Header.ToRaw] =
    List[Header.ToRaw](
      "Access-Control-Allow-Origin" -> origin.getOrElse("*"),
      "Access-Control-Allow-Methods" -> "POST, OPTIONS",
      "Access-Control-Allow-Headers" -> "Content-Type",
      "Access-Control-Max-Age" -> "86400",
      "Vary" -> "Origin"
    )

  private def originAllowed(app: RumAppDto, origin: Option[String]): Boolean =
    app.origins.isEmpty || app.origins.contains("*") ||
      origin.exists(o => app.origins.exists(_.stripSuffix("/").equalsIgnoreCase(o)))

}
