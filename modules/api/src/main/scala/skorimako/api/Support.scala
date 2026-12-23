package skorimako.api

import skorimako.core.*

import scala.concurrent.duration.*

final case class ApiConfig(
  adminGroups: Set[String],
  cookieSecure: Boolean,
  publicUrl: String,
  sessionTtl: FiniteDuration = 14.days,
  cookieName: String = "skorimako_session",
  devLogin: Boolean = false,
  timezone: String = sbirds.http.TimeZones.Default,
  retentionDays: Int = 30,
  flushSeconds: Int = 10,
  maxIngestBytes: Long = 32L * 1024 * 1024, // 送られてくる本文（圧縮したまま）の上限
  maxInflatedBytes: Long = 256L * 1024 * 1024, // 展開した後の上限
  maxIngestRows: Int = 100000, // JSON の1回の行数の上限
  maxRumBytes: Long = 256L * 1024, // RUM（だれでも送れる）の本文の上限
  maxRumInflatedBytes: Long = 1024L * 1024, // RUM の展開した後の上限
  maxRumEvents: Int = 200, // RUM の1回のイベントの数の上限
  rumPerMinute: Int = RateLimit.DefaultRumPerMinute, // RUM の IP ごとの1分あたりの回数（0 で制限しない）
  // 利用者が決めた通知先へつなぐときの決まり（SSRF の対策）. 既定は社内のネットワークまでで、loopback・リンクローカル（メタデータ）は断る
  webhookPolicy: sbirds.net.NetGuard.Policy = sbirds.net.NetGuard.Policy(sbirds.net.NetGuard.Allow.Private),
  version: String = "0.1.0",
  oauthClients: List[OAuthClient] = Nil,
  stui: Option[sbirds.links.LinkConfig] = None, // 連携する stui（skorimako をクライアントとして登録しておく）
  internalSecret: String = "", // ノード間の問い合わせの署名（APP_SECRET から）
  grpcPort: Int = 0,
  rateLimit: sbirds.http.RateLimitConfig = sbirds.http.RateLimitConfig())

/** 認可を求める外部のサービス（OAUTH_CLIENTS で登録する。stui がリンクの要約を読むため）。redirectUri は完全一致で照合する。 */
type OAuthClient = sbirds.oauth.OAuthClient
val OAuthClient = sbirds.oauth.OAuthClient

extension (s: AuthSession) {

  /**
   * 検索の権限（グループ）と、検索の同時実行の上限の単位（ユーザーごと）。システム管理者も、閲覧できるグループに入っていなければ見られない
   * （管理画面で、名前と閲覧できるグループだけを扱える）。
   */
  def viewer: skorimako.engine.Viewer =
    skorimako.engine.Viewer(admin = false, s.groups.map(_.name).toSet, Some(s.user.id.toString))

  /** 取り込みの権限。書くだけで中身は見えないので、システム管理者のキーは、閲覧を制限したストリームにも書ける。 */
  def ingestViewer: skorimako.engine.Viewer = viewer.copy(admin = s.isAdmin)
}

/** 処理の結果（失敗は AppError. sbirds.http.Res）. */
export sbirds.http.Res
