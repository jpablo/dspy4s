package dspy4s.harness

import dspy4s.core.contracts.{
  ContextWindowExceededError, DspyError, LmErrorDetails, LmInvalidRequestError, LmRateLimitError, LmServerError,
  LmTransportError, ParseError, RuntimeError
}
import dspy4s.harness.kernel.{OverflowCounts, OverflowLesson}

/** The laws of the estimate of the tokens of a request (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8). */
class TokenEstimateLaws extends munit.FunSuite:

  /** The limits of a model whose window is not known: a request has at most `contextTokens` (100,000) tokens. */
  private val unknown = HarnessLimits()

  /** The room of the field memory of the prefix summary. */
  private val room = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)

  /** The overflow of a `ContextWindowExceededError` with the text `text`. */
  private def overflowOf(text: String): Overflow =
    Overflow.of(ContextWindowExceededError(text)).getOrElse(fail(s"no overflow: $text"))

  /** An overflow error with the counts of a window of 65,536 tokens. */
  private def overflow: Overflow =
    overflowOf("This model's maximum context length is 65536 tokens. However, you requested 70000 tokens.")

  /** The stored facts of `estimate`: the ratio, the window and the part. */
  private def facts(estimate: TokenEstimate): (Double, Option[Long], Double) =
    (estimate.ratio, estimate.window, estimate.part)

  test("Estimate: a recorded call applies only after pin, so the tail stays the same during a turn") {
    val estimate = TokenEstimate.start()
    assertEquals(estimate.charsPerToken, HarnessLimits.CharsPerToken.toDouble)
    val recorded = estimate.observed(RequestSize(35_000, 10_000))
    assertEquals(recorded.charsPerToken, HarnessLimits.CharsPerToken.toDouble)
    assertEquals(recorded.pinned.charsPerToken, 3.5)
    // A count of 0 records nothing, and each value stays in its bounds.
    assertEquals(recorded.pinned.observed(RequestSize(35_000, 0)).pinned.charsPerToken, 3.5)
    assertEquals(recorded.pinned.observed(RequestSize(900_000, 10_000)).pinned.charsPerToken, TokenEstimate.Max)
    assertEquals(recorded.pinned.observed(RequestSize(1, 10_000)).pinned.charsPerToken, TokenEstimate.Min)
    // The pin uses the record, so the record goes away, and a second pin keeps the value.
    assertEquals(recorded.pinned.recorded, None)
    assertEquals(recorded.pinned.pinned, recorded.pinned)
  }

  test("Estimate: pin keeps the value when the new one differs by at most 10 percent, so the tail stays the same") {
    // The live check of 2026-12-09: the calls of one session gave 3.79 to 4.05 characters for each token. A tail that
    // moves with each such change moves the start of the tail, so the summaries of the builder do not match the turn.
    val first = TokenEstimate.start().observed(RequestSize(38_200, 10_000)).pinned
    assertEquals(first.charsPerToken, 3.82)
    val kept = Vector(40_500L, 37_900L, 34_400L, 42_000L).foldLeft(first) { (estimate, chars) =>
      val next = estimate.observed(RequestSize(chars, 10_000)).pinned
      assertEquals(next.charsPerToken, 3.82, s"$chars characters")
      next
    }
    // A change of more than 10 percent applies, in each direction.
    val down = kept.observed(RequestSize(34_300, 10_000)).pinned
    assertEquals(down.charsPerToken, 3.43)
    assertEquals(down.observed(RequestSize(37_800, 10_000)).pinned.charsPerToken, 3.78)
  }

  test(
    "Estimate: an overflow applies at once, as the window of its counts, else as half of the part, and pin keeps it"
  ) {
    val counted = TokenEstimate.start(3.0)
      .overflowed(overflowOf(
        "This model's maximum context length is 65536 tokens. However, you requested 70000 tokens."
      ))
    assertEquals(counted.window, Some(65_536L))
    assertEquals(counted.charsPerToken, 3.0)
    assertEquals(counted.tail(unknown, None, room), unknown.tail(Some(65_536L), room, 3.0))
    // A known window that is smaller wins, and a second error keeps the smaller window.
    assertEquals(counted.tail(unknown, Some(40_000L), room), unknown.tail(Some(40_000L), room, 3.0))
    val again =
      counted.overflowed(overflowOf("maximum context length is 70000 tokens. However, you requested 90000 tokens"))
    assertEquals(again.window, Some(65_536L))
    val other = TokenEstimate.start(3.0)
      .observed(RequestSize(40_000, 10_000))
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
    val start  = TokenEstimate.start(3.9)
    val before = start.tail(unknown, None, room)
    // The call again fits, and its request had 3.9 characters for each prompt token.
    val estimate = start
      .overflowed(
        overflowOf("This model's maximum context length is 65536 tokens. However, you requested 70000 tokens.")
      )
      .observed(RequestSize(39_000, 10_000))
      .pinned
    // The error gives the window of the model: 65,536 tokens. At the real 3.9 characters for each token, the tail of
    // a request in that window has at most these characters.
    val allowed = unknown.tail(Some(65_536L), room, 3.9)
    assert(allowed.chars < before.chars, s"the window of the error allows ${allowed.chars} of ${before.chars}")
    val next = estimate.tail(unknown, None, room)
    assert(
      next.chars <= allowed.chars,
      s"the tail of the next turn has ${next.chars} characters, and the window of the error allows ${allowed.chars}"
    )
  }

  test("Estimate: after an overflow with no counts, the call again and the pin keep a tail smaller than before") {
    val start    = TokenEstimate.start(3.9)
    val before   = start.tail(unknown, None, room)
    val estimate = start
      .overflowed(overflowOf("the request is too long for the context window"))
      .observed(RequestSize(39_000, 10_000))
      .pinned
    val next = estimate.tail(unknown, None, room)
    assert(
      next.chars < before.chars,
      s"the tail of the next turn has ${next.chars} characters, and the tail that overflowed had ${before.chars}"
    )
  }

  test(
    "Estimate: stored gives a value only for a ratio from Min to Max, a window of tokens and a part from MinPart to 1"
  ) {
    val value = TokenEstimate.stored(3.9, Some(65_536L), 0.5)
    assertEquals(value.map(v => (v.ratio, v.window, v.part, v.recorded)), Right((3.9, Some(65_536L), 0.5, None)))
    assertEquals(TokenEstimate.stored(TokenEstimate.Max, None, 1.0).map(_.charsPerToken), Right(TokenEstimate.Max))
    Vector(
      TokenEstimate.stored(0.5, None, 1.0),
      TokenEstimate.stored(4.5, None, 1.0),
      TokenEstimate.stored(Double.NaN, None, 1.0),
      TokenEstimate.stored(3.0, Some(0L), 1.0),
      TokenEstimate.stored(3.0, None, 0.1),
      TokenEstimate.stored(3.0, None, 1.5)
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

  test("Estimate: the value of a model does not apply to another model, so a model change gets its own value") {
    val estimates = SessionEstimate(EstimateStore.none)
    estimates.observed("fake-a", RequestSize(39_000, 10_000))
    estimates.pin()
    // The lesson is the window that the tail uses now (`Entry.Overflowed`).
    assertEquals(estimates.overflowed("fake-a", overflow), OverflowLesson.ContextWindow(65_536L))
    assertEquals(estimates.of("fake-a").charsPerToken, 3.9)
    assertEquals(estimates.of("fake-a").window, Some(65_536L))
    // The other model has no record, no window and no part of the first model.
    assertEquals(estimates.of("fake-b"), TokenEstimate.start())
    assertEquals(estimates.tail("fake-b", unknown, None, room), unknown.tail(None, room))
    assertEquals(estimates.tail("fake-a", unknown, None, room), unknown.tail(Some(65_536L), room, 3.9))
    // A record of the other model and its pin do not change the first model.
    estimates.observed("fake-b", RequestSize(20_000, 10_000))
    assertEquals(estimates.overflowed("fake-b", overflowOf("the context window is full")), OverflowLesson.Part(0.5))
    estimates.pin()
    assertEquals(estimates.of("fake-b").charsPerToken, 1.0)
    assertEquals(estimates.of("fake-a").charsPerToken, 3.9)
    assertEquals(estimates.of("fake-a").window, Some(65_536L))
  }

  test("Estimate: a new owner with the same store starts from the stored ratio, window and part of each model") {
    val store = Stored()
    val first = SessionEstimate(store)
    first.observed("fake-a", RequestSize(39_000, 10_000))
    first.pin()
    first.overflowed("fake-a", overflow): Unit
    first.overflowed("fake-b", overflowOf("the context window is full")): Unit
    // A record that no pin applied is not a stored fact.
    first.observed("fake-a", RequestSize(20_000, 10_000))
    val again = SessionEstimate(store)
    assertEquals(facts(again.of("fake-a")), facts(first.of("fake-a")))
    assertEquals(again.of("fake-a").recorded, None)
    assertEquals(again.of("fake-a").charsPerToken, 3.9)
    assertEquals(again.of("fake-a").window, Some(65_536L))
    assertEquals(again.of("fake-b").part, 0.5)
    assertEquals(again.of("fake-c"), TokenEstimate.start())
  }

  test("Estimate: pin and overflowed store a value only when its ratio, window or part changes") {
    val store     = Stored()
    val estimates = SessionEstimate(store)
    // A pin with no record, and a record in the tolerance, store nothing.
    estimates.pin()
    estimates.observed("fake-a", RequestSize(31_000, 10_000))
    estimates.pin()
    assertEquals(store.writes.get, 0)
    estimates.observed("fake-a", RequestSize(39_000, 10_000))
    estimates.pin()
    assertEquals(store.writes.get, 1)
    estimates.overflowed("fake-a", overflow): Unit
    assertEquals(store.writes.get, 2)
    // The same window again is no change.
    estimates.overflowed("fake-a", overflow): Unit
    assertEquals(store.writes.get, 2)
    assertEquals(store.values.get("fake-a").map(_.window), Some(Some(65_536L)))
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
    ).foreach(error => assert(Overflow.of(error).isDefined, error.toString))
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
    ).foreach(error => assertEquals(Overflow.of(error), None, error.toString))
    assertEquals(Overflow.of(ContextWindowExceededError()).map(_.message), Some("Context window exceeded"))
  }

  test("Overflow: the words of an overflow match also when the default locale is tr-TR") {
    val before = java.util.Locale.getDefault
    try
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
      val error = LmInvalidRequestError("INPUT IS TOO LONG FOR REQUESTED MODEL.", LmErrorDetails(status = Some(400)))
      assert(Overflow.of(error).isDefined)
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
