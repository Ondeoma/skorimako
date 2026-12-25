package skorimako.api

import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import sbirds.auth.{IdpProfile, UserEventHandler}
import skorimako.db.UserStore

/**
 * IdP（sruru）で使えなくなった・戻った・値が変わった利用者の処理（知らせ `/auth/user-events` と 1 日 1 回の照らし合わせから呼ばれる）。
 * 止める: 印（idp_revoked_at）を付け、画面のセッションを消す。API キー（取り込み・OAuth の連携・MCP）は消さず、使うたびに印を見て断る。
 * 戻す: 印だけを外す（管理者が手で付けた disabled は変えない）。何度呼ばれても同じ結果になり、知らない sub は何もしない。
 * 監査ログは、状態が変わったときだけ残す（照らし合わせで毎日呼ばれるため）。
 * 値が変わった: 名前・メールアドレス・アイコンの URL を、ログインを待たずに合わせる。
 */
final class IdpUserEvents(users: UserStore) extends UserEventHandler {

  def revoked(sub: String, reason: String): IO[Unit] =
    users.idpRevoke(sub, reason).flatMap {
      case Some((id, true)) =>
        users.audit(Some(id), "idp", "user.idp_revoked", None, Json.obj("reason" -> reason.asJson))
      case _ => IO.unit
    }

  def restored(sub: String): IO[Unit] =
    users.idpRestore(sub).flatMap(_.traverse_(id =>
      users.audit(Some(id), "idp", "user.idp_restored", None, Json.obj())
    ))

  override def updated(sub: String, claims: Json): IO[Unit] = users.updateFromIdp(sub, IdpProfile.of(claims))
}
