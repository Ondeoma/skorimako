package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import io.circe.Json
import io.circe.syntax.*
import org.http4s.*
import org.http4s.circe.CirceEntityCodec.*
import org.http4s.dsl.Http4sDsl
import org.http4s.headers.Authorization
import skorimako.core.*
import skorimako.shared.*
import sbirds.http.Errors
import sbirds.mcp.{McpCaller, McpServer}

/**
 * MCP（Model Context Protocol）のサーバー。POST /mcp に JSON-RPC を送る（Streamable HTTP。応答は JSON、SSE は使わない）。
 * 認証は APIキー（Bearer）か、sruru が MCP 用に出したアクセストークン（OAuth）。各ツールは REST API をそのキーで内部から呼ぶので、権限・スコープ・監査は REST API と同じになる。
 *
 * @param oauth Claude Code などに OAuth（sruru）で使わせるとき、リソースのメタデータと 401 の場所の知らせを出す.
 */
final class McpRoutes(api: HttpRoutes[IO],
                      sessions: SessionAuth,
                      publicUrl: String,
                      oauth: Option[McpServer.OAuthResource] = None)
  extends Http4sDsl[IO] {

  private val tools = new McpTools(publicUrl.stripSuffix("/")).all

  // JSON-RPC の枠（認証・振り分け・GET・DELETE /mcp の 405）は sbirds.mcp.McpServer。POST /mcp は全体の時間の上限を掛けてから枠へ渡す
  lazy val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case req @ POST -> Root / "mcp" => postMcp(req)
    case GET -> Root / "api" / "endpoints" => getEndpoints()
  } <+> frame

  private lazy val frame: HttpRoutes[IO] = McpServer.routes(host)

  /**
   * 枠に渡す前に、本文を 1 度だけ読んで何度でも読み直せる形にする（tools/call の数を枠より先に数えるため。読むのは認証のあと）。
   * 要求の全体に時間の上限を掛ける。
   */
  private def postMcp(req: Request[IO]): IO[Response[IO]] =
    req.body.compile.to(Chunk).memoize.flatMap { body =>
      frame.run(req.withBodyStream(Stream.eval(body).flatMap(Stream.chunk))).getOrElseF(NotFound()).timeoutTo(
        McpRoutes.Timeout,
        ServiceUnavailable(McpServer.rpcFail(
          Json.Null,
          -32000,
          s"時間内（${McpRoutes.Timeout.toSeconds}秒）に終わりませんでした"
        ))
      )
    }

  private def getEndpoints(): IO[Response[IO]] =
    Ok(ApiCatalog.all.map(e =>
      Json.obj("method" -> e.method.asJson, "path" -> e.path.asJson, "description" -> e.description.asJson)
    ))

  // ------------------------------------------------------------------ JSON-RPC の枠に渡すもの

  /** キーの持ち主と、この要求（バッチ）の tools/call が多すぎるか。 */
  private final case class Who(session: AuthSession, tooManyCalls: Boolean)

  private def isToolCall(msg: Json): Boolean = msg.hcursor.get[String]("method").contains("tools/call")

  /** ツールの実行（検索など重い処理）は、1 回の要求で MaxBatchCalls 件まで。バッチ全体の上限（50 件）と読めない本文は枠が先に断る。 */
  private def tooManyCalls(req: Request[IO]): IO[Boolean] =
    req.as[Json].attempt.map(_.toOption.flatMap(_.asArray).exists(batch =>
      batch.size <= MaxBatch && batch.count(isToolCall) > McpRoutes.MaxBatchCalls
    ))

  private val MaxBatch = 50

  private type Caller = McpCaller

  private lazy val host = new McpServer.Host[Who, Caller] {
    val settings = McpServer.Settings(
      "skorimako",
      toolFailed = ErrorCode.McpToolFailed,
      maxBatch = MaxBatch,
      batchTooLarge = n => s"バッチは${n}件までです",
      readOnlyDenied = "参照専用の APIキーでは変更できません",
      hideDenied = false,
      oauth = oauth
    )
    val tools = McpRoutes.this.tools
    def session(req: Request[IO], auth: Authorization) =
      sessions.fromRequest(Request[IO](Method.GET, Uri.unsafeFromString("/mcp")).putHeaders(auth)).flatMap {
        case Some(s) if s.canRead => tooManyCalls(req).map(many => Some(Who(s, many)))
        case other => IO.pure(other.map(Who(_, tooManyCalls = false)))
      }
    def unauthorized = Errors.respond(ErrorCode.McpApiKeyRequired)
    // 取り込み専用のキーでは使えない
    override def refuse(w: Who) =
      if !w.session.canRead then Some(Errors.respond(ErrorCode.ApiKeyIngestOnly))
      else if w.tooManyCalls then
        Some(BadRequest(McpServer.rpcFail(
          Json.Null,
          McpServer.InvalidRequest,
          s"バッチの tools/call は${McpRoutes.MaxBatchCalls}件までです"
        )))
      else None
    // MCP 経由の印は要求の属性で渡す（ヘッダーだと外からも付けられる）
    def context(req: Request[IO], auth: Authorization, w: Who) =
      new McpCaller(
        api,
        auth,
        build = (m, u, b) => McpCaller.jsonRequest(m, u, b).withAttribute(SessionAuth.McpCall, ())
      )
    def canWrite(w: Who) = w.session.canWrite
    // エージェント専用アカウント（キーはいつも参照のみ）には、変更するツールを一覧にも出さない
    override def hidesDenied(w: Who) = w.session.isAgent
    def instructions(w: Who) =
      "skorimako（ログ・メトリクス・トレース・フロントエンドの観測データの基盤）を調べるツールです。" +
        "list_streams でデータの入れ物を、get_stream_schema で列を確かめ、search_logs・query_metrics・search_traces・get_trace で調べます。" +
        "集計は query_sql（DuckDB の SQL）で自由に書けます。アラートの状態は list_alerts・list_alert_events。" +
        "本番で起きているエラーは、まず list_errors（例外の種類ごとのまとめ）で見て、get_error でスタックトレース・版・関連するトレースを調べます。" +
        "専用のツールがない操作は list_api_endpoints で REST API を調べ、call_api で行えます。権限はこの APIキーの持ち主と同じです。"
  }
}

object McpRoutes {

  def at(i: java.time.Instant): String =
    i.atZone(java.time.ZoneId.systemDefault()).toLocalDateTime.toString.replace('T', ' ').take(19)

  def ver(v: String): String = if ErrorVersion.unknown(v) then "（不明）" else v

  /** エラーの種類の詳細を、エージェントが読みやすい文にする（スタックトレースは 60 行まで）。 */
  def errorText(d: ErrorDetailDto): String = {
    val g = d.group
    val stack = d.stacktrace.linesIterator.take(60).mkString("\n")
    List(
      s"# ${g.title}",
      s"id: ${g.id}",
      s"状態: ${ErrorStatus.label(g.status)}" + d.statusBy.map(u => s"（${u.name}）").getOrElse("") +
        g.regressedAt.map(r => s"・最後の再発 ${at(r)}（${g.regressionCount}回）").getOrElse(""),
      s"サービス: ${g.service}" + (if g.environment.isEmpty then "" else s"（環境 ${g.environment}）") +
        s"・見つけたところ: ${ErrorSource.label(g.source)}（${g.streamType}/${g.stream}）",
      s"エラーコード: ${g.errorCode.getOrElse("なし")}" + d.codeUrl.map(u => s"（定義: $u）").getOrElse(""),
      s"例外の型: ${if g.exceptionType.isEmpty then "なし" else g.exceptionType}",
      s"場所: ${if g.culprit.isEmpty then "不明" else g.culprit}",
      s"回数: 期間 ${g.rangeCount}・全体 ${g.count}。初めて ${at(g.firstSeen)}（版 ${ver(g.firstVersion)}）・最後 ${at(g.lastSeen)}（版 ${ver(g.lastVersion)}）",
      "",
      "## 版ごとの回数",
      d.versions.map(v =>
        s"- ${ver(v.version)}: ${v.count}回（${at(v.firstSeen)}〜${at(v.lastSeen)}）" +
          v.commitUrl.map(u => s" $u").getOrElse("")
      ).mkString("\n"),
      "",
      "## 代表のメッセージ",
      d.message.take(2000),
      "",
      "## スタックトレース",
      if stack.isEmpty then "（なし）" else stack,
      "",
      "## 鍵に使ったフレーム",
      if d.frames.isEmpty then "（なし。メッセージで分けています）" else d.frames.mkString("\n"),
      "",
      "## 例（新しい順）",
      d.samples.take(10).map(x =>
        s"- ${at(x.at)} 版 ${ver(x.version)}" + x.traceId.map(t => s" trace_id=$t").getOrElse("") +
          s": ${x.message.linesIterator.nextOption().getOrElse("").take(300)}"
      ).mkString("\n")
    ).mkString("\n")
  }

  /** 1 回の要求（バッチ）で実行できる tools/call の数。 */
  val MaxBatchCalls = 10

  /** 1 回の要求の全体の上限。 */
  val Timeout: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.DurationInt(120).seconds
}
