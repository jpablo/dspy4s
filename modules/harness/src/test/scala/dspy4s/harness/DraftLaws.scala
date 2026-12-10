package dspy4s.harness

import dspy4s.core.contracts.{History, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.guest.{Access, Mode}
import dspy4s.harness.kernel.Entry
import dspy4s.harness.repl.{Bindings, ScalaRepl}
import dspy4s.lm.contracts.LanguageModel
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

import Models.*

/** The laws of the drafts of the policy: the text that the model writes now, for the live block of a client
  * (CLI_SCREEN.md, 13).
  */
class DraftLaws extends ScalaCheckSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private val leaf  = Signature.derived[PolicyInput[String], PolicyStep]("policy", Harness.policyInstructions)
  private val input =
    PolicyInput("FAKE-TASK", ApiText("FAKE-API", Vector.empty), "", "FAKE-STATUS", "FAKE-OBSERVATION", History.empty)
  private val none = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)

  /** The step that the policy parses from the reply of `model`: the oracle of `Draft.text`. */
  private def stepOf(model: LanguageModel): PolicyStep =
    withModel(model) {
      Predict(leaf, name = Some("policy"))(input)(using PolicyAdapter.around(summon[RuntimeContext]))
        .fold(error => fail(error.message), _.output)
    }

  // ── Replies ──

  private val word = Gen.oneOf("the", "file", "has", "42", "lines.", "Done", "FAKE", "a", "test", "passes:", "x")
  private val line = Gen.choose(1, 6).flatMap(n => Gen.listOfN(n, word)).map(_.mkString(" "))
  private val text = Gen.choose(1, 4).flatMap(n => Gen.listOfN(n, line)).map(_.mkString("\n"))
  private val code = Gen.oneOf("val y = 41", "println(y + 1)", "exec(\"ls\")", "val z = 1\nprintln(z)")

  /** A reply of a model with no native reasoning, in each form that the policy parses (`PolicyAdapter.values`). The
    * forms 5 and 6 have the markers of `code` and of the end at the ends of lines, after other text
    * (`PolicyAdapter.apart`): form 5 is the form of the live session 33594be9 of 2026-12-03, and form 6 has no marker
    * of `text`. The forms 7 and 8 have near-markers (`PolicyAdapter.apart`): form 7 is the form of the live session
    * 0bac937d of 2026-12-03, with the marker of the end at the start of a line, and form 8 has its near-markers at the
    * ends of lines. Form 9 is the form of the live session de4b77a3 of 2026-12-03: the marker of `code` in the middle
    * of the last line of the text, with the fence right after it (`PolicyAdapter.apart`).
    */
  private val reply: Gen[String] =
    for
      t     <- text
      c     <- code
      after <- Gen.oneOf(Gen.const(""), text)
      form  <- Gen.choose(0, 9)
    yield form match
      case 0 => policy(t, Some(c))
      case 1 => policy(t, None)
      case 2 => s"$t\n\n[[ ## code ## ]]\n$c\n\n[[ ## completed ## ]]"
      case 3 => t
      case 4 => s"$t\n\n```scala\n$c\n```\n\n$after".strip
      case 5 => s"[[ ## text ## ]]\n$t[[ ## code ## ]]\n```scala\n$c\n```[[ ## completed ## ]]"
      case 6 => s"$t [[ ## code ## ]]\n$c[[ ## completed ## ]]"
      case 7 => s"[[ ##reasoning## ]]\nFAKE\n[[## text ## ]]\n$t\n[[ ## code##]]\n$c\n\n[[ ## completed ##]]"
      case 8 => s"[[ ## text ##]]\n$t[[ ##code ##]]\n```scala\n$c\n```[[\t##  completed ##]]"
      case _ => s"$t [[ ## code ## ]]```scala\n$c\n```[[ ## completed ##]]"

  /** True when `shown` has a part of a marker, of a fence or of a code of `code`. */
  private def leaks(shown: String): Boolean =
    shown.contains("[") || shown.contains("#") || shown.contains("`") ||
      Vector("val ", "println", "exec(").exists(shown.contains)

  // ── Draft ──

  property("Draft: the text of a whole reply is the text of the step that the policy parses from it") {
    forAllNoShrink(reply) { whole =>
      assertEquals(Draft("", whole).text, stepOf(ScriptLm(whole)).text, whole)
    }
  }

  test("Draft: the text of a whole reply of a model with native reasoning is the text of its step") {
    val whole = thinking("The file has 42 lines.\nDone.", Some("println(1)"))
    assertEquals(Draft("a native fake thought", whole).text, stepOf(ThinkingLm("a native fake thought", whole)).text)
    assertEquals(Draft("a native fake thought", whole).text, "The file has 42 lines.\nDone.")
  }

  property("Draft: no part of a reply shows a part of a marker, of a fence or of the code") {
    val prefixes = reply.flatMap(whole => Gen.choose(0, whole.length).map(whole.take))
    forAllNoShrink(prefixes) { part =>
      val shown = Draft("", part).text
      assert(!leaks(shown), s"$part\n---\n$shown")
    }
  }

  property("Draft: the text of a part of a reply is a part of the text of the whole reply") {
    // The live block grows: a text that shows does not change later, apart from the white space at its end.
    val pairs = reply.flatMap(whole => Gen.choose(0, whole.length).map(i => (whole, whole.take(i))))
    forAllNoShrink(pairs) { (whole, part) =>
      val shown = Draft("", part).text
      assert(Draft("", whole).text.startsWith(shown), s"$part\n---\n$shown")
    }
  }

  // The live session 33594be9 of 2026-12-03: the markers of code and of the end came after the text of a line. The live
  // block showed the marker, the fence and the code as text.
  test("Draft: a marker at the end of a line ends the text, so the text shows no marker, no fence and no code") {
    val glued =
      "[[ ## text ## ]]\nI’ll ask about three other works.[[ ## code ## ]]\n```scala\nval y = 41\n```[[ ## completed ## ]]"
    assertEquals(Draft("", glued).text, "I’ll ask about three other works.")
    assertEquals(Draft("", glued).text, stepOf(ScriptLm(glued)).text)
  }

  test("Draft: the end of a last line with no line end waits while it can still become a marker or a fence") {
    assertEquals(
      Draft("", "[[ ## text ## ]]\nI’ll ask about three other works.[[ ## co").text,
      "I’ll ask about three other works."
    )
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ## code ## ]]").text, "Done.")
    assertEquals(Draft("", "The list has 42 lines [").text, "The list has 42 lines")
    assertEquals(Draft("", "Here is the cell:\n\n```sc").text, "Here is the cell:")
    // A marker with more text after it is a part of the text.
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ## code ## ]] x").text, "Done. [[ ## code ## ]] x")
  }

  test("Draft: a marker with more text after it on its line, or a marker of another name, stays in the text") {
    val whole = policy("The marker [[ ## code ## ]] starts a field, as [[ ## answer ## ]]", None)
    assertEquals(Draft("", whole).text, "The marker [[ ## code ## ]] starts a field, as [[ ## answer ## ]]")
    assertEquals(Draft("", whole).text, stepOf(ScriptLm(whole)).text)
  }

  // The live session 0bac937d of 2026-12-03: the model wrote the marker of the end as `[[ ## completed ##]]`, with no
  // space before `]]`. The parse of a step and the draft read a near-marker as the exact marker of its name.
  test("Draft: a near-marker ends the text as an exact marker does, so the text shows no marker and no code") {
    val live =
      "[[ ## reasoning ## ]]\nThe model ID is FAKE.\n[[ ## text ## ]]\nIt is 42.\n[[ ## code ## ]]\n\n[[ ## completed ##]]"
    assertEquals(Draft("", live).text, "It is 42.")
    assertEquals(Draft("", live).text, stepOf(ScriptLm(live)).text)
    val near = "[[## text ##]]\nIt is 42.\n[[ ## code##]]\n```scala\nval y = 41\n```\n\n[[ ## completed ##]]\nmore text"
    assertEquals(Draft("", near).text, "It is 42.")
    assertEquals(Draft("", near).text, stepOf(ScriptLm(near)).text)
    assertEquals(Draft("", near).thought, "")
    assertEquals(Draft("", "[[ ##reasoning## ]]\nthe first part of a fa").thought, "the first part of a fa")
  }

  // The live session de4b77a3 of 2026-12-03: the model wrote the marker of code in the middle of the line of its text,
  // with the fence right after it. The draft reads that marker as the parse of the step does.
  test("Draft: a code marker with a fence after it in the middle of a line ends the text, and no marker shows") {
    val live = "I compute it. [[ ## code ## ]]```scala\nval y = 41\n```[[ ## completed ##]]"
    assertEquals(Draft("", live).text, "I compute it.")
    assertEquals(Draft("", live).text, stepOf(ScriptLm(live)).text)
    // The end of a last line waits while it can still become a marker with a fence after it.
    assertEquals(Draft("", "I compute it. [[ ## code ## ]]`").text, "I compute it.")
    assertEquals(Draft("", "I compute it. [[ ## code ##]] \t``").text, "I compute it.")
    assertEquals(Draft("", "I compute it. [[ ## code ## ]]```sc").text, "I compute it.")
    // A marker with other text before the fence, or a marker of another name, shows.
    assertEquals(Draft("", "I compute it. [[ ## code ## ]] x``").text, "I compute it. [[ ## code ## ]] x``")
    assertEquals(Draft("", "I compute it. [[ ## answer ## ]]``").text, "I compute it. [[ ## answer ## ]]``")
  }

  test("Draft: the end of a last line with no line end waits while it can still become a near-marker of a field") {
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ## code ##]").text, "Done.")
    assertEquals(Draft("", "[[ ## text ## ]]\nDone.[[## co").text, "Done.")
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ##\tcode  ##  ").text, "Done.")
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ## code ##]]").text, "Done.")
    // The start of a marker of another name shows, and so does a near-marker with more text after it.
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ## ans").text, "Done. [[ ## ans")
    assertEquals(Draft("", "[[ ## text ## ]]\nDone. [[ ## code ##]] x").text, "Done. [[ ## code ##]] x")
  }

  test("Draft: a near-marker with more text after it on its line, or of another name, stays in the text") {
    val written = "The marker [[ ## code ##]] starts a field, as [[ ## answer ##]]\n[[## answer ## ]] is the next line."
    val whole   = policy(written, None)
    assertEquals(Draft("", whole).text, written)
    assertEquals(Draft("", whole).text, stepOf(ScriptLm(whole)).text)
  }

  test("Draft: with native reasoning, a marker of reasoning at the end of a line also ends the text of the step") {
    // The prompt of a model with native reasoning has no field `reasoning`, and the draft has no layout. So the parse
    // reads the names of the whole layout, as the draft does.
    val whole = "[[ ## text ## ]]\nThe file has 42 lines.[[ ## reasoning ## ]]\nFAKE\n\n[[ ## completed ## ]]"
    assertEquals(Draft("a native fake thought", whole).text, "The file has 42 lines.")
    assertEquals(stepOf(ThinkingLm("a native fake thought", whole)).text, "The file has 42 lines.")
  }

  test("Draft: the names of the markers of a draft are the output fields of the policy, and the end") {
    assertEquals(PolicyAdapter.StepNames, leaf.layout.outputFields.map(_.name).toSet + "completed")
  }

  test("Draft: the reasoning is the native reasoning, else the section of reasoning of the reply") {
    assertEquals(
      Draft("a native fake thought", policy("FAKE", None, "a fake thought")).thought,
      "a native fake thought"
    )
    assertEquals(Draft("", policy("FAKE", None, "a fake thought")).thought, "a fake thought")
    assertEquals(Draft("", "[[ ## reasoning ## ]]\nthe first part of a fa").thought, "the first part of a fa")
    assertEquals(Draft("", "FAKE").thought, "")
  }

  test("Draft: the reply ends at the marker of the end, and a fence that does not end hides the rest") {
    assertEquals(Draft("", "[[ ## text ## ]]\nDone.\n\n[[ ## completed ## ]]\nmore text").text, "Done.")
    assertEquals(Draft("", "Here is the cell:\n\n```scala\nval y = 4").text, "Here is the cell:")
    assertEquals(
      Draft("", "A shell example:\n\n```\nls -la\n```\n\nDone.").text,
      "A shell example:\n\n```\nls -la\n```\n\nDone."
    )
  }

  // ── Drafts ──

  test("Draft: no draft before a call to the policy, and none in a call before its first model call") {
    val drafts = Drafts()
    assertEquals(drafts.current, None)
    drafts.begin(): Unit
    assertEquals(drafts.current, None)
  }

  test("Draft: a model call starts an empty draft, and add puts each part at the end of its reasoning or reply") {
    val drafts = Drafts()
    val call   = drafts.begin()
    drafts.restart(call)
    assertEquals(drafts.current, Some(Draft.empty))
    drafts.add(call, "a fake ", "")
    drafts.add(call, "thought", "The file")
    drafts.add(call, "", " has 42 lines.")
    assertEquals(drafts.current, Some(Draft("a fake thought", "The file has 42 lines.")))
  }

  test("Draft: a new model call of the same call drops the draft of the model call before it") {
    val drafts = Drafts()
    val call   = drafts.begin()
    drafts.restart(call)
    drafts.add(call, "FAKE-FIRST", "FAKE-FIRST")
    drafts.restart(call)
    drafts.add(call, "", "FAKE-SECOND")
    assertEquals(drafts.current, Some(Draft("", "FAKE-SECOND")))
  }

  test("Draft: end removes the draft, and a late model call or token of the ended call shows nothing") {
    val drafts = Drafts()
    val call   = drafts.begin()
    drafts.restart(call)
    drafts.add(call, "", "FAKE")
    drafts.end(call)
    assertEquals(drafts.current, None)
    drafts.restart(call)
    drafts.add(call, "", "FAKE-LATE")
    assertEquals(drafts.current, None)
  }

  test("Draft: a call that a later call replaced changes nothing, also before the end of the later call") {
    val drafts = Drafts()
    val first  = drafts.begin()
    drafts.restart(first)
    val second = drafts.begin()
    assertEquals(drafts.current, None)
    drafts.restart(second)
    drafts.add(first, "", "FAKE-LATE")
    drafts.restart(first)
    drafts.add(second, "", "FAKE-SECOND")
    assertEquals(drafts.current, Some(Draft("", "FAKE-SECOND")))
    drafts.end(first)
    assertEquals(drafts.current, Some(Draft("", "FAKE-SECOND")))
  }

  // ── The call to the policy ──

  /** The reply of `callPolicy` of new effects with `model` and `drafts`, after one `StepStarted`. */
  private def policyReply(model: LanguageModel, drafts: Option[Drafts]): Either[String | UnparsedReply, PolicyReply] =
    val journal = Support.journal()
    Support.open(journal)
    journal.commitEntries(Entry.StepStarted(0)): Unit
    val zooms = ZoomSource()
    withModel(model) {
      val effects = HarnessEffects(
        _ => "FAKE-TASK",
        ApiText.of(none),
        Predict(leaf, name = Some("policy")),
        Strategies.only(Window),
        journal,
        () =>
          ScalaRepl(
            none,
            Bindings(JournalTurn(journal, () => 0L, HarnessManual.pieceChars(HarnessLimits().maxObservation), zooms))
          ),
        Recorder(journal),
        SnapshotStore(),
        HarnessLimits(),
        () => Budget(5),
        None,
        OverflowRule.NoRetry,
        PolicyRunner.Direct,
        zooms,
        MemoryProgress.none,
        drafts
      )
      try effects.callPolicy(mustAnswer = false)
      finally effects.close()
    }

  test("Draft: callPolicy with drafts shows the reasoning and the text while the model writes, and none after") {
    val drafts = Drafts()
    val seen   = ConcurrentLinkedQueue[Option[Draft]]()
    val step   = thinking("The file has 42 lines.", Some("println(1)"))
    val model  = StreamLm(_ => Right(step), "a native fake thought", 5, _ => seen.add(drafts.current): Unit)
    val result = policyReply(model, Some(drafts))
    assertEquals(result.map(_.text), Right("The file has 42 lines."))
    assertEquals(drafts.current, None)
    val shown = seen.asScala.toVector.flatten
    assert(shown.exists(_.thought == "a native fake thought"), shown.toString)
    assert(shown.exists(d => d.text.nonEmpty && d.text != "The file has 42 lines."), shown.toString)
    assert(shown.forall(d => "The file has 42 lines.".startsWith(d.text)), shown.toString)
    assertEquals(model.streams.get, 1)
  }

  test("Draft: callPolicy gives the same reply that did not parse with drafts and with none, with one model call") {
    // Two `scala` fences fit no rule of `PolicyAdapter.values`. Until 2026-12-03 the JSON fallback then made a second
    // model call with a new draft. Now the policy has no fallback adapter, so the reply is the result of its step, with
    // one model call (CODE_HARNESS_DESIGN.md, 9).
    val reply                                        = "FAKE-FIRST\n\n```scala\nval y = 1\n```\n\n```scala\nval z = 2\n```"
    def model(gate: Int => Unit = _ => ()): StreamLm = StreamLm(_ => Right(reply), size = 6, gate = gate)
    val plain                                        = model()
    val alone                                        = policyReply(plain, None)
    val drafts                                       = Drafts()
    val seen                                         = ConcurrentLinkedQueue[Option[Draft]]()
    val shown                                        = model(_ => seen.add(drafts.current): Unit)
    assertEquals(policyReply(shown, Some(drafts)), alone)
    alone match
      case Left(UnparsedReply(_, start)) => assertEquals(start, reply)
      case other                         => fail(s"no reply that did not parse: $other")
    assertEquals((plain.calls.get, plain.streams.get), (1, 0))
    assertEquals((shown.calls.get, shown.streams.get), (0, 1))
    assertEquals(drafts.current, None)
    assert(seen.asScala.toVector.flatten.forall(d => reply.startsWith(d.reply)), seen.toString)
  }

  test("Draft: a streamed policy reply that the provider cut at its token limit does not parse") {
    // The output of a stream keeps the finish reason of its last chunk, so the policy sees that the provider cut it.
    val step  = thinking("FAKE-CUT", Some("submit(\"FAKE-CUT\")"))
    val model = StreamLm(_ => Right(step), size = 6, finish = "length")
    policyReply(model, Some(Drafts())) match
      case Left(UnparsedReply(error, _)) => assert(error.contains("token limit"), error)
      case other                         => fail(s"a cut reply parsed: $other")
    assertEquals(model.streams.get, 1)
  }

  test("Draft: callPolicy with drafts and a model that does not stream gives the same step and no draft") {
    val drafts = Drafts()
    val step   = policy("FAKE-DONE", None)
    assertEquals(policyReply(ScriptLm(step), Some(drafts)), policyReply(ScriptLm(step), None))
    assertEquals(drafts.current, None)
  }
