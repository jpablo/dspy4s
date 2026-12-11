package dspy4s.harness.inspect

import dspy4s.harness.host.SessionFile.Row
import dspy4s.harness.host.{jobName, jobStatusOf, jobStatusWords, modeName}
import dspy4s.harness.kernel.*

import zio.blocks.schema.json.Json

import java.util.Locale
import scala.collection.mutable.ArrayBuffer

import Html.escape

/** A part of a step or of the start of a turn (docs/code-harness/OBSERVABILITY.md, 5.7), in the order of the journal.
  */
enum Part:

  /** The policy calls of a step, and the `Acted` or the `Unparsed` of the last one. */
  case Model(calls: Vector[Exchange], acted: Option[Row])

  /** The code of an `Acted`. */
  case Cell(acted: Row)

  /** An API call: its `EffectStarted`, and its `EffectDone` when it came. */
  case Call(started: Row, done: Option[Row])

  /** The `Observed` of a cell. */
  case Output(row: Row)

  /** Summary calls of the memory that come one after another. */
  case Memory(calls: Vector[Exchange])

  /** Another model call, for example of `llmQuery` or of the finisher. */
  case Llm(call: Exchange)

  /** Each other entry, for example `StopRequested`. A `DerivedRead` and a `PromptRecorded` have no row in the views.
    */
  case Note(row: Row)

  /** The rows of the journal in this part. An `Acted` with code is in its `Model` and in its `Cell`. */
  def rows: Vector[Row] =
    this match
      case Model(_, acted)     => acted.toVector
      case Cell(acted)         => Vector(acted)
      case Call(started, done) => started +: done.toVector
      case Output(row)         => Vector(row)
      case Memory(_) | Llm(_)  => Vector.empty
      case Note(row)           => Vector(row)

  def exchanges: Vector[Exchange] =
    this match
      case Model(calls, _) => calls
      case Memory(calls)   => calls
      case Llm(call)       => Vector(call)
      case _               => Vector.empty

/** A step: from its `StepStarted` to the next `StepStarted` or to the end of its turn. */
final case class Step(start: Row, parts: Vector[Part]):
  def rows: Vector[Row]           = start +: parts.flatMap(_.rows)
  def exchanges: Vector[Exchange] = parts.flatMap(_.exchanges)
  def totals: Totals              = Totals.all(exchanges)

/** A turn: the `Input` right before its `TurnStarted`, the parts before its first step, its steps, and its `TurnEnded`.
  * A turn that runs has no end.
  */
final case class Turn(message: Option[Row], start: Row, lead: Vector[Part], steps: Vector[Step], end: Option[Row]):
  def rows: Vector[Row]           = message.toVector ++ (start +: lead.flatMap(_.rows)) ++ steps.flatMap(_.rows) ++ end
  def exchanges: Vector[Exchange] = lead.flatMap(_.exchanges) ++ steps.flatMap(_.exchanges)
  def parts: Vector[Part]         = lead ++ steps.flatMap(_.parts)
  def totals: Totals              = Totals.all(exchanges)

/** An item of the chat and the trajectory of a session (5.7). */
enum Item:
  case OfTurn(turn: Turn)

  /** An `Input` that starts no turn, for example a message of another session. */
  case Message(row: Row)

  /** Each other entry outside a turn, for example `Activated` or `JobEnded`. */
  case Note(row: Row)

  /** Summary calls of the memory outside a turn, after the entry `at`. */
  case Memory(calls: Vector[Exchange], at: Long)

  /** Another model call outside a turn, after the entry `at`. */
  case Llm(call: Exchange, at: Long)

  /** The new prompt of a policy call (5.8). It comes right before the item that holds the call, and `at` is the key of
    * that item. The call stays in that item, so this item holds no entry and no exchange.
    */
  case NewPrompt(mark: PromptMark, at: Long)

  /** The place of the item in the journal: the `seq` of its first entry, or of the entry that its calls come after. The
    * keys of the items of a journal never go down, so the follow replaces the items from a `seq` (5.7).
    */
  def key: Long =
    this match
      case OfTurn(turn)     => turn.message.getOrElse(turn.start).seq
      case Message(row)     => row.seq
      case Note(row)        => row.seq
      case Memory(_, at)    => at
      case Llm(_, at)       => at
      case NewPrompt(_, at) => at

  /** The `seq` of each entry of the item, once each, in order. */
  def seqs: Vector[Long] =
    val rows = this match
      case OfTurn(turn)                               => turn.rows
      case Message(row)                               => Vector(row)
      case Note(row)                                  => Vector(row)
      case Memory(_, _) | Llm(_, _) | NewPrompt(_, _) => Vector.empty
    rows.map(_.seq).distinct.sorted

  /** Each exchange of the item. */
  def exchanges: Vector[Exchange] =
    this match
      case OfTurn(turn)     => turn.exchanges
      case Memory(calls, _) => calls
      case Llm(call, _)     => Vector(call)
      case _                => Vector.empty

  def exchangeIds: Vector[String] = exchanges.map(_.id)

  /** The totals of the requests of the item (5.7, L37). */
  def totals: Totals = Totals.all(exchanges)

/** The numbers of a turn (5.7): its time, its steps, its cells, its API calls, the totals of its requests to the model,
  * and its errors. A turn that runs has no time.
  */
final case class Summary(
    millis: Option[Long],
    steps : Int,
    cells : Int,
    calls : Int,
    totals: Totals,
    errors: Int
)

/** The sums of the facts of some requests to the model (5.7, the totals, L37): the count of the requests, the count of
  * the requests with a usage, their time, their tokens in and out, the cached tokens with the tokens in of the requests
  * that give them, and the tokens out with the time after the first line of the requests that have a speed. The times
  * are in milliseconds. `Totals.empty` and `++` make a monoid, so the totals of a step, of a turn and of a page are the
  * sums of the totals of their requests.
  */
final case class Totals(
    requests    : Int,
    usages      : Int,
    millis      : Long,
    input       : Long,
    output      : Long,
    cached      : Long,
    cachedOf    : Long,
    decoded     : Long,
    decodeMillis: Long
) derives CanEqual:

  def ++(other: Totals): Totals =
    Totals(
      requests + other.requests,
      usages + other.usages,
      millis + other.millis,
      input + other.input,
      output + other.output,
      cached + other.cached,
      cachedOf + other.cachedOf,
      decoded + other.decoded,
      decodeMillis + other.decodeMillis
    )

  /** The cached tokens over their tokens in, in percent, or none when no request gives its cached tokens. */
  def cachedPercent: Option[Double] = Option.when(cachedOf > 0L)(100.0 * cached / cachedOf)

  /** The tokens out over the time after the first line, in tokens each second, or none when no request has a speed. */
  def speed: Option[Double] = Option.when(decodeMillis > 0L)(decoded * 1000.0 / decodeMillis)

  /** The fields in their order, with a space between two fields, for the `data-t` of an item. The script of the page
    * adds them up for the `TOTAL` row and the bar.
    */
  def data: String =
    Vector(requests.toLong, usages.toLong, millis, input, output, cached, cachedOf, decoded, decodeMillis).mkString(" ")

object Totals:

  val empty: Totals = Totals(0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L)

  /** The facts of the exchange `x`. Its time goes from the request to the end of the reply. Its speed counts the time
    * from the first line of a stream, or from the request for a reply with no first line, and only for a reply with
    * tokens out and with time. An exchange with no reply has no fact but its count.
    */
  def of(x: Exchange): Totals =
    val usage = x.usage
    val time  = x.at.zip(x.ended).map((at, end) => end - at)
    val hit   =
      for
        (p, _) <- usage
        h      <- x.cached
      yield (h, p)
    val speed =
      for
        (_, c) <- usage
        end    <- x.ended
        from   <- x.first.orElse(x.at)
        if c > 0L && end > from
      yield (c, end - from)
    Totals(
      1,
      usage.size,
      time.getOrElse(0L),
      usage.fold(0L)(_._1),
      usage.fold(0L)(_._2),
      hit.fold(0L)(_._1),
      hit.fold(0L)(_._2),
      speed.fold(0L)(_._1),
      speed.fold(0L)(_._2)
    )

  def sum(all: Iterable[Totals]): Totals = all.foldLeft(empty)(_ ++ _)

  /** The totals of the requests `xs`. */
  def all(xs: Iterable[Exchange]): Totals = sum(xs.map(of))

/** The chat and the trajectory of a session (5.7): the items of its journal and of its exchanges, and their HTML. */
object Story:

  private val Summaries = Set("compress", "merge", "shorten")

  /** The items of `rows` and `exchanges`. Each exchange comes after the last entry whose `seq` is not above its
    * `after`, as in the tree of the entries (5.2). The exchanges go in the order of their `after`, and two exchanges
    * with the same `after` keep the order of the file. Each entry and each exchange is in exactly one item. An item
    * with a call of `prompts` comes after a `NewPrompt` item of that call (5.8).
    */
  def of(rows: Vector[Row], exchanges: Vector[Exchange], prompts: Map[String, PromptMark] = Map.empty): Vector[Item] =
    val seqs                                          = rows.map(_.seq)
    def anchor(x: Exchange): Option[Int]              = Option(seqs.lastIndexWhere(_ <= x.after)).filter(_ >= 0)
    val sorted                                        = exchanges.sortBy(_.after)
    val (loose, placed)                               = sorted.partition(anchor(_).isEmpty)
    val after: Map[Int, Vector[Exchange]]             = placed.groupBy(x => anchor(x).getOrElse(-1))
    val events: Vector[Either[Row, (Exchange, Long)]] = loose.map(x => Right((x, x.after))) ++ rows.indices.flatMap {
      i =>
        Left(rows(i)) +: after.getOrElse(i, Vector.empty).map(x => Right((x, rows(i).seq)))
    }
    Walk(events, prompts).items

  /** The walk of the events of `of`: the entries and the exchanges in their order. */
  private final class Walk(events: Vector[Either[Row, (Exchange, Long)]], prompts: Map[String, PromptMark]):
    private val out                         = Vector.newBuilder[Item]
    private var turn: Option[OpenTurn]      = None
    private var pending: Option[Row]        = None
    private val pendingCalls                = ArrayBuffer[Exchange]()
    private var memory: Option[Item.Memory] = None

    private final class OpenTurn(val message: Option[Row], val start: Row):
      val lead                          = ArrayBuffer[Part]()
      val steps                         = ArrayBuffer[(Row, ArrayBuffer[Part])]()
      def parts: ArrayBuffer[Part]      = steps.lastOption.fold(lead)(_._2)
      def close(end: Option[Row]): Turn =
        Turn(message, start, lead.toVector, steps.toVector.map((s, ps) => Step(s, ps.toVector)), end)

    def items: Vector[Item] =
      events.indices.foreach(i => events(i).fold(entry(i, _), (x, at) => exchange(x, at)))
      flushMemory()
      turn.foreach(t => emit(Item.OfTurn(t.close(None))))
      out.result()

    /** Adds `item`, after a `NewPrompt` item for each of its calls that `prompts` has (5.8). */
    private def emit(item: Item): Unit =
      item.exchangeIds.flatMap(prompts.get).foreach(mark => out += Item.NewPrompt(mark, item.key))
      out += item: Unit

    private def entryOf(row: Row): Option[Entry] = row.logged.toOption.map(_.entry)

    /** True when the next entry after the event `i` is a `TurnStarted`. */
    private def startsTurn(i: Int): Boolean =
      events.iterator.drop(i + 1).collectFirst { case Left(row) => row }.flatMap(entryOf).contains(Entry.TurnStarted)

    private def flushMemory(): Unit =
      memory.foreach(emit)
      memory = None

    private def entry(i: Int, row: Row): Unit =
      flushMemory()
      (turn, entryOf(row)) match
        case (_, Some(Entry.TurnStarted)) =>
          turn.foreach(t => emit(Item.OfTurn(t.close(None))))
          val opened = OpenTurn(pending, row)
          opened.lead ++= pendingCalls.map(callPart): Unit
          pendingCalls.clear()
          pending = None
          turn = Some(opened)
        case (None, Some(Entry.Input(_, _, _, _))) if startsTurn(i) => pending = Some(row)
        case (None, Some(Entry.Input(_, _, _, _)))                  => out += Item.Message(row): Unit
        case (None, _)                                              => out += Item.Note(row): Unit
        case (Some(t), Some(Entry.TurnEnded(_)))                    =>
          emit(Item.OfTurn(t.close(Some(row))))
          turn = None
        case (Some(t), Some(Entry.StepStarted(_)))                        => t.steps += ((row, ArrayBuffer[Part]())): Unit
        case (Some(t), Some(Entry.Acted(_, _, code))) if t.steps.nonEmpty =>
          reply(t, row)
          if code.exists(_.trim.nonEmpty) then t.parts += Part.Cell(row): Unit
        // A reply that did not parse has no cell (docs/code-harness/CODE_HARNESS_DESIGN.md, 9).
        case (Some(t), Some(Entry.Unparsed(_, _))) if t.steps.nonEmpty         => reply(t, row)
        case (Some(t), Some(Entry.EffectStarted(_, _, _))) if t.steps.nonEmpty => t.parts += Part.Call(row, None): Unit
        case (Some(t), Some(Entry.EffectDone(id, _))) if t.steps.nonEmpty      =>
          val parts = t.parts
          val open  = parts.lastIndexWhere {
            case Part.Call(started, None) => entryOf(started).exists {
                case Entry.EffectStarted(effect, _, _) => effect == id
                case _                                 => false
              }
            case _ => false
          }
          if open >= 0 then
            parts(open) match
              case Part.Call(started, _) => parts(open) = Part.Call(started, Some(row))
              case _                     => parts += Part.Note(row): Unit
          else parts += Part.Note(row): Unit
        case (Some(t), Some(Entry.Observed(_, _, _))) if t.steps.nonEmpty => t.parts += Part.Output(row): Unit
        case (Some(t), _)                                                 => t.parts += Part.Note(row): Unit

    /** Puts the reply `row` of the policy in the `Model` of its calls, or in a new `Model` when it has none. */
    private def reply(t: OpenTurn, row: Row): Unit =
      val parts = t.parts
      parts.lastOption match
        case Some(Part.Model(calls, None)) => parts(parts.size - 1) = Part.Model(calls, Some(row))
        case _                             => parts += Part.Model(Vector.empty, Some(row)): Unit

    /** The part of the exchange `x`. A policy call of a probe or of a child of `rlm` is not a step of this session
      * (`Prompt.policy`), so it is an LLM call of the cell, as a query.
      */
    private def callPart(x: Exchange): Part =
      if Prompt.policy(x) then Part.Model(Vector(x), None)
      else if x.predictor.exists(Summaries) then Part.Memory(Vector(x))
      else Part.Llm(x)

    private def exchange(x: Exchange, at: Long): Unit =
      (turn, pending) match
        case (Some(t), _) =>
          val parts = t.parts
          (parts.lastOption, callPart(x)) match
            case (Some(Part.Model(calls, None)), Part.Model(_, _)) =>
              parts(parts.size - 1) = Part.Model(calls :+ x, None)
            case (Some(Part.Memory(calls)), Part.Memory(_)) => parts(parts.size - 1) = Part.Memory(calls :+ x)
            case (_, part)                                  => parts += part: Unit
        case (None, Some(_)) => pendingCalls += x: Unit
        case (None, None)    =>
          if x.predictor.exists(Summaries) then
            memory = Some(memory.fold(new Item.Memory(Vector(x), at))(m => m.copy(calls = m.calls :+ x)))
          else
            flushMemory()
            emit(Item.Llm(x, at))

  // ── The numbers ──

  private def outcomeOf(row: Row): Option[CellOutcome] =
    row.logged.toOption.map(_.entry).collect { case Entry.Observed(_, outcome, _) => outcome }

  private def failedCall(row: Row): Boolean =
    row.logged.toOption.map(_.entry).exists {
      case Entry.EffectDone(_, EffectResult.Error(_)) => true
      case _                                          => false
    }

  /** The parse error and the start of a reply that did not parse, or none for another row (9). */
  private def unparsedOf(row: Row): Option[(String, String)] =
    row.logged.toOption.map(_.entry).collect { case Entry.Unparsed(error, start) => (error, start) }

  private[inspect] def failedExchange(x: Exchange): Boolean = x.error.nonEmpty || x.status.exists(_ != 200L)

  /** True for the outcome of a cell that did not end well: each outcome but `Ok` and `Submitted`. */
  private def failedOutcome(outcome: CellOutcome): Boolean =
    outcome match
      case CellOutcome.Ok | CellOutcome.Submitted(_) => false
      case _                                         => true

  /** The numbers of `turn` (5.7). */
  def summary(turn: Turn): Summary =
    val parts  = turn.parts
    val errors = parts.count {
      case Part.Output(row)         => outcomeOf(row).exists(failedOutcome)
      case Part.Call(_, Some(done)) => failedCall(done)
      case Part.Model(_, Some(row)) => unparsedOf(row).nonEmpty
      case _                        => false
    } + turn.exchanges.count(failedExchange)
    Summary(
      turn.end.flatMap(at).zip(at(turn.start)).map((end, start) => end - start),
      turn.steps.size,
      parts.count { case Part.Cell(_) => true; case _ => false },
      parts.count { case Part.Call(_, _) => true; case _ => false },
      turn.totals,
      errors
    )

  private def at(row: Row): Option[Long] = row.logged.toOption.map(_.meta.atMillis)

  /** The end of `turn` in words: the reply, or what ended the turn. A turn that runs is `Working`. */
  def endText(turn: Turn): String =
    turn.end.flatMap(_.logged.toOption).map(_.entry) match
      case Some(Entry.TurnEnded(outcome)) => outcome match
          case TurnOutcome.Replied(text)    => text
          case TurnOutcome.Submitted(value) => s"The turn submitted ${value.print}."
          case TurnOutcome.Exhausted        => "The turn used all of its steps, and it ended with no reply."
          case TurnOutcome.Aborted          => "The turn stopped, because a stop came."
          case TurnOutcome.Crashed          => "The turn crashed: its host ended during the turn."
          case TurnOutcome.Failed(error)    => s"The turn failed: $error"
      case _ => "Working"

  // ── The HTML ──

  private[inspect] def thousands(n: Long): String = String.format(Locale.ROOT, "%,d", java.lang.Long.valueOf(n))

  /** A time in words: milliseconds under a second, then seconds with one decimal, then minutes and seconds. */
  private[inspect] def duration(millis: Long): String =
    if millis < 1_000L then s"$millis ms"
    else if millis < 60_000L then String.format(Locale.ROOT, "%.1f s", java.lang.Double.valueOf(millis / 1000.0))
    else s"${millis / 60_000L} min ${millis % 60_000L / 1000L} s"

  private[inspect] def plural(n: Long, word: String): String = s"${thousands(n)} $word${if n == 1L then "" else "s"}"

  /** The cells of the numbers of a row: the time, and the tokens in and out, the cached part and the tokens per second
    * of `totals` (L37). The tokens show only when a request gave its usage.
    */
  private def numbers(time: Option[Long], totals: Option[Totals]): String =
    Vector(
      time.map(duration),
      totals.filter(_.usages > 0).map(t => s"${thousands(t.input)} → ${thousands(t.output)}"),
      totals.flatMap(_.cachedPercent).map(p => s"${Math.round(p)}%"),
      totals.flatMap(_.speed).map(v => s"${Math.round(v)} tok/s")
    ).map(cell => s"""<span class="n">${escape(cell.getOrElse(""))}</span>""").mkString

  /** The cells of a row of totals (L37): the time of the requests, when the row has requests, and their numbers. */
  private def totalCells(totals: Totals): String =
    numbers(Option.when(totals.requests > 0)(totals.millis), Some(totals))

  private def timeOf(x: Exchange): Option[Long] = x.at.zip(x.ended).map((a, b) => b - a)

  private def row(kind: String, summary: String, more: String, cells: String, bad: Boolean = false): String =
    s"""<div class="r k-${kind.toLowerCase(Locale.ROOT)}${if bad then " bad" else ""}">""" +
      s"""<span class="kind">$kind</span><div class="sum">$summary$more</div>$cells</div>"""

  /** The MODEL row of a reply that did not parse (9): a bad row with the first line of its parse error. A click shows
    * the whole error and the start of the reply.
    */
  private def unparsedRow(error: String, start: String): String =
    val (sum, more) = short(error)
    val reply       =
      if start.isEmpty then "" else s"""<details><summary>reply</summary><pre>${escape(start)}</pre></details>"""
    row("MODEL", s"${escape(EntryViews.UnparsedWords)} · $sum", more + reply, numbers(None, None), bad = true)

  /** A text in short: its first line, cut at `limit` characters, and a click for the whole text. */
  private def short(text: String, limit: Int = 160): (String, String) =
    val first = text.linesIterator.nextOption().getOrElse("")
    val cut   = if first.length > limit then first.take(limit) + "…" else first
    val more  =
      if cut == text then ""
      else s"""<details><summary>all</summary><pre>${escape(text)}</pre></details>"""
    (escape(cut), more)

  /** A text of the model in short (L31): its first line, cut at `limit` characters, with its inline Markdown, and a
    * click for the whole text as Markdown.
    */
  private def shortMarkdown(text: String, limit: Int = 160): (String, String) =
    val first = text.linesIterator.nextOption().getOrElse("")
    val cut   = if first.length > limit then first.take(limit) + "…" else first
    val more  =
      if cut == text then ""
      else s"""<details><summary>all</summary><div class="md">${Markdown.html(text)}</div></details>"""
    (Markdown.inline(cut), more)

  /** The link of a row to the page of an exchange (L29): its number in the exchange file, as its page gives it. */
  private[inspect] def xref(session: SessionId, x: Exchange, newTab: Boolean = false): String =
    val number = x.index + 1
    val target = if newTab then """ rel="noopener noreferrer" target="_blank"""" else ""
    s"""<a class="xref" href="/s/${escape(session.value)}/x/${escape(x.id)}" """ +
      s"""title="Exchange $number: the HTTP request and its reply"$target>#$number</a>"""

  /** The path of a URL, or the URL when it has no path. */
  private def pathOf(url: String): String =
    scala.util.Try(java.net.URI(url)).toOption.flatMap(u => Option(u.getRawPath)).filter(_.nonEmpty).getOrElse(url)

  /** An HTTP request to a model in words (5.7, L29): the predictor when it is not the policy, the method and the path,
    * the status, the word `stream` for a stream, and the error. The HTTP rows of the trajectory and the HTTP lines of
    * the Entries view (L34) use these words.
    */
  private[inspect] def httpWords(x: Exchange): String =
    val state = if x.open then "no reply yet" else x.status.fold("no status")(_.toString)
    Vector(
      x.predictor.filterNot(_ == "policy"),
      Some(s"POST ${pathOf(x.url)}"),
      Some(state),
      Option.when(x.stream)("stream"),
      x.error.flatMap(firstLine(_, 120)).map(e => s"error: $e")
    ).flatten.mkString(" · ")

  /** The row of an HTTP request to a model (5.7, L29): its link, its words, and the numbers of the request. */
  private def httpRow(session: SessionId, x: Exchange): String =
    row(
      "HTTP",
      s"""${xref(session, x)} <span class="note">${escape(httpWords(x))}</span>""",
      "",
      numbers(timeOf(x), Some(Totals.of(x))),
      failedExchange(x)
    )

  private def who(row: Row): String =
    row.logged.toOption.map(_.meta.source).fold("") {
      case Source.User               => "You"
      case Source.Controller         => "The controller"
      case Source.Harness            => "The harness"
      case Source.Policy             => "The model"
      case Source.Child(session)     => s"Session ${session.value.take(8)}"
      case Source.Parent(session, _) => s"Session ${session.value.take(8)}"
    }

  private def clock(row: Row): String = at(row).fold("")(Html.time)

  /** A message of the chat: who wrote it, and the minute, with the time to the millisecond on a hover. `html` is the
    * text, already as HTML, and `meta` a line under it.
    */
  private def say(kind: String, by: String, row: Row, html: String, meta: String = ""): String =
    val minute = at(row).fold("")(Html.minute)
    s"""<div class="say $kind"><div class="who" title="${escape(clock(row))}">${escape(s"$by · $minute")}</div>""" +
      s"""<div class="text md">$html</div>""" +
      (if meta.isEmpty then "" else s"""<div class="meta">${escape(meta)}</div>""") + "</div>"

  /** A count in short: `947`, `43.7k`, `1.2M`. */
  private[inspect] def compact(n: Long): String =
    def one(value: Double, unit: String) =
      val text = String.format(Locale.ROOT, "%.1f", java.lang.Double.valueOf(value)).stripSuffix(".0")
      s"$text$unit"
    if n < 1_000L then n.toString else if n < 1_000_000L then one(n / 1e3, "k") else one(n / 1e6, "M")

  /** The first line of `text` that is not blank, cut at `limit` characters, or none. */
  private def firstLine(text: String, limit: Int): Option[String] =
    text.linesIterator.map(_.trim).find(_.nonEmpty).map(l => if l.length > limit then l.take(limit) + "…" else l)

  /** An entry outside a turn in words, for the chat view (5.7): the words of `words`, or none for an entry that the
    * chat leaves out. The chat leaves out the records of the harness (`ScopeRecorded` and `DerivedRead`), and an entry
    * of a turn, which comes outside a turn only on a page that starts in the middle of that turn.
    */
  private[inspect] def event(row: Row): Option[(String, String)] =
    row.logged.toOption.map(_.entry) match
      case Some(
            Entry.ScopeRecorded(_, _) | Entry.DerivedRead(_, _, _) | Entry.PromptRecorded(_) | Entry.Input(_, _, _, _) |
            Entry.TurnStarted |
            Entry.StepStarted(_) | Entry.Acted(_, _, _) | Entry.EffectStarted(_, _, _) | Entry.EffectDone(_, _) |
            Entry.Observed(_, _, _) | Entry.TurnEnded(_) | Entry.Unparsed(_, _) | Entry.Overflowed(_) |
            Entry.Counted(_)
          ) => None
      case _ => words(row)

  /** An entry in words (5.7, L30): a title and its facts, the minute first. The `NOTE` rows of the trajectory and the
    * lines of the chat use these words. A `DerivedRead` has none, so it has no row.
    */
  private[inspect] def words(row: Row): Option[(String, String)] =
    row.logged match
      case Left(_)       => Some(("A row that does not decode", s"#${row.seq}"))
      case Right(logged) =>
        val minute                        = Html.minute(logged.meta.atMillis)
        def first(text  : String): String = firstLine(text, 160).getOrElse("")
        def model(choice: ModelChoice)    = EntryViews.modelWords(choice)
        logged.entry match
          case Entry.Activated(_, config) =>
            val title = if row.seq == 0L then "Session started" else "Session opened again"
            Some((title, s"$minute · ${model(config.model)} · ${modeName(config.mode)} · ${config.steps} steps a turn"))
          case Entry.ModelChanged(choice)  => Some(("Model", s"$minute · ${model(choice)}"))
          case Entry.StrategyChanged(name) =>
            Some(("Context strategy", s"$minute · ${ConfigFields.strategyLabel(name)}"))
          case Entry.GoalChanged(goal)      => Some(("Goal", s"$minute · $goal"))
          case Entry.GoalLoopStarted(limit) => Some(("Goal loop", s"$minute · at most $limit turns with no person"))
          case Entry.GoalChecked(check)     =>
            Some(("Goal check", s"$minute · ${if check.met then "met" else "not met"} · ${check.reason}"))
          case Entry.GoalLoopEnded(why) => Some(("Goal loop ended", s"$minute · ${why.report}"))
          case Entry.JobEnded(job, end) =>
            Some(("Job", s"$minute · ${jobName(job)} ${jobStatusWords(jobStatusOf(end))}"))
          case Entry.Granted(_, rule, life)     => Some(("Allowed", s"$minute · ${ScalaText.line(rule)} ${life.words}"))
          case Entry.StopRequested(reason)      => Some(("Stop", s"$minute · $reason"))
          case Entry.JobsStopRequested(_, r)    => Some(("Stop of jobs", s"$minute · $r"))
          case Entry.Ended(outcome, reason)     => Some(("Session ended", s"$minute · ${outcome.report(reason)}"))
          case Entry.Releasing(plan)            => Some(("Release", s"$minute · ${plural(plan.size.toLong, "step")}"))
          case Entry.Released(step)             => Some(("Released", s"$minute · ${ScalaText.line(step)}"))
          case Entry.ScopeRecorded(head, clean) =>
            Some(("Scope", s"$minute · git head ${head.take(12)} · ${if clean then "no change" else "with changes"}"))
          case Entry.Input(_, text, _, _)    => Some(("Message", s"$minute · ${who(row)}: ${first(text)}"))
          case Entry.TurnStarted             => Some(("Turn started", minute))
          case Entry.StepStarted(step)       => Some((s"Step ${step + 1}", minute))
          case Entry.Acted(_, text, _)       => Some(("Model text", s"$minute · ${first(text)}"))
          case Entry.EffectStarted(_, op, a) =>
            val args = a match
              case Json.Null => ""
              case other     => s" ${firstLine(other.print, 80).getOrElse("")}"
            Some(("API call", s"$minute · $op$args"))
          case Entry.EffectDone(_, _)        => Some(("API result", s"$minute · ${first(resultWords(Some(row)))}"))
          case Entry.Observed(_, outcome, _) => Some(("Cell output", s"$minute · ${first(outcome.words)}"))
          case Entry.TurnEnded(outcome)      => Some(("Turn ended", s"$minute · ${first(outcome.report)}"))
          case Entry.DerivedRead(_, _, _)    => None
          case Entry.PromptRecorded(_)       => None
          case Entry.ReasoningProved(proof)  => Some(("Native reasoning", s"$minute · ${proof.words}"))
          case Entry.Unparsed(error, _)      => Some(("Reply not parsed", s"$minute · ${first(error)}"))
          case Entry.Overflowed(o)           => Some(("Overflow", s"$minute · ${o.words}"))
          case Entry.Counted(c)              => Some(("Tokens", s"$minute · ${c.words}"))

  /** The words of the outcome of a cell. */
  private def outcomeWords(outcome: CellOutcome): String =
    outcome match
      case CellOutcome.Ok                  => "ok"
      case CellOutcome.CompileError(lines) => s"compile error: ${lines.mkString(" ")}"
      case CellOutcome.Failed(exception)   => s"failed: $exception"
      case CellOutcome.TimedOut(millis)    => s"timed out after ${duration(millis)}"
      case CellOutcome.Submitted(value)    => s"submitted ${value.print}"

  /** The words of the result of an API call. */
  private def resultWords(done: Option[Row]): String =
    done.flatMap(_.logged.toOption).map(_.entry) match
      case Some(Entry.EffectDone(_, result)) => result match
          case EffectResult.Value(_, rendered)  => rendered
          case EffectResult.Error(message)      => s"error: $message"
          case EffectResult.NeedsApproval(rule) => s"waits for an approval: ${rule.op}"
          case EffectResult.Unknown             => "unknown: the call did not end"
      case _ => "running"

  private def cellCode(acted: Row): String =
    acted.logged.toOption.map(_.entry).collect { case Entry.Acted(_, _, Some(code)) => code }.getOrElse("")

  /** The HTML of the parts of a step, or of the start of a turn. */
  private def parts(session: SessionId, all: Vector[Part]): String =
    all.zipWithIndex.map { (part, i) =>
      part match
        case Part.Model(calls, Some(row)) if unparsedOf(row).nonEmpty =>
          // A reply that did not parse is a bad MODEL row after its requests (9).
          calls.map(httpRow(session, _)).mkString + unparsedOf(row).fold("")(unparsedRow)
        case Part.Model(calls, acted) =>
          val act         = acted.flatMap(_.logged.toOption).map(_.entry).collect { case a: Entry.Acted => a }
          val text        = act.map(_.text).getOrElse("")
          val (sum, more) = shortMarkdown(text)
          val reasoning   = act.map(_.reasoning).filter(_.trim.nonEmpty).fold("")(r =>
            s"""<details class="reasoning"><summary>Reasoning</summary><pre>${escape(r)}</pre></details>"""
          )
          // Each request is an HTTP row with its numbers, and the reply that the harness read is the MODEL row.
          calls.map(httpRow(session, _)).mkString +
            acted.fold("")(_ => row("MODEL", sum, more + reasoning, numbers(None, None)))
        case Part.Cell(acted) =>
          val code     = cellCode(acted)
          val output   = all.drop(i + 1).collectFirst { case Part.Output(o) => o }
          val outcome  = output.flatMap(outcomeOf)
          val time     = output.flatMap(at).zip(at(acted)).map((end, start) => end - start)
          val lines    = code.linesIterator.size
          val (sum, _) = short(code, 120)
          val words    = outcome.fold("running")(outcomeWords)
          // A compile error can have many lines, so the row shows its start, and the click shows all of it.
          val (said, _) = short(words.replaceAll("\\s+", " "), 80)
          val body      = s"""<code>$sum</code> <span class="note">${escape(plural(lines, "line"))} · $said</span>"""
          val full      = if outcome.exists(failedOutcome) then s"<pre>${escape(words)}</pre>" else ""
          row(
            "CELL",
            body,
            s"""<details><summary>code</summary><pre>${Highlight.sourceHtml(code)}</pre>$full</details>""",
            numbers(time, None),
            outcome.exists(failedOutcome)
          )
        case Part.Call(started, done) =>
          val (op, args) = started.logged.toOption.map(_.entry).collect {
            case Entry.EffectStarted(_, name, _: Json.Null.type) => (name, "")
            case Entry.EffectStarted(_, name, a)                 => (name, a.print)
          }.getOrElse(("call", ""))
          val time           = done.flatMap(at).zip(at(started)).map((end, start) => end - start)
          val (argText, _)   = short(args, 120)
          val (result, more) = short(resultWords(done), 160)
          row(
            "CALL",
            s"""<b>${escape(op)}</b> <code>$argText</code> → $result""",
            more,
            numbers(time, None),
            done.exists(failedCall)
          )
        case Part.Output(o) =>
          val text        = o.logged.toOption.map(_.entry).collect { case Entry.Observed(out, _, _) => out }.getOrElse("")
          val (sum, more) = if text.isEmpty then ("(no output)", "") else short(text)
          row("OUTPUT", s"<code>$sum</code>", more, numbers(None, None))
        case Part.Memory(calls) => memoryRow(session, calls)
        case Part.Llm(x)        => httpRow(session, x)
        case Part.Note(note)    => noteRow(note)
    }.mkString

  /** A `MEMORY` row (5.7): the summary calls, with their links, and the totals of their requests (L37). */
  private def memoryRow(session: SessionId, calls: Vector[Exchange]): String =
    val counts = calls.groupBy(_.predictor.getOrElse("call")).toVector.sortBy(_._1)
      .map((p, xs) => s"${xs.size} $p").mkString(", ")
    val links  = calls.map(xref(session, _)).mkString(" ")
    val totals = Totals.all(calls)
    s"""<div class="r k-memory"><span class="kind">MEMORY</span><div class="sum">${escape(counts)} """ +
      s"""<span class="link">$links</span></div>${numbers(Some(totals.millis), Some(totals))}</div>"""

  /** A `NOTE` row (5.7, L30): the entry in words, and the card of the entry, as the Entries view shows it, behind a
    * click. A `DerivedRead` has no row, and a row that does not decode is a bad row.
    */
  private def noteRow(note: Row): String =
    words(note).fold("") { (title, facts) =>
      val card = note.logged.toOption.fold("")(logged =>
        s"""<details><summary>entry</summary><div class="v-card">${EntryViews.card(logged)}</div></details>"""
      )
      val line = s"""<b>${escape(title)}</b> <span class="note">${escape(facts)}</span>"""
      row("NOTE", line, card, numbers(None, None), note.logged.isLeft)
    }

  /** The HTML of `items` (5.7): each item with its key. The chat view and the trajectory view show the same items, and
    * the class of the body picks the parts of each view: `c-only` for the chat and `t-only` for the trajectory.
    *
    *   - A turn has the message, the line of its work, and its end. Behind a click, the line opens a short list of the
    *     steps in the chat view (`brief`), and each part of each step in the trajectory view. The turn holds the time
    *     of its work in `data-ms` and the count of its steps in `data-steps`, for the bar and the `TOTAL` row.
    *   - Each item with requests holds their totals in `data-t` (`Totals.data`, L37), for the bar and the `TOTAL` row.
    *   - An entry outside a turn is a line of words in the chat (`event`) and a `NOTE` row in the trajectory. An entry
    *     with no words, the memory summaries and the other model calls outside a turn are `quiet`: only the trajectory
    *     shows them.
    *
    * `now` gives the time so far of a turn that runs. With `open`, the line of the work of each turn is open, as the
    * trajectory view shows it (L32).
    */
  def html(session: SessionId, items: Vector[Item], now: Long, open: Boolean = false): String =
    items.map { item =>
      val body = item match
        case Item.OfTurn(turn) => turnHtml(session, turn, now, open)
        case Item.Message(row) => say("other", who(row), row, Markdown.html(messageText(row)))
        case Item.Note(row)    =>
          val note = noteRow(row)
          val line = event(row).fold("")((title, facts) =>
            s"""<div class="ev c-only"><span><b>${escape(title)}</b> ${escape(facts)}</span></div>"""
          )
          if note.isEmpty && line.isEmpty then "" else s"""$line<div class="t-only">$note</div>"""
        case Item.Memory(calls, _)   => memoryRow(session, calls)
        case Item.Llm(x, _)          => httpRow(session, x)
        case Item.NewPrompt(mark, _) => PromptView.html(session, mark)
      // The follow keeps the item of a prompt that it already shows, so its box stays as the person left it (5.8).
      val (kind, attrs) = item match
        case Item.OfTurn(turn) =>
          val s = summary(turn)
          ("turn", s""" data-ms="${s.millis.getOrElse(0L)}" data-steps="${s.steps}" data-t="${s.totals.data}"""")
        case Item.Message(_)                        => ("message", "")
        case Item.NewPrompt(mark, _)                => ("prompt", s""" data-prompt="${escape(mark.call.id)}"""")
        case Item.Note(row) if event(row).isDefined => ("other", "")
        case Item.Memory(_, _) | Item.Llm(_, _)     => ("other quiet", s""" data-t="${item.totals.data}"""")
        case _                                      => ("other quiet", "")
      if body.isEmpty then "" else s"""<section class="item $kind" data-key="${item.key}"$attrs>$body</section>"""
    }.mkString

  private[inspect] def messageText(row: Row): String =
    row.logged.toOption.map(_.entry).collect { case Entry.Input(_, text, _, _) => text }.getOrElse("")

  /** The time of each step of `turn`: from its `StepStarted` to the next one, or to the end of the turn. */
  private def stepTimes(turn: Turn): Vector[Option[Long]] =
    turn.steps.zipWithIndex.map { (step, k) =>
      val end = turn.steps.lift(k + 1).map(_.start).orElse(turn.end).flatMap(at)
      end.zip(at(step.start)).map((b, a) => b - a)
    }

  /** The number of a step from 1, as the status of the prompt gives it (L29): `StepStarted(0)` is step 1. */
  private def stepNumber(step: Step, k: Int): Int =
    step.start.logged.toOption.map(_.entry).collect { case Entry.StepStarted(i) => i }.getOrElse(k) + 1

  private def replied(turn: Turn): Boolean =
    turn.end.flatMap(_.logged.toOption).map(_.entry).exists {
      case Entry.TurnEnded(TurnOutcome.Replied(_)) => true
      case _                                       => false
    }

  /** True for a turn that ended well: with a reply, or with a value of `submit`, as a child session ends a turn. */
  private def endedWell(turn: Turn): Boolean =
    turn.end.flatMap(_.logged.toOption).map(_.entry).exists {
      case Entry.TurnEnded(TurnOutcome.Replied(_) | TurnOutcome.Submitted(_)) => true
      case _                                                                  => false
    }

  /** The work of a turn in short, for the chat view (5.7). Each step shows its exchanges, the parsed reply, the code
    * and the output in journal order. The last line gives the memory summaries and opens the turn in the trajectory.
    */
  private def brief(session: SessionId, turn: Turn): String =
    val times = stepTimes(turn)
    val lines = turn.steps.zipWithIndex.map { (step, k) =>
      val next = turn.steps.lift(k + 1).flatMap(_.exchanges.find(Prompt.policy))
      val body = briefStep(session, step, k == turn.steps.size - 1 && replied(turn), next)
      s"""<div class="bstep"><span class="i">${stepNumber(step, k)}</span><div class="step-body">$body</div>""" +
        s"""<span class="n">${escape(times(k).fold("")(duration))}</span></div>"""
    }
    val memory = turn.parts.collect { case Part.Memory(calls) => calls }.flatten
    val words  =
      if memory.isEmpty then ""
      else
        val count = if memory.size == 1 then "1 memory summary" else s"${memory.size} memory summaries"
        s"$count · ${duration(memory.flatMap(timeOf).sum)} · "
    lines.mkString + s"""<div class="bfoot">${escape(words)}<button data-goto>Open in the trajectory</button></div>"""

  /** The visible events of one Chat step. An exchange can start during a cell or after its output. */
  private def briefStep(session: SessionId, step: Step, finalReply: Boolean, next: Option[Exchange]): String =
    def http(calls: Vector[Exchange], label: String): String =
      if calls.isEmpty then ""
      else
        val links = calls.map(x => xref(session, x, newTab = true)).mkString(" ")
        s"""<span class="bexchanges">${escape(label)} $links</span>"""

    val reply   = step.parts.collectFirst { case Part.Model(_, Some(row)) => row }
    val acted   = reply.flatMap(_.logged.toOption).map(_.entry).collect { case a: Entry.Acted => a }
    val failure = reply.flatMap(unparsedOf).map(_._1)
    val text    =
      if finalReply && acted.flatMap(_.code).forall(_.trim.isEmpty) then "The reply"
      else if failure.nonEmpty then EntryViews.UnparsedWords
      else acted.fold("Working")(a => firstLine(a.text, 200).getOrElse(""))
    val parseError = failure.fold("") { error =>
      s"""<span class="c"><span class="bad">✗</span> ${escape(firstLine(error, 120).getOrElse(""))}</span>"""
    }
    val model    = s"""<span class="t">${Markdown.inline(text)}$parseError</span>"""
    val observed = step.parts.collectFirst { case Part.Output(row) => row }
    val lines    = step.parts.map {
      case Part.Model(calls, action) => http(calls, "HTTP") + action.fold("")(_ => model)
      case Part.Memory(calls)        => http(calls, "HTTP · memory summary")
      case Part.Llm(x)               => http(Vector(x), x.predictor.fold("HTTP")(p => s"HTTP · $p"))
      case Part.Cell(row)            =>
        val code    = cellCode(row)
        val preview = escape(firstLine(code, 120).getOrElse(""))
        val pending = if observed.isDefined then "" else """ <span class="run">…</span>"""
        val full    = Highlight.sourceHtml(code).replace("\r", "&#13;")
        s"""<details data-code="${row.seq}"><summary class="c">Code$pending <code>$preview</code></summary>""" +
          s"<pre><code>$full</code></pre></details>"
      case Part.Output(row) =>
        val failed = outcomeOf(row).exists(failedOutcome) || step.parts.exists {
          case Part.Call(_, Some(done)) => failedCall(done)
          case _                        => false
        }
        val mark = if failed then """<span class="bad">✗</span>""" else """<span class="ok">✓</span>"""
        briefOutput(session, row, mark, next)
      case _ => ""
    }.mkString
    if reply.isEmpty then lines + model else lines

  /** The cut notice in a cell preview, including journals written before previews kept both ends. */
  private val CutNote =
    ("""\n(\[\d+ (?:characters were cut from the middle\. [^\n]*|""" +
      """more characters were cut\. Print a smaller part of the value to see them\.)\])(?=\n|\z)""").r

  private def briefOutput(session: SessionId, row: Row, mark: String, next: Option[Exchange]): String =
    val output      = row.logged.toOption.map(_.entry).collect { case Entry.Observed(o, _, _) => o }.getOrElse("")
    val preview     = firstLine(output, 100).getOrElse("(empty)")
    val observation = next.flatMap(Chat.policyObservation)
    val source      = next.fold("Recorded cell output · No next step request recorded") { x =>
      val link = xref(session, x, newTab = true)
      if observation.isDefined then s"Observation sent in exchange $link"
      else s"Recorded cell output · Observation unavailable in exchange $link"
    }
    val value = observation.getOrElse(output)
    val cut   = CutNote.findFirstMatchIn(value)
    val count = cut.fold("")(m => s" · Cut after ${plural(m.start, "character")}")
    // The HTML parser normalizes literal carriage returns. Keep them in the text a person can select and copy.
    def literal(s: String): String = escape(s).replace("\r", "&#13;")
    val shown                      = cut.fold(literal(value)) { m =>
      literal(value.take(m.start(1))) + s"<mark>${escape(m.group(1))}</mark>" + literal(value.drop(m.end))
    }
    s"""<details data-output="${row.seq}"><summary class="c">Output $mark <code>${escape(preview)}</code></summary>""" +
      s"""<div class="output-source">$source$count</div><pre tabindex="0"><code>$shown</code></pre></details>"""

  /** The turns of `items` by the `seq` of their `TurnStarted`, for the bands of the Entries view (L35). */
  private[inspect] def turns(items: Vector[Item]): Map[Long, Turn] =
    items.collect { case Item.OfTurn(turn) => turn.start.seq -> turn }.toMap

  /** The numbers of `turn` in words (5.7): its time, its steps, its cells, its calls, the tokens of its requests and
    * its errors. A turn that runs is `Working`, with its time up to `now`. The trajectory and the band of the Entries
    * view show them.
    */
  private[inspect] def facts(turn: Turn, now: Long): String =
    val s      = summary(turn)
    val time   = s.millis.orElse(at(turn.start).map(now - _)).fold("")(duration)
    val verb   = if turn.end.isEmpty then "Working" else "Worked"
    val tokens = s.totals
    Vector(
      Some(s"$verb $time"),
      Some(plural(s.steps, "step")),
      Some(plural(s.cells, "cell")),
      Some(plural(s.calls, "call")),
      Option.when(tokens.input + tokens.output > 0L)(s"${compact(tokens.input)} → ${compact(tokens.output)} tokens"),
      Option.when(s.errors > 0)(plural(s.errors, "error"))
    ).flatten.mkString(" · ")

  /** The `TOTAL` row of the trajectory (5.7, L37): the turns, the steps and the requests of `items`, and the totals of
    * the requests. The script of the page makes the row again from `data-steps` and `data-t` after each follow.
    */
  def totalRow(items: Vector[Item]): String =
    val turns  = items.collect { case Item.OfTurn(turn) => turn }
    val totals = Totals.sum(items.map(_.totals))
    val words  = Vector(
      plural(turns.size, "turn"),
      plural(turns.map(_.steps.size).sum, "step"),
      plural(totals.requests, "request")
    ).mkString(" · ")
    s"""<div class="r totals" id="page-totals"><span class="kind">TOTAL</span>""" +
      s"""<div class="sum">${escape(words)}</div>${totalCells(totals)}</div>"""

  /** The mark of the end of `turn`: `…` for a turn that runs, `✗` for a turn that did not end well, and else `✓`. */
  private[inspect] def mark(turn: Turn): String =
    if turn.end.isEmpty then """<span class="mk run">…</span>"""
    else if !endedWell(turn) then """<span class="mk bad">✗</span>"""
    else """<span class="mk ok">✓</span>"""

  private def turnHtml(session: SessionId, turn: Turn, now: Long, open: Boolean): String =
    val s       = summary(turn)
    val bad     = turn.end.isDefined && !endedWell(turn)
    val message = turn.message.fold("")(m => say("person", who(m), m, Markdown.html(messageText(m))))
    val lead    = if turn.lead.isEmpty then "" else s"""<div class="step">${parts(session, turn.lead)}</div>"""
    val times   = stepTimes(turn)
    // The head of a step gives its time and the count of its requests, and its number columns their totals (L37).
    val steps = turn.steps.zipWithIndex.map { (step, k) =>
      val totals = step.totals
      val took   = times(k).fold("")(t => s" · ${duration(t)}")
      val asked  = if totals.requests == 0 then "" else s" · ${plural(totals.requests, "request")}"
      s"""<div class="step"><div class="r step-head"><span class="kind"></span><div class="sum">""" +
        s"""Step ${stepNumber(step, k)} · ${escape(clock(step.start))}${escape(took + asked)}</div>""" +
        s"""${totalCells(totals)}</div>""" + parts(session, step.parts) + "</div>"
    }.mkString
    val turnRow =
      val words = s"${plural(turn.steps.size, "step")} · ${plural(s.totals.requests, "request")}"
      row("TURN", escape(words), "", totalCells(s.totals))
    val end = turn.end.fold(s"""<div class="say working"><div class="text">Working</div></div>""") { e =>
      val text = e.logged.toOption.map(_.entry) match
        case Some(Entry.TurnEnded(TurnOutcome.Replied(reply))) => Markdown.html(reply)
        case _                                                 => s"<p>${escape(endText(turn))}</p>"
      val meta = Vector(at(e).map(Html.minute), s.millis.map(duration)).flatten.mkString(" · ")
      say(if bad then "reply bad" else "reply", "The reply", e, text, meta)
    }
    val work = s"""<div class="brief c-only">${brief(session, turn)}</div>""" +
      s"""<div class="traj t-only">$turnRow$lead$steps</div>"""
    val memory = TurnMemory.html(session, turn)
    s"""$message<details class="work"${if open then " open" else ""}><summary>${mark(turn)}""" +
      s"""${escape(facts(turn, now))}</summary>$work</details>$memory$end"""
