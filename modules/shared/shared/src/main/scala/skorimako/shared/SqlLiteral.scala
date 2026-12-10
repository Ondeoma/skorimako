package skorimako.shared

/** SQL の文字列の値（'…'。中の ' は重ねる）。画面とサーバーで共通。 */
object SqlLiteral {
  def apply(s: String): String = "'" + s.replace("'", "''") + "'"
}
