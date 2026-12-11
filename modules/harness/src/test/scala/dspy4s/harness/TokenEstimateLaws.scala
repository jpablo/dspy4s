package dspy4s.harness

import dspy4s.core.contracts.{
  ContextWindowExceededError, DspyError, LmErrorDetails, LmInvalidRequestError, LmRateLimitError, LmServerError,
  LmTransportError, LmUsage, ParseError, RuntimeContext, RuntimeError
}
import dspy4s.harness.kernel.{OverflowCounts, OverflowLesson}
import dspy4s.lm.contracts.{LmRequest, Message, MessageRole}

/** The laws of the estimate of the tokens of a request (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8). */
class TokenEstimateLaws extends munit.FunSuite:

  /** The limits of a model whose window is not known: a request has at most `contextTokens` (100,000) tokens. */
  private val unknown = HarnessLimits()

  /** The room of the field memory of the prefix summary. */
  private val room = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)

  /** The overflow of a `ContextWindowExceededError` with the text `text`, of a request that the measure did not see. */
  private def overflowOf(text: String): Overflow = sizedOf(text, None)

  /** The overflow of a `ContextWindowExceededError` with the text `text`, of a request of `sent` characters. */
  private def sizedOf(text: String, sent: Option[Long]): Overflow =
    Overflow.of(ContextWindowExceededError(text), sent.map(sentOf)).getOrElse(fail(s"no overflow: $text"))

  /** A request of `chars` characters with no pieces. */
  private def sentOf(chars: Long): SentRequest = SentRequest(Vector.empty, None, chars)

  /** A request of `chars` characters with no pieces, and a usage of `tokens` prompt tokens. */
  private def counted(chars: Long, tokens: Long): CountedRequest =
    CountedRequest.of(sentOf(chars), LmUsage(promptTokens = tokens, completionTokens = 1))

  /** A value with the measured ratio `ratio`, no window and the whole part. */
  private def measured(ratio: Double): TokenEstimate =
    TokenEstimate.stored(TokenRatio.Measured(ratio), None, 1.0).fold(e => fail(e), identity)

  /** An overflow error with the counts of a window of 65,536 tokens. */
  private def overflow: Overflow =
    overflowOf("This model's maximum context length is 65536 tokens. However, you requested 70000 tokens.")

  /** The stored facts of `estimate`: the ratio with its kind, the window and the part. */
  private def facts(estimate: TokenEstimate): (TokenRatio, Option[Long], Double) =
    (estimate.ratio, estimate.window, estimate.part)

  test("Estimate: the measure gives the characters of the last request that went out, also of a refused one") {
    // The decision of 2026-12-10. One policy call can send two requests, for example when a reply goes back to the
    // model. The provider refuses the last one, so the ratio of the overflow takes its characters, and not the
    // characters of the first request. The size of a record comes from the last reply with a usage.
    given RuntimeContext               = RuntimeContext()
    val (measure, _)                   = RequestMeasure.of(summon[RuntimeContext])
    val model                          = measure.wrap(CountingLm("FAKE-REPLY", charsPerToken = 1L, window = Some(20L)))
    def request(chars: Int): LmRequest =
      LmRequest("fake-model", Vector(Message(MessageRole.User, text = Some("x" * chars))))
    assertEquals(measure.sent, None)
    assert(model.call(request(10)).isRight, "a request of 10 tokens in a window of 20")
    assert(model.call(request(30)).isLeft, "a request of 30 tokens in a window of 20")
    assertEquals(measure.sent.map(RequestSize.chars), Some(30L))
    assertEquals(measure.last.map(size => (size.chars, size.tokens)), Some((10L, 10L)))
  }

  test("Estimate: a recorded call applies only after pin, so the tail stays the same during a turn") {
    val estimate = TokenEstimate.start
    assertEquals(estimate.charsPerToken, TokenEstimate.Start)
    val recorded = estimate.observed(counted(35_000, 10_000))
    assertEquals(recorded.charsPerToken, TokenEstimate.Start)
    assertEquals(recorded.pinned.charsPerToken, 3.5)
    // A count of 0 records nothing, and each value stays in its bounds.
    assertEquals(recorded.pinned.observed(counted(35_000, 0)).pinned.charsPerToken, 3.5)
    assertEquals(recorded.pinned.observed(counted(900_000, 10_000)).pinned.charsPerToken, TokenEstimate.Max)
    assertEquals(recorded.pinned.observed(counted(1, 10_000)).pinned.charsPerToken, TokenEstimate.Min)
    // The pin uses the record, so the record goes away, and a second pin keeps the value.
    assertEquals(recorded.pinned.recorded, None)
    assertEquals(recorded.pinned.pinned, recorded.pinned)
  }

  test("Estimate: pin keeps the value when the new one differs by at most 10 percent, so the tail stays the same") {
    // The live check of 2026-12-09: the calls of one session gave 3.79 to 4.05 characters for each token. A tail that
    // moves with each such change moves the start of the tail, so the summaries of the builder do not match the turn.
    val first = measured(3.0).observed(counted(38_200, 10_000)).pinned
    assertEquals(first.charsPerToken, 3.82)
    val kept = Vector(40_500L, 37_900L, 34_400L, 42_000L).foldLeft(first) { (estimate, chars) =>
      val next = estimate.observed(counted(chars, 10_000)).pinned
      assertEquals(next.charsPerToken, 3.82, s"$chars characters")
      next
    }
    // A change of more than 10 percent applies, in each direction.
    val down = kept.observed(counted(34_300, 10_000)).pinned
    assertEquals(down.charsPerToken, 3.43)
    assertEquals(down.observed(counted(37_800, 10_000)).pinned.charsPerToken, 3.78)
  }

  test(
    "Estimate: an overflow applies at once, as the window of its counts, else as half of the part, and pin keeps it"
  ) {
    val windowed = measured(3.0)
      .overflowed(overflowOf(
        "This model's maximum context length is 65536 tokens. However, you requested 70000 tokens."
      ))
    assertEquals(windowed.window, Some(65_536L))
    assertEquals(windowed.charsPerToken, 3.0)
    assertEquals(windowed.tail("fake-a", unknown, None, room), unknown.tail(Some(65_536L), room, 3.0))
    // A known window that is smaller wins, and a second error keeps the smaller window.
    assertEquals(windowed.tail("fake-a", unknown, Some(40_000L), room), unknown.tail(Some(40_000L), room, 3.0))
    val again =
      windowed.overflowed(overflowOf("maximum context length is 70000 tokens. However, you requested 90000 tokens"))
    assertEquals(again.window, Some(65_536L))
    val other = measured(3.0)
      .observed(counted(40_000, 10_000))
      .overflowed(overflowOf("the request is too long for the context window"))
    assertEquals(other.charsPerToken, 1.5)
    // The pin applies the value of the call before the overflow, and the part of the overflow stays.
    assertEquals(other.pinned.charsPerToken, 2.0)
    // The part has a lower bound, and the value for each token never goes below Min.
    val least = (1 to 10).foldLeft(other)((estimate, _) =>
      estimate.overflowed(overflowOf("the context window is full"))
    )
    assertEquals(least.part, TokenEstimate.MinPart)
    assertEquals(least.charsPerToken, TokenEstimate.Min)
  }

  // Finding 4 of the review of 2026-12-09. A turn has this order (CODE_HARNESS_CONTEXT.md, 8.1, rule 8): the overflow
  // error, the call of the step again, whose usage the effects record, and the pin at the end of the turn. The law
  // above pinned right after the overflow, so it did not see that the record of the call again undid the overflow.

  test("Estimate: after an overflow with counts, the call again and the pin keep the tail in the window of the error") {
    val start  = measured(3.9)
    val before = start.tail("fake-a", unknown, None, room)
    // The call again fits, and its request had 3.9 characters for each prompt token.
    val estimate = start
      .overflowed(
        overflowOf("This model's maximum context length is 65536 tokens. However, you requested 70000 tokens.")
      )
      .observed(counted(39_000, 10_000))
      .pinned
    // The error gives the window of the model: 65,536 tokens. At the real 3.9 characters for each token, the tail of
    // a request in that window has at most these characters.
    val allowed = unknown.tail(Some(65_536L), room, 3.9)
    assert(allowed.chars < before.chars, s"the window of the error allows ${allowed.chars} of ${before.chars}")
    val next = estimate.tail("fake-a", unknown, None, room)
    assert(
      next.chars <= allowed.chars,
      s"the tail of the next turn has ${next.chars} characters, and the window of the error allows ${allowed.chars}"
    )
  }

  test("Estimate: after an overflow with no counts, the call again and the pin keep a tail smaller than before") {
    val start    = measured(3.9)
    val before   = start.tail("fake-a", unknown, None, room)
    val estimate = start
      .overflowed(overflowOf("the request is too long for the context window"))
      .observed(counted(39_000, 10_000))
      .pinned
    val next = estimate.tail("fake-a", unknown, None, room)
    assert(
      next.chars < before.chars,
      s"the tail of the next turn has ${next.chars} characters, and the tail that overflowed had ${before.chars}"
    )
  }

  // The decision of 2026-12-10, "Start at 4, learn ratio" (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8).

  test("Estimate: a work session starts a model with no stored value at 4 characters for each token") {
    // The live checks of 2026-12-09: 40 policy requests on two providers gave 3.69 to 4.08 characters of all the
    // messages for each prompt token. A model with no stored value starts at 4. The law has three cases: the first turn
    // of a new session, the first turn after a model change, and the first turn after a reopen with no stored value.
    val store = Stored()
    val first = SessionEstimate(store)
    assertEquals(TokenEstimate.Start, 4.0)
    assertEquals(first.of("fake-a").ratio, TokenRatio.Start, "a new session")
    assertEquals(first.of("fake-a").charsPerToken, 4.0, "a new session")
    assertEquals(first.tail("fake-a", unknown, None, room), unknown.tail(None, room, 4.0))
    // fake-a pins 2 characters for each token, and that value applies only to fake-a.
    first.observed("fake-a", counted(20_000, 10_000)): Unit
    first.pin()
    assertEquals(first.of("fake-b").charsPerToken, 4.0, "a model change")
    val again = SessionEstimate(store)
    assertEquals(again.of("fake-c").charsPerToken, 4.0, "a reopen with no stored value")
    assertEquals(again.of("fake-a").ratio, TokenRatio.Measured(2.0), "a reopen with a stored value")
  }

  test("Estimate: a path with no estimate counts 3 characters for each token, fewer than the start of a work session") {
    // A program call and a child have no estimate, and an overflow ends their step at once (`OverflowRule.NoRetry`).
    // Such a path cannot repair an estimate that is too high, so it keeps the lower value 3. A caller with no estimate
    // gets it as the default of `HarnessLimits.tail`.
    val rest = unknown.budget.toLong + room + HarnessLimits.FixedChars
    assertEquals(unknown.tail(None, room).tokens.toLong, (100_000L * 3 - rest) / 3)
    val work = SessionEstimate(EstimateStore.none).tail("fake-a", unknown, None, room)
    assert(
      unknown.tail(None, room).chars < work.chars,
      s"the tail with no estimate has ${unknown.tail(None, room).chars} characters, and a work session ${work.chars}"
    )
  }

  test("Estimate: an overflow with counts and a measured request sets the ratio at once, and a pin does not undo it") {
    // The refused request had 200,000 characters, and the error counted 100,000 tokens: 2 characters for each token.
    // A record of 4 from an earlier step of the turn is older than the overflow. So the pin at the end of the turn must
    // not put it back (the review of 2026-12-09, finding 4). A later real measure applies as usual.
    val text     = "This model's maximum context length is 65536 tokens. However, you requested 100000 tokens."
    val refused  = sizedOf(text, Some(200_000L))
    val estimate = TokenEstimate.start.observed(counted(40_000, 10_000)).overflowed(refused)
    assertEquals(facts(estimate), (TokenRatio.Measured(2.0), Some(65_536L), 1.0), "after the overflow")
    assertEquals(facts(estimate.pinned), (TokenRatio.Measured(2.0), Some(65_536L), 1.0), "after the pin")
    // The lesson is a measure, so a record in the tolerance does not move it, and a record out of it does.
    assertEquals(facts(estimate.observed(counted(21_000, 10_000)).pinned), facts(estimate.pinned))
    assertEquals(
      facts(estimate.observed(counted(30_000, 10_000)).pinned),
      (TokenRatio.Measured(3.0), Some(65_536L), 1.0)
    )
    // The lesson has the counts, the characters, the window that the tail uses now and the ratio.
    assertEquals(
      TokenEstimate.start.learn(refused)._2,
      OverflowLesson.WindowAndRatio(OverflowCounts(65_536L, 100_000L), 200_000L, 65_536L, 2.0)
    )
  }

  test("Estimate: the ratio of a refused request stays in its bounds, and a known smaller window stays") {
    val text = "This model's maximum context length is 65536 tokens. However, you requested 100000 tokens."
    val low  = measured(3.0).learn(sizedOf(text, Some(50_000L)))
    assertEquals(facts(low._1), (TokenRatio.Measured(TokenEstimate.Min), Some(65_536L), 1.0))
    assertEquals(low._2, OverflowLesson.WindowAndRatio(OverflowCounts(65_536L, 100_000L), 50_000L, 65_536L, 1.0))
    val high = measured(3.0).learn(sizedOf(text, Some(500_000L)))
    assertEquals(facts(high._1), (TokenRatio.Measured(TokenEstimate.Max), Some(65_536L), 1.0))
    // A window that an earlier error taught and that is smaller stays, and the lesson gives it.
    val known = measured(3.0).overflowed(
      overflowOf("This model's maximum context length is 40000 tokens. However, you requested 50000 tokens.")
    )
    val again = known.learn(sizedOf(text, Some(200_000L)))
    assertEquals(facts(again._1), (TokenRatio.Measured(2.0), Some(40_000L), 1.0))
    assertEquals(again._2, OverflowLesson.WindowAndRatio(OverflowCounts(65_536L, 100_000L), 200_000L, 40_000L, 2.0))
  }

  test("Estimate: an overflow with counts of a request that the measure did not see sets only the window") {
    // `RefusedRequest.Counted`: no path of the harness gives it now, and the lesson keeps the ratio as it is.
    val text    = "This model's maximum context length is 65536 tokens. However, you requested 100000 tokens."
    val learned = measured(3.0).observed(counted(40_000, 10_000)).learn(sizedOf(text, None))
    assertEquals(facts(learned._1), (TokenRatio.Measured(3.0), Some(65_536L), 1.0))
    assertEquals(learned._1.recorded, Some(4.0))
    assertEquals(learned._2, OverflowLesson.ContextWindow(OverflowCounts(65_536L, 100_000L), 65_536L))
    // A refused request with no characters gives no ratio either.
    assertEquals(measured(3.0).learn(sizedOf(text, Some(0L)))._2, learned._2)
    // A window that an earlier error taught and that is smaller stays, and the lesson gives it.
    val known = measured(3.0).overflowed(
      overflowOf("This model's maximum context length is 40000 tokens. However, you requested 50000 tokens.")
    )
    assertEquals(
      known.learn(sizedOf(text, None))._2,
      OverflowLesson.ContextWindow(OverflowCounts(65_536L, 100_000L), 40_000L)
    )
  }

  test("Estimate: the first record takes the place of the start value, also when it differs by at most 10 percent") {
    // The decision of 2026-12-10: the start value is not a measure, so the tolerance applies only between two
    // measures.
    val first = TokenEstimate.start.observed(counted(38_000, 10_000)).pinned
    assertEquals(first.ratio, TokenRatio.Measured(3.8))
    // A later record in the tolerance of the measure does not take its place.
    assertEquals(first.observed(counted(40_000, 10_000)).pinned.ratio, TokenRatio.Measured(3.8))
    // An overflow with no counts before the first record keeps the start value next to the part.
    val half = TokenEstimate.start.overflowed(overflowOf("the context window is full"))
    assertEquals(facts(half), (TokenRatio.Start, None, 0.5))
    assertEquals(half.observed(counted(39_000, 10_000)).pinned.ratio, TokenRatio.Measured(3.9))
  }

  test("Estimate: a reopen of a stored start value still lets the first record take its place") {
    // An overflow with counts and no measure, before the first record, stores the start value next to a window.
    val store = Stored()
    val first = SessionEstimate(store)
    first.overflowed("fake-a", overflow): Unit
    assertEquals(store.values.get("fake-a").map(facts), Some((TokenRatio.Start, Some(65_536L), 1.0)))
    val again = SessionEstimate(store)
    assertEquals(facts(again.of("fake-a")), (TokenRatio.Start, Some(65_536L), 1.0))
    again.observed("fake-a", counted(39_000, 10_000)): Unit
    again.pin()
    assertEquals(facts(again.of("fake-a")), (TokenRatio.Measured(3.9), Some(65_536L), 1.0))
    assertEquals(store.values.get("fake-a").map(facts), Some((TokenRatio.Measured(3.9), Some(65_536L), 1.0)))
  }

  test(
    "Estimate: stored gives a value only for a ratio from Min to Max, a window of tokens and a part from MinPart to 1"
  ) {
    val value = TokenEstimate.stored(TokenRatio.Measured(3.9), Some(65_536L), 0.5)
    assertEquals(
      value.map(v => (v.ratio, v.window, v.part, v.recorded)),
      Right((TokenRatio.Measured(3.9), Some(65_536L), 0.5, None))
    )
    assertEquals(
      TokenEstimate.stored(TokenRatio.Measured(TokenEstimate.Max), None, 1.0).map(_.charsPerToken),
      Right(TokenEstimate.Max)
    )
    assertEquals(
      TokenEstimate.stored(TokenRatio.Measured(TokenEstimate.Min), None, 1.0).map(_.charsPerToken),
      Right(TokenEstimate.Min)
    )
    assertEquals(TokenEstimate.stored(TokenRatio.Start, Some(65_536L), 0.5).map(_.charsPerToken), Right(2.0))
    Vector(
      TokenEstimate.stored(TokenRatio.Measured(0.5), None, 1.0),
      TokenEstimate.stored(TokenRatio.Measured(4.5), None, 1.0),
      TokenEstimate.stored(TokenRatio.Measured(Double.NaN), None, 1.0),
      TokenEstimate.stored(TokenRatio.Measured(3.0), Some(0L), 1.0),
      TokenEstimate.stored(TokenRatio.Start, None, 0.1),
      TokenEstimate.stored(TokenRatio.Measured(3.0), None, 1.5)
    ).foreach(result => assert(result.isLeft, result.toString))
  }

  /** A store in memory that counts its writes. */
  private final class Stored extends EstimateStore:
    val values                                         = scala.collection.concurrent.TrieMap.empty[String, TokenEstimate]
    val writes                                         = java.util.concurrent.atomic.AtomicInteger(0)
    def get(model: String): Option[TokenEstimate]      = values.get(model)
    def put(model: String, value: TokenEstimate): Unit =
      writes.incrementAndGet(): Unit
      values.put(model, value): Unit
    def putPieces(model: String, counts: Map[PieceKey, Long]): Unit = ()

  test("Estimate: the value of a model does not apply to another model, so a model change gets its own value") {
    val estimates = SessionEstimate(EstimateStore.none)
    estimates.observed("fake-a", counted(39_000, 10_000)): Unit
    estimates.pin()
    // The lesson is the window that the tail uses now (`Entry.Overflowed`).
    assertEquals(
      estimates.overflowed("fake-a", overflow),
      OverflowLesson.ContextWindow(OverflowCounts(65_536L, 70_000L), 65_536L)
    )
    assertEquals(estimates.of("fake-a").charsPerToken, 3.9)
    assertEquals(estimates.of("fake-a").window, Some(65_536L))
    // The other model has no record, no window and no part of the first model.
    assertEquals(estimates.of("fake-b"), TokenEstimate.start)
    assertEquals(estimates.tail("fake-b", unknown, None, room), unknown.tail(None, room, TokenEstimate.Start))
    assertEquals(estimates.tail("fake-a", unknown, None, room), unknown.tail(Some(65_536L), room, 3.9))
    // A record of the other model and its pin do not change the first model.
    estimates.observed("fake-b", counted(20_000, 10_000)): Unit
    assertEquals(estimates.overflowed("fake-b", overflowOf("the context window is full")), OverflowLesson.Part(0.5))
    estimates.pin()
    assertEquals(estimates.of("fake-b").charsPerToken, 1.0)
    assertEquals(estimates.of("fake-a").charsPerToken, 3.9)
    assertEquals(estimates.of("fake-a").window, Some(65_536L))
  }

  test("Estimate: a new owner with the same store starts from the stored ratio, window and part of each model") {
    val store = Stored()
    val first = SessionEstimate(store)
    first.observed("fake-a", counted(39_000, 10_000)): Unit
    first.pin()
    first.overflowed("fake-a", overflow): Unit
    first.overflowed("fake-b", overflowOf("the context window is full")): Unit
    // A record that no pin applied is not a stored fact.
    first.observed("fake-a", counted(20_000, 10_000)): Unit
    val again = SessionEstimate(store)
    assertEquals(facts(again.of("fake-a")), facts(first.of("fake-a")))
    assertEquals(again.of("fake-a").recorded, None)
    assertEquals(again.of("fake-a").charsPerToken, 3.9)
    assertEquals(again.of("fake-a").window, Some(65_536L))
    assertEquals(again.of("fake-b").part, 0.5)
    assertEquals(again.of("fake-c"), TokenEstimate.start)
  }

  test("Estimate: pin and overflowed store a value only when its ratio, window, part or system piece changes") {
    val store     = Stored()
    val estimates = SessionEstimate(store)
    // A pin with no record stores nothing. The first record takes the place of the start value, also in the
    // tolerance, so it stores a value. A later record in the tolerance stores nothing.
    estimates.pin()
    assertEquals(store.writes.get, 0)
    estimates.observed("fake-a", counted(39_000, 10_000)): Unit
    estimates.pin()
    assertEquals(store.writes.get, 1)
    estimates.observed("fake-a", counted(41_000, 10_000)): Unit
    estimates.pin()
    assertEquals(store.writes.get, 1)
    estimates.overflowed("fake-a", overflow): Unit
    assertEquals(store.writes.get, 2)
    // The same window again is no change.
    estimates.overflowed("fake-a", overflow): Unit
    assertEquals(store.writes.get, 2)
    assertEquals(store.values.get("fake-a").map(_.window), Some(Some(65_536L)))
    // A record in the tolerance with a new system piece changes only the system piece, and the pin stores it.
    val system = PieceKey.of("fake-a", "S" * 4_000)
    estimates.observed("fake-a", PieceTokensLaws.counted(Vector(system), Some(system), 40_000L, 10_000L)): Unit
    estimates.pin()
    assertEquals(store.writes.get, 3)
    assertEquals(store.values.get("fake-a").flatMap(_.system), Some(system))
  }

  test(
    "Overflow: a ContextWindowExceededError and an invalid request of 400 or 413 with an overflow word are overflows"
  ) {
    // The review of 2026-12-09, finding 6: the effects decide from the typed error of the LM layer, before it becomes a
    // text.
    def invalid(text: String, status: Option[Int]): DspyError =
      LmInvalidRequestError(text, LmErrorDetails(status = status))
    Vector[DspyError](
      ContextWindowExceededError(),
      ContextWindowExceededError("""{"error":{"code":"context_length_exceeded","message":"..."}}"""),
      invalid("""{"error":{"code":"context_length_exceeded"}}""", Some(400)),
      invalid(
        "This model's maximum context length is 128000 tokens. However, your messages resulted in 140000.",
        Some(400)
      ),
      invalid("prompt is too long: 210000 tokens > 200000 maximum", Some(400)),
      invalid("Input is too long for requested model.", Some(400)),
      invalid("The input token count (1200000) exceeds the maximum number of tokens allowed (1048576).", Some(400)),
      invalid("the request has too many tokens", Some(413)),
      invalid("Please reduce the length of the messages.", Some(400))
    ).foreach(error => assert(Overflow.of(error, None).isDefined, error.toString))
    // A rate limit is never an overflow, also with the words of one. An invalid request needs the status 400 or 413 and
    // an overflow word. Other errors are not overflows.
    Vector[DspyError](
      LmRateLimitError("OpenAI HTTP 429: Too many tokens, please wait before trying again."),
      LmRateLimitError("maximum context length", LmErrorDetails(status = Some(400))),
      invalid("the context window is full", Some(404)),
      invalid("the context window is full", Some(422)),
      invalid("the context window is full", None),
      invalid("the field model is not valid", Some(400)),
      LmServerError("the context window is full"),
      LmTransportError("connection refused"),
      RuntimeError("request", "the context window is full"),
      ParseError("PolicyAdapter", MarkerAdapter.CutMessage)
    ).foreach(error => assertEquals(Overflow.of(error, Some(sentOf(1_000L))), None, error.toString))
    assertEquals(Overflow.of(ContextWindowExceededError(), None).map(_.message), Some("Context window exceeded"))
  }

  test("Overflow: the words of an overflow match also when the default locale is tr-TR") {
    val before = java.util.Locale.getDefault
    try
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
      val error = LmInvalidRequestError("INPUT IS TOO LONG FOR REQUESTED MODEL.", LmErrorDetails(status = Some(400)))
      assert(Overflow.of(error, None).isDefined)
    finally java.util.Locale.setDefault(before)
  }

  test("Overflow: the counts of OpenAI and of Gemini give the window, and other texts give none") {
    assertEquals(
      Overflow.counts("maximum context length is 65,536 tokens. However, you requested 70,000 tokens"),
      Some(OverflowCounts(65_536L, 70_000L))
    )
    assertEquals(
      Overflow.counts("The input token count (1,200,000) exceeds the maximum number of tokens allowed (1048576)."),
      Some(OverflowCounts(1_048_576L, 1_200_000L))
    )
    assertEquals(
      overflowOf("The input token count (1200000) exceeds the maximum number of tokens allowed (1048576)").window,
      Some(1_048_576L)
    )
    assertEquals(overflow.window, Some(65_536L))
    // A limit that is not below the tokens of the request is no count.
    assertEquals(
      Overflow.counts("The input token count (100) exceeds the maximum number of tokens allowed (200)"),
      None
    )
    assertEquals(Overflow.counts("maximum context length is 70000 tokens. However, you requested 70000 tokens"), None)
    assertEquals(Overflow.counts("prompt is too long: 210000 tokens > 200000 maximum"), None)
    assertEquals(Overflow.counts("no numbers"), None)
    assertEquals(overflowOf("the context window is full").window, None)
  }
