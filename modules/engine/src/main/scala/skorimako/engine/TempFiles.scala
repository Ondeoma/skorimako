package skorimako.engine

import java.nio.file.{Files, Path}

/** 手元の一時ファイルの片付け。 */
object TempFiles {

  /** ファイル・ディレクトリを中身ごと消す（消せないものは飛ばす）。消えたら true。 */
  def deleteTree(p: Path): Boolean =
    scala.util.Try {
      if Files.isDirectory(p) && !Files.isSymbolicLink(p) then {
        val st = Files.walk(p)
        try st.sorted(java.util.Comparator.reverseOrder()).forEach(x => scala.util.Try(Files.deleteIfExists(x)))
        finally st.close()
      } else Files.deleteIfExists(p)
      !Files.exists(p)
    }.getOrElse(false)
}
