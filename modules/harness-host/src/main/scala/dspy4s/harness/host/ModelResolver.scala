package dspy4s.harness.host

import dspy4s.core.contracts.{
  ClosableIterator, ConfigurationError, DspyError, DynamicValues, LmInvalidRequestError, LmUsage, RuntimeContext,
  TokenCategory
}
import dspy4s.harness.Journal
import dspy4s.harness.kernel.{Entry, ModelChoice, ReasoningProof, ReasoningSign}
import dspy4s.harness.kernel.Moves.recordProof
import dspy4s.lm.contracts.*
import dspy4s.lm.providers.{HttpTransport, OpenAiClient, OpenAiLanguageModel}
import zio.blocks.schema.DynamicValue

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal

/** A model of the provider files, with the entry of its pair (docs/code-harness/PROVIDERS.md, 10, item 4). */
final case class ResolvedModel(pair: ModelPair, entry: ModelEntry, model: LanguageModel):

  /** The option bag of each summary of the memory with this model (`ModelCatalog.summaryOptions`). */
  def summaryOptions: DynamicValue.Record =
    DynamicValues.recordFromEntries(
      ModelCatalog.summaryOptions(entry).toVector.sortBy(_._1).map((k, v) => k -> v.toDynamicValue)
    )

/** The resolver of the model of a session (PROVIDERS.md, 10, item 4): from a `ModelChoice` to the `LanguageModel` of
  * its provider, with the URL, the key and the headers of the provider file of now (rule 5).
  *
  * The resolver keeps the catalog of the files and the model of each pair. It reads the files again when the stamp of a
  * file of the store changes (`ProviderStore.stamps`), or when a file comes or goes. So a new key applies to the next
  * call, and two clients of the same home folder see each change. `env` gives the variables of `keyEnv` and
  * `headersEnv`.
  */
final class ModelResolver(
    store    : ProviderStore,
    env      : Map[String, String],
    transport: () => HttpTransport = () => HttpTransport.jdk()
):

  private final case class Known(
      stamps : Map[String, String],
      catalog: ModelCatalog,
      models : Map[ModelPair, ResolvedModel]
  )

  private val known = AtomicReference(Known(Map.empty, ModelCatalog(), Map.empty))

  /** The catalog of the files now, with no problem files. */
  def catalog: ModelCatalog = fresh().catalog

  /** The model of `choice`, or the error of rule 6 (a provider that is gone) or of rule 10 (no model). A disabled
    * provider or model still gives its model (rule 2).
    */
  def of(choice: ModelChoice): Either[String, ResolvedModel] =
    val now = fresh()
    now.catalog.pairOf(choice).flatMap { pair =>
      now.models.get(pair) match
        case Some(model) => Right(model)
        case None        =>
          for
            (file, entry) <- now.catalog.resolve(pair)
            connection    <- ModelCatalog.connection(pair.provider, file, env)
          yield
            val model = ResolvedModel(pair, entry, modelOf(pair, entry, connection))
            known.updateAndGet(k =>
              if k.stamps == now.stamps then k.copy(models = k.models.updated(pair, model)) else k
            ): Unit
            model
    }

  /** The context window of the model of `choice` in tokens, when the files give it: the `window` of its entry, else the
    * window of its line in the list of the provider. A client shows the same number (CLI_SCREEN.md, 14.4). None for a
    * choice that does not resolve, and for a model with no known window.
    */
  def window(choice: ModelChoice): Option[Long] =
    val now = fresh().catalog
    now.pairOf(choice).toOption.flatMap { pair =>
      now.entry(pair).flatMap(_.window).orElse(now.listedOf(pair).flatMap(_.window))
    }

  /** Writes `true` in the entry of `pair` with no `nativeReasoning` field, after a reply that proved native reasoning
    * (`ProviderStore.fillNative`, rule 12). The write changes the stamp of the file, so the next call reads it.
    */
  def fillNative(pair: ModelPair): Either[String, NativeFill] = store.fillNative(pair)

  /** The provider file of `provider` as a person types its path (`ProviderStore.shownPath`). */
  def fileOf(provider: String): String = store.shownPath(provider)

  /** The secrets of each provider: its key and the value of each header, for the mask of the client (PROVIDERS.md, 8).
    */
  def secrets: Vector[(String, String)] =
    val catalog = fresh().catalog
    catalog.names.flatMap { name =>
      ModelCatalog.connection(name, catalog.providers(name), env).toOption.toVector.flatMap { c =>
        c.key.map(k => s"provider $name key" -> k).toVector ++
          c.headers.toVector.sortBy(_._1).map((h, v) => s"provider $name header $h" -> v)
      }
    }

  private def modelOf(pair: ModelPair, entry: ModelEntry, connection: ProviderConnection): LanguageModel =
    val client = OpenAiClient(connection.key.getOrElse(""), connection.url, transport(), headers = connection.headers)
    val model  = OpenAiLanguageModel(pair.model, client = client)
    // The entry wins over the capabilities of the address: `nativeReasoning: true` and `images` (choice 24).
    val known  = LmCapabilities.forBaseUrl(client.baseUrl)
    val stated =
      known.copy(reasoning = known.reasoning || entry.native, imageInput = entry.images.getOrElse(known.imageInput))
    if stated == known then model else model.copy(capabilities = Some(stated))

  /** The catalog and the models of the files of now. A change of the stamps reads the files again. */
  private def fresh(): Known =
    val stamps = store.stamps
    val last   = known.get
    if last.stamps == stamps && stamps.nonEmpty then last
    else
      val reread = Known(stamps, store.read()._1, Map.empty)
      known.set(reread)
      reread

object ModelResolver:

  /** The error text of a model call with no model, as a `DspyError`, so the policy call fails with it. */
  def failure(error: String): DspyError = ConfigurationError(error)

/** The model of the context of an activation (PROVIDERS.md, 10, item 5): each call goes to the model of the choice of
  * the session at the time of the call (`choice`), so `/model` applies to the next call (rule 7). The policy, the goal
  * check, `llmQuery`, the summaries of the memory and the builder all take the model of the context, so each one
  * follows the choice.
  *
  * A call resolves the choice once, and the request gets the id of that model, so a change of the choice during the
  * call does not send the id of one model to the endpoint of another. A choice that does not resolve fails the call
  * with the error of the resolver.
  *
  * Each reply of a call or of a stream can prove native reasoning (PROVIDERS.md, rules 12 and 13, `signOf`). After such
  * a reply, an entry with no `nativeReasoning` field gets `true` in its file (`ModelResolver.fillNative`), so the next
  * call of each session uses native reasoning. The call that gave the proof keeps its plan: the adapter fixed its
  * prompt form and its effort before the call. The proof never changes the result of the call.
  *
  * `journal` is the journal of the session (15.2). It records `ReasoningProved` for the write of the client, and for an
  * entry that says `false`. The entry for a `false` comes one time for each pair in a session: also a new activation of
  * the session reads the log, and records none when the log has one.
  */
final class SessionModel(choice: () => ModelChoice, resolver: ModelResolver, journal: Option[Journal] = None)
    extends StreamingLanguageModel:
  import SessionModel.*

  /** The pairs whose `false` this activation told, or found in the log. A later proof of such a pair does no IO. */
  private val told = ConcurrentHashMap.newKeySet[ModelPair]()

  private def resolved: Either[String, ResolvedModel] = resolver.of(choice())
  private def current: Either[String, LanguageModel]  = resolved.map(_.model)

  def id: String   = current.fold(_ => choice().model, _.id)
  def mode: LmMode = current.fold(_ => LmMode.Chat, _.mode)

  override def supportsFunctionCalling: Boolean    = current.exists(_.supportsFunctionCalling)
  override def supportsResponseSchema: Boolean     = current.exists(_.supportsResponseSchema)
  override def supportsReasoning: Boolean          = current.exists(_.supportsReasoning)
  override def supportsImageInput: Boolean         = current.exists(_.supportsImageInput)
  override def supportsDecisionRequests: Boolean   = current.exists(_.supportsDecisionRequests)
  override def defaultOptions: DynamicValue.Record = current.fold(_ => DynamicValue.Record.empty, _.defaultOptions)
  override def cacheIdentity: DynamicValue.Record  = current.fold(_ => DynamicValue.Record.empty, _.cacheIdentity)

  def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    resolved match
      case Left(error)  => Left(ModelResolver.failure(error))
      case Right(model) =>
        val lm = model.model
        lm.call(request.copy(model = lm.id)).left.map(refused(model, _)).map { response =>
          signOf(response).foreach(proved(model, _))
          response
        }

  def stream(request: LmRequest)(using RuntimeContext): Iterator[LmChunk] =
    resolved match
      case Left(error)  => Iterator.single(LmChunk.failure(ModelResolver.failure(error)))
      case Right(model) => model.model match
          case lm: StreamingLanguageModel =>
            Watched(lm.stream(request.copy(model = lm.id)), proved(model, _), refused(model, _))
          case lm => Iterator.single(LmChunk.failure(ModelResolver.failure(s"the model ${lm.id} cannot stream")))

  override def streamsToListener(predictName: String, outputFields: Vector[String]): Boolean =
    current match
      case Right(lm: StreamingLanguageModel) => lm.streamsToListener(predictName, outputFields)
      case _                                 => false

  /** `error` of a call of `model`, with the hint of a refused effort (PROVIDERS.md, 15.2) when the entry says `true`
    * and `error` is an HTTP 400 that names the reasoning (`namesReasoning`). The hint names the entry and its file, so
    * the person can write `false` there. The client does not change the file, because each provider writes this error
    * in other words. Other errors do not change.
    */
  private def refused(model: ResolvedModel, error: DspyError): DspyError =
    error match
      case e: LmInvalidRequestError if model.entry.native && namesReasoning(e) =>
        e.copy(message = s"${e.message} ${refusedHint(model.pair, resolver.fileOf(model.pair.provider))}")
      case other => other

  /** A reply of `model` gave the sign `sign` of native reasoning. An entry with no field gets the write of rule 12
    * (`ModelResolver.fillNative`), and the journal records it. An entry that says `false` gets no write, and the
    * journal records it one time in the session (rule 13). An entry that says `true` needs nothing. An exception of
    * this step does not reach the call.
    */
  private def proved(model: ResolvedModel, sign: ReasoningSign): Unit =
    try
      model.entry.nativeReasoning match
        case Some(true)  => ()
        case Some(false) => tell(model.pair, sign)
        case None        => resolver.fillNative(model.pair) match
            case Right(NativeFill.Filled)    => record(model.pair, sign, wrote = true)
            case Right(NativeFill.SaysFalse) => tell(model.pair, sign)
            case _                           => ()
    catch case NonFatal(_) => ()

  /** Records the `false` of `pair` when this activation did not tell it, and the log of the session has no such entry.
    */
  private def tell(pair: ModelPair, sign: ReasoningSign): Unit =
    if told.add(pair) then
      journal.filterNot(_.log.exists(logged => toldIn(logged.entry, pair))).foreach(_ =>
        record(pair, sign, wrote = false)
      )

  /** Commits `ReasoningProved` in the journal of the session, when the session is open. */
  private def record(pair: ModelPair, sign: ReasoningSign, wrote: Boolean): Unit =
    journal.foreach { j =>
      val proof = ReasoningProof(pair.provider, pair.model, sign, resolver.fileOf(pair.provider), wrote)
      j.state.asOpen.foreach(open => j.commit(open.recordProof(proof)): Unit)
    }

object SessionModel:

  /** The sign of native reasoning of `response` (PROVIDERS.md, 15.2): its reasoning tokens when they are more than 0,
    * else a reasoning text of one of its outputs that is not blank, else none. A reply with no reasoning proves
    * nothing.
    */
  def signOf(response: LmResponse): Option[ReasoningSign] =
    signOf(response.usage, response.outputs.exists(output => hasText(output.reasoning)))

  /** The sign of a reply with the usage `usage`, and with a reasoning text when `text` is true. */
  def signOf(usage: Option[LmUsage], text: Boolean): Option[ReasoningSign] =
    usage.flatMap(_.extras.get(TokenCategory.Reasoning)).filter(_ > 0).map(ReasoningSign.Tokens(_))
      .orElse(Option.when(text)(ReasoningSign.Text))

  /** True when `text` holds a character that is not a space or a line end. */
  private[host] def hasText(text: String): Boolean = text.exists(!_.isWhitespace)

  /** The hint of a refused effort for the entry `pair` in the provider file `file` (PROVIDERS.md, 15.2). */
  def refusedHint(pair: ModelPair, file: String): String =
    s"""The entry ${pair.fullName} in $file says "nativeReasoning": true. If the model does not take an effort, set it """ +
      "to false there."

  /** True when `error` is an HTTP 400 whose message or provider code names the reasoning, with no regard to case. The
    * message holds the message of the provider, or a part of the body when the provider gave no message
    * (`OpenAiErrors.fromResponse`), and `reasoning` is a part of `reasoning_effort`.
    */
  private def namesReasoning(error: LmInvalidRequestError): Boolean =
    error.details.status.contains(400) &&
      (error.message +: error.details.providerCode.toVector).exists(_.toLowerCase(Locale.ROOT).contains("reasoning"))

  /** True when `entry` tells that the file says `false` for `pair`. */
  private def toldIn(entry: Entry, pair: ModelPair): Boolean =
    entry match
      case Entry.ReasoningProved(p) => !p.wrote && p.provider == pair.provider && p.model == pair.model
      case _                        => false

/** The chunks of a stream, as they come. At the end of the stream, or at its close, `proved` gets the sign of native
  * reasoning of the stream, one time: the chunks with a reasoning text, and the usage of the last chunk with a usage.
  * The error of a chunk goes through `refused`.
  */
private final class Watched(
    chunks : Iterator[LmChunk],
    proved : ReasoningSign => Unit,
    refused: DspyError => DspyError
) extends ClosableIterator[LmChunk]:
  import SessionModel.{hasText, signOf}

  private var text  = false
  private var usage = Option.empty[LmUsage]
  private var ended = false

  override def hasNext: Boolean =
    val more = chunks.hasNext
    if !more then end()
    more

  override def next(): LmChunk =
    val chunk = chunks.next()
    if hasText(chunk.reasoning) then text = true
    chunk.usage.foreach(u => usage = Some(u))
    chunk.error.fold(chunk)(e => chunk.copy(error = Some(refused(e))))

  override def close(): Unit =
    end()
    chunks match
      case closable: ClosableIterator[?] => closable.close()
      case _                             => ()

  private def end(): Unit =
    if !ended then
      ended = true
      signOf(usage, text).foreach(proved)
