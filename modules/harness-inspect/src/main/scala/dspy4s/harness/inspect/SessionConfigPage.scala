package dspy4s.harness.inspect

import dspy4s.harness.guest.{Access, Mode}
import dspy4s.harness.host.{ModelCatalog, ModelPair, RuntimeLimit, SavedSessionOverrides, SessionDefaults, modeName}
import dspy4s.harness.kernel.{Entry, Logged, SessionConfig, SessionId, grouped, limitLines, modeWords, sandboxLines}
import dspy4s.harness.sandbox.SandboxedShell
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import scala.util.Using

import ConfigFields.*
import Html.escape

private[inspect] object SessionConfigPage:
  def path(id: SessionId): String = s"/s/${id.value}/config"

  def page(
      store  : Store,
      id     : SessionId,
      saved  : Either[String, SavedSessionOverrides],
      catalog: ModelCatalog,
      nonce  : String,
      token  : String,
      success: Boolean,
      error  : Option[String]
  ): Either[String, String] =
    recorded(store, id).map { record =>
      val row    = store.row(id)
      val title  = row.map(_.firstMessage).filter(_.nonEmpty).getOrElse(id.value)
      val facts  = Vector(id.value) ++ row.map(_.folder).filter(_.nonEmpty)
      val status = error.map(msg => notice("error", "alert", msg))
        .orElse(Option.when(success)(notice("success", "status", "Saved session overrides."))).getOrElse("")
      val content = record.fold("<p>This session has no recorded activation.</p>") { (activation, at, current) =>
        val edit = saved.fold(
          msg => notice("error", "alert", msg),
          choice => editor(id, current, choice, catalog, token)
        )
        s"""<div class="config-grid">${actual(id, activation, at, current, catalog)}$edit</div>"""
      }
      Html.page(
        s"Configuration · ${id.value.take(8)}",
        nonce,
        Pages.header(title, facts.map(escape).mkString(" · "), Pages.views(id, None, "config")) +
          s"""<main class="config-main session-config"><h2>Session configuration</h2>$status$content</main>"""
      )
    }

  /** Updates the activation's model and goal using the later journal entries. A single sequence bounds the read. */
  private def recorded(store: Store, id: SessionId): Either[String, Option[(Long, Long, SessionConfig)]] =
    store.journal(id).flatMap { journal =>
      Using.resource(journal) { file =>
        val end = file.lastSeq
        file.lastOfKind("Activated", end).flatMap { row =>
          row.flatMap(_.logged.toOption) match
            case Some(Logged(seq, meta, Entry.Activated(_, config))) =>
              var used = config
              file.eachOfKinds(Vector("ModelChanged", "StrategyChanged", "GoalChanged"), seq, end) { change =>
                change.logged match
                  case Right(Logged(_, _, Entry.ModelChanged(choice)))  => used = used.withModel(choice)
                  case Right(Logged(_, _, Entry.StrategyChanged(name))) => used = used.copy(strategy = name)
                  case Right(Logged(_, _, Entry.GoalChanged(goal)))     => used = used.copy(goal = Some(goal))
                  case _                                                => ()
              }.map(_ => Some((seq, meta.atMillis, used)))
            case _ => Right(None)
        }
      }
    }

  private def actual(id: SessionId, seq: Long, at: Long, config: SessionConfig, catalog: ModelCatalog): String =
    val settings = config.host.flatMap(_.settings)
    val window   = ModelPair.of(config.model).flatMap { pair =>
      catalog.entry(pair).flatMap(_.window).orElse(catalog.listedOf(pair).flatMap(_.window))
    }
    val overview = Vector(
      "Model"                 -> nonEmpty(config.model.fullName, "None"),
      "Scope"                 -> SandboxedShell.pathOf(config.scope),
      "Owner"                 -> config.owner.words,
      "Turn type"             -> config.kind.toString,
      "Goal"                  -> config.goal.getOrElse("None"),
      "Mode"                  -> modeName(config.mode),
      "Tool access"           -> modeWords(config.mode),
      "Host execution"        -> (if config.hostExec then "On" else "Off"),
      "Child session ceiling" -> modeWords(config.ceiling),
      "Context strategy"      -> strategyLabel(config.strategy),
      "HTTP exchange log"     -> settings.fold("No record")(s => if s.exchangeLog then "On" else "Off")
    ) ++ window.map(n => "Configured model context" -> s"${grouped(n)} tokens")
    val options = Option.when(config.model.options.nonEmpty)(
      disclosure("Model options", pre(json(config.model.options)))
    ).getOrElse("")
    val active = s"""<p class="facts">Last activation ${Html.date(at)} · """ +
      s"""<a href="${SessionView.Entries.path(id)}#e$seq">Entry #$seq</a></p>""" +
      factList(overview) + options
    val limits = Vector("Steps per turn" -> grouped(config.steps.toLong)) ++
      config.host.toVector.flatMap(h => limitLines(h.limits)) ++
      settings.map(s => "Memory view budget (characters)" -> grouped(s.memoryViewChars.toLong))
    val sandbox = config.host.fold("")(h => disclosure("Sandbox", factList(sandboxLines(h.sandbox, ""))))
    val guard   = config.guard.rules.map { rule =>
      s"<li>${escape(rule.rule.op)} · ${escape(rule.verdict.toString)}</li>"
    }
    val guardRules = if guard.isEmpty then "" else disclosure("Approval rules", guard.mkString("<ul>", "", "</ul>"))
    val prompt     = settings.fold("<p>Base instructions have no record for this activation.</p>")(s =>
      s.instructions.fold("<p>No base instructions.</p>")(pre)
    )
    val limitNote = if config.host.isDefined then "" else "<p>Runtime limits have no record for this activation.</p>"
    s"""<div class="config-stack">${panel("Recorded settings", active)}""" +
      panel("Base instructions", prompt) +
      panel("Recorded limits", factList(limits) + limitNote + sandbox + guardRules) + "</div>"

  private def editor(
      id     : SessionId,
      current: SessionConfig,
      saved  : SavedSessionOverrides,
      catalog: ModelCatalog,
      token  : String
  ): String =
    val inherited   = current.baseline
    val choices     = saved.value
    val pending     = current.host.flatMap(_.settings).fold(saved.revision.nonEmpty)(_.revision != saved.revision)
    val pendingNote = Option.when(pending)(
      notice("warning", "status", "The saved overrides will take effect when this session opens again.")
    ).getOrElse("")
    val extra  = choices.model.filterNot(catalog.isVisible).toVector
    val models =
      option("", s"Use session model (${nonEmpty(inherited.model.fullName, "none")})", choices.model.isEmpty) +
        (catalog.visible ++ extra).map { pair =>
          val label = if extra.contains(pair) then s"${pair.fullName} (unavailable)" else pair.fullName
          option(pair.fullName, label, choices.model.contains(pair))
        }.mkString
    val strategies =
      option("", s"Use session strategy (${strategyLabel(inherited.strategy)})", choices.strategy.isEmpty) +
        SessionDefaults.workStrategies.map(s =>
          option(s.toString, strategyLabel(s), choices.strategy.contains(s))
        ).mkString
    val exchanges = option("default", "Use launch setting", choices.exchangeLog.isEmpty) +
      option("off", "Off", choices.exchangeLog.contains(false)) + option("on", "On", choices.exchangeLog.contains(true))
    val main = pendingNote +
      """<p class="facts">Close and reopen the session to apply saved changes. Clear a field to use its default.</p>""" +
      fields(
        select("model", "Model", models),
        select("strategy", "Context strategy", strategies),
        select("exchanges", "HTTP exchange log", exchanges)
      ) +
      s"""<div class="config-stack session-override-text">""" +
      textarea("instructions", "Base instructions", choices.instructions.getOrElse(""), 5) +
      textarea("options", "Model option overrides (JSON object)", json(choices.modelOptions), 4) +
      """<p class="facts">Each option overrides the value with the same name. For example, <code>reasoning_effort</code>.</p></div>"""
    val access = overrideAccess(inherited.mode, choices.access)
    val limits = Vector(
      number(
        "wall",
        "Cell wall time (minutes)",
        choices.cellWallMinutes,
        "Use launch setting",
        0,
        SessionDefaults.MaxWallMinutes
      ),
      number("unattended", "Unattended turn limit", choices.unattendedTurns, "Use launch setting", 0, Int.MaxValue)
    ) ++ RuntimeLimit.values.map { limit =>
      number(
        limit.key,
        limit.label,
        choices.limits.get(limit.key),
        if limit.key == RuntimeLimit.Steps.key then inherited.steps.toString else "Use launch setting",
        limit.min,
        limit.max
      )
    }
    val details = disclosure(
      "Tool access",
      """<p class="facts">You can restrict the session's existing access.</p>""" + fields(access*)
    ) +
      disclosure(
        "Runtime limits",
        """<p class="facts">Enter 0 to remove the wall time or unattended turn limit. A summary call limit of 0 turns summaries off.</p>""" +
          fields(limits*)
      )
    form(path(id), token, saved.revision) + panel("Session overrides", main + details) + save("Save session overrides")

  private def overrideAccess(base: Mode, chosen: Mode): Vector[String] =
    def field(key: String, label: String, ceiling: Access, value: Access, supportsRead: Boolean = false): String =
      val inherited = if ceiling == Access.None then "Off" else if ceiling == Access.Read then "Read" else "Full"
      val off       = Option.when(ceiling != Access.None || value == Access.None)(option("None", "Off", value == Access.None))
      val read      = Option.when(supportsRead && (ceiling == Access.Full || value == Access.Read))(
        option("Read", "Read", value == Access.Read)
      )
      val options = option("", s"Use session access ($inherited)", value == Access.Full) + read.mkString + off.mkString
      select(key, label, options)
    Vector(
      field("files", "Files", base.files, chosen.files, supportsRead = true),
      field("shell", "Shell", base.shell, chosen.shell),
      field("network", "Network", base.network, chosen.network),
      field("llm", "Model query tool", base.llm, chosen.llm),
      field("sessions", "Sessions", base.sessions, chosen.sessions, supportsRead = true),
      field("children", "Children", base.children, chosen.children),
      field("store", "Store", base.store, chosen.store)
    )

  private def disclosure(title: String, content: String): String =
    s"""<details class="config-reference"><summary>$title</summary>$content</details>"""

  private def notice(kind: String, role: String, text: String): String =
    s"""<p class="config-$kind" role="$role">${escape(text)}</p>"""

  private def nonEmpty(text: String, fallback: String): String = if text.isEmpty then fallback else text

  private def pre(text: String): String = s"<pre>${escape(text)}</pre>"

  private def json(options: Map[String, Json]): String =
    if options.isEmpty then "" else JsonText.pretty(Json.Object(Chunk.fromIterable(options.toVector.sortBy(_._1))))
