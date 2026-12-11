package dspy4s.harness.host

import dspy4s.harness.kernel.ModelChoice
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json

import java.net.URI
import scala.util.Try

/** A model entry of a provider file (docs/code-harness/PROVIDERS.md, 4.1): the flag `enabled`, and the settings of the
  * model. `options` is the option bag of a new session with this model, `summaryOptions` the option bag of each summary
  * of the memory, and `window` the context window in tokens, which wins over the endpoint.
  *
  * `nativeReasoning` tells whether the model reasons on its own (rules 11 to 13). `None` is no field in the file: the
  * value is not known yet. The codec leaves out only `None`, so a `false` that a person wrote stays in the file after a
  * write of the client. Each reader takes `None` as `false` (`native`).
  *
  * `images` tells whether the model takes images (`llmQueryImages`, CODE_HARNESS_DESIGN.md 9, choice 24). `None` takes
  * the value of the address: `true` for the official OpenAI address, and `false` for each other address
  * (`LmCapabilities.forBaseUrl`). The client never writes this field.
  */
final case class ModelEntry(
    enabled        : Boolean                   = false,
    nativeReasoning: Option[Boolean]           = None,
    options        : Map[String, Json]         = Map.empty,
    summaryOptions : Option[Map[String, Json]] = None,
    window         : Option[Long]              = None,
    images         : Option[Boolean]           = None
) derives Schema, CanEqual:

  /** True when the entry says that the model reasons on its own. A value that is not known is false (rule 11). */
  def native: Boolean = nativeReasoning.contains(true)

/** A provider file (PROVIDERS.md, 4.1): the base URL, the key or the variable of the key, more headers, the flag
  * `enabled`, and the model entries. The name of the provider is the name of its file, not a field.
  *
  * The text of this value never shows the key or the value of a header, so an error or a test report cannot show them.
  */
final case class ProviderFile(
    url       : String,
    key       : Option[String]          = None,
    keyEnv    : Option[String]          = None,
    headers   : Map[String, String]     = Map.empty,
    headersEnv: Map[String, String]     = Map.empty,
    enabled   : Boolean                 = true,
    models    : Map[String, ModelEntry] = Map.empty
) derives Schema, CanEqual:

  override def toString: String =
    val keyText = key.fold(keyEnv.fold("no key")(v => s"key from $v"))(_ => "key set")
    val names   = (headers.keys ++ headersEnv.keys).toVector.sorted.mkString("[", ", ", "]")
    s"ProviderFile($url, $keyText, headers $names, enabled $enabled, models ${models.toVector.sortBy(_._1)})"

/** A model of a provider: the provider name and the model id (PROVIDERS.md, 3). */
final case class ModelPair(provider: String, model: String) derives Schema, CanEqual:

  /** `provider/model`, for example `deepseek/deepseek-flash`. */
  def fullName: String = s"$provider/$model"

  /** The choice of a session with this pair and the option bag `options`. */
  def choice(options: Map[String, Json]): ModelChoice = ModelChoice(model, options, provider)

object ModelPair:

  /** The pair of `choice`, when the choice has a provider. A choice from before the providers has none. */
  def of(choice: ModelChoice): Option[ModelPair] =
    Option.when(choice.provider.nonEmpty)(ModelPair(choice.provider, choice.model))

  given Ordering[ModelPair] = Ordering.by(p => (p.provider, p.model))

/** A model that `GET /models` of a provider listed, with its window and its effort levels, when the endpoint gives them
  * (PROVIDERS.md, 4.2).
  */
final case class ListedModel(id: String, window: Option[Long] = None, levels: Vector[String] = Vector.empty)
    derives Schema, CanEqual

/** The cache of a provider: the models of its last refresh, and the time of that refresh in milliseconds. */
final case class ListedModels(fetched: Long, models: Vector[ListedModel]) derives Schema, CanEqual:

  /** The listed model `model`, or the model whose id ends with `/` and `model`, as `owner/model`. */
  def find(model: String): Option[ListedModel] =
    models.find(_.id == model).orElse(models.find(_.id.endsWith(s"/$model")))

object ListedModels:

  /** The models of `text`, the reply of `GET /models`, at the time `fetched`. Each entry of `data` with a text `id`
    * gives a model. The window is `context_window`, else `max_model_len` (vLLM). The levels are
    * `reasoning_effort_levels`, else `supported_levels` in the object `effort` (the DeepSeek API, CLI_SCREEN.md, 14.8).
    * A text that is not such a reply gives an error.
    */
  def parse(text: String, fetched: Long): Either[String, ListedModels] =
    Json.parse(text).toOption.flatMap(field(_, "data")) match
      case Some(Json.Array(entries)) => Right(ListedModels(fetched, entries.toVector.flatMap(model).distinctBy(_.id)))
      case _                         => Left("the reply is not a list of models")

  private def model(entry: Json): Option[ListedModel] =
    field(entry, "id").collect { case Json.String(id) if id.nonEmpty => id }.map { id =>
      val window = count(entry, "context_window").orElse(count(entry, "max_model_len"))
      val listed = names(field(entry, "reasoning_effort_levels"))
      val levels =
        if listed.nonEmpty then listed else names(field(entry, "effort").flatMap(field(_, "supported_levels")))
      ListedModel(id, window, levels)
    }

  private def field(json: Json, name: String): Option[Json] =
    json match
      case Json.Object(fields) => fields.collectFirst { case (`name`, value) => value }
      case _                   => None

  private def names(list: Option[Json]): Vector[String] =
    list match
      case Some(Json.Array(values)) => values.toVector.collect { case Json.String(name) => name }
      case _                        => Vector.empty

  private def count(entry: Json, name: String): Option[Long] =
    field(entry, name).collect { case Json.Number(n) if n > 0 && n.isValidLong => n.toLongExact }

/** The settings file (PROVIDERS.md, 4.3): the default model and the preferences of the CLI. */
final case class ModelSettings(
    defaultModel: Option[ModelPair] = None,
    session     : SessionDefaults   = SessionDefaults()
) derives Schema, CanEqual

/** The URL, the key and the headers of one provider, with the values of its variables (PROVIDERS.md, 4.1). Its text
  * shows no key and no value of a header.
  */
final case class ProviderConnection(url: String, key: Option[String], headers: Map[String, String]) derives CanEqual:

  override def toString: String =
    s"ProviderConnection($url, ${key.fold("no key")(_ => "key set")}, headers ${headers.keys.toVector.sorted.mkString(", ")})"

  /** Each secret of this connection: the key and the value of each header. */
  def secrets: Vector[String] = (key.toVector ++ headers.values).filter(_.nonEmpty)

/** What a reply that proves native reasoning does to the entry of its model (PROVIDERS.md, rules 12 and 13). */
enum NativeFill derives CanEqual:

  /** The entry had no `nativeReasoning` field, and the file now says `true` (rule 12). */
  case Filled

  /** The entry says `false`. The file stays as it is, and the client tells the person (rule 13). */
  case SaysFalse

  /** The entry says `true`, or the provider has no entry for the model. Nothing changes. */
  case Unchanged

/** The result of a name search (PROVIDERS.md, 3.1): one pair, no pair, or two or more pairs. */
enum ModelSearch derives CanEqual:
  case Found(pair: ModelPair)
  case Missing
  case Several(pairs: Vector[ModelPair])

/** The providers and the models of a home folder (PROVIDERS.md): the provider files, the caches and the settings. Each
  * function is pure. `ProviderStore` reads and writes the files.
  *
  * `broken` holds each provider file that does not read or that fails the checks (`problems`), by the name of the
  * provider, with its problem: the path of the file and the words of the problem. Such a provider is not in
  * `providers`, so no call and no view uses it. `removeProvider` takes it away, so the store deletes its file, and each
  * other edit and `resolve` give its problem (PROVIDERS.md, 6.3).
  */
final case class ModelCatalog(
    providers: Map[String, ProviderFile] = Map.empty,
    listed   : Map[String, ListedModels] = Map.empty,
    settings : ModelSettings             = ModelSettings(),
    broken   : Map[String, String]       = Map.empty
) derives CanEqual:
  import ModelCatalog.*

  /** The names of the providers, in order. */
  def names: Vector[String] = providers.keys.toVector.sorted

  /** The provider file of `name`, or the error of a provider that is not in `providers` (`unknownProvider`). */
  def provider(name: String): Either[String, ProviderFile] =
    providers.get(name).toRight(unknownProvider(name, ListHint))

  /** The known models of `provider`: its listed models and its entries, in the order of the ids. */
  def knownOf(provider: String): Vector[ModelPair] =
    providers.get(provider).fold(Vector.empty) { file =>
      val ids = listed.get(provider).toVector.flatMap(_.models.map(_.id)) ++ file.models.keys
      ids.distinct.sorted.map(ModelPair(provider, _))
    }

  /** The known models of each provider (PROVIDERS.md, 3). */
  def known: Vector[ModelPair] = names.flatMap(knownOf)

  /** The pairs whose provider and model are both enabled (PROVIDERS.md, 3). */
  def visible: Vector[ModelPair] =
    names.flatMap { name =>
      val file = providers(name)
      if !file.enabled then Vector.empty
      else file.models.collect { case (id, entry) if entry.enabled => ModelPair(name, id) }.toVector.sorted
    }

  def isVisible(pair: ModelPair): Boolean = visible.contains(pair)

  /** The entry of `pair` in its provider file. */
  def entry(pair: ModelPair): Option[ModelEntry] = providers.get(pair.provider).flatMap(_.models.get(pair.model))

  /** The listed model of `pair` in the cache of its provider. */
  def listedOf(pair: ModelPair): Option[ListedModel] = listed.get(pair.provider).flatMap(_.find(pair.model))

  /** The model of a new session: the default, when it is visible (rule 10). */
  def startModel: Option[ModelPair] = settings.defaultModel.filter(isVisible)

  /** The pair of `choice` (PROVIDERS.md, 10, item 1): its provider and model, or for a choice with no provider, the
    * visible model that the name search finds with the model id of the choice.
    */
  def pairOf(choice: ModelChoice): Either[String, ModelPair] =
    ModelPair.of(choice) match
      case Some(pair)                        => Right(pair)
      case None if choice.model.trim.isEmpty => Left(NoModel)
      case None                              => find(choice.model, visible) match
          case ModelSearch.Found(pair) => Right(pair)
          case _                       => Left(
              s"The session has the model ${choice.model} with no provider, and no one enabled model has that name. " +
                PickHint
            )

  /** The provider file and the entry of `pair`, or the error of rule 6. A disabled provider or model still works (rule
    * 2).
    */
  def resolve(pair: ModelPair): Either[String, (ProviderFile, ModelEntry)] =
    providers.get(pair.provider) match
      case None       => Left(unknownProvider(pair.provider, PickHint))
      case Some(file) => file.models.get(pair.model).map(file -> _).toRight(
          s"The provider ${pair.provider} has no model ${pair.model}. $PickHint"
        )

  /** Searches the visible models for `name`, for `/model` and `/models default`. A known model that is not visible
    * gives the lines that enable it.
    */
  def findVisible(name: String): Either[String, ModelPair] = searched(name, SearchSet.Visible)

  /** Searches the known models for `name`, for `/models enable` and `/models disable`. */
  def findKnown(name: String): Either[String, ModelPair] = searched(name, SearchSet.Known)

  // ── The edits of `/models` (PROVIDERS.md, 6.2) ──

  /** Each model of `names` enabled. A listed model with no entry gets an entry. A name that the search does not find
    * gives an error, and no change.
    */
  def enable(names: Vector[String]): Either[String, ModelCatalog] =
    pairsOf(names).map(_.foldLeft(this)((c, pair) => c.withEntry(pair)(_.copy(enabled = true))))

  /** Each model of `names` not enabled. The default model gives an error (rule 9), and no change. */
  def disable(names: Vector[String]): Either[String, ModelCatalog] =
    pairsOf(names).flatMap { pairs =>
      pairs.find(p => settings.defaultModel.contains(p)) match
        case Some(pair) => Left(s"${pair.fullName} is the default model. $DefaultHint")
        case None       => Right(pairs.foldLeft(this)((c, pair) =>
            if c.entry(pair).isEmpty then c else c.withEntry(pair)(_.copy(enabled = false))
          ))
    }

  /** The model `id` of `provider` added by hand and enabled, for a model that the endpoint does not list. */
  def add(provider: String, id: String): Either[String, ModelCatalog] =
    if !providers.contains(provider) then Left(unknownProvider(provider, ListHint))
    else if id.trim.isEmpty || id.exists(c => c.isControl || c.isWhitespace) then
      Left("A model id has no space and no control character.")
    else Right(withEntry(ModelPair(provider, id))(_.copy(enabled = true)))

  /** The default model of a new session: the visible model that `name` finds (rule 9). */
  def withDefault(name: String): Either[String, ModelCatalog] =
    findVisible(name).map(pair => copy(settings = settings.copy(defaultModel = Some(pair))))

  /** The catalog after a refresh of `provider` with `models`: only the listed models change (rule 1). */
  def refreshed(provider: String, models: ListedModels): ModelCatalog = copy(listed = listed.updated(provider, models))

  // ── The edits of `/providers` (PROVIDERS.md, 6.3) ──

  /** A new provider `name` with the URL `url` and the key `key`, enabled and with no model. */
  def addProvider(name: String, url: String, key: Option[String]): Either[String, ModelCatalog] =
    if providers.contains(name) then Left(s"The provider $name exists already.")
    else
      broken.get(name).map(brokenText(name, _)).toLeft(()).flatMap { _ =>
        checked(name, ProviderFile(url.trim, key = key.filter(_.nonEmpty)))
      }

  /** The provider `name` with the key `key` in its file, and no `keyEnv`. */
  def withKey(name: String, key: String): Either[String, ModelCatalog] =
    edit(name)(_.copy(key = Some(key).filter(_.nonEmpty), keyEnv = None))

  /** The provider `name` with the key from the variable `variable`, and no key in its file. */
  def withKeyEnv(name: String, variable: String): Either[String, ModelCatalog] =
    edit(name)(_.copy(key = None, keyEnv = Some(variable)))

  def withUrl(name: String, url: String): Either[String, ModelCatalog] = edit(name)(_.copy(url = url.trim))

  /** The provider `name` enabled, or not enabled. A provider that holds the default stays enabled (rule 9). */
  def withProviderEnabled(name: String, on: Boolean): Either[String, ModelCatalog] =
    if !on && settings.defaultModel.exists(_.provider == name) then
      Left(s"The provider $name holds the default model ${settings.defaultModel.fold("")(_.fullName)}. $DefaultHint")
    else edit(name)(_.copy(enabled = on))

  /** The catalog with no provider `name` and no cache of it. A provider that holds the default stays (rule 9). A
    * provider whose file fails the checks (`broken`) goes too, so the store deletes its file (6.3).
    */
  def removeProvider(name: String): Either[String, ModelCatalog] =
    if !providers.contains(name) && !broken.contains(name) then Left(s"The provider $name does not exist.")
    else if settings.defaultModel.exists(_.provider == name) then
      Left(s"The provider $name holds the default model ${settings.defaultModel.fold("")(_.fullName)}. $DefaultHint")
    else Right(copy(providers = providers - name, listed = listed - name, broken = broken - name))

  /** The provider `name` with the header `header` and the value `value` in `headers`. */
  def withHeader(name: String, header: String, value: String): Either[String, ModelCatalog] =
    edit(name)(f =>
      f.copy(headers = without(f.headers, header).updated(header, value), headersEnv = without(f.headersEnv, header))
    )

  /** The provider `name` with the header `header` from the variable `variable`, in `headersEnv`. */
  def withHeaderEnv(name: String, header: String, variable: String): Either[String, ModelCatalog] =
    edit(name)(f =>
      f.copy(headers = without(f.headers, header), headersEnv = without(f.headersEnv, header).updated(header, variable))
    )

  /** The provider `name` with no header `header`, in both fields. */
  def withoutHeader(name: String, header: String): Either[String, ModelCatalog] =
    providers.get(name) match
      case Some(f) if !(f.headers.keys ++ f.headersEnv.keys).exists(_.equalsIgnoreCase(header)) =>
        Left(s"The provider $name has no header $header.")
      case _ =>
        edit(name)(f => f.copy(headers = without(f.headers, header), headersEnv = without(f.headersEnv, header)))

  // ── Helpers ──

  private def searched(name: String, set: SearchSet): Either[String, ModelPair] =
    val pairs = set match
      case SearchSet.Visible => visible
      case SearchSet.Known   => known
    find(name, pairs) match
      case ModelSearch.Found(pair)    => Right(pair)
      case ModelSearch.Missing        => Left(notFound(name.trim, pairs, set))
      case ModelSearch.Several(found) =>
        Left(s"${name.trim} names more than one model: ${found.map(_.fullName).mkString(", ")}. Type the full name.")

  /** The error of a search that finds no pair of `pairs` for `name`. A known model that is not visible gives the lines
    * that enable it. Each other name gives the close names, and the known search also gives the `/models add` line.
    */
  private def notFound(name: String, pairs: Vector[ModelPair], set: SearchSet): String =
    val hidden = set match
      case SearchSet.Visible => find(name, known) match
          case ModelSearch.Found(pair) =>
            enableLines(pair).map(lines => s"${pair.fullName} is not enabled. Type $lines first.")
          case _ => None
      case SearchSet.Known => None
    hidden.getOrElse {
      val close = closeNames(name, pairs)
      val names = if close.isEmpty then "" else s" Close names: ${close.mkString(", ")}."
      val add   = set match
        case SearchSet.Known =>
          addLine(name).fold("")(line => s", or $line for a model that the endpoint does not list")
        case SearchSet.Visible => ""
      s"No ${set.kind} model is named $name.$names Type /models --all to see each model$add."
    }

  /** The lines that make the known pair `pair` visible: the line that enables its provider, the line that enables its
    * model, or both. A visible pair gives none.
    */
  private def enableLines(pair: ModelPair): Option[String] =
    val providerOn = providers.get(pair.provider).exists(_.enabled)
    val modelOn    = entry(pair).exists(_.enabled)
    val lines      = Vector(
      Option.when(!providerOn)(s"/providers enable ${pair.provider}"),
      Option.when(!modelOn)(s"/models enable ${pair.fullName}")
    ).flatten
    Option.when(lines.nonEmpty)(lines.mkString(" and "))

  /** The `/models add` line for `name` in the form `P/ID`, when the provider `P` exists and `ID` is not empty. */
  private def addLine(name: String): Option[String] =
    name.split("/", 2) match
      case Array(provider, id) if providers.contains(provider) && id.nonEmpty => Some(s"/models add $provider $id")
      case _                                                                  => None

  private def pairsOf(names: Vector[String]): Either[String, Vector[ModelPair]] =
    if names.isEmpty then Left("Name one model or more.")
    else
      names.foldLeft[Either[String, Vector[ModelPair]]](Right(Vector.empty)) { (done, name) =>
        done.flatMap(pairs => findKnown(name).map(pairs :+ _))
      }.map(_.distinct)

  private def withEntry(pair: ModelPair)(change: ModelEntry => ModelEntry): ModelCatalog =
    providers.get(pair.provider).fold(this) { file =>
      val entry = change(file.models.getOrElse(pair.model, ModelEntry()))
      copy(providers = providers.updated(pair.provider, file.copy(models = file.models.updated(pair.model, entry))))
    }

  private def edit(name: String)(change: ProviderFile => ProviderFile): Either[String, ModelCatalog] =
    provider(name).flatMap(file => checked(name, change(file)))

  /** The error for the provider `name` that is not in `providers`: the problem of its file when the file fails the
    * checks (`broken`), else the words that the provider does not exist and `hint`.
    */
  private def unknownProvider(name: String, hint: String): String =
    broken.get(name).fold(s"The provider $name does not exist. $hint")(brokenText(name, _))

  private def checked(name: String, file: ProviderFile): Either[String, ModelCatalog] =
    problems(name, file).headOption.toLeft(copy(providers = providers.updated(name, file)))

object ModelCatalog:

  /** The key of the reasoning effort in an option bag (CLI_SCREEN.md, 14.4). */
  val EffortKey: String = "reasoning_effort"

  /** The effort of a new session with a model with native reasoning and no effort in its options. */
  val DefaultEffort: String = "low"

  /** The effort that turns the reasoning off. */
  val NoEffort: String = "none"

  /** The error of a session with no model (rule 10). */
  val NoModel: String = "The session has no model. Type /model NAME to pick a model, or /models to see them."

  val PickHint: String    = "Type /model to pick another model."
  val DefaultHint: String = "Set another default first with /models default NAME."
  val ListHint: String    = "Type /providers to see each one."

  /** The error for the provider `name` whose file fails the checks with `problem` (PROVIDERS.md, 6.3): the path of the
    * file and its problem, and the two ways out. The person fixes the file by hand, or removes the provider.
    */
  def brokenText(name: String, problem: String): String =
    s"The file of the provider $name fails the checks: ${problem.stripSuffix(".")}. Fix the file, or type " +
      s"/providers remove $name to delete it."

  /** The text of a provider name: lower-case letters, digits, `.`, `_` and `-`, and a letter or a digit first. */
  private val ProviderName = "[a-z0-9][a-z0-9._-]*".r

  /** The text of a header name (RFC 9110, a token). */
  private val HeaderName = "[!#$%&'*+.^_`|~0-9A-Za-z-]+".r

  /** True for a URL that the client can send a request to: `https://` or `http://` first, no space, and a URI with a
    * host. The HTTP client of the JDK refuses a URI with no host, and `URI.create` refuses a character such as `\`.
    */
  def validUrl(url: String): Boolean = (url.startsWith("https://") || url.startsWith("http://")) &&
    !url.exists(_.isWhitespace) &&
    Try(URI(url)).toOption.flatMap(u => Option(u.getHost)).exists(_.nonEmpty)

  /** The text of a variable name, as a shell takes it. */
  private val VariableName = "[A-Za-z_][A-Za-z0-9_]*".r

  def validName(name: String): Boolean = ProviderName.matches(name)

  /** True when `name` matches `pair` (PROVIDERS.md, 3.1): the model id, the full name, or the end of the id after a
    * `/`.
    */
  def matches(name: String, pair: ModelPair): Boolean =
    name.nonEmpty && (name == pair.model || name == pair.fullName || pair.model.endsWith(s"/$name"))

  /** The pairs of `pairs` that `name` matches, with no order of preference (PROVIDERS.md, 3.1). */
  def find(name: String, pairs: Vector[ModelPair]): ModelSearch =
    pairs.filter(p => matches(name.trim, p)).distinct.sorted match
      case Vector(pair) => ModelSearch.Found(pair)
      case Vector()     => ModelSearch.Missing
      case several      => ModelSearch.Several(several)

  /** The set of pairs that a name search uses, and the word for it in an error. */
  private enum SearchSet(val kind: String) derives CanEqual:
    case Visible extends SearchSet("enabled")
    case Known   extends SearchSet("known")

  /** The full names of at most three pairs of `pairs` close to `name`. The distance of a pair is the smaller edit
    * distance from `name` to its full name or to its id. A close pair has a distance of `name.length / 3` or less. The
    * least distance comes first, and the full name orders a tie.
    */
  private def closeNames(name: String, pairs: Vector[ModelPair]): Vector[String] =
    val limit = name.length / 3
    pairs.distinct
      .map(p => (math.min(distance(name, p.fullName), distance(name, p.model)), p.fullName))
      .filter(_._1 <= limit)
      .sorted
      .take(3)
      .map(_._2)

  /** The Levenshtein distance from `a` to `b`: the least count of character inserts, deletes and changes. */
  private def distance(a: String, b: String): Int =
    a.indices.foldLeft(Vector.range(0, b.length + 1)) { (row, i) =>
      b.indices.foldLeft(Vector(i + 1)) { (line, j) =>
        val change = if a(i) == b(j) then 0 else 1
        line :+ math.min(math.min(line(j) + 1, row(j + 1) + 1), row(j) + change)
      }
    }.last

  /** The problems of the provider file `file` of the provider `name` (PROVIDERS.md, 4.1). None is a good file. */
  def problems(name: String, file: ProviderFile): Vector[String] =
    val headerNames = file.headers.keys.toVector ++ file.headersEnv.keys
    val lower       = headerNames.map(_.toLowerCase(java.util.Locale.ROOT))
    Vector(
      Option.when(!validName(name))(
        s"$name is not a provider name: use lower-case letters, digits, '.', '_' and '-', and a letter or a digit first."
      ),
      Option.when(!validUrl(file.url))(
        s"The URL of $name is not right: it must start with https:// or http://, have a host, and have no space."
      ),
      Option.when(file.key.isDefined && file.keyEnv.isDefined)(s"The provider $name has both key and keyEnv."),
      file.keyEnv.filterNot(VariableName.matches).map(v => s"$v is not a name of a variable."),
      file.headersEnv.values.find(v => !VariableName.matches(v)).map(v => s"$v is not a name of a variable."),
      headerNames.find(h => !HeaderName.matches(h)).map(h => s"$h is not a name of a header."),
      Option.when(lower.distinct.size != lower.size)(s"The provider $name has a header two times."),
      Option.when((file.key.isDefined || file.keyEnv.isDefined) && lower.contains("authorization"))(
        s"The provider $name has a key and an Authorization header. The key gives that header."
      ),
      Option.when(lower.contains("content-type"))(s"The provider $name has a Content-Type header. Each body is JSON."),
      file.headers.collectFirst {
        case (h, v) if v.exists(c => c == '\r' || c == '\n') => s"The header $h has a new line."
      },
      file.models.keys.find(id => id.trim.isEmpty || id.exists(c => c.isControl || c.isWhitespace))
        .map(_ => s"The provider $name has a model id with a space or a control character.")
    ).flatten

  /** The connection of the provider `name` with the file `file`, with the values of its variables in `env`
    * (PROVIDERS.md, 4.1). A variable with no value gives an error.
    */
  def connection(name: String, file: ProviderFile, env: Map[String, String]): Either[String, ProviderConnection] =
    def valueOf(variable: String, what: String): Either[String, String] =
      env.get(
        variable
      ).filter(_.nonEmpty).toRight(s"The variable $variable of $what of the provider $name has no value.")
    val key = file.keyEnv.fold[Either[String, Option[String]]](Right(file.key.filter(_.nonEmpty)))(v =>
      valueOf(v, "the key").map(Some(_))
    )
    val fromEnv =
      file.headersEnv.toVector.sortBy(_._1).foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
        case (done, (header, variable)) =>
          done.flatMap(m => valueOf(variable, s"the header $header").map(m.updated(header, _)))
      }
    for
      k       <- key
      headers <- fromEnv.map(file.headers ++ _)
      _       <- headers.collectFirst {
             case (h, v) if v.exists(c => c == '\r' || c == '\n') => s"The header $h has a new line."
           }
             .toLeft(())
    yield ProviderConnection(file.url, k, headers)

  /** The option bag of a new session with `entry`: its options, and the effort `low` for a model with native reasoning
    * and no effort (CLI_SCREEN.md, 14.4).
    */
  def startOptions(entry: ModelEntry): Map[String, Json] =
    if entry.native && !entry.options.contains(EffortKey) then
      entry.options.updated(EffortKey, Json.String(DefaultEffort))
    else entry.options

  /** The option bag of each summary of the memory with `entry`: its `summaryOptions`, else the effort `none` for a
    * model with native reasoning (CODE_HARNESS_DESIGN.md, 7.1).
    */
  def summaryOptions(entry: ModelEntry): Map[String, Json] =
    entry.summaryOptions.getOrElse(
      if entry.native then Map(EffortKey -> Json.String(NoEffort)) else Map.empty
    )

  /** The provider file `file` after a reply of its model `model` proved native reasoning (rules 12 and 13). Only an
    * entry with no `nativeReasoning` field changes: it gets `true`, and the other entries and fields stay. An entry
    * with a value, and a model with no entry, keep the file as it is.
    */
  def proved(file: ProviderFile, model: String): (NativeFill, ProviderFile) =
    file.models.get(model) match
      case Some(entry) if entry.nativeReasoning.isEmpty =>
        (NativeFill.Filled, file.copy(models = file.models.updated(model, entry.copy(nativeReasoning = Some(true)))))
      case Some(entry) if entry.nativeReasoning.contains(false) => (NativeFill.SaysFalse, file)
      case _                                                    => (NativeFill.Unchanged, file)

  /** The choice of a session that changes from `current` to `pair` with `entry` (rule 7): the start options of the
    * entry, and the effort of `current` when the new model has an effort and `levels` has that level.
    */
  def switched(current: ModelChoice, pair: ModelPair, entry: ModelEntry, levels: Vector[String]): ModelChoice =
    val start  = startOptions(entry)
    val effort = current.options.get(EffortKey).collect { case Json.String(level) => level }
      .filter(level => start.contains(EffortKey) && levels.contains(level))
    pair.choice(effort.fold(start)(level => start.updated(EffortKey, Json.String(level))))

  private def without(map: Map[String, String], header: String): Map[String, String] =
    map.filter((name, _) => !name.equalsIgnoreCase(header))

/** The providers that the import of the `.env` files makes (PROVIDERS.md, 9), the default model, and a note for each
  * file that gave no provider.
  */
final case class EnvImport(
    providers   : Vector[(String, ProviderFile)],
    defaultModel: Option[ModelPair],
    notes       : Vector[String]
) derives CanEqual:

  /** `catalog` with the providers of this import, and the default when `catalog` has none and the import gives a
    * visible one.
    */
  def into(catalog: ModelCatalog): ModelCatalog =
    val added =
      catalog.copy(providers = catalog.providers ++ providers.filterNot((n, _) => catalog.providers.contains(n)))
    defaultModel.filter(added.isVisible).filter(_ => catalog.settings.defaultModel.isEmpty).fold(added)(pair =>
      added.copy(settings = added.settings.copy(defaultModel = Some(pair)))
    )

object EnvImport:

  val BaseUrl: String         = "OPENAI_BASE_URL"
  val ApiKey: String          = "OPENAI_API_KEY"
  val Model: String           = "DSPY_MODEL"
  val Native: String          = "DSPY_NATIVE_REASONING"
  val ReasoningEffort: String = "DSPY_REASONING_EFFORT"
  val ContextWindow: String   = "DSPY_CONTEXT_WINDOW"
  val SummaryOptions: String  = "DSPY_SUMMARY_OPTIONS"

  /** The name of the provider of the file `.env` when no `.env.NAME` has its URL and its key. */
  val DefaultName: String = "default"

  /** The import of `files` (PROVIDERS.md, 9): each file is the end of its name after `.env` (`""` for `.env`,
    * `"deepseek"` for `.env.deepseek`) and its variables. `existing` gives the names of the providers that have a file,
    * and `defaultUrl` the URL of a file with no `OPENAI_BASE_URL`.
    */
  def of(files: Vector[(String, Map[String, String])], existing: Set[String], defaultUrl: String): EnvImport =
    val named = files.filter(_._1.nonEmpty).sortBy(_._1)
    val made  = named.map { (name, vars) =>
      if !ModelCatalog.validName(name) then Left(s".env.$name gives no provider: $name is not a provider name.")
      else if existing.contains(name) then Left(s".env.$name gives no provider: the provider $name exists already.")
      else providerOf(vars, defaultUrl).map(name -> _).left.map(e => s".env.$name gives no provider: $e")
    }
    val providers = made.collect { case Right(p) => p }
    val notes     = made.collect { case Left(n) => n }
    files.find(_._1.isEmpty).map(_._2) match
      case None       => EnvImport(providers, None, notes)
      case Some(vars) =>
        val model = vars.get(Model).map(_.trim).filter(_.nonEmpty)
        // The `.env.NAME` with the same URL and key as `.env`, also when its provider exists already.
        val twin = named.find((_, other) => connectionOf(other, defaultUrl) == connectionOf(vars, defaultUrl)).map(_._1)
        twin match
          case Some(name) =>
            val withModel = providerOf(vars, defaultUrl).toOption.flatMap(_.models.headOption).fold(providers) {
              entry =>
                providers.map((n, f) => if n == name then n -> f.copy(models = f.models + entry) else n -> f)
            }
            val note = s".env gives no provider: it has the URL and the key of .env.$name."
            EnvImport(withModel, model.map(ModelPair(name, _)), notes :+ note)
          case None if existing.contains(DefaultName) =>
            EnvImport(providers, None, notes :+ s".env gives no provider: the provider $DefaultName exists already.")
          case None => providerOf(vars, defaultUrl) match
              case Right(file) =>
                EnvImport(providers :+ (DefaultName -> file), model.map(ModelPair(DefaultName, _)), notes)
              case Left(error) => EnvImport(providers, None, notes :+ s".env gives no provider: $error")

  /** The `nativeReasoning` of the value `value` of `DSPY_NATIVE_REASONING` (PROVIDERS.md, 9): `true` gives true,
    * `false` gives false, and no variable gives no field (rule 11). Another value also gives no field, so it works as
    * `false`, as before the import, and a reply can fill it (rule 12).
    */
  private def nativeOf(value: Option[String]): Option[Boolean] =
    value.map(_.trim).collect {
      case "true"  => true
      case "false" => false
    }

  /** The URL and the key of the variables `vars` of one `.env` file. */
  private def connectionOf(vars: Map[String, String], defaultUrl: String): (String, Option[String]) =
    (vars.get(BaseUrl).filter(_.nonEmpty).getOrElse(defaultUrl), vars.get(ApiKey).filter(_.nonEmpty))

  /** The provider file of the variables `vars` of one `.env` file. */
  def providerOf(vars: Map[String, String], defaultUrl: String): Either[String, ProviderFile] =
    val summary = vars.get(SummaryOptions).map(_.trim).filter(_.nonEmpty) match
      case None       => Right(None)
      case Some(text) => Json.parse(text) match
          case Right(Json.Object(fields)) => Right(Some(fields.toMap))
          case _                          => Left(s"$SummaryOptions is not a JSON object")
    summary.map { summaryOptions =>
      val entry = ModelEntry(
        enabled = true,
        nativeReasoning = nativeOf(vars.get(Native)),
        options = vars.get(ReasoningEffort).map(_.trim).filter(_.nonEmpty).fold(Map.empty)(l =>
          Map(ModelCatalog.EffortKey -> Json.String(l))
        ),
        summaryOptions = summaryOptions,
        window = vars.get(ContextWindow).flatMap(_.trim.toLongOption).filter(_ > 0)
      )
      ProviderFile(
        url = vars.get(BaseUrl).filter(_.nonEmpty).getOrElse(defaultUrl),
        key = vars.get(ApiKey).filter(_.nonEmpty),
        models = vars.get(Model).map(_.trim).filter(_.nonEmpty).fold(Map.empty)(m => Map(m -> entry))
      )
    }
