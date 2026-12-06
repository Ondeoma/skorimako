package skorimako.core

import skorimako.shared.{ErrorSource, StreamType}

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 取り込んだ行から取り出した、エラーの 1 回の発生。
 * ts はマイクロ秒。version は service.version（RUM は setContext の version）の値のまま（なければ空）。
 */
final case class ErrorOccurrence(source: String,
                                 service: String,
                                 environment: String,
                                 streamType: String,
                                 stream: String,
                                 ts: Long,
                                 version: String,
                                 code: Option[String],
                                 exceptionType: String,
                                 message: String,
                                 stacktrace: String,
                                 traceId: Option[String],
                                 spanId: Option[String]) {

  /** 正規化した上位のフレーム（鍵の材料）。 */
  lazy val frames: List[String] = ErrorFingerprint.frames(stacktrace, service, source)

  lazy val fingerprint: String = ErrorFingerprint.of(this)

  /** 一覧に出す見出し（メッセージの 1 行目。値は正規化しない）。 */
  def title: String = {
    val first = message.linesIterator.map(_.trim).find(_.nonEmpty).getOrElse("")
    val head = if first.nonEmpty then first else if exceptionType.nonEmpty then exceptionType else "（メッセージなし）"
    head.take(200)
  }
}

/**
 * 取り込んだ行（ログ・スパン・RUM）からエラーを取り出す。
 *  - ログ: 重大度が ERROR 以上（severity_number 17 以上。なければ severity_text・level）、または例外の列（exception_type・exception_stacktrace）を持つもの
 *  - トレース: 状態が ERROR のスパンの、例外のイベント（name = exception）
 *  - RUM: event_type = error
 */
object ErrorExtract {

  private val MaxMessage = 2000
  private val MaxStack = 16000

  private val errorLevels =
    Set("error", "err", "fatal", "critical", "crit", "alert", "emergency", "emerg", "severe", "panic")

  /** sbirds-lib の Log.report の 1 行の先頭: [SKEA-9101] 500 …（ほかの文中のタスクキー ABC-123 とは区別する）。 */
  private val CodePrefix = """^\s*\[([A-Z][A-Z0-9_]{0,23}-\d{3,5})\]""".r

  def code(text: String): Option[String] = CodePrefix.findFirstMatchIn(text).map(_.group(1))

  private def nonEmpty(r: Row, keys: String*): Option[String] =
    keys.iterator.flatMap(k => r.str(k)).map(_.trim).find(_.nonEmpty)

  private def service(r: Row): String = nonEmpty(r, "service_name").getOrElse("unknown")
  private def environment(r: Row): String =
    nonEmpty(r, "deployment_environment_name", "deployment_environment", "environment", "env").getOrElse("").take(100)
  private def version(r: Row): String = nonEmpty(r, "service_version").getOrElse("").take(200)

  def isErrorLog(r: Row): Boolean = {
    val sev = r.fields.get("severity_number").collect { case Value.Int(n) => n }
    sev.exists(_ >= 17) ||
    (sev.isEmpty && nonEmpty(r, "severity_text", "level", "severity").exists(l => errorLevels(l.toLowerCase))) ||
    nonEmpty(r, "exception_type", "exception_stacktrace").isDefined
  }

  def fromLog(r: Row, stream: String): Option[ErrorOccurrence] =
    Option.when(isErrorLog(r)) {
      val body = nonEmpty(r, "body", "message", "msg").getOrElse("")
      val exMsg = nonEmpty(r, "exception_message").getOrElse("")
      ErrorOccurrence(
        ErrorSource.Log,
        service(r),
        environment(r),
        StreamType.Logs,
        stream,
        r.ts,
        version(r),
        code(body).orElse(nonEmpty(r, "error_code").filter(c => code(s"[$c]").isDefined)),
        nonEmpty(r, "exception_type").getOrElse("").take(300),
        (if body.nonEmpty then body else exMsg).take(MaxMessage),
        nonEmpty(r, "exception_stacktrace").getOrElse("").take(MaxStack),
        nonEmpty(r, "trace_id"),
        nonEmpty(r, "span_id")
      )
    }

  /** ERROR のスパンの例外のイベント（最後のもの）。 */
  def fromSpan(r: Row, stream: String): Option[ErrorOccurrence] =
    if !r.str("status_code").contains("ERROR") then None
    else {
      val events = r.str("events").flatMap(io.circe.parser.parse(_).toOption).flatMap(_.asArray).getOrElse(Vector.empty)
      events.reverse.find(_.hcursor.get[String]("name").contains("exception")).map { e =>
        val a = e.hcursor.downField("attributes")
        def attr(k: String): String =
          a.downField(k).focus.map(j => j.asString.getOrElse(if j.isNull then "" else j.noSpaces)).getOrElse("")
        val ts = e.hcursor.get[Long]("time").getOrElse(r.ts)
        val msg = attr("exception.message")
        ErrorOccurrence(
          ErrorSource.Span,
          service(r),
          environment(r),
          StreamType.Traces,
          stream,
          ts,
          version(r),
          code(msg),
          attr("exception.type").take(300),
          (if msg.nonEmpty then msg else nonEmpty(r, "status_message").getOrElse("")).take(MaxMessage),
          attr("exception.stacktrace").take(MaxStack),
          nonEmpty(r, "trace_id"),
          nonEmpty(r, "span_id")
        )
      }
    }

  def fromRum(r: Row, stream: String): Option[ErrorOccurrence] =
    Option.when(r.str("event_type").contains("error")) {
      ErrorOccurrence(
        ErrorSource.Rum,
        nonEmpty(r, "app", "service_name").getOrElse("unknown"),
        environment(r),
        StreamType.Rum,
        stream,
        r.ts,
        nonEmpty(r, "version", "app_version", "service_version").getOrElse("").take(200),
        None,
        nonEmpty(r, "error_type").getOrElse("Error").take(300),
        nonEmpty(r, "message").getOrElse("").take(MaxMessage),
        nonEmpty(r, "stack").getOrElse("").take(MaxStack),
        nonEmpty(r, "trace_id"),
        None
      )
    }

  /** 取り込んだ行（ストリームごと）から、エラーをすべて取り出す。 */
  def apply(streamType: String, rows: Map[String, Seq[Row]]): Vector[ErrorOccurrence] = {
    val pick: (Row, String) => Option[ErrorOccurrence] = streamType match {
      case StreamType.Logs => fromLog
      case StreamType.Traces => fromSpan
      case StreamType.Rum => fromRum
      case _ => (_, _) => None
    }
    if streamType == StreamType.Metrics then Vector.empty
    else rows.iterator.flatMap((s, rs) => rs.iterator.flatMap(pick(_, s))).toVector
  }
}

/**
 * エラーの「種類」を決める鍵（フィンガープリント）。
 * 鍵 = サービス名 + 環境 + エラーコード（あれば）+ 例外の型 + 自分のコードの上位 MaxFrames 個のフレーム（正規化したもの）。
 * エラーコードもフレームもなければ、例外の型 + 正規化したメッセージ（数字・UUID・ID・メールアドレスなどを伏せたもの）。
 */
object ErrorFingerprint {

  val MaxFrames = 5

  /** 自分のコードではないもの（ライブラリ・JDK・ランタイム）。 */
  private val libraryPrefixes = List(
    "java.",
    "javax.",
    "jdk.",
    "sun.",
    "com.sun.",
    "scala.",
    "cats.",
    "fs2.",
    "org.http4s.",
    "org.typelevel.",
    "io.circe.",
    "doobie.",
    "org.postgresql.",
    "com.zaxxer.",
    "io.netty.",
    "io.opentelemetry.",
    "com.comcast.",
    "org.slf4j.",
    "ch.qos.",
    "org.flywaydb.",
    "com.github.",
    "org.apache.",
    "com.google.",
    "kotlin.",
    "akka.",
    "org.scalajs.",
    "software.amazon."
  )

  // ---------------------------------------------------------------- Java（JVM）のフレーム

  /** at app//skea.api.X.$anonfun$f$1(X.scala:12)・cats-effect の "at apply @ skea.X.f(X.scala:12)" から「クラス.メソッド」を取り出す。 */
  private val JavaFrame = """^\s*at\s+(?:.*?\s@\s)?(?:[\w.-]+(?:@[\w.-]+)?/{1,2})?([\w$.<>/-]+)\s*\((.*)\)\s*$""".r

  /** 揺れる部分を除く: ラムダ・無名クラスの番号、生成されたクラスの番号・ハッシュ。 */
  def normalizeJava(sym: String): String =
    sym
      .replaceAll("""\$\$Lambda(\$\d+)?(/0x[0-9a-fA-F]+)?(/\d+)?""", "\\$\\$Lambda")
      .replaceAll("""/0x[0-9a-fA-F]+""", "")
      .replaceAll(
        """(GeneratedMethodAccessor|GeneratedConstructorAccessor|GeneratedSerializationConstructorAccessor|\$Proxy|Proxy)\d+""",
        "$1"
      )
      .replaceAll("""\$\$(EnhancerBy\w+|FastClassBy\w+|SpringCGLIB)\$\$[0-9a-fA-F]+""", "")
      .replaceAll("""\$\d+""", "\\$")
      .replaceAll("""\$+(?=\.|$)""", "")
      .replaceAll("""\$+""", "\\$")

  private def javaFrames(stack: String): List[String] =
    // 先頭の例外のフレームだけ（Caused by・Suppressed の後は使わない）
    stack.linesIterator.takeWhile(l => !l.trim.startsWith("Caused by:") && !l.trim.startsWith("Suppressed:")).collect {
      case JavaFrame(sym, _) => normalizeJava(sym)
    }.toList

  // ---------------------------------------------------------------- JavaScript のフレーム

  /** Chrome: "at fn (https://h/a.js:1:2)"・"at https://h/a.js:1:2"、Firefox・Safari: "fn@https://h/a.js:1:2"。 */
  private val ChromeFrame = """^\s*at\s+(?:(.*?)\s+\()?(.*?):\d+(?::\d+)?\)?\s*$""".r
  private val GeckoFrame = """^\s*([^@\s]*)@(.*?):\d+(?::\d+)?\s*$""".r

  /** URL からオリジン・クエリ・ビルドのハッシュ（index-AbC123.js）を除く。 */
  def normalizeJsUrl(url: String): String =
    url
      .replaceAll("""^[a-zA-Z][\w+.-]*://[^/]*""", "")
      .replaceAll("""[?#].*$""", "")
      .replaceAll("""([-.])[A-Za-z0-9_]{6,}(?=\.(m?js|css)$)""", "$1*")

  private def jsFrames(stack: String): List[String] =
    stack.linesIterator.flatMap {
      case ChromeFrame(fn, url) => Some((Option(fn).getOrElse(""), url))
      case GeckoFrame(fn, url) => Some((fn, url))
      case _ => None
    }.filterNot((_, u) => u.startsWith("chrome-extension:") || u.startsWith("moz-extension:") || u == "<anonymous>")
      .map((fn, u) => s"${fn.replaceAll("""\s*\[as .*\]""", "").replaceAll("""\d+$""", "")}@${normalizeJsUrl(u)}")
      .toList

  /** service のパッケージ（skea → skea.）。 */
  private def ownPrefix(service: String): String = service.toLowerCase.filter(_.isLetterOrDigit) + "."

  /** 自分のコードの上位のフレーム（なければ sbirds-lib、ライブラリ以外、全体の順に探す）。 */
  def frames(stack: String, service: String, source: String): List[String] =
    if stack.trim.isEmpty then Nil
    else if source == ErrorSource.Rum then jsFrames(stack).take(MaxFrames)
    else {
      val all = javaFrames(stack)
      val own = ownPrefix(service)
      val picks = List(
        all.filter(_.startsWith(own)),
        all.filter(_.startsWith("sbirds.")),
        all.filterNot(f => libraryPrefixes.exists(f.startsWith)),
        all
      )
      picks.find(_.nonEmpty).getOrElse(Nil).take(MaxFrames)
    }

  // ---------------------------------------------------------------- メッセージ

  private val replacements: List[(scala.util.matching.Regex, String)] = List(
    """[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""".r -> "<uuid>",
    """[\w.+-]+@[\w-]+(\.[\w-]+)+""".r -> "<email>",
    """https?://[^\s'"<>]+""".r -> "<url>",
    """\b\d{1,3}(\.\d{1,3}){3}(:\d+)?\b""".r -> "<ip>",
    """\b(?=[0-9a-fA-F]*\d)[0-9a-fA-F]{8,}\b""".r -> "<hex>",
    """\b(?=[A-Za-z0-9_-]*\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{16,}\b""".r -> "<id>",
    """'[^'\n]{0,64}'""".r -> "'<s>'",
    "\"[^\"\\n]{0,64}\"".r -> "\"<s>\"",
    """\d+([.,]\d+)*""".r -> "<n>"
  )

  /** メッセージの 1 行目から、回ごとに変わる値を伏せる。 */
  def normalizeMessage(m: String): String = {
    val first = m.linesIterator.map(_.trim).find(_.nonEmpty).getOrElse("")
    replacements.foldLeft(first.take(1000))((s, r) =>
      r._1.replaceAllIn(s, scala.util.matching.Regex.quoteReplacement(r._2))
    )
      .replaceAll("""\s+""", " ").trim.take(300)
  }

  // ---------------------------------------------------------------- 鍵

  /** 鍵の元の文字列（テストと説明のため）。 */
  def key(o: ErrorOccurrence): String = {
    val head = List("v1", o.service, o.environment)
    val body = (o.code, o.frames) match {
      case (Some(c), fs) => List(s"code:$c", s"type:${o.exceptionType}", fs.mkString(";"))
      case (None, fs) if fs.nonEmpty => List(s"type:${o.exceptionType}", fs.mkString(";"))
      case (None, _) => List(s"type:${o.exceptionType}", s"msg:${normalizeMessage(o.message)}")
    }
    (head ++ body).mkString("|")
  }

  def of(o: ErrorOccurrence): String = sha256(key(o)).take(32)

  private def sha256(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)).map("%02x".format(_)).mkString

  /** 最上位の自分のコードのフレーム（一覧に「どこで」として出す）。 */
  def culprit(o: ErrorOccurrence): String = o.frames.headOption.getOrElse("")
}

/** 版（service.version）の読み方。 */
object ErrorVersion {

  private val Commit = """(?i)(?:^|[^0-9a-f])([0-9a-f]{7,40})(?:$|[^0-9a-f])""".r

  /** 版が分からない値（送っていない・開発中）。 */
  def unknown(v: String): Boolean = {
    val x = v.trim.toLowerCase
    x.isEmpty || x == "dev" || x == "unknown" || x == "none"
  }

  /** 版の値に含まれるコミット（7〜40 桁の 16 進。数字だけのもの・数字を含まないものは除く）。 */
  def commit(v: String): Option[String] =
    Commit.findAllMatchIn(v).map(_.group(1)).find(h => h.exists(_.isDigit) && h.exists(_.isLetter)).map(_.toLowerCase)
}

/** 状態の移り変わり（再発）・急増・通知の間隔の判定。 */
object ErrorRules {

  /**
   * 対応済みの種類が再び出たら再発（状態を未対応に戻す）。
   * 版が分かる発生は、対応済みにしたときに見ていた版（resolvedVersions）以外で出たときだけ（古い版がまだ動いているのは再発にしない）。
   * 版が分からない発生は、対応済みにした時刻より後に出たら再発。
   */
  def regressed(status: String,
                resolvedAt: Option[Long],
                resolvedVersions: Set[String],
                occurrences: Iterable[(Long, String)]): Boolean =
    status == skorimako.shared.ErrorStatus.Resolved && occurrences.exists { (ts, v) =>
      resolvedAt.forall(ts > _) && (ErrorVersion.unknown(v) || !resolvedVersions.contains(v))
    }

  /** 急増: 直近 1 時間の回数が minCount 以上で、それまでの 24 時間の 1 時間あたりの平均の factor 倍以上。 */
  def spike(lastHour: Long, previousDay: Long, minCount: Int, factor: Double): Boolean =
    lastHour >= minCount && lastHour.toDouble >= factor * math.max(previousDay / 24.0, 1.0)

  /** 通知の種類（優先の順）。 */
  enum Notice {
    case New, Regression, Spike
  }

  /**
   * 知らせるか: 新しい種類は 1 回だけ、再発と急増は前に知らせてから intervalMinutes たっていれば。
   * 無視にした種類は知らせない。
   */
  def shouldNotify(kind: Notice, status: String, lastNotifiedAt: Option[Long], nowMillis: Long, intervalMinutes: Int)
    : Boolean =
    status != skorimako.shared.ErrorStatus.Ignored &&
      (kind match {
        case Notice.New => true
        case _ => lastNotifiedAt.forall(t => nowMillis - t >= intervalMinutes.toLong * 60000L)
      })

  def label(kind: Notice): (String, String) = kind match {
    case Notice.New => ("🆕", "新しいエラー")
    case Notice.Regression => ("🔁", "再発")
    case Notice.Spike => ("📈", "急増")
  }

  def kindName(kind: Notice): String = kind match {
    case Notice.New => "new"
    case Notice.Regression => "regression"
    case Notice.Spike => "spike"
  }
}

/** 版ごとの回数と、最初・最後の時刻（マイクロ秒）。 */
final case class VersionCount(count: Long, firstTs: Long, lastTs: Long) {
  def +(o: VersionCount): VersionCount =
    VersionCount(count + o.count, math.min(firstTs, o.firstTs), math.max(lastTs, o.lastTs))
}

/**
 * 同じ種類の発生のまとめ（DB に書く単位）。first は最も古い発生（見出し・初めての版）、latest は最も新しい発生（代表のメッセージ・スタックトレース）。
 * hourly は時間の始まり（マイクロ秒）ごとの回数、samples は残す例。
 */
final case class ErrorSummary(fingerprint: String,
                              first: ErrorOccurrence,
                              latest: ErrorOccurrence,
                              count: Long,
                              hourly: Map[Long, Long],
                              versions: Map[String, VersionCount],
                              samples: List[ErrorOccurrence])

/** 発生を種類ごとにまとめる（DB の行を増やさないよう、書く前にメモリで足し合わせる）。 */
object ErrorAggregate {

  val HourMicros: Long = 3600L * 1000000L

  def hourOf(ts: Long): Long = Math.floorDiv(ts, HourMicros) * HourMicros

  /** 例はトレースの ID があるものを優先し、新しい順に maxSamples 件。 */
  def apply(os: Seq[ErrorOccurrence], maxSamples: Int = 3): List[ErrorSummary] =
    os.groupBy(_.fingerprint).toList.map { (fp, xs) =>
      val sorted = xs.sortBy(_.ts)
      ErrorSummary(
        fp,
        sorted.head,
        sorted.last,
        xs.size.toLong,
        xs.groupMapReduce(o => hourOf(o.ts))(_ => 1L)(_ + _),
        xs.groupMapReduce(_.version)(o => VersionCount(1, o.ts, o.ts))(_ + _),
        sorted.reverse.sortBy(o => if o.traceId.isDefined then 0 else 1).take(maxSamples).toList
      )
    }.sortBy(_.fingerprint)
}
