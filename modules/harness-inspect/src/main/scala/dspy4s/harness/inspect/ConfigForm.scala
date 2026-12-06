package dspy4s.harness.inspect

import dspy4s.harness.guest.{Access, Mode}
import dspy4s.harness.host.{
  ModelCatalog, ModelEntry, ModelPair, ProviderStore, RuntimeLimit, SessionDefaults, SessionOverrideStore,
  SessionOverrides, WorkMode
}
import dspy4s.harness.kernel.SessionId
import zio.blocks.schema.json.Json

import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import scala.util.Try

/** The configuration forms. A change uses the current files under the store lock. */
private[inspect] object ConfigForm:
  val MaxBytes       = 1024 * 1024
  val MaxPromptChars = SessionOverrides.MaxPromptChars

  def decode(bytes: Array[Byte]): Either[String, Map[String, String]] =
    val fields = String(bytes, UTF_8).split("&").toVector.map { field =>
      field.split("=", 2) match
        case Array(key, value) => Try(URLDecoder.decode(key, UTF_8) -> URLDecoder.decode(value, UTF_8)).toOption
        case _                 => None
    }
    val decoded = fields.flatten
    if decoded.size != fields.size || decoded.map(_._1).distinct.size != decoded.size then
      Left("The form could not be read. Reload the page and try again.")
    else Right(decoded.toMap)

  /** The edit page to show after a save or a validation error. */
  def selection(tab: ConfigTab, fields: Map[String, String], saved: Boolean): Map[String, String] =
    if tab != ConfigTab.Providers && tab != ConfigTab.Models then Map.empty
    else if !saved && fields.get("create").contains("1") then Map("add" -> "1")
    else
      fields.filter((key, _) => key == "provider" || (tab == ConfigTab.Models && key == "model"))
        .view.mapValues(_.trim).toMap

  def save(tab: ConfigTab, store: ProviderStore, root: Path, fields: Map[String, String]): Either[String, Unit] =
    val form = Form(fields)
    tab match
      case ConfigTab.Providers                                           => form.provider(store)
      case ConfigTab.Models                                              => form.model(store)
      case ConfigTab.Runtime if fields.get("action").contains("startup") =>
        Try(Inspector.setAutoStart(root, form.checked("startup"))).toEither
          .left.map(_ => "Could not save inspector startup for this root.")
      case _ => store.updateSettings { catalog =>
          form.current(
            store.settingsRevision,
            "The defaults changed. Review the current values and save again."
          ).flatMap {
            _ =>
              val defaults = catalog.settings.session
              tab match
                case ConfigTab.Defaults => form.defaults(catalog)
                case ConfigTab.Prompt   => form.prompts(defaults).map(s => catalog.settings.copy(session = s))
                case ConfigTab.Tools    => form.tools(defaults).map(s => catalog.settings.copy(session = s))
                case ConfigTab.Runtime  => form.runtime(defaults).map(s => catalog.settings.copy(session = s))
                case _                  => Left("Select a configuration form.")
          }
        }.map(_ => ())

  def saveSession(
      session: SessionId,
      store  : SessionOverrideStore,
      catalog: ModelCatalog,
      fields : Map[String, String]
  ): Either[String, Unit] =
    for
      revision <- fields.get("revision").toRight("Reload the session configuration and try again.")
      saved    <- store.read(session)
      selected <- Form(fields).sessionOverrides(catalog, saved.value)
      _        <- store.save(session, revision, selected)
    yield ()

  private final class Form(fields: Map[String, String]):
    private def text(key   : String): String  = fields.getOrElse(key, "")
    private def trimmed(key: String): String  = text(key).trim
    private def creating: Boolean             = text("create") == "1"
    def checked(key        : String): Boolean = text(key) == "on"

    def current(revision: String, message: String): Either[String, Unit] =
      Either.cond(fields.get("revision").contains(revision), (), message)

    def defaults(catalog: ModelCatalog) =
      val settings = catalog.settings
      for
        mode       <- WorkMode.values.find(_.key == text("mode")).toRight("Select a work mode.")
        wall       <- number("wall", "cell wall time", 0, SessionDefaults.MaxWallMinutes)
        unattended <- number("unattended", "unattended turn limit", 0, Int.MaxValue)
        selected   <- fields.get("model").toRight("Select a default model.")
        model      <-
          if selected.isEmpty then Right(None)
          else if settings.defaultModel.exists(_.fullName == selected) then Right(settings.defaultModel)
          else catalog.visible.find(_.fullName == selected).map(Some(_)).toRight("Select an enabled default model.")
      yield settings.copy(
        defaultModel = model,
        session = settings.session.copy(
          mode = mode,
          memorySummaries = checked("memory"),
          cellWallMinutes = wall,
          unattendedTurns = unattended
        )
      )

    def prompts(defaults: SessionDefaults): Either[String, SessionDefaults] =
      def prompt(key: String): Either[String, Option[String]] =
        val value = text(key).replace("\r\n", "\n")
        Either.cond(
          value.length <= MaxPromptChars,
          Option.when(value.trim.nonEmpty)(value),
          s"Use up to $MaxPromptChars characters in each instruction field."
        )
      for
        work       <- prompt("work")
        controller <- prompt("controller")
      yield defaults.copy(workInstructions = work, controllerInstructions = controller)

    def tools(defaults: SessionDefaults): Either[String, SessionDefaults] =
      def access(key: String, allowed: Vector[Access]): Either[String, Access] =
        allowed.find(_.toString == text(key)).toRight("Select an access level for each work capability.")
      for
        files <- access("files", Vector(Access.None, Access.Read, Access.Full))
        shell <- access("shell", Vector(Access.None, Access.Full))
        llm   <- access("llm", Vector(Access.None, Access.Full))
        store <- access("store", Vector(Access.None, Access.Full))
      yield defaults.copy(workAccess = defaults.workAccess.copy(files = files, shell = shell, llm = llm, store = store))

    private def limitsFrom(initial: Map[String, Int]): Either[String, Map[String, Int]] =
      RuntimeLimit.values.foldLeft[Either[String, Map[String, Int]]](Right(initial)) {
        (parsed, limit) =>
          for
            current <- parsed
            value   <- number(limit.key, limit.label, limit.min, limit.max)
          yield value.fold(current - limit.key)(n => current.updated(limit.key, n))
      }
    private def strategy =
      SessionDefaults.workStrategies.find(_.toString == text("strategy")).toRight("Select a context strategy.")

    private def logging: Either[String, Option[Boolean]] =
      text("exchanges") match
        case "default" => Right(None)
        case "on"      => Right(Some(true))
        case "off"     => Right(Some(false))
        case _         => Left("Select an HTTP logging option.")

    def runtime(defaults: SessionDefaults): Either[String, SessionDefaults] =
      for
        overrides <- limitsFrom(defaults.limitOverrides)
        context   <- strategy
        exchanges <- logging
      yield defaults.copy(workStrategy = context, limitOverrides = overrides, exchangeLog = exchanges)

    def sessionOverrides(catalog: ModelCatalog, saved: SessionOverrides): Either[String, SessionOverrides] =
      def access(key: String): Either[String, Access] =
        if text(key).isEmpty then Right(Access.Full)
        else Access.values.find(_.toString == text(key)).toRight("Select an available access level.")
      val name         = text("model")
      val instructions = text("instructions").replace("\r\n", "\n")
      for
        model <-
          if name.isEmpty then Right(None)
          else
            (catalog.visible ++ saved.model).find(_.fullName == name).map(Some(_))
              .toRight("Select an enabled model.")
        options   <- jsonOptions("options", "model options")
        context   <- if text("strategy").isEmpty then Right(None) else strategy.map(Some(_))
        exchanges <- logging
        wall      <- number("wall", "cell wall time", 0, SessionDefaults.MaxWallMinutes)
        turns     <- number("unattended", "unattended turn limit", 0, Int.MaxValue)
        limits    <- limitsFrom(saved.limits)
        files     <- access("files")
        shell     <- access("shell")
        network   <- access("network")
        llm       <- access("llm")
        sessions  <- access("sessions")
        children  <- access("children")
        store     <- access("store")
      yield SessionOverrides(
        model,
        options.getOrElse(Map.empty),
        Mode(files, shell, network, llm, sessions, children, store),
        context,
        Option.when(instructions.trim.nonEmpty)(instructions),
        exchanges,
        wall,
        turns,
        limits
      )

    def provider(store: ProviderStore): Either[String, Unit] =
      val name = trimmed("provider")
      store.updateProvider(name) { catalog =>
        for
          before <-
            if creating then catalog.addProvider(name, trimmed("url"), None)
            else checkProvider(store, name).map(_ => catalog)
          after <- text("action") match
                     case "provider" =>
                       for
                         url     <- if trimmed("url").isEmpty then Right(before) else before.withUrl(name, trimmed("url"))
                         enabled <- url.withProviderEnabled(name, checked("enabled")).left.map(defaultHint)
                         auth    <- text("auth") match
                                   case "keep"  => Right(enabled)
                                   case "clear" => enabled.withKey(name, "")
                                   case "key"   =>
                                     val key = text("key")
                                     if key.trim.isEmpty || key.exists(c => c == '\r' || c == '\n') then
                                       Left("Enter an API key.")
                                     else enabled.withKey(name, key)
                                   case "env" => enabled.withKeyEnv(name, trimmed("keyEnv"))
                                   case _     => Left("Select an authentication option.")
                       yield auth
                     case "header" if !creating =>
                       val header = trimmed("header")
                       text("source") match
                         case "value" => before.withHeader(name, header, text("headerValue"))
                         case "env"   => before.withHeaderEnv(name, header, trimmed("headerEnv"))
                         case "clear" => before.withoutHeader(name, header)
                         case _       => Left("Select a header action.")
                     case _ => Left("Select a provider form.")
          file <- after.providers.get(name).toRight("Select a provider.")
        yield file
      }

    def model(store: ProviderStore): Either[String, Unit] =
      val name = trimmed("provider")
      val id   = trimmed("model")
      val pair = ModelPair(name, id)
      store.updateProvider(name) { catalog =>
        for
          provider <- catalog.providers.get(name).toRight("Select a provider.")
          _        <-
            if creating then
              Either.cond(!provider.models.contains(id), (), "This model is already configured. Open it to edit.")
            else
              checkProvider(store, name).flatMap(_ =>
                Either.cond(catalog.knownOf(name).contains(pair), (), "Select a model.")
              )
          window <- trimmed("window") match
                      case ""    => Right(None)
                      case value =>
                        value.toLongOption.filter(_ > 0).map(Some(_)).toRight("Enter a positive context window.")
          native <- text("native") match
                      case "auto" => Right(None)
                      case "yes"  => Right(Some(true))
                      case "no"   => Right(Some(false))
                      case _      => Left("Select a native reasoning option.")
          options <- jsonOptions("options", "session options")
          summary <- if checked("reset-summary") then Right(None) else jsonOptions("summary", "summary options")
          enabled  = checked("enabled")
          _       <- Either.cond(
                 enabled || !catalog.settings.defaultModel.contains(pair),
                 (),
                 "Select another default model on the Defaults tab first."
               )
          before = provider.models.getOrElse(id, ModelEntry())
          after  = before.copy(
                    enabled = enabled,
                    window = window,
                    nativeReasoning = native,
                    options = options.getOrElse(before.options),
                    summaryOptions = if checked("reset-summary") then None else summary.orElse(before.summaryOptions)
                  )
        yield provider.copy(models = provider.models.updated(id, after))
      }

    private def checkProvider(store: ProviderStore, name: String): Either[String, Unit] =
      current(store.providerRevision(name), "The provider file changed. Review the current values and save again.")

    private def defaultHint(message: String): String =
      message.replace(ModelCatalog.DefaultHint, "Select another default model on the Defaults tab first.")

    private def jsonOptions(key: String, label: String): Either[String, Option[Map[String, Json]]] =
      if trimmed(key).isEmpty then Right(None)
      else
        Json.parse(text(key)) match
          case Right(obj: Json.Object) => Right(Some(obj.fields.toMap))
          case _                       => Left(s"Enter a JSON object for the $label.")

    private def number(key: String, label: String, min: Int, max: Int): Either[String, Option[Int]] =
      fields.get(key) match
        case Some("")    => Right(None)
        case Some(value) => value.toIntOption.filter(n => n >= min && n <= max).map(Some(_))
            .toRight(s"${label.capitalize} must be a whole number from $min to $max.")
        case None => Left(s"The form is missing the field for $label.")
