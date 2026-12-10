package dspy4s.harness

import dspy4s.harness.kernel.{CellOutcome, Entry}
import zio.blocks.schema.json.Json

import scala.util.Try

/** The laws of the cuts of a text for the journal, for a model and for a terminal (CODE_HARNESS_DESIGN.md, 4.1). The
  * JSON writer of the journal refuses a surrogate with no pair, so each cut must keep each character whole.
  */
class TextCutLaws extends munit.FunSuite:

  private val pair = "😀"

  /** True when each surrogate of `text` is in a pair. `codePoints` gives a surrogate with no pair as a code point of
    * its own, in the range of the surrogates.
    */
  private def whole(text: String): Boolean = text.codePoints().allMatch(cp => cp < 0xd800 || cp > 0xdfff)

  /** True when the JSON writer of the journal takes `text`. */
  private def writable(text: String): Boolean = Try(Json.String(text).print).isSuccess

  test("Cut: textPrefix, textSuffix and cutEnd never cut a surrogate pair") {
    val text = "a" * 10 + pair + "b" * 10
    (0 to text.length + 1).foreach { n =>
      Vector(textPrefix(text, n), textSuffix(text, n)).foreach { cut =>
        assert(cut.length <= n, s"$n: $cut")
        assert(whole(cut), s"$n: $cut")
      }
    }
    assertEquals(textPrefix(text, 11), "a" * 10)
    assertEquals(textPrefix(text, 12), "a" * 10 + pair)
    assertEquals(textSuffix(text, 11), "b" * 10)
    assertEquals(textSuffix(text, 12), pair + "b" * 10)
    assertEquals(cutEnd(text, 9, 2), 10)
    assertEquals(textPrefix(text, -1), "")
  }

  test("Cut: the JSON writer of the journal refuses a surrogate with no pair, so a cut must keep the pairs") {
    assert(!writable(("a" * 10 + pair).take(11)))
    assert(writable(textPrefix("a" * 10 + pair, 11)))
  }

  test("Cut: the text of a long value of a call keeps each character whole") {
    val text = Recorder.rendered(Json.String("a" * 1999 + pair + "b" * 100))
    assert(whole(text) && writable(text), text.takeRight(60))
    assert(text.startsWith("a" * 1999) && text.contains("more]"), text.takeRight(60))
  }

  test("Cut: Window.cut keeps each character whole") {
    val text = Window.cut("a" * 99 + pair + "b" * 100, 100)
    assert(whole(text) && writable(text), text)
    assert(text.startsWith("a" * 99) && text.contains("more characters were cut"), text)
  }

  test("Cut: the cell preview keeps both ends within the budget and preserves Unicode") {
    val text = "start" + pair * 3_000 + "end"
    for limit <- 1 to 125 do
      val preview = Window.cellPreview(text, limit, 5L, Vector.empty)
      assert(whole(preview) && writable(preview) && preview.length <= limit, preview)
    val preview = Window.cellPreview(text, 4_000, 5L, Vector(text, "other command"))
    assert(preview.startsWith("start") && preview.endsWith("end") && preview.length <= 4_000, preview)
    assert(preview.contains("execOutput(5, 1, 20, command = 1)") && preview.contains("Choose command 1 to 2"), preview)
    assertEquals(Window.cellPreview("small output", 4_000, 5L, Vector.empty), "small output")
  }

  test("Cut: the source of a compress call of the memory tree keeps each character whole") {
    val text = MemoryTree.compressSource("a" * (MemoryTree.MaxSource - 1) + pair + "b")
    assert(whole(text) && writable(text) && text.length <= MemoryTree.MaxSource, text.takeRight(10))
  }

  test(
    "Cut: Window.ends keeps the start and the end within the limit, keeps each character whole, and counts the cut"
  ) {
    // The cut of an output in the history and of a part of a transcript (the review of 2026-12-09, finding 2).
    val text = "start" + pair * 3_000 + "end"
    val note = (n: Int) => s"[$n cut]"
    for limit <- -1 to 125 do
      val cut = Window.ends(text, limit, note)
      assert(whole(cut) && writable(cut) && cut.length <= limit.max(0), s"$limit: $cut")
    val cut = Window.ends(text, 200, note)
    assert(cut.startsWith("start") && cut.endsWith("end"), cut)
    val omitted = cut.linesIterator.mkString.replaceAll("[^0-9]", "").toInt
    assertEquals(cut.length - note(omitted).length + omitted, text.length, cut)
    assertEquals(Window.ends("small", 5, note), "small")
    assertEquals(Window.ends("small", 3, note).length, 3)
  }

  test("Cut: Harness.transcript keeps the newest parts whole, after a note of the cut, within the limit") {
    // Finding 2 of the review of 2026-12-09: the finisher read the start of the work, and lost its last steps.
    val log = Support.logOf(
      0L,
      (0 until 6).map(n => Entry.Observed(s"FAKE-PART-$n " + "x" * 90 + s" END-$n", CellOutcome.Ok, Map.empty))*
    )
    val whole = Harness.transcript(log, 10_000)
    assert(!whole.contains("oldest parts"), whole)
    val text = Harness.transcript(log, 400)
    assert(text.length <= 400, s"${text.length}: $text")
    assert(text.startsWith(Harness.transcriptCut(4)), text)
    assert(text.contains("FAKE-PART-5") && text.contains("FAKE-PART-4") && !text.contains("FAKE-PART-3"), text)
    // No part fits 150 characters with the note, so the newest part keeps its start and its end.
    val one = Harness.transcript(log, 150)
    assert(one.length <= 150 && one.startsWith(Harness.transcriptCut(5)), one)
    assert(one.endsWith("END-5"), one)
    assert(one.contains("characters were cut from the middle"), one)
  }
