package skorimako.api

import munit.FunSuite

import java.io.ByteArrayOutputStream
import java.util.zip.{DeflaterOutputStream, GZIPOutputStream}

/** 取り込みの本文の展開（gzip・deflate）. */
class InflateSpec extends FunSuite {

  private def gzip(b: Array[Byte]): Array[Byte] = {
    val o = new ByteArrayOutputStream(); val z = new GZIPOutputStream(o); z.write(b); z.close(); o.toByteArray
  }

  private def deflate(b: Array[Byte]): Array[Byte] = {
    val o = new ByteArrayOutputStream(); val z = new DeflaterOutputStream(o); z.write(b); z.close(); o.toByteArray
  }

  private val data = Array.tabulate[Byte](300000)(i => (i % 251).toByte)

  test("gzip と deflate を元に戻す") {
    assertEquals(IngestRoutes.inflate(gzip(data), gzip = true, 1L << 20).map(_.toSeq), Right(data.toSeq))
    assertEquals(IngestRoutes.inflate(deflate(data), gzip = false, 1L << 20).map(_.toSeq), Right(data.toSeq))
  }

  test("空の本文") {
    assertEquals(IngestRoutes.inflate(gzip(Array.empty), gzip = true, 100).map(_.length), Right(0))
  }

  test("複数のメンバーをつないだ gzip（ISIZE が全体と合わない）も最後まで読む") {
    val a = data.take(1000); val b = data.drop(1000)
    assertEquals(IngestRoutes.inflate(gzip(a) ++ gzip(b), gzip = true, 1L << 20).map(_.toSeq), Right(data.toSeq))
  }

  test("展開後がちょうど上限なら通し、超えたら断る") {
    assertEquals(IngestRoutes.inflate(gzip(data), gzip = true, data.length.toLong).map(_.length), Right(data.length))
    assertEquals(IngestRoutes.inflate(gzip(data), gzip = true, data.length - 1L), Left("展開した本文が大きすぎます"))
    assertEquals(IngestRoutes.inflate(deflate(data), gzip = false, 1000L), Left("展開した本文が大きすぎます"))
  }

  test("ISIZE を偽った gzip でも上限で止まる") {
    val g = gzip(data); val fake = g.clone(); fake(g.length - 4) = 1; fake(g.length - 3) = 0; fake(g.length - 2) = 0
    fake(g.length - 1) = 0
    // ISIZE を書き換えると gzip の検査で失敗するが、上限を超えるならその前に止まる
    assertEquals(IngestRoutes.inflate(fake, gzip = true, 1000L), Left("展開した本文が大きすぎます"))
  }

  test("壊れた本文") {
    assertEquals(IngestRoutes.inflate(Array[Byte](1, 2, 3, 4, 5), gzip = true, 100), Left("圧縮された本文を展開できません"))
  }
}
