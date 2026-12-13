package skorimako.api

import cats.effect.*
import sbirds.db.JobLock
import sbirds.http.SecretRewrap
import skorimako.auth.SecretBox
import skorimako.shared.DestinationKind

/**
 * 通知先の秘密の値. 起動のときに lib の SecretRewrap で、保存した値を今の形にする（裏で 1 回. JobLock で 1 台だけ）:
 *  1. 平文のまま持っている受信 Webhook の URL（前の版で作った通知先）を暗号化して url_enc に移し、url を null にする.
 *  2. 前の形式（v1）・前の鍵（APP_SECRET_PREVIOUS）の値を、今の鍵の v2 に書き直す.
 */
object DestinationSecrets {

  /** 書き直す暗号文の列（行の鍵は id. 連携のトークンは利用者と相手）. url_enc は Plains から入る. */
  val Columns: List[SecretRewrap.Column] =
    List(SecretRewrap.Column("alert_destination", "secret"), SecretRewrap.IntegrationToken)

  /** 暗号文に移す平文の列（URL そのものが鍵の種類の url. 文脈は SecretBox.destinationUrl と同じ）. */
  val Plains: List[SecretRewrap.Plain] = List(
    SecretRewrap.Plain(
      "alert_destination",
      "url",
      "url_enc",
      where =
        Some(DestinationKind.all.filter(DestinationKind.secretUrl).map(k => s"'$k'").mkString("kind in (", ", ", ")"))
    )
  )

  def run(xa: doobie.Transactor[IO], lock: JobLock, box: SecretBox): IO[Unit] =
    SecretRewrap.run(xa, lock, box)(Columns, Plains)

  /**
   * 一覧・詳細で返す、URL そのものが鍵の通知先の URL（AlertStore に渡す）. 暗号文を開いて伏せる（開けなければ、その旨だけ）.
   * 移す前の平文の URL も伏せる.
   */
  def shownUrl(box: SecretBox)(id: java.util.UUID, plain: String, enc: Option[String]): String =
    box.reveal(enc, Some(plain), SecretBox.destinationUrl(id))
      .fold("（URL を読めません。設定し直してください）")(sbirds.auth.SecretBox.maskUrl)
}
