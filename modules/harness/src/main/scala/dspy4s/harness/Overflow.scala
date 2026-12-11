package dspy4s.harness

import dspy4s.core.contracts.{
  ConfigurationError, ContextWindowExceededError, DspyError, LmAuthError, LmBillingError, LmInvalidRequestError,
  LmNotConfiguredError, LmProviderResponseError, LmRateLimitError, LmServerError, LmStreamAssemblyError, LmTimeoutError,
  LmTransportError, LmUnexpectedError, LmUnsupportedModelError, NotFoundError, ParseError, RuntimeError,
  ValidationError
}

import dspy4s.harness.kernel.OverflowCounts

import java.util.Locale

/** An overflow error of a provider: the provider refused a request because it has more tokens than the context window
  * of the model (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). Only `of` makes a value, from the typed error of the LM layer,
  * before the error becomes a text (the review of 2026-12-09, finding 6). `message` is the text of the error, and
  * `request` is what the error and the measure of the call tell about the refused request (`RefusedRequest`). The
  * journal keeps these facts in the record of the overflow (`Entry.Overflowed`, the live check of 2026-12-09).
  */
final case class Overflow private (message: String, request: RefusedRequest) derives CanEqual:

  /** The counts of the error, or none. */
  def counts: Option[OverflowCounts] =
    request match
      case RefusedRequest.NoCounts               => None
      case RefusedRequest.Counted(counts)        => Some(counts)
      case RefusedRequest.Sized(window, counted) => Some(OverflowCounts(window, counted.tokens))

  /** The context window of the model in tokens, from the counts of the error, or none. */
  def window: Option[Long] = counts.map(_.window)

/** What an overflow error and the measure of its policy call tell about the refused request (CODE_HARNESS_CONTEXT.md,
  * 8.1, rule 8; the decision of 2026-12-10). Each case has each fact that it always has.
  */
enum RefusedRequest derives CanEqual:

  /** The text of the error has no counts. */
  case NoCounts

  /** The text of the error has the counts `counts`, and the measure of the call did not see the request. No path of the
    * harness gives this case now: each model call of a policy call goes through the measure (`RequestMeasure`).
    */
  case Counted(counts: OverflowCounts)

  /** The text of the error has the window `window`, and `request` is the refused request with the tokens that the error
    * counted (`CountedRequest.refused`): its characters and its pieces (CODE_HARNESS_CONTEXT.md, 8.5).
    */
  case Sized(window: Long, request: CountedRequest)

object Overflow:

  /** The overflow of `error`, or none. The refused request is `sent`, or none when the measure of the call did not see
    * it. An overflow is:
    *
    *   - a `ContextWindowExceededError`. The LM layer gives it for the code `context_length_exceeded`, and for the
    *     status 400 with one of its overflow texts (`OpenAiErrors`).
    *   - an `LmInvalidRequestError` with the status 400 or 413 and an overflow word in its text (`isOverflowText`). The
    *     LM layer does not know each text of each provider, for example the texts of Gemini and of Bedrock.
    *
    * No other error is an overflow. An `LmRateLimitError` is never one, also with the words "too many tokens": OpenAI
    * gives them with the status 429 for a limit of the tokens of each minute, and the request was not too long. The
    * match names each class of error, so a new class gives a compile error here.
    */
  def of(error: DspyError, sent: Option[SentRequest]): Option[Overflow] =
    def overflow(message: String): Overflow = Overflow(message, refused(counts(message), sent))
    error match
      case exceeded: ContextWindowExceededError => Some(overflow(exceeded.message))
      case invalid: LmInvalidRequestError       =>
        Option.when(invalid.details.status.exists(Statuses.contains) && isOverflowText(invalid.message))(
          overflow(invalid.message)
        )
      case _: LmRateLimitError => None
      case _: (LmAuthError | LmBillingError | LmUnsupportedModelError | LmTimeoutError | LmServerError |
            LmProviderResponseError) => None
      case _: (LmTransportError | LmNotConfiguredError | LmUnexpectedError | LmStreamAssemblyError) => None
      case _: (ConfigurationError | ValidationError | NotFoundError | ParseError | RuntimeError)    => None

  /** The facts of a refused request `sent` with the counts `counts`. */
  private def refused(counts: Option[OverflowCounts], sent: Option[SentRequest]): RefusedRequest =
    (counts, sent) match
      case (None, _)                => RefusedRequest.NoCounts
      case (Some(c), None)          => RefusedRequest.Counted(c)
      case (Some(c), Some(request)) => RefusedRequest.Sized(c.window, CountedRequest.refused(request, c))

  /** The statuses of an invalid request that can be an overflow: 400 (a bad request) and 413 (a request too large). */
  private val Statuses = Set(400, 413)

  /** The words of the overflow texts of the providers, in lower case. */
  private val Words = Vector(
    "context_length_exceeded",
    "maximum context length",
    "context length",
    "context window",
    "prompt is too long",
    "too many tokens",
    "input is too long",
    "reduce the length",
    "maximum number of tokens"
  )

  /** True when `text` has an overflow word. The lower case uses `Locale.ROOT`, so the default locale does not change
    * it: in tr-TR, the lower case of "I" is a dotless i.
    */
  private def isOverflowText(text: String): Boolean =
    val lower = text.toLowerCase(Locale.ROOT)
    Words.exists(lower.contains)

  /** The counts of OpenAI: the first two numbers with the word "tokens" after them. */
  private val Tokens = """(\d[\d,]*)\s+tokens""".r

  /** The counts of Gemini: the tokens of the request, then the limit. */
  private val InputCount =
    """(?i)input token count \((\d[\d,]*)\) exceeds the maximum number of tokens allowed \((\d[\d,]*)\)""".r

  /** The limit of the window and the tokens of the request in the text of an overflow error, or none when the limit is
    * not a number from 1 to below the tokens of the request. The texts with counts:
    *
    *   - OpenAI: "maximum context length is 65536 tokens. However, you requested 70000 tokens". The first number is the
    *     limit.
    *   - Gemini: "The input token count (1200000) exceeds the maximum number of tokens allowed (1048576)". The second
    *     number is the limit.
    */
  private[harness] def counts(text: String): Option[OverflowCounts] =
    def number(digits: String): Option[Long] = digits.replace(",", "").toLongOption
    val gemini                               = InputCount.findFirstMatchIn(text).flatMap { found =>
      number(found.group(2)).zip(number(found.group(1)))
    }
    val openAi = Tokens.findAllMatchIn(text).flatMap(found => number(found.group(1))).toVector match
      case limit +: sent +: _ => Some(limit -> sent)
      case _                  => None
    def valid(found: (Long, Long)): Boolean = 0 < found._1 && found._1 < found._2
    gemini.filter(valid).orElse(openAi.filter(valid)).map(OverflowCounts(_, _))
