package skorimako.engine

import cats.effect.*
import skorimako.db.StreamStore

import scala.concurrent.duration.*

/**
 * 検索する人。admin はすべてのストリームを扱える（サーバーの中の処理と、システム管理者の取り込みだけ. システム管理者の検索は false）、groups は IdP のグループ。
 * key は利用者ごとの検索の同時実行の上限の単位（ユーザーの ID）。None はサーバーの中の処理（上限の対象外）。
 */
final case class Viewer(admin: Boolean, groups: Set[String], key: Option[String] = None)

object Viewer {

  /** サーバーの中の処理（アラートの評価・自己監視）。 */
  val system: Viewer = Viewer(admin = true, Set.empty)
}

/**
 * ストリームの閲覧権限。ストリームに閲覧できるグループ（allowed_groups）が決めてあれば、その所属者だけが見られる。
 * 決めていなければログインした全員。一覧は30秒ごと（と変更のとき）に読み直す。
 */
final class Acl private (store: StreamStore, cache: Ref[IO, (Long, Map[(String, String), Set[String]])]) {

  private type Table = Map[(String, String), Set[String]]

  private def table: IO[Table] =
    IO.monotonic.flatMap { now =>
      cache.get.flatMap {
        (at, m) =>
          if now.toMillis - at < Acl.refresh.toMillis && at > 0 then IO.pure(m)
          else
            store.restricted.map(_.map((t, n, gs) => (t, n) -> gs.toSet).toMap).flatTap(m =>
              cache.set((now.toMillis, m))
            )
      }
    }

  /** その人が見られるか（制限がなければ全員、あればそのグループの人）。 */
  private def allowed(t: Table, v: Viewer, key: (String, String)): Boolean =
    v.admin || t.get(key).forall(_.exists(v.groups.contains))

  def invalidate: IO[Unit] = cache.set((0L, Map.empty))

  def visible(v: Viewer, streamType: String, name: String): IO[Boolean] =
    if v.admin then IO.pure(true) else table.map(allowed(_, v, (streamType, name)))

  /** 見られるものだけに絞る。 */
  def filter[A](v: Viewer, streamType: String, xs: List[A])(name: A => String): IO[List[A]] =
    filterTyped(v, xs)(x => (streamType, name(x)))

  def filterTyped[A](v: Viewer, xs: List[A])(key: A => (String, String)): IO[List[A]] =
    if v.admin then IO.pure(xs) else table.map(t => xs.filter(x => allowed(t, v, key(x))))

  /** その人が見られないストリーム（種類, 名前）。 */
  def hidden(v: Viewer): IO[List[(String, String)]] =
    if v.admin then IO.pure(Nil) else table.map(t => t.keys.filterNot(allowed(t, v, _)).toList)

  /** names のうち、その人が見られない最初のストリーム（取り込みの確かめ）。 */
  def firstHidden(v: Viewer, streamType: String, names: Iterable[String]): IO[Option[String]] =
    if v.admin then IO.pure(None) else table.map(t => names.find(n => !allowed(t, v, (streamType, n))))
}

object Acl {
  def create(store: StreamStore): IO[Acl] =
    Ref.of[IO, (Long, Map[(String, String), Set[String]])]((0L, Map.empty)).map(new Acl(store, _))

  /** 閲覧の制限の一覧を読み直す間隔（ほかのノードで変えたものは、最長でこれだけ遅れて効く）。 */
  val refresh: FiniteDuration = 30.seconds
}
