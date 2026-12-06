package dspy4s.harness.inspect

import dspy4s.harness.host.SessionFile
import dspy4s.harness.kernel.{SessionId, grouped}

import Html.escape

/** A view of the page of a session (docs/code-harness/OBSERVABILITY.md, 5.7 and L32), with its own path, so a reload
  * and the back button keep the view.
  */
enum SessionView(val key: String) derives CanEqual:
  case Chat       extends SessionView("chat")
  case Trajectory extends SessionView("trajectory")
  case Entries    extends SessionView("entries")

  /** The path of this view of `session`: `/s/{id}` for the chat, and `/s/{id}/{key}` for the other views. */
  def path(session: SessionId): String =
    val base = s"/s/${session.value}"
    if this == SessionView.Chat then base else s"$base/$key"

/** The pages of the inspector (docs/code-harness/OBSERVABILITY.md, 5.2). */
object Pages:

  /** The list of the sessions of the root, the newest first, with the probes of each session. */
  def sessions(store: Store, nonce: String): String =
    val rows = store.sessions.map { row =>
      val id     = row.session.value
      val probes = store.probes(row.session)
        .map(name => s"""<a href="/p/${escape(name)}">${escape(name.stripPrefix(s"$id."))}</a>""").mkString(" ")
      val first = if row.firstMessage.isEmpty then "(no message)" else row.firstMessage
      "<tr>" +
        s"<td>${Html.date(row.lastAt)}</td><td>${escape(row.status.toString)}</td>" +
        s"""<td class="turn-count">${row.turns.fold("—")(grouped)}</td>""" +
        s"""<td class="first"><a href="/s/${escape(id)}">${escape(first)}</a>""" +
        (if probes.isEmpty then "" else s"""<div class="probes">probes: $probes</div>""") + "</td>" +
        s"<td>${escape(row.folder)}</td><td><code>${escape(id.take(8))}</code></td>" +
        s"<td>${row.parent.fold("")(p => s"""<a href="/s/${escape(p.value)}">${escape(p.value.take(8))}</a>""")}</td>" +
        "</tr>"
    }
    val table =
      if rows.isEmpty then "<p>The root has no session.</p>"
      else
        """<div class="session-table"><table><thead><tr><th>Last</th><th>Status</th>""" +
          """<th class="turn-count" title="Turns started, including a turn in progress">Turns</th>""" +
          s"<th>First message</th><th>Folder</th><th>Session</th><th>Parent</th></tr></thead>" +
          s"<tbody>${rows.mkString}</tbody></table></div>"
    Html.page(
      "Sessions",
      nonce,
      s"""<header class="bar">${Html.navigation("/")}<h1>Sessions</h1>""" +
        s"""<div class="facts">${escape(store.root.toString)}</div></header>""" +
        s"<main>$table</main>"
    )

  /** The most entries that the page of a session shows: the last ones. In a live run of 2026-11-16, the page of a
    * session with 502,350 entries filled a heap of 12 GB. The raw journal has all the rows.
    */
  val LastEntries: Int = 2_000

  /** The page of a session: the chat and the trajectory of its last `LastEntries` rows (5.7), and the same rows in a
    * tree, with each exchange after its entry. The page opens on `view`, with the work of each turn open in the
    * trajectory (L32), and it follows the session. When the page does not show all the entries, a note in the bar gives
    * the two counts and links to the raw journal.
    */
  def session(
      store  : Store,
      session: SessionId,
      nonce  : String,
      view   : SessionView = SessionView.Chat
  ): Either[String, String] =
    store.last(session, LastEntries).map { (skipped, rows) =>
      val (all, size) = store.exchanges(session)
      // An exchange after an entry that the page does not show stays out too.
      val exchanges = if skipped == 0 then all else all.filter(_.after >= skipped)
      val row       = store.row(session)
      val title     = row.map(_.firstMessage).filter(_.nonEmpty).getOrElse(session.value)
      val whole     = skipped + rows.size
      // The page updates the status and the counts when it follows the session. The counts are of the whole session.
      val facts = Vector(
        Some(escape(session.value)),
        row.map(r => escape(r.folder)),
        Some(s"""<span id="status">${escape(row.fold("")(_.status.toString))}</span>"""),
        Some(s"""<span id="count-entries">$whole</span> entries"""),
        Some(s"""<span id="count-exchanges">${all.size}</span> exchanges""")
      ).flatten.mkString(" · ") + """<span id="totals"></span>"""
      val base = s"/raw/${session.value}"
      val note =
        if skipped == 0 then ""
        else
          s"""<span class="cut">The page shows the last <span id="count-shown">${rows.size}</span> of """ +
            s"""<span id="count-all">$whole</span> entries. <a href="$base/journal.jsonl">journal.jsonl</a> has all """ +
            "of them.</span>"
      // The raw paths are in a menu, so the bar stays short (5.7).
      val raw = """<details class="files"><summary>Files</summary><div class="menu">""" +
        Html.rawLinks(base, Vector("journal.jsonl", "http.jsonl")) + "</div></details>"
      // The button opens or closes each fold of the trajectory (L33) and each line of the Entries view (L34).
      val fold    = """<button id="fold-all">Expand all</button>"""
      val bar     = header(title, facts, views(session, Some(view)) + fold + controls(withPredictors = true) + note + raw)
      val prompts = promptsOf(store, session, exchanges, Long.MinValue)
      val items   = Story.of(rows, exchanges, prompts)
      val now     = System.currentTimeMillis()
      val story   = Story.html(session, items, now, open = view == SessionView.Trajectory)
      val cols    = """<div class="r cols"><span>Kind</span><span>Summary</span><span class="n">Time</span>""" +
        """<span class="n">In → out</span><span class="n">Cached</span><span class="n">Speed</span></div>"""
      // The row of the totals of the page comes under the head of the columns (L37).
      val main = s"""<main id="story" data-session="${session.value}">$cols${Story.totalRow(items)}$story</main>""" +
        s"""<main id="rows" data-session="${session.value}" data-last="${lastOf(rows)}" data-size="$size" """ +
        s"""data-skipped="$skipped">""" + EntryViews.Head + tree(session, rows, exchanges, Story.turns(items), now) +
        "</main>"
      Html.page(s"Session ${session.value.take(8)}", nonce, bar + main, s"mode-${view.key} view-card")
    }

  /** The items of the chat and the trajectory from the entry `from` (5.7): the rows from `from`, and the exchanges
    * whose `after` is not below `from`. The follow of the page puts them in place of its items from that `seq`.
    * `skipped` is the first entry of the page, so a new prompt is new on the page as on its first load (5.8).
    */
  def story(store: Store, session: SessionId, from: Long, skipped: Long): Either[String, String] =
    store.rows(session, from).map { rows =>
      val (all, _) = store.exchanges(session)
      val shown    = if skipped <= 0L then all else all.filter(_.after >= skipped)
      val prompts  = promptsOf(store, session, shown, from)
      Story.html(session, Story.of(rows, all.filter(_.after >= from), prompts), System.currentTimeMillis())
    }

  /** The policy calls of `shown` with an `after` from `from` on that have a new prompt (5.8), by their ids. The
    * comparison starts at the first policy call of `shown`, so the first call of the page has a new prompt. Each one
    * has the last `Activated` and the last `PromptRecorded` at or before it.
    */
  private def promptsOf(store: Store, session: SessionId, shown: Vector[Exchange], from: Long)
      : Map[String, PromptMark] =
    val (earlier, later) = shown.filter(Prompt.policy).sortBy(_.after).partition(_.after < from)
    Prompt.starts(later, earlier.lastOption).map { (x, prompt, before) =>
      val earlier = before.flatMap((b, _) => store.record(session, b.after))
      x.id -> PromptMark(x, prompt, before, store.activation(session, x.after), store.record(session, x.after), earlier)
    }.toMap

  /** The page of a probe: its journal, with no exchanges. The exchanges of a probe are in the file of its caller. */
  def probe(store: Store, name: String, nonce: String): Either[String, String] =
    store.probe(name).map { (session, rows) =>
      val facts = escape(s"the probe $name · session ${session.value} · ${rows.size} entries")
      val turns = Story.turns(Story.of(rows, Vector.empty, Map.empty))
      val lines = EntryViews.lines(rows, None, turns, System.currentTimeMillis())
      val main  = s"""<main id="rows">${EntryViews.Head}${lines.mkString}</main>"""
      Html.page(s"Probe $name", nonce, header(s"Probe $name", facts, controls(withPredictors = false)) + main)
    }

  /** The rows after `seq` (5.2): each entry with a greater `seq`, in their order, the `seq` of the last one, and the
    * status of the session. The row of `seq` gives the gap of the first line (L34), and it does not come again. When
    * the size of the exchange file is not `size`, the fragment also has each exchange row again, with the new size.
    *
    * `turn` is the `seq` of the band of a turn that runs on the page (L35). When new rows or exchanges come, the
    * fragment also has that band again (`band`), with the numbers of its turn up to now. The read then starts at the
    * row before the band, so the turn has its message.
    */
  def after(store: Store, session: SessionId, seq: Long, size: Long, turn: Option[Long] = None)
      : Either[String, String] =
    val open = turn.filter(t => t >= 0L && t <= seq)
    val from = open.fold(seq)(t => (t - 1L).min(seq)).max(0L)
    store.rows(session, from).map { read =>
      val (prior, rows) = read.span(_.seq <= seq)
      val before        = prior.lastOption.flatMap(_.logged.toOption).map(_.meta.atMillis)
      val last          = if rows.isEmpty then seq else lastOf(rows)
      val status        = escape(store.row(session).fold("")(_.status.toString))
      // The size comes first, so a poll with no new row and no new exchange does not read the file.
      val changed            = store.exchangeSize(session) != size
      val grew               = rows.nonEmpty || changed
      val (exchanges, bytes) = if grew then store.exchanges(session) else (Vector.empty[Exchange], size)
      val clock              = System.currentTimeMillis()
      val shown              = exchanges.filter(_.after >= from)
      val turns              = if grew then Story.turns(Story.of(read, shown, Map.empty)) else Map.empty
      val entries            = s"""<div id="entries" data-last="$last" data-status="$status">""" +
        EntryViews.lines(rows, before, turns, clock).mkString + "</div>"
      val band = open.flatMap(turns.get).fold("") { t =>
        val start = read.takeWhile(_.seq < t.start.seq).lastOption.flatMap(_.logged.toOption).map(_.meta.atMillis)
        s"""<div id="band">${EntryViews.html(t.start, start, Some(t), clock)}</div>"""
      }
      val fresh =
        if !changed then ""
        else s"""<div id="exchanges" data-size="$bytes">${exchanges.map(Exchanges.html(session, _)).mkString}</div>"""
      entries + band + fresh
    }

  /** The entries of `rows` in their order, each with the exchanges whose `after` is its `seq` or is between its `seq`
    * and the next one. An exchange with an `after` before the first entry comes first. The line of each `TurnStarted`
    * is the band of its turn in `turns` (L35).
    */
  def tree(
      session  : SessionId,
      rows     : Vector[SessionFile.Row],
      exchanges: Vector[Exchange],
      turns    : Map[Long, Turn] = Map.empty,
      now      : Long            = 0L
  ): String =
    val seqs    = rows.map(_.seq)
    val placed  = exchanges.groupBy(x => seqs.filter(_ <= x.after).lastOption)
    val before  = placed.getOrElse(None, Vector.empty).map(Exchanges.html(session, _)).mkString
    val entries = rows.zip(EntryViews.lines(rows, None, turns, now)).map((row, line) =>
      line + placed.getOrElse(Some(row.seq), Vector.empty).map(Exchanges.html(session, _)).mkString
    )
    before + entries.mkString

  private def lastOf(rows: Vector[SessionFile.Row]): Long = rows.lastOption.fold(-1L)(_.seq)

  private[inspect] def header(title: String, facts: String, controls: String): String =
    s"""<header class="bar">${Html.navigation()}<h1>${escape(title)}</h1>""" +
      s"""<div class="facts">$facts</div><div class="controls">$controls</div></header>"""

  /** The session views use links when their content has not been loaded. */
  private[inspect] def views(session: SessionId, view: Option[SessionView], tab: String = "memory"): String =
    val items = SessionView.values.map { v =>
      val path  = escape(v.path(session))
      val label = v.key.capitalize
      if view.isEmpty then s"""<a class="view-link" href="$path">$label</a>"""
      else
        val on = if view.contains(v) then " class=\"on\"" else ""
        s"""<button data-mode="${v.key}" data-path="$path"$on>$label</button>"""
    }
    def linked(key: String, path: String, label: String): String =
      val current = if view.isEmpty && tab == key then " aria-current=\"page\"" else ""
      s"""<a class="view-link" href="$path"$current>$label</a>"""
    val memory = linked("memory", MemoryPage.path(session), "Memory tree")
    val config = linked("config", SessionConfigPage.path(session), "Configuration")
    items.mkString("""<nav class="group" aria-label="Session views">""", "", s"$memory$config</nav>")

  /** The controls of the turns of the Entries view (L35): the buttons and the keys `[` and `]` that go to the band of
    * the previous or the next turn, the list of the turns, and the switch that folds each turn to its band.
    */
  val turns: String =
    """<span class="group entries-only">Turns: <button id="turn-prev" title="The previous turn ([)">‹</button>""" +
      """<button id="turn-next" title="The next turn (])">›</button><details class="turns"><summary>List</summary>""" +
      """<div class="menu" id="turn-list"></div></details>""" +
      """<button id="fold-turns" title="Show only the band of each turn">Fold</button></span>"""

  private def controls(withPredictors: Boolean): String =
    val views = """<span class="group entries-only">Entry: <button data-view="card" class="on">Card</button>""" +
      """<button data-view="scala">Scala</button><button data-view="json">JSON</button></span>""" +
      // The rows are flat, and this switch gives the indent of the tree (5.2).
      """<label class="entries-only"><input type="checkbox" id="indent"> Indent</label>""" + turns
    val kinds = Html.kinds.map(k => s"""<label><input type="checkbox" data-hide="kind-$k" checked> $k</label>""")
      .mkString("""<div class="group">Kinds: """, "", "</div>")
    val predictors =
      if !withPredictors then ""
      else
        Html.predictors.map(p => s"""<label><input type="checkbox" data-hide="pred-$p" checked> $p</label>""")
          .mkString("""<div class="group">Exchanges: """, "", "</div>")
    val follow = if withPredictors then """<label><input type="checkbox" id="follow" checked> Follow</label>""" else ""
    views + follow + s"""<details class="filters entries-only"><summary>Filters</summary>$kinds$predictors</details>"""
