package dspy4s.harness.inspect

import dspy4s.adapters.{ChatAdapter, ViewAdapter}
import dspy4s.adapters.contracts.AdapterInvocation
import dspy4s.core.contracts.{History, RuntimeContext}
import dspy4s.core.data.Example
import dspy4s.harness.{ApiText, Harness, HarnessLimits, PolicyAdapter, PolicyInput, Secrets}
import dspy4s.harness.guest.{Access, Mode}
import dspy4s.harness.host.{
  Controller, ModelCatalog, ModelEntry, ModelPair, ProviderFile, ProviderStore, RuntimeLimit, SessionDefaults,
  WorkMode, WorkRuntime, WorkTask
}
import dspy4s.harness.kernel.{TurnLimit, grouped}
import dspy4s.harness.repl.ApiReference
import dspy4s.harness.sandbox.Backends
import dspy4s.lm.contracts.{LmRequest, MessageRole}
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import java.net.{URI, URLEncoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import ConfigFields.*
import Html.escape

private[inspect] enum ConfigTab(val key: String, val label: String) derives CanEqual:
  case Defaults  extends ConfigTab("defaults", "Defaults")
  case Providers extends ConfigTab("providers", "Providers")
  case Models    extends ConfigTab("models", "Models")
  case Prompt    extends ConfigTab("prompt", "System prompt")
  case Tools     extends ConfigTab("tools", "Tools")
  case Runtime   extends ConfigTab("runtime", "Modes and limits")

  def path: String                                 = if this == Defaults then "/config" else s"/config/$key"
  def formPath: String                             = s"/config/$key"
  def location(query: Map[String, String]): String =
    if query.isEmpty then path
    else
      path + query.toVector.sortBy(_._1).map((k, v) => s"$k=${URLEncoder.encode(v, UTF_8)}")
        .mkString("?", "&", "")

/** The configuration of a CLI launch. Provider and model facts come from the same files that the CLI reads. */
private[inspect] final class ConfigPages(root: Path, home: Path):
  val store: ProviderStore = ProviderStore.of(home)
  private lazy val backend = Backends.detect()

  def page(tab: ConfigTab, nonce: String, token: String, query: Map[String, String], error: Option[String]): String =
    val revision =
      if tab == ConfigTab.Providers || tab == ConfigTab.Models then
        query.get("provider").fold("gone")(store.providerRevision)
      else store.settingsRevision
    val (catalog, problems) = store.read()
    val tabs                = ConfigTab.values.map { item =>
      val current = if tab == item then " aria-current=\"page\"" else ""
      s"""<a href="${item.path}"$current>${item.label}</a>"""
    }.mkString
    val warning = Option.when(problems.nonEmpty)(
      "<p class=\"config-warning\" role=\"status\">Some configuration files could not be read. " +
        "Check the settings folder or run <code>/providers</code>.</p>"
    ).getOrElse("")
    val status = error.map(message => s"""<p class="config-error" role="alert">${escape(message)}</p>""")
      .orElse(Option.when(query.get("saved").contains("1")) {
        val message = if tab == ConfigTab.Defaults then "Saved harness defaults." else "Saved configuration."
        s"""<p class="config-success" role="status">$message</p>"""
      }).getOrElse("")
    val session = catalog.settings.session
    val content = tab match
      case ConfigTab.Defaults  => defaults(catalog, token, revision)
      case ConfigTab.Providers => providers(catalog, token, revision, query)
      case ConfigTab.Models    => models(catalog, token, revision, query)
      case ConfigTab.Prompt    => prompts(session, token, revision)
      case ConfigTab.Tools     => tools(session, token, revision)
      case ConfigTab.Runtime   => runtime(session, token, revision)
    Html.page(
      s"${tab.label} · Harness configuration",
      nonce,
      s"""<header class="bar config-bar">${Html.navigation("/config")}<h1>Harness configuration</h1>""" +
        s"""<div class="facts">${escape(store.folder.toString)}</div>""" +
        s"""<nav class="config-tabs" aria-label="Harness configuration">$tabs</nav></header>""" +
        s"""<main class="config-main">$warning$status$content</main>"""
    )

  private def defaults(catalog: ModelCatalog, token: String, revision: String): String =
    val current = catalog.settings.session
    val chosen  = catalog.settings.defaultModel
    val missing = chosen.filterNot(catalog.startModel.contains)
    val offline = missing.fold("")(pair => option(pair.fullName, s"${pair.fullName} (unavailable)", true))
    val options = option("", "No default model", chosen.isEmpty) + offline + catalog.visible.map { pair =>
      option(pair.fullName, pair.fullName, chosen.contains(pair))
    }.mkString
    val modes       = WorkMode.values.map(m => option(m.key, m.label, m == current.mode)).mkString
    val unavailable = missing.fold("")(pair =>
      s"""<p class="config-warning">${escape(
          pair.fullName
        )} is unavailable. Select an enabled model to use at startup.</p>"""
    )
    val checked = if current.memorySummaries then " checked" else ""
    val minutes = HarnessLimits().cellWallTime.map(_.toMinutes.toString).getOrElse("0")
    s"""<p class="config-intro">The next CLI launch uses these defaults. Command-line options take priority.""" +
      s"""</p>$unavailable""" + form(ConfigTab.Defaults.formPath, token, revision) +
      """<section class="config-panel"><h2>New sessions</h2><div class="config-fields">""" +
      s"""<label>Default model<select name="model">$options</select></label>""" +
      s"""<label>Work session mode<select name="mode">$modes</select></label></div></section>""" +
      """<section class="config-panel"><h2>Turn limits</h2><div class="config-fields">""" +
      number("wall", "Cell wall time (minutes)", current.cellWallMinutes, minutes, 0, SessionDefaults.MaxWallMinutes) +
      number(
        "unattended",
        "Unattended turn limit",
        current.unattendedTurns,
        TurnLimit.DefaultTurns.toString,
        0,
        Int.MaxValue
      ) +
      """</div><p class="facts" id="limit-help">Leave a field blank to use its built-in default. Enter 0 to remove the limit.</p>""" +
      s"""<label class="config-toggle"><input name="memory" type="checkbox"$checked> Enable memory summaries</label>""" +
      "</section>" + save("Save defaults")

  private def providers(catalog: ModelCatalog, token: String, revision: String, query: Map[String, String]): String =
    val tab    = ConfigTab.Providers
    val picked = query.get("provider").flatMap(name => catalog.providers.get(name).map(name -> _))
    if query.get("add").contains("1") then
      back(tab) + providerForm(None, token, revision)
    else if picked.isDefined then
      back(tab) + providerForm(picked, token, revision)
    else
      val visible    = catalog.visible.groupBy(_.provider)
      val default    = catalog.startModel.map(_.provider)
      val configured = catalog.names.map { name =>
        val file  = catalog.providers(name)
        val state = if !file.enabled then "Disabled" else if default.contains(name) then "Default" else "Enabled"
        Vector(
          code(name),
          state,
          code(origin(file)),
          escape(auth(file)),
          visible.getOrElse(name, Vector.empty).size.toString,
          catalog.listed.get(name).fold("—")(cache => Html.date(cache.fetched)),
          link(tab, Map("provider" -> name), "Edit")
        )
      }
      s"""<p>${link(tab, Map("add" -> "1"), "Add provider")}</p>""" +
        (if configured.isEmpty then "<p>No providers are configured.</p>"
         else
           table(
             Vector(
               "Provider",
               "Status",
               "Endpoint host",
               "Authentication",
               "Enabled models",
               "Catalog refreshed",
               "Settings"
             ),
             configured
           ))

  private def origin(file: ProviderFile): String =
    val url  = URI.create(file.url)
    val port = Option.when(url.getPort != -1)(s":${url.getPort}").getOrElse("")
    s"${url.getScheme}://${url.getHost}$port"

  private def envStatus(variable: String): String =
    val state = if sys.env.get(variable).exists(_.nonEmpty) then "set" else "missing"
    s"$variable ($state)"

  private def auth(file: ProviderFile): String =
    file.keyEnv.map(envStatus).getOrElse(if file.key.exists(_.nonEmpty) then "Key in provider file" else "No API key")

  private def providerForm(picked: Option[(String, ProviderFile)], token: String, revision: String): String =
    val tab      = ConfigTab.Providers
    val file     = picked.map(_._2)
    val provider = picked.fold(hidden("create", "1") + input("provider", "Provider name", attributes = "required")) {
      (name, _) => hidden("provider", name)
    }
    val title        = picked.fold("Add provider")(_._1)
    val endpointHelp = file.fold("")(f =>
      s"""<p class="facts">Current endpoint host ${code(
          origin(f)
        )}. Leave the URL blank to keep the current endpoint.</p>"""
    )
    val endpoint = input(
      "url",
      if picked.isDefined then "New endpoint URL" else "Endpoint URL",
      "url",
      placeholder = "https://api.example.com/v1",
      attributes = if picked.isEmpty then "required" else ""
    )
    val methods = Vector(
      "keep"  -> (if picked.isEmpty then "No API key" else "Keep current authentication"),
      "env"   -> "Use an environment variable",
      "key"   -> "Store a new API key",
      "clear" -> "Clear the API key"
    ).map((key, label) => option(key, label, key == "keep")).mkString
    val credentials = s"""<p class="facts">${escape(file.fold("No API key")(auth))}</p>""" +
      fields(
        select("auth", "API key source", methods),
        input(
          "keyEnv",
          "API key environment variable",
          placeholder = "PROVIDER_API_KEY",
          attributes = "autocomplete=\"off\""
        ),
        input("key", "New API key", "password", attributes = "autocomplete=\"new-password\"")
      )
    val profile = form(tab.formPath, token, revision) + hidden("action", "provider") +
      panel(
        escape(title),
        endpointHelp + fields(provider, endpoint) + toggle("enabled", "Enable provider", file.forall(_.enabled))
      ) +
      panel("Authentication", credentials) + save(if picked.isDefined then "Save provider" else "Add provider")
    val headers = picked.fold("") { (name, value) =>
      val rows = (value.headers.keys ++ value.headersEnv.keys).toVector.sorted.map { header =>
        Vector(code(header), escape(value.headersEnv.get(header).fold("Value in provider file")(envStatus)))
      }
      val list    = if rows.isEmpty then "" else table(Vector("Header", "Value source"), rows)
      val actions = option("value", "Store a value", true) +
        option("env", "Use an environment variable", false) + option("clear", "Remove header", false)
      val suggestions = (value.headers.keys ++ value.headersEnv.keys).toVector.sorted.map(k =>
        option(k, k, false)
      ).mkString
      form(tab.formPath, token, revision) + hidden("action", "header") + hidden("provider", name) +
        panel(
          "Request headers",
          list +
            s"""<datalist id="header-names">$suggestions</datalist>""" +
            fields(
              input("header", "Header name", attributes = """required list="header-names" """),
              select("source", "Header action", actions),
              input("headerValue", "New header value", "password", attributes = "autocomplete=\"new-password\""),
              input("headerEnv", "Header environment variable", attributes = "autocomplete=\"off\"")
            )
        ) + save("Save header")
    }
    s"""<div class="config-stack">$profile$headers</div>"""

  private def models(catalog: ModelCatalog, token: String, revision: String, query: Map[String, String]): String =
    val tab    = ConfigTab.Models
    val known  = catalog.known
    val picked =
      for
        provider <- query.get("provider")
        model    <- query.get("model")
        pair      = ModelPair(provider, model)
        if catalog.knownOf(provider).contains(pair)
      yield pair
    if catalog.names.isEmpty then
      s"""<p>${link(ConfigTab.Providers, Map("add" -> "1"), "Add a provider")} to configure its models.</p>"""
    else if picked.isDefined || query.get("add").contains("1") then
      back(tab) + modelForm(catalog, picked, token, revision)
    else if known.isEmpty then
      s"""<p>${link(tab, Map("add" -> "1"), "Add model")}</p><p>No models are listed.</p>"""
    else
      val visible = catalog.visible.toSet
      val default = catalog.startModel
      val rows    = known.sortBy(pair => (!default.contains(pair), !visible(pair), pair)).map { pair =>
        val entry  = catalog.entry(pair)
        val cached = catalog.listedOf(pair)
        val state  =
          if default.contains(pair) then "Default"
          else if visible(pair) then "Enabled"
          else if !catalog.providers(pair.provider).enabled then "Provider disabled"
          else if entry.isDefined then "Disabled"
          else "Discovered"
        val native = entry.flatMap(_.nativeReasoning).fold("Unknown")(on => if on then "Yes" else "No")
        Vector(
          code(pair.fullName),
          state,
          entry.flatMap(_.window).orElse(cached.flatMap(_.window)).fold("—")(grouped),
          native,
          effort(entry, ModelCatalog.startOptions),
          effort(entry, ModelCatalog.summaryOptions),
          escape(cached.map(_.levels).filter(_.nonEmpty).fold("—")(_.mkString(", "))),
          link(tab, Map("provider" -> pair.provider, "model" -> pair.model), "Edit")
        )
      }
      val headers = Vector(
        "Model",
        "Status",
        "Context (tokens)",
        "Native reasoning",
        "Default effort",
        "Summary effort",
        "Effort levels",
        "Settings"
      )
      s"""<div class="config-actions"><label class="config-search">Filter models <input type="search" data-model-filter></label>""" +
        s"""${link(tab, Map("add" -> "1"), "Add model")}</div>""" +
        table(headers, rows, "config-models") +
        """<p data-no-models role="status" hidden>No models match the filter.</p>"""

  private def modelForm(catalog: ModelCatalog, pair: Option[ModelPair], token: String, revision: String): String =
    val entry  = pair.flatMap(catalog.entry)
    val cached = pair.flatMap(catalog.listedOf)
    val title  = pair.fold("Add model")(_.fullName)
    val model  = pair.fold(
      hidden("create", "1") + select("provider", "Provider", catalog.names.map(n => option(n, n, false)).mkString) +
        input("model", "Model ID", attributes = "required")
    )(p => hidden("provider", p.provider) + hidden("model", p.model))
    val native    = entry.flatMap(_.nativeReasoning)
    val reasoning = option("auto", "Detect automatically", native.isEmpty) +
      option("yes", "Yes", native.contains(true)) + option("no", "No", native.contains(false))
    val context = number(
      "window",
      "Context window (tokens)",
      entry.flatMap(_.window),
      cached.flatMap(_.window).fold("Provider value")(_.toString),
      1,
      Long.MaxValue
    )
    val levels = cached.map(_.levels).filter(_.nonEmpty).fold("")(values =>
      s"""<p class="facts">Provider effort levels ${escape(values.mkString(", "))}</p>"""
    )
    val secrets = Secrets.known(
      sys.env,
      catalog.providers.toVector.flatMap { (name, file) =>
        val key     = file.key.orElse(file.keyEnv.flatMap(sys.env.get)).map(v => s"$name key" -> v)
        val headers = file.headers ++
          file.headersEnv.flatMap((header, variable) => sys.env.get(variable).map(header -> _))
        key.toVector ++ headers.map((header, value) => s"$name header $header" -> value)
      }.toMap
    )
    def json(values: Option[Map[String, Json]]): String =
      values.fold("") { options =>
        val value = Json.Object(Chunk.fromIterable(options.toVector.sortBy(_._1)))
        // A blank input keeps the original settings when a value contains a credential.
        if secrets.maskJson(value).equals(value) then JsonText.pretty(value) else ""
      }
    val details = fields(model, context, select("native", "Native reasoning", reasoning)) +
      toggle("enabled", "Enable model", entry.map(_.enabled).getOrElse(pair.isEmpty))
    val options = levels +
      """<p class="facts">Use JSON objects. Set <code>reasoning_effort</code> in either field. Leave a field blank """ +
      """to keep its stored options. Use <code>{}</code> for an empty object.</p>""" +
      fields(
        textarea("options", "Session options", json(entry.map(_.options)), rows = 5),
        textarea("summary", "Memory summary options", json(entry.flatMap(_.summaryOptions)), rows = 5)
      ) + toggle("reset-summary", "Restore built-in summary options", checked = false)
    form(ConfigTab.Models.formPath, token, revision) + panel(escape(title), details) + panel("Model options", options) +
      save(if pair.isDefined then "Save model" else "Add model")

  private def effort(entry: Option[ModelEntry], options: ModelEntry => Map[String, Json]): String =
    entry.flatMap(e => options(e).get(ModelCatalog.EffortKey)).collect { case Json.String(level) => escape(level) }
      .getOrElse("—")

  private def prompts(defaults: SessionDefaults, token: String, revision: String): String =
    def template(instructions: String, task: WorkTask, mode: Mode): String =
      val signature  = Harness.policySignature[WorkTask](instructions)
      val input      = PolicyInput(task, ApiText.of(mode), "", "", "", History.empty)
      val fields     = signature.layout.inputFields.map(_.name).toSet
      val values     = Example(signature.inputShape.encode(input), fields)
      val invocation = AdapterInvocation(signature.layout, Vector.empty, values, LmRequest(""))
      val adapter    = ViewAdapter(signature.view, PolicyAdapter(ChatAdapter()))
      adapter.format(invocation)(using RuntimeContext()).toOption
        .flatMap(_.messages.find(_.role == MessageRole.System).flatMap(_.text))
        .fold("<p>Could not render the prompt template.</p>")(text =>
          Instructions.systemHtml(text).getOrElse(s"<pre>${escape(text)}</pre>") +
            s"""<details class="config-reference"><summary>Full system message</summary><pre>${escape(
                text
              )}</pre></details>"""
        )

    val work = defaults.workCapabilities
    val task = WorkTask.Chat(
      "[work folder]",
      "[session ID]",
      WorkRuntime.personGuard(work).rules.nonEmpty,
      "[Shell rules for the session mode and sandbox]",
      Vector.empty,
      None,
      person = true
    )
    val controller = WorkTask.Control("[home folder]")
    val edit       = form(ConfigTab.Prompt.formPath, token, revision) + panel(
      "Base instructions",
      """<p class="facts">The next CLI launch uses these instructions. Clear a field to restore its built-in text.</p>""" +
        s"""<div class="config-stack">${textarea("work", "Work session", defaults.workPrompt, rows = 7)}""" +
        s"""${textarea("controller", "Controller", defaults.controllerPrompt, rows = 7)}</div>"""
    ) + save("Save instructions")
    s"""<div class="config-stack">$edit<p class="facts">The previews use example paths.</p><div class="config-grid">""" +
      panel("Work session preview", template(defaults.workPrompt, task, work)) +
      panel("Controller preview", template(defaults.controllerPrompt, controller, Controller.mode)) + "</div></div>"

  private def tools(defaults: SessionDefaults, token: String, revision: String): String =
    def reference(mode: Mode): String =
      val source = ApiReference(mode)
      val calls  = Prompt.calls(source).map { call =>
        s"""<details><summary>${code(s"api.${call.name}")}</summary>""" +
          s"""<pre>${escape(call.signature)}</pre><div class="md">${Markdown.html(call.doc)}</div></details>"""
      }.mkString
      s"""<div class="config-tool-list">$calls</div><details class="config-reference">""" +
        s"""<summary>Full guest API reference</summary><pre>${escape(source)}</pre></details>"""

    def levels(key: String, label: String, current: Access, available: Access*): String =
      select(key, label, available.map(a => option(a.toString, access(a), a == current)).mkString)
    val chosen = defaults.workAccess
    val edit   = form(ConfigTab.Tools.formPath, token, revision) + panel(
      "Work session tool access",
      """<p class="facts">The work mode limits access. The shell also needs full file access.</p>""" +
        fields(
          levels("files", "Files", chosen.files, Access.Full, Access.Read, Access.None),
          levels("shell", "Shell", chosen.shell, Access.Full, Access.None),
          levels("llm", "Model query tool", chosen.llm, Access.Full, Access.None),
          levels("store", "Store", chosen.store, Access.Full, Access.None)
        )
    ) + save("Save tool access")
    s"""<div class="config-stack">$edit<div class="config-grid">${panel(
        "Work session",
        reference(defaults.workCapabilities)
      )}""" +
      s"""${panel("Controller", reference(Controller.mode))}</div></div>"""

  private def access(a: Access): String =
    a match
      case Access.Full => "Full"
      case Access.Read => "Read"
      case Access.None => "Off"

  private def runtime(defaults: SessionDefaults, token: String, revision: String): String =
    val work                                           = defaults.workCapabilities
    val modes                                          = Vector(work, Controller.mode, Controller.ceiling)
    val capabilities: Vector[(String, Mode => Access)] = Vector(
      "Files"            -> (_.files),
      "Shell"            -> (_.shell),
      "Network"          -> (_.network),
      "Model query tool" -> (_.llm),
      "Sessions"         -> (_.sessions),
      "Children"         -> (_.children),
      "Store"            -> (_.store)
    )
    val modeRows = capabilities.map((name, field) => name +: modes.map(mode => access(field(mode))))
    val host     = Vector(
      "Work session mode"           -> defaults.mode.label,
      "Controller memory"           -> strategyLabel(Controller.config(home, "", defaults.limits).strategy),
      "Sandbox backend"             -> backend.map(_.name).getOrElse("Unavailable"),
      "Effective HTTP exchange log" -> (if defaults.exchangesEnabled(sys.env) then "On" else "Off")
    )
    val matrix = table(
      Vector("Capability", "Work session", "Controller", "Controller child ceiling"),
      modeRows :+ Vector("Host execution", "Off by default", "Off", "Off")
    )
    val hostExecution =
      s"""<p class="facts">To enable it for one launch, open a work session with ${code("--host-exec")}. """ +
        s"""Use ${code("/allow")} for a single pending call or to pick one in the terminal. """ +
        s"""To approve a host command by number, use ${code("/allow N once")}.</p>"""
    val limits = RuntimeLimit.values.toVector.map { limit =>
      number(
        limit.key,
        limit.label,
        defaults.limitOverrides.get(limit.key),
        limit.builtin.toString,
        limit.min,
        limit.max
      )
    }
    val strategies =
      SessionDefaults.workStrategies.map(s => option(s.toString, strategyLabel(s), s == defaults.workStrategy)).mkString
    val logging = option("default", "Use the process default", defaults.exchangeLog.isEmpty) +
      option("on", "On", defaults.exchangeLog.contains(true)) +
      option("off", "Off", defaults.exchangeLog.contains(false))
    val edit = form(ConfigTab.Runtime.formPath, token, revision) +
      panel(
        "New CLI launches",
        fields(
          select("strategy", "Work context strategy", strategies),
          select("exchanges", "HTTP exchange log", logging)
        ) +
          """<p class="facts"><code>DSPY_EXCHANGES=off</code> turns off HTTP exchange logging.</p>"""
      ) +
      panel(
        "Runtime limits",
        """<p class="facts">Leave a field blank to use its built-in value.</p>""" +
          fields(limits*)
      ) + save("Save runtime settings")
    val startup = form(ConfigTab.Runtime.formPath, token, revision) + hidden("action", "startup") +
      panel(
        "Inspector startup",
        toggle("startup", "Start the inspector for this root on CLI launch", Inspector.autoStart(root))
      ) +
      save("Save inspector startup")
    s"""<div class="config-stack"><div class="config-grid">$edit<div class="config-stack">""" +
      panel("Runtime settings", factList(host)) + panel("Capabilities", matrix + hostExecution) +
      startup + "</div></div></div>"

  private def link(tab: ConfigTab, query: Map[String, String], label: String): String =
    s"""<a href="${escape(tab.location(query))}">$label</a>"""

  private def back(tab: ConfigTab): String =
    s"""<p>${link(tab, Map.empty, s"All ${tab.label.toLowerCase(java.util.Locale.ROOT)}")}</p>"""

  private def table(headers: Vector[String], rows: Vector[Vector[String]], css: String = ""): String =
    val head = headers.map(text => s"<th scope=\"col\">${escape(text)}</th>").mkString
    val body = rows.map(_.map(text => s"<td>$text</td>").mkString("<tr>", "", "</tr>")).mkString
    s"""<div class="config-table $css"><table><thead><tr>$head</tr></thead><tbody>$body</tbody></table></div>"""
