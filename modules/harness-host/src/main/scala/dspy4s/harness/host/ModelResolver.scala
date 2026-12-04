package dspy4s.harness.host

import dspy4s.core.contracts.{ConfigurationError, DspyError, DynamicValues, RuntimeContext}
import dspy4s.harness.kernel.ModelChoice
import dspy4s.lm.contracts.*
import dspy4s.lm.providers.{HttpTransport, OpenAiClient, OpenAiLanguageModel}
import zio.blocks.schema.DynamicValue

import java.util.concurrent.atomic.AtomicReference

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
    if entry.nativeReasoning then model.copy(capabilities = Some(LmCapabilities(reasoning = true))) else model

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
  */
final class SessionModel(choice: () => ModelChoice, resolver: ModelResolver) extends StreamingLanguageModel:

  private def current: Either[String, LanguageModel] = resolver.of(choice()).map(_.model)

  def id: String   = current.fold(_ => choice().model, _.id)
  def mode: LmMode = current.fold(_ => LmMode.Chat, _.mode)

  override def supportsFunctionCalling: Boolean    = current.exists(_.supportsFunctionCalling)
  override def supportsResponseSchema: Boolean     = current.exists(_.supportsResponseSchema)
  override def supportsReasoning: Boolean          = current.exists(_.supportsReasoning)
  override def supportsDecisionRequests: Boolean   = current.exists(_.supportsDecisionRequests)
  override def defaultOptions: DynamicValue.Record = current.fold(_ => DynamicValue.Record.empty, _.defaultOptions)
  override def cacheIdentity: DynamicValue.Record  = current.fold(_ => DynamicValue.Record.empty, _.cacheIdentity)

  def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    current match
      case Left(error) => Left(ModelResolver.failure(error))
      case Right(lm)   => lm.call(request.copy(model = lm.id))

  def stream(request: LmRequest)(using RuntimeContext): Iterator[LmChunk] =
    current match
      case Left(error)                       => Iterator.single(LmChunk.failure(ModelResolver.failure(error)))
      case Right(lm: StreamingLanguageModel) => lm.stream(request.copy(model = lm.id))
      case Right(lm)                         => Iterator.single(LmChunk.failure(ModelResolver.failure(s"the model ${lm.id} cannot stream")))

  override def streamsToListener(predictName: String, outputFields: Vector[String]): Boolean =
    current match
      case Right(lm: StreamingLanguageModel) => lm.streamsToListener(predictName, outputFields)
      case _                                 => false
