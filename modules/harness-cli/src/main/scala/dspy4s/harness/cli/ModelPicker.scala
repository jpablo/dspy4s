package dspy4s.harness.cli

import dspy4s.harness.host.ModelPair
import org.jline.terminal.Terminal

import java.util.Locale

/** A model in the picker of `/model`: an enabled model, its window and its levels in words (or no words), and true for
  * the model of the session.
  */
final case class ModelItem(pair: ModelPair, words: String, current: Boolean) derives CanEqual

/** The picker of `/model` in the rich console (docs/code-harness/PROVIDERS.md, 6.1), as the picker of `--resume`: the
  * enabled models, with a search of their full names. It starts on the model of the session. The arrow keys move the
  * selection, a typed text searches, Enter gives the selected model, and Esc or Ctrl-C gives none. The keys are those
  * of `Picker.stepOver`, so Ctrl+A changes nothing. The state and its steps are pure, and `run` gives them the keys of
  * the terminal.
  */
object ModelPicker:

  /** The models that the picker shows for `pick`: the models of `items` whose full name holds the search, in lower
    * case. The order of `items` stays.
    */
  def shown(items: Vector[ModelItem], pick: Pick): Vector[ModelItem] =
    val query = pick.query.trim.toLowerCase(Locale.ROOT)
    if query.isEmpty then items else items.filter(_.pair.fullName.toLowerCase(Locale.ROOT).contains(query))

  /** The first state for a window of `window` rows: the model of the session selected, else the first model. */
  def start(items: Vector[ModelItem], window: Int): Pick =
    Picker.fitted(Pick(at = items.indexWhere(_.current).max(0)), items.size, window)

  /** The step of `key` from `pick` (`Picker.stepOver`). */
  def step(pick: Pick, key: PickKey, items: Vector[ModelItem], window: Int): PickNext[ModelPair] =
    Picker.stepOver(pick, key, shown(items, pick).map(_.pair), window)

  /** The rows of the screen of the picker: a head with the place of the selection, the search, the models of the
    * window, and the keys. Each row has fewer columns than `width`, so no row wraps.
    */
  def rowsOf(items: Vector[ModelItem], pick: Pick, width: Int, window: Int, g: Glyphs): Vector[Row] =
    val rows  = shown(items, pick)
    val now   = Picker.fitted(pick, rows.size, window)
    val dot   = s" ${g.dot} "
    val which = if rows.isEmpty then "none" else s"${now.at + 1} of ${rows.size}"
    val head  = Row(Vector(Span("Pick the model of the session", Tone.Accent), Span(s"$dot$which", Tone.Dim)))
    val find  = Row(Vector(Span("Search: ", Tone.Dim), Span(visible(pick.query), Tone.Plain)))
    val body  =
      if rows.isEmpty then Vector(Row.of("No enabled model matches the search.", Tone.Dim))
      else
        val nameWidth = rows.map(_.pair.fullName.length).max
        rows.slice(now.top, now.top + window.max(1)).zipWithIndex.map { (item, i) =>
          val selected = now.top + i == now.at
          val mark     = if selected then Span(s"${g.prompt} ", Tone.Accent) else Span("  ", Tone.Plain)
          val name     =
            Span(visible(item.pair.fullName).padTo(nameWidth, ' '), if selected then Tone.Accent else Tone.Plain)
          Row(
            Vector(mark, name) ++ Option.when(item.words.nonEmpty)(Span(s"  ${item.words}", Tone.Dim)) ++
              Option.when(item.current)(Span(s"${dot}this session", Tone.Warn))
          )
        }
    val arrows = if g == Glyphs.ascii then "Up/Down" else "↑↓"
    val keys   = Row.of(Vector(s"$arrows move", "Enter picks", "type to search", "Esc ends").mkString(dot), Tone.Dim)
    ((head +: find +: body) :+ keys).map(Picker.fit(_, width - 1, g))

  /** Runs the picker on `terminal` (`Picker.session`), and gives the picked model, or none. */
  def run(terminal: Terminal, color: Boolean, items: Vector[ModelItem]): Option[ModelPair] =
    Picker.session(
      terminal,
      color,
      start(items, _),
      (pick, key, window) => step(pick, key, items, window),
      (pick, width, window, glyphs) => rowsOf(items, pick, width, window, glyphs)
    )
