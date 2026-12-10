package dspy4s.harness

import dspy4s.core.contracts.{DspyError, RuntimeContext, StreamSinkRef}
import dspy4s.harness.kernel.{OverflowCounts, OverflowLesson}
import dspy4s.lm.contracts.{ForwardingLanguageModel, LanguageModel, LmMode, LmRequest, LmResponse, StreamSink}

import java.util.concurrent.atomic.AtomicReference

/** The estimate of the tokens of a policy request for one model, from its characters (CODE_HARNESS_CONTEXT.md, 8.1,
  * rules 1 and 8). An immutable value: `SessionEstimate` holds the value of each model of a session, and it makes each
  * change. The tail of the context strategy reads the estimate to get its limit (`tail`).
  *
  * The value has two kinds of facts, the ratio and what the overflow errors taught:
  *
  *   - The ratio (`TokenRatio`). A model with no stored value starts at the start value, `TokenEstimate.Start`
  *     characters for each token (the decision of 2026-12-10, "Start at 4, learn ratio"). After each policy call with a
  *     usage, the effects record the size of the request (`observed`, `RequestSize`). The size is the characters of the
  *     text of each message of the request, and its prompt tokens, as atc does with its `ContextUse`. The provider
  *     counts each message, so the characters of each message are the numerator. In the live check of 2026-12-09, a
  *     count of only the instructions and the input texts gave 2.26 in place of about 3.9.
  *   - The recorded value applies only at the end of a turn (`pinned`). So the limit of the tail stays the same during
  *     a turn, and so does the prompt before the open turn (7.2, choice 2). The first record always takes the place of
  *     the start value, because the start value is not a measure. After that, `pinned` keeps the measured ratio when a
  *     new record differs from it by at most `Tolerance`. The calls of one session give values that differ by some
  *     percent. For example, 40 policy requests of 2026-12-09 gave 3.69 to 4.08 characters for each prompt token. Each
  *     change of the limit can move the start of the tail. So the tail and its summaries stay the same until the value
  *     really changes.
  *   - What the overflow errors of the model taught (rule 8, `learn`). An error with counts gives the context window of
  *     the model in tokens (`window`). The tail uses the smaller of the known window and this one. When the measure of
  *     the call saw the refused request, the error also gives the ratio of that request. That ratio is the characters
  *     of the request divided by the requested tokens of the counts. It is a measure, and it applies at once. An error
  *     with no counts halves `part`, the part of its tokens that the tail takes.
  *   - `observed` and `pinned` never change the window and the part. A record of a call before the overflow does not
  *     come back at the pin. So the record of the call that the effects make again after an overflow does not undo the
  *     overflow (the review of 2026-12-09, finding 4).
  *
  * The ratio stays from `Min` to `Max` characters for each token. The upper bound keeps the estimate at or below the
  * rule of 4 characters of 8.1. `part` stays from `MinPart` to 1. Only `start`, `stored` and the methods make a value,
  * so each value is in these bounds.
  */
final case class TokenEstimate private (
    ratio   : TokenRatio,
    recorded: Option[Double],
    window  : Option[Long],
    part    : Double
) derives CanEqual:

  /** The characters for each token of the ratio, with no part: `Start` for the start value. */
  def ratioChars: Double =
    ratio match
      case TokenRatio.Start           => TokenEstimate.Start
      case TokenRatio.Measured(chars) => chars

  /** The characters that count as one token in the limit of the tail now: the ratio times the part, at least `Min`. */
  def charsPerToken: Double = (ratioChars * part).max(TokenEstimate.Min)

  /** The limit of the tail with `limits` for a model with the context window `known`, or with a window that is not
    * known, and the room `room` of the field memory of the strategy (`HarnessLimits.tail`). The window is the smaller
    * of `known` and the window of an overflow error.
    */
  def tail(limits: HarnessLimits, known: Option[Long], room: Int): TailLimit =
    val smaller = (known.toVector ++ window.toVector).minOption
    limits.tail(smaller, room, charsPerToken)

  /** Records a call whose request had the size `size`. A count of 0 records nothing. */
  def observed(size: RequestSize): TokenEstimate =
    TokenEstimate.ratioOf(size).fold(this)(value => copy(recorded = Some(value)))

  /** The value at the end of a turn. The record goes away. A record always takes the place of the start value. A record
    * takes the place of a measured ratio only when it differs from it by more than `Tolerance`.
    */
  def pinned: TokenEstimate =
    val next = recorded.fold(ratio) { value =>
      ratio match
        case TokenRatio.Start         => TokenRatio.Measured(value)
        case TokenRatio.Measured(now) =>
          if math.abs(value - now) > TokenEstimate.Tolerance * now then TokenRatio.Measured(value) else ratio
    }
    copy(ratio = next, recorded = None)

  /** The value after the overflow error `overflow`, at once (`learn`). */
  def overflowed(overflow: Overflow): TokenEstimate = learn(overflow)._1

  /** The value after the overflow error `overflow`, and what it learned. The lesson comes from the same values as the
    * new value, so the record of the overflow (`Entry.Overflowed`) gives what the tail uses now.
    *
    *   - An error with counts gives the smaller of the window before and the window of the counts.
    *   - When the measure saw the refused request, the ratio becomes the ratio of that request, in the bounds, and the
    *     record of an earlier call goes away: that record is older than the refused request, so the pin at the end of
    *     the turn must not put it back. A requested count can hold the tokens of the reply too ("N in the messages, M
    *     in the completion"). Then the ratio is too low, and the tail is smaller. The next record replaces it at the
    *     pin when it differs by more than `Tolerance`.
    *   - An error with no counts halves the part.
    */
  def learn(overflow: Overflow): (TokenEstimate, OverflowLesson) =
    def smaller(counts: OverflowCounts): Long = window.fold(counts.window)(_.min(counts.window))

    def windowOnly(counts: OverflowCounts): (TokenEstimate, OverflowLesson) =
      (copy(window = Some(smaller(counts))), OverflowLesson.ContextWindow(counts, smaller(counts)))
    overflow.request match
      case RefusedRequest.Sized(errorWindow, size) =>
        val counts = OverflowCounts(errorWindow, size.tokens)
        TokenEstimate.ratioOf(size).fold(windowOnly(counts)) { learned =>
          (
            copy(ratio = TokenRatio.Measured(learned), recorded = None, window = Some(smaller(counts))),
            OverflowLesson.WindowAndRatio(counts, size.chars, smaller(counts), learned)
          )
        }
      case RefusedRequest.Counted(counts) => windowOnly(counts)
      case RefusedRequest.NoCounts        =>
        val half = (part / 2).max(TokenEstimate.MinPart)
        (copy(part = half), OverflowLesson.Part(half))

  /** True when this value has other stored facts than `other`: the ratio with its kind, the window or the part. */
  def storedDiffers(other: TokenEstimate): Boolean =
    ratio != other.ratio || window != other.window || part != other.part

object TokenEstimate:

  /** The fewest characters that count as one token. */
  val Min = 1.0

  /** The largest change of a measured ratio, as a part of it, that `pinned` does not apply. */
  val Tolerance = 0.1

  /** The most characters that count as one token: the rule of 8.1. */
  val Max = 4.0

  /** The ratio at the start of a model with no stored value in a work session (the decision of 2026-12-10, "Start at 4,
    * learn ratio"). The live checks of 2026-12-09 gave 3.69 to 4.08 characters of all the messages of a policy request
    * for each prompt token, on two providers. Other live requests of that day gave 3.01. A start value that is too high
    * can make a request that the provider refuses, and a work session repairs that. The error teaches the window and
    * the ratio of the refused request. Then the step calls again with a smaller request (`learn`,
    * `OverflowRule.Learn`). The first record takes the place of the start value (`pinned`). A caller with no estimate
    * cannot repair a refusal, so it counts `HarnessLimits.CharsPerToken`, which is smaller.
    */
  val Start = 4.0

  /** The smallest part of the tokens that the tail takes after overflow errors with no counts. Below it, the ratio
    * times the part is at most `Min` for each ratio.
    */
  val MinPart: Double = Min / Max

  /** The value at the start of a model with no stored value: the start ratio (`TokenRatio.Start`), no record, no window
    * and the whole part.
    */
  val start: TokenEstimate = TokenEstimate(TokenRatio.Start, None, None, 1.0)

  /** The value of a stored ratio, window and part, or the reason that it is not a value: a measured ratio out of its
    * bounds, a window of no tokens, or a part out of its bounds (the parse of a row of the session file).
    */
  def stored(ratio: TokenRatio, window: Option[Long], part: Double): Either[String, TokenEstimate] =
    val outOfBounds = ratio match
      case TokenRatio.Start           => None
      case TokenRatio.Measured(value) => Option.unless(value >= Min && value <= Max)(value)
    if outOfBounds.nonEmpty then Left(s"the ratio ${outOfBounds.getOrElse(0.0)} is not from $Min to $Max")
    else if window.exists(_ <= 0) then Left(s"the window ${window.getOrElse(0L)} has no tokens")
    else if !(part >= MinPart && part <= 1.0) then Left(s"the part $part is not from $MinPart to 1")
    else Right(TokenEstimate(ratio, None, window, part))

  /** The characters of `size` for each token, in the bounds, or none for a size with no characters or no tokens. */
  private def ratioOf(size: RequestSize): Option[Double] =
    Option.when(size.chars > 0 && size.tokens > 0)(bounded(size.chars.toDouble / size.tokens))

  private def bounded(value: Double): Double = value.max(Min).min(Max)

/** The ratio of an estimate of the tokens (CODE_HARNESS_CONTEXT.md, 8.1, rule 1; the decision of 2026-12-10): the start
  * value, which is not a measure, or a measured number of characters for each token. The tolerance of `pinned` applies
  * only between two measures, so the first record always takes the place of the start value.
  */
enum TokenRatio derives CanEqual:

  /** The start value, before the first measure of the model. `TokenEstimate.ratioChars` gives its number. */
  case Start

  /** A measure: the characters of a request for each prompt token, from a record or from an overflow error. */
  case Measured(chars: Double)

/** The stored estimates of a session, one for each model (CODE_HARNESS_CONTEXT.md, 8.1, rule 1). A work session keeps
  * them in its session file (`FileEstimates`), so a reopen starts from the value of the activation before.
  */
trait EstimateStore:

  /** The stored value of the model `model`, or none. */
  def get(model: String): Option[TokenEstimate]

  /** Stores `value` as the value of the model `model`, in the place of the value before. */
  def put(model: String, value: TokenEstimate): Unit

object EstimateStore:

  /** A store that keeps nothing: each model starts at `TokenEstimate.start`, and no value stays after the owner. */
  val none: EstimateStore = new EstimateStore:
    def get(model: String): Option[TokenEstimate]      = None
    def put(model: String, value: TokenEstimate): Unit = ()

/** The estimates of the tokens of the policy requests of one session, one for each model, and their only writer (the
  * review of 2026-12-09, findings 1 and 4). The scope of an estimate is the session, not the activation: `store` keeps
  * the value of each model, and a model that this owner did not use yet starts from its stored value, else from
  * `TokenEstimate.start`. The value of a model never applies to another model, so a `ModelChanged` gets the value of
  * the new model, with its own window and part.
  *
  * The effects record each call (`observed`) and each overflow error (`overflowed`) for the model of the call. A work
  * session pins at the commit that ends a turn (`pin`), before its builder wakes, so the builder and the next turn get
  * the same tail. `pin` and `overflowed` store each value whose stored facts changed. The worker, the writer of the
  * journal and the builder use one owner, so each method holds its lock.
  */
final class SessionEstimate(store: EstimateStore):
  private var values = Map.empty[String, TokenEstimate]

  /** The value of the model `model` now. */
  def of(model: String): TokenEstimate = synchronized(current(model))

  /** The limit of the tail for the model `model` (`TokenEstimate.tail`). */
  def tail(model: String, limits: HarnessLimits, known: Option[Long], room: Int): TailLimit =
    of(model).tail(limits, known, room)

  /** Records a call of the model `model` (`TokenEstimate.observed`). It stores nothing: the record applies at `pin`. */
  def observed(model: String, size: RequestSize): Unit =
    synchronized { values = values.updated(model, current(model).observed(size)) }

  /** Applies the overflow error `overflow` of the model `model` at once, stores the new value, and gives what it
    * learned (`TokenEstimate.learn`).
    */
  def overflowed(model: String, overflow: Overflow): OverflowLesson =
    synchronized {
      val (newer, lesson) = current(model).learn(overflow)
      change(model, newer)
      lesson
    }

  /** Applies the recorded call of each model, at the end of a turn, and stores each value that changed. */
  def pin(): Unit = synchronized(values.foreach((model, value) => change(model, value.pinned)))

  /** The value of `model` in this owner, else the stored value, which this owner then keeps. */
  private def current(model: String): TokenEstimate =
    values.getOrElse(
      model, {
        val first = store.get(model).getOrElse(TokenEstimate.start)
        values = values.updated(model, first)
        first
      }
    )

  /** Puts `newer` in the place of the value of `model`, and stores it when its stored facts changed. */
  private def change(model: String, newer: TokenEstimate): Unit =
    if newer.storedDiffers(current(model)) then store.put(model, newer)
    values = values.updated(model, newer)

/** The measure of the model calls of one policy call (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8). It is the stream
  * sink of the call, and it wraps the model that the sink `inner` gives (`PolicyStream` of the drafts, or none). So a
  * model call of the framework (`LanguageModel.callAndRecordUsage`) goes through the measure with the request that the
  * provider gets. A stream of the drafts stays a stream. Each request gives its characters just before it goes out,
  * also when the provider refuses it. `sent` gives the characters of the last one, which is the refused request of an
  * overflow error (the decision of 2026-12-10). Each reply with a usage gives the size of its own request
  * (`RequestSize.of`), and `last` gives the size of the last one: the call of the step, also after a second model call
  * of one step. The runner of a work session can run the call on another thread, so the values are atomic.
  */
private[harness] final class RequestMeasure(inner: Option[StreamSinkRef]) extends StreamSink:
  private val size  = AtomicReference(Option.empty[RequestSize])
  private val chars = AtomicReference(Option.empty[Long])

  /** The size of the request of the last reply with a usage, or none. */
  def last: Option[RequestSize] = size.get()

  /** The characters of the last request that went out, or none before the first one. */
  def sent: Option[Long] = chars.get()

  override def wrap(model: LanguageModel): LanguageModel =
    inner match
      case Some(sink: StreamSink) => Measured(sink.wrap(model))
      case _                      => Measured(model)

  /** `context` with this measure as its stream sink. */
  def around(context: RuntimeContext): RuntimeContext =
    context.withServices(context.services.copy(streamSink = Some(this)))

  /** `delegate`, with the characters of each request and the size of the request of each reply with a usage. The
    * measure does not own the model, so `close` does nothing.
    */
  private final class Measured(val delegate: LanguageModel) extends ForwardingLanguageModel:
    def id: String                                                                    = delegate.id
    def mode: LmMode                                                                  = delegate.mode
    override def close(): Unit                                                        = ()
    def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
      chars.set(Some(RequestSize.chars(request)))
      val result = delegate.call(request)
      result.foreach(_.usage.foreach(usage => size.set(Some(RequestSize.of(request, usage)))))
      result

private[harness] object RequestMeasure:

  /** A measure around the stream sink of `context`, and `context` with the measure. */
  def of(context: RuntimeContext): (RequestMeasure, RuntimeContext) =
    val measure = RequestMeasure(context.streamSink)
    (measure, measure.around(context))
