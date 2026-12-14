package skorimako.db

import sbirds.db.*
import cats.effect.*
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import doobie.postgres.circe.jsonb.implicits.*
import io.circe.Json
import skorimako.core.*
import skorimako.shared.*

import java.time.Instant
import java.util.UUID

/** ユーザー・グループ・セッション・ログイン途中の状態・APIキー・監査ログ。 */
final class UserStore(xa: Transactor[IO]) extends TxStore(xa) {

  private val userCols =
    fr"u.id, u.sub, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.timezone, u.idp_revoked_at is not null"

  // ---------------------------------------------------------------- ユーザー

  /**
   * ログイン時に作成・更新する。IdP（sruru）で止めた印は外す（ログインできた＝IdP が使ってよいと判断した）。
   * 管理者が手で付けた disabled は変えない。
   */
  def upsert(sub: String, name: String, email: Option[String], avatar: Option[String]): IO[User] = tx(
    sql"""insert into app_user (id, sub, name, email, avatar_url, last_login_at) values (${UUID.randomUUID()}, $sub, $name, $email, $avatar, now())
          on conflict (sub) do update set name = excluded.name, email = excluded.email,
            avatar_url = excluded.avatar_url, last_login_at = now(), idp_revoked_at = null, idp_revoked_reason = null
          returning id, sub, name, email, avatar_url, is_admin, disabled, timezone, idp_revoked_at is not null""".query[
      User
    ].unique
  )

  def find(id: UUID): IO[Option[User]] = tx(findC(id))

  def findC(id: UUID): ConnectionIO[Option[User]] =
    (fr"select" ++ userCols ++ fr"from app_user u where u.id = $id").query[User].option

  /** ログイン時に IdP の groups クレームで所属を置き換える。 */
  def syncGroups(userId: UUID, names: List[String]): IO[Unit] = tx {
    val ns = names.map(_.trim).filter(_.nonEmpty).distinct
    for {
      ids <- ns.traverse(n =>
        sql"""insert into user_group (id, name) values (${UUID.randomUUID()}, $n)
              on conflict (name) do update set name = excluded.name returning id""".query[UUID].unique
      )
      _ <- sql"delete from group_member where user_id = $userId".update.run
      _ <- ids.traverse_(g =>
        sql"insert into group_member (group_id, user_id) values ($g, $userId) on conflict do nothing".update.run
      )
    } yield ()
  }

  def groupsOf(userId: UUID): ConnectionIO[List[Group]] =
    sql"select g.id, g.name from user_group g join group_member m on m.group_id = g.id where m.user_id = $userId order by g.name"
      .query[Group].to[List]

  def withGroups(userId: UUID): IO[Option[(User, List[Group])]] =
    tx(findC(userId).flatMap(_.filter(_.active).traverse(u => groupsOf(u.id).map(u -> _))))

  /** 一覧（管理画面）。q で名前・メールを絞る。 */
  def list(q: Option[String], limit: Int = 500): IO[List[UserDto]] = tx {
    val where = q.map(_.trim).filter(_.nonEmpty).map(s =>
      fr"(u.name ilike ${"%" + s + "%"} or u.email ilike ${"%" + s + "%"})"
    ).toList
    (fr"""select u.id, u.name, u.email, u.avatar_url, u.is_admin, u.disabled, u.last_login_at,
                 coalesce((select array_agg(g.name order by g.name) from user_group g join group_member m on m.group_id = g.id where m.user_id = u.id), '{}'),
                 u.idp_revoked_at is not null
          from app_user u""" ++ Sql.whereAnd(where) ++ fr"order by u.name limit $limit")
      .query[(UUID, String, Option[String], Option[String], Boolean, Boolean, Option[Instant], List[String], Boolean)]
      .map((id, n, e, a, ad, d, l, g, r) => UserDto(id, n, e, a, ad, d, l, g, r)).to[List]
  }

  def update(id: UUID, isAdmin: Option[Boolean], disabled: Option[Boolean]): IO[Boolean] = tx {
    val sets = List(isAdmin.map(v => fr"is_admin = $v"), disabled.map(v => fr"disabled = $v")).flatten
    if sets.isEmpty then findC(id).map(_.isDefined)
    else
      for {
        n <- (fr"update app_user" ++ Sql.set(sets) ++ fr"where id = $id").update.run
        _ <- if disabled.contains(true) then sql"delete from session where user_id = $id".update.run
        else 0.pure[ConnectionIO]
      } yield n > 0
  }

  // ---------------------------------------------------------------- IdP（sruru）で使えなくなった利用者

  /** IdP で止める・戻す SQL（sbirds-lib の IdpRevokeSql）. */
  private val idp = IdpRevokeSql()

  /**
   * IdP で止める: 印を付け（付いていれば時刻はそのまま）、画面のセッションを消す。API キーは消さず、使うたびに印を見て断る。
   * 知らない sub は None。止めた人の id と、今回はじめて止めたか（監査ログを重ねないため）を返す。
   */
  def idpRevoke(sub: String, reason: String): IO[Option[(UUID, Boolean)]] =
    tx(idp.revoke(sub, reason)).map(_.map(r => (r.id, r.newly)))

  /** IdP で止めた印だけを外す（管理者が手で付けた disabled は変えない）。外した人の id を返す。 */
  def idpRestore(sub: String): IO[Option[UUID]] = tx(idp.restore(sub))

  /** IdP との照らし合わせに使う sub の一覧（止めた人も含める。開発用のログインの人は除く）。 */
  def oidcSubs: IO[List[String]] = tx(idp.subs())

  def updateMe(id: UUID, name: Option[String], timezone: Option[String]): IO[Unit] = tx {
    val sets = List(
      name.map(_.trim).filter(_.nonEmpty).map(v => fr"name = ${v.take(100)}"),
      timezone.map(v => fr"timezone = $v")
    ).flatten
    if sets.isEmpty then ().pure[ConnectionIO]
    else (fr"update app_user" ++ Sql.set(sets) ++ fr"where id = $id").update.run.void
  }

  def briefs(ids: List[UUID]): ConnectionIO[List[UserBrief]] =
    if ids.isEmpty then Nil.pure[ConnectionIO]
    else
      sql"select id, name, avatar_url from app_user where id = any(${ids.distinct.toArray})".query[UserBrief].to[List]

  // ---------------------------------------------------------------- セッション

  /** claims: OIDC でログインしたときの、アプリの一覧・アカウントの確かめに要る項目（LoginResult.sessionClaims）. */
  def createSession(hash: Array[Byte], userId: UUID, expires: Instant, claims: Option[String] = None): IO[Unit] = tx(
    sql"insert into session (token_hash, user_id, expires_at, sso_claims) values ($hash, $userId, $expires, $claims)".update.run.void
  )

  def findSession(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group])]] = tx(
    sql"select user_id from session where token_hash = $hash and expires_at > $now".query[UUID].option.flatMap {
      case None => none[(User, List[Group])].pure[ConnectionIO]
      case Some(uid) => findC(uid).flatMap(_.filter(_.active).traverse(u => groupsOf(u.id).map(u -> _)))
    }
  )

  /** セッションに持った項目（OIDC でログインしたとき. AppNames.fromStored で読む）. */
  def sessionClaims(hash: Array[Byte]): IO[Option[String]] =
    tx(sql"select coalesce(sso_claims, id_token) from session where token_hash = $hash".query[Option[
      String
    ]].option.map(_.flatten))

  def deleteSession(hash: Array[Byte]): IO[Unit] =
    tx(sql"delete from session where token_hash = $hash".update.run.void)

  def purgeExpired(now: Instant): IO[Unit] = tx(sql"delete from session where expires_at < $now".update.run *>
    sql"delete from login_state where created_at < now() - interval '1 hour'".update.run.void)

  // ---------------------------------------------------------------- ログイン途中の状態（OIDC）

  def saveLoginState(state: String, verifier: String, nonce: String, returnTo: String): IO[Unit] = tx(
    sql"insert into login_state (state, verifier, nonce, return_to) values ($state, $verifier, $nonce, $returnTo)".update.run.void
  )

  /** 取り出して消す（1回だけ使える）。 */
  def takeLoginState(state: String): IO[Option[(String, String, String)]] = tx(
    sql"""delete from login_state where state = $state and created_at > now() - interval '15 minutes'
          returning verifier, nonce, return_to""".query[(String, String, String)].option
  )

  // ---------------------------------------------------------------- APIキー

  def createKey(userId: UUID,
                name: String,
                prefix: String,
                hash: Array[Byte],
                scopes: List[String],
                expires: Option[Instant],
                streams: List[String] = Nil): IO[ApiKeyDto] = tx(
    (sql"""insert into api_key (id, user_id, name, prefix, key_hash, scopes, expires_at, streams)
          values (${UUID.randomUUID()}, $userId, $name, $prefix, $hash, ${scopes.toArray}, $expires, ${streams.toArray})
          returning """ ++ keyCols).query[ApiKeyDto].unique
  )

  def keys(userId: UUID): IO[List[ApiKeyDto]] = tx(
    (fr"select" ++ keyCols ++ fr"""from api_key
          where user_id = $userId and revoked_at is null order by created_at desc""").query[ApiKeyDto].to[List]
  )

  /** 自分の有効なキーの名前・書けるストリームを変える（None の項目は変えない）。無ければ None。 */
  def updateKey(userId: UUID, id: UUID, name: Option[String], streams: Option[List[String]]): IO[Option[ApiKeyDto]] =
    tx {
      val sets = List(name.map(v => fr"name = $v"), streams.map(v => fr"streams = ${v.toArray}")).flatten
      (fr"update api_key" ++ Sql.set(if sets.isEmpty then List(fr"name = name") else sets) ++
        fr"where id = $id and user_id = $userId and revoked_at is null returning" ++ keyCols).query[ApiKeyDto].option
    }

  private def keyCols = fr"id, name, prefix, scopes, created_at, expires_at, last_used_at, streams"

  def revokeKey(userId: UUID, id: UUID): IO[Boolean] = tx(
    sql"update api_key set revoked_at = now() where id = $id and user_id = $userId and revoked_at is null".update.run.map(
      _ > 0
    )
  )

  /** 有効なキー。最終使用日時は1分単位で記録する。 */
  def findKey(hash: Array[Byte], now: Instant): IO[Option[(User, List[Group], UUID, List[String], List[String])]] = tx(
    sql"""select k.id, k.user_id, k.scopes, k.streams from api_key k join app_user u on u.id = k.user_id
          where k.key_hash = $hash and k.revoked_at is null and (k.expires_at is null or k.expires_at > $now) and not u.disabled and u.idp_revoked_at is null"""
      .query[(UUID, UUID, List[String], List[String])].option.flatMap {
        case None => none.pure[ConnectionIO]
        case Some((kid, uid, scopes, streams)) =>
          for {
            _ <-
              sql"update api_key set last_used_at = $now where id = $kid and (last_used_at is null or last_used_at < $now - interval '1 minute')".update.run
            u <- findC(uid)
            gs <- groupsOf(uid)
          } yield u.map(x => (x, gs, kid, scopes, streams))
      }
  )

  // ---------------------------------------------------------------- 監査ログ

  def audit(actor: Option[UUID], via: String, action: String, target: Option[String], detail: Json): IO[Unit] = tx(
    sql"insert into audit_log (actor_id, via, action, target, detail) values ($actor, $via, $action, $target, $detail)".update.run.void
  )

  def auditLog(limit: Int): IO[List[AuditDto]] = tx(
    sql"""select a.id, a.at, u.id, u.name, u.avatar_url, a.via, a.action, a.target, a.detail
          from audit_log a left join app_user u on u.id = a.actor_id order by a.at desc limit $limit"""
      .query[(Long, Instant, Option[UUID], Option[String], Option[String], String, String, Option[String], Json)]
      .map((id, at, uid, un, ua, via, ac, t, d) =>
        AuditDto(
          id,
          at,
          (uid, un).mapN((i, n) => UserBrief(i, n, ua)),
          via,
          ac,
          t,
          d
        )
      ).to[List]
  )

  def purgeAudit(days: Int): IO[Int] =
    tx(sql"delete from audit_log where at < now() - make_interval(days => $days)".update.run)
}
