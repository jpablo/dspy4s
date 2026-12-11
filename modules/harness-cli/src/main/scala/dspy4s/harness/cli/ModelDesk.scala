package dspy4s.harness.cli

import dspy4s.harness.Secrets
import dspy4s.harness.host.{
  ProviderConnection,
  EnvImport,
  ListedModels,
  ModelCatalog,
  ModelPair,
  ModelResolver,
  ProviderFile,
  ProviderStore
}
import dspy4s.harness.kernel.ModelChoice
import dspy4s.lm.providers.OpenAiClient
import zio.blocks.schema.json.Json

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files as JFiles, Path}
import java.time.format.DateTimeFormatter
import java.time.{Duration, Instant, ZoneId}
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** The answers of the person to the questions of a `/providers` line: a key or the value of a header on a masked line,
  * and the confirmation of a removal (docs/code-harness/PROVIDERS.md, 6.3).
  *
  * @param masks
  *   true when the console has a masked line (the line editor). The plain console and the script mode have none.
  * @param secret
  *   the masked line after a prompt, or none when the person ends the read
  * @param confirm
  *   true when the person confirms the question
  */
final case class Answers(masks: Boolean, secret: String => Option[String], confirm: String => Boolean)

object Answers:

  /** The answers of a console: its masked line, and `yes` on the next line as the confirmation. */
  def of(console: ClientConsole, print: String => Unit): Answers =
    Answers(
      console.masks,
      console.secret,
      question =>
        print(question)
        console.read() match
          case Typed.Text(text) => text.trim.equalsIgnoreCase("yes")
          case _                => false
    )

  /** No answer: no masked line, and no confirmation. */
  val none: Answers = Answers(masks = false, _ => None, _ => false)

/** The result of `/model NAME` (docs/code-harness/PROVIDERS.md, 6.1): the new choice of the session, or none when the
  * session already uses the model (rule 4), and the text for the person. `note` tells that the cache still has no entry
  * for the new model after the refresh of `/model NAME`, so `/reasoning` takes the common levels.
  */
final case class ModelSwitch(choice: Option[ModelChoice], text: String, note: Option[String] = None) derives CanEqual

/** The provider files of the client, and the lines `/model`, `/models` and `/providers` on them
  * (docs/code-harness/PROVIDERS.md, 6). The files are the truth: each view reads them, and each change writes them, so
  * a change shows in each client and in each session of the home folder.
  *
  * A key and the value of a header never go into a text of this class. Each new key and each new value of a header goes
  * into `secrets` at once, so the mask of the client knows it (8).
  *
  * @param fetch
  *   the text of `GET /models` of a connection, for a refresh. It sends the key and the headers of the provider only to
  *   its URL (8).
  */
final class ModelDesk(
    store   : ProviderStore,
    resolver: ModelResolver,
    env     : Map[String, String],
    secrets : Secrets,
    fetch   : ProviderConnection => Either[String, String],
    now     : () => Long = () => System.currentTimeMillis(),
    zone    : ZoneId     = ZoneId.systemDefault()
):
  import ModelDesk.*

  /** The catalog of the files now. */
  def catalog: ModelCatalog = resolver.catalog

  /** Saves the effort of new sessions with this model, using the latest provider file under the settings lock. */
  def saveDefaultEffort(model: ModelChoice, level: String): Either[String, ModelPair] =
    catalog.pairOf(model).flatMap { pair =>
      store.updateProvider(pair.provider) { current =>
        current.resolve(pair).map { (file, entry) =>
          val updated = entry.copy(options = entry.options.updated(Effort.Key, Json.String(level)))
          file.copy(models = file.models.updated(pair.model, updated))
        }
      }.map(_ => pair)
    }

  // The footer reads the facts at each frame, so they come from a catalog of at most `FactsMillis` before.
  private val recent = AtomicReference((Long.MinValue, ModelCatalog()))

  private def recentCatalog: ModelCatalog =
    val (at, kept) = recent.get
    // `now() - at` overflows for the first `at`, `Long.MinValue`, so the check subtracts from the clock.
    if at > now() - FactsMillis then kept
    else
      val fresh = catalog
      recent.set((now(), fresh))
      fresh

  /** The facts of the model of `choice` (10, item 6): the window of its entry, else of the cache, and the levels of the
    * cache. A model with no cache entry has no facts.
    */
  def facts(choice: ModelChoice): ModelFacts =
    val c = recentCatalog
    c.pairOf(choice).toOption.fold(ModelFacts.unknown) { pair =>
      val listed = c.listedOf(pair)
      ModelFacts(c.entry(pair).flatMap(_.window).orElse(listed.flatMap(_.window)), listed.fold(Vector.empty)(_.levels))
    }

  /** The words that Tab completes after `/model`: the full name and the id of each enabled model (6.1). */
  def names: Vector[String] =
    val visible = recentCatalog.visible
    (visible.map(_.fullName) ++ visible.map(_.model)).distinct.sorted

  /** Starts a refresh of the provider of `choice` on a daemon thread, when the cache has no entry for its model (6.4).
    * The start of the client does not wait for it.
    */
  def refreshInBackground(choice: ModelChoice): Unit =
    catalog.pairOf(choice).toOption.filter(pair => catalog.listedOf(pair).isEmpty).foreach { pair =>
      Thread.ofPlatform().daemon(true).name("harness-cli-refresh").start(() => refresh(Some(pair.provider)): Unit): Unit
    }

  // ── `/model` (6.1) ──

  /** The text of `/model`: the model of the session `choice`, its options, and the enabled models of each provider. */
  def modelText(choice: ModelChoice): String =
    val c    = catalog
    val pair = c.pairOf(choice)
    val head = pair match
      case Right(p) => c.resolve(p) match
          // A provider or a model that is gone gives the error of rule 6, as the next call does.
          case Left(error) => s"The model of the session is ${p.fullName}. $error"
          case Right(_)    =>
            val mark = if c.isVisible(p) then "" else " (not enabled)"
            s"The model of the session is ${p.fullName}$mark${optionWords(choice.options)}."
      case Left(error) => error
    val list =
      if c.visible.isEmpty then
        "No model is enabled. Type /models --all to see each model, and /models enable NAME to enable one."
      else
        "The enabled models:\n" + c.visible.groupBy(_.provider).toVector.sortBy(_._1).map { (provider, pairs) =>
          val ids = pairs.sorted.map(p => if pair.contains(p) then s"${p.model} (this session)" else p.model)
          s"  $provider: ${ids.mkString(", ")}"
        }.mkString("\n")
    s"$head\n$list\nType /model NAME to change the model of the next steps."

  /** The models of the picker of `/model` (6.1): each enabled model, with its window and its levels in words, and a
    * mark on the model of `choice`.
    */
  def pickItems(choice: ModelChoice): Vector[ModelItem] =
    val c    = catalog
    val pair = c.pairOf(choice).toOption
    c.visible.map(p => ModelItem(p, factsWords(c, p).stripPrefix(", "), pair.contains(p)))

  /** The pair of `/model NAME` for a session with `current`, or the error of the line: the visible pair that `name`
    * finds, with its file and its entry (rule 6) when it is not the pair of the session. It writes and fetches nothing,
    * so the check of a cell runs it (`ModelCommands.check`, 7).
    */
  def target(name: String, current: ModelChoice): Either[String, ModelPair] =
    val c = catalog
    c.findVisible(name).flatMap { pair =>
      if c.pairOf(current).contains(pair) then Right(pair) else c.resolve(pair).map(_ => pair)
    }

  /** The new choice of `/model NAME` for a session with `current`, and the text for the person, or an error. The same
    * pair gives no choice (rule 4). A new pair gets the options of its entry and keeps the effort of `current` when the
    * new model has that level (rule 7). The levels of the new model are the levels that `/reasoning` takes for it
    * (`ModelFacts.choices`).
    *
    * When the cache has no entry for the new model, the provider of the model gets a refresh first, as at the start of
    * the client (6.1, 6.4). So the levels of its list apply, and the footer and `/reasoning` show them. Before
    * 2026-12-08, such a model had no levels until `/models refresh`. When the cache still has no entry after the
    * refresh, the note tells it, with the error of a failed refresh.
    */
  def switch(name: String, current: ModelChoice): Either[String, ModelSwitch] =
    target(name, current).flatMap { pair =>
      if catalog.pairOf(current).contains(pair) then
        Right(ModelSwitch(None, s"The session already uses ${pair.fullName}."))
      else
        val refreshed = Option.when(catalog.listedOf(pair).isEmpty)(refresh(Some(pair.provider)).merge)
        val c         = catalog
        c.resolve(pair).map { (_, entry) =>
          val listed = c.listedOf(pair)
          val levels = ModelFacts(None, listed.fold(Vector.empty[String])(_.levels)).choices
          val note   = refreshed.filter(_ => listed.isEmpty).map { text =>
            s"${text.stripSuffix(".")}. The cache has no entry for ${pair.fullName}, so /reasoning takes the common " +
              "levels."
          }
          ModelSwitch(Some(ModelCatalog.switched(current, pair, entry, levels)), changedText(pair), note)
        }
    }

  // ── `/models` (6.2) ──

  /** Runs a `/models` line, and gives its text or an error. */
  def models(line: ModelsLine): Either[String, String] = planned(line).flatMap(action => action())

  /** A `/models` line in two parts. The first part works on the catalog now, and writes and fetches nothing: it gives
    * the error of the line, or the action. The action shows a view, writes the new catalog, or fetches the lists.
    * `models` runs the action. The check of a cell (`ModelCommands.check`) stops before it, so the two find the same
    * error.
    */
  private[cli] def planned(line: ModelsLine): Either[String, () => Either[String, String]] =
    val before = catalog
    // The action of an edit writes the new catalog over `before`, and gives the text of the new catalog.
    def edited(after: Either[String, ModelCatalog])(text: ModelCatalog => String) =
      after.map(c => () => saved(before, c).map(_ => text(c)))
    line match
      case ModelsLine.Visible       => Right(() => Right(visibleText(before)))
      case ModelsLine.All           => Right(() => Right(allText(before)))
      case ModelsLine.Enable(names) =>
        edited(before.enable(names))(c => s"Enabled: ${fullNames(c, names)}. Type /model NAME to use one.")
      case ModelsLine.Disable(names) => edited(before.disable(names))(c =>
          s"Not enabled: ${fullNames(c, names)}. A session that uses one of them keeps it."
        )
      case ModelsLine.Add(provider, id) =>
        edited(before.add(provider, id))(_ => s"The model $provider/$id is added and enabled.")
      case ModelsLine.Refresh(provider) => refreshNames(before, provider).map(names => () => fetched(before, names))
      case ModelsLine.Default(name)     => before.withDefault(name).map { _ => () =>
          store.updateSettings(_.withDefault(name).map(_.settings)).map { settings =>
            recent.set((Long.MinValue, ModelCatalog()))
            s"The default model of a new session is now ${settings.defaultModel.fold(name)(_.fullName)}."
          }
        }

  /** `GET /models` of the provider `provider`, or of each enabled provider (rule 1). Each provider that answers gets a
    * new cache, also when another provider fails.
    */
  def refresh(provider: Option[String]): Either[String, String] =
    val c = catalog
    refreshNames(c, provider).flatMap(fetched(c, _))

  /** The providers of `c` that a refresh of `provider` fetches, or the error of the refresh. It fetches nothing. */
  private def refreshNames(c: ModelCatalog, provider: Option[String]): Either[String, Vector[String]] =
    val names = provider.fold(c.names.filter(n => c.providers(n).enabled))(Vector(_))
    if names.isEmpty then Left("No provider is enabled. Type /providers to see each one.")
    else
      // A provider that is not in the catalog gives its error, also the problem of a file that fails the checks.
      provider.fold(Right(()))(name => c.provider(name).map(_ => ())).map(_ => names)

  /** `GET /models` of each provider of `names`, with the connections of `c`, and the new caches in the files. */
  private def fetched(c: ModelCatalog, names: Vector[String]): Either[String, String] =
    val results = names.map { name =>
      val listed = ModelCatalog.connection(name, c.providers(name), env)
        .flatMap(fetch)
        .flatMap(ListedModels.parse(_, now()))
      name -> listed
    }
    val before = catalog
    val after  = results.foldLeft(before) {
      case (cat, (name, Right(models))) => cat.refreshed(name, models)
      case (cat, _)                     => cat
    }
    saved(before, after).map { _ =>
      results.map {
        case (name, Right(models)) =>
          val known = models.models.size
          s"The provider $name lists $known ${if known == 1 then "model" else "models"}."
        case (name, Left(error)) => s"The refresh of the provider $name failed: $error"
      }.mkString("\n")
    }

  // ── `/providers` (6.3) ──

  /** Runs a `/providers` line with the answers `answers` of the person, and gives its text or an error. */
  def providers(line: ProvidersLine, answers: Answers): Either[String, String] =
    line match
      case ProvidersLine.Show           => Right(providersText(catalog))
      case ProvidersLine.Add(name, url) =>
        val key =
          if !answers.masks then Right(None)
          else
            answers.secret(s"The key of $name, or Enter for no key: ")
              .toRight("The client made no provider.")
              .map(k => Some(k.trim).filter(_.nonEmpty))
        key.flatMap { k =>
          changed(_.addProvider(name, url, k)).map { _ =>
            k.foreach(value => secrets.add(Map(s"provider $name key" -> value)))
            // The error of a refresh has no period at its end, so the next sentence gets one.
            val listed = refresh(Some(name)).fold(identity, identity).stripSuffix(".") + "."
            s"The provider $name is added. $listed Type /models --all to see its models, and /models enable NAME to " +
              "enable them."
          }
        }
      case ProvidersLine.Key(name) =>
        if !answers.masks then Left(s"Type the key in the line editor, or use /providers key $name env VARIABLE.")
        else
          known(name).flatMap { _ =>
            answers.secret(s"The new key of $name: ").map(_.trim).filter(_.nonEmpty)
              .toRight("The key did not change.")
              .flatMap { key =>
                changed(_.withKey(name, key)).map { _ =>
                  secrets.add(Map(s"provider $name key" -> key))
                  s"The provider $name has a new key. The next call uses it."
                }
              }
          }
      case ProvidersLine.KeyEnv(name, variable) => changed(_.withKeyEnv(name, variable)).map { _ =>
          env.get(variable).foreach(value => secrets.add(Map(s"provider $name key" -> value)))
          val missing = if env.get(variable).exists(_.nonEmpty) then "" else noValue(variable, name)
          s"The provider $name takes its key from the variable $variable.$missing"
        }
      case ProvidersLine.Url(name, url) =>
        changed(_.withUrl(name, url)).map(_ => s"The provider $name has the URL ${url.trim}. The next call uses it.")
      case ProvidersLine.Header(name, header) =>
        if !answers.masks then
          Left(s"Type the value in the line editor, or use /providers header $name $header env VARIABLE.")
        else
          known(name).flatMap { _ =>
            answers.secret(s"The value of the header $header of $name: ").map(_.trim).filter(_.nonEmpty)
              .toRight("The header did not change.")
              .flatMap { value =>
                changed(_.withHeader(name, header, value)).map { _ =>
                  secrets.add(Map(s"provider $name header $header" -> value))
                  s"The provider $name sends the header $header. The next call uses it."
                }
              }
          }
      case ProvidersLine.HeaderEnv(name, header, variable) =>
        changed(_.withHeaderEnv(name, header, variable)).map { _ =>
          env.get(variable).foreach(value => secrets.add(Map(s"provider $name header $header" -> value)))
          val missing = if env.get(variable).exists(_.nonEmpty) then "" else noValue(variable, name)
          s"The provider $name sends the header $header with the value of the variable $variable.$missing"
        }
      case ProvidersLine.HeaderRemove(name, header) =>
        changed(_.withoutHeader(name, header)).map(_ => s"The provider $name sends no header $header.")
      case ProvidersLine.Enable(name, on) => changed(_.withProviderEnabled(name, on)).map { _ =>
          if on then s"The provider $name is enabled."
          else s"The provider $name is not enabled. A session that uses one of its models keeps it."
        }
      case ProvidersLine.Remove(name) =>
        // The checks of rule 9 come before the question, so the person confirms only a removal that can run.
        catalog.removeProvider(name).flatMap { _ =>
          if !answers.confirm(s"Type yes to delete the provider $name: its file and its list of models.") then
            Left(s"The provider $name stays.")
          else
            changed(_.removeProvider(name)).map(_ =>
              s"The provider $name is deleted. A session that uses one of its models fails at its next call until " +
                "it gets another model."
            )
        }
      case ProvidersLine.Import => importEnv()

  /** The import of the `.env` files of the folder of the store (section 9), and a line for each provider that it made,
    * each note, and the default. A file that does not read gives a note, and the other files go on.
    */
  def importEnv(): Either[String, String] =
    val (files, unread) = envFiles(store.folder)
    val before          = catalog
    // A provider whose file fails the checks exists too, so the import does not write over its file.
    val made  = EnvImport.of(files, before.providers.keySet ++ before.broken.keySet, OpenAiClient.defaultBaseUrl)
    val after = made.into(before)
    saved(before, after).map { _ =>
      made.providers.foreach { (name, file) =>
        file.key.foreach(value => secrets.add(Map(s"provider $name key" -> value)))
      }
      val lines = made.providers.map((name, file) => s"The import made the provider $name (${file.url}).") ++
        unread ++ made.notes ++
        after.settings.defaultModel.filterNot(before.settings.defaultModel.contains).map(pair =>
          s"The default model of a new session is ${pair.fullName}."
        )
      if lines.isEmpty then "The import found no .env file." else lines.mkString("\n")
    }

  // ── Helpers ──

  /** The catalog after `edit`, written to the files. */
  private def changed(edit: ModelCatalog => Either[String, ModelCatalog]): Either[String, ModelCatalog] =
    val before = catalog
    edit(before).flatMap(after => saved(before, after).map(_ => after))

  private def saved(before: ModelCatalog, after: ModelCatalog): Either[String, Unit] =
    val result = store.save(before, after)
    // The next view and the next frame read the files again.
    recent.set((Long.MinValue, ModelCatalog()))
    result

  private def known(name: String): Either[String, ProviderFile] = catalog.provider(name)

  private def fullNames(c: ModelCatalog, names: Vector[String]): String =
    names.map(n => c.findKnown(n).fold(_ => n, _.fullName)).distinct.mkString(", ")

  private def noValue(variable: String, name: String): String =
    s" The variable $variable has no value now, so each call of the provider $name fails until the client starts " +
      "with it."

  /** The text of `/models`: the enabled models of each enabled provider, with the window and the levels of the cache.
    */
  private def visibleText(c: ModelCatalog): String =
    if c.visible.isEmpty then
      "No model is enabled. Type /models --all to see each model, and /models enable NAME to enable one."
    else
      c.visible.groupBy(_.provider).toVector.sortBy(_._1).map { (provider, pairs) =>
        (provider +: pairs.sorted.map(pair => s"  ${pair.model}${factsWords(c, pair)}")).mkString("\n")
      }.mkString("\n")

  /** The text of `/models --all`: each known model of each provider, with its state. */
  private def allText(c: ModelCatalog): String =
    if c.providers.isEmpty then NoProvider
    else
      c.names.map { name =>
        val file  = c.providers(name)
        val head  = if file.enabled then name else s"$name (not enabled)"
        val known = c.knownOf(name).map { pair =>
          val state = if c.entry(pair).exists(_.enabled) then "enabled" else "not enabled"
          val gone  = c.listed.get(name).filter(_.find(pair.model).isEmpty).fold("")(_ => ", not listed")
          s"  ${pair.model}  $state$gone${factsWords(c, pair)}"
        }
        (head +: (if known.isEmpty then Vector("  no model. Type /models refresh to read its list.") else known))
          .mkString("\n")
      }.mkString("\n")

  /** The text of `/providers`: no key and no value of a header. */
  private def providersText(c: ModelCatalog): String =
    if c.providers.isEmpty then NoProvider
    else
      c.names.map { name =>
        val file    = c.providers(name)
        val state   = if file.enabled then "enabled" else "not enabled"
        val count   = file.models.values.count(_.enabled)
        val models  = s"$count enabled ${if count == 1 then "model" else "models"}"
        val fetched = c.listed.get(name).fold("not refreshed")(l => s"refreshed ${timeWords(l.fetched)}")
        val key     = file.key.map(_ => "key set").orElse(file.keyEnv.map(v => s"key from $v")).getOrElse("no key")
        val headers = (file.headers.keys ++ file.headersEnv.keys).toVector.sorted
        val named   = if headers.isEmpty then "" else s", headers ${headers.mkString(", ")}"
        s"$name  ${file.url}  $state, $models, $fetched, $key$named"
      }.mkString("\n")

  private def timeWords(millis: Long): String = TimeFormat.withZone(zone).format(Instant.ofEpochMilli(millis))

object ModelDesk:

  /** The longest time that the facts of the footer keep a catalog. */
  private val FactsMillis: Long = 1_000L

  private val TimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

  /** The text of a home folder with no provider. */
  val NoProvider: String =
    "No provider exists. Type /providers add NAME URL to add one, or /providers import to import the .env files."

  /** The text of a new model of the session (10, item 8). */
  def changedText(pair: ModelPair): String = s"The model is now ${pair.fullName}. The next step uses it."

  /** The options of a model in words, as ` with reasoning_effort "low"`, or nothing. */
  def optionWords(options: Map[String, Json]): String =
    if options.isEmpty then ""
    else " with " + options.toVector.sortBy(_._1).map((k, v) => s"$k ${v.print}").mkString(", ")

  /** The window and the levels of `pair` from the cache, in words. */
  private def factsWords(c: ModelCatalog, pair: ModelPair): String =
    val listed = c.listedOf(pair)
    val window = c.entry(pair).flatMap(_.window).orElse(listed.flatMap(_.window))
    val levels = listed.fold(Vector.empty[String])(_.levels)
    window.fold("")(w => s", window ${grouped(w)} tokens") +
      (if levels.isEmpty then "" else s", levels ${levels.mkString(" ")}")

  private def grouped(n: Long): String = "%,d".formatLocal(Locale.ROOT, n)

  /** The `.env` files of `folder` by the end of their names (section 9), and a note for each file that does not read.
    * The note names the file and not its text, because the text can hold a key.
    */
  def envFiles(folder: Path): (Vector[(String, Map[String, String])], Vector[String]) =
    if !JFiles.isDirectory(folder) then (Vector.empty, Vector.empty)
    else
      val paths = Using.resource(JFiles.list(folder))(_.iterator.asScala.toVector).filter { p =>
        val name = p.getFileName.toString
        JFiles.isRegularFile(p) && (name == ".env" || name.startsWith(".env."))
      }.sortBy(_.getFileName.toString)
      val read = paths.map(p => p.getFileName.toString.stripPrefix(".env").stripPrefix(".") -> EnvFile.read(p))
      (read.collect { case (name, Right(vars)) => name -> vars }, read.collect { case (_, Left(error)) => error })

  /** The text of `GET <url>/models` with the key and the headers of `connection`, or an error after a failure, a status
    * that is not 200, or `timeout`. The key and the headers go only to the URL of the provider (8).
    */
  def fetchModels(timeout: Duration)(connection: ProviderConnection): Either[String, String] =
    Try {
      val client = HttpClient.newBuilder().connectTimeout(timeout).build()
      try
        val request = HttpRequest.newBuilder(URI.create(connection.url.stripSuffix("/") + "/models")).timeout(timeout)
          .GET()
        connection.headers.foreach((name, value) => request.header(name, value))
        connection.key.filter(_.nonEmpty).foreach(k => request.header("Authorization", s"Bearer $k"))
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        if response.statusCode == 200 then Right(response.body)
        else Left(s"the endpoint gave the status ${response.statusCode}")
      finally client.close()
    }.toEither.left.map(e => s"the endpoint did not answer (${e.getClass.getSimpleName})").flatten
