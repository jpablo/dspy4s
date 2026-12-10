package dspy4s.harness

/** The limit of the tail of the memory tree (CODE_HARNESS_DESIGN.md, 7.3, choice 22). The tail is the newest turns that
  * ended and that the history shows as their full messages. The full messages of the tail take at most `chars`
  * characters. `field` is the most characters of one field of a message in the count of a turn. A host sets it to
  * `Window.fieldChars` of its budget, so the count of a turn is the size of its messages in the history. A limit of no
  * characters gives no tail: each turn that ended is a part of the memory.
  */
final case class TailLimit(chars: Int, field: Int) derives CanEqual:

  /** The most characters of the tail after its start moves: half of the limit (the choice of 2026-12-05). So the start
    * moves seldom, and the prompt before the new messages stays the same for many turns.
    */
  def target: Int = chars / 2

object TailLimit:

  /** No tail. */
  val none: TailLimit = TailLimit(0, 0)

/** The tail of the memory tree (7.3, choice 22): which turns that ended stay in the history as their full messages. */
object Tail:

  /** The index of the first turn of the tail, for turns that ended with the sizes `sizes` in characters, oldest first.
    * The turns from this index are the tail, and the turns before it are parts of the memory. The result is the number
    * of the turns when no turn is in the tail.
    *
    * The start is a fold of the ends of the turns, oldest first:
    *
    *   - While the tail and the new turn take at most `limit.chars`, the start stays.
    *   - Else the oldest turns go out of the tail until it takes at most `limit.target`. The fewest turns go out.
    *   - The newest turn stays when it takes at most `limit.chars` alone, also when it is more than the target. A
    *     larger turn goes out too, and then the tail is empty.
    *
    * So the tail never takes more than `limit.chars`, and `start(sizes.take(k), limit)` never goes down when `k` goes
    * up. The start of a session depends only on the sizes of its turns and on the limit.
    */
  def start(sizes: Vector[Int], limit: TailLimit): Int = fold(sizes.map(TurnSize.whole), limit).first

  /** The start of the tail and the cut outputs, for turns that ended with the sizes `turns`, oldest first
    * (CODE_HARNESS_CONTEXT.md, 8.4, step 2). The fold of `start` gets one more step before a turn leaves the tail:
    *
    *   - While the tail and the new turn take at most `limit.chars`, the state stays.
    *   - Else the outputs of the tail take their short form, oldest first, until the tail takes at most `limit.target`.
    *     The outputs of the two newest turns keep their full text. This step needs no model call.
    *   - When the tail takes more than `limit.target` after each such cut, the oldest turns leave the tail as in
    *     `start`, with their outputs cut.
    *
    * So `first` and `cut` never go down when a turn ends, and the history changes only when the tail passes its limit.
    * A turn with no output that can take the short form gives the start of `start`.
    */
  def fold(turns: Vector[TurnSize], limit: TailLimit): TailStart =
    starts(turns, limit).lastOption.getOrElse(TailStart(0, 0))

  /** The state of `fold` after each turn of `turns`, oldest first: the element `k` is `fold(turns.take(k + 1), limit)`.
    * So the prefix summary finds each move of the start, as the turns ended one after the other, also when an update
    * reads many turns at one time.
    */
  def starts(turns: Vector[TurnSize], limit: TailLimit): Vector[TailStart] =
    // outputsBefore(i) is the number of the outputs of the turns before the turn i.
    val outputsBefore = turns.map(_.outputs).scanLeft(0)(_ + _)
    turns.indices.scanLeft(TailStart(0, 0)) { (at, newest) =>
      def held(first: Int, cut: Int): Long = (first to newest).iterator.map(i =>
        turns(i).at(TailStart.cutOf(turns, cut, i)).toLong
      ).sum
      if held(at.first, at.cut) <= limit.chars then at
      else
        // The outputs of the turns before the two newest turns can take the short form.
        val from     = at.cut.max(outputsBefore(at.first))
        val eligible = outputsBefore((newest - 1).max(0)).max(from)
        (from to eligible).find(held(at.first, _) <= limit.target) match
          case Some(cut) => TailStart(at.first, cut)
          case None      =>
            val first = (at.first to newest).find(held(_, eligible) <= limit.target)
              .getOrElse(if turns(newest).at(0) <= limit.chars then newest else newest + 1)
            TailStart(first, eligible)
    }.toVector.drop(1)

/** The characters of the full messages of a turn that ended, with the outputs of its cells cut
  * (CODE_HARNESS_CONTEXT.md, 8.4, step 2). `chars(k)` is the size when the first `k` outputs of the turn have their
  * short form, a note with a reference (`Window.outputNote`). So `chars(0)` is the size of the whole turn, and the turn
  * has `chars.size - 1` outputs that can take the short form.
  */
final case class TurnSize(chars: Vector[Int]) derives CanEqual:

  /** The number of the outputs of the turn that can take the short form. */
  def outputs: Int = chars.size - 1

  /** The characters of the turn when its first `cut` outputs have their short form. */
  def at(cut: Int): Int = chars(cut.max(0).min(outputs))

object TurnSize:

  /** A turn of `chars` characters with no output that can take the short form. */
  def whole(chars: Int): TurnSize = TurnSize(Vector(chars))

/** The state of the tail after the end of a turn (CODE_HARNESS_CONTEXT.md, 8.4, step 2). `first` is the index of the
  * first turn of the tail. `cut` is the number of the outputs that have their short form, counted over all the turns
  * that ended, oldest first. Only the outputs of the turns from `first` show in the history.
  */
final case class TailStart(first: Int, cut: Int) derives CanEqual

object TailStart:

  /** The number of the outputs of the turn `turn` that have their short form, for the outputs `cut` of all turns. */
  def cutOf(
      turns: Vector[TurnSize],
      cut  : Int,
      turn : Int
  ): Int = (cut - turns.take(turn).map(_.outputs).sum).max(0).min(turns(turn).outputs)
