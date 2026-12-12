package dspy4s.harness.host

import dspy4s.core.contracts.{DynamicValues, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.*
import dspy4s.harness.guest.{Access, Data, HostShell, Mode, Scope, StrategyName, preamble}
import dspy4s.harness.kernel.*
import dspy4s.harness.repl.{Bindings, ScalaRepl}
import dspy4s.harness.sandbox.{Backend, HostList, HttpNetwork, Layout, Profile, Profiles, SandboxedShell}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import zio.blocks.chunk.Chunk
import zio.blocks.schema.DynamicValue
import zio.blocks.schema.json.Json

import java.nio.file.{Files as JFiles, Path}
import java.util.concurrent.{CancellationException, ConcurrentHashMap, ExecutionException, Executors, Future}
import scala.concurrent.duration.*
import scala.util.Try

/** What a work session needs from the machine (CODE_HARNESS_DESIGN.md, 8.1): the home folder for the secret paths
  * (5.4), the host list of a mode with `Network^`, the backend of the sandbox, the secrets to mask (5.6), and the root
  * of the host, which holds the journals. A command can neither read nor write under the journals (5.4).
  * `summaryOptions` is the option bag of the provider for each summary request of the memory tree (7.1). With
  * `exchanges`, each activation writes the HTTP exchanges of its model calls to the exchange file of its session
  * (docs/code-harness/OBSERVABILITY.md, 4). With `models`, each activation calls the model of the choice of its session
  * through the provider files (docs/code-harness/PROVIDERS.md, 10), and the summaries get the summary options of that
  * model. With no `models`, each call goes to the model of the runtime, with `summaryOptions`.
  */
final case class WorkEnv(
    home                  : Path,
    hosts                 : HostList,
    backend               : Option[Backend],
    secrets               : Secrets,
    journals              : Path,
    summaryOptions        : DynamicValue.Record   = DynamicValue.Record.empty,
    exchanges             : Boolean               = true,
    client                : ClientCommands        = ClientCommands.none,
    models                : Option[ModelResolver] = None,
    workInstructions      : String                = WorkEnv.WorkInstructions,
    controllerInstructions: String                = Controller.instructions,
    allowExchangeLog      : Boolean               = true,
    hostExecSession       : Option[SessionId]     = None
)

object WorkEnv:

  /** The first instructions of the policy of a work session. An optimizer can change them. They are here, and not in
    * `WorkRuntime`, because they are the default of a field of the environment, and the runtime uses the environment.
    */
  val WorkInstructions: String =
    "Work with the person in the folder of the session, with Scala 3 code in a REPL. At each step, give a short text " +
      "and the code of one cell, or only a text. The cell runs, and the next step sees its output. Use the functions " +
      "of the API reference. Keep a value for a later cell or turn in a val or in the store. A step with no code " +
      "ends the turn, and its text is the reply to the person. For questions about using a project, search across " +
      "the project for examples of the requested behavior, including its guides. Keep the matching lines with their " +
      "paths and line numbers. Read the relevant section on its own. When the person asks what a component accepts, " +
      "check the receiving code or a test that exercises it. A mock can show what its caller sends. " +
      "The history can leave out parts of earlier turns. Before you answer about an earlier turn, find the exact " +
      "detail with search(words) and read it with zoom(\"0.i\"), and do not guess it. " +
      "If a call needs an approval, end the turn and ask. The person can send you only text. To look at an image, " +
      "save it to a file and call llmQueryImages with a question."

  /** The name of the variable of the summary options: a JSON object, the option bag of the provider. */
  val SummaryOptions = "DSPY_SUMMARY_OPTIONS"

  /** The name of the variable that declares a model with native reasoning: `DSPY_NATIVE_REASONING=true`. */
  val NativeReasoning = "DSPY_NATIVE_REASONING"

  /** The summary options of a model with native reasoning and no `DSPY_SUMMARY_OPTIONS`: the effort `none`, the level
    * that turns the reasoning off (CLI_SCREEN.md, 14.6). A summary needs no reasoning. In session 7c377cf6
    * (2026-11-15), a summary with no option reasoned up to 23,455 tokens for one line, and the level `low` did not stop
    * it.
    */
  val NoReasoning: DynamicValue.Record = DynamicValue.Record(Chunk("reasoning_effort" -> DynamicValues.string("none")))

  /** The summary options of `env`: the JSON object of `DSPY_SUMMARY_OPTIONS`, or an error for a text that is not a JSON
    * object. With no such variable, or a blank one, they are `NoReasoning` for a model with native reasoning, and an
    * empty bag for each other model. So `{}` sends no option. The default needs native reasoning, because another
    * endpoint can refuse the key, and the store keeps the cut message of a failed summary (7.1).
    */
  def summaryOptions(env: Map[String, String]): Either[String, DynamicValue.Record] =
    env.get(SummaryOptions).filter(_.trim.nonEmpty) match
      case None       => Right(if env.get(NativeReasoning).contains("true") then NoReasoning else DynamicValue.Record.empty)
      case Some(text) => Json.parse(text) match
          case Right(json: Json.Object) =>
            Right(DynamicValue.Record(json.fields.map((key, value) => key -> value.toDynamicValue)))
          case Right(_)    => Left(s"$SummaryOptions must be a JSON object")
          case Left(error) => Left(s"$SummaryOptions is not JSON: $error")

/** The runtime of a work session (8.1): the user owns the session, and each message starts a chat turn.
  *
  *   - A turn runs with the effects of a harness (`HarnessEffects`): the `policy` leaf, the strategy of the
  *     configuration (`strategyOf`), and a REPL with the mode and the preamble of the configuration. The task of the
  *     policy is `WorkRuntime.chatTask`: the instructions and the scope. A new session has the memory tree (7.1): its
  *     view holds the earlier turns, a cell reads a part of it with `zoom`, and the table `memory` of the session file
  *     keeps its lines. A session of phase 7 keeps the window, which gives the messages and the replies of the earlier
  *     turns (7).
  *   - The handlers are the handlers of the mode through `recorded`, and the recorder calls `guarded` for each call
  *     (5.5). `exec` and the jobs run in the sandbox, in the scope of the session, through `JobShell`.
  *   - Opening a session and starting a command do not scan the scope for secret files. Commands use the fixed sandbox
  *     profile of the session, so the first command does not wait for a directory walk.
  *   - `llmQuery` goes to the `subQuery` leaf. A work session of phase 7 has no `Children^`, so no `rlm`.
  *   - A mode with `Children^` (`WorkMode.Children`, step 3 of the RLM plan) gets the handler of `rlm` and
  *     `rlmBatched`. Each call makes a tree of read-only children (`SessionTree`, `childCeiling`): they read the files
  *     of the scope with no fork, and they have no shell and no network. They spend the shared calls of the budget of
  *     the turn, their policy calls run through the runner of the activation, so a hard stop cuts them, and their cells
  *     stop when the session stops. The journal of each child goes to `<root>/children/<session>.<child>.db`
  *     (`childPath`) as its rows commit (`ChildFiles`), and the exchanges of a child have its name
  *     (`ExchangeFile.forChild`).
  *   - The REPL lives as long as the activation, so a value of a turn stays for the next turns. A new activation has a
  *     new REPL, and the store comes back from the journal (11, scenario 3). The window gives the first step after a
  *     new activation the note of the names that the new REPL lost (6, `NewReplNote.afterActivation`).
  *   - Each turn gets a new budget of `limits.modelCalls` model calls (8.2), because a work session has no end of a
  *     call. The effects and the `subQuery` leaf get the budget of the current turn through a function.
  *   - Each activation has a meter of its memory (`MemoryMeter`) for a client (10.6). The memory tree reports its
  *     summaries to it, and the effects report the size of each projection. `activity` and `memoryUse` read the meter
  *     of the activation of the session with no lock, so a client can poll them while a turn runs. A new activation has
  *     a new meter, so `memoryUse` is none until its first call to the policy.
  *   - Each activation has its `Drafts`, and the effects write the draft of each call to the policy there while the
  *     model writes it (CLI_SCREEN.md, 13). `draft` reads it with no wait for the call.
  *   - Each activation has one `SessionEstimate`, the owner of the estimates of the tokens of the session, one for each
  *     model (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8). Its values come from the table `estimate` of the session
  *     file (`FileEstimates`), so a reopen gets the tail of the activation before. The commit that ends a turn pins it.
  *   - The prefix summary keeps its results in the table `summary` of the session file (`FileSummaries`). A failed open
  *     of that store fails the activation of a session that starts with that strategy. After a `StrategyChanged` to it,
  *     the failed open fails the call to the policy. This is a choice (finding 12 of the review of 2026-12-09): a
  *     session with no store would make summaries that it cannot keep.
  *   - A mode with `Sessions` gets the handler `HostSessions` with `peers` and a `HarnessProbe` with the leaves of the
  *     runtime (8.7). The task of a step comes from `taskOf`: the controller, a session with a session as its owner, or
  *     a session of the person. Each call to the policy reads the debt of 8.6 from the journal so far (`owes`), so the
  *     task of an owned session asks for `submit` only while the owner waits for a report.
  *   - The effects ask the `goal` leaf after each turn of a goal loop (8.5). The task of each step reads the goal and
  *     the loop from the state of the journal, so `/goal set` and `/goal on` change the next step.
  *
  * The policy calls run on the thread of the worker, so the activation installs the context of the runtime there. The
  * context gives the LM, so the key never goes into the journal (5.6).
  */
final class WorkRuntime(
    env     : WorkEnv,
    limits  : HarnessLimits,
    policy  : Predict[PolicyInput[WorkTask], PolicyStep],
    subQuery: Predict[SubQuery, SubAnswer],
    peers   : Peers                             = Peers.none,
    goalLeaf: Predict[GoalQuestion, GoalAnswer] = Predict(GoalLeaf.signature, name = Some("goal"))
)(using RuntimeContext)
    extends SessionRuntime:

  private val context   = summon[RuntimeContext]
  private val overrides = SessionOverrideStore(env.journals)

  /** The meter of the memory of the activation of each open session (`activate`). */
  private val meters = ConcurrentHashMap[SessionId, MemoryMeter]()

  /** The drafts of the calls to the policy of the activation of each open session (`activate`, CLI_SCREEN.md, 13). */
  private val drafts = ConcurrentHashMap[SessionId, Drafts]()

  /** The summaries of the memory tree of `session` while they run (`MemoryMeter.building`), else none. */
  override def activity(session: SessionId): Option[Activity] =
    Option(meters.get(session)).flatMap(_.building)

  /** The size of the last projection of the activation of `session` and its budget (`MemoryMeter.use`), or none. */
  override def memoryUse(session: SessionId): Option[MemoryUse] = Option(meters.get(session)).flatMap(_.use)

  /** The tokens of the last call to the policy of the activation of `session` (`MemoryMeter.context`), or none. */
  override def contextUse(session: SessionId): Option[ContextUse] = Option(meters.get(session)).flatMap(_.context)

  /** The limits of this runtime and the sandbox of `env`. */
  override def facts(config: SessionConfig): Option[HostFacts] =
    Some(limits.facts(env.backend, env.hosts, env.home, config.env))

  override def configure(session: SessionId, config: SessionConfig): Either[String, SessionConfig] =
    overrides.read(session).map { saved =>
      val selected        = saved.value
      val used            = selected.limitsFrom(limits.copy(steps = config.steps))
      val adjusted        = selected.adjusted(config, env.models.fold(ModelCatalog())(_.catalog), used.steps)
      val policyOfSession = WorkRuntime.policyOf(session, policy, env.controllerInstructions)
      val settings        = ActivationSettings(
        used.viewChars,
        selected.instructions.orElse(policyOfSession.signature.instructions),
        env.allowExchangeLog && selected.exchangeLog.getOrElse(env.exchanges),
        saved.revision,
        hostExec = env.hostExecSession.contains(session) && adjusted.owner == Owner.User &&
          adjusted.kind == TurnKind.Chat && session != Controller.id
      )
      adjusted.copy(host =
        Some(used.facts(env.backend, env.hosts, env.home, config.env).copy(settings = Some(settings)))
      )
    }

  /** The draft of the call to the policy of the activation of `session` that runs now (`Drafts.current`), or none. */
  override def draft(session: SessionId): Option[Draft] = Option(drafts.get(session)).flatMap(_.current)

  def activate(session: SessionId, config: SessionConfig, journal: Journal, jobs: JobTable): Activation =
    val used            = WorkRuntime.activationLimits(limits, config)
    val settings        = config.host.flatMap(_.settings)
    val policyOfSession = WorkRuntime.policyOf(session, policy, env.controllerInstructions)
    val sessionPolicy   = settings.fold(policyOfSession)(s =>
      policyOfSession.copy(signature = policyOfSession.signature.withInstructions(s.instructions))
    )
    // The context of the activation: the context of the runtime with the exchange file of the session
    // (docs/code-harness/OBSERVABILITY.md, 4.2), and with the model of the choice of the session (PROVIDERS.md, 10).
    // The host threads capture it here, so `llmQuery` has it too. The journal of the session records each proof of
    // native reasoning (PROVIDERS.md, 15.2).
    val chosen    = () => journal.state.config.model
    val withModel = env.models.fold(context)(r => context.copy(lm = Some(SessionModel(chosen, r, Some(journal)))))
    val inSession = WorkRuntime.withExchanges(
      withModel,
      env.copy(exchanges = settings.fold(env.exchanges)(_.exchangeLog)),
      session,
      journal
    )
    // The summary options of the model of the session at the time of each summary.
    val summaryOptions = () =>
      env.models.flatMap(_.of(chosen()).toOption).fold(env.summaryOptions)(_.summaryOptions)
    RuntimeEnvironment.withContext(inSession) {
      var layout  = Option.empty[Layout]
      var shell   = Option.empty[SandboxedShell]
      var lines   = Option.empty[FileLines]
      var results = Option.empty[FileSummaries]
      var rows    = Option.empty[FileEstimates]
      var owned   = Option.empty[ActivationStrategies]
      var started = false
      try
        val scope = Layout.real(Path.of(SandboxedShell.pathOf(config.scope)))
        // The hooks folder of the scope is read once for each activation (5.4, choice 19).
        val made = Layout.forSession(env.home, env.journals, Layout.hooksFolder(scope).toVector)
        layout = Some(made)
        // On a backend that cannot close a name, the start of the shell walks the scope once (5.4).
        val commands = SandboxedShell(config, made, env.hosts, env.backend, used.execTimeout)
        shell = Some(commands)
        // The profile of the shell, so the words of the task and the file calls give the rules of the sandbox of this
        // host. On a backend that cannot close a name, it also hides the files of the walk.
        val profile  = commands.profile
        val turns    = TurnBudget(journal, used.modelCalls)
        val recorder = Recorder(journal, () => turns.closed, env.secrets.maskJson)
        val store    = SnapshotStore()
        val host     = HostThreads.ofThisThread()
        val calls    = StoppablePolicy(inSession, () => journal.state.stopping)
        val zooms    = ZoomSource()
        val meter    = MemoryMeter()
        val written  = Drafts()
        val summary  = TurnBudget(journal, used.summaryCalls)
        // The estimates of the tokens of a request (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8), one for each model:
        // the effects record each call and each overflow, the end of a turn pins them, and the tail of the strategy
        // reads the value of the model of the session. The scope is the session: the table `estimate` of the session
        // file keeps them, so a reopen starts from the values of the activation before (the review of 2026-12-09).
        val stored = FileEstimates.open(SessionFile.pathOf(env.journals, session), session)
          .fold(error => throw IllegalStateException(error), identity)
        rows = Some(stored)
        val estimate = SessionEstimate(stored)
        val file     = () =>
          FileLines.open(SessionFile.pathOf(env.journals, session), session).map { opened =>
            lines = Some(opened)
            opened
          }
        // The summaries of the prefix summary, in the session file, so a reopen makes no call again (the choice of
        // 2026-12-08). The activation opens the table only for that strategy.
        //
        // A failed open is an error, not a strategy with no store (a choice, finding 12 of the review of 2026-12-09).
        // With no store, the builder would make summaries that it cannot keep, and each reopen would make them again.
        // The strategy of the start fails the activation (`strategies.of(config.strategy)` below). After a
        // `StrategyChanged` to PrefixSummary, the call to the policy fails with the error, and the next call opens the
        // store again. A failed read or write of a row is different: it only loses derived data (`FileSummaries`).
        val summaryFile = () =>
          FileSummaries.open(SessionFile.pathOf(env.journals, session), session).map { opened =>
            results = Some(opened)
            opened
          }
        // The builder of the memory tree (7.2, choice 5). Its summary calls have a runner of their own, so a stop of a
        // turn does not cut them, and each one waits at the gate while a policy call waits for its reply (choice 4).
        // With no summary call in the budget of a turn, no builder starts (choice 6).
        val gate       = PolicyGate()
        val background = StoppablePolicy(inSession, () => false)
        val leaves     = GatedRunner(gate, background)
        // The close of the builder stops its new calls, opens the gate, and cuts the calls that run.
        val stopCalls = () =>
          leaves.close()
          gate.close()
          background.stop()
        // The strategies of the activation (CODE_HARNESS_CONTEXT.md, 8.1, rule 9): each one starts at its first use, so
        // a `StrategyChanged` of this activation applies to the next call to the policy.
        val strategies = ActivationStrategies(
          name =>
            WorkRuntime.strategyOf(
              name,
              file,
              summaryFile,
              calls,
              () => summary.current,
              used.batch,
              summaryOptions,
              meter,
              used.viewChars,
              Option.when(used.summaryCalls > 0)((leaves, zooms)),
              // The tail for the model of the session now (7.3, choice 22): a `ModelChanged` of this activation
              // applies to the next update, and a model with a small context window gets a small tail. The limits of
              // the session give the budget, and the strategy gives the room of its field memory.
              room => estimate.tail(chosen().fullName, used, env.models.flatMap(_.window(chosen())), room)
            ),
          () => journal.state.config.strategy,
          derivation => Builder(derivation, () => journal.log, inSession, stopCalls, session.value)
        )
        owned = Some(strategies)
        // The strategy of the start starts now, with its builder, so a start whose strategy cannot start fails.
        strategies.of(config.strategy).left.foreach(error => throw IllegalStateException(error))
        val gated = new PolicyRunner:
          def run[A](call: () => Either[String, A]): Either[String, A] = gate.during(calls.run(call))
        val probe = HarnessProbe(env.journals, env.home, env.secrets, used, Harness.programPolicy(policy), subQuery)
        // The files of the cells. The task gets AGENTS.md and the README of the folder through them, once for this
        // activation (`ProjectFiles`). The controller works in the home folder, so its task gets no files.
        val reader = Option.when(config.mode.files != Access.None)(LocalFiles(scope, profile, made.secretNames))
        // The children of `rlm` and `rlmBatched`: one tree for each call, with the budget of the turn of the call.
        val start = new ChildStart:
          def child[A: Data](task: String, inputs: Map[String, String])(using RuntimeContext): A =
            val parts = TreeParts(
              turns.current,
              host,
              reader,
              None,
              Some(scope),
              config.scope,
              WorkRuntime.childCeiling,
              gated,
              () => journal.state.stopping,
              ChildFiles(env.journals, session),
              (child, context) => WorkRuntime.childContext(context, session, child),
              // A child has no shell, so its images are only in the folder of the session (choice 24).
              reader.map(files => ImageFiles(files, None))
            )
            SessionTree(
              WorkRuntime.childPolicy(policy),
              subQuery,
              used,
              env.secrets,
              config.mode,
              parts,
              made => used.facts(env.backend, env.hosts, env.home, made.env)
            ).childStart(1, session, journal).child[A](task, inputs)
        val project =
          if session == Controller.id then Vector.empty
          else reader.fold(Vector.empty[ProjectFiles.Part])(ProjectFiles.of)
        val bindings = Bindings(
          // A cell runs a line of the terminal client for this session with `command` (`ClientCommands`).
          turn = JournalTurn(
            journal,
            () => System.currentTimeMillis(),
            HarnessManual.pieceChars(used.maxObservation),
            zooms,
            line =>
              env.client.run(session, line).fold(error => throw IllegalArgumentException(s"command: $error"), identity)
          ),
          files = reader,
          shell = Option.when(config.mode.shell == Access.Full)(JobShell(commands, jobs, journal)),
          // `httpGet` applies the same network as a command (`Profiles.network`, choice 23). A mode with no `Network^`
          // gets `Net.Closed` and so no handler. `httpDownload` saves its files in TMPDIR, which the activation owns
          // and removes at its end (choice 25).
          network = HttpNetwork.of(Profiles.network(config.mode, env.hosts), made.temp),
          // A query has the options of the model of the session now, as a call to the policy (CLI_SCREEN.md, 14.4).
          // `llmQueryImages` reads the folder of the session and its TMPDIR, where a command saves a download (choice 24).
          llm = Option.when(config.mode.llm == Access.Full)(
            LeafLlm(
              subQuery,
              () => turns.current,
              host,
              used.batch,
              () => HarnessEffects.optionsOf(chosen().options),
              reader.map { files =>
                val temp =
                  ImageFiles.Temp(made.temp, Layout.real(made.temp), LocalFiles(made.temp, profile, made.secretNames))
                ImageFiles(files, Some(temp))
              }
            )
          ),
          store = Option.when(config.mode.store != Access.None)(store),
          children = Option.when(config.mode.children == Access.Full)(
            ChildTurns(start, host, used.batch, () => turns.current)
          ),
          sessions = Option.when(config.mode.sessions != Access.None)(
            HostSessions(
              peers,
              session,
              journal,
              probe,
              () => turns.current,
              (goal, scope, strategy) =>
                WorkRuntime.ownedConfig(goal, scope, strategy, session, config, limits)
            )
          ),
          hostShell = Option.when(config.hostExec && env.hostExecSession.contains(session))(
            new HostShell:
              def exec(command: String): String = commands.execOnHost(command)
          )
        )
        // The client checks a change line before the record, so the guard does not ask the person for a line that
        // the client would refuse.
        val handlers = recorded(bindings, recorder, Some(scope), line => env.client.check(session, line))
        val newRepl  = () =>
          ScalaRepl(
            config.mode,
            handlers,
            config.preamble,
            used.cellTimeout,
            used.cellWallTime,
            used.cellLimit,
            used.callsPerCell,
            stops = () => journal.state.stopping
          )
        // The task changes with the debt of 8.6, so each call to the policy reads the debt from the journal so far.
        val words = WorkRuntime.shellWords(profile, scope, made) + Option.when(handlers.hostShell.nonEmpty)(
          " These sandbox rules apply to exec and spawn. Use hostExec when a command needs access to the host. " +
            "It can run outside the sandbox after the person approves the exact command once."
        ).getOrElse("")
        val owner = config.owner match
          case Owner.Session(o) => Some(Controller.messageSource(o))
          case _                => None
        val effects = HarnessEffects(
          log =>
            WorkRuntime.taskParts(
              session,
              journal.state.config,
              scope,
              words,
              project,
              owes = owner.exists(source => dspy4s.harness.kernel.owes(source, log)),
              looping = journal.state.loop.isDefined
            ),
          ApiText.of(config.mode, handlers.hostShell.nonEmpty),
          sessionPolicy,
          strategies,
          journal,
          newRepl,
          recorder,
          store,
          used,
          () => turns.current,
          Some(host),
          // Each strategy of a work session reads the estimate through its tail (`strategyOf`), so an overflow can make
          // the next request smaller (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
          OverflowRule.Learn(estimate),
          gated,
          zooms,
          meter,
          Some(written),
          Some(goalLeaf)
        )(using inSession)
        val forget = () =>
          meters.remove(session, meter): Unit
          drafts.remove(session, written): Unit
        val activation = WorkActivation(
          effects,
          commands,
          calls,
          Vector(turns, summary),
          () => lines.toVector ++ results.toVector ++ rows.toVector,
          made,
          inSession,
          forget,
          strategies,
          background,
          estimate
        )
        // The last step of the start, so a failed start keeps no meter. A later activation of the session puts its own.
        meters.put(session, meter): Unit
        drafts.put(session, written): Unit
        started = true
        activation
      finally
        // Each throwable of a start leaves no shell proxy and no temporary folder.
        if !started then
          // The builders close before the store of the lines (7.2, choice 5).
          owned.foreach(s => Try(s.close()): Unit)
          shell.foreach(s => Try(s.close()): Unit)
          lines.foreach(l => Try(l.close()): Unit)
          results.foreach(r => Try(r.close()): Unit)
          rows.foreach(r => Try(r.close()): Unit)
          layout.foreach(l => WorkRuntime.remove(l.temp))
    }

/** The live part of one activation of a work session. Each call of the effects runs in the context of the runtime. The
  * close removes the meter of the memory of the activation from the runtime (`forget`). The builders of the strategies
  * wake after each commit, and they close first, before the stores of the session file (7.2, choice 5). A strategy can
  * open its store after the start (CODE_HARNESS_CONTEXT.md, 8.1, rule 9), so the close reads `stores` after the close
  * of `strategies`, and then no strategy starts.
  */
private final class WorkActivation(
    inner                  : HarnessEffects[WorkTask],
    private[host] val shell: SandboxedShell,
    calls                  : StoppablePolicy,
    turns                  : Vector[TurnBudget],
    stores                 : () => Vector[AutoCloseable],
    layout                 : Layout,
    context                : RuntimeContext,
    forget                 : () => Unit,
    strategies             : ActivationStrategies,
    background             : StoppablePolicy,
    estimate               : SessionEstimate
) extends Activation:

  val effects: TurnEffects = new TurnEffects:
    def callPolicy(mustAnswer: Boolean): Either[String | UnparsedReply, PolicyReply] =
      RuntimeEnvironment.withContext(context)(inner.callPolicy(mustAnswer))
    def runCell(cell: Long, code: String): CellResult =
      RuntimeEnvironment.withContext(context)(inner.runCell(cell, code))
    override def checkGoal(goal: String, blocker: String): Either[String, GoalCheck] =
      RuntimeEnvironment.withContext(context)(inner.checkGoal(goal, blocker))

  /** Steps 2 and 3 of a hard stop: the LM call of the policy, the cell and the commands stop. It returns at once. */
  def stop(): Unit =
    calls.stop()
    Try(inner.stopCell()): Unit
    Try(shell.stopAll()): Unit

  def unclean: Boolean = inner.unclean

  /** The builder wakes after each commit. A commit that ends a turn first applies the estimate of the tokens of the
    * turn (CODE_HARNESS_CONTEXT.md, 8.1, rule 1). So the builder builds with the tail of the next turn, and the next
    * turn finds its summaries (the live check of 2026-12-09). This is the only pin of the estimate of a work session.
    */
  override def committed(state: SessionState): Unit =
    state.position match
      case Position.NoTurn | Position.Answered(_) | Position.Finished(_)            => estimate.pin()
      case Position.BeforeStep(_) | Position.InPolicy(_) | Position.InCell(_, _, _) => ()
    strategies.wake()

  def close(): Unit =
    Try(strategies.close()): Unit
    background.close()
    forget()
    turns.foreach(_.close())
    calls.close()
    Try(inner.close()): Unit
    stores().foreach(s => Try(s.close()): Unit)
    Try(shell.close()): Unit
    WorkRuntime.remove(layout.temp)

/** The runner of the LM calls of the policy of a work session (10.3): each call runs on a thread of its own, so that
  * `stop` cuts it with no interrupt of the worker. A call that ignores the interrupt ends later on its thread, and the
  * next call does not wait for it. A cut call gives an error, and the stop ends the turn `Aborted` (`drive`).
  */
private[host] final class StoppablePolicy(context: RuntimeContext, stopping: () => Boolean) extends PolicyRunner:
  private val calls = Executors.newCachedThreadPool { body =>
    val thread = Thread(body, "harness-policy-call")
    thread.setDaemon(true)
    thread
  }
  // The summaries of a round of the memory tree run at the same time, so the runner keeps each call that runs.
  private val running = ConcurrentHashMap.newKeySet[Future[?]]()

  def run[A](call: () => Either[String, A]): Either[String, A] =
    val future = calls.submit(() => RuntimeEnvironment.withContext(context)(call()))
    running.add(future): Unit
    // A stop before the line above saw no call, so the call reads the stop itself.
    if stopping() then future.cancel(true): Unit
    try future.get()
    catch
      case _: CancellationException => Left(PolicyRunner.Stopped)
      case e: ExecutionException    => throw Option(e.getCause).getOrElse(e)
    finally running.remove(future): Unit

  /** Cuts each call that runs. It returns at once. */
  def stop(): Unit = running.forEach(future => future.cancel(true): Unit)

  def close(): Unit =
    stop()
    calls.shutdownNow(): Unit

/** The budget of the current turn of a work session (8.2): a new `Budget` of `limit` calls at each new `TurnStarted`.
  * The last budget closes at the end of the activation, so a late call fails.
  */
private final class TurnBudget(journal: Journal, limit: Int):
  private var turn            = Long.MinValue
  private var budget          = Budget(limit, "this turn")
  @volatile private var ended = false

  def current: Budget =
    synchronized {
      val now = journal.state.lastTurn
      if now != turn && !ended then
        budget.close()
        budget = Budget(limit, "this turn")
        turn = now
      budget
    }

  /** True after the end of the activation. */
  def closed: Boolean = ended

  def close(): Unit =
    synchronized {
      ended = true
      budget.close()
    }

/** The values of the memory of one activation for a client (10.6). The memory tree and the effects of the activation
  * write them as a `MemoryProgress`, and a client reads them with no lock, also while a turn runs.
  */
private final class MemoryMeter extends MemoryProgress:
  @volatile private var running: Option[Activity]  = None
  @volatile private var last: Option[MemoryUse]    = None
  @volatile private var tokens: Option[ContextUse] = None

  /** The summaries of the memory tree while an update builds them, or none. */
  def building: Option[Activity] = running

  /** The size of the last projection and its budget, or none before the first call to the policy. */
  def use: Option[MemoryUse] = last

  /** The tokens of the last call to the policy, or none before the first call with a usage (CLI_SCREEN.md, 14.4). */
  def context: Option[ContextUse] = tokens

  override def summaries(done: Int, total: Int): Unit = running = Some(Activity.MemorySummaries(done, total))

  override def summariesEnded(): Unit = running = None

  override def projected(chars: Int, budget: Int): Unit = last = Some(MemoryUse(chars, budget))

  override def used(prompt: Long, completion: Long): Unit = tokens = Some(ContextUse(prompt, completion))

object WorkRuntime:

  /** The mode of a work session of phase 7: each capability of local mode, apart from `Sessions^` (phase 9) and
    * `Children^`. Local mode has no network. The Open mode (`openMode`) gives the network.
    */
  val workMode: Mode = Mode.local.copy(sessions = Access.None, children = Access.None)

  /** The mode of a work session with children (`WorkMode.Children`, step 3 of the RLM plan): `workMode` with
    * `Children^`, so a cell can call `rlm` and `rlmBatched`.
    */
  val childrenMode: Mode = workMode.copy(children = Access.Full)

  /** The Open mode (`WorkMode.Open`, CODE_HARNESS_DESIGN.md 5.4, choice 23): `childrenMode` with `Network^`. A command
    * then gets the network of the host list of the host (`Profiles.network`), and a cell gets `httpGet`
    * (`HttpNetwork`). The children keep `childCeiling`, so a child has no network.
    */
  val openMode: Mode = childrenMode.copy(network = Access.Full)

  /** The most that a child of a work session gets (8.1, step 3 of the RLM plan): the bare `Files`, `Llm^`, `Store^` and
    * `Children^`, with no shell, no network and no sessions. The mode of a child is the mode of its session `meet` this
    * mode, and the depth limit takes `Children^` away (`SessionTree.modeAt`). A child that cannot write needs no fork
    * of the scope, and its writes cannot meet the writes of its session or of another child.
    *
    * A proposal for the review: children that write come later. They need a fork, and a way to give the changes back.
    */
  val childCeiling: Mode =
    Mode(Access.Read, Access.None, Access.None, Access.Full, Access.None, Access.Full, Access.Full)

  /** The policy leaf of a child of a work session: the leaf `policy` of the work sessions, with the task of a program
    * call and the instructions of a program call (`Harness.policyInstructions`). A child solves a task and calls
    * `submit`, so it does not get the instructions of a chat with the person.
    */
  def childPolicy(policy: Predict[PolicyInput[WorkTask], PolicyStep]): Predict[PolicyInput[ProgramTask], PolicyStep] =
    val program = Harness.programPolicy(policy)
    program.copy(signature = program.signature.withInstructions(Harness.policyInstructions))

  /** The name of the child `child` of the session `session`: `<session>.<child>`. */
  def childName(session: SessionId, child: SessionId): String = s"${session.value}.${child.value}"

  /** The journal file of the child `child` of the session `session`: `<root>/children/<session>.<child>.db`, so `list`
    * does not show it, and its name links it to its session. The task of the child holds the link to the `rlm` call of
    * its parent (`Source.Parent`).
    */
  def childPath(root: Path, session: SessionId, child: SessionId): Path =
    root.resolve("children").resolve(s"${childName(session, child)}.db")

  /** `context` with the name of the child `child` of `session` in the lines of its exchanges, when the sink of
    * `context` is an exchange file (`ExchangeFile.forChild`). So a client does not count a policy call of a child as a
    * policy call of the session.
    */
  def childContext(context: RuntimeContext, session: SessionId, child: SessionId): RuntimeContext =
    context.exchangeSink match
      case Some(file: ExchangeFile) => context.copy(exchangeSink = Some(file.forChild(childName(session, child))))
      case _                        => context

  /** The first instructions of the policy of a work session (`WorkEnv.WorkInstructions`). */
  val instructions: String = WorkEnv.WorkInstructions

  /** The policy leaf of `session`: `policy`, and for the controller (`Controller.id`) `policy` with the instructions of
    * the controller. So the system message of each session has the instructions of its own work, one time.
    */
  def policyOf(
      session            : SessionId,
      policy             : Predict[PolicyInput[WorkTask], PolicyStep],
      controlInstructions: String = Controller.instructions
  )
      : Predict[PolicyInput[WorkTask], PolicyStep] =
    if session == Controller.id then policy.copy(signature = policy.signature.withInstructions(controlInstructions))
    else policy

  /** The task of each chat turn of the work session `session` of the person in the folder `scope`: the folder, the id
    * of the session, `Controller.approvalRule` when `asks` is true, the words of its shell `shell` (`shellWords`), the
    * section of the files `project` of the project (`ProjectFiles.render`), when it is not empty, and the manual of a
    * work session (`Manual.forWork`). `WorkTask.render` gives the text. The instructions are the instructions of the
    * policy signature, so they come one time, in the system message. A chat turn ends with a step with no code, and its
    * text is the reply. So the task has no text about input fields and no text about `submit`. The task of a program
    * call (`Harness.task`) has both.
    *
    * `asks` is true when a rule of the guard of the session can ask (`taskOf`). The default guard of a work session
    * asks for no call (`defaultGuard`), so its task has no `approvalRule`, and that text costs no tokens. The guard of
    * a session does not change during an activation, so the task is the same at each turn, and the prompt cache stays
    * valid.
    */
  def chatTask(
      session: SessionId,
      scope  : Path,
      shell  : String,
      project: Vector[ProjectFiles.Part] = Vector.empty,
      asks   : Boolean                   = false
  ): String =
    WorkTask.render.render(WorkTask.Chat(scope.toString, session.value, asks, shell, project, None, person = true))
      .layout

  /** What the model does when the shell refuses a write. In the live session 00429ec8, each `git worktree add` failed
    * with "Operation not permitted", and the model used three steps to find the cause. It never told the person.
    */
  val Refused: String =
    "A write in another place fails, for example with \"Operation not permitted\". When a task needs such a write, " +
      "stop, tell the person that this session cannot do it, and give the command that the person can run."

  /** The words of the shell of a session with `profile` in `scope` with `layout`: `Profiles.words`, and `Refused` when
    * a command can run. The text comes from the profile of the activation, so the task and the sandbox give the same
    * rules.
    */
  def shellWords(profile: Profile, scope: Path, layout: Layout): String =
    val words = Profiles.words(profile, scope, layout)
    if profile.canRun then s"$words $Refused" else words

  /** The task of a step of the session `session` with `config` in the folder `scope` (8.6, 8.7): `Controller.task` for
    * the controller (`Controller.id`), the goal of a session whose owner is a session, and `chatTask` for a session of
    * the person. `shell` is the text of the shell of the session (`shellWords`), and `project` the files of the project
    * (`ProjectFiles.of`), for each task apart from the task of the controller. The files come after the shell rules and
    * before the goal. Each task apart from the task of the controller has `Controller.approvalRule` only when a rule of
    * the guard of `config` gives `Ask` (`chatTask`).
    *
    * `owes` is true when the step owes the owner a report (`owes` of the kernel, after the journal so far). Then the
    * task of a session with a goal has the rule to end the work with a cell that calls `submit(...)`. After the debt
    * closes, for example after a submit or a stop, the owner does not wait for a result. Then the task has no text
    * about `submit` and tells the model that its text is the reply to the person. In the live session 8b418720, the
    * person typed two requests after a stop, and the model ended both turns with a submit that reached nobody.
    *
    * The preamble of such a session has `submit(value: String)`, and the task does not show the preamble. So the rule
    * names the String and gives an example call that compiles. In two live runs, a rule with no call made the model
    * write `submit: 42` as the text of its reply. Then each turn ended in `Replied`, and the work never ended.
    *
    * The goal (8.5): each session with a goal gets it in its task, also a session of the person, after `/goal set`.
    * `looping` is true while a goal loop is on. Then the task says that a check runs after each turn, and the owner of
    * an owned session gets its report at the end of the loop, so the rule of `submit` holds in each turn of the loop.
    */
  def taskOf(
      session: SessionId,
      config : SessionConfig,
      scope  : Path,
      shell  : String,
      project: Vector[ProjectFiles.Part] = Vector.empty,
      owes   : Boolean                   = true,
      looping: Boolean                   = false
  ): String =
    WorkTask.render.render(taskParts(session, config, scope, shell, project, owes = owes, looping = looping)).layout

  /** The parts of the task of `taskOf`, with the same parameters. The rule of the goal comes from the owner of the
    * session, `looping` and `owes` (`WorkTask.GoalRule`).
    */
  def taskParts(
      session: SessionId,
      config : SessionConfig,
      scope  : Path,
      shell  : String,
      project: Vector[ProjectFiles.Part] = Vector.empty,
      owes   : Boolean                   = true,
      looping: Boolean                   = false
  ): WorkTask =
    if session == Controller.id then WorkTask.Control(scope.toString)
    else
      val rule = config.owner match
        case Owner.Session(_) if looping => WorkTask.GoalRule.AfterLoop
        case Owner.Session(_)            => if owes then WorkTask.GoalRule.EachTurn else WorkTask.GoalRule.NotNow
        case _                           => if looping then WorkTask.GoalRule.Loop else WorkTask.GoalRule.Plain
      WorkTask.Chat(
        scope.toString,
        session.value,
        asks = config.hostExec || config.guard.rules.exists(_.verdict == Verdict.Ask),
        shell,
        project,
        config.goal.map(WorkTask.Goal(_, rule)),
        person = config.owner match
          case Owner.Session(_) => false
          case _                => true
      )

  /** The rule of a goal loop in the task (8.5). */
  val LoopRule: String =
    "A goal check runs after each turn. While the goal is not met, a message of the harness starts the next turn, so " +
      "go on with the work in each turn. A step with no code ends the turn."

  /** The configuration of a session that `caller`, with the configuration `parent`, starts with `goal` in `scope` (8.2,
    * 8.7): a chat turn with `limits.steps` steps, the owner `Owner.Session(caller)`, the goal, `strategy`, the mode
    * `workMode` met with the ceiling of `parent` as the mode and the ceiling, the guard of that mode, the preamble of a
    * session with no input fields, and the model of `parent`.
    */
  def ownedConfig(
      goal    : String,
      scope   : Scope,
      strategy: StrategyName,
      caller  : SessionId,
      parent  : SessionConfig,
      limits  : HarnessLimits
  ): SessionConfig =
    val mode = workMode.meet(parent.ceiling)
    SessionConfig(
      kind = TurnKind.Chat,
      steps = limits.steps,
      mode = mode,
      ceiling = mode,
      strategy = strategy,
      scope = scope,
      owner = Owner.Session(caller),
      guard = defaultGuard(mode),
      preamble = preamble(summon[Data[String]].shape).getOrElse(""),
      model = parent.model,
      goal = Some(goal),
      env = Set.empty
    )

  /** The guard of a work session of the person: `defaultGuard`, and the approval of the person before each command of
    * the client that changes something (`ClientCommand.AskRule`, phase 2 of the manual, 2026-12-02). A session of
    * another session keeps `defaultGuard`, and `JournalTurn.command` refuses each change there.
    */
  def personGuard(mode: Mode): Guard = Guard(ClientCommand.AskRule +: defaultGuard(mode).rules)

  /** The first rules of 5.5: in a mode with `Network^`, `exec` and `spawn` with the prefix `git push` get `Ask`. In
    * another mode the sandbox already stops a push, so the guard has no rule.
    */
  def defaultGuard(mode: Mode): Guard =
    if mode.network != Access.Full then Guard.allowAll
    else
      // `spawn` runs a command as `exec` does, so it gets the same rule.
      Guard(Vector("exec", "spawn").map(op =>
        VerdictRule(GuardRule(op, ArgMatch.Prefix("command", "git push")), Verdict.Ask)
      ))

  /** The configuration of a work session in the folder `scope` (8.1): a chat turn with `limits.steps` steps, the owner
    * `User`, the capabilities of `preset` as the mode and the ceiling, the context strategy `strategy`, the person's
    * guard, the preamble of a session with no input fields, and the model `model` with the option bag `options` of its
    * provider, for example the reasoning effort (CLI_SCREEN.md, 14.4). The default strategy is the prefix summary
    * (CODE_HARNESS_CONTEXT.md, 8.2, the choice of 2026-12-08).
    */
  def config(
      scope   : Path,
      model   : String,
      limits  : HarnessLimits,
      options : Map[String, Json] = Map.empty,
      preset  : WorkMode          = WorkMode.Work,
      access  : Mode              = Mode.full,
      strategy: StrategyName      = SessionDefaults().workStrategy
  ): SessionConfig =
    val mode = preset.capabilities.meet(access)
    SessionConfig(
      kind = TurnKind.Chat,
      steps = limits.steps,
      mode = mode,
      ceiling = mode,
      strategy = strategy,
      scope = Scope.Directory(scope.toString),
      owner = Owner.User,
      guard = personGuard(mode),
      preamble = preamble(summon[Data[String]].shape).getOrElse(""),
      model = ModelChoice(model, options),
      goal = None,
      env = Set.empty
    )

  /** The limits of an activation of `config` on a runtime with the limits `limits`: each runtime limit from the facts
    * of the host in `config` (`RuntimeLimit.activated`), the wall time of a cell from the facts, and the limit of the
    * unattended turns from the configuration. A configuration with no settings of the host, for example one that no
    * `configure` made, gets `limits`. A pure function: the fold covers each case of `RuntimeLimit`, and its match gives
    * a compile error for a limit with no place (the review of 2026-12-09, finding 7: the copy before had no
    * `contextTokens`, so an override of the tokens of a request had no effect).
    */
  def activationLimits(limits: HarnessLimits, config: SessionConfig): HarnessLimits =
    config.host.flatMap(host => host.settings.map(host.limits -> _)).fold(limits) { (facts, settings) =>
      val each = RuntimeLimit.values.foldLeft(limits)((all, limit) => limit.activated(all, config, facts, settings))
      val wall =
        if facts.cellWallMillis == limits.cellWallTime.map(_.toMillis) then limits.cellWallTime
        else facts.cellWallMillis.map(_.millis)
      each.copy(cellWallTime = wall, unattendedTurns = config.unattendedLimit)
    }

  /** The strategy of the name `name` for an activation (7.1, CODE_HARNESS_CONTEXT.md, 8.1, rule 9): the window, or the
    * memory tree with `lines`, a view of at most `viewChars` characters, at most `width` summaries at a time with the
    * option bag `options`, the runner of the activation, the budget of the summaries of the turn, and the progress of
    * the activation for a client. `lines` is the table `memory` of the session file, and the activation opens it only
    * for the memory tree, and closes it in its `close`. `PrefixSummary` gets the tail and one summary of the turns that
    * leave it, with the results in `results`, the table `summary` of the session file (the choice of 2026-12-08).
    *
    * With `background`, the runner of the builder and the source of `zoom`, the memory tree of the turn only reads, and
    * the second value is its builder (7.2, choice 5): a tree with the leaves, `background._1` as its runner, and the
    * same store. The turn tree then makes no LM call, and a turn never waits for a summary (choice 1). The prefix
    * summary has the same form. The activation gives no `background` only when the session has no summary calls
    * (summaryCalls 0). Then the memory tree has a budget of 0 calls, and the prefix summary has `SummaryCalls.Off`.
    *
    * `tail` gives the limit of the tail of the memory tree at the time of a call (7.3, choice 22). The turn tree and
    * the tree of the builder get the same limit, so the builder makes the lines of the view of the turn. The default is
    * no tail.
    */
  def strategyOf(
      name      : StrategyName,
      lines     : () => Either[String, LineStore],
      results   : () => Either[String, SummaryStore],
      leafRunner: PolicyRunner,
      summaries : () => Budget,
      width     : Int,
      options   : () => DynamicValue.Record,
      progress  : MemoryProgress                     = MemoryProgress.none,
      viewChars : Int                                = MemoryTree.DefaultViewChars,
      background: Option[(PolicyRunner, ZoomSource)] = None,
      tail      : Int => TailLimit                   = _ => TailLimit.none
  ): Either[String, (ContextStrategy, Option[BuiltDerivation])] =
    name match
      // The window strategy has no field memory, so its tail gets the room of the view too (the choice of 2026-12-08).
      case StrategyName.Window     => Right((Window.withTail(() => tail(0)), None))
      case StrategyName.MemoryTree => lines().map { store =>
          val treeTail = () => tail(MemoryTree.room(viewChars))
          background match
            case Some((leafCalls, zooms)) =>
              val tree =
                MemoryTree.withLeaves(store, viewChars, leafCalls, summaries, width, options, progress, tail = treeTail)
              val turns = MemoryTree.withLeaves(store, viewChars, readOnly = true, tail = treeTail)
              (turns, Some(MemoryBuilder(tree, store, zooms)))
            case None =>
              val tree = MemoryTree.withLeaves(
                store,
                viewChars,
                leafRunner,
                summaries,
                width,
                options,
                progress,
                tail = treeTail
              )
              (tree, None)
        }
      case StrategyName.PrefixSummary => results().map { store =>
          val prefixTail = () => tail(PrefixSummary.room(PrefixSummary.DefaultSummaryChars))
          background match
            // With a builder, the strategy of the turn only reads the store, so a turn never waits for a summary (the
            // choice of 2026-12-08). The builder makes the calls with its runner, at the gate of the policy calls. The
            // two strategies share the failed calls of this activation, so the turn sees a key past its limit (the
            // review of 2026-12-09, finding 9).
            case Some((leafCalls, _)) =>
              val failures = FailedCalls()
              val own      = SummaryCalls.Own(leafCalls, summaries, failures)
              val calls    = PrefixSummary.withLeaf(store, prefixTail, own, options = options, progress = progress)
              (PrefixSummary.withLeaf(store, prefixTail, SummaryCalls.ReadOnly(failures)), Some(PrefixBuilder(calls)))
            // No builder means no summary calls (summaryCalls 0, the CLI flag --no-memory-calls). So no summary is on
            // its way, and the turns that leave the tail leave with no summary (finding 10).
            case None => (PrefixSummary.withLeaf(store, prefixTail, SummaryCalls.Off), None)
        }

  /** `context` with the exchange file of `session` as its exchange sink (docs/code-harness/OBSERVABILITY.md, 4.2), or
    * `context` itself when `env.exchanges` is off. The file gives each exchange the last `seq` of `journal` at its
    * start.
    */
  def withExchanges(context: RuntimeContext, env: WorkEnv, session: SessionId, journal: Journal): RuntimeContext =
    if !env.exchanges then context
    else
      val file = ExchangeFile(env.journals, session, () => journal.state.nextSeq - 1, env.secrets)
      context.withServices(context.services.copy(exchangeSink = Some(file)))

  /** A runtime with the first leaves: the policy with `instructions`, and the `subQuery` leaf of a harness. */
  def forWork(env: WorkEnv, limits: HarnessLimits = HarnessLimits())(using RuntimeContext): WorkRuntime =
    forHost(env, limits)(Peers.none)

  /** `forWork` with the host `peers`, for `LocalHost.startWith` (8.7): a session with `Sessions` reaches the other
    * sessions of the host.
    */
  def forHost(env: WorkEnv, limits: HarnessLimits = HarnessLimits())(peers: Peers)(using RuntimeContext): WorkRuntime =
    val policy   = Harness.policySignature[WorkTask](env.workInstructions)
    val subQuery = Signature.derived[SubQuery, SubAnswer]("subQuery", Harness.subQueryInstructions)
    WorkRuntime(env, limits, Predict(policy, name = Some("policy")), Predict(subQuery, name = Some("subQuery")), peers)

  /** Removes a folder and each file in it. */
  private[host] def remove(folder: Path): Unit =
    if JFiles.exists(folder) then
      val paths = JFiles.walk(folder)
      try paths.sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => JFiles.deleteIfExists(p): Unit)
      finally paths.close()

/** The name of `mode` in the footer of the CLI and in the chat of the inspector, for example `work mode`. The
  * controller runs `Controller.mode`, which is `Mode.controller` with no `Children`. Both modes get the name
  * `controller mode`.
  */
def modeName(mode: Mode): String =
  if mode == WorkRuntime.workMode then "work mode"
  else if mode == WorkRuntime.childrenMode then "work mode with children"
  else if mode == WorkRuntime.openMode then "open mode"
  else if mode == WorkMode.ReadOnly.capabilities then "read-only files mode"
  else if mode == Mode.full then "full mode"
  else if mode == Mode.local then "local mode"
  else if mode == Mode.readOnly then "read-only mode"
  else if mode == Controller.mode || mode == Mode.controller then "controller mode"
  else "custom mode"
