<script lang="scala">
import skorimako.web.*
import skorimako.web.parts.*
import skorimako.shared.*
import io.circe.syntax.*

import java.util.UUID
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.util.{Failure, Success}

// エラーの種類の詳細: 状態の変更、回数の推移、代表のスタックトレースとメッセージ、版ごとの回数（コミットへのリンク）、例と関連するトレース
case class Props(errorId: UUID)

case class State(d: RV[Option[ErrorDetailDto]] = RV(None),
                 error: RV[String] = RV(""),
                 chart: RV[ChartSpec] = RV(ChartSpec("bar", Nil, height = 150)),
                 full: RV[Boolean] = RV(false))

def initState() = State()

def mounted(s: State, props: Props): Unit = { load(s, props); Store.onReload(load(s, props)) }

def load(s: State, props: Props): Unit = {
  val (start, end) = Store.range.v.micros
  Api.get[ErrorDetailDto](s"/api/errors/${props.errorId}" + Api.query("start" -> Some(start.toString), "end" -> Some(end.toString))).onComplete {
    case Success(d) =>
      pageTitle("エラー " + d.group.title.take(40))
      s.d := Some(d)
      s.chart := ChartSpec("bar", List(ChartSeries("回数", d.hourly.map(b => (b.t / 1000.0, Some(b.count.toDouble))), "#dc2626")), height = 150,
        onSelect = Some((a, b) => Store.setRange(TimeSel.custom(a, b))), emptyText = "この期間には出ていません", legend = false)
    case Failure(e) => s.error := e.getMessage
  }
}

def setStatus(s: State, props: Props, st: String): Unit =
  Toasts.report(Api.put[ErrorGroupDto](s"/api/errors/${props.errorId}/status", ErrorStatusReq(st).asJson)) { _ =>
    Toasts.show(s"${ErrorStatus.label(st)}にしました"); load(s, props)
  }

def g(s: State) = s.d.mapC(_.map(_.group))
def has(s: State) = s.d.mapC(_.isDefined)
def title(s: State) = s.d.mapC(_.map(_.group.title).getOrElse(""))
def status(s: State) = s.d.mapC(_.map(_.group.status).getOrElse(""))
def isStatus(s: State, st: String) = status(s).mapC(_ == st)
def stateCls(s: State) = status(s).mapC(st => "state " + (st match { case ErrorStatus.Open => "firing"; case ErrorStatus.Ignored => "off"; case _ => "" }))
def ver(v: String): String = if (v.isEmpty || v == "dev") "版が不明" else v
def stack(s: State) = s.d.mapC(_.map { d =>
  val lines = d.stacktrace.linesIterator.toList
  if (s.full.v || lines.size <= 40) d.stacktrace else (lines.take(40) :+ s"…（ほか ${lines.size - 40} 行）").mkString("\n")
}.getOrElse(""))
def stackLines(s: State) = s.d.mapC(_.map(_.stacktrace.linesIterator.size).getOrElse(0))
def versions(s: State) = s.d.mapC(_.map(_.versions).getOrElse(Nil))
def samples(s: State) = s.d.mapC(_.map(_.samples).getOrElse(Nil))
def frames(s: State) = s.d.mapC(_.map(_.frames).getOrElse(Nil))
def codeUrl(s: State) = s.d.mapC(_.flatMap(_.codeUrl).getOrElse(""))
def logsUrl(s: State) = s.d.mapC(_.flatMap(_.logsUrl).getOrElse(""))
/** 状態を変えた人と時刻（再発で未対応に戻ったときは、その旨）. */
def statusBy(s: State) = s.d.mapC(_.map { d =>
  val at = d.statusAt.map(Fmt.dateTime).getOrElse("")
  d.statusBy match {
    case Some(u) => s"${ErrorStatus.label(d.group.status)}: ${u.name}・$at"
    case None if d.group.status == ErrorStatus.Open && d.group.regressedAt.isDefined => s"再発したため未対応に戻りました・$at"
    case None => ""
  }
}.getOrElse(""))
def resolvedVersions(s: State) = s.d.mapC(_.map(_.resolvedVersions.mkString(", ")).getOrElse(""))
def kpis(s: State) = s.d.mapC(_.toList.flatMap { d =>
  val x = d.group
  List(
    ("期間の回数", Fmt.count(x.rangeCount), ""),
    ("全体の回数", Fmt.count(x.count), ""),
    ("初めて", Fmt.ago(x.firstSeen), ver(x.firstVersion)),
    ("最後", Fmt.ago(x.lastSeen), ver(x.lastVersion)),
    ("再発", s"${x.regressionCount} 回", x.regressedAt.map(t => "最後 " + Fmt.dateTime(t)).getOrElse(""))
  )
})
def firstLine(m: String): String = m.linesIterator.nextOption().getOrElse("").take(300)
</script>

<template>
  <div class="page wide">
    <p class="small"><a href="/errors" @click.prevent='Store.go("/errors")'>← エラー</a></p>
    <p v-if="s.error.mapC(_.nonEmpty)" class="error">{{ s.error }}</p>
    <template v-for="x in g(s).mapC(_.toList)">
      <div class="toolbar"><h1 class="grow ttl">{{ x.title }}</h1><TimeRange /></div>
      <div class="row meta">
        <span :class="stateCls(s)">{{ ErrorStatus.label(x.status) }}</span>
        <span v-if="x.errorCode.isDefined" class="badge mono">
          <a v-if="codeUrl(s).mapC(_.nonEmpty)" :href="codeUrl(s)" target="_blank" rel="noopener" title="ErrorCode.scala の定義を開く">{{ x.errorCode.getOrElse("") }} ↗</a>
          <span v-else>{{ x.errorCode.getOrElse("") }}</span></span>
        <span v-if="x.exceptionType.nonEmpty" class="badge mono">{{ x.exceptionType }}</span>
        <span>{{ x.service }}<span v-if="x.environment.nonEmpty" class="muted">（{{ x.environment }}）</span></span>
        <span class="muted small">{{ ErrorSource.label(x.source) }}: {{ StreamType.label(x.streamType) }} / {{ x.stream }}</span>
        <span class="grow"></span>
        <button v-if="isStatus(s, ErrorStatus.Open)" class="primary small" @click="setStatus(s, props, ErrorStatus.Resolved)">✅ 対応済みにする</button>
        <button v-if="isStatus(s, ErrorStatus.Open)" class="small" @click="setStatus(s, props, ErrorStatus.Ignored)">🔇 無視する</button>
        <button v-if="isStatus(s, ErrorStatus.Open).mapC(!_)" class="small" @click="setStatus(s, props, ErrorStatus.Open)">↩ 未対応に戻す</button>
      </div>
      <p v-if="statusBy(s).mapC(_.nonEmpty)" class="muted small">{{ statusBy(s) }}
        <span v-if="isStatus(s, ErrorStatus.Resolved)">（この時までに見た版: {{ resolvedVersions(s) }}。ほかの版で出たら再発として未対応に戻ります）</span></p>
      <p v-if="x.culprit.nonEmpty" class="small">場所: <code>{{ x.culprit }}</code></p>
      <div class="kpis">
        <div v-for="k in kpis(s)" class="kpi"><div class="label">{{ k._1 }}</div><div class="value">{{ k._2 }}</div><div class="sub mono">{{ k._3 }}</div></div>
      </div>
      <Chart :spec="s.chart" />
      <div class="split2">
        <div class="panel">
          <h3>代表のメッセージ</h3>
          <pre class="code wrap">{{ s.d.mapC(_.map(_.message).getOrElse("")) }}</pre>
          <h3>スタックトレース <span class="muted small">{{ stackLines(s) }} 行</span>
            <button v-if="stackLines(s).mapC(_ > 40)" class="small" @click="s.full := !s.full.v">{{ if (s.full.v) "短く" else "すべて" }}</button></h3>
          <p v-if="stackLines(s).mapC(_ == 0)" class="muted small">スタックトレースはありません（メッセージで種類を分けています）。</p>
          <pre v-else class="code">{{ stack(s) }}</pre>
          <template v-if="frames(s).mapC(_.nonEmpty)">
            <h3>種類を分けたフレーム</h3>
            <ul class="mono small frames"><li v-for="f in frames(s)">{{ f }}</li></ul>
          </template>
        </div>
        <div>
          <div class="panel">
            <h3>版ごとの回数</h3>
            <table class="list">
              <thead><tr><th>版</th><th class="right">回数</th><th>初めて</th><th>最後</th></tr></thead>
              <tbody>
                <tr v-for="v in versions(s)">
                  <td class="mono small"><a v-if="v.commitUrl.isDefined" :href='v.commitUrl.getOrElse("")' target="_blank" rel="noopener" title="コミットを開く">{{ ver(v.version) }} ↗</a>
                    <span v-else :title='if (v.commit.isEmpty) "版にコミットが含まれていません" else ""'>{{ ver(v.version) }}</span></td>
                  <td class="right">{{ Fmt.count(v.count) }}</td>
                  <td class="small muted nowrap">{{ Fmt.dateTime(v.firstSeen) }}</td>
                  <td class="small nowrap">{{ Fmt.dateTime(v.lastSeen) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="panel">
            <h3>例と関連するトレース <a v-if="logsUrl(s).mapC(_.nonEmpty)" class="btn small right" :href="logsUrl(s)" @click.prevent="Store.go(logsUrl(s).v)">📜 ログで見る</a></h3>
            <div v-for="e in samples(s)" class="sample">
              <div class="small muted"><span class="nowrap">{{ Fmt.dateTime(e.at) }}</span>・<span class="mono">{{ ver(e.version) }}</span>・{{ ErrorSource.label(e.source) }}
                <a v-if="e.traceId.isDefined" :href='"/traces/" + e.traceId.getOrElse("")' @click.prevent='Store.go("/traces/" + e.traceId.getOrElse(""))' class="mono">🧭 {{ e.traceId.getOrElse("").take(12) }}…</a></div>
              <div class="small msg">{{ firstLine(e.message) }}</div>
            </div>
          </div>
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.ttl { font-size: 1.15rem; word-break: break-word; }
.meta { gap: .6rem; margin-bottom: .5rem; align-items: center; flex-wrap: wrap; font-size: .88rem; }
.split2 { display: grid; grid-template-columns: minmax(0, 3fr) minmax(0, 2fr); gap: 1rem; margin-top: 1rem; }
@media (max-width: 1000px) { .split2 { grid-template-columns: 1fr; } }
pre.code { max-height: 32rem; overflow: auto; }
pre.code.wrap { white-space: pre-wrap; word-break: break-word; max-height: 12rem; }
h3 { margin: .6rem 0 .3rem; font-size: .95rem; display: flex; align-items: center; gap: .5rem; }
.frames { margin: 0; padding-left: 1.2rem; }
.list th, .list td.mono { white-space: nowrap; }
.sample { border-bottom: 1px solid var(--line); padding: .35rem 0; }
.msg { word-break: break-word; }
</style>
