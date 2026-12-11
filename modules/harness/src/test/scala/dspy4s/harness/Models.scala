package dspy4s.harness

import dspy4s.adapters.ChatAdapter
import dspy4s.core.contracts.{
  ContextWindowExceededError, DspyError, DynamicValues, LmUsage, RuntimeContext, RuntimeError
}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.lm.contracts.{LanguageModel, LmChunk, LmMode, LmOutput, LmRequest, LmResponse, StreamingLanguageModel}
import dspy4s.signatures.Signature
import zio.blocks.schema.{DynamicValue, PrimitiveValue, Schema}

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ArrayBuffer

/** The input of the task of the tests. */
final case class Question(question: String) derives Schema

/** The output of the task of the tests. */
final case class Answer(answer: String) derives Schema

/** A model that gives its replies in order. With no reply left, the call fails. */
final class ScriptLm(replies: String*) extends LanguageModel:
  override val id: String              = "scripted"
  override val mode: LmMode            = LmMode.Chat
  val requests: ArrayBuffer[LmRequest] = ArrayBuffer.empty

  override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    requests += request: Unit
    replies
      .lift(requests.size - 1)
      .toRight(RuntimeError("scripted", "the script has no more replies"))
      .map(text => LmResponse(outputs = Vector(LmOutput(text = text))))

/** A model with native reasoning: each reply has the reasoning `thought`, apart from its text. */
final class ThinkingLm(thought: String, replies: String*) extends LanguageModel:
  override val id: String                 = "thinking"
  override val mode: LmMode               = LmMode.Chat
  override def supportsReasoning: Boolean = true
  val requests: ArrayBuffer[LmRequest]    = ArrayBuffer.empty

  override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    requests += request: Unit
    replies
      .lift(requests.size - 1)
      .toRight(RuntimeError("thinking", "the script has no more replies"))
      .map(text => LmResponse(outputs = Vector(LmOutput(text = text, reasoning = thought))))

/** A model whose reply is a function of the text of its request, not of the order of the calls. So calls at the same
  * time get the right replies (6). `pause` gives the milliseconds that a call waits before its reply, and `most` counts
  * the most calls that ran at the same time. A `Left` reply is a failed call, with the error that `failure` makes of
  * its text: a `RuntimeError` by default, or a typed error of a provider, for example a `ContextWindowExceededError`.
  * `usage` gives the usage of a reply.
  */
final class RequestLm(
    reply  : String => Either[String, String],
    pause  : String => Long            = _ => 0L,
    usage  : String => Option[LmUsage] = _ => None,
    finish : String => Option[String]  = _ => None,
    failure: String => DspyError       = message => RuntimeError("request", message),
    images : Boolean                   = false
) extends LanguageModel:
  override val id: String                        = "request"
  override def supportsImageInput: Boolean       = images
  override val mode: LmMode                      = LmMode.Chat
  val requests: ConcurrentLinkedQueue[LmRequest] = ConcurrentLinkedQueue()
  val most: AtomicInteger                        = AtomicInteger(0)
  private val running                            = AtomicInteger(0)

  override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    requests.add(request): Unit
    most.accumulateAndGet(running.incrementAndGet(), math.max): Unit
    try
      val text = request.messages.flatMap(_.text).mkString("\n")
      Thread.sleep(pause(text))
      reply(text).left.map(failure)
        .map { t =>
          val metadata = finish(text).fold(DynamicValue.Record.empty)(reason =>
            DynamicValues.recordFromEntries(Vector("finish_reason" ->
              DynamicValue.Primitive(PrimitiveValue.String(reason))))
          )
          LmResponse(outputs = Vector(LmOutput(text = t, metadata = metadata)), usage = usage(text))
        }
    finally running.decrementAndGet(): Unit

/** A model that streams (CLI_SCREEN.md, 13). The reply of a call is `reply` of the text of its request, as in
  * `RequestLm`. A stream gives the native reasoning `thought` first in one chunk, if any, then the reply in parts of
  * `size` characters, and the last part has the finish reason. `gate(i)` runs before the chunk `i` of a stream, from 0,
  * so a law can see the state after each chunk or hold a stream. A `call` gives the whole reply, and `calls` counts the
  * calls and the streams. The last chunk of a stream has the usage `usage` and the finish reason `finish`.
  */
final class StreamLm(
    reply  : String => Either[String, String],
    thought: String          = "",
    size   : Int             = 7,
    gate   : Int => Unit     = _ => (),
    usage  : Option[LmUsage] = None,
    finish : String          = "stop"
) extends StreamingLanguageModel:
  override val id: String                 = "streaming"
  override val mode: LmMode               = LmMode.Chat
  override def supportsReasoning: Boolean = thought.nonEmpty
  val calls: AtomicInteger                = AtomicInteger(0)
  val streams: AtomicInteger              = AtomicInteger(0)

  override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    calls.incrementAndGet(): Unit
    reply(StreamLm.textOf(request)).left.map(RuntimeError("streaming", _))
      .map(text => LmResponse(outputs = Vector(LmOutput(text = text, reasoning = thought))))

  override def stream(request: LmRequest)(using RuntimeContext): Iterator[LmChunk] =
    streams.incrementAndGet(): Unit
    reply(StreamLm.textOf(request)) match
      case Left(error) => Iterator.single(LmChunk.failure(RuntimeError("streaming", error)))
      case Right(text) =>
        val parts  = text.grouped(size).toVector
        val last   = parts.size - 1
        val chunks = Option.when(thought.nonEmpty)(LmChunk(reasoning = thought)).toVector ++
          (if parts.isEmpty then Vector(LmChunk(finishReason = Some(finish), usage = usage))
           else
             parts.zipWithIndex.map((part, i) =>
               LmChunk(text = part, finishReason = Option.when(i == last)(finish), usage = usage.filter(_ => i == last))
             ))
        chunks.iterator.zipWithIndex.map { (chunk, i) =>
          gate(i)
          chunk
        }

object StreamLm:

  /** The text of the messages of `request`. */
  def textOf(request: LmRequest): String = request.messages.flatMap(_.text).mkString("\n")

/** A model whose usage has one prompt token for each `charsPerToken` characters of the text of the messages of its
  * request, as a provider counts each message of a request (CODE_HARNESS_CONTEXT.md, 8.1, rule 1). Each reply is
  * `reply`. A `call` gives the reply, and a stream gives it in one chunk with the usage. `calls` and `streams` count
  * them, so a law knows which path a call took. `sent` keeps the characters of each request, in order. With `window`,
  * the model refuses a request of more tokens than the window, as a provider does. The error is a
  * `ContextWindowExceededError` with the counts of OpenAI (`CountingLm.refusal`).
  */
final class CountingLm(reply: String, charsPerToken: Long, window: Option[Long] = None)
    extends StreamingLanguageModel:
  override val id: String               = "counting"
  override val mode: LmMode             = LmMode.Chat
  val calls: AtomicInteger              = AtomicInteger(0)
  val streams: AtomicInteger            = AtomicInteger(0)
  val sent: ConcurrentLinkedQueue[Long] = ConcurrentLinkedQueue()

  /** The prompt tokens of `request`. */
  private def tokens(request: LmRequest): Long = CountingLm.chars(request) / charsPerToken

  /** The usage of a reply to `request`. */
  private def usage(request: LmRequest): LmUsage = LmUsage(promptTokens = tokens(request), completionTokens = 1L)

  /** The overflow error of `request`, when it has more tokens than the window. */
  private def refused(request: LmRequest): Option[DspyError] =
    sent.add(CountingLm.chars(request)): Unit
    window.filter(tokens(request) > _).map(w => ContextWindowExceededError(CountingLm.refusal(w, tokens(request))))

  override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    calls.incrementAndGet(): Unit
    refused(request).toLeft(LmResponse(outputs = Vector(LmOutput(text = reply)), usage = Some(usage(request))))

  override def stream(request: LmRequest)(using RuntimeContext): Iterator[LmChunk] =
    streams.incrementAndGet(): Unit
    refused(request).fold(
      Iterator.single(LmChunk(text = reply, finishReason = Some("stop"), usage = Some(usage(request))))
    )(error => Iterator.single(LmChunk.failure(error)))

object CountingLm:

  /** The characters of the text of each message of `request`. The laws count them here, and not with
    * `RequestSize.chars`, so a fault of the measure does not change the counts of the fake model too.
    */
  def chars(request: LmRequest): Long = request.messages.flatMap(_.text).map(_.length.toLong).sum

  /** The text of OpenAI for a request of `requested` tokens and a window of `window` tokens. */
  def refusal(window: Long, requested: Long): String =
    s"This model's maximum context length is $window tokens. However, you requested $requested tokens."

/** The helpers of the tests that call a model. */
object Models:

  /** The signature of the task of the tests. */
  val signature: Signature[Question, Answer] = Signature.derived[Question, Answer]("qa", "Answer the question.")

  /** A reply of the policy leaf in the format of the chat adapter, with the reasoning field of a model with no native
    * reasoning. A reply with no code has no code field.
    */
  def policy(text: String, code: Option[String], reasoning: String = "a fake thought"): String =
    val field = code.fold("")(c => s"[[ ## code ## ]]\n$c\n\n")
    s"[[ ## reasoning ## ]]\n$reasoning\n\n[[ ## text ## ]]\n$text\n\n$field[[ ## completed ## ]]"

  /** A reply of the policy leaf of a model with native reasoning: the prompt has no reasoning field (9). */
  def thinking(text: String, code: Option[String]): String =
    val field = code.fold("")(c => s"[[ ## code ## ]]\n$c\n\n")
    s"[[ ## text ## ]]\n$text\n\n$field[[ ## completed ## ]]"

  /** A reply of the finisher leaf for `Answer`. */
  def answer(value: String): String = s"[[ ## answer ## ]]\n$value\n\n[[ ## completed ## ]]"

  /** Runs `body` with `model` and the chat adapter. */
  def withModel[A](model: LanguageModel)(body: RuntimeContext ?=> A): A =
    RuntimeEnvironment.withSettings(RuntimeContext(lm = Some(model), adapter = Some(ChatAdapter()))) {
      body(using RuntimeEnvironment.current)
    }
