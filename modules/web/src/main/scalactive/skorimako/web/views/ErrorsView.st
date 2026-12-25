<script lang="scala">
import skorimako.web.*
import skorimako.web.parts.*
import skorimako.shared.*
import io.circe.syntax.*

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

// エラー: 例外・エラーのログを種類ごとにまとめた一覧（サービス・環境・状態・期間で絞る. 回数の小さなグラフ）と、通知の設定
case class State(tab: RV[String] = RV(Router.query.v.get("tab").getOrElse("list")),
                 list: RV[List[ErrorGroupDto]] = RV(Nil),
                 facets: RV[ErrorFacetsDto] = RV(ErrorFacetsDto(Nil, Nil)),
                 env: RV[String] = RV(Router.query.v.get("environment").getOrElse("")),
                 status: RV[String] = RV(Router.query.v.get("status").getOrElse(ErrorStatus.Open)),
                 sort: RV[String] = RV(Router.query.v.get("sort").getOrElse("count")),
                 q: RV[String] = RV(Router.query.v.get("q").getOrElse("")),
                 loading: RV[Boolean] = RV(false),
                 setting: RV[ErrorNotifyDto] = RV(ErrorNotifyDto(Nil, true, true, true, 60, Nil)),
                 nServices: RV[String] = RV(""),
                 nInterval: RV[String] = RV("60"),
                 dests: RV[List[DestinationDto]] = RV(Nil),
                 deliveries: RV[List[ErrorDeliveryDto]] = RV(Nil))

def initState() = State()

def mounted(s: State): Unit = {
  pageTitle("エラー")
  search(s)
  Store.onReload(search(s))
  loadNotify(s)
}

def search(s: State): Unit = {
  val (start, end) = Store.range.v.micros
  s.loading := true
  Query.replace("tab" -> Some(s.tab.v).filter(_ != "list"), "environment" -> Some(s.env.v), "status" -> Some(s.status.v), "sort" -> Some(s.sort.v).filter(_ != "count"), "q" -> Some(s.q.v.trim))
  Api.get[ErrorFacetsDto]("/api/errors/facets").foreach(s.facets := _)
  Api.get[List[ErrorGroupDto]]("/api/errors" + Api.query("start" -> Some(start.toString), "end" -> Some(end.toString),
    "service" -> Some(Store.service.v).filter(_.nonEmpty), "environment" -> Some(s.env.v).filter(_.nonEmpty),
    "status" -> Some(s.status.v).filter(_.nonEmpty), "sort" -> Some(s.sort.v), "q" -> Some(s.q.v.trim).filter(_.nonEmpty), "limit" -> Some("200"))).onComplete {
    case Success(xs) => s.loading := false; s.list := xs
    case Failure(e) => s.loading := false; Toasts.error(e)
  }
}

def loadNotify(s: State): Unit = {
  Api.get[ErrorNotifyDto]("/api/errors/notify").foreach { n =>
    s.setting := n; s.nServices := n.services.mkString(", "); s.nInterval := n.intervalMinutes.toString
  }
  Api.get[List[DestinationDto]]("/api/destinations").foreach(s.dests := _)
  if (Store.admin) Api.get[List[ErrorDeliveryDto]]("/api/errors/deliveries?limit=100").foreach(s.deliveries := _)
}

def saveNotify(s: State): Unit = {
  val n = s.setting.v.copy(services = s.nServices.v.split("[,\\s]+").map(_.trim).filter(_.nonEmpty).toList,
    intervalMinutes = s.nInterval.v.toIntOption.getOrElse(60))
  Toasts.report(Api.put[ErrorNotifyDto]("/api/errors/notify", n.asJson)) { x => s.setting := x; Toasts.show("エラーの通知の設定を保存しました") }
}

def toggleDest(s: State, id: UUID): Unit = {
  val ds = s.setting.v.destinationIds
  s.setting := s.setting.v.copy(destinationIds = if (ds.contains(id)) ds.filterNot(_ == id) else ds :+ id)
}
def destOn(s: State, id: UUID) = s.setting.mapC(_.destinationIds.contains(id))
def setFlag(s: State, k: String, v: Boolean): Unit = s.setting := (k match {
  case "new" => s.setting.v.copy(notifyNew = v)
  case "regression" => s.setting.v.copy(notifyRegression = v)
  case _ => s.setting.v.copy(notifySpike = v)
})
def flag(s: State, k: String) = s.setting.mapC(n => k match { case "new" => n.notifyNew; case "regression" => n.notifyRegression; case _ => n.notifySpike })

def setStatus(s: State, v: String): Unit = { s.status := v; search(s) }
def statusCls(s: State, v: String) = s.status.mapC(x => if (x == v) "chip active" else "chip")
def tabCls(s: State, t: String) = s.tab.mapC(x => if (x == t) "active" else "")
def isTab(s: State, t: String) = s.tab.mapC(_ == t)
def setTab(s: State, t: String): Unit = { s.tab := t; Query.replace("tab" -> Some(t).filter(_ != "list")) }
def pickService(s: State, v: String): Unit = Store.setService(v)
def pickEnv(s: State, v: String): Unit = { s.env := v; search(s) }
def pickSort(s: State, v: String): Unit = { s.sort := v; search(s) }

val statuses: List[(String, String)] = List(ErrorStatus.Open -> "未対応", ErrorStatus.Resolved -> "対応済み", ErrorStatus.Ignored -> "無視", "" -> "すべて")
val sorts: List[(String, String)] = List("count" -> "回数の多い順", "recent" -> "最後に出た順", "new" -> "初めて出た順")

def stateCls(g: ErrorGroupDto): String = "state " + (g.status match { case ErrorStatus.Open => "firing"; case ErrorStatus.Ignored => "off"; case _ => "" })
def what(g: ErrorGroupDto): String = List(g.errorCode, Some(g.exceptionType.split('.').last).filter(_.nonEmpty)).flatten.mkString(" ・ ")
def isNew(g: ErrorGroupDto): Boolean = g.firstSeen.toEpochMilli >= Store.range.v.micros._1 / 1000
def version(v: String): String = if (v.isEmpty || v == "dev") "版が不明" else v.take(20)
/** 回数の小さなグラフ（区切りごとの高さ %）. */
def bars(g: ErrorGroupDto): List[String] = {
  val mx = math.max(1L, g.spark.maxOption.getOrElse(1L))
  g.spark.map(n => if (n == 0) "height:0" else s"height:${math.max(8, n * 100 / mx)}%")
}
def services(s: State) = s.facets.mapC(_.services)
def envs(s: State) = s.facets.mapC(_.environments)
def summary(s: State) = s.list.mapC(l => s"${l.size} 種類・期間の回数 ${l.map(_.rangeCount).sum}")
def destName(s: State, d: ErrorDeliveryDto): String = d.event match { case "new" => "新しいエラー"; case "regression" => "再発"; case "spike" => "急増"; case x => x }
def delivStatus(d: ErrorDeliveryDto): String = d.status match { case "sent" => "送信済み"; case "pending" => "送信待ち"; case "failed" => "失敗"; case "skipped" => "送らなかった"; case x => x }
</script>

<template>
  <div class="page wide">
    <div class="toolbar"><h1 class="grow">エラー</h1>
      <form class="row" @submit.prevent="search(s)"><input type="search" v-model="s.q" placeholder="見出し・例外の型・コード・場所"></form>
      <TimeRange /></div>
    <nav class="tabs">
      <button :class='tabCls(s, "list")' @click='setTab(s, "list")'>種類</button>
      <button :class='tabCls(s, "notify")' @click='setTab(s, "notify")'>通知</button>
    </nav>

    <div v-if='isTab(s, "list")'>
      <div class="row filters">
        <select :value="Store.service" @change="pickService(s, event.value)"><option value="">すべてのサービス</option>
          <option v-for="x in services(s)" :value="x" :selected="Store.service.mapC(_ == x)">{{ x }}</option></select>
        <select v-if="envs(s).mapC(_.nonEmpty)" :value="s.env" @change="pickEnv(s, event.value)"><option value="">すべての環境</option>
          <option v-for="x in envs(s)" :value="x" :selected="s.env.mapC(_ == x)">{{ x }}</option></select>
        <span class="chips"><button v-for="x in statuses" :class="statusCls(s, x._1)" @click="setStatus(s, x._1)">{{ x._2 }}</button></span>
        <select :value="s.sort" @change="pickSort(s, event.value)"><option v-for="x in sorts" :value="x._1" :selected="s.sort.mapC(_ == x._1)">{{ x._2 }}</option></select>
        <span class="muted small grow right">{{ summary(s) }}<span v-if="s.loading">・読み込み中…</span></span>
      </div>
      <p v-if="s.list.mapC(l => l.isEmpty && !s.loading.v)" class="empty">この期間・条件のエラーはありません。ログ（ERROR 以上・例外付き）・トレースの例外・フロントエンドのエラーを、例外の種類ごとにまとめて出します。</p>
      <div v-else class="table-wrap">
        <table class="list">
          <thead><tr><th>状態</th><th>エラー</th><th>サービス</th><th class="right">回数</th><th>推移</th><th>初めて</th><th>最後</th><th>最後の版</th></tr></thead>
          <tbody>
            <tr v-for="g in s.list" :key="g.id" class="clickable" @click='Store.go("/errors/" + g.id)'>
              <td class="nowrap"><span :class="stateCls(g)">{{ ErrorStatus.label(g.status) }}</span>
                <span v-if="g.regressedAt.isDefined" class="badge warn" title="対応済みの後に再び出ました">再発</span>
                <span v-if="isNew(g)" class="badge new">新規</span></td>
              <td class="title"><div class="t">{{ g.title }}</div>
                <div class="small muted"><span v-if="what(g).nonEmpty" class="mono">{{ what(g) }}</span> <span class="mono">{{ g.culprit }}</span></div></td>
              <td class="small nowrap">{{ g.service }}<span v-if="g.environment.nonEmpty" class="muted">（{{ g.environment }}）</span>
                <div class="muted">{{ ErrorSource.label(g.source) }}</div></td>
              <td class="right nowrap"><b>{{ Fmt.count(g.rangeCount) }}</b><div class="small muted">全体 {{ Fmt.count(g.count) }}</div></td>
              <td><span class="spark"><i v-for="h in bars(g)" :style="h"></i></span></td>
              <td class="small muted nowrap" :title="Fmt.dateTime(g.firstSeen)">{{ Fmt.ago(g.firstSeen) }}</td>
              <td class="small nowrap" :title="Fmt.dateTime(g.lastSeen)">{{ Fmt.ago(g.lastSeen) }}</td>
              <td class="small mono nowrap">{{ version(g.lastVersion) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <div v-if='isTab(s, "notify")'>
      <div class="hint">新しい種類のエラー・対応済みにした種類の再発・急増（直近 1 時間の回数が、それまでの 1 時間あたりの平均より大きく増えたとき）を、アラートの通知先に知らせます。
        再発と急増は、同じ種類について指定した間隔に 1 回までにします。</div>
      <div class="panel">
        <h3>通知先</h3>
        <p v-if="s.dests.mapC(_.isEmpty)" class="muted small">通知先がありません（<a href="/alerts?tab=dests" @click.prevent='Store.go("/alerts?tab=dests")'>アラートの通知先</a>で追加します）。</p>
        <label v-for="d in s.dests" class="check"><input type="checkbox" :checked="destOn(s, d.id)" :disabled="Store.isAdmin.mapC(!_)" @change="toggleDest(s, d.id)"> {{ d.name }}</label>
        <h3>知らせること</h3>
        <label class="check"><input type="checkbox" :checked='flag(s, "new")' :disabled="Store.isAdmin.mapC(!_)" @change='setFlag(s, "new", event.checked)'> 🆕 新しい種類</label>
        <label class="check"><input type="checkbox" :checked='flag(s, "regression")' :disabled="Store.isAdmin.mapC(!_)" @change='setFlag(s, "regression", event.checked)'> 🔁 再発</label>
        <label class="check"><input type="checkbox" :checked='flag(s, "spike")' :disabled="Store.isAdmin.mapC(!_)" @change='setFlag(s, "spike", event.checked)'> 📈 急増</label>
        <div class="row">
          <label class="field"><span>再発・急増の通知の間隔（分）</span><input type="number" min="1" v-model="s.nInterval" :disabled="Store.isAdmin.mapC(!_)"></label>
          <label class="field grow"><span>対象のサービス（カンマ区切り。空ならすべて）</span><input type="text" v-model="s.nServices" placeholder="skea, stui" :disabled="Store.isAdmin.mapC(!_)"></label>
        </div>
        <button v-if="Store.isAdmin" class="primary" @click="saveNotify(s)">保存</button>
        <p v-else class="muted small">通知の設定は管理者が変えます。</p>
      </div>
      <div v-if="Store.isAdmin" class="table-wrap">
        <h3>送信の記録</h3>
        <table class="list">
          <thead><tr><th>日時</th><th>種類</th><th>エラー</th><th>通知先</th><th>結果</th><th>試行</th><th>エラー</th></tr></thead>
          <tbody>
            <tr v-for="d in s.deliveries" :key="d.id" class="clickable" @click='Store.go("/errors/" + d.groupId)'>
              <td class="small nowrap">{{ Fmt.dateTime(d.createdAt) }}</td><td class="small">{{ destName(s, d) }}</td><td>{{ d.title }}</td>
              <td>{{ d.destination }}</td><td class="small">{{ delivStatus(d) }}</td><td>{{ d.attempts }}</td><td class="small error">{{ d.lastError.getOrElse("") }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.list th { white-space: nowrap; }
.filters { gap: .5rem; margin-bottom: .6rem; flex-wrap: wrap; }
.title { max-width: 520px; }
.title .t { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 600; font-size: .88rem; }
.spark { display: inline-flex; align-items: flex-end; gap: 1px; height: 22px; width: 96px; }
.spark i { flex: 1; background: var(--danger); opacity: .75; border-radius: 1px 1px 0 0; min-width: 2px; }
.badge.warn { background: color-mix(in srgb, var(--warn) 20%, transparent); color: var(--warn); }
.badge.new { background: color-mix(in srgb, var(--accent, #2563eb) 18%, transparent); }
.check { display: block; margin: .2rem 0; }
h3 { margin: .8rem 0 .3rem; font-size: .95rem; }
</style>
