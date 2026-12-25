<script lang="scala">
import skorimako.web.*
import skorimako.web.parts.*
import skorimako.shared.*
import io.circe.Json
import io.circe.syntax.*

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

// アラート: ルールの一覧と状態、履歴、通知先（stui のチャンネル・受信 Webhook・DM、メール、Slack 互換・Webhook）、送信の記録
case class State(tab: RV[String] = RV(Router.query.v.get("tab").getOrElse("rules")),
                 rules: RV[List[AlertRuleDto]] = RV(Nil),
                 events: RV[List[AlertEventDto]] = RV(Nil),
                 dests: RV[List[DestinationDto]] = RV(Nil),
                 deliveries: RV[List[DeliveryDto]] = RV(Nil),
                 silences: RV[List[SilenceDto]] = RV(Nil),
                 integrations: RV[List[IntegrationDto]] = RV(Nil),
                 mReason: RV[String] = RV(""), mFrom: RV[String] = RV(""), mTo: RV[String] = RV(""),
                 editing: RV[Option[Option[UUID]]] = RV(None),
                 channels: RV[List[StuiChannelDto]] = RV(Nil),
                 dName: RV[String] = RV(""), dKind: RV[String] = RV(DestinationKind.Stui), dUrl: RV[String] = RV(""), dSecret: RV[String] = RV(""))

def initState() = State()

def mounted(s: State): Unit = { pageTitle("アラート"); load(s) }

def load(s: State): Unit = {
  Toasts.report(Api.get[List[AlertRuleDto]]("/api/alerts"))(s.rules := _)
  Api.get[List[AlertEventDto]]("/api/alerts/events?limit=200").foreach(s.events := _)
  Api.get[List[DestinationDto]]("/api/destinations").foreach(s.dests := _)
  if (Store.admin) Api.get[List[DeliveryDto]]("/api/deliveries?limit=200").foreach(s.deliveries := _)
  Api.get[List[SilenceDto]]("/api/silences?all=true").foreach(s.silences := _)
  Api.get[List[IntegrationDto]]("/api/integrations").foreach { is =>
    s.integrations := is
    // stui と連携していれば、チャンネルの通知先の表示と選択のために、参加しているチャンネルを読む
    if (is.exists(i => i.provider == "stui" && i.connected)) Api.get[List[StuiChannelDto]]("/api/integrations/stui/channels").foreach(s.channels := _)
  }
}

def cond(r: AlertRuleDto): String =
  if (r.mode == AlertMode.Absence) s"直近${r.periodMinutes}分にデータが来ない" + r.groupBy.map(g => s"（$g ごと）").getOrElse("")
  else if (r.mode == AlertMode.Sql) s"SQL の値 ${r.op} ${Fmt.num(r.threshold)}"
  else {
    val what = if (r.agg == "count") "件数" else s"${r.agg}(${r.field.getOrElse("")})"
    val by = r.groupBy.map(g => s"（$g ごと）").getOrElse("")
    s"直近${r.periodMinutes}分の$what$by ${r.op} ${Fmt.num(r.threshold)}"
  }

def stateCls(r: AlertRuleDto): String = "state " + (if (!r.enabled) "off" else r.state)
def stateLabel(r: AlertRuleDto): String = if (!r.enabled) "停止中" else AlertState.label(r.state)
def flags(r: AlertRuleDto): String = List(r.ack.map(a => "👀 " + a.by.map(_.name).getOrElse("")), r.silencedUntil.map(_ => "🔕")).flatten.mkString(" ")

def stuiDm(s: State): Unit = Store.me.v.foreach { me =>
  Toasts.report(Api.post[DestinationDto]("/api/destinations", DestinationReq(s"${me.name} の ${AppNames.nameOf("stui")} の DM", DestinationKind.StuiDm, "", None, Some(me.id)).asJson)) { _ =>
    Toasts.show(s"自分の ${AppNames.nameOf("stui")} の DM を通知先に足しました"); load(s)
  }
}
def stuiReady(s: State) = s.integrations.mapC(_.exists(i => i.provider == "stui" && i.connected))
def stuiConfigured(s: State) = s.integrations.mapC(_.exists(_.provider == "stui"))
def mine(d: DestinationDto): Boolean = d.targetUser.exists(u => Store.me.v.exists(_.id == u.id))
def canEdit(d: DestinationDto): Boolean = Store.admin || mine(d)

def addSilence(s: State): Unit = {
  val a = new scala.scalajs.js.Date(s.mFrom.v).getTime(); val b = new scala.scalajs.js.Date(s.mTo.v).getTime()
  if (a.isNaN || b.isNaN || a >= b) Toasts.show("始まりと終わりを正しく入れてください", error = true)
  else Toasts.report(Api.post[Json]("/api/silences", SilenceReq(None, s.mReason.v.trim, Some(Timestamp(new scala.scalajs.js.Date(a).toISOString())),
    Some(Timestamp(new scala.scalajs.js.Date(b).toISOString())), None).asJson)) { _ => s.mReason := ""; load(s) }
}
def endSilence(s: State, x: SilenceDto): Unit = Toasts.report(Api.delete(s"/api/silences/${x.id}"))(_ => load(s))
def active(x: SilenceDto): Boolean = x.endsAt.toEpochMilli > scala.scalajs.js.Date.now() && x.startsAt.toEpochMilli <= scala.scalajs.js.Date.now()
def upcoming(x: SilenceDto): Boolean = x.startsAt.toEpochMilli > scala.scalajs.js.Date.now()

def toggle(s: State, r: AlertRuleDto): Unit =
  Toasts.report(Api.put[AlertRuleDto](s"/api/alerts/${r.id}", r.toReq.copy(enabled = !r.enabled).asJson))(_ => load(s))

def editDest(s: State, d: Option[DestinationDto]): Unit = {
  val kind = d.map(_.kind).getOrElse(if (stuiReady(s).v) DestinationKind.StuiChannel else DestinationKind.Stui)
  s.dName := d.map(_.name).getOrElse(""); s.dKind := kind; s.dUrl := d.map(_.url).getOrElse(""); s.dSecret := ""
  s.editing := Some(d.map(_.id))
}

def saveDest(s: State): Unit = s.editing.v.foreach { id =>
  val secret = if (s.dKind.v == DestinationKind.Webhook && s.dSecret.v.nonEmpty) Some(s.dSecret.v) else if (id.isEmpty) None else if (s.dKind.v != DestinationKind.Webhook) Some("") else None
  val req = DestinationReq(s.dName.v, s.dKind.v, s.dUrl.v, secret).asJson
  val f = id match {
    case Some(x) => Api.put[DestinationDto](s"/api/destinations/$x", req)
    case None    => Api.post[DestinationDto]("/api/destinations", req)
  }
  Toasts.report(f) { _ => s.editing := None; load(s) }
}

def test(d: DestinationDto): Unit = Toasts.report(Api.post[Json](s"/api/destinations/${d.id}/test"))(_ => Toasts.show(s"「${d.name}」に試しに送りました"))

def removeDest(s: State, d: DestinationDto): Unit = Dialog.confirm(s"通知先「${d.name}」を削除しますか？（ルールからも外れます）", "削除する") {
  Toasts.report(Api.delete(s"/api/destinations/${d.id}"))(_ => load(s))
}

def evIcon(e: AlertEventDto): String = e.state match { case "firing" => "🔴"; case "resolved" => "✅"; case "acknowledged" => "👀"; case _ => "⚠️" }
def tabCls(s: State, t: String) = s.tab.mapC(x => if (x == t) "active" else "")
def isTab(s: State, t: String) = s.tab.mapC(_ == t)
def setTab(s: State, t: String): Unit = { s.tab := t; Query.replace("tab" -> Some(t)) }
def isWebhook(s: State) = s.dKind.mapC(_ == DestinationKind.Webhook)
def isStui(s: State) = s.dKind.mapC(_ == DestinationKind.Stui)
def isSecretUrl(s: State) = s.dKind.mapC(DestinationKind.secretUrl)
def isChannel(s: State) = s.dKind.mapC(_ == DestinationKind.StuiChannel)
def isEmail(s: State) = s.dKind.mapC(_ == DestinationKind.Email)
def isUrl(s: State) = s.dKind.mapC(k => k != DestinationKind.StuiChannel && k != DestinationKind.Email)
// 選べる種類（stui のチャンネルは連携しているときだけ. 編集中の通知先の種類は残す）
def kinds(s: State) = s.integrations.mapC(_ => DestinationKind.all.filter(k => k != DestinationKind.StuiDm && (k != DestinationKind.StuiChannel || stuiReady(s).v || s.dKind.v == k)))
def kindLabel(k: String): String = DestinationKind.label(k, AppNames.nameOf("stui"))
// 通知先の行に出す宛先（stui のチャンネルは名前、DM は出さない）
def where(s: State, d: DestinationDto): String = d.kind match {
  case DestinationKind.StuiChannel => s.channels.v.find(_.id == d.url).map("#" + _.name).getOrElse("（参加していないチャンネル）")
  case DestinationKind.StuiDm => ""
  case _ => d.url
}
def status(d: DeliveryDto): String = d.status match { case "sent" => "送信済み"; case "pending" => "送信待ち"; case "failed" => "失敗"; case "skipped" => "送らなかった"; case x => x }
</script>

<template>
  <div class="page">
    <div class="toolbar"><h1 class="grow">アラート</h1><button class="primary" @click='Store.go("/alerts/new")'>＋ ルールを作る</button></div>
    <nav class="tabs">
      <button :class='tabCls(s, "rules")' @click='setTab(s, "rules")'>ルール</button>
      <button :class='tabCls(s, "events")' @click='setTab(s, "events")'>履歴</button>
      <button :class='tabCls(s, "dests")' @click='setTab(s, "dests")'>通知先</button>
      <button :class='tabCls(s, "silences")' @click='setTab(s, "silences")'>ミュート</button>
      <button v-if="Store.isAdmin" :class='tabCls(s, "deliveries")' @click='setTab(s, "deliveries")'>送信の記録</button>
    </nav>

    <div v-if='isTab(s, "rules")'>
      <p v-if="s.rules.mapC(_.isEmpty)" class="empty">ルールはまだありません。ログの件数・メトリクスの値などに閾値を決めて、{{ AppNames.of("stui") }} などに知らせられます。</p>
      <div v-else class="table-wrap">
        <table class="list">
          <thead><tr><th>状態</th><th>名前</th><th>対象</th><th>条件</th><th>値</th><th>評価</th><th></th></tr></thead>
          <tbody>
            <tr v-for="r in s.rules" :key="r.id" class="clickable" @click='Store.go("/alerts/" + r.id)'>
              <td class="nowrap"><span :class="stateCls(r)">{{ stateLabel(r) }}</span></td>
              <td><b>{{ r.name }}</b> <span class="small">{{ flags(r) }}</span></td>
              <td class="small">{{ StreamType.label(r.streamType) }} / {{ r.stream }}</td>
              <td class="small">{{ cond(r) }}</td>
              <td>{{ r.lastValue.map(v => Fmt.num(v)).getOrElse("-") }}</td>
              <td class="small muted nowrap">{{ r.lastEvalAt.map(Fmt.ago).getOrElse("まだ") }}・{{ r.everyMinutes }}分ごと</td>
              <td @click.stop="()"><button class="small" @click="toggle(s, r)">{{ if (r.enabled) "止める" else "動かす" }}</button></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <div v-if='isTab(s, "events")'>
      <p v-if="s.events.mapC(_.isEmpty)" class="empty">履歴はまだありません</p>
      <div v-for="e in s.events" :key="e.id" class="ev row" @click='Store.go("/alerts/" + e.ruleId)'>
        <span>{{ evIcon(e) }}</span><span class="grow">{{ e.message }}</span><span class="muted small nowrap" :title="Fmt.dateTime(e.at)">{{ Fmt.at(e.at) }}</span>
      </div>
    </div>

    <div v-if='isTab(s, "dests")'>
      <div class="hint">
        <b>{{ AppNames.of("stui") }} のチャンネル</b>: 設定で {{ AppNames.of("stui") }} と連携すると、自分が参加しているチャンネルを選べます。通知先を保存した人の連携で、{{ AppNames.of("stui") }} のボットとして投稿します。<br>
        <b>{{ AppNames.of("stui") }}（受信 Webhook）</b>: {{ AppNames.of("stui") }} のチャンネルの ⚙ →「連携・定期メッセージ」で受信 Webhook を作り、表示された URL を貼ります。<br>
        <b>メール</b>: 宛先のアドレスに送ります（カンマ区切りで {{ DestinationKind.MaxEmails }} 件まで）。<br>
        <b>Slack・Mattermost 互換</b>: Incoming Webhook の URL。<b>Webhook</b>: JSON を POST します（署名の鍵を決めると <code>X-Skorimako-Signature: sha256=…</code> を付けます）。
      </div>
      <div v-for="d in s.dests" :key="d.id" class="panel row">
        <b>{{ d.name }}</b><span class="badge">{{ kindLabel(d.kind) }}</span><span class="muted small grow url">{{ s.channels.mapC(_ => where(s, d)) }}</span>
        <span v-for="u in d.targetUser.toList" class="small">{{ if (d.kind == DestinationKind.StuiChannel) "連携: " + u.name else "→ " + u.name }}</span>
        <template v-if="canEdit(d)">
          <button class="small" @click="test(d)">試しに送る</button>
          <button class="small" @click="editDest(s, Some(d))">編集</button>
          <button class="small danger" @click="removeDest(s, d)">削除</button>
        </template>
      </div>
      <p class="row">
        <button v-if="Store.isAdmin" @click="editDest(s, None)">＋ 通知先を追加</button>
        <button v-if="stuiReady(s)" @click="stuiDm(s)">＋ 自分の {{ AppNames.of("stui") }} の DM を通知先にする</button>
      </p>
      <p v-if="stuiConfigured(s).mapC(c => c && !stuiReady(s).v)" class="muted small">自分の {{ AppNames.of("stui") }} の DM に知らせるには、
        <a href="/settings" @click.prevent='Store.go("/settings")'>設定</a>で {{ AppNames.of("stui") }} と連携してください。</p>
      <p v-if="Store.isAdmin.mapC(!_)" class="muted small">通知先の追加・変更は管理者が行います（自分宛ての {{ AppNames.of("stui") }} の DM は誰でも追加できます）。</p>
    </div>

    <div v-if='isTab(s, "silences")'>
      <p class="muted small">ミュートの間も評価と履歴は続け、通知だけ止めます。ルールごとのミュートはルールの画面で、すべてのルールのミュート（メンテナンスの時間帯）は管理者がここで決めます。</p>
      <div v-for="x in s.silences" :key="x.id" class="panel row">
        <span>{{ if (active(x)) "🔕 ミュート中" else if (upcoming(x)) "⏳ 予定" else "終わり" }}</span>
        <b>{{ x.ruleName.getOrElse("すべてのルール") }}</b>
        <span class="small">{{ Fmt.dateTime(x.startsAt) }} 〜 {{ Fmt.dateTime(x.endsAt) }}</span>
        <span class="muted small grow">{{ x.reason }}{{ x.createdBy.map(u => "（" + u.name + "）").getOrElse("") }}</span>
        <button v-if="active(x) || upcoming(x)" class="small" @click="endSilence(s, x)">終える</button>
      </div>
      <form v-if="Store.isAdmin" class="panel" @submit.prevent="addSilence(s)">
        <h3>メンテナンスの時間帯（すべてのルール）</h3>
        <div class="row">
          <label class="field"><span>始まり</span><input type="datetime-local" v-model="s.mFrom"></label>
          <label class="field"><span>終わり</span><input type="datetime-local" v-model="s.mTo"></label>
          <label class="field grow"><span>理由</span><input type="text" v-model="s.mReason" placeholder="DB の更新作業"></label>
        </div>
        <button type="submit" class="primary">ミュートを決める</button>
      </form>
    </div>

    <div v-if='isTab(s, "deliveries")' class="table-wrap">
      <table class="list">
        <thead><tr><th>日時</th><th>ルール</th><th>種類</th><th>通知先</th><th>結果</th><th>試行</th><th>エラー</th></tr></thead>
        <tbody>
          <tr v-for="d in s.deliveries" :key="d.id">
            <td class="small nowrap">{{ Fmt.dateTime(d.createdAt) }}</td><td>{{ d.ruleName }}</td><td class="small">{{ d.state }}</td>
            <td>{{ d.destination }}</td><td class="small">{{ status(d) }}</td><td>{{ d.attempts }}</td><td class="small error">{{ d.lastError.getOrElse("") }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <Modal v-for="e in s.editing.mapC(_.toList)" :onClose="_ => s.editing := None">
      <h2>{{ if (e.isDefined) "通知先を変える" else "通知先を追加" }}</h2>
      <label class="field"><span>名前</span><input type="text" v-model="s.dName" :placeholder='AppNames.nameOf("stui") + " #運用"'></label>
      <label class="field"><span>種類</span><select v-model="s.dKind"><option v-for="k in kinds(s)" :value="k">{{ kindLabel(k) }}</option></select></label>
      <template v-if="isChannel(s)">
        <label class="field"><span>チャンネル</span><select v-model="s.dUrl"><option value="">（選んでください）</option><option v-for="c in s.channels" :value="c.id">{{ (if (c.kind == "private") "🔒 " else "#") + c.name }}</option></select></label>
        <p class="muted small">自分が参加しているチャンネルだけを選べます。保存した人（あなた）の {{ AppNames.of("stui") }} の連携で投稿するので、連携をやめたり、チャンネルを抜けたりすると届かなくなります。</p>
      </template>
      <label v-if="isEmail(s)" class="field"><span>宛先のメールアドレス</span><textarea v-model="s.dUrl" rows="3" placeholder="ops@example.com, oncall@example.com"></textarea></label>
      <label v-if="isUrl(s)" class="field"><span>URL</span><input type="url" v-model="s.dUrl" placeholder="https://stui.example.com/hooks/…"></label>
      <p v-if="isStui(s)" class="muted small">{{ AppNames.of("stui") }} の受信 Webhook の URL（{{ AppNames.of("stui") }} の URL/hooks/…）を貼ります。</p>
      <p v-if="isSecretUrl(s)" class="muted small">保存した URL は暗号化して持ち、伏せて表示します（伏せたまま保存すると今の URL のままです。変えるときだけ入れ直します）。</p>
      <label v-if="isWebhook(s)" class="field"><span>署名の鍵（任意。変えるときだけ入力）</span><input type="text" v-model="s.dSecret"></label>
      <div class="actions"><button @click="s.editing := None">キャンセル</button><button class="primary" @click="saveDest(s)">保存</button></div>
    </Modal>
  </div>
</template>

<style scoped>
.ev { padding: .4rem .2rem; border-bottom: 1px solid var(--line); font-size: .88rem; cursor: pointer; }
.ev:hover { background: var(--hover); }
.url { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
