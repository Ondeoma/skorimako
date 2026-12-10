package skorimako.engine

import io.circe.Json
import io.circe.syntax.*
import skorimako.core.*

import java.nio.file.Paths

/** 取り込みの上限: RUM の列と値の絞り込み、時刻と値の長さの整え。DB は使わない。 */
class IngestLimitsSpec extends munit.FunSuite {

  private val now = 1700000000000000L

  private def rum(events: Json*): Json =
    Json.obj(
      "events" -> Json.fromValues(events),
      "ctx" -> Json.obj("session_id" -> "s1".asJson, "version" -> "1".asJson)
    )

  test("RUM: SDK の列のほかは、1 つのイベントにつき決まった数・長さのキーまで") {
    val extra = (1 to 50).map(i => s"k$i" -> s"v$i".asJson)
    val long = ("x" * 100) -> "v".asJson
    val e = Json.fromFields(List("type" -> "custom".asJson, "name" -> "n".asJson, long) ++ extra)
    val rows = JsonRows.rum(rum(e), "app", "", now, 10).toOption.get
    val keys = rows.head.fields.keySet
    assert(keys.contains("name") && keys.contains("session_id") && keys.contains("app"))
    assert(!keys.contains("x" * 100))
    assertEquals(keys.count(k => !JsonRows.RumFields.contains(k)), JsonRows.RumExtraKeys)
  }

  test("RUM: 長い値は切り、件数が多すぎれば断る") {
    val e = Json.obj("type" -> "error".asJson, "message" -> ("m" * 10000).asJson, "stack" -> ("s" * 20000).asJson)
    val r = JsonRows.rum(rum(e), "app", "", now, 10).toOption.get.head
    assertEquals(r.str("message").map(_.length), Some(JsonRows.RumValueLength))
    assertEquals(r.str("stack").map(_.length), Some(JsonRows.RumStackLength))
    assert(JsonRows.rum(rum((1 to 11).map(_ => e)*), "app", "", now, 10).isLeft)
  }

  test("取り込み: 先の時刻は受けた時刻にし、長すぎる文字列は切る（直すところのない行はそのまま）") {
    val cfg = IngestConfig(Paths.get("."), "n", maxValueChars = 10)
    val ok = Row(now - 1000, Map("a" -> Value.Str("short"), "n" -> Value.Int(1)))
    val future = Row(now + 2L * 24 * 3600 * 1000000, Map("a" -> Value.Str("x")))
    val long = Row(now, Map("a" -> Value.Str("y" * 50)))
    val out = Ingester.sanitize(Vector(ok, future, long), now, cfg)
    assert(out(0) eq ok)
    assertEquals(out(1).ts, now)
    assertEquals(out(2).str("a"), Some("y" * 10))
  }
}
