package dspy4s.harness

import dspy4s.core.contracts.{
  ContextWindowExceededError, DspyError, DynamicValues, History, LmErrorDetails, LmInvalidRequestError,
  LmRateLimitError, LmTransportError, RuntimeError
}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.guest.{Access, Mode, StrategyName}
import dspy4s.harness.kernel.*
import dspy4s.harness.repl.{Bindings, HeapGuard, ScalaRepl}
import dspy4s.harness.sandbox.{Backends, HostList}
import dspy4s.lm.contracts.LanguageModel
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import munit.FunSuite

import java.nio.file.{Files, LinkOption, Path}
import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

import Models.*

/** The laws of a harness for one task (CODE_HARNESS_DESIGN.md, 9), with a scripted model, a real REPL and the sandbox
  * of the host. The journal of each call goes to the test through `HarnessEnv.journals`.
  */
/** A task with parts for the laws of the record of a policy call: a folder, a shell and an optional goal, each with its
  * label, and a text form (docs/signatures/PROMPT_FORMS.md, 7.8).
  */
final case class RecordTask(folder: String, shell: String, goal: Option[String])

object RecordTask:
  val render: dspy4s.core.prompt.Render[RecordTask] =
    import dspy4s.core.prompt.Render
    Render.text.contramap[RecordTask](_.folder).label("folder") ++
      Render.text.contramap[RecordTask](_.shell).label("shell") ++
      Render.option(Render.text).contramap[RecordTask](_.goal).label("goal")
  given dspy4s.core.prompt.InputType[RecordTask] = dspy4s.core.prompt.InputType.text(render)

class HarnessLaws extends FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  /** Runs a harness for the task of the tests in a new place, and gives the result and the journal of the call. */
  private def call(
      model         : LanguageModel,
      question      : String         = "What is 6 times 7?",
      steps         : Int            = 3,
      cellTime      : FiniteDuration = 30.seconds,
      maxObservation: Int            = 4_000,
      cellLimit     : Int            = 300,
      secrets       : Secrets        = Secrets.none
  )(check: (Place, Either[dspy4s.core.contracts.DspyError, Answer], Vector[Logged]) => Unit): Unit =
    val place   = Place()
    var journal = Vector.empty[Logged]
    try
      val env = HarnessEnv(
        Some(place.root),
        place.home,
        HostList.empty,
        Backends.detect(),
        secrets,
        journals = (_, log) => journal = log
      )
      val harness = Harness.forTask(
        signature,
        env,
        HarnessLimits(steps = steps, cellTimeout = cellTime, maxObservation = maxObservation, cellLimit = cellLimit)
      )
      val result = withModel(model)(harness(Question(question))).map(_.output)
      check(place, result, journal)
    finally place.close()

  private def ended(journal: Vector[Logged]): Vector[TurnOutcome] =
    journal.collect { case Logged(_, _, Entry.TurnEnded(outcome)) => outcome }

  test("Harness: a policy that submits gives the output through Data, and the journal is one turn") {
    val model = ScriptLm(policy("compute", Some("submit((6 * 7).toString)")))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")))
      assertEquals(ended(journal).size, 1)
      assert(Support.isTurn(journal.map(_.entry).dropWhile(_ != Entry.TurnStarted).drop(1)), journal.mkString("\n"))
    }
  }

  test("Harness: the first message of a call is the whole text of its task, as the task field of the policy shows it") {
    val model = ScriptLm(policy("compute", Some("submit(\"42\")")))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")))
      val input =
        journal.collectFirst { case Logged(_, _, Entry.Input(_, text, _, _)) => text }.getOrElse(fail("no input"))
      val system = model.requests.head.messages.find(_.role == dspy4s.lm.contracts.MessageRole.System)
        .flatMap(_.text).getOrElse("")
      // The fields of the session come after `FixedHeader`, at the end of the system message (PROMPT_PARTS.md, 4.4).
      val fixed = system.split(java.util.regex.Pattern.quote(PolicyAdapter.FixedHeader), 2).lift(1).getOrElse("")
      val task  = fixed.split("\\[\\[ ## task ## \\]\\]\n", 2).lift(1).map(_.split("\n\n\\[\\[ ## apiReference", 2).head)
      assertEquals(task, Some(input))
      assert(input.startsWith(Harness.instructions(signature)) && input.endsWith("Give the result with submit."), input)
    }
  }

  // Findings 5 and 6 of the review of 2026-12-09 (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).

  /** The text of `request` with no note of the calls that are left (8.2, `CallsLeft`). The note of a call again has one
    * call fewer, and the rest of the text is the context that the call sends.
    */
  private def contextOf(request: dspy4s.lm.contracts.LmRequest): String =
    StreamLm.textOf(request).replaceAll("The budget of [^\n]*? for the next steps of this session\\.", "FAKE-CALLS")

  /** The pairs of requests in a row of `model` that send the same context (`contextOf`). */
  private def sameAgain(model: RequestLm): Int =
    val sent = model.requests.asScala.toVector.map(contextOf)
    sent.zip(sent.drop(1)).count(_ == _)

  /** A store with the value `value` for each model, which counts its writes and keeps none. */
  private final class OneValue(stored: Option[TokenEstimate]) extends EstimateStore:
    val writes                                                      = java.util.concurrent.atomic.AtomicInteger(0)
    def get(model      : String): Option[TokenEstimate]             = stored
    def put(model      : String, value : TokenEstimate): Unit       = writes.incrementAndGet(): Unit
    def putPieces(model: String, counts: Map[PieceKey, Long]): Unit = ()

  /** `body` with new effects with `model` and `estimate`, on a chat session of the model `fake-model` with one turn
    * that ended for each text of `ended`, at the first step of a new turn. The strategy is `strategy` of the tail of
    * `estimate`: the window with that tail by default, as in a work session (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and
    * 8). The rule of an overflow is `OverflowRule.Learn`. The budget has 10 calls. With `drafts`, the call streams, as
    * in a work session (CLI_SCREEN.md, 13). The journal and the recorder mask `secrets`, as in a session tree. The body
    * gets the result of one `callPolicy`, the budget and the log of the journal after the call.
    */
  private def withTail[A](
      model   : LanguageModel,
      estimate: SessionEstimate,
      ended   : Vector[String],
      strategy: (() => TailLimit) => ContextStrategy = tail => Window.withTail(tail),
      drafts  : Option[Drafts]                       = None,
      secrets : Secrets                              = Secrets.none
  )(
      body: (Either[String | UnparsedReply, PolicyReply], Budget, Vector[Logged]) => A
  ): A =
    val journal = Support.journal(secrets)
    val config  = Support.config(TurnKind.Chat)
    assert(journal.run(Command.Activate(Support.versions, config), Source.Harness).isRight)
    ended.zipWithIndex.foreach { (text, i) =>
      val reply = s"FAKE-REPLY-$i"
      assert(journal.run(Command.Send(RequestId(s"m$i"), text, Map.empty), Source.User).isRight)
      val turn = journal.commitEntries(
        Entry.StepStarted(0),
        Entry.Acted("", reply, None),
        Entry.TurnEnded(TurnOutcome.Replied(reply))
      )
      assert(turn.isRight, turn)
    }
    assert(journal.run(Command.Send(RequestId("now"), "FAKE-NOW", Map.empty), Source.User).isRight)
    assert(journal.commitEntries(Entry.StepStarted(0)).isRight)
    val limits = HarnessLimits()
    val budget = Budget(10)
    val zooms  = ZoomSource()
    val none   = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
    val leaf   = Signature.derived[PolicyInput[String], PolicyStep]("policy", Harness.policyInstructions)
    val tail   = strategy(() => estimate.tail(config.model.fullName, limits, None, 0))
    withModel(model) {
      val effects = HarnessEffects(
        _ => "FAKE-TASK",
        ApiText.of(none),
        Predict(leaf, name = Some("policy")),
        Strategies.only(tail),
        journal,
        () =>
          ScalaRepl(
            none,
            Bindings(JournalTurn(journal, () => 0L, HarnessManual.pieceChars(HarnessLimits().maxObservation), zooms))
          ),
        Recorder(journal, mask = secrets.maskJson),
        SnapshotStore(),
        limits,
        () => budget,
        None,
        OverflowRule.Learn(estimate),
        PolicyRunner.Direct,
        zooms,
        drafts = drafts
      )
      try
        val result = effects.callPolicy(mustAnswer = false)
        body(result, budget, journal.log)
      finally effects.close()
    }

  /** True when `result` is an error that contains `text`. */
  private def failedWith(result: Either[String | UnparsedReply, PolicyReply], text: String): Boolean =
    result match
      case Left(error: String) => error.contains(text)
      case _                   => false

  /** Two short turns that ended: each smaller tail of an overflow still holds both. */
  private def shortTurns: Vector[String] = Vector("FAKE-SHORT-ONE " * 20, "FAKE-SHORT-TWO " * 20)

  /** An overflow error with the counts of a window of 90,000 tokens. The counts do not agree with the requests of the
    * laws, so the ratio of a refused request is not a real ratio. The laws that use this text do not read the lesson.
    * The laws that read it use counts that agree (`agreeing`).
    */
  private def counted: String =
    "This model's maximum context length is 90000 tokens. However, you requested 95000 tokens."

  /** 40 turns of 4,500 characters: they fill the tail of the start estimate, and the window of `counted` keeps about 23
    * of them. So a call again after `counted` has a smaller request.
    */
  private def longTurns: Vector[String] = (0 until 40).toVector.map(i => s"FAKE-TURN-$i: " + ("x" * 4_500))

  test("Harness: after an overflow, the call again sends a smaller request when the smaller tail drops ended turns") {
    // The rule that the fix of finding 5 keeps: a call again goes out when its request is smaller. The model refuses
    // each request that holds the oldest turn. The error comes before the cell of the step, so no cell runs again.
    val model = RequestLm(
      text => if text.contains("FAKE-TURN-0:") then Left(counted) else Right(policy("FAKE-DONE", None)),
      failure = message => ContextWindowExceededError(message)
    )
    withTail(model, SessionEstimate(EstimateStore.none), longTurns) { (result, budget, _) =>
      assert(result.isRight, result.toString)
      val sent = model.requests.asScala.toVector.map(StreamLm.textOf)
      assertEquals(sent.size, 2)
      assert(sent(1).length < sent(0).length, s"the call again sent ${sent(1).length} of ${sent(0).length} characters")
      assertEquals(budget.spent, 2)
    }
  }

  test(
    "Harness: a second overflow ends the step with no third call, and an error that is no overflow makes no call again"
  ) {
    // CODE_HARNESS_CONTEXT.md, 8.1, rule 8. The call again of `longTurns` has a smaller request, and the window refuses
    // it too, with smaller counts. The estimate learns from the second error as well.
    val second = "This model's maximum context length is 80000 tokens. However, you requested 85000 tokens."
    val twice  = RequestLm(
      text => Left(if text.contains("FAKE-TURN-0:") then counted else second),
      failure = message => ContextWindowExceededError(message)
    )
    val estimate = SessionEstimate(EstimateStore.none)
    withTail(twice, estimate, longTurns) { (result, budget, _) =>
      assertEquals(result, Left(second))
      assertEquals(twice.requests.size, 2)
      assertEquals(budget.spent, 2)
      assertEquals(estimate.of("fake-model").window, Some(80_000L))
    }
    // Another error makes no call again, also when a call again would have a smaller request.
    Vector[String => DspyError](
      message => RuntimeError("request", message),
      message => LmTransportError(message),
      message => LmInvalidRequestError(message, LmErrorDetails(status = Some(400)))
    ).foreach { failure =>
      RuntimeEnvironment.resetForTests()
      val other = RequestLm(_ => Left("connection refused"), failure = failure)
      withTail(other, SessionEstimate(EstimateStore.none), longTurns) { (result, budget, _) =>
        assertEquals(result, Left("connection refused"))
        assertEquals((other.requests.size, budget.spent), (1, 1))
      }
    }
  }

  /** The window with the tail `tail`, whose update reads the build 7 of the memory (7.2, choice 3). */
  private def readingWindow(tail: () => TailLimit): ContextStrategy =
    val inner = Window.withTail(tail)
    new ContextStrategy:
      type D = Unit
      val name: StrategyName                                                                   = StrategyName.Window
      def empty: Unit                                                                          = ()
      def update(journal: Vector[Logged], d: Unit)(using dspy4s.core.contracts.RuntimeContext) = Right(())
      def project(journal: Vector[Logged], d: Unit, budget: Int): Projection                   =
        inner.project(journal, inner.empty, budget)
      override def reads: Vector[(DerivationName, Long)] = Vector(DerivationName.Memory -> 7L)

  test(
    "Harness: the journal has a read of the update for each request that goes out, and none for a call again that does not"
  ) {
    // The effects commit the reads of an update when they send its request (P2 of the core tenets). A call again whose
    // request is not smaller does not go out, so its update leaves no read.
    def reads(log: Vector[Logged]): Int = log.count { case Logged(_, _, _: Entry.DerivedRead) => true; case _ => false }
    val refused                         = RequestLm(_ => Left(counted), failure = message => ContextWindowExceededError(message))
    withTail(refused, SessionEstimate(EstimateStore.none), shortTurns, readingWindow) { (result, _, log) =>
      assert(failedWith(result, HarnessEffects.NotSmaller), result.toString)
      assertEquals((refused.requests.size, reads(log)), (1, 1))
    }
    RuntimeEnvironment.resetForTests()
    val smaller = RequestLm(
      text => if text.contains("FAKE-TURN-0:") then Left(counted) else Right(policy("FAKE-DONE", None)),
      failure = message => ContextWindowExceededError(message)
    )
    withTail(smaller, SessionEstimate(EstimateStore.none), longTurns, readingWindow) { (result, _, log) =>
      assert(result.isRight, result.toString)
      assertEquals((smaller.requests.size, reads(log)), (2, 2))
    }
  }

  // Finding 5. The new limit of the tail scales the old limit, not the tail that the request sent. So the ended turns
  // can fit the smaller tail too, and a call again sends the same context and spends one more call for the same error.
  // At the floor of the estimate, an overflow with no counts changes nothing at all.
  Vector(
    ("with counts", counted, false),
    ("with no counts", "OpenAI HTTP 400: the request is too long for the context window", false),
    ("at the floor of the estimate", "the context window of the model is full", true)
  ).foreach { (name, text, atFloor) =>
    test(s"Harness: an overflow whose smaller tail holds each ended turn gives the error with one call: $name") {
      val stored = Option.when(atFloor)(
        TokenEstimate.stored(TokenRatio.Measured(TokenEstimate.Min), None, TokenEstimate.MinPart)
          .fold(error => fail(error), identity)
      )
      val refused = RequestLm(_ => Left(text), failure = message => ContextWindowExceededError(message))
      withTail(refused, SessionEstimate(OneValue(stored)), shortTurns) { (result, budget, _) =>
        assertEquals(
          sameAgain(refused),
          0,
          s"the effects sent the refused context again, in ${refused.requests.size} requests"
        )
        assertEquals(refused.requests.size, 1)
        assertEquals(budget.spent, 1)
        assertEquals(result, Left(s"$text (The harness made no call again: ${HarnessEffects.NotSmaller}.)"))
      }
    }
  }

  test("Harness: an overflow of a program call gives the error at once, with one request, as its window has no tail") {
    // Finding 5. A program call has the plain window, so no strategy reads the estimate, and a call again sends the
    // same context and spends one more call of the budget.
    val overflow = "This model's maximum context length is 1000 tokens. However, you requested 9000 tokens."
    val model    = RequestLm(_ => Left(overflow), failure = message => ContextWindowExceededError(message))
    call(model) { (_, result, journal) =>
      assert(result.isLeft, result.toString)
      assertEquals(
        model.requests.size,
        1,
        s"the step sent ${model.requests.size} requests, with ${sameAgain(model)} the same as the request before"
      )
      val failed = ended(journal).collect { case TurnOutcome.Failed(error) => error }
      assertEquals(failed, Vector(s"$overflow (The harness made no call again: ${HarnessEffects.NoTail}.)"))
    }
  }

  test("Harness: a rate limit error with the words too many tokens is no overflow: the estimate stays, no call again") {
    // Finding 6. OpenAI gives "Too many tokens" with the status 429 for a limit of tokens for each minute. The error is
    // an LmRateLimitError, and the request was not too long for the window of the model.
    val text  = "OpenAI HTTP 429: Too many tokens, please wait before trying again."
    val model = RequestLm(
      _ => Left(text),
      failure = message => LmRateLimitError(message, LmErrorDetails(status = Some(429)))
    )
    val store    = OneValue(None)
    val estimate = SessionEstimate(store)
    withTail(model, estimate, shortTurns) { (result, budget, _) =>
      assertEquals(estimate.of("fake-model"), TokenEstimate.start, "the rate limit changed the estimate")
      assertEquals(store.writes.get, 0)
      assertEquals(model.requests.size, 1, "the rate limit made a call again at once")
      assertEquals(budget.spent, 1)
      assert(failedWith(result, "Too many tokens"), result.toString)
    }
  }

  test(
    "Harness: an invalid request error with the Gemini overflow text is an overflow, and its counts give the window"
  ) {
    // Finding 6. The text of Gemini has none of the words of the other providers, and its counts are in parentheses.
    val text =
      "OpenAI HTTP 400: The input token count (1200000) exceeds the maximum number of tokens allowed (1048576)."
    val model = RequestLm(
      _ => Left(text),
      failure = message => LmInvalidRequestError(message, LmErrorDetails(status = Some(400)))
    )
    val estimate = SessionEstimate(EstimateStore.none)
    withTail(model, estimate, shortTurns) { (result, _, _) =>
      assert(failedWith(result, "input token count"), result.toString)
      assertEquals(estimate.of("fake-model").window, Some(1_048_576L))
    }
  }

  test("Harness: an overflow text of a provider is an overflow also when the default locale is tr-TR") {
    // Finding 6. In the Turkish locale, the lower case of "I" is a dotless i, so "Input" does not match "input".
    val text  = "OpenAI HTTP 400: Input is too long for requested model."
    val model = RequestLm(
      _ => Left(text),
      failure = message => LmInvalidRequestError(message, LmErrorDetails(status = Some(400)))
    )
    val estimate = SessionEstimate(EstimateStore.none)
    val before   = java.util.Locale.getDefault
    try
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
      withTail(model, estimate, shortTurns) { (result, _, _) =>
        assert(failedWith(result, "Input is too long"), result.toString)
        assert(
          estimate.of("fake-model").storedDiffers(TokenEstimate.start),
          s"the overflow did not change the estimate: ${estimate.of("fake-model")}"
        )
      }
    finally java.util.Locale.setDefault(before)
  }

  // The live check of 2026-12-09, gap A (CODE_HARNESS_CONTEXT.md, 8.1, rule 1).

  test("Harness: after one turn, the estimate has the characters of the messages of a request for each prompt token") {
    // The provider counts each message of a request, but the estimate counted only the instructions and the input
    // texts of the policy signature (the function `requestChars` before the fix). In the live replay, the first
    // request had 40,759 characters of body and 10,448 prompt tokens, and the estimate counted 23,598 characters: its
    // ratio was 2.26, and not about 3.9. The fake model counts one prompt token for each 3 characters of the messages
    // of its request, with and with no stream (CLI_SCREEN.md, 13). So the ratio after one turn must be 3. The start
    // value is 4 since 2026-12-10, so a measure that records nothing does not give 3.
    Vector(false, true).foreach { streams =>
      RuntimeEnvironment.resetForTests()
      val model    = CountingLm(policy("FAKE-DONE", None), charsPerToken = 3L)
      val estimate = SessionEstimate(EstimateStore.none)
      withTail(model, estimate, shortTurns, drafts = Option.when(streams)(Drafts())) { (result, _, _) =>
        assert(result.isRight, result.toString)
        assertEquals((model.calls.get, model.streams.get), if streams then (0, 1) else (1, 0))
        // The commit that ends a turn pins the estimate (`WorkRuntime`).
        val recorded = estimate.of("fake-model")
        estimate.pin()
        val ratio = estimate.of("fake-model").ratioChars
        assert(
          math.abs(ratio - 3.0) < 0.05,
          s"the ratio after one turn is $ratio, and not about 3 (stream: $streams, before the pin: $recorded)"
        )
      }
    }
  }

  test(
    "Harness: each policy call with a usage writes a Counted, and the counts of the first call make the next estimate"
  ) {
    // CODE_HARNESS_CONTEXT.md, 8.5, invariant I5. The fake model counts one prompt token for each 3 characters of the
    // messages of its request. The first call has no counts, so its estimate is its characters at the start value 4:
    // so the pieces are a part of the text of the request (D1). The pin applies the counts of its pieces, and the
    // second call sends the same pieces again. So its estimate comes mostly from the counts, and it is near the count.
    RuntimeEnvironment.resetForTests()
    val model                                           = CountingLm(policy("FAKE-DONE", None), charsPerToken = 3L)
    val estimate                                        = SessionEstimate(EstimateStore.none)
    def counts(log: Vector[Logged]): Vector[CountFacts] = log.collect { case Logged(_, _, Entry.Counted(c)) => c }
    val first                                           = withTail(model, estimate, shortTurns) { (result, _, log) =>
      assert(result.isRight, result.toString)
      counts(log)
    }
    val chars = model.sent.asScala.toVector
    assertEquals(chars.size, 1)
    assertEquals(first, Vector(CountFacts("fake-model", chars.head / 3, math.ceil(chars.head / 4.0).toLong, 0L)))
    estimate.pin()
    // D1: the pieces are the system message and the long texts of the fields of the input, such as the turns of 300
    // characters of the history. So the counts are more than the count of the system message.
    val learned = estimate.of("fake-model")
    assert(learned.pieces.size > 1, s"${learned.pieces.size} pieces")
    val second = withTail(model, estimate, shortTurns)((_, _, log) => counts(log))
    assertEquals(second.size, 1)
    val facts = second.head
    assertEquals(facts.tokens, model.sent.asScala.toVector(1) / 3)
    assert(facts.known > facts.estimate / 2, facts.toString)
    assert(math.abs(facts.estimate - facts.tokens) <= facts.tokens / 100, facts.toString)
  }

  // The live check of 2026-12-09, gap B (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). DeepSeek refused a policy request with
  // an overflow, the estimate learned the window, and the call again passed. The journal had no entry for the refusal
  // or for the call again, so only the exchange file showed them, and a person can turn that file off.

  /** The facts of each `Overflowed` of `log`, in order. */
  private def overflows(log: Vector[Logged]): Vector[OverflowFacts] =
    log.collect { case Logged(_, _, Entry.Overflowed(facts)) => facts }

  // The decision of 2026-12-10 (finding F4 of phase A): the laws below read the lesson, and the lesson has the ratio of
  // the refused request. So their counts agree with their requests. The fake provider counts one token for each 4
  // characters of a request (`agreeing`). The live requests of 2026-12-09 had about 3.9.

  /** The refusal of a provider with the window `window` for the request with the text `text`: one token for each 4
    * characters. The text has a new line between two messages, so the ratio of the lesson is about 4.
    */
  private def agreeing(window: Long)(text: String): String = CountingLm.refusal(window, text.length / 4L)

  /** The request `i` of `model`, from 0. */
  private def requestOf(model: RequestLm, i: Int): dspy4s.lm.contracts.LmRequest =
    model.requests.asScala.toVector.lift(i).getOrElse(fail(s"the model got no request $i"))

  /** The refusal `agreeing(window)` of the request `i` of `model`. */
  private def refusalOf(model: RequestLm, i: Int, window: Long): String =
    agreeing(window)(StreamLm.textOf(requestOf(model, i)))

  /** The lesson of the refusal `agreeing(window)` of the request `i` of `model`, after which the tail uses the window
    * `uses`: the counts of the error, the characters of the request and its ratio, in the bounds of the estimate.
    */
  private def lessonOf(model: RequestLm, i: Int, window: Long, uses: Long): OverflowLesson =
    val counts = OverflowCounts(window, StreamLm.textOf(requestOf(model, i)).length / 4L)
    val chars  = CountingLm.chars(requestOf(model, i))
    val ratio  = (chars.toDouble / counts.requested).max(TokenEstimate.Min).min(TokenEstimate.Max)
    OverflowLesson.WindowAndRatio(counts, chars, uses, ratio)

  /** The facts of the refusal `agreeing(window)` of the request `i` of `model`, with the result `result`. */
  private def factsOf(model: RequestLm, i: Int, window: Long, uses: Long, result: OverflowResult): OverflowFacts =
    OverflowFacts("fake-model", lessonOf(model, i, window, uses), result, refusalOf(model, i, window))

  /** The window of the refusal of `longTurns`. At 4 characters for each token, its tail has no room for one of them,
    * and the request of `longTurns` has more tokens.
    */
  private def longWindow: Long = 40_000L

  /** A value with a measured ratio of 4 and a window of `window` tokens. The tail of a window of fewer tokens than
    * `HarnessLimits.ReplyTokens` has no room, so an overflow with a smaller window does not change the request.
    */
  private def atFloor(window: Long): TokenEstimate =
    TokenEstimate.stored(TokenRatio.Measured(4.0), Some(window), 1.0).fold(e => fail(e), identity)

  test("Harness: an overflow with a smaller call again writes an Overflowed with the learned window and CalledAgain") {
    val model = RequestLm(
      text =>
        if text.contains("FAKE-TURN-0:") then Left(agreeing(longWindow)(text)) else Right(policy("FAKE-DONE", None)),
      failure = message => ContextWindowExceededError(message)
    )
    withTail(model, SessionEstimate(EstimateStore.none), longTurns, readingWindow) { (result, _, log) =>
      assert(result.isRight, result.toString)
      assertEquals(overflows(log), Vector(factsOf(model, 0, longWindow, longWindow, OverflowResult.CalledAgain)))
      // The entry comes in the step, after the read of the refused request and before the read of the call again.
      val kinds = log.map(_.entry).dropWhile(_ != Entry.StepStarted(0)).collect {
        case Entry.DerivedRead(_, _, _) => "read"
        case Entry.Overflowed(_)        => "overflow"
      }
      assertEquals(kinds, Vector("read", "overflow", "read"))
    }
  }

  test(
    "Harness: an overflow with no smaller request writes an Overflowed with what the estimate learned and NotSmaller"
  ) {
    // The error of the failed turn already tells the refusal. The entry also tells what the estimate learned, which
    // the next turns use. With counts that agree with the request, the tail of the window of the error has no room for
    // the ended turns. So the request is the same only when the tail had no room before the error too (`atFloor`).
    val counts =
      RequestLm(text => Left(agreeing(1_000L)(text)), failure = message => ContextWindowExceededError(message))
    withTail(counts, SessionEstimate(OneValue(Some(atFloor(1_000L)))), shortTurns) { (result, _, log) =>
      assert(failedWith(result, HarnessEffects.NotSmaller), result.toString)
      assertEquals(overflows(log), Vector(factsOf(counts, 0, 1_000L, 1_000L, OverflowResult.NotSmaller)))
    }
    RuntimeEnvironment.resetForTests()
    val text    = "OpenAI HTTP 400: the request is too long for the context window"
    val refused = RequestLm(_ => Left(text), failure = message => ContextWindowExceededError(message))
    withTail(refused, SessionEstimate(EstimateStore.none), shortTurns) { (result, _, log) =>
      assert(failedWith(result, HarnessEffects.NotSmaller), result.toString)
      assertEquals(
        overflows(log),
        Vector(OverflowFacts("fake-model", OverflowLesson.Part(0.5), OverflowResult.NotSmaller, text))
      )
    }
  }

  test("Harness: an overflow of the call again writes a second Overflowed with the new window and RefusedAgain") {
    // The call again has fewer turns, and a window of 2,000 tokens refuses it too.
    val twice = RequestLm(
      text => Left(agreeing(if text.contains("FAKE-TURN-0:") then longWindow else 2_000L)(text)),
      failure = message => ContextWindowExceededError(message)
    )
    withTail(twice, SessionEstimate(EstimateStore.none), longTurns) { (result, _, log) =>
      assertEquals(result, Left(refusalOf(twice, 1, 2_000L)))
      assertEquals(
        overflows(log),
        Vector(
          factsOf(twice, 0, longWindow, longWindow, OverflowResult.CalledAgain),
          factsOf(twice, 1, 2_000L, 2_000L, OverflowResult.RefusedAgain)
        )
      )
    }
  }

  test("Harness: the learned window of an Overflowed is the window of the estimate, the smaller of the two") {
    // The estimate already knows a window of 1,000 tokens, and the error gives 2,000. The tail keeps the smaller
    // window, so the entry gives 1,000: what the tail uses now. The tail does not change, so no call again goes out.
    val refused =
      RequestLm(text => Left(agreeing(2_000L)(text)), failure = message => ContextWindowExceededError(message))
    withTail(refused, SessionEstimate(OneValue(Some(atFloor(1_000L)))), shortTurns) { (result, _, log) =>
      assert(failedWith(result, HarnessEffects.NotSmaller), result.toString)
      assertEquals(overflows(log), Vector(factsOf(refused, 0, 2_000L, 1_000L, OverflowResult.NotSmaller)))
    }
  }

  test(
    "Harness: an overflow whose new request fails writes an Overflowed with NoRequest, and the step gives that error"
  ) {
    // The update of the derived data for the call again fails. The overflow and what the estimate learned stay in the
    // journal, and the error of the update ends the step.
    val updates                                         = java.util.concurrent.atomic.AtomicInteger(0)
    def failing(tail: () => TailLimit): ContextStrategy =
      val inner = Window.withTail(tail)
      new ContextStrategy:
        type D = Unit
        val name: StrategyName                                                                   = StrategyName.Window
        def empty: Unit                                                                          = ()
        def update(journal: Vector[Logged], d: Unit)(using dspy4s.core.contracts.RuntimeContext) =
          if updates.incrementAndGet() == 1 then Right(()) else Left(RuntimeError("update", "FAKE-UPDATE-ERROR"))
        def project(journal: Vector[Logged], d: Unit, budget: Int): Projection =
          inner.project(journal, inner.empty, budget)
    val refused =
      RequestLm(text => Left(agreeing(longWindow)(text)), failure = message => ContextWindowExceededError(message))
    withTail(refused, SessionEstimate(EstimateStore.none), longTurns, failing) { (result, budget, log) =>
      assert(failedWith(result, "FAKE-UPDATE-ERROR"), result.toString)
      assertEquals((refused.requests.size, budget.spent), (1, 1))
      assertEquals(overflows(log), Vector(factsOf(refused, 0, longWindow, longWindow, OverflowResult.NoRequest)))
    }
  }

  test("Harness: an Overflowed keeps at most 200 characters of the start of the text of the error") {
    // The text of an error with no counts is the only proof of the reason that the harness called it an overflow, and
    // the entry stays small: the cut of the start of a reply that did not parse (`ReplyStart`).
    val text    = "OpenAI HTTP 400: the request is too long for the context window. " + ("FAKE-DETAIL " * 40)
    val refused = RequestLm(_ => Left(text), failure = message => ContextWindowExceededError(message))
    withTail(refused, SessionEstimate(EstimateStore.none), shortTurns) { (_, _, log) =>
      assertEquals(overflows(log).map(_.error), Vector(s"${text.take(200)} [cut]"))
    }
  }

  test("Harness: the error text of an Overflowed keeps no part of a secret that crosses the cut") {
    // The mask comes before the cut, as for the start of a reply that did not parse. The mask of the journal finds
    // only a whole secret, so the cut must not leave a part of one.
    val secret  = "fake-secret-across-the-cut-8765"
    val text    = "OpenAI HTTP 400: the request is too long. " + ("b" * 150) + secret + " and more."
    val refused = RequestLm(_ => Left(text), failure = message => ContextWindowExceededError(message))
    val secrets = Secrets(Map("FAKE_KEY" -> secret))
    withTail(refused, SessionEstimate(EstimateStore.none), shortTurns, secrets = secrets) { (_, _, log) =>
      val errors = overflows(log).map(_.error)
      assertEquals(errors.size, 1, log.mkString("\n"))
      assert(errors.head.startsWith(text.take(190)), errors.head)
      assert(errors.head.endsWith(" [cut]"), errors.head)
      assert(!errors.head.contains(secret.take(4)), errors.head)
    }
  }

  // The decision of 2026-12-10, "Start at 4, learn ratio" (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). The counts of an
  // overflow error give the tokens of the refused request, and the measure of the call can know its characters. So
  // the refused request gives its real ratio. Before, the estimate learned only the window of the counts. A known
  // window can come with a ratio that is too high, for example when a turn reads JSON or CJK text after English text.
  // Then the window did not change, the call again was not smaller, and the step ended with NotSmaller.

  /** The window of the model of `ratioCase`, in tokens. */
  private def ratioWindow: Long = 100_000L

  /** 60 turns of 4,500 characters. At the ratio 4, they fill the tail of a window of `ratioWindow` tokens, and the
    * request has more than 2 times `ratioWindow` characters. At the ratio 2, the tail keeps about 15 of them.
    */
  private def manyTurns: Vector[String] = (0 until 60).toVector.map(i => s"FAKE-TURN-$i: " + ("x" * 4_500))

  /** `body` after one policy call of a model that counts 2 characters as one token and refuses a request of more than
    * `ratioWindow` tokens. The estimate of the model has the ratio 4 (`TokenEstimate.Max`) and the window
    * `ratioWindow`, as after an earlier overflow. So the counts of the error give no smaller window, and only the ratio
    * of the refused request can make the call again smaller.
    */
  private def ratioCase[A](
      body: (CountingLm, SessionEstimate, Either[String | UnparsedReply, PolicyReply], Budget, Vector[Logged]) => A
  ): A =
    val known =
      TokenEstimate.stored(TokenRatio.Measured(TokenEstimate.Max), Some(ratioWindow), 1.0).fold(e => fail(e), identity)
    val estimate = SessionEstimate(OneValue(Some(known)))
    val model    = CountingLm(policy("FAKE-DONE", None), charsPerToken = 2L, window = Some(ratioWindow))
    withTail(model, estimate, manyTurns)((result, budget, log) => body(model, estimate, result, budget, log))

  test("Harness: an overflow with counts teaches the ratio of the refused request, so the call again is smaller") {
    ratioCase { (model, estimate, result, budget, log) =>
      assert(result.isRight, s"the step ended with $result")
      val sent = model.sent.asScala.toVector
      assertEquals(sent.size, 2, s"the requests had $sent characters")
      assert(sent(1) < sent(0), s"the call again sent ${sent(1)} of ${sent(0)} characters")
      assertEquals(budget.spent, 2)
      assertEquals(overflows(log).map(_.result), Vector(OverflowResult.CalledAgain))
      // The commit that ends a turn pins the estimate (`WorkRuntime`). The record of the call again is about 2 too.
      val after = estimate.of("fake-model")
      assert(math.abs(after.ratioChars - 2.0) < 0.05, s"the ratio after the overflow and the call again: $after")
      estimate.pin()
      val pinned = estimate.of("fake-model")
      assert(math.abs(pinned.ratioChars - 2.0) < 0.05, s"the ratio after the pin: $pinned")
    }
  }

  test("Harness: the Overflowed of an overflow with counts holds the ratio lesson of the refused request") {
    ratioCase { (model, _, _, _, log) =>
      val refused   = model.sent.asScala.headOption.getOrElse(fail("the model got no request"))
      val requested = refused / 2
      overflows(log) match
        case Vector(facts) =>
          facts.learned match
            case OverflowLesson.WindowAndRatio(counts, chars, window, ratio) =>
              assertEquals((counts, chars, window), (OverflowCounts(ratioWindow, requested), refused, ratioWindow))
              assert(math.abs(ratio - refused.toDouble / requested) < 1e-9, s"the ratio $ratio")
            case other => fail(s"the lesson has no ratio: $other")
          assertEquals(facts.result, OverflowResult.CalledAgain)
        case other => fail(s"the entries of the overflow: $other")
    }
  }

  test("Harness: the output is in RawPrediction.values, where a metric reads it") {
    val model = ScriptLm(policy("compute", Some("submit(\"42\")")))
    val place = Place()
    try
      val env    = HarnessEnv(Some(place.root), place.home, HostList.empty, Backends.detect(), Secrets.none)
      val result = withModel(model)(Harness.forTask(signature, env)(Question("q")))
      assertEquals(
        result.map(p => DynamicValues.recordGet(p.raw.values, "answer")),
        Right(Some(DynamicValues.string("42")))
      )
    finally place.close()
  }

  test("Harness: the transcript of the finisher gives the outcome of each cell in words, with no Scala value") {
    val error = "-- [E172] Type Error: FAKE"
    val log   = Support.logOf(
      1000L,
      Entry.Acted("", "FAKE-LOOK", Some("println(1)")),
      Entry.Observed(error, CellOutcome.CompileError(Vector(error)), Map.empty)
    )
    val text = Harness.transcript(log, 10_000)
    assert(text.contains(CellOutcome.CompileError(Vector.empty).words), text)
    assert(text.contains(error), text)
    assert(!text.contains("CompileError"), text)
  }

  test("Harness: the transcript of the finisher shows a step whose reply did not parse, with its error and start") {
    val log = Support.logOf(
      1000L,
      Entry.Acted("", "FAKE-LOOK", Some("println(1)")),
      Entry.Observed("1", CellOutcome.Ok, Map.empty),
      Entry.Unparsed("FAKE-PARSE-ERROR", "FAKE-START"),
      Entry.Acted("", "FAKE-AFTER", None)
    )
    val text = Harness.transcript(log, 10_000)
    assert(text.contains(UnparsedNote.placeholder("FAKE-PARSE-ERROR")), text)
    assert(text.contains("The parse error: FAKE-PARSE-ERROR"), text)
    assert(text.contains("The start of the reply: FAKE-START"), text)
    // The failed step comes in its place, between the output before it and the step after it.
    assert(text.indexOf("Output (") < text.indexOf("FAKE-PARSE-ERROR"), text)
    assert(text.indexOf("FAKE-PARSE-ERROR") < text.indexOf("FAKE-AFTER"), text)
  }

  test("Harness: a reply with no code runs the finisher") {
    val model = ScriptLm(policy("It is 42.", None), answer("42"))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")))
      assertEquals(ended(journal), Vector(TurnOutcome.Replied("It is 42.")))
      assertEquals(model.requests.size, 2)
    }
  }

  // A model at a step with no code wrote an empty fence or a lone fence line (the experiment of 2026-11-30,
  // docs/signatures/PROMPT_FORMS.md, 7.9). Such a code field is no code: no empty cell runs, and no fallback call.
  Vector("```", "```scala\n```", "``````").foreach { empty =>
    test(s"Harness: a code field with only fence lines is no code, so the reply runs the finisher: $empty") {
      val model = ScriptLm(policy("It is 42.", Some(empty)), answer("42"))
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(ended(journal), Vector(TurnOutcome.Replied("It is 42.")))
        assertEquals(actedCode(journal), Vector(None))
        assertEquals(model.requests.size, 2)
      }
    }
  }

  test("Harness: a code field with the text null or None is no code, so the reply runs the finisher") {
    Vector("null", "None").foreach { empty =>
      RuntimeEnvironment.resetForTests()
      val model = ScriptLm(policy("It is 42.", Some(empty)), answer("42"))
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), empty)
        assertEquals(ended(journal), Vector(TurnOutcome.Replied("It is 42.")), empty)
      }
    }
  }

  test("Harness: after the heap guard closes the REPL, the turn stops and calls the policy no more") {
    val before = HeapGuard.pressure
    val spin   = "locally { var n = 0L; while true do n += 1 }"
    val model  = ScriptLm(policy("spin", Some(spin)), policy("again", Some("submit(\"x\")")), answer("x"))
    try
      // The pressure starts after the first policy call, so the guard stops the cell and not the preamble.
      HeapGuard.pressure = () => model.requests.nonEmpty
      call(model) { (_, result, journal) =>
        assert(result.isLeft, result.toString)
        assert(result.left.exists(_.message.contains("heap guard")), result.toString)
        assertEquals(model.requests.size, 1)
        assertEquals(ended(journal), Vector(TurnOutcome.Aborted), journal.mkString("\n"))
      }
    finally HeapGuard.pressure = before
  }

  test("Harness: when the REPL cannot start, the call gives a DspyError, and the journal ends the turn as Crashed") {
    val before = HeapGuard.pressure
    try
      // Under pressure from the start, the guard stops the preamble, so the REPL does not start.
      HeapGuard.pressure = () => true
      call(ScriptLm(policy("done", Some("submit(\"x\")")))) { (_, result, journal) =>
        assert(result.isLeft, result.toString)
        assertEquals(ended(journal), Vector(TurnOutcome.Crashed), journal.mkString("\n"))
        assert(Support.isTurn(journal.map(_.entry).dropWhile(_ != Entry.TurnStarted).drop(1)), journal.mkString("\n"))
      }
    finally HeapGuard.pressure = before
  }

  private def count(folder: Path): Long =
    val paths = Files.list(folder)
    try paths.count()
    finally paths.close()

  test("Harness: a workspace that cannot be copied gives a DspyError, and no part of the copy stays") {
    val place  = Place()
    val closed = place.root.resolve("closed.txt")
    try
      Files.writeString(closed, "FAKE-CLOSED"): Unit
      Files.setPosixFilePermissions(closed, java.util.Set.of()): Unit
      assume(!Files.isReadable(closed), "the test runs as a user that reads each file")
      intercept[java.io.IOException](Harness.forkWorkspace(Some(place.root), place.temp)): Unit
      assertEquals(count(place.temp), 0L)
      val env    = HarnessEnv(Some(place.root), place.home, HostList.empty, Backends.detect(), Secrets.none)
      val result = withModel(ScriptLm())(Harness.forTask(signature, env)(Question("q")))
      assert(result.isLeft, result.toString)
    finally place.close()
  }

  test("Harness: the copy of the workspace leaves out a named pipe, so the copy does not wait for a writer") {
    val place = Place()
    try
      val pipe = place.root.resolve("pipe")
      assume(Try(ProcessBuilder("mkfifo", pipe.toString).start().waitFor()).toOption.contains(0), "no mkfifo here")
      val copy = Future(Harness.forkWorkspace(Some(place.root), place.temp))(using ExecutionContext.global)
      val fork = Await.result(copy, 10.seconds)
      assertEquals(Files.readString(fork.resolve("a.txt")), "FAKE-A")
      assert(!Files.exists(fork.resolve("pipe"), LinkOption.NOFOLLOW_LINKS))
    finally place.close()
  }

  test("Harness: the task of the policy shows the preamble, so the model sees the type of submit") {
    val model = ScriptLm(policy("compute", Some("submit(\"42\")")))
    call(model) { (_, result, _) =>
      assertEquals(result, Right(Answer("42")))
      val prompt = model.requests.headOption.toVector.flatMap(_.messages).flatMap(_.text).mkString("\n")
      assert(prompt.contains("def submit(answer: String)"), prompt.take(3_000))
      assert(prompt.contains("val question: String"), prompt.take(3_000))
    }
  }

  private def reasoning(journal: Vector[Logged]): Vector[String] =
    journal.collect { case Logged(_, _, Entry.Acted(thought, _, _)) => thought }

  test("Harness: a model with native reasoning gets no reasoning field, and its reasoning goes into the Acted") {
    val model = ThinkingLm("a native fake thought", thinking("compute", Some("submit(\"42\")")))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")))
      assertEquals(reasoning(journal), Vector("a native fake thought"))
      val prompt = model.requests.headOption.toVector.flatMap(_.messages).flatMap(_.text).mkString("\n")
      assert(!prompt.contains("[[ ## reasoning ## ]]"), prompt.take(3_000))
    }
  }

  test("Harness: a model with no native reasoning writes the reasoning field, and it goes into the Acted") {
    val model = ScriptLm(policy("compute", Some("submit(\"42\")"), reasoning = "a written fake thought"))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")))
      assertEquals(reasoning(journal), Vector("a written fake thought"))
    }
  }

  /** The text of the user messages of the request `k` of `model`, where the observation of a step is. */
  private def prompt(model: ScriptLm, k: Int): String =
    model.requests.lift(k).toVector.flatMap(_.messages).flatMap(_.text).mkString("\n")

  test("Harness: the policy sees the hint of a compile error") {
    val model = ScriptLm(policy("keep", Some("val xs = Array(1, 2, 3)")), policy("done", Some("submit(\"x\")")))
    call(model) { (_, result, _) =>
      assertEquals(result, Right(Answer("x")))
      assert(prompt(model, 1).contains("Hint:"), prompt(model, 1).take(3_000))
    }
  }

  test("Harness: the policy sees that a cell stopped at its time limit") {
    val spin  = "locally { var n = 0L; while true do n += 1 }"
    val model = ScriptLm(policy("spin", Some(spin)), policy("done", Some("submit(\"x\")")))
    call(model, cellTime = 1.second) { (_, result, _) =>
      assertEquals(result, Right(Answer("x")))
      assert(prompt(model, 1).contains("stopped after"), prompt(model, 1).take(3_000))
    }
  }

  test(
    "Harness: after a cell that confuses the compiler, a new REPL runs the next cells, and the policy learns the lost names"
  ) {
    val model = ScriptLm(
      policy("keep", Some("store(\"k\", 5)\nval kept = 41")),
      policy("array", Some("val xs = Array(1, 2, 3)")),
      policy("sum", Some("submit((load[Int](\"k\").getOrElse(0) + Array(4, 5).map(_ + 1).sum).toString)"))
    )
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("16")), journal.mkString("\n"))
      val after = prompt(model, 2)
      assert(after.contains("started a new REPL"), after.take(3_000))
      assert(after.contains("gone: kept"), after.take(3_000))
    }
  }

  test(
    "Harness: a cell that breaks later Array chains with no error of its own leads to a new REPL at the next chain"
  ) {
    val model = ScriptLm(
      policy("define", Some("case class I(x: Int)\ndef f(i: I): Int = i.x")),
      policy("chain", Some("println(Array(4, 5).map(_ + 1).sum)")),
      policy("again", Some("submit(Array(4, 5).map(_ + 1).sum.toString)"))
    )
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("11")), journal.mkString("\n"))
      assert(prompt(model, 2).contains("started a new REPL"), prompt(model, 2).take(3_000))
    }
  }

  test("Harness: the hint of a compile error stays in the observation, also after the cut") {
    val model = ScriptLm(policy("keep", Some("val xs = Array(1, 2, 3)")), policy("done", Some("submit(\"x\")")))
    call(model, maxObservation = 200) { (_, result, _) =>
      assertEquals(result, Right(Answer("x")))
      assert(prompt(model, 1).contains("Hint:"), prompt(model, 1).take(3_000))
    }
  }

  test("Harness: a full REPL leads to a new REPL, and the policy learns the lost names") {
    val model = ScriptLm(
      policy("a", Some("val a = 1")),
      policy("b", Some("val b = 2")),
      policy("done", Some("submit(\"x\")"))
    )
    call(model, cellLimit = 2) { (_, result, journal) =>
      assertEquals(result, Right(Answer("x")), journal.mkString("\n"))
      assert(prompt(model, 2).contains("started a new REPL"), prompt(model, 2).take(3_000))
      assert(prompt(model, 2).contains("gone: a, b"), prompt(model, 2).take(3_000))
    }
  }

  private def observed(journal: Vector[Logged]): Vector[String] =
    journal.collect { case Logged(_, _, Entry.Observed(output, _, _)) => output }

  // No cell comes after the cell of the last step (4.3), so a new REPL is for nothing, and its note goes to the finisher.
  test("Harness: the cell of the last step starts no new REPL, so the finisher sees no note of a new REPL") {
    val model = ScriptLm(policy("keep", Some("val xs = Array(1, 2, 3)")), answer("x"))
    call(model, steps = 1) { (_, result, journal) =>
      assertEquals(result, Right(Answer("x")))
      assertEquals(ended(journal), Vector(TurnOutcome.Exhausted))
      assert(observed(journal).nonEmpty, journal.mkString("\n"))
      assert(!observed(journal).exists(_.contains("started a new REPL")), observed(journal).mkString("\n"))
      assert(!prompt(model, 1).contains("started a new REPL"), prompt(model, 1).take(3_000))
    }
  }

  // A cell that ended by `submit` ends the turn (5.1), so no cell comes after it.
  test("Harness: a cell that ended by submit starts no new REPL, also when the REPL is full") {
    val model = ScriptLm(policy("done", Some("submit(\"x\")")))
    call(model, cellLimit = 1) { (_, result, journal) =>
      assertEquals(result, Right(Answer("x")))
      assert(observed(journal).nonEmpty, journal.mkString("\n"))
      assert(!observed(journal).exists(_.contains("started a new REPL")), observed(journal).mkString("\n"))
    }
  }

  test("Harness: a compile error of another kind starts no new REPL, and the names stay") {
    val model = ScriptLm(
      policy("keep", Some("val kept = 41")),
      policy("typo", Some("println(noSuchName)")),
      policy("use", Some("submit(kept.toString)"))
    )
    call(model) { (_, result, _) =>
      assertEquals(result, Right(Answer("41")))
      assert(!prompt(model, 2).contains("started a new REPL"), prompt(model, 2).take(3_000))
    }
  }

  test("Harness: the step limit runs the finisher") {
    val model = ScriptLm(policy("start", Some("val x = 1")), answer("1"))
    call(model, steps = 1) { (_, result, journal) =>
      assertEquals(result, Right(Answer("1")))
      assertEquals(ended(journal), Vector(TurnOutcome.Exhausted))
    }
  }

  test("Harness: with the default limits, the finisher of 10 steps with long outputs sees the last step") {
    // Finding 2 of the review of 2026-12-09. The transcript of the finisher kept the first `budget` (40,000)
    // characters, a size for outputs of 4,000 characters. With outputs of 15,000 characters (within the default limit
    // of a cell output), the finisher saw only the first three steps, and not the last step of the work.
    val limits = HarnessLimits()
    // The end mark of an output is in two parts in the code, so only the output holds it.
    def look(k: Int): String = policy(s"look $k", Some(s"""println("y" * 15000 + " FAKE-END-" + "$k")"""))
    val model                = ScriptLm(((0 until 10).map(look) :+ answer("42"))*)
    call(model, steps = 10, maxObservation = limits.maxObservation) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")))
      assertEquals(ended(journal), Vector(TurnOutcome.Exhausted))
      val finish = prompt(model, 10)
      assert(finish.contains(Harness.finisherInstructions), finish.take(500))
      assert(finish.contains("look 9"), "the finisher did not see the text of the last step")
      assert(finish.contains("FAKE-END-9"), "the finisher did not see the end of the output of the last step")
    }
  }

  test("Harness: manual gives pieces that fit the cell output of the call, so the model sees each piece whole") {
    // Finding 13 of the review of 2026-12-09. The size of a piece came from the default limits (16,000 less 400), not
    // from the limits of the call. So a call with a cell output of 4,000 characters got a piece of about 11,700
    // characters, and the preview of the output hid its middle.
    val topic = "inspector/The pages"
    val model = ScriptLm(policy("read", Some(s"""println(manual("$topic"))""")), policy("done", Some("submit(\"x\")")))
    call(model, maxObservation = 4_000) { (_, result, journal) =>
      assertEquals(result, Right(Answer("x")))
      val output =
        journal.collectFirst { case Logged(_, _, Entry.Observed(text, _, _)) => text }.getOrElse(fail("no output"))
      val cut = output.linesIterator.find(_.contains("characters were cut from the middle"))
      assert(cut.isEmpty, s"the preview cut the piece of ${output.length} characters: ${cut.mkString}")
      assert(output.length <= 4_000, output.length.toString)
      assert(output.contains(s"""manual("$topic#2") gives the next piece."""), output.takeRight(300))
    }
  }

  test("Harness: the call works in a copy of the workspace, and the workspace stays the same") {
    val code  = """write("a.txt", "after"); write("b.txt", "new"); submit(read("a.txt"))"""
    val model = ScriptLm(policy("change", Some(code)))
    call(model) { (place, result, _) =>
      assertEquals(result, Right(Answer("after")))
      assertEquals(Files.readString(place.root.resolve("a.txt")), "FAKE-A")
      assert(!Files.exists(place.root.resolve("b.txt")))
    }
  }

  test("Harness: exec runs in the sandbox, in the copy, and the copy is gone after the call") {
    assume(Backends.detect().isDefined, "no OS sandbox works on this host")
    val model = ScriptLm(policy("where", Some("""submit(exec("pwd").trim)""")))
    call(model) { (place, result, _) =>
      result match
        case Right(Answer(folder)) =>
          assert(!folder.startsWith(place.root.toString), folder)
          assert(!Files.exists(Path.of(folder)), folder)
        case other => fail(s"the call gave $other")
    }
  }

  test("Harness: the store keeps only the writes of a cell that completed") {
    val failing = """store("k", 1); throw IllegalStateException("fake failure")"""
    val reading = """submit(load[Int]("k").fold("none")(_.toString))"""
    val model   = ScriptLm(policy("store", Some(failing)), policy("read", Some(reading)))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("none")), journal.mkString("\n"))
    }
  }

  test("Harness: a failed model call gives a DspyError") {
    call(ScriptLm()) { (_, result, journal) =>
      assert(result.isLeft, result.toString)
      assert(ended(journal).exists {
        case TurnOutcome.Failed(_) => true
        case _                     => false
      })
    }
  }

  // The parallel executor interrupts the thread of a call at its timeout or at `maxErrors` (9).
  test("Harness: an interrupt of a program call gives its journal to env.journals, with a closed turn") {
    val gate  = Gate()
    val model = RequestLm(_ => Right(policy("compute", Some("submit(\"42\")"))), _ => gate.pass())
    Background.run(model, HarnessLimits(steps = 3), gate) { call =>
      assert(gate.awaitReached(), "the policy call did not start")
      call.thread.interrupt()
      assert(call.awaitEnd(), "the call did not end")
      call.all match
        case Vector(journal) =>
          assertEquals(ended(journal), Vector(TurnOutcome.Crashed), journal.mkString("\n"))
          assert(Support.isTurn(journal.map(_.entry).dropWhile(_ != Entry.TurnStarted).drop(1)), journal.mkString("\n"))
        case other => fail(s"env.journals got ${other.size} journals")
      assert(call.result.exists(_.isLeft), s"result ${call.result}, exception ${call.thrown}")
      assert(call.flagged, "the call did not set the interrupt flag of its thread again")
    }
  }

  test("Harness: after a fatal error of a call, env.journals still gets the journal") {
    val place   = Place()
    var journal = Vector.empty[Logged]
    try
      val env = HarnessEnv(
        Some(place.root),
        place.home,
        HostList.empty,
        Backends.detect(),
        Secrets.none,
        journals = (_, log) => journal = log
      )
      val model = RequestLm(_ => throw StackOverflowError("a fake fatal error"))
      // `intercept` does not catch a fatal error, so the test catches it.
      val fatal =
        try
          withModel(model)(Harness.forTask(signature, env)(Question("q"))): Unit
          false
        catch case _: StackOverflowError => true
      assert(fatal, "the fatal error did not go on to the caller")
      assert(journal.nonEmpty, "env.journals got no journal")
    finally place.close()
  }

  test("Harness: the journal of a call holds no known secret") {
    val secret = "fake-secret-9876"
    val model  = ScriptLm(policy("done", Some(s"""submit("$secret")""")))
    call(model, question = s"Repeat $secret", secrets = Secrets(Map("FAKE_KEY" -> secret))) { (_, _, journal) =>
      assert(journal.nonEmpty)
      assert(!journal.toString.contains(secret), journal.mkString("\n"))
    }
  }

  test("Harness: the REPL has only the givens of the task mode") {
    // Since phase 5 the task mode gives `Llm^` (8.1), so `llmQuery` compiles. The task mode still gives no `Network^`.
    val fetch = """httpGet("http://fake.test/page")"""
    val model = ScriptLm(policy("fetch", Some(fetch)), policy("give up", Some("""submit("x")""")))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("x")))
      assert(
        journal.exists {
          case Logged(_, _, Entry.Observed(_, CellOutcome.CompileError(_), _)) => true
          case _                                                               => false
        },
        journal.mkString("\n")
      )
    }
  }

  // ── The text of the code field (the live sessions of 2026-11-10) ──

  /** The code of each `Acted` of a journal. */
  private def actedCode(journal: Vector[Logged]): Vector[Option[String]] =
    journal.collect { case Logged(_, _, Entry.Acted(_, _, code)) => code }

  // A live model put each cell in a fence. The fence did not parse, so the session lost five steps to one habit.
  Vector(
    "a fence with the language" -> "```scala\nsubmit(\"42\")\n```",
    "a fence with no language"  -> "```\nsubmit(\"42\")\n```",
    "spaces around the fence"   -> "  ```scala\nsubmit(\"42\")\n```  \n"
  ).foreach { (name, code) =>
    test(s"Harness: a step whose code is in one ``` fence runs the code in the fence, and Acted has no fence: $name") {
      call(ScriptLm(policy("compute", Some(code)))) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(actedCode(journal), Vector(Some("submit(\"42\")")))
      }
    }
  }

  test("Harness: a fence inside the code is a part of the code, so it stays") {
    val code = "val mark = \"```\"\nsubmit(mark)"
    call(ScriptLm(policy("compute", Some(code)))) { (_, result, journal) =>
      assertEquals(result, Right(Answer("```")), journal.mkString("\n"))
      assertEquals(actedCode(journal), Vector(Some(code)))
    }
  }

  // C4 (docs/signatures/PROMPT_FORMS.md, 7.9): the history shows the code of each earlier step in one fence, as the
  // prompt asks for it, also when the reply had no fence. Before round 6 the history showed the code with no fence.
  Vector(
    "a fenced code"        -> "```scala\nprintln(\"FAKE-SEEN\")\n```",
    "a code with no fence" -> "println(\"FAKE-SEEN\")"
  ).foreach { (name, code) =>
    test(s"C4 the history of the next step shows the code of $name in one fence, and the trace holds its value") {
      val model = ScriptLm(policy("look", Some(code)), policy("done", Some("submit(\"x\")")))
      var trace = Vector.empty[dspy4s.core.contracts.TraceEntry]
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("x")), journal.mkString("\n"))
        trace = RuntimeEnvironment.current.trace
      }
      val second = model.requests.lift(1).getOrElse(fail("no second policy call"))
      val text   = second.messages.flatMap(_.text).mkString("\n")
      val fenced = "```scala\nprintln(\"FAKE-SEEN\")\n```"
      assertEquals(text.split(java.util.regex.Pattern.quote(fenced), -1).length - 1, 1, text)
      assert(!text.contains("```scala\n```scala"), text)
      // The record of the history of the second call holds the structural value of the code (7.2).
      val history = trace.filter(_.inputs.fields.exists(_._1 == "history")).lift(1)
        .flatMap(entry => History.fromInput(entry.inputs, "history")).getOrElse(fail("no second policy trace"))
      val codes = history.messages.flatMap(DynamicValues.recordGet(_, "code"))
      assertEquals(codes, Vector(DynamicValues.record("text" -> DynamicValues.string("println(\"FAKE-SEEN\")"))))
    }
  }

  // ── A step that does not follow the field format (the live session of 2026-11-11) ──

  /** The text and the code of each `Acted` of a journal. */
  private def acted(journal: Vector[Logged]): Vector[(String, Option[String])] =
    journal.collect { case Logged(_, _, Entry.Acted(_, text, code)) => (text, code) }

  // At the first step, a live model with native reasoning wrote a short line and then the code. 25 of 30 replies had no
  // text field. Each such reply ended the turn Failed("JSON parse failed and no fallback was applied").
  Vector(
    "a code field with no text field" ->
      "I'll take a look around the workspace first.\n\n[[ ## code ## ]]\nsubmit(\"42\")\n\n[[ ## completed ## ]]",
    "a fenced code field with no text field and no end marker" ->
      "I'll take a look around the workspace first.\n\n[[ ## code ## ]]\n```scala\nsubmit(\"42\")\n```",
    "one fence and no field markers" -> "I'll take a look around the workspace first.\n\n```scala\nsubmit(\"42\")\n```"
  ).foreach { (name, reply) =>
    test(s"Harness: a step with $name takes the text before the code as its text, with one model call") {
      val model = ThinkingLm("a native fake thought", reply)
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(acted(journal), Vector(("I'll take a look around the workspace first.", Some("submit(\"42\")"))))
        assertEquals(model.requests.size, 1)
      }
    }
  }

  // The live session 33594be9 of 2026-12-03 (gpt-6.1-terra): the model put the markers of code and of the end after the
  // text of a line, with no line end before them. The parse put the whole reply in the text, so the step had no code,
  // no cell ran, and the turn ended. 1 of 432 stored replies had this form.
  private def glued: String =
    "[[ ## text ## ]]\nI’ll ask about three other works.[[ ## code ## ]]\n```scala\nsubmit(\"42\")\n```[[ ## completed ## ]]"

  Vector(
    "no native reasoning"  -> (() => ScriptLm(glued)),
    "its native reasoning" -> (() => ThinkingLm("a native fake thought", glued))
  ).foreach { (name, model) =>
    test(s"Harness: a marker at the end of a line starts its field, so the step runs its code, with $name") {
      call(model()) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(acted(journal), Vector(("I’ll ask about three other works.", Some("submit(\"42\")"))))
      }
    }
  }

  // The live session 0bac937d of 2026-12-03 (gpt-6-luna, no native reasoning in its provider entry): the replies ended
  // with `[[ ## completed ##]]`, with no space before `]]`. The parse did not see the end marker, so the code field held
  // that line. Each cell failed to compile ("an identifier expected, but '[' found"), and each turn ran to the step
  // limit: 11 steps and 10 failed cells for one answer. 22 of the 23 replies of gpt-6-luna had this form.
  Vector[(String, (String, (String, Option[String])))](
    "an end marker with no space before ]]" -> (
      "[[ ## reasoning ## ]]\nThe model ID is `gpt-6-luna`.\n[[ ## text ## ]]\nIt is 42.\n[[ ## code ## ]]\n\n" +
        "[[ ## completed ##]]",
      ("It is 42.", None)
    ),
    "a code marker and an end marker with no space before ]]" -> (
      "[[ ## reasoning ## ]]\n\n\n[[ ## text ## ]]\nI compute it.\n\n[[ ## code ##]]\n```scala\nsubmit(\"42\")\n```\n\n" +
        "[[ ## completed ##]]",
      ("I compute it.", Some("submit(\"42\")"))
    )
  ).foreach { case (name, (reply, step)) =>
    test(s"Harness: a step with $name reads the markers, so the code is the code of the reply") {
      call(ScriptLm(reply, answer("42"))) { (_, result, journal) =>
        assertEquals(acted(journal), Vector(step), journal.mkString("\n"))
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      }
    }
  }

  // A near-marker has the parts of a marker, with any count of spaces or tabs between two parts, also none. Each form
  // here has no space at one place, or more spaces or tabs, and each marker of the reply has that form.
  Vector[(String, String => String)](
    "no space after [["       -> (name => s"[[## $name ## ]]"),
    "no space after the ##"   -> (name => s"[[ ##$name ## ]]"),
    "no space before the ##"  -> (name => s"[[ ## $name## ]]"),
    "no space before ]]"      -> (name => s"[[ ## $name ##]]"),
    "no spaces"               -> (name => s"[[##$name##]]"),
    "tabs and two spaces"     -> (name => s"[[\t##  $name\t ##  ]]"),
    "spaces before the start" -> (name => s"  [[ ## $name ##]]")
  ).foreach { (name, marker) =>
    test(s"Harness: a step whose markers are near-markers with $name reads the markers, so the step runs its code") {
      val reply = s"${marker("reasoning")}\nFAKE\n\n${marker("text")}\nI compute it.\n\n${marker("code")}\n" +
        s"```scala\nsubmit(\"42\")\n```\n\n${marker("completed")}"
      call(ScriptLm(reply)) { (_, result, journal) =>
        assertEquals(acted(journal), Vector(("I compute it.", Some("submit(\"42\")"))), journal.mkString("\n"))
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      }
    }
  }

  test("Harness: a near-marker at the end of a line starts its field, so the step runs its code") {
    val reply =
      "[[ ## text ##]]\nI’ll ask about three other works.[[ ## code##]]\n```scala\nsubmit(\"42\")\n```[[ ## completed ##]]"
    call(ScriptLm(reply)) { (_, result, journal) =>
      assertEquals(acted(journal), Vector(("I’ll ask about three other works.", Some("submit(\"42\")"))))
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
    }
  }

  test("Harness: a near-marker at the start of a line, with more text after it, starts its field as an exact marker") {
    // The chat format reads the rest of the line of an exact marker as the first text of its field.
    val reply = "[[ ## text ##]] I compute it.\n[[## code ## ]] submit(\"42\")\n[[ ## completed ##]]"
    call(ScriptLm(reply)) { (_, result, journal) =>
      assertEquals(acted(journal), Vector(("I compute it.", Some("submit(\"42\")"))))
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
    }
  }

  // The live session de4b77a3 of 2026-12-03 (gpt-6-luna, effort high): the model put the code marker in the middle of
  // the line of the text, with the fence right after it: `... summary. [[ ## code ## ]]```scala`. No rule of `apart`
  // saw that marker, so the parse failed, the fallback call lost the code, and the turn ended with the text of a
  // promise ("I'll retrieve ...") as the reply. 1 of 533 stored policy replies of 39 sessions had this form.
  private def midLine: String =
    "I compute it. [[ ## code ## ]]```scala\nsubmit(\"42\")\n```[[ ## completed ##]]"

  Vector(
    "no native reasoning"  -> (() => ScriptLm(midLine)),
    "its native reasoning" -> (() => ThinkingLm("a native fake thought", midLine))
  ).foreach { (name, model) =>
    test(s"Harness: a code marker with a fence after it on the line of the text starts its field, with $name") {
      call(model()) { (_, result, journal) =>
        assertEquals(acted(journal), Vector(("I compute it.", Some("submit(\"42\")"))), journal.mkString("\n"))
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      }
    }
  }

  test("Harness: a near-marker with spaces and tabs and a fence after it in the middle of a line starts its field") {
    val reply = "I compute it.\t[[ ## code ##]] \t```scala\nsubmit(\"42\")\n```\n[[ ## completed ## ]]"
    call(ScriptLm(reply)) { (_, result, journal) =>
      assertEquals(acted(journal), Vector(("I compute it.", Some("submit(\"42\")"))), journal.mkString("\n"))
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
    }
  }

  test("Harness: apart gives a marker in the middle of a line with a fence after it a line of its own, and no more") {
    val names = Set("reasoning", "text", "code", "completed")
    // The text before the marker stays on its line, the spaces and the tabs stay after the marker, and the fence starts
    // the next line.
    assertEquals(
      PolicyAdapter.apart("I compute it. [[ ## code ##]] \t```scala\nsubmit(\"42\")\n```[[ ## completed ##]]", names),
      "I compute it. \n[[ ## code ## ]] \t\n```scala\nsubmit(\"42\")\n```\n[[ ## completed ## ]]"
    )
    // A marker with other text between it and the fence, a marker with two backquotes after it, and a marker of a name
    // that is not in `names` stay as they are, exact or near.
    for kept <- Vector(
                  "The marker [[ ## code ## ]] x```scala stays.",
                  "The marker [[ ## code ##]] ``x`` stays.",
                  "The marker [[ ## answer ## ]]```scala stays.",
                  "The marker [[## answer ##]] ```scala stays."
                )
    do assertEquals(PolicyAdapter.apart(kept, names), kept)
  }

  test("Harness: a marker with other text before the fence, or of another name with a fence, stays in its field") {
    // `answer` is no field of the policy. The rule of a marker with a fence after it does not apply to these markers.
    val text  = "The form [[ ## code ##]] x```scala stays, as [[ ## answer ## ]]```scala does."
    val model = ScriptLm(policy(text, Some("submit(\"42\")")))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(acted(journal), Vector((text, Some("submit(\"42\")"))))
    }
  }

  // The live session de4b77a3 of 2026-12-03: the leaves that read the chat format had no repair of the markers, so a
  // near-marker of the end became a part of the value. The finisher reads its reply with the same rules as the policy.
  Vector(
    "an end marker with no space before ]]"                    -> "[[ ## answer ## ]]\n42\n\n[[ ## completed ##]]",
    "a field marker and an end marker with no space before ]]" -> "[[ ## answer ##]]\n42\n\n[[ ## completed ##]]"
  ).foreach { (name, reply) =>
    test(s"Harness: a reply of the finisher with $name gives its output with no marker and no fallback call") {
      val model = ThinkingLm("a native fake thought", "It is 42.", reply)
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(model.requests.size, 2)
      }
    }
  }

  test("Harness: a marker with more text after it on its line, or a marker of another name, stays in its field") {
    // The marker of the end in a string of the cell has a quote after it, and `answer` is no field of the policy.
    val text  = "The marker [[ ## code ## ]] starts a field, as [[ ## answer ## ]]"
    val code  = "val end = \"[[ ## completed ## ]]\"\nsubmit(end.take(0) + \"42\")"
    val model = ScriptLm(policy(text, Some(code)))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(acted(journal), Vector((text, Some(code))))
    }
  }

  test("Harness: a near-marker with more text after it on its line, or of another name, stays in its field") {
    // The near-marker of the end in a string of the cell has a quote after it. `answer` is no field of the policy, so
    // its near-marker stays at the end of a line and at the start of a line.
    val text  = "The marker [[ ## code ##]] starts a field, as [[ ## answer ##]]\n[[## answer ## ]] is the next line."
    val code  = "val end = \"[[ ## completed ##]]\"\nsubmit(end.take(0) + \"42\")"
    val model = ScriptLm(policy(text, Some(code)))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(acted(journal), Vector((text, Some(code))))
    }
  }

  test("Harness: a reply of the finisher cut at its token limit gives a failed call, not the cut output") {
    val finisher = (request: String) => request.contains(Harness.finisherInstructions)
    val model    = RequestLm(
      request => Right(if finisher(request) then answer("FAKE-CUT") else policy("It is 42.", None)),
      finish = request => Option.when(finisher(request))("length")
    )
    call(model) { (_, result, journal) =>
      assert(result.isLeft, s"$result\n${journal.mkString("\n")}")
    }
  }

  // A policy reply that the provider cut at its token limit is a reply that does not parse, also when its code looks
  // complete. Its code does not run, and the next step tells the model that the provider cut the reply.
  Vector(
    "field markers" -> policy("It is 42.", Some("submit(\"FAKE-CUT\")")),
    "a scala fence" -> "It is 42.\n\n```scala\nsubmit(\"FAKE-CUT\")\n```"
  ).foreach { (name, cut) =>
    test(s"Harness: a policy reply with $name cut at its token limit runs no cell, and the next step tells the model") {
      val finisher = (request: String) => request.contains(Harness.finisherInstructions)
      val policies = java.util.concurrent.atomic.AtomicInteger(0)
      val first    = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
      val model    = RequestLm(
        request =>
          Right(
            if finisher(request) then answer("42")
            else if policies.getAndIncrement() == 0 then
              first.add(request): Unit; cut
            else policy("compute", Some("submit(\"42\")"))
          ),
        finish = request => Option.when(first.contains(request))("length")
      )
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(stepsOf(journal), 2, journal.mkString("\n"))
        val second = model.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString("\n")).last
        assert(second.contains("token limit"), second.takeRight(3_000))
      }
    }
  }

  test("Harness: a step with no field markers and no fence is a text with no code, so the finisher runs") {
    val model = ThinkingLm("a native fake thought", "It is 42.", answer("42"))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(acted(journal), Vector(("It is 42.", None)))
      assertEquals(ended(journal), Vector(TurnOutcome.Replied("It is 42.")))
    }
  }

  // Only a ```scala fence is a cell. A fence of another language, or with no language, is a part of the text, so a reply
  // with an example of a shell command ends the turn and does not run the example as a cell.
  Vector(
    "bash"        -> "```bash\nsbt test\n```",
    "json"        -> "```json\n{\"answer\": 42}\n```",
    "no language" -> "```\nsubmit(\"42\")\n```"
  ).foreach { (name, fence) =>
    test(s"Harness: a step with no field markers and one fence of $name is a text with no code") {
      val reply = s"Run it like this:\n\n$fence"
      val model = ThinkingLm("a native fake thought", reply, answer("42"))
      call(model) { (_, result, journal) =>
        assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
        assertEquals(acted(journal), Vector((reply, None)))
      }
    }
  }

  test("Harness: a step with no field markers runs its one scala fence, and a fence of another language stays text") {
    val bash  = "```bash\nls\n```"
    val reply = s"First the cell.\n\n```scala\nsubmit(\"42\")\n```\n\nThen in a shell:\n\n$bash"
    call(ThinkingLm("a native fake thought", reply)) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(acted(journal), Vector((s"First the cell.\n\nThen in a shell:\n\n$bash", Some("submit(\"42\")"))))
    }
  }

  test("Harness: a model with no native reasoning and a step with one fence and no field markers has no reasoning") {
    val model = ScriptLm("Let me compute it.\n\n```scala\nsubmit(\"42\")\n```")
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(reasoning(journal), Vector(""))
      assertEquals(acted(journal), Vector(("Let me compute it.", Some("submit(\"42\")"))))
    }
  }

  // The live session de4b77a3 of 2026-12-03: a reply did not parse, and the JSON fallback call of the adapter lost the
  // code of the step, so the turn ended with no cell. The user chose on 2026-12-03 that a policy reply that does not
  // parse goes back to the model as the result of its step, in the chat format, as the error of a cell does, and the
  // turn goes on. The policy makes no JSON fallback call (CODE_HARNESS_DESIGN.md, 9).

  /** A reply that fits no rule: two fences, so the harness cannot know which one is the cell. */
  private def twoCells: String = "Here are two cells.\n\n```scala\nsubmit(\"1\")\n```\n\n```scala\nsubmit(\"2\")\n```"

  /** The number of `StepStarted` entries of a journal. */
  private def stepsOf(journal: Vector[Logged]): Int =
    journal.count { case Logged(_, _, Entry.StepStarted(_)) => true; case _ => false }

  /** True when the last message of `request` asks for the JSON format of the fallback adapter. */
  private def asksForJson(request: dspy4s.lm.contracts.LmRequest): Boolean =
    request.messages.lastOption.flatMap(_.text).exists(_.contains("Respond with a JSON object"))

  test("Harness: a reply that fits no rule goes back to the model at the next step, and the turn goes on") {
    val model = ThinkingLm("a native fake thought", twoCells, thinking("compute", Some("submit(\"42\")")))
    call(model) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      assertEquals(model.requests.size, 2, journal.mkString("\n"))
      assert(!model.requests.exists(asksForJson), "a policy call asked for the JSON format")
      // The failed reply is a step of its own, and the next step sees the start of that reply.
      assertEquals(stepsOf(journal), 2, journal.mkString("\n"))
      val second = model.requests(1).messages.flatMap(_.text).mkString("\n")
      assert(second.contains("Here are two cells."), second.takeRight(3_000))
    }
  }

  test("Harness: a turn whose replies all fit no rule fails at its last step with the start of the reply") {
    val model = ThinkingLm("a native fake thought", Vector.fill(8)(twoCells)*)
    call(model) { (_, result, journal) =>
      assert(result.isLeft, result.toString)
      val failed = journal.collect { case Logged(_, _, Entry.TurnEnded(TurnOutcome.Failed(error))) => error }
      assertEquals(failed.size, 1, journal.mkString("\n"))
      assert(failed.head.contains("Here are two cells."), failed.head)
      // Each step made one call, so the steps of the turn limit the calls, and no call asked for the JSON format.
      assert(stepsOf(journal) > 1, journal.mkString("\n"))
      assertEquals(model.requests.size, stepsOf(journal), journal.mkString("\n"))
      assert(!model.requests.exists(asksForJson), "a policy call asked for the JSON format")
    }
  }

  test("Harness: the start of a reply in the error of a failed turn holds no known secret") {
    val secret = "fake-secret-9876"
    val reply  = s"Here is $secret.\n\n```scala\nval a = 1\n```\n\n```scala\nval b = 2\n```"
    val model  = ThinkingLm("a native fake thought", Vector.fill(8)(reply)*)
    call(model, secrets = Secrets(Map("FAKE_KEY" -> secret))) { (_, result, journal) =>
      val failed = journal.collect { case Logged(_, _, Entry.TurnEnded(TurnOutcome.Failed(error))) => error }
      assert(failed.exists(_.contains(s"Here is ${Secrets.mark("FAKE_KEY")}.")), journal.mkString("\n"))
      assert(!journal.toString.contains(secret), journal.mkString("\n"))
      assert(!result.toString.contains(secret), result.toString)
    }
  }

  test("Harness: the start of a reply in the error of a failed turn cuts no surrogate pair in two") {
    // The JSON writer of a session file refuses a surrogate with no pair, and a failed write ends the session.
    val reply = ("a" * 199) + "😀 and more.\n\n```scala\nval a = 1\n```\n\n```scala\nval b = 2\n```"
    call(ThinkingLm("a native fake thought", Vector.fill(8)(reply)*)) { (_, _, journal) =>
      val failed = journal.collect { case Logged(_, _, Entry.TurnEnded(TurnOutcome.Failed(error))) => error }
      assertEquals(failed.size, 1, journal.mkString("\n"))
      val lone = failed.head.indices.filter { i =>
        val c = failed.head.charAt(i)
        (c.isHighSurrogate && !failed.head.lift(i + 1).exists(_.isLowSurrogate)) ||
        (c.isLowSurrogate && !failed.head.lift(i - 1).exists(_.isHighSurrogate))
      }
      assertEquals(lone, Vector.empty, failed.head)
    }
  }

  test("Harness: the start of a reply that did not parse keeps no part of a secret that crosses the cut (9)") {
    // The mask comes before the cut, so the cut cannot leave a part of the secret that the mask does not find.
    val secret = "fake-secret-across-the-cut-4321"
    val reply  = ("a" * 190) + secret + " and more.\n\n```scala\nval a = 1\n```\n\n```scala\nval b = 2\n```"
    val model  = ThinkingLm("a native fake thought", reply, thinking("compute", Some("submit(\"42\")")))
    call(model, secrets = Secrets(Map("FAKE_KEY" -> secret))) { (_, result, journal) =>
      assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
      val starts = journal.collect { case Logged(_, _, Entry.Unparsed(_, s)) => s }
      assertEquals(starts.size, 1, journal.mkString("\n"))
      assert(starts.head.startsWith("a" * 190), starts.head)
      assert(starts.head.endsWith(" [cut]"), starts.head)
      assert(!starts.head.contains(secret.take(4)), starts.head)
    }
  }

  test("Harness: the start of a reply that did not parse has no white space at its ends, and at most 200 characters") {
    val long = ("a" * 300) + "\n\n```scala\nval a = 1\n```\n\n```scala\nval b = 2\n```"
    for (reply, start) <- Vector(long -> (("a" * 200) + " [cut]"), s" \n$twoCells\n\t" -> twoCells) do
      call(ThinkingLm("a native fake thought", reply, thinking("compute", Some("submit(\"42\")")))) {
        (_, result, journal) =>
          assertEquals(result, Right(Answer("42")), journal.mkString("\n"))
          assertEquals(journal.collect { case Logged(_, _, Entry.Unparsed(_, s)) => s }, Vector(start))
      }
  }

  test("Harness: callPolicy gives its progress the size of its projection and the budget") {
    // The footer of a client shows the size of the last view of the memory and its budget (10.6).
    val journal = Support.journal()
    Support.open(journal)
    journal.commitEntries(Entry.StepStarted(0)): Unit
    val seen     = java.util.concurrent.ConcurrentLinkedQueue[(Int, Int)]()
    val progress = new MemoryProgress:
      override def projected(chars: Int, budget: Int): Unit = seen.add((chars, budget)): Unit
    val limits = HarnessLimits(budget = 12_345)
    val zooms  = ZoomSource()
    val none   = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
    val leaf   = Signature.derived[PolicyInput[String], PolicyStep]("policy", Harness.policyInstructions)
    withModel(ScriptLm(policy("FAKE-DONE", None))) {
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
        limits,
        () => Budget(5),
        None,
        OverflowRule.NoRetry,
        PolicyRunner.Direct,
        zooms,
        progress
      )
      try
        // The size is the size of the view that the model gets: the projection, and the calls note of a step of the
        // top session at the end of its status (8.2, `CallsLeft`).
        val state = journal.state
        val kept  = HarnessEffects.stepsAfter(state.config.kind, state.config.steps, state.position)
        val note  = CallsLeft(Budget(5).leftAfterStep(kept), kept, "this program call").render
        assert(effects.callPolicy(mustAnswer = false).isRight)
        val size = Window.project(journal.log, (), limits.budget).size + 1 + note.length
        assert(size > note.length)
        assertEquals(seen.asScala.toVector, Vector((size, 12_345)))
      finally effects.close()
    }
  }

  test("Harness: the strategy updates at the first step of a turn only, and that step records each read") {
    // The derived data stays the same for the whole turn, and the turn records the build number that it read (7.2,
    // choices 2 and 3).
    val updates  = java.util.concurrent.atomic.AtomicInteger(0)
    val build    = java.util.concurrent.atomic.AtomicLong(3L)
    val counting = new ContextStrategy:
      type D = Unit
      val name: StrategyName                                                                   = StrategyName.MemoryTree
      def empty: Unit                                                                          = ()
      def update(journal: Vector[Logged], d: Unit)(using dspy4s.core.contracts.RuntimeContext) =
        updates.incrementAndGet(): Unit
        Right(())
      def project(journal: Vector[Logged], d: Unit, budget: Int): Projection = Window.project(journal, (), budget)
      override def reads: Vector[(DerivationName, Long)]                     = Vector(DerivationName.Memory -> build.get)
    val journal = Support.journal()
    // The configuration names the strategy, so the effects take it (CODE_HARNESS_CONTEXT.md, 8.1, rule 9).
    Support.open(journal, Support.config(TurnKind.Chat).copy(strategy = StrategyName.MemoryTree))
    val zooms = ZoomSource()
    val none  = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
    val leaf  = Signature.derived[PolicyInput[String], PolicyStep]("policy", Harness.policyInstructions)
    def reads = journal.log.collect { case Logged(_, _, read: Entry.DerivedRead) => read }
    withModel(ScriptLm(policy("look", Some("println(1)")), policy("FAKE-ONE", None), policy("FAKE-TWO", None))) {
      val effects = HarnessEffects(
        _ => "FAKE-TASK",
        ApiText.of(none),
        Predict(leaf, name = Some("policy")),
        Strategies.only(counting),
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
        zooms
      )
      try
        journal.commitEntries(Entry.StepStarted(0)): Unit
        assert(effects.callPolicy(mustAnswer = false).isRight)
        assertEquals((updates.get, reads), (1, Vector(Entry.DerivedRead(DerivationName.Memory, 3L))))
        // The second step of the turn uses the derived data of the first step.
        build.set(5L)
        journal.commitEntries(
          Entry.Acted("", "look", Some("println(1)")),
          Entry.Observed("1", CellOutcome.Ok, Map.empty),
          Entry.StepStarted(1)
        ): Unit
        assert(effects.callPolicy(mustAnswer = false).isRight)
        assertEquals((updates.get, reads.size), (1, 1))
        // The next turn updates again, and reads the new build number.
        journal.commitEntries(Entry.Acted("", "FAKE-ONE", None), Entry.TurnEnded(TurnOutcome.Replied("FAKE-ONE"))): Unit
        journal.run(Command.Send(RequestId("m2"), "more", Map.empty), Source.User): Unit
        journal.commitEntries(Entry.StepStarted(0)): Unit
        assert(effects.callPolicy(mustAnswer = false).isRight)
        assertEquals((updates.get, reads.map(_.build)), (2, Vector(3L, 5L)))
        // Each read comes right after the StepStarted of the first step of its turn.
        val after = journal.log.zip(journal.log.drop(1)).collect {
          case (Logged(_, _, Entry.StepStarted(step)), Logged(_, _, _: Entry.DerivedRead)) => step
        }
        assertEquals(after, Vector(0, 0))
        // The window reads no derivation, so its turns have no DerivedRead.
        assertEquals(Window.reads, Vector.empty)
      finally effects.close()
    }
  }

  test("Harness: a policy call records the task with its parts at the first call and when it changes, in the step") {
    // The inspector reads the parts of the task from the journal (docs/code-harness/PROMPT_PARTS.md, 4.3). The parts
    // come from the view of the policy signature, as the text of the request (docs/signatures/PROMPT_FORMS.md, 7.8).
    val first   = RecordTask("FAKE-FOLDER", "FAKE-SHELL", None)
    val second  = first.copy(goal = Some("FAKE-GOAL"))
    val current = java.util.concurrent.atomic.AtomicReference(first)
    val journal = Support.journal()
    Support.open(journal, Support.config(TurnKind.Chat))
    val zooms                                               = ZoomSource()
    val none                                                = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
    val leaf                                                = Harness.policySignature[RecordTask](Harness.policyInstructions)
    def records                                             = journal.log.collect { case Logged(_, _, Entry.PromptRecorded(fields)) => fields }
    def effects(using dspy4s.core.contracts.RuntimeContext) =
      HarnessEffects(
        _ => current.get,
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
        zooms
      )
    def step(n: Int): Unit =
      journal.commitEntries(
        Entry.Acted("", "look", Some("println(1)")),
        Entry.Observed("1", CellOutcome.Ok, Map.empty)
      ): Unit
      journal.commitEntries(Entry.StepStarted(n)): Unit
    val script = (1 to 4).map(_ => policy("look", Some("println(1)")))
    val model  = ScriptLm(script*)
    withModel(model) {
      val one = effects
      try
        journal.commitEntries(Entry.StepStarted(0)): Unit
        assert(one.callPolicy(mustAnswer = false).isRight)
        val parts = Vector(PromptPart(0, 11, Vector("folder")), PromptPart(13, 23, Vector("shell")))
        assertEquals(records.map(_.map(_.name)), Vector(Vector("task", "apiReference")))
        assertEquals(records.map(_.head), Vector(PromptField("task", "FAKE-FOLDER\n\nFAKE-SHELL", parts)))
        // H2: the request has the recorded text of each recorded field in the system message.
        val system = model.requests.head.messages.find(_.role == dspy4s.lm.contracts.MessageRole.System)
          .flatMap(_.text).getOrElse("")
        assert(system.contains("[[ ## task ## ]]\nFAKE-FOLDER\n\nFAKE-SHELL\n"), system)
        val api = records.head(1)
        assertEquals(api.text, Harness.apiReference(none))
        assert(system.contains(s"[[ ## apiReference ## ]]\n${api.text}"), system)
        assert(api.parts.exists(_.path == Vector("Guest.scala", "api")), api.parts.map(_.path).toString)
        // The same task at the next step gives no record.
        step(1)
        assert(one.callPolicy(mustAnswer = false).isRight)
        assertEquals(records.size, 1)
        // A changed task gives a new record.
        current.set(second)
        step(2)
        assert(one.callPolicy(mustAnswer = false).isRight)
        assertEquals(
          records.map(_.head.text),
          Vector(RecordTask.render.render(first), RecordTask.render.render(second))
            .map(_.layout)
        )
        assertEquals(records.last.head.texts.map(_._1), Vector(Vector("folder"), Vector("shell"), Vector("goal")))
      finally one.close()
      // New effects start a new activation, so their first call records the same task again.
      val two = effects
      try
        step(3)
        assert(two.callPolicy(mustAnswer = false).isRight)
        assertEquals(records.size, 3)
      finally two.close()
    }
    // Each record comes right after the StepStarted of its step.
    val after = journal.log.zip(journal.log.drop(1)).collect {
      case (Logged(_, _, Entry.StepStarted(step)), Logged(_, _, Entry.PromptRecorded(_))) => step
    }
    assertEquals(after, Vector(0, 2, 3))
  }
