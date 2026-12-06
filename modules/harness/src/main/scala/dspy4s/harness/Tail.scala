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
  def start(sizes: Vector[Int], limit: TailLimit): Int =
    // before(i) is the characters of the turns before the turn i.
    val before = sizes.scanLeft(0L)(_ + _)
    sizes.indices.foldLeft(0) { (from, newest) =>
      def held(first: Int): Long = before(newest + 1) - before(first)
      if held(from) <= limit.chars then from
      else
        (from to newest).find(held(_) <= limit.target)
          .getOrElse(if sizes(newest) <= limit.chars then newest else newest + 1)
    }
