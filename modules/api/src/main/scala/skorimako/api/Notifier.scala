package skorimako.api

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import io.circe.Json
import org.http4s.*
import org.http4s.client.Client
import org.http4s.headers.`Content-Type`
import sbirds.auth.Crypto
import sbirds.net.NetGuard
import skorimako.auth.SecretBox
import skorimako.engine.Stats
import skorimako.shared.*

import java.nio.charset.StandardCharsets
import java.util.UUID
import scala.concurrent.duration.*

/**
 * 通知の中身（アラート・エラーで共通）。見出しは「icon [label] name」、本文は detail と where。
 * event は Webhook の X-Skorimako-Event（alert.firing・error.new など）、webhook は Webhook に送る JSON。
 * what は通知の種類の名前（メールの末尾に出す: アラート・エラー）。
 */
final case class Notice(event: String,
                        icon: String,
                        label: String,
                        name: String,
                        detail: String,
                        where: String,
                        url: String,
                        linkLabel: String,
                        webhook: Json,
                        what: String) {
  def title: String = s"$icon [$label] $name"
  def text: String = List(detail, where).filter(_.nonEmpty).mkString("\n")
}

/**
 * 送り先（alert_destination の行と、送信待ちの ID）。urlEnc は暗号化した URL（あれば url より先に使う）、secret は暗号化した署名の鍵。
 */
final case class NoticeTarget(deliveryId: UUID,
                              destinationId: UUID,
                              kind: String,
                              url: String,
                              urlEnc: Option[String],
                              secret: Option[String],
                              targetUserId: Option[UUID])

/**
 * 通知先（stui のチャンネル・DM・受信 Webhook、メール、Slack 互換、Webhook）へ送る。
 * http は利用者が決めた通知先へ送るクライアント（Main で NetGuard.client から作る。リダイレクトは追わない）。
 * mailer はメールの通知先に送る（SMTP_HOST が未設定なら None で、メールの通知先には送らない）。
 */
final class Notifier(http: Client[IO],
                     box: SecretBox,
                     cfg: ApiConfig,
                     stui: StuiClient,
                     stats: Stats,
                     mailer: Option[sbirds.mail.Mailer]) {

  /**
   * 通知先へつないでよいか（cfg.webhookPolicy: 既定は社内のネットワークまで許し、loopback・リンクローカル（メタデータ）は断る。
   * WEBHOOK_DENY_PRIVATE=true なら外のアドレスだけ）。
   */
  def allowedHost(url: String): IO[Boolean] = NetGuard.isAllowed(url, cfg.webhookPolicy)

  /** メールの件名と本文（プレーンテキスト）。 */
  def mail(n: Notice): (String, String) =
    (s"[skorimako] ${n.title}", s"${n.text}\n\n${n.url}\n\n-- \nskorimako の${n.what}の通知です（通知先: メール）。\n")

  /** 通知の本文。stui は Markdown、Slack は mrkdwn、webhook は JSON。 */
  def payload(kind: String, n: Notice): Json = kind match {
    case DestinationKind.Webhook => n.webhook
    case DestinationKind.Slack =>
      Json.obj(
        "username" -> Json.fromString("skorimako"),
        "text" ->
          Json.fromString(s"${n.icon} *[${n.label}] ${n.name}*\n${n.detail}\n${n.where}  <${n.url}|${n.linkLabel}>")
      )
    case _ =>
      Json.obj(
        "username" -> Json.fromString("skorimako"),
        "text" ->
          Json.fromString(s"${n.icon} **[${n.label}] ${n.name}**\n${n.detail}\n${n.where}  [${n.linkLabel}](${n.url})")
      )
  }

  def send(t: NoticeTarget, n: Notice): IO[OutboxResult] =
    sendRaw(t, n).flatTap { r =>
      val result = r match {
        case OutboxResult.Sent => "sent"
        case _: OutboxResult.Skip => "skipped"
        case _: OutboxResult.Retry => "retry"
      }
      IO(stats.inc("skorimako_alert_notifications_total", Map("result" -> result)))
    }

  /** 暗号化した URL を開く（移す前は平文の URL. 開けなければ送らない. 送り直しても同じ）。 */
  private def sendRaw(t0: NoticeTarget, n: Notice): IO[OutboxResult] =
    box.reveal(t0.urlEnc, Some(t0.url), SecretBox.destinationUrl(t0.destinationId)).fold(
      IO.pure(OutboxResult.Skip("通知先の URL を読めません（APP_SECRET が保存したときと違います。通知先を設定し直してください）"))
    )(u => sendOpened(t0.copy(url = u), n))

  private def sendOpened(t: NoticeTarget, n: Notice): IO[OutboxResult] =
    t.kind match {
      case DestinationKind.StuiDm =>
        t.targetUserId match {
          case None => IO.pure(OutboxResult.Skip("宛先の人がいません"))
          case Some(u) =>
            stui.notify(u, payload(DestinationKind.Stui, n).hcursor.get[String]("text").getOrElse(n.text))
        }
      case DestinationKind.StuiChannel =>
        t.targetUserId match {
          case None => IO.pure(OutboxResult.Skip("通知先を作った人がいません（通知先を設定し直してください）"))
          case Some(u) => stui.notifyChannel(u, t.url, n.title, n.text, n.url)
        }
      case DestinationKind.Email => sendMail(t, n)
      case _ => sendHttp(t, n)
    }

  /** メールで送る（宛先ごとに 1 通. 途中で失敗したら送り直す. 送り直しでは、届いた宛先にも重ねて届くことがある）。 */
  private def sendMail(t: NoticeTarget, n: Notice): IO[OutboxResult] =
    (mailer, DestinationKind.emails(t.url)) match {
      case (None, _) => IO.pure(OutboxResult.Skip("メールの送信が設定されていません（SMTP_HOST など）"))
      case (_, Left(e)) => IO.pure(OutboxResult.Skip(e))
      case (Some(m), Right(to)) =>
        val (subject, body) = mail(n)
        to.traverse_(a => m.send(sbirds.mail.Mail(a, "", subject, body))).timeout(60.seconds).attempt.map {
          case Right(_) => OutboxResult.Sent
          // 宛先のアドレスを SMTP のサーバーが受け付けない（送り直しても同じ）
          case Left(e: jakarta.mail.SendFailedException) if Option(e.getInvalidAddresses).exists(_.nonEmpty) =>
            OutboxResult.Skip("宛先のアドレスを受け付けられませんでした")
          case Left(e) => OutboxResult.Retry(s"メールを送れませんでした（${e.getClass.getSimpleName}）")
        }
    }

  private def sendHttp(t: NoticeTarget, n: Notice): IO[OutboxResult] =
    allowedHost(t.url).flatMap {
      case false => IO.pure(OutboxResult.Skip("送信先が内部のネットワークのため送りませんでした"))
      case true =>
        val body = payload(t.kind, n).noSpaces
        val sig =
          t.secret.flatMap(box.decrypt(_, SecretBox.destinationSecret(t.destinationId))).map(k =>
            "sha256=" + Crypto.hmacHex(k, body.getBytes(StandardCharsets.UTF_8))
          )
        Uri.fromString(t.url).toOption match {
          case None => IO.pure(OutboxResult.Skip("URL が正しくありません"))
          case Some(uri) =>
            // 署名した文字列をそのまま送る（circe のエンコーダーを通すと JSON の文字列として包まれてしまう）
            val req = Request[IO](Method.POST, uri).withEntity(body)(using EntityEncoder.stringEncoder)
              .withContentType(`Content-Type`(MediaType.application.json))
              .putHeaders(
                "User-Agent" -> "skorimako-alert",
                "X-Skorimako-Event" -> n.event,
                "X-Skorimako-Delivery" -> t.deliveryId.toString
              )
            val signed = sig.fold(req)(s => req.putHeaders("X-Skorimako-Signature" -> s))
            http.run(signed).use(r => IO.pure(r.status.code)).timeout(15.seconds).attempt.map {
              case Right(c) if c >= 200 && c < 300 => OutboxResult.Sent
              case Right(c) if c == 404 || c == 410 => OutboxResult.Skip(s"HTTP $c")
              case Right(c) => OutboxResult.Retry(s"HTTP $c")
              case Left(_: java.util.concurrent.TimeoutException) => OutboxResult.Retry("時間切れ")
              // 確かめた後に名前の向き先が変わったとき（http は確かめた IP にそのままつなぐ）
              case Left(_: NetGuard.Rejected) => OutboxResult.Skip("送信先が内部のネットワークのため送りませんでした")
              case Left(_) => OutboxResult.Retry("接続できませんでした")
            }
        }
    }
}
