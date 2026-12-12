package dspy4s.harness.cli

import dspy4s.harness.host.jobName
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.{Command, EffectId, GrantLifetime, GuardRule, JobSelector, RequestId, SessionId}
import dspy4s.harness.kernel.{ModelChoice, Position, SessionOutcome, SessionState}

/** A line that the person types (CODE_HARNESS_DESIGN.md, 10.3 and 5.5). */
enum Line derives CanEqual:

  /** A message to the session. */
  case Message(text: String)

  /** `/stop`: the Stop control of 10.3. */
  case Stop

  /** `/stopall`: the Stop all control of 10.3. */
  case StopAll

  /** `/allow [N] [once|turn|session]`: the answer to the pending calls (5.5). With `call`, only the call whose number
    * is `call`: the `seq` of the entry that asked for it, which the prompt and `/status` show. With no number, a sole
    * pending host command can be approved once. If several calls wait and include a host command, choose one.
    * Otherwise, with no number, approve each pending call.
    */
  case Allow(lifetime: GrantLifetime, call: Option[Long])

  /** `/jobs`: the jobs of the session with their names and their status (10.3). */
  case Jobs

  /** `/stopjob ID`: the stop of the job `job`, whose name `jobName` gives, for example `12.0` (10.3). */
  case StopJob(job: EffectId)

  /** `/status`: the folder, where the turn stands, the pending calls with their numbers, the grants, and the jobs. */
  case Status

  /** `/config`: each setting that acts on the session and on its turns (`configText`). It changes nothing. */
  case Config

  /** `/reasoning-display` and `/reasoning-display off`, `line`, `short` or `full`: how much of the reasoning of a step
    * the client shows. With no view, the client shows the view now. Until 2026-12-02 this was `/reasoning`, and that
    * name now sets the reasoning effort (`Effort`), so each name says what it changes.
    */
  case Reasoning(view: Option[ReasoningView])

  /** `/show ID`: a cell (`12`) or a call (`12.0`) of the session in full, for the line editor (CLI_SCREEN.md, 3). */
  case Show(id: String)

  /** `/reasoning` and `/reasoning LEVEL`: the reasoning effort of the model of the session (CLI_SCREEN.md, 14.4). With
    * no level, the client shows the effort and the levels of the model. With a level, it sends `ChangeModel`, and the
    * next step uses the level. The terminal also saves the level for new sessions with that model.
    */
  case Effort(level: Option[String])

  /** `/goal`, `/goal on [N]`, `/goal off` and `/goal set TEXT`: the goal and the goal loop of the session (8.5). */
  case Goal(goal: GoalLine)

  /** `/model` and `/model NAME`: the model of the session (docs/code-harness/PROVIDERS.md, 6.1). With no name, the
    * client shows the model and the enabled models. With a name, it sends `ChangeModel` with the pair that the name
    * search finds, and the next step uses it.
    */
  case Model(name: Option[String])

  /** `/strategy` and `/strategy NAME`: the context strategy of the session (CODE_HARNESS_CONTEXT.md, 8.1, rule 9). With
    * no name, the client shows the strategy and what each strategy keeps (`strategyText`). With a name, it sends
    * `ChangeStrategy` with the strategy of the name (`strategyNamed`), and the next step uses it.
    */
  case Strategy(name: Option[String])

  /** `/models` and its words: the lists of the models and the edits of the models in the provider files (6.2). */
  case Models(line: ModelsLine)

  /** `/providers` and its words: the list of the providers and the edits of the provider files (6.3). */
  case Providers(line: ProvidersLine)

  /** `/help`: the commands, one line each. */
  case Help

  /** `/inspect [on|off]` sets automatic startup for the root. With no argument it turns on the inspector. */
  case Inspect(on: Boolean)

  /** `/close`: the end of the session with an outcome (8.7). `/close` and `/close parked` give `Parked`,
    * `/close merged` gives `Merged`, `/close abandoned REASON` gives `Abandoned(REASON)`, and `/close replaced ID`
    * gives `Replaced(ID)`. With a desk, the client shows the release plan, and the host runs it before the end.
    */
  case Close(outcome: SessionOutcome, reason: String)

  /** `/sessions`: the cards of the sessions of the host (8.7). It needs a desk. */
  case Sessions

  /** `/open ID`: the client shows the session `ID` (8.7). It needs a desk. */
  case Open(session: SessionId)

  /** `/controller`: the client shows the controller again (8.7). It needs a desk. */
  case Controller

  /** `/reopen ID`: the session `ID`, which has ended, opens again (8.7). `/open` of an ended session only says so. It
    * needs a desk.
    */
  case Reopen(session: SessionId)

  /** `/quit`: the end of the client. The session stays open for a later client, and the client prints the way back to
    * it (`Back`).
    */
  case Quit

  /** `/wait SECONDS`: the client reads the next line after `seconds`. In the script mode, the next line then also waits
    * for the open turn, so a script can wait for a job that sends a message at its end.
    */
  case Wait(seconds: Int)

  /** A line that starts with `/` and is not a command. */
  case Unknown(text: String)

/** The words after `/goal` (CODE_HARNESS_DESIGN.md, 8.5). */
enum GoalLine derives CanEqual:

  /** `/goal`: the client shows the goal and the state of the loop. */
  case Show

  /** `/goal on [N]`: the start of a loop of at most `limit` turns with no person. With no N, `SessionState.LoopTurns`.
    */
  case On(limit: Int)

  /** `/goal off`: the end of the loop. */
  case Off

  /** `/goal set TEXT`: the new goal `text`. */
  case Change(text: String)

/** The words after `/models` (docs/code-harness/PROVIDERS.md, 6.2). */
enum ModelsLine derives CanEqual:

  /** `/models`: the enabled models of each enabled provider. */
  case Visible

  /** `/models --all`: each known model of each provider, with its state. */
  case All

  /** `/models enable NAME...`: each named model can be picked (rule 2). */
  case Enable(names: Vector[String])

  /** `/models disable NAME...`: each named model cannot be picked. The default stays (rule 9). */
  case Disable(names: Vector[String])

  /** `/models add PROVIDER ID`: an entry by hand, enabled, for a model that the endpoint does not list. */
  case Add(provider: String, id: String)

  /** `/models refresh [PROVIDER]`: `GET /models` of one provider, or of each enabled provider (rule 1). */
  case Refresh(provider: Option[String])

  /** `/models default NAME`: the model of a new session (rule 9). */
  case Default(name: String)

/** The words after `/providers` (docs/code-harness/PROVIDERS.md, 6.3). */
enum ProvidersLine derives CanEqual:

  /** `/providers`: each provider, with no key and no value of a header. */
  case Show

  /** `/providers add NAME URL`: a new provider. The line editor asks for its key on a masked line. */
  case Add(name: String, url: String)

  /** `/providers key NAME`: a new key on a masked line. */
  case Key(name: String)

  /** `/providers key NAME env VARIABLE`: the key from the variable `variable`. */
  case KeyEnv(name: String, variable: String)

  /** `/providers url NAME URL`: a new URL. */
  case Url(name: String, url: String)

  /** `/providers header NAME HEADER`: the value of the header on a masked line, in `headers`. */
  case Header(name: String, header: String)

  /** `/providers header NAME HEADER env VARIABLE`: the header from the variable `variable`, in `headersEnv`. */
  case HeaderEnv(name: String, header: String, variable: String)

  /** `/providers header NAME HEADER remove`: no header `header`. */
  case HeaderRemove(name: String, header: String)

  /** `/providers enable NAME` and `/providers disable NAME`: the flag of the provider (rule 9). */
  case Enable(name: String, on: Boolean)

  /** `/providers remove NAME`: the file and the cache of the provider go away, after a confirmation (rule 9). */
  case Remove(name: String)

  /** `/providers import`: the import of the `.env` files (section 9). */
  case Import

/** How much of the reasoning of a step the client shows (`/reasoning-display`). `Line` is one line with the size of the
  * reasoning, the default of the line editor. `Short` is the start of the reasoning, the default of the plain lines.
  */
enum ReasoningView derives CanEqual:
  case Off, Line, Short, Full

/** The line of `text`. A text that does not start with `/` is a message. An id of `/open`, `/reopen` and `/close
  * replaced` that is not `SessionId.valid` gives `Unknown` (8.7).
  */
def parseLine(text: String): Line =
  command(text.trim.split("\\s+").toList).getOrElse {
    if text.trim.startsWith("/") then Line.Unknown(text.trim) else Line.Message(text)
  }

/** The command of the words of a line, or none for a line that is not a command. */
private def command(words: List[String]): Option[Line] =
  words match
    case List("/stop")                             => Some(Line.Stop)
    case List("/stopall")                          => Some(Line.StopAll)
    case "/allow" :: rest                          => allow(rest)
    case List("/jobs")                             => Some(Line.Jobs)
    case List("/stopjob", job)                     => jobOf(job).map(Line.StopJob(_))
    case List("/status")                           => Some(Line.Status)
    case List("/config")                           => Some(Line.Config)
    case List("/show", id)                         => Some(Line.Show(id))
    case List("/help")                             => Some(Line.Help)
    case List("/inspect") | List("/inspect", "on") => Some(Line.Inspect(true))
    case List("/inspect", "off")                   => Some(Line.Inspect(false))
    case "/goal" :: rest                           => goal(rest)
    case List("/reasoning-display")                => Some(Line.Reasoning(None))
    case List("/reasoning-display", view)          =>
      ReasoningView.values.find(_.toString.equalsIgnoreCase(view)).map(v => Line.Reasoning(Some(v)))
    case List("/reasoning")        => Some(Line.Effort(None))
    case List("/reasoning", level) => Some(Line.Effort(Some(level)))
    case List("/model")            => Some(Line.Model(None))
    case List("/model", name)      => Some(Line.Model(Some(name)))
    case List("/strategy")         => Some(Line.Strategy(None))
    case List("/strategy", name)   => Some(Line.Strategy(Some(name)))
    case "/models" :: rest         => models(rest).map(Line.Models(_))
    case "/providers" :: rest      => providers(rest).map(Line.Providers(_))
    case "/close" :: rest          => close(rest)
    case List("/sessions")         => Some(Line.Sessions)
    case List("/open", id)         => Option.when(SessionId.valid(id))(Line.Open(SessionId(id)))
    case List("/controller")       => Some(Line.Controller)
    case List("/reopen", id)       => Option.when(SessionId.valid(id))(Line.Reopen(SessionId(id)))
    case List("/quit")             => Some(Line.Quit)
    case List("/wait", seconds)    => seconds.toIntOption.filter(_ >= 0).map(Line.Wait(_))
    case _                         => None

/** The words after `/goal` (8.5): none gives `Show`, `on` with an optional N of 1 or more gives `On`, `off` gives
  * `Off`, and `set` with a text gives `Change`. Another word, an N below 1 and `set` with no text give none.
  */
private def goal(words: List[String]): Option[Line] =
  val line = words match
    case Nil                            => Some(GoalLine.Show)
    case List("on")                     => Some(GoalLine.On(SessionState.LoopTurns))
    case List("on", n)                  => n.toIntOption.filter(_ >= 1).map(GoalLine.On(_))
    case List("off")                    => Some(GoalLine.Off)
    case "set" :: text if text.nonEmpty => Some(GoalLine.Change(text.mkString(" ")))
    case _                              => None
  line.map(Line.Goal(_))

/** The words after `/models` (6.2). Another form gives none. */
private def models(words: List[String]): Option[ModelsLine] =
  words match
    case Nil                                  => Some(ModelsLine.Visible)
    case List("--all")                        => Some(ModelsLine.All)
    case "enable" :: names if names.nonEmpty  => Some(ModelsLine.Enable(names.toVector))
    case "disable" :: names if names.nonEmpty => Some(ModelsLine.Disable(names.toVector))
    case List("add", provider, id)            => Some(ModelsLine.Add(provider, id))
    case List("refresh")                      => Some(ModelsLine.Refresh(None))
    case List("refresh", provider)            => Some(ModelsLine.Refresh(Some(provider)))
    case List("default", name)                => Some(ModelsLine.Default(name))
    case _                                    => None

/** The words after `/providers` (6.3). Another form gives none. */
private def providers(words: List[String]): Option[ProvidersLine] =
  words match
    case Nil                                        => Some(ProvidersLine.Show)
    case List("add", name, url)                     => Some(ProvidersLine.Add(name, url))
    case List("key", name)                          => Some(ProvidersLine.Key(name))
    case List("key", name, "env", variable)         => Some(ProvidersLine.KeyEnv(name, variable))
    case List("url", name, url)                     => Some(ProvidersLine.Url(name, url))
    case List("header", name, header)               => Some(ProvidersLine.Header(name, header))
    case List("header", name, header, "env", value) => Some(ProvidersLine.HeaderEnv(name, header, value))
    case List("header", name, header, "remove")     => Some(ProvidersLine.HeaderRemove(name, header))
    case List("enable", name)                       => Some(ProvidersLine.Enable(name, on = true))
    case List("disable", name)                      => Some(ProvidersLine.Enable(name, on = false))
    case List("remove", name)                       => Some(ProvidersLine.Remove(name))
    case List("import")                             => Some(ProvidersLine.Import)
    case _                                          => None

/** The words after `/close`: no word or `parked` gives `Parked`, `merged` gives `Merged`, `abandoned REASON` gives
  * `Abandoned(REASON)`, and `replaced ID` gives `Replaced(ID)` (8.7).
  */
private def close(words: List[String]): Option[Line] =
  words match
    case Nil | List("parked")                     => Some(Line.Close(SessionOutcome.Parked, closed))
    case List("merged")                           => Some(Line.Close(SessionOutcome.Merged, closed))
    case "abandoned" :: reason if reason.nonEmpty =>
      Some(Line.Close(SessionOutcome.Abandoned(reason.mkString(" ")), reason.mkString(" ")))
    case List("replaced", id) if SessionId.valid(id) =>
      // The outcome names the new session, so the reason does not name it again.
      Some(Line.Close(SessionOutcome.Replaced(SessionId(id)), closed))
    case _ => None

/** The reason of a `Close` that the person typed. */
private val closed = "the person closed the session"

/** The words after `/allow`: an optional number of a call, then an optional lifetime. */
private def allow(words: List[String]): Option[Line] =
  val (call, rest) = words match
    case first :: more if first.toLongOption.exists(_ >= 1) => (first.toLongOption, more)
    case more                                               => (None, more)
  val lifetime = rest match
    case Nil             => Some(GrantLifetime.Once)
    case List("once")    => Some(GrantLifetime.Once)
    case List("turn")    => Some(GrantLifetime.Turn)
    case List("session") => Some(GrantLifetime.Session)
    case _               => None
  lifetime.map(Line.Allow(_, call))

/** The job of a name as `jobName` gives it: the cell and the number of the call, for example `12.0`. */
private def jobOf(word: String): Option[EffectId] =
  word.split('.') match
    case Array(cell, n) =>
      for
        c <- cell.toLongOption.filter(_ >= 0)
        k <- n.toIntOption.filter(_ >= 0)
      yield EffectId(c, k)
    case _ => None

/** Each command of the client with what it does: the one list that `/help` shows. A law checks that each command of
  * this list parses.
  */
val commandHelp: Vector[(String, String)] = Vector(
  "/stop"                          -> "stop the turn (Ctrl-C on an empty line does the same during a turn)",
  "/stopall"                       -> "stop the turn and each job of the turn",
  "/allow [N] [once|turn|session]" ->
    "allow the call N or each ordinary pending call. For host commands, approve one at a time with /allow or its number",
  "/jobs"                                    -> "list the jobs of the session",
  "/stopjob ID"                              -> "stop the job ID of /jobs, for example 12.0",
  "/status"                                  -> "show the folder, the turn, the pending calls, the grants and the jobs",
  "/config"                                  -> "show the settings: the model, the mode, the guard, the limits and the sandbox",
  "/reasoning-display [off|line|short|full]" -> "show or set how much of the reasoning of a step the client shows",
  "/reasoning [LEVEL]"                       -> "show the reasoning effort and its levels, or set and save the model's effort",
  "/show ID"                                 -> "show the cell ID or the call ID of the session in full, for example 12 or 12.0",
  "/model [NAME]"                            -> "show the model of the session and the enabled models, or change the model of the next steps",
  "/strategy [NAME]"                         ->
    "show the context strategy of the session and the strategies, or change the strategy of the next steps",
  "/models [--all]"                                     -> "list the enabled models of each provider, or each known model with its state",
  "/models enable NAME..."                              -> "let the person pick each named model",
  "/models disable NAME..."                             -> "hide each named model from /model; a session that uses one keeps it",
  "/models add PROVIDER ID"                             -> "add the model ID of the provider by hand, for a model that its endpoint does not list",
  "/models refresh [PROVIDER]"                          -> "read the list of models of one provider, or of each enabled provider",
  "/models default NAME"                                -> "set the model of a new session",
  "/providers"                                          -> "list the providers, with no key and no value of a header",
  "/providers add NAME URL"                             -> "add a provider; the line editor asks for its key",
  "/providers key NAME [env VARIABLE]"                  -> "set the key of the provider, or take it from the variable",
  "/providers url NAME URL"                             -> "set the URL of the provider",
  "/providers header NAME HEADER [env VARIABLE|remove]" ->
    "set a header of the provider, take it from the variable, or remove it",
  "/providers enable NAME"  -> "let the person pick the models of the provider",
  "/providers disable NAME" -> "hide the models of the provider from /model",
  "/providers remove NAME"  -> "delete the file and the model list of the provider, after a confirmation",
  "/providers import"       -> "make providers from the .env files of ~/.dspy4s/harness",
  "/inspect"                -> "start the inspector now and on future launches of this root. /inspect on does the same",
  "/inspect off"            -> "stop this client's inspector and turn off automatic startup for this root",
  "/goal"                   -> "show the goal and the goal loop",
  "/goal on [N]"            -> "let the session go on by itself until its goal is met, at most N turns (50)",
  "/goal off"               -> "end the goal loop",
  "/goal set TEXT"          -> "set the goal of the session",
  "/wait SECONDS"           -> "wait before the next line, for a script",
  "/help"                   -> "show this text",
  "/close"                  -> "end the session as parked; with --controller, show and run its release plan",
  "/close merged"           -> "end the session as merged",
  "/close abandoned REASON" -> "end the session as abandoned, with the reason",
  "/close replaced ID"      -> "end the session as replaced by the session ID",
  "/sessions"               -> "list the sessions of the host (with --controller)",
  "/open ID"                -> "show the session ID (with --controller)",
  "/reopen ID"              -> "open again the session ID, which has ended (with --controller)",
  "/controller"             -> "show the controller again (with --controller)",
  "/quit"                   -> "end the client, and print the command that opens the session again"
)

/** The text of `/help`: each command of `commandHelp` with what it does. */
val helpText: String =
  val width = commandHelp.map(_._1.length).max + 3
  ("Type a message to the session, or a command:" +:
    commandHelp.map((syntax, text) => s"  ${syntax.padTo(width, ' ')}$text") :+
    "A line that ends with \\ goes on to the next line.").mkString("\n")

/** The jobs of `state` in the order of their start, for `/jobs` (10.3). */
def jobOrder(state: SessionState): Vector[EffectId] = state.jobs.keys.toVector.sortBy(job => (job.cell, job.n))

/** True when an unnumbered approval needs a choice because one of several pending calls is a host command. */
private[cli] def needsApprovalChoice(current: SessionState): Boolean =
  current.pendingNumbers.size > 1 && current.pending.exists(_.op == GuardRule.HostExecOp)

private def allowHost(request: RequestId, number: Long, lifetime: GrantLifetime): Either[String, Vector[Command]] =
  if lifetime == GrantLifetime.Once then Right(Vector(Command.GrantHost(request, number)))
  else Left(s"Use /allow $number once to approve this host command.")

/** The commands of a line (10.3, 5.5), with `request` as the request id of a message or a grant. `asked` gives the rule
  * of the entry with a `seq` that asked for an approval, if the journal has such an entry.
  *
  *   - `Message` gives one `Send`, and an empty or blank message gives no command.
  *   - `Stop` gives `Abort`, and `StopAll` gives `Abort` and then `StopJobs(OfLastTurn)`.
  *   - `Allow` with no number gives one `GrantHost` if a host command is the only pending call. If more calls wait with
  *     it, the terminal can pick one. With only ordinary calls, the line gives one `Grant` for each call with the
  *     lifetime of the line. The request id of the grant of the call k is `request` and k.
  *   - `Allow` with the number N gives one `Grant` for the rule that the entry N asked for, only while that rule is
  *     pending. For a host command it gives `GrantHost` for the current request number. A number is the `seq` of an
  *     entry, so it does not change when other calls change.
  *   - `StopJob` gives `StopJobs(One(job))` for a job of `current`, or an error.
  *   - `Close` gives `Close` with its outcome and its reason. A client with a desk runs the release instead (8.7).
  *   - `Effort` with a level of `choices`, the levels of the model, gives `ChangeModel` with the model of `current` and
  *     that effort (CLI_SCREEN.md, 14.4). Another level gives an error with the levels.
  *   - `Goal` gives `StartLoop` for `/goal on`, `StopLoop` for `/goal off` and `ChangeGoal` for `/goal set` (8.5).
  *   - `Strategy` with a name gives `ChangeStrategy` with the strategy of the name (CODE_HARNESS_CONTEXT.md, 8.1, rule
  *     9). Another name gives an error with the names. `/strategy` with no name gives no command. `/goal` with no word
  *     gives no command, because it only shows the loop.
  *   - `Jobs`, `Status`, `Reasoning`, `Show`, `Help`, `Inspect`, `Quit`, `Wait`, `Sessions`, `Open`, `Reopen`,
  *     `Controller` and `Effort` with no level give no command, because they change only the client. The client runs
  *     `Sessions`, `Open`, `Reopen` and `Controller` through its desk. `Unknown` gives an error that points to `/help`.
  *
  * The client side of `Grant` (5.5): only a client of the user sends `Grant`. To refuse, the person sends a plain
  * message.
  */
def commandsFor(
    line   : Line,
    current: SessionState,
    request: RequestId,
    asked  : Long => Option[GuardRule] = _ => None,
    choices: Vector[String]            = ModelFacts.unknown.choices
): Either[String, Vector[Command]] =
  line match
    case Line.Message(text) =>
      Right(if text.isBlank then Vector.empty else Vector(Command.Send(request, text, Map.empty)))
    case Line.Stop    => Right(Vector(Command.Abort("the person stopped the turn")))
    case Line.StopAll => Right(Vector(
        Command.Abort("the person stopped the turn and its jobs"),
        Command.StopJobs(JobSelector.OfLastTurn, "the person stopped the turn and its jobs")
      ))
    case Line.Allow(lifetime, None) => current.pendingNumbers.toVector match
        case Vector()                                                  => Left("No call waits for an approval.")
        case Vector((rule, number)) if rule.op == GuardRule.HostExecOp => allowHost(request, number, lifetime)
        case _ if needsApprovalChoice(current)                         =>
          Left("Several calls wait for approval. Use /allow with a call number from /status.")
        case pending => Right(pending.map(_._1).sortBy(_.toString).zipWithIndex.map { (rule, k) =>
            Command.Grant(RequestId(s"${request.value}-$k"), rule, lifetime)
          })
    case Line.Allow(lifetime, Some(call)) =>
      val calls = "/status lists the pending calls."
      asked(call) match
        case Some(rule) if rule.op == GuardRule.HostExecOp =>
          if !current.pendingNumbers.get(rule).contains(call) then
            Left(s"The host command $call does not wait any more. $calls")
          else allowHost(request, call, lifetime)
        case Some(rule) if current.pending.contains(rule) => Right(Vector(Command.Grant(request, rule, lifetime)))
        case Some(_)                                      => Left(s"The call $call does not wait any more. $calls")
        case None                                         => Left(s"No call has the number $call. $calls")
    case Line.StopJob(job) =>
      if current.jobs.contains(job) then
        Right(Vector(Command.StopJobs(JobSelector.One(job), s"the person stopped the job ${jobName(job)}")))
      else Left(s"The session has no job ${jobName(job)}. /jobs lists the jobs.")
    case Line.Close(outcome, reason) => Right(Vector(Command.Close(outcome, reason)))
    case Line.Effort(Some(level))    => effortChoice(current.config.model, level, choices).map(choice =>
        Vector(Command.ChangeModel(choice))
      )
    case Line.Goal(GoalLine.On(limit))  => Right(Vector(Command.StartLoop(limit)))
    case Line.Goal(GoalLine.Off)        => Right(Vector(Command.StopLoop))
    case Line.Goal(GoalLine.Change(go)) => Right(Vector(Command.ChangeGoal(go)))
    case Line.Strategy(Some(word))      => strategyNamed(word).map(name => Vector(Command.ChangeStrategy(name)))
    case Line.Unknown(text)             => Left(renamed(text).getOrElse(s"$text is not a command. /help lists the commands."))
    // These lines change only the client.
    case Line.Jobs | Line.Status | Line.Config | Line.Reasoning(_) | Line.Show(_) | Line.Help | Line.Inspect(_) |
        Line.Quit | Line.Wait(
          _
        ) |
        Line.Sessions | Line.Open(_) | Line.Controller | Line.Reopen(_) | Line.Effort(None) |
        Line.Goal(GoalLine.Show) | Line.Strategy(None) => Right(Vector.empty)
    // The client runs these lines with the provider files (`ModelDesk`), so they give no command here.
    case Line.Model(_) | Line.Models(_) | Line.Providers(_) => Right(Vector.empty)

/** The model with the requested effort, when the model supports that level. */
private[cli] def effortChoice(model: ModelChoice, level: String, choices: Vector[String]): Either[String, ModelChoice] =
  if choices.contains(level) then Right(Effort.set(model, level))
  else
    // A view of /reasoning-display, typed after /reasoning, as the old /reasoning took it (2026-12-02).
    val display = ReasoningView.values.find(_.toString.equalsIgnoreCase(level)).fold("")(view =>
      s" To change how much of the reasoning the client shows, type /reasoning-display ${view.toString.toLowerCase}."
    )
    Left(s"The model has no reasoning effort $level. Its levels are ${listWords(choices)}.$display")

/** The text of `/reasoning` with no level: the effort of the model of `current`, and the levels `choices` of the model
  * (CLI_SCREEN.md, 14.4).
  */
def effortText(current: SessionState, choices: Vector[String]): String =
  val now = Effort.of(current.config.model).fold(
    "The session sends no reasoning effort, so the model uses its own."
  )(level => s"The reasoning effort is $level.")
  s"$now The levels of the model are ${listWords(choices)}. /reasoning LEVEL sets the reasoning effort of the next steps."

/** The hint of an old name of a command (2026-12-02): `/effort` is now `/reasoning`. The harness gives the same hint to
  * a cell (`ClientCommand.refusal`).
  */
def renamed(text: String): Option[String] =
  text.trim.split("\\s+").toList match
    case "/effort" :: rest => Some(s"/effort is now /reasoning. Type ${("/reasoning" +: rest).mkString(" ")}.")
    case _                 => None

/** The report of a command that would change nothing in `current`, or none (the request of 2026-12-02: each command
  * reports useful information). The client prints it and sends no command, and a cell gets it as the text of
  * `command(line)`. Before, such a command printed nothing.
  */
def noChange(line: Line, current: SessionState): Option[String] =
  val idle = current.position == Position.NoTurn && current.loop.isEmpty
  line match
    case Line.Effort(Some(level)) if Effort.of(current.config.model).contains(level) =>
      Some(s"The reasoning effort is already $level.")
    case Line.Goal(GoalLine.Change(goal)) if current.config.goal.contains(goal) =>
      Some(s"The goal of the session is already: $goal")
    case Line.Goal(GoalLine.Off) if current.loop.isEmpty                                    => Some("No goal loop is on, so /goal off changes nothing.")
    case Line.Strategy(Some(word)) if strategyNamed(word).contains(current.config.strategy) =>
      Some(s"The context strategy of the session is already ${current.config.strategy}.")
    case Line.Stop if idle                                                  => Some("No turn is open, so /stop has nothing to stop.")
    case Line.StopAll if idle && current.jobs.values.forall(_.end.nonEmpty) =>
      Some("No turn is open and no job runs, so /stopall has nothing to stop.")
    case _ => None

/** The strategy whose name is `word` in any case (CODE_HARNESS_CONTEXT.md, 8.1, rule 9), for `--strategy NAME` and
  * `/strategy NAME`. Another word gives an error with the names.
  */
def strategyNamed(word: String): Either[String, StrategyName] =
  StrategyName.values.find(_.toString.equalsIgnoreCase(word)).toRight(
    s"No context strategy has the name $word. The strategies are ${listWords(StrategyName.values.toVector.map(_.toString))}."
  )

/** The text of `/strategy` with no name: the strategy of the session `current`, and what each strategy keeps. */
def strategyText(current: SessionState): String =
  (s"The context strategy of the session is ${current.config.strategy}." +: "The strategies:" +:
    StrategyName.values.toVector.map(name => s"  $name: ${strategyKeeps(name)}") :+
    "Type /strategy NAME to change the context strategy of the next steps.").mkString("\n")

/** What the strategy `name` keeps of the earlier turns (site/docs/harness/memory.md). */
private def strategyKeeps(name: StrategyName): String =
  name match
    case StrategyName.Window        => "the newest turns that fit the budget, with no summary"
    case StrategyName.PrefixSummary => "the newest turns in full, and one summary of the older turns"
    case StrategyName.MemoryTree    => "the newest turns in full, and a view of summary lines of the older turns"

/** The words of a `StrategyChanged` with `name` (CODE_HARNESS_CONTEXT.md, 8.1, rule 9). */
def strategyChangedText(name: StrategyName): String =
  s"The context strategy of the session is now $name. The next step uses it."

/** The words of `items`, as `a, b and c`. */
private def listWords(items: Vector[String]): String =
  if items.size < 2 then items.mkString else s"${items.init.mkString(", ")} and ${items.last}"
