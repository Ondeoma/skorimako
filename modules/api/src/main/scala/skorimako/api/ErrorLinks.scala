package skorimako.api

import cats.effect.*
import org.http4s.*
import org.http4s.client.Client
import org.http4s.headers.Authorization
import skorimako.core.ErrorVersion

import scala.concurrent.duration.*

/**
 * エラーの集約の設定（環境変数 ERROR_*）。
 *  - repoUrl: リポジトリの画面の URL の型（`{repo}` をリポジトリの名前にする）。例: https://git.example.com/ondeoma/{repo}
 *  - codePath: ErrorCode.scala のリポジトリの中のパスの型（`{repo}` をリポジトリの名前にする）
 *  - codeRepos: エラーコードの接頭辞 → リポジトリ（既定は接頭辞の小文字。SBL は sbirds-lib）
 *  - codePaths: リポジトリごとの ErrorCode.scala のパス（codePath の型と違うもの）
 *  - defaultRef: 版からコミットが分からないときに見るブランチ
 *  - repoToken: リポジトリ（spiwakawaka）の読み取りのアクセストークン。あれば ErrorCode.scala を読んで該当行へのリンクにする
 *    （なければリポジトリの検索の画面へのリンク。該当行が出る）
 *  - spikeMin・spikeFactor: 急増の判定（直近 1 時間が spikeMin 回以上で、それまでの 24 時間の平均の spikeFactor 倍以上）
 */
final case class ErrorConfig(
  enabled: Boolean = true,
  repoUrl: Option[String] = None,
  codePath: String = "modules/core/src/main/scala/{repo}/core/ErrorCode.scala",
  codeRepos: Map[String, String] = Map("SBL" -> "sbirds-lib"),
  codePaths: Map[String, String] =
    Map("sbirds-lib" -> "modules/shared/shared/src/main/scala/sbirds/shared/ErrorCode.scala"),
  defaultRef: String = "main",
  repoToken: Option[String] = None,
  spikeMin: Int = 50,
  spikeFactor: Double = 10.0)

/** エラーコードの定義と、版（コミット）へのリンク。該当行は 10 分覚えておく。 */
final class ErrorLinks(cfg: ErrorConfig,
                       http: Client[IO],
                       cache: Ref[IO, Map[(String, String), (Long, Map[String, Int])]]) {

  private def enc(s: String): String = Uri.pathEncode(s)
  private def param(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

  /** エラーコードのリポジトリ（SKEA-2005 → skea、SBL-9001 → sbirds-lib）。 */
  def repoOf(code: String): String = {
    val prefix = code.takeWhile(_ != '-')
    cfg.codeRepos.getOrElse(prefix, prefix.toLowerCase)
  }

  def repoUrl(repo: String): Option[String] =
    cfg.repoUrl.map(_.replace("{repo}", repo).stripSuffix("/")).filter(_ =>
      repo.nonEmpty && repo.forall(c =>
        c.isLetterOrDigit || c == '-' || c == '_' || c == '.'
      )
    )

  def codePath(repo: String): String = cfg.codePaths.getOrElse(repo, cfg.codePath.replace("{repo}", repo))

  /** 版（service.version）のコミットの画面。コミットが分からない版・リポジトリの設定がなければ None。 */
  def commitUrl(service: String, version: String): Option[String] =
    for {
      c <- ErrorVersion.commit(version)
      base <- repoUrl(service.toLowerCase)
    } yield s"$base/commit/$c"

  /**
   * エラーコードの定義へのリンク。サービス自身のコードは版のコミットの ErrorCode.scala、ほか（sbirds-lib など）は既定のブランチ。
   * 該当行が分かれば blob の #L行、分からなければリポジトリの検索（ref・path で絞る）。
   */
  def codeUrl(service: String, code: String, version: String): IO[Option[String]] = {
    val repo = repoOf(code)
    repoUrl(repo) match {
      case None => IO.pure(None)
      case Some(base) =>
        val ref = (if repo == service.toLowerCase then ErrorVersion.commit(version) else None).getOrElse(cfg.defaultRef)
        val path = codePath(repo)
        lineOf(base, ref, path, code).map {
          case Some(n) => Some(s"$base/blob/${enc(ref)}/${path.split('/').map(enc).mkString("/")}#L$n")
          case None => Some(s"$base/search?q=${param(code)}&ref=${param(ref)}&path=${param(path)}")
        }
    }
  }

  /** ErrorCode.scala の中の "CODE" の行（トークンがあるときだけ読む。読めなければ None）。 */
  private def lineOf(base: String, ref: String, path: String, code: String): IO[Option[Int]] =
    cfg.repoToken match {
      case None => IO.pure(None)
      case Some(token) =>
        IO.monotonic.flatMap { now =>
          cache.get.map(_.get((base, ref)).filter(_._1 > now.toMillis).map(_._2)).flatMap {
            case Some(m) => IO.pure(m.get(code))
            case None =>
              fetch(base, ref, path, token).map(text => ErrorLinks.codeLines(text.getOrElse(""))).flatTap(m =>
                cache.update(c =>
                  (if c.size > 200 then Map.empty else c).updated((base, ref), (now.toMillis + 600000L, m))
                )
              ).map(_.get(code))
          }
        }
    }

  /** spiwakawaka の生のファイル（/api/repos/<名前空間>/<名前>/raw?ref=&path=）。 */
  private def fetch(base: String, ref: String, path: String, token: String): IO[Option[String]] =
    Uri.fromString(base).toOption.flatMap { u =>
      u.authority.map(a =>
        Uri.unsafeFromString(
          s"${u.scheme.fold("https")(_.value)}://${a.renderString}/api/repos${u.path.renderString}/raw"
        )
          .withQueryParam("ref", ref).withQueryParam("path", path)
      )
    } match {
      case None => IO.pure(None)
      case Some(uri) =>
        http.run(Request[IO](Method.GET, uri).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token))))
          .use(r =>
            // 全部を読んでから切ると、大きな応答でメモリを使うので、読む量を先に区切る
            if r.status.isSuccess then
              r.body.take(ErrorLinks.MaxFile + 1).compile.to(fs2.Chunk).map(c =>
                Option.when(c.size <= ErrorLinks.MaxFile)(new String(
                  c.toArray,
                  java.nio.charset.StandardCharsets.UTF_8
                ))
              )
            else IO.pure(None)
          )
          .timeout(5.seconds).handleError(_ => None)
    }
}

object ErrorLinks {

  /** 読むファイルの大きさの上限（バイト。超えたら読まない）。 */
  val MaxFile: Long = 2L * 1024 * 1024

  def create(cfg: ErrorConfig, http: Client[IO]): IO[ErrorLinks] =
    Ref.of[IO, Map[(String, String), (Long, Map[String, Int])]](Map.empty).map(new ErrorLinks(cfg, http, _))

  private val Def = "\"([A-Z][A-Z0-9_]{0,23}-\\d{3,5})\"".r

  /** ErrorCode.scala の各コードの行（1 始まり）。 */
  def codeLines(text: String): Map[String, Int] =
    text.linesIterator.zipWithIndex.flatMap((l, i) => Def.findFirstMatchIn(l).map(_.group(1) -> (i + 1))).toList
      .groupMapReduce(_._1)(_._2)(math.min)
}
