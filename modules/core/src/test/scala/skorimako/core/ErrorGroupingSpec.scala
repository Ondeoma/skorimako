package skorimako.core

import munit.FunSuite
import skorimako.shared.{ErrorSource, ErrorStatus, StreamType}

/** エラーの集約: 取り出し・フィンガープリントの正規化・集計・再発・急増・通知の間隔。 */
class ErrorGroupingSpec extends FunSuite {

  private def stack(line: Int, lambda: Int, extra: String = ""): String =
    s"""java.lang.IllegalStateException: task 1234 not found
       |\tat skea.db.TaskStore.find(TaskStore.scala:$line)
       |\tat skea.api.TaskRoutes.$$anonfun$$getTask$$$lambda(TaskRoutes.scala:${line + 7})
       |\tat skea.api.TaskRoutes$$$$Lambda/0x000000080134${lambda}a8.apply(Unknown Source)
       |\tat cats.effect.IOFiber.runLoop(IOFiber.scala:${line * 3})
       |\tat app//skea.api.RouteSupport.authed(RouteSupport.scala:$line)$extra
       |Caused by: org.postgresql.util.PSQLException: connection $line refused
       |\tat org.postgresql.Driver.connect(Driver.java:$line)""".stripMargin

  private def log(body: String,
                  st: String = "",
                  exType: String = "java.lang.IllegalStateException",
                  service: String = "skea",
                  version: String = "abc1234",
                  ts: Long = 1_000_000L,
                  sev: Long = 17,
                  trace: Option[String] = None): Row =
    Row(
      ts,
      Map[String, Value](
        "body" -> Value.Str(body),
        "severity_number" -> Value.Int(sev),
        "severity_text" -> Value.Str(if sev >= 17 then "ERROR" else "INFO"),
        "service_name" -> Value.Str(service),
        "service_version" -> Value.Str(version)
      ) ++
        (if st.isEmpty then Map.empty
         else Map("exception_type" -> Value.Str(exType), "exception_stacktrace" -> Value.Str(st))) ++
        trace.map(t => "trace_id" -> Value.Str(t)).toMap
    )

  private def occ(r: Row): ErrorOccurrence = ErrorExtract.fromLog(r, "default").get

  test("取り出し: ERROR 以上か例外の列があるログだけ。Log.report のコードを読む") {
    assert(ErrorExtract.fromLog(log("ok", sev = 9), "default").isEmpty)
    assert(ErrorExtract.fromLog(log("warn with exception", st = stack(10, 1), sev = 13), "default").isDefined)
    val o = occ(log("[SKEA-9101] 500 期日の確認に失敗しました: task 12 (GET /api/tasks/{id})"))
    assertEquals(o.code, Some("SKEA-9101"))
    assertEquals(o.service, "skea")
    assertEquals(o.version, "abc1234")
    // 文中のタスクキーはコードとみなさない
    assertEquals(occ(log("failed to sync ABC-123 from webhook")).code, None)
    // JSON のログの level
    val j = Row(1L, Map("level" -> Value.Str("error"), "msg" -> Value.Str("boom"), "service_name" -> Value.Str("x")))
    assertEquals(ErrorExtract.fromLog(j, "app").map(_.message), Some("boom"))
  }

  test("正規化: 行番号・ラムダの番号・生成されたクラスのハッシュ・メッセージの ID が違っても同じ種類") {
    val a = occ(log("[SKEA-9001] 500 サーバーでエラーが起きました: task 1", stack(10, 1)))
    val b = occ(log(
      "[SKEA-9001] 500 サーバーでエラーが起きました: task 2 user 5f0c3f0e-1d2b-4c3a-9e8f-0123456789ab",
      stack(99, 7)
    ))
    assertEquals(a.frames, b.frames)
    assertEquals(a.fingerprint, b.fingerprint)
    // 自分のコード（skea.）のフレームだけを使い、Caused by の後は使わない
    assertEquals(
      a.frames,
      List(
        "skea.db.TaskStore.find",
        "skea.api.TaskRoutes.$anonfun$getTask",
        "skea.api.TaskRoutes$Lambda.apply",
        "skea.api.RouteSupport.authed"
      )
    )
  }

  test("正規化: コードがなくスタックもなければ、メッセージの数字・UUID・ID・メールアドレスを伏せて比べる") {
    val a =
      occ(log("timeout after 3000 ms calling https://db.local/x?id=1 for user 1f2e3d4c5b6a7980 (bob@example.com)"))
    val b =
      occ(log("timeout after 15000 ms calling https://db.local/y?id=9 for user 0a9b8c7d6e5f4a3b (amy@example.org)"))
    assertEquals(a.fingerprint, b.fingerprint)
    assertNotEquals(a.fingerprint, occ(log("connection refused")).fingerprint)
    assertEquals(ErrorFingerprint.normalizeMessage("order 42 for 'alice' failed"), "order <n> for '<s>' failed")
  }

  test("別の種類: 例外の型・コード・サービス・場所が違えば別") {
    val base = occ(log("[SKEA-9001] 500 x", stack(10, 1)))
    assertNotEquals(base.fingerprint, occ(log("[SKEA-9002] 500 x", stack(10, 1))).fingerprint)
    assertNotEquals(
      base.fingerprint,
      occ(log("[SKEA-9001] 500 x", stack(10, 1), exType = "java.io.IOException")).fingerprint
    )
    assertNotEquals(base.fingerprint, occ(log("[SKEA-9001] 500 x", stack(10, 1), service = "stui")).fingerprint)
    val other = stack(10, 1).replace("skea.db.TaskStore.find", "skea.db.TaskStore.save")
    assertNotEquals(base.fingerprint, occ(log("[SKEA-9001] 500 x", other)).fingerprint)
    // 版が違っても同じ種類
    assertEquals(base.fingerprint, occ(log("[SKEA-9001] 500 x", stack(10, 1), version = "def5678")).fingerprint)
  }

  test("自分のコードのフレームがなければ sbirds-lib、それもなければライブラリ以外") {
    val st =
      "java.lang.RuntimeException: x\n\tat cats.effect.IO.run(IO.scala:1)\n\tat sbirds.http.Errors$.handle(Errors.scala:12)"
    assertEquals(ErrorFingerprint.frames(st, "skea", ErrorSource.Log), List("sbirds.http.Errors.handle"))
    val st2 = "java.lang.RuntimeException: x\n\tat cats.effect.IO.run(IO.scala:1)\n\tat com.example.Foo.bar(Foo.java:3)"
    assertEquals(ErrorFingerprint.frames(st2, "skea", ErrorSource.Log), List("com.example.Foo.bar"))
    // cats-effect のトレース（"at apply @ skea.X.f(X.scala:1)"）
    val ce = "java.lang.Exception: y\n\tat flatMap @ skea.api.TaskRoutes.list(TaskRoutes.scala:44)"
    assertEquals(ErrorFingerprint.frames(ce, "skea", ErrorSource.Log), List("skea.api.TaskRoutes.list"))
  }

  test("RUM: ビルドのハッシュ・行と列・オリジンが違っても同じ種類") {
    def rum(stack: String, msg: String) = ErrorExtract.fromRum(
      Row(
        1L,
        Map(
          "event_type" -> Value.Str("error"),
          "app" -> Value.Str("skea-web"),
          "error_type" -> Value.Str("TypeError"),
          "message" -> Value.Str(msg),
          "stack" -> Value.Str(stack)
        )
      ),
      "rum"
    ).get
    val a = rum(
      "TypeError: x is undefined\n    at render (https://skea.example.com/assets/index-AbC123xy.js:1:2345)\n    at https://skea.example.com/assets/vendor-ZZ9988aa.js:3:44",
      "x is undefined"
    )
    val b = rum(
      "TypeError: x is undefined\n    at render (http://localhost:5173/assets/index-QwErTy12.js:1:9999)\n    at http://localhost:5173/assets/vendor-PPoo1122.js:8:1",
      "x is undefined"
    )
    assertEquals(a.frames, List("render@/assets/index-*.js", "@/assets/vendor-*.js"))
    assertEquals(a.fingerprint, b.fingerprint)
    val ff = rum("render@https://h/assets/index-AbC123xy.js:1:2\n", "x is undefined")
    assertEquals(ff.frames, List("render@/assets/index-*.js"))
  }

  test("トレース: ERROR のスパンの例外のイベントだけ") {
    val ev =
      """[{"time":5,"name":"exception","attributes":{"exception.type":"java.io.IOException","exception.message":"[SKEA-9001] boom","exception.stacktrace":"java.io.IOException: boom\n\tat skea.X.y(X.scala:1)"}}]"""
    def span(status: String) = Row(
      1L,
      Map(
        "status_code" -> Value.Str(status),
        "events" -> Value.Str(ev),
        "service_name" -> Value.Str("skea"),
        "trace_id" -> Value.Str("t1")
      )
    )
    assert(ErrorExtract.fromSpan(span("OK"), "default").isEmpty)
    val o = ErrorExtract.fromSpan(span("ERROR"), "default").get
    assertEquals(
      (o.exceptionType, o.code, o.frames, o.ts, o.traceId),
      ("java.io.IOException", Some("SKEA-9001"), List("skea.X.y"), 5L, Some("t1"))
    )
    assertEquals(ErrorExtract(StreamType.Traces, Map("default" -> Seq(span("ERROR"), span("OK")))).size, 1)
    assertEquals(ErrorExtract(StreamType.Metrics, Map("x" -> Seq(span("ERROR")))).size, 0)
  }

  test("集計: 種類ごとに回数・時間ごと・版ごと・最初と最後・例の数") {
    val h = ErrorAggregate.HourMicros
    val os = List(
      occ(log("[SKEA-9001] 500 x", stack(1, 1), version = "v1-aaaaaaa1", ts = h + 10)),
      occ(log("[SKEA-9001] 500 x", stack(2, 2), version = "v1-aaaaaaa1", ts = h + 20, trace = Some("t1"))),
      occ(log("[SKEA-9001] 500 x", stack(3, 3), version = "v2-bbbbbbb2", ts = 2 * h + 5)),
      occ(log("[SKEA-9001] 500 x", stack(3, 3), version = "v2-bbbbbbb2", ts = 2 * h + 6)),
      occ(log("other", ts = 3 * h))
    )
    val sums = ErrorAggregate(os, maxSamples = 2)
    assertEquals(sums.size, 2)
    val s = sums.find(_.count == 4).get
    assertEquals(s.hourly, Map(h -> 2L, 2 * h -> 2L))
    assertEquals(s.versions("v1-aaaaaaa1"), VersionCount(2, h + 10, h + 20))
    assertEquals(s.versions("v2-bbbbbbb2").count, 2L)
    assertEquals((s.first.ts, s.latest.ts), (h + 10, 2 * h + 6))
    // 例はトレースの ID があるものを先に、新しい順
    assertEquals(s.samples.map(_.ts), List(h + 20, 2 * h + 6))
  }

  test("再発: 対応済みにしたときに見ていた版以外で出たら再発。古い版・未対応・無視は再発にしない") {
    val resolvedAt = Some(100L)
    val seen = Set("v1")
    assert(!ErrorRules.regressed(ErrorStatus.Resolved, resolvedAt, seen, List(200L -> "v1")))
    assert(ErrorRules.regressed(ErrorStatus.Resolved, resolvedAt, seen, List(200L -> "v2")))
    // 対応済みにする前の発生（遅れて届いたもの）は再発にしない
    assert(!ErrorRules.regressed(ErrorStatus.Resolved, resolvedAt, seen, List(50L -> "v2")))
    // 版が分からなければ、対応済みにした後の発生は再発
    assert(ErrorRules.regressed(ErrorStatus.Resolved, resolvedAt, Set(""), List(200L -> "")))
    assert(ErrorRules.regressed(ErrorStatus.Resolved, resolvedAt, Set("dev"), List(200L -> "dev")))
    assert(!ErrorRules.regressed(ErrorStatus.Open, resolvedAt, seen, List(200L -> "v2")))
    assert(!ErrorRules.regressed(ErrorStatus.Ignored, resolvedAt, seen, List(200L -> "v2")))
  }

  test("急増と通知の間隔") {
    assert(ErrorRules.spike(500, 240, 50, 10)) // 平均 10 回/時 → 500 回
    assert(!ErrorRules.spike(60, 240, 50, 10)) // 平均の 6 倍
    assert(!ErrorRules.spike(40, 0, 50, 10)) // 少ない
    assert(ErrorRules.spike(50, 0, 50, 10))
    val now = 10_000_000L
    import ErrorRules.Notice.*
    assert(ErrorRules.shouldNotify(New, ErrorStatus.Open, None, now, 60))
    assert(ErrorRules.shouldNotify(Spike, ErrorStatus.Open, Some(now - 61 * 60000L), now, 60))
    assert(!ErrorRules.shouldNotify(Spike, ErrorStatus.Open, Some(now - 30 * 60000L), now, 60))
    assert(!ErrorRules.shouldNotify(Regression, ErrorStatus.Open, Some(now - 59 * 60000L), now, 60))
    assert(!ErrorRules.shouldNotify(New, ErrorStatus.Ignored, None, now, 60))
  }

  test("版: コミットを読む。分からない版") {
    assertEquals(ErrorVersion.commit("abc1234"), Some("abc1234"))
    assertEquals(ErrorVersion.commit("0.1.0-SNAPSHOT"), None)
    assertEquals(ErrorVersion.commit("v1.2.3-4-g1a2b3c4d"), Some("1a2b3c4d")) // git describe
    assertEquals(ErrorVersion.commit("1.2.3-1a2b3c4d"), Some("1a2b3c4d"))
    assertEquals(ErrorVersion.commit("20261206"), None)
    assert(ErrorVersion.unknown("") && ErrorVersion.unknown("dev") && !ErrorVersion.unknown("0.1.0-SNAPSHOT"))
  }
}
