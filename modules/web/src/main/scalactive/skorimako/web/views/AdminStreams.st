<script lang="scala">
import skorimako.web.*
import skorimako.web.parts.*
import skorimako.shared.*
import io.circe.syntax.*


// 管理（システム管理者）: すべてのストリームの名前と閲覧できるグループ. 見られないものも扱える（列・データは出さない）.
case class State(streams: RV[List[AdminStreamDto]] = RV(Nil), q: RV[String] = RV(""), limitedOnly: RV[Boolean] = RV(true),
                 editing: RV[Option[AdminStreamDto]] = RV(None), groups: RV[String] = RV(""))

def initState() = State()

def load(s: State): Unit = Toasts.report(Api.get[List[AdminStreamDto]]("/api/admin/streams"))(s.streams := _)
def mounted(s: State): Unit = load(s)

def path(x: AdminStreamDto): String = s"/api/admin/streams/${x.streamType}/${Api.enc(x.name)}"
def href(x: AdminStreamDto): String = s"/streams/${x.streamType}/${Api.enc(x.name)}"

def open(s: State, x: AdminStreamDto): Unit = { s.groups := x.allowedGroups.mkString(", "); s.editing := Some(x) }

def save(s: State, x: AdminStreamDto): Unit = {
  val gs = s.groups.v.split(",").toList.map(_.trim).filter(_.nonEmpty)
  Toasts.report(Api.patchUnit(path(x), UpdateStreamReq(None, None, Some(gs)).asJson)) { _ => s.editing := None; load(s); Toasts.show("保存しました") }
}

def remove(s: State, x: AdminStreamDto): Unit =
  Dialog.prompt(s"ストリーム ${x.name} とすべてのデータを削除します。元に戻せません。\n確認のため名前を入力してください。", "", "完全に削除する") { n =>
    if (n.trim == x.name) Toasts.report(Api.delete(path(x)))(_ => load(s))
    else Toasts.show("名前が一致しないため削除しませんでした", error = true)
  }

val Max = 300
def found(s: State) = computed {
  val q = s.q.v.trim.toLowerCase
  s.streams.v.filter(x => (!s.limitedOnly.v || x.allowedGroups.nonEmpty) && x.name.toLowerCase.contains(q))
}
def shown(s: State) = computed(found(s).v.take(Max))
def more(s: State) = computed(found(s).v.size > Max)
</script>

<template>
  <div>
    <p class="muted small">閲覧できるグループを決めたストリームは、そのグループの人にだけ見えます（管理者も同じ）。ここでは、見えないものも含めて、閲覧できるグループを変えられます。
      中身を見る必要があるときは、自分が入っているグループを加えてください（変更は監査ログに残ります）。</p>
    <div class="row filter">
      <input type="search" v-model="s.q" placeholder="名前で絞り込み" class="grow">
      <label class="check small"><input type="checkbox" v-model="s.limitedOnly"> 閲覧できるグループを決めたものだけ</label>
    </div>
    <div class="table-wrap">
      <table class="list">
        <thead><tr><th>種類</th><th>名前</th><th>行数</th><th>閲覧できるグループ</th><th></th></tr></thead>
        <tbody>
          <tr v-for="x in shown(s)" :key="x.id">
            <td class="small nowrap">{{ StreamType.label(x.streamType) }}</td>
            <td class="name"><a v-if="x.visible" class="mono" :href="href(x)" @click.prevent="Store.go(href(x))">{{ x.name }}</a><span v-else class="mono">{{ x.name }}</span>
              <span v-if="!x.visible" class="badge">自分には見えない</span></td>
            <td class="small nowrap">{{ Fmt.count(x.docCount) }}（{{ Fmt.bytes(x.storedBytes) }}）</td>
            <td class="small">{{ if (x.allowedGroups.isEmpty) "全員" else x.allowedGroups.mkString(", ") }}</td>
            <td class="nowrap"><button class="small" @click="open(s, x)">閲覧</button> <button class="small danger" @click="remove(s, x)">削除</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="shown(s).v.isEmpty" class="muted">当てはまるストリームはありません</p>
    <p v-if="more(s)" class="muted small">{{ Max }} 件まで出しています。名前で絞り込んでください。</p>
    <Modal v-for="x in s.editing.mapC(_.toList)" :key="x.id.toString" :onClose="_ => s.editing := None">
      <h2>「{{ x.name }}」を閲覧できるグループ</h2>
      <form @submit.prevent="save(s, x)">
        <label class="field"><span>IdP のグループ（カンマ区切り。空ならログインした全員）</span><input type="text" v-model="s.groups" placeholder="sre, security"></label>
        <p class="row"><button type="submit" class="primary">保存</button><button type="button" @click="s.editing := None">やめる</button></p>
      </form>
    </Modal>
  </div>
</template>

<style scoped>
.filter { margin-bottom: .6rem; flex-wrap: wrap; }
th { white-space: nowrap; }
/* メトリクスの長い名前は折り返して、操作のボタンまで収める */
.name { min-width: 11rem; overflow-wrap: anywhere; }
</style>
