package skorimako.auth

import java.util.UUID

/** skorimako の APIキー（sko_ で始まる）. */
object ApiKeys extends sbirds.auth.ApiKeys("sko_")

/** skorimako の秘密の値の暗号化（鍵の salt は skorimako 固有. 変えると保存済みの値を復号できなくなる）. */
object SecretBox {
  def apply(secret: String, previous: List[String] = Nil): sbirds.auth.SecretBox =
    new sbirds.auth.SecretBox(secret, "skorimako-secret-box:", previous)

  /** 通知先の Webhook の署名の鍵（alert_destination.secret）の文脈. */
  def destinationSecret(id: UUID): String = sbirds.auth.SecretBox.context("alert_destination", "secret", id)

  /** 通知先の URL（alert_destination.url_enc. 受信 Webhook の URL のように、URL そのものが鍵のもの）の文脈. */
  def destinationUrl(id: UUID): String = sbirds.auth.SecretBox.context("alert_destination", "url_enc", id)

}

type SecretBox = sbirds.auth.SecretBox
