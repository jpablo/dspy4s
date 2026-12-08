package dspy4s.harness

import dspy4s.harness.kernel.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

/** The laws of the search of the memory log (CODE_HARNESS_CONTEXT.md, 8.4, step 4). */
class MemorySearchLaws extends ScalaCheckSuite:

  private def log(texts: String*): Vector[MemoryMessage] =
    texts.toVector.zipWithIndex.map((t, i) => MemoryMessage(MessageKind.Cell, t, i.toLong))

  private def refs(result: String): Vector[String] =
    """\[0\.(\d+)\]""".r.findAllMatchIn(result).map(_.group(1)).toVector

  private val words = Gen.oneOf("alpha", "beta", "Gamma", "delta", "model", "list")

  property("Search: a hit holds each word of the query in any case, and each message with them is a hit") {
    forAll(Gen.listOfN(12, Gen.listOfN(4, words).map(_.mkString(" "))), Gen.listOfN(2, words)) { (texts, query) =>
      val l      = log(texts*)
      val result = MemorySearch.search(l, query.mkString(" "), limit = 100).fold(fail(_), identity)
      val want   = l.indices.filter(i => query.forall(w => l(i).text.toLowerCase.contains(w.toLowerCase)))
      assertEquals(refs(result).map(_.toInt).sorted, want.toVector)
    }
  }

  test("Search: the hits come newest first, at most the limit, and the first line counts all of them") {
    val l      = log((0 until 30).map(i => s"entry $i of the model list")*)
    val result = MemorySearch.search(l, "MODEL list").fold(fail(_), identity)
    assertEquals(refs(result), (29 to 20 by -1).map(_.toString).toVector)
    assert(result.linesIterator.next().startsWith("30 messages match."), result)
    assert(result.contains("""zoom("0.i")"""), result)
  }

  test("Search: an excerpt is one line around the first match, and a query with no word is an error") {
    val text   = ("x" * 500) + " the line\nof gpt-6-luna\n" + ("y" * 500)
    val result = MemorySearch.search(log(text), "gpt-6-luna").fold(fail(_), identity)
    val hit    = result.linesIterator.find(_.startsWith("[0.0]")).get
    assert(hit.contains("of gpt-6-luna") && hit.startsWith("[0.0] …") && hit.endsWith("…"), hit)
    assert(hit.length < MemorySearch.ExcerptChars + 20, hit)
    assert(MemorySearch.search(log(text), "  ").isLeft)
    assert(MemorySearch.search(log(text), "nothing-here").exists(_.startsWith("No message")))
  }

  test("Search: zoom reads the message 0.i of the log in a strategy with no memory") {
    val zooms = ZoomSource()
    zooms.setLog(log("first", "second"))
    assertEquals(zooms.zoom("0.1"), Right("second"))
    assert(zooms.zoom("0.2").left.exists(_.contains("0.0 to 0.1")))
    assert(zooms.search("SECOND").exists(_.contains("[0.1] second")))
  }

  test("Search: the window notes an earlier turn with cells, because it shows no cell of that turn") {
    val request                                           = RequestId("FAKE-REQUEST")
    def turn(n: Int, code: Option[String]): Vector[Entry] =
      Vector(
        Entry.Input(request, s"message <$n>", Map.empty, Source.User),
        Entry.TurnStarted,
        Entry.StepStarted(0),
        Entry.Acted("", s"look <$n>", code)
      ) ++ code.map(_ => Entry.Observed(s"output <$n>", CellOutcome.Ok, Map.empty)).toVector ++ Vector(
        Entry.StepStarted(1),
        Entry.Acted("", s"reply <$n>", None),
        Entry.TurnEnded(TurnOutcome.Replied(s"reply <$n>"))
      )
    val entries = turn(0, Some("println(0)")) ++ turn(1, None) :+ Entry.Input(request, "next", Map.empty, Source.User)
    val journal =
      Support.logOf(1000L, (Entry.Activated(SessionTree.versions, Support.config(TurnKind.Chat)) +: entries)*)
    val history = Window.project(journal, (), 40_000).history.messages.map(_.toString)
    assertEquals(history.size, 2)
    // The cell of turn 0 is the message 0.1 of the log, after the message of the person.
    assert(history(0).contains("0.1") && history(0).contains(") reads it"), history(0))
    assert(!history(0).contains("output <0>"), history(0))
    assert(!history(1).contains("left out"), history(1))
  }
