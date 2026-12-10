package dspy4s.harness

import dspy4s.harness.guest.SessionRef
import dspy4s.harness.kernel.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import scala.util.Try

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
      val result = MemorySearch.search(l, query.mkString(" "), SearchOf.Own, limit = 100).fold(fail(_), identity)
      val want   = l.indices.filter(i => query.forall(w => l(i).text.toLowerCase.contains(w.toLowerCase)))
      assertEquals(refs(result).map(_.toInt).sorted, want.toVector)
    }
  }

  test("Search: the hits come newest first, at most the limit, and the first line counts all of them") {
    val l      = log((0 until 30).map(i => s"entry $i of the model list")*)
    val result = MemorySearch.search(l, "MODEL list", SearchOf.Own).fold(fail(_), identity)
    assertEquals(refs(result), (29 to 20 by -1).map(_.toString).toVector)
    assert(result.linesIterator.next().startsWith("30 messages match."), result)
    assert(result.contains("""zoom("0.i")"""), result)
  }

  test("Search: an excerpt is one line around the first match, and a query with no word is an error") {
    val text   = ("x" * 500) + " the line\nof gpt-6-luna\n" + ("y" * 500)
    val result = MemorySearch.search(log(text), "gpt-6-luna", SearchOf.Own).fold(fail(_), identity)
    val hit    = result.linesIterator.find(_.startsWith("[0.0]")).get
    assert(hit.contains("of gpt-6-luna") && hit.startsWith("[0.0] …") && hit.endsWith("…"), hit)
    assert(hit.length < MemorySearch.ExcerptChars + 20, hit)
    assert(MemorySearch.search(log(text), "  ", SearchOf.Own).isLeft)
    assert(MemorySearch.search(log(text), "nothing-here", SearchOf.Own).exists(_.startsWith("No message")))
  }

  // The review of 2026-12-09 (finding 8): each text of a search names the calls of its reader. In a cell of the
  // controller, zoom(ref) reads the memory of the controller, so the hits of another session need zoom(session, ref).

  test("Search: each text of a search of the own journal names the calls of the turn and this session") {
    val hits = MemorySearch.search(log("FAKE-HIT"), "fake-hit", SearchOf.Own).fold(fail(_), identity)
    assert(hits.endsWith("""zoom("0.i") reads the whole message 0.i."""), hits)
    val none = MemorySearch.search(log("FAKE-HIT"), "fake-nothing", SearchOf.Own).fold(fail(_), identity)
    assert(none.startsWith("No message of this session holds"), none)
    val noWord = MemorySearch.search(log("FAKE-HIT"), " ", SearchOf.Own).swap.getOrElse(fail("no error"))
    assert(noWord.endsWith("""for example search("model list")."""), noWord)
  }

  test("Search: each text of a search of another journal names the calls of Sessions and the session by its id") {
    val of   = SearchOf.Peer(SessionRef("FAKE-S"))
    val hits = MemorySearch.search(log("FAKE-HIT"), "fake-hit", of).fold(fail(_), identity)
    assert(hits.endsWith("""zoom(SessionRef("FAKE-S"), "0.i") reads the whole message 0.i."""), hits)
    val none = MemorySearch.search(log("FAKE-HIT"), "fake-nothing", of).fold(fail(_), identity)
    assert(none.startsWith("No message of the session FAKE-S holds"), none)
    val noWord = MemorySearch.search(log("FAKE-HIT"), " ", of).swap.getOrElse(fail("no error"))
    assert(noWord.endsWith("""for example search(SessionRef("FAKE-S"), "model list")."""), noWord)
  }

  property("Search: the reader changes only the calls and the session that the texts name, not the hits") {
    forAll(Gen.listOfN(8, Gen.listOfN(3, words).map(_.mkString(" "))), Gen.listOfN(2, words)) { (texts, query) =>
      val l    = log(texts*)
      val peer = SearchOf.Peer(SessionRef("FAKE-S"))
      val own  = MemorySearch.search(l, query.mkString(" "), SearchOf.Own)
      val text = MemorySearch.search(l, query.mkString(" "), peer)
        .map(_.replace(peer.zoomCall("0.i"), SearchOf.Own.zoomCall("0.i")))
        .map(_.replace(peer.sessionWords, SearchOf.Own.sessionWords))
      assertEquals(text, own)
    }
  }

  test("Search: a call in a text is a Scala string literal also for an id with a quote and a backslash") {
    val of = SearchOf.Peer(SessionRef("a\"b\\c"))
    assertEquals(of.zoomCall("0.1"), "zoom(SessionRef(\"a\\\"b\\\\c\"), \"0.1\")")
    assertEquals(SearchOf.Own.searchCall("say \"hi\""), "search(\"say \\\"hi\\\"\")")
  }

  test("Search: a message matches with no regard to case also when the default locale is tr-TR") {
    // The review of 2026-12-09 (finding 8): toLowerCase with the default locale makes the I of "INPUT" a dotless ı in
    // tr-TR, so "input" did not match "INPUT". The two cases: the capitals in the message, and in the query.
    val before = java.util.Locale.getDefault
    try
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
      val inText  = MemorySearch.search(log("THE INPUT FILE IS TOO LONG"), "input", SearchOf.Own).fold(fail(_), identity)
      val inQuery =
        MemorySearch.search(log("the input file is too long"), "INPUT", SearchOf.Own).fold(fail(_), identity)
      assertEquals((refs(inText), refs(inQuery)), (Vector("0"), Vector("0")), s"$inText\n$inQuery")
    finally java.util.Locale.setDefault(before)
  }

  test("Search: the excerpt of a text whose lower case is longer than the text is a part of the text") {
    // Found with finding 8: the lower case of İ (U+0130) has two characters, so the index of a match in the lower case
    // can be past the end of the text. The cut of the excerpt then threw StringIndexOutOfBoundsException.
    val text   = ("\u0130" * 150) + " FAKE-WORD"
    val result = Try(MemorySearch.search(log(text), "fake-word", SearchOf.Own))
    assert(result.isSuccess, result.toString)
    val hits = result.toOption.flatMap(_.toOption).getOrElse(fail(s"no hit: $result"))
    assert(hits.contains("[0.0] …") && hits.contains("FAKE-WORD"), hits)
  }

  test("Search: zoom reads the message 0.i of the log in a strategy with no memory") {
    val zooms = ZoomSource()
    zooms.setLog(log("first", "second"))
    assertEquals(zooms.zoom("0.1"), Right("second"))
    assert(zooms.zoom("0.2").left.exists(_.contains("0.0 to 0.1")))
    assert(zooms.search("SECOND").exists(_.contains("[0.1] second")))
    // The cell of the session reads the hits of its own memory, so the text names zoom of the turn (finding 8).
    val own = zooms.search("SECOND").fold(fail(_), identity)
    assert(own.endsWith(SearchOf.Own.zoomCall("0.i") + " reads the whole message 0.i."), own)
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
