package dspy4s.harness

import dspy4s.core.contracts.LmUsage
import dspy4s.harness.kernel.OverflowCounts
import dspy4s.lm.contracts.{LmRequest, MessageRole}
import zio.blocks.schema.DynamicValue

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** The size of one policy request (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8): the characters of the text of each
  * message of the request, and its prompt tokens. `of` takes the two numbers from one model call: the request and the
  * usage of the reply to it. `CountedRequest.size` takes them from one counted request: a request with the usage of its
  * reply, or a refused request with the requested tokens of the counts of its overflow error. So a ratio never mixes
  * the characters of one request with the tokens of another (the live check of 2026-12-09, the decision of 2026-12-10).
  * The harness makes a value only with `of` and `CountedRequest.size`; its laws also make one from two numbers.
  */
final case class RequestSize private[harness] (chars: Long, tokens: Long) derives CanEqual

object RequestSize:

  /** The most characters of a request that count as one token: the rule of 4 characters of 8.1. The estimate keeps each
    * ratio at or below it (`TokenEstimate.Max`), and so do the counts of the pieces (`PieceTokens.learned`).
    */
  val MaxCharsPerToken: Double = 4.0

  /** The size of `request`, with the prompt tokens of `usage`, the usage of the reply to it. */
  def of(request: LmRequest, usage: LmUsage): RequestSize = RequestSize(chars(request), usage.promptTokens)

  /** The characters of the text of each message of `request`: the numerator of each ratio of the estimate. */
  def chars(request: LmRequest): Long = request.messages.flatMap(_.text).map(_.length.toLong).sum

/** The key of a piece of a policy request (CODE_HARNESS_CONTEXT.md, 8.5): the model, the characters of the text of the
  * piece, and the SHA-256 digest of that text. The key holds the model, so a count of one model never applies to
  * another model (invariant I1). A new tokenizer comes with a new model name, so it gets new keys (assumption A2). Only
  * `of` and `stored` make a key.
  */
final case class PieceKey private (model: String, chars: Int, digest: String) derives CanEqual

object PieceKey:

  /** The fewest characters of a piece. A shorter text counts at the ratio of rule 1, with the frames of the fields. */
  val MinChars = 200

  /** The key of the text `text` for the model `model`. */
  def of(model: String, text: String): PieceKey =
    val digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)).map(b => f"$b%02x").mkString
    PieceKey(model, text.length, digest)

  /** The key of a stored row, or the reason that the row is not a key: a text below `MinChars`, or a digest that is not
    * 64 hexadecimal digits (the parse of a row of the session file).
    */
  def stored(model: String, chars: Int, digest: String): Either[String, PieceKey] =
    if chars < MinChars then Left(s"a piece of $chars characters is below $MinChars")
    else if !digest.matches("[0-9a-f]{64}") then Left(s"the digest $digest is not a SHA-256 digest")
    else Right(PieceKey(model, chars, digest))

/** The pieces of a policy request (CODE_HARNESS_CONTEXT.md, 8.5, choice C1): each text of a field of the request with
  * at least `PieceKey.MinChars` characters, and the text of the system message. A field of a record of the history is a
  * piece, and so is a field of the current request. The output of a cell is first the field `observation` of the
  * current request, and later a field of a record of the history.
  *
  * The harness takes the texts of the fields from the input of the policy, not from the text of the request. So the
  * tail finds the same keys in the records of a turn (`TokenMeasure`), with no copy of the format of the adapter. The
  * text of the request holds the text of each field as it is, so the characters of the pieces are a part of the
  * characters of the request.
  */
object Piece:

  /** The texts of the fields of `input`: the memory, the request of the person, the status, the observation, and each
    * text of each record of the history. The task and the API reference go in the system message.
    */
  def texts(input: PolicyInput[?]): Vector[String] =
    Vector(input.memory, input.userRequest, input.status, input.observation) ++
      input.history.messages.flatMap(Projection.texts)

  /** The keys of the texts of `texts` with at least `PieceKey.MinChars` characters, for the model `model`, in their
    * order. A text that comes two times gives its key two times.
    */
  def keys(model: String, texts: Vector[String]): Vector[PieceKey] =
    texts.filter(_.length >= PieceKey.MinChars).map(PieceKey.of(model, _))

/** The text of one policy request that went out (CODE_HARNESS_CONTEXT.md, 8.5): its pieces, the piece of its system
  * message, and the characters of the text of each message (`RequestSize.chars`). Each piece is a part of the text of
  * the request, so the characters of the pieces are at most the characters of the request. The harness makes a value
  * only with `of`; its laws also make one from the parts.
  */
final case class SentRequest private[harness] (pieces: Vector[PieceKey], system: Option[PieceKey], chars: Long)
    derives CanEqual:

  /** The characters of the request that are not in a piece: the frames of the fields, the short fields and the other
    * text. At least 0.
    */
  def rest: Long = (chars - pieces.map(_.chars.toLong).sum).max(0L)

object SentRequest:

  /** The request `request` to the model `model`, with the texts of the fields of its input `texts` (`Piece.texts`). The
    * text of each system message is a piece too, and the first one is the system piece.
    */
  def of(model: String, texts: Vector[String], request: LmRequest): SentRequest =
    val systemTexts = request.messages.filter(_.role == MessageRole.System).flatMap(_.text)
    val system      = Piece.keys(model, systemTexts)
    SentRequest(system ++ Piece.keys(model, texts), system.headOption, RequestSize.chars(request))

/** A request with a count of its tokens (CODE_HARNESS_CONTEXT.md, 8.5, invariant I4): the input of an update of the
  * counts of the pieces. Only a usage and the counts of an overflow error make a value. A call that failed with no
  * counts teaches nothing.
  */
final case class CountedRequest private (sent: SentRequest, tokens: Long) derives CanEqual:

  /** The size of the request, for the ratio of rule 1. */
  def size: RequestSize = RequestSize(sent.chars, tokens)

object CountedRequest:

  /** The request `sent` with the prompt tokens of `usage`, the usage of the reply to it. */
  def of(sent: SentRequest, usage: LmUsage): CountedRequest = CountedRequest(sent, usage.promptTokens)

  /** The refused request `sent` with the requested tokens of `counts`, the counts of its overflow error. These tokens
    * can hold the tokens of the reply too ("N in the messages, M in the completion"). Then the counts of the new pieces
    * are too high, and the tail is smaller.
    */
  def refused(sent: SentRequest, counts: OverflowCounts): CountedRequest = CountedRequest(sent, counts.requested)

/** The counts of the tokens of the pieces of the requests of one model (CODE_HARNESS_CONTEXT.md, 8.5, layer 1). An
  * immutable value with no operation that changes a count: `withNew` adds only the keys that it does not have
  * (invariant I2). Each count is at least 1. Only `empty`, `stored` and `withNew` make a value.
  */
final case class PieceTokens private (counts: Map[PieceKey, Long]) derives CanEqual:

  /** The count of `key`, or none. */
  def get(key: PieceKey): Option[Long] = counts.get(key)

  /** The number of the counts. */
  def size: Int = counts.size

  /** The characters of each key with a count, so a text of another length needs no digest. */
  lazy val lengths: Set[Int] = counts.keySet.map(_.chars)

  /** This value with each count of `added` whose key has no count here. A key that has a count keeps it (I2). */
  def withNew(added: Map[PieceKey, Long]): PieceTokens =
    PieceTokens(counts ++ added.filter((key, tokens) => tokens >= 1 && !counts.contains(key)))

  /** The counts of this value whose key `older` does not have. */
  def newerThan(older: PieceTokens): Map[PieceKey, Long] = counts.filterNot((key, _) => older.counts.contains(key))

  /** The counts that `request` teaches: a count for each piece of the request with no count here (8.5, layer 1).
    *
    *   - The new tokens of the request are its tokens minus the counts of its known pieces. The new text is its unknown
    *     pieces and its rest (`SentRequest.rest`). The new pieces and the rest share the new tokens by their
    *     characters, so each new piece gets the ratio of the new text.
    *   - The ratio of the new text is at most `RequestSize.MaxCharsPerToken` characters for each token, as the ratio of
    *     rule 1. So a count is at least the characters of its piece divided by `MaxCharsPerToken`, and it is at least 1.
    *     A request with a lower ratio gives the new pieces and the rest at most the new tokens (invariant I3).
    *   - A request with no new piece, no new tokens or no new text teaches nothing. A request whose known counts take
    *     each of its tokens tells that assumption A1 is false for it, and it teaches nothing too.
    *
    * A text that comes two times in the request counts two times, and each time gets the same count.
    */
  def learned(request: CountedRequest): Map[PieceKey, Long] =
    val pieces           = request.sent.pieces
    val (known, unknown) = pieces.partition(counts.contains)
    val left             = request.tokens - known.map(counts).sum
    val newChars         = unknown.map(_.chars.toLong).sum + request.sent.rest
    if unknown.isEmpty || left <= 0 || newChars <= 0 then Map.empty
    else
      val bounded = newChars > RequestSize.MaxCharsPerToken * left
      unknown.distinct.map { key =>
        val tokens =
          if bounded then (key.chars / RequestSize.MaxCharsPerToken).toLong else key.chars.toLong * left / newChars
        key -> tokens.max(1L)
      }.toMap

object PieceTokens:

  /** No counts. */
  val empty: PieceTokens = PieceTokens(Map.empty)

  /** The counts of stored rows, or the reason that a row is not a count: a count below 1 (the parse of the rows of the
    * session file).
    */
  def stored(rows: Vector[(PieceKey, Long)]): Either[String, PieceTokens] =
    rows.find(_._2 < 1).fold(Right(PieceTokens(rows.toMap)))((key, tokens) =>
      Left(s"the piece of ${key.chars} characters has the count $tokens")
    )

/** How the tail counts the tokens of a message of the history (CODE_HARNESS_CONTEXT.md, 8.5, layer 2). A text of a
  * message with a count (`PieceTokens`) counts as that count times `scale`. Each other text counts as its characters at
  * `charsPerToken`, the ratio of rule 1. `scale` is 1 for a whole part, and more after an overflow error with no counts
  * (`TokenEstimate.part`). A measure with no counts gives the characters of a message at the ratio, as the tail did
  * before the counts. Only `ratio` and `of` make a value.
  */
final case class TokenMeasure private (model: String, pieces: PieceTokens, charsPerToken: Double, scale: Double)
    derives CanEqual:

  /** The tokens of the texts of `message` (`Projection.texts`). The frames of the fields are not in the count. */
  def tokens(message: DynamicValue): Double =
    Projection.texts(message).iterator.map { text =>
      known(text).fold(text.length / charsPerToken)(_ * scale)
    }.sum

  /** The characters that the text `text` takes in a budget of characters (CODE_HARNESS_CONTEXT.md, 8.5, D6): the larger
    * of its characters and its tokens at the ratio. A text with no count takes its characters. So texts that take `b`
    * characters of a budget have at most `b` characters, and their counted tokens are at most `b / charsPerToken`, the
    * tokens that the limit of the tail keeps for the budget (`HarnessLimits.tail`).
    */
  def budgetChars(text: String): Int =
    known(text).fold(text.length) { count =>
      text.length.max(math.ceil(count * scale * charsPerToken).min(Int.MaxValue.toDouble).toInt)
    }

  /** The characters that the texts of `message` (`Projection.texts`) take in a budget: the sum of `budgetChars`. */
  def messageChars(message: DynamicValue): Int =
    Projection.texts(message).iterator.map(budgetChars(_).toLong).sum.min(Int.MaxValue.toLong).toInt

  /** The count of the piece `text`, or none. A text whose length no key has needs no digest. */
  private def known(text: String): Option[Long] =
    if text.length < PieceKey.MinChars || !pieces.lengths.contains(text.length) then None
    else pieces.get(PieceKey.of(model, text))

object TokenMeasure:

  /** One token for each character: the measure of a limit in characters. The laws of the tail use it. */
  val PerChar: TokenMeasure = TokenMeasure("", PieceTokens.empty, 1.0, 1.0)

  /** No counts, and `charsPerToken` characters for each token: the measure of a caller with no estimate. */
  def ratio(charsPerToken: Double): TokenMeasure = TokenMeasure("", PieceTokens.empty, charsPerToken, 1.0)

  /** The counts `pieces` of the model `model`, with `charsPerToken` for the other text and `scale` for a count. A
    * measure with no counts counts the same for each model, so it has no model: two such measures with one ratio are
    * equal, and a change of the model alone gives the same limit of the tail.
    */
  def of(model: String, pieces: PieceTokens, charsPerToken: Double, scale: Double): TokenMeasure =
    if pieces.size == 0 then TokenMeasure("", pieces, charsPerToken, 1.0)
    else TokenMeasure(model, pieces, charsPerToken, scale)

/** The count of the system message of the last counted request of a model (CODE_HARNESS_CONTEXT.md, 8.5, layer 2): its
  * characters and its tokens. The limit of the tail takes it in the place of the characters of the system message in
  * `HarnessLimits.FixedChars`.
  */
final case class SystemCount(chars: Int, tokens: Long) derives CanEqual
