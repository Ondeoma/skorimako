package skorimako.engine

import io.circe.{Json, Printer}
import munit.FunSuite

/** WAL と Parquet の下書き（NDJSON）は、JSON を文字列にせず書き手に直接書く. 書いた中身が noSpaces と同じであること. */
class JsonWriteSpec extends FunSuite {

  test("書き手に直接書いた JSON は noSpaces と同じ") {
    val big = (1 to 5000).map(i =>
      Json.obj("ts" -> Json.fromLong(i.toLong), "msg" -> Json.fromString(s"行 $i \"引用\" \\ \n\t\u0001"))
    )
    val j = Json.obj(
      "t" -> Json.fromString("logs"),
      "s" -> Json.fromString("default"),
      "m" -> Json.Null,
      "r" -> Json.fromValues(big)
    )
    val w = new java.io.StringWriter()
    Printer.noSpaces.unsafePrintToAppendable(j, w)
    assertEquals(w.toString, j.noSpaces)
  }
}
