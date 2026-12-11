package dspy4s.harness

import dspy4s.core.contracts.{DspyError, ParseError, RuntimeContext, RuntimeError}
import dspy4s.harness.guest.{Access, Data, Files, Mode, Scope, Shell, preamble}
import dspy4s.harness.kernel.*
import dspy4s.harness.repl.{Bindings, ScalaRepl}
import dspy4s.programs.strategies.Predict
import zio.blocks.schema.json.Json

import java.nio.file.Path
import scala.util.control.NonFatal

/** What the sessions of one tree share (CODE_HARNESS_DESIGN.md, 8.1 and 8.2). A program call makes one tree for its top
  * session and its children. A work session makes one tree for each `rlm` or `rlmBatched` call of a cell, and only the
  * children of that call are in it.
  *
  * @param budget
  *   the budget of model calls of the tree: the budget of the program call, or of the turn of the work session
  * @param host
  *   the host threads of the tree. A child runs its queries and its children through them.
  * @param files
  *   the files of each session of the tree, or none. The mode of a session gives the level of its calls.
  * @param shell
  *   the shell of each session of the tree, or none
  * @param root
  *   the folder of the relative paths of the guest API calls (`recorded`)
  * @param scope
  *   the scope of each child, the scope of its parent (8.1)
  * @param ceiling
  *   the most that a child gets. The mode of a child is the mode of the top session `meet` this mode (5.2).
  * @param runner
  *   runs each policy call of a child, so a work session can cut it at a hard stop (10.3)
  * @param stops
  *   true while the work of the tree stops. Then the cell of a child stops, as the cell of its parent (10.3).
  * @param journals
  *   the sink of the journal of each child: it gets the rows of each commit of the child while the child runs, and the
  *   whole journal at the end of the child, also after an interrupt (`ChildJournals`)
  * @param contextOf
  *   the context of the model calls of the child with an id, from the context of its start. A work session puts the
  *   link of the child into the exchange sink there (docs/code-harness/OBSERVABILITY.md, 4.2).
  */
final case class TreeParts(
    budget   : Budget,
    host     : HostThreads,
    files    : Option[Files],
    shell    : Option[Shell],
    root     : Option[Path],
    scope    : Scope,
    ceiling  : Mode,
    runner   : PolicyRunner                                  = PolicyRunner.Direct,
    stops    : () => Boolean                                 = () => false,
    journals : ChildJournals                                 = ChildJournals.none,
    contextOf: (SessionId, RuntimeContext) => RuntimeContext = (_, context) => context,
    images   : Option[ImageFiles]                            = None
)

/** Where the journal of each child of a tree goes (CODE_HARNESS_DESIGN.md, 8.2). `open` runs at the start of the child
  * with its id, before its first entry, and it gives the sink of that child (`ChildJournal`). The sink of a program
  * call gets the journal at the end of the child only (`atEnd`). A work session writes the rows to the file of the
  * child as they commit (`ChildFiles` of harness-host), so a stop of the JVM keeps the rows that committed.
  */
trait ChildJournals:
  def open(child: SessionId): ChildJournal

object ChildJournals:

  /** The sink of a program call (`HarnessEnv.journals`): it keeps no row while a child runs, and `journals` gets the id
    * and the whole journal of the child at its end. The children of `rlmBatched` end on several threads, so `journals`
    * can run on several threads at the same time.
    */
  def atEnd(journals: (SessionId, Vector[Logged]) => Unit): ChildJournals =
    child =>
      new ChildJournal:
        def committed(rows: Vector[Logged]): Unit = ()
        def ended(log     : Vector[Logged]): Unit = journals(child, log)

  /** No sink: the journal of each child goes nowhere. */
  val none: ChildJournals = atEnd((_, _) => ())

/** The sink of the journal of one child (`ChildJournals.open`). The child owns it from its start to its end.
  *
  *   - `committed` gets the masked rows of each commit of the child, in the order of `seq`, inside the lock of the
  *     journal of the child (`MemoryJournal`). So it gets each row once, and the rows of two commits never mix. It must
  *     not throw, and it must not call the journal of the child.
  *   - `ended` runs once, at the end of the child, also after an exception or an interrupt. `log` is the whole journal
  *     of the child. After it, the sink releases each resource that it holds, and a later commit, for example of a cell
  *     thread that did not stop, gets no row into the sink.
  */
trait ChildJournal:
  def committed(rows: Vector[Logged]): Unit
  def ended(log     : Vector[Logged]): Unit

/** The sessions of one tree (8.1, 8.2): the top session of a program call at the depth 0, and the children of `rlm` at
  * the depth 1 and more. Each session has the same path (`session`): its own journal, a new REPL, the policy leaf
  * `policy`, the strategy of its depth (`strategy` at the top, and the window for a child), and the files and the shell
  * of `parts`. Only `submit` gives the value of a child (5.1). The policy calls of the tree and the queries take from
  * the budget of `parts`, and a REPL at the depth `limits.depth` has no `Children^` (8.2). The top session keeps the
  * calls of its next steps (`Budget.keep`), and a child spends only shared calls (`Budget.spendShared`).
  *
  * `top` is the mode of the top session: of the program call, or of the work session whose cell calls `rlm`. `facts`
  * gives the facts of the activation of each session (`HostFacts`).
  *
  * A proposal for the review: a work session reuses this path for its children with its own parts (`TreeParts`): the
  * files of its scope with no fork, no shell, the ceiling of a read-only child, the runner of its policy calls and its
  * stop. Step 3 of the RLM plan (2026-12-07) moved this path out of the class of a program call for that reuse.
  */
final class SessionTree(
    policy  : Predict[PolicyInput[ProgramTask], PolicyStep],
    subQuery: Predict[SubQuery, SubAnswer],
    limits  : HarnessLimits,
    secrets : Secrets,
    top     : Mode,
    parts   : TreeParts,
    facts   : SessionConfig => HostFacts,
    strategy: ContextStrategy = Window
):

  /** The mode of a session at `depth` (5.2, 8.2): the mode `top` at the depth 0, and `top.meet(parts.ceiling)` for a
    * child (5.2, the closed law). A REPL at the depth limit has no `Children^`, so `rlm` does not compile there.
    */
  def modeAt(depth: Int): Mode = SessionTree.modeAt(top, parts.ceiling, limits, depth)

  /** The configuration of a session at `depth` (8.1): a program turn with the mode of `modeAt`, the owner `Optimizer`
    * at the top and `Cell` for a child, the preamble `text`, the scope `scope` and the model `model`.
    */
  def configAt(depth: Int, text: String, scope: Scope, model: ModelChoice): SessionConfig =
    val mode = modeAt(depth)
    SessionConfig(
      kind = TurnKind.Program,
      steps = limits.steps,
      mode = mode,
      ceiling = mode,
      strategy = strategyAt(depth).name,
      scope = scope,
      owner = if depth == 0 then Owner.Optimizer else Owner.Cell,
      guard = Guard.allowAll,
      preamble = text,
      model = model,
      goal = None,
      env = Set.empty
    )

  /** One session of the tree (8.1): the top session at the depth 0, or a child of `rlm`. It starts the session, sends
    * the task, and drives the turn with the handlers of the mode of `config` and with the files and the shell of
    * `parts`. Gives the outcome of the turn. The REPL of the last cell closes at the end, also after an exception. The
    * recorder refuses each call after the close of the budget (9), and only the top session joins the trace of the host
    * threads.
    */
  def session(
      config : SessionConfig,
      task   : ProgramTask,
      fields : Vector[(String, Json)],
      depth  : Int,
      journal: MemoryJournal,
      id     : SessionId,
      source : Source
  )(using RuntimeContext): Either[DspyError, TurnOutcome] =
    for
      _ <- journal.run(Command.Activate(SessionTree.versions, config.copy(host = Some(facts(config)))), Source.Harness)
             .left.map(rejected)
      _ <- journal.run(Command.Send(RequestId("task"), ProgramTask.render.render(task).layout, fields.toMap), source)
             .left.map(rejected)
    yield
      val budget   = parts.budget
      val recorder = Recorder(journal, () => budget.closed, secrets.maskJson)
      val store    = SnapshotStore()
      // A query has the options of the model of the session at the time of the query, as a call to the policy (9).
      val options  = () => HarnessEffects.optionsOf(journal.state.config.model.options)
      val llm      = LeafLlm(subQuery, () => budget, parts.host, limits.batch, options, parts.images)
      val children = ChildTurns(childStart(depth + 1, id, journal), parts.host, limits.batch, () => budget)
      val zooms    = ZoomSource()
      val bindings = Bindings(
        turn = JournalTurn(
          journal,
          () => System.currentTimeMillis(),
          HarnessManual.pieceChars(limits.maxObservation),
          zooms
        ),
        files = parts.files,
        shell = parts.shell,
        llm = Option.when(config.mode.llm == Access.Full)(llm),
        store = Some(store),
        children = Option.when(config.mode.children == Access.Full)(children)
      )
      val handlers = recorded(bindings, recorder, parts.root)
      val newRepl  = () =>
        ScalaRepl(
          config.mode,
          handlers,
          config.preamble,
          limits.cellTimeout,
          limits.cellWallTime,
          limits.cellLimit,
          limits.callsPerCell,
          stops = parts.stops
        )
      val effects = HarnessEffects(
        _ => task,
        ApiText.of(config.mode),
        policy,
        Strategies.only(strategyAt(depth)),
        journal,
        newRepl,
        recorder,
        store,
        limits,
        () => budget,
        Option.when(depth == 0)(parts.host),
        // The window of a program call and of a child has no tail, so no estimate can make a request smaller (8.1,
        // rule 8): an overflow ends the step at once.
        OverflowRule.NoRetry,
        parts.runner,
        zooms,
        top = depth == 0
      )
      try
        drive(journal, effects): Unit
        journal.log.reverseIterator.collectFirst { case Logged(_, _, Entry.TurnEnded(outcome)) => outcome }
          .getOrElse(TurnOutcome.Crashed)
      finally
        // This closes the REPL of the last cell, also after a restart (6).
        effects.close()

  /** The start of a child at `depth` in this tree, with the parent `parent` and its journal `journal`. */
  def childStart(depth: Int, parent: SessionId, journal: Journal): ChildStart =
    new ChildStart:
      def child[A: Data](task: String, inputs: Map[String, String])(using RuntimeContext): A =
        runChild[A](task, inputs, depth, parent, journal)

  /** A child of `rlm` at `depth` (5.1, 8.1). A closed budget, or a budget with no shared call left, throws first, so
    * the child makes no journal and no REPL (8.2). It has its own journal with the secrets of the tree. The sink of the
    * child (`parts.journals`) opens before the first entry of the journal, gets the rows of each commit as they commit,
    * and gets the whole journal at the end, also after an interrupt (`ChildJournal`). Its model calls have the context
    * of `parts.contextOf`. Its preamble comes from `Data[A].shape`, with one input of the type `String` for each key of
    * `inputs`, and the `Input` entry holds the values. The task of the policy has the task text, the input fields and
    * the preamble, as the task of the top session. Only `submit` gives the value (5.1). A child that ends with
    * `Replied` or `Exhausted` throws, and the message has the last text of the child. `Failed`, `Aborted`, `Crashed`
    * and a type with no preamble also throw, so the cell of the parent fails.
    *
    * A proposal for the review: the inputs are in the order of their names. The task of a child has the source
    * `Parent`, with the session and the open `rlm` call of its parent (phase 7).
    */
  private def runChild[A](
      task         : String,
      inputs       : Map[String, String],
      depth        : Int,
      parent       : SessionId,
      parentJournal: Journal
  )(using
      data   : Data[A],
      context: RuntimeContext
  ): A =
    parts.budget.checkShared().left.foreach(error => throw IllegalStateException(s"rlm: $error"))
    val fields = inputs.toVector.sortBy(_._1).map((name, value) => name -> Json.String(value))
    val shapes = fields.map((name, _) => name -> summon[Data[String]].shape)
    val text   = preamble(data.shape, shapes).fold(
      e => throw IllegalArgumentException(s"rlm: the type of the child has no preamble: $e"),
      identity
    )
    val id = SessionTree.newId()
    // A child starts with the model of its parent, with its options (PROVIDERS.md, rule 8).
    val config  = configAt(depth, text, parts.scope, parentJournal.state.config.model)
    val inChild = parts.contextOf(id, context)
    val sink    = parts.journals.open(id)
    val journal = MemoryJournal(() => System.currentTimeMillis(), secrets, sink.committed)
    val outcome =
      try
        val source = Source.Parent(parent, SessionTree.openCall(parentJournal))
        SessionTree.repaired(journal)(
          session(config, SessionTree.programTask(task, fields, Some(text)), fields, depth, journal, id, source)(using
            inChild
          )
        )
      finally sink.ended(journal.log)
    outcome.flatMap(SessionTree.submitted(_, journal.log, data)) match
      case Right(Some(value)) => value
      case Right(None)        => throw IllegalStateException(
          s"rlm: the child ended with no submit, so it gave no value. Its last text: ${SessionTree.lastText(journal.log)}"
        )
      case Left(error) => throw IllegalStateException(s"rlm: the child failed: ${error.message}")

  /** The strategy of the top session, and the window for a child (8.1). */
  private def strategyAt(depth: Int): ContextStrategy = if depth == 0 then strategy else Window

  /** The error of a command that the journal refused, with the refusal in words (`Rejection.words`). */
  private def rejected(rejection: Rejection): DspyError =
    RuntimeError("harness", s"the journal refused: ${rejection.words}")

object SessionTree:

  /** The mode of a session at `depth` in a tree whose top session has the mode `top`, and whose children have the
    * ceiling `ceiling` (5.2, 8.2): `top` at the depth 0, and `top.meet(ceiling)` for a child. A mode at the depth
    * `limits.depth` or more has no `Children^`.
    */
  def modeAt(top: Mode, ceiling: Mode, limits: HarnessLimits, depth: Int): Mode =
    val base = if depth == 0 then top else top.meet(ceiling)
    if depth < limits.depth then base else base.copy(children = Access.None)

  /** The versions of a journal of a call (4.1). */
  val versions: Versions = Versions(s"scala-${dotty.tools.dotc.config.Properties.versionNumberString}", "phase-7")

  /** The id of the open `rlm` or `rlmBatched` call of a parent (8.2, phase 7). The calls of one cell run one at a time,
    * so the cell of the parent has only that one open while its child runs.
    */
  private[harness] def openCall(journal: Journal): EffectId =
    journal.state.open.collectFirst { case (id, call) if call.op == "rlm" || call.op == "rlmBatched" => id }
      .getOrElse(throw IllegalStateException("rlm: the parent has no open rlm call"))

  /** A new id for a session of a call: each session of a call has its own id (phase 7). */
  private[harness] def newId(): SessionId = SessionId(java.util.UUID.randomUUID().toString)

  /** The longest text of one input value in the task. */
  private val InputLimit = 2_000

  /** The task of a session: the head, the instructions of the signature or the task of a child, and the input fields
    * with their values, each cut to `InputLimit` characters. The preamble has a val for each input field, so a cell
    * reads the whole value.
    *
    * The task of the policy also has the source of `preamble`, so the model sees the types of `submit` and of the input
    * vals (5.1). The task of the finisher has no preamble, because the finisher writes no code.
    */
  private[harness] def programTask(head: String, fields: Vector[(String, Json)], preamble: Option[String] = None)
      : ProgramTask =
    ProgramTask(
      head,
      fields.map((name, value) => ProgramTask.Input(name, Window.cut(value.print, InputLimit))),
      preamble
    )

  /** The value of a turn (5.1, 9). `Submitted` gives its value through `data`. `Replied` and `Exhausted` give no value,
    * and the caller chooses: the top session runs the finisher, and a child fails. `Failed`, `Aborted` and `Crashed`
    * give a `DspyError`, and the error of `Aborted` gives the reason of the stop.
    */
  private[harness] def submitted[A](outcome: TurnOutcome, log: Vector[Logged], data: Data[A])
      : Either[DspyError, Option[A]] =
    outcome match
      case TurnOutcome.Submitted(value) => data.decode(value, "submit") match
          case Right(output) => Right(Some(output))
          case Left(error)   => Left(ParseError("harness", s"submit gave a value that does not fit: ${error.getMessage}"))
      case TurnOutcome.Replied(_) | TurnOutcome.Exhausted => Right(None)
      case TurnOutcome.Failed(error)                      => Left(RuntimeError("harness", s"the turn failed: $error"))
      case TurnOutcome.Aborted                            =>
        val reason = log.reverseIterator.collectFirst { case Logged(_, _, Entry.StopRequested(r)) => r }
        Left(RuntimeError("harness", reason.fold("the turn stopped")(r => s"the turn stopped: $r")))
      case TurnOutcome.Crashed => Left(RuntimeError("harness", "the turn did not end"))

  /** The text of the last step of a turn, cut to `InputLimit` characters, for the error of a child with no value. */
  private[harness] def lastText(log: Vector[Logged]): String =
    log.reverseIterator.collectFirst { case Logged(_, _, Entry.Acted(_, text, _)) => Window.cut(text, InputLimit) }
      .getOrElse("none")

  /** Runs `body`. After an exception, it closes the open turn of `journal` with a stop and the entries of a repair
    * (4.4), and gives a `DspyError`. The journal of one call has no next `Activate`, so the harness repairs the turn
    * here. The stop comes first: it holds the reason, and an input that no step saw then starts no new turn.
    *
    * An `InterruptedException` gets the same repair, although `NonFatal` rejects it: the parallel executor interrupts
    * the thread of a program call at a timeout or at `maxErrors` (9). After the repair, the interrupt flag of the
    * thread is set again, so the caller sees the interrupt.
    */
  private[harness] def repaired[A](journal: Journal)(body: => Either[DspyError, A]): Either[DspyError, A] =
    try body
    catch
      case interrupt: InterruptedException =>
        val error = stopped(journal, interrupt)
        Thread.currentThread().interrupt()
        error
      case NonFatal(e) => stopped(journal, e)

  /** Closes the open turn of `journal` after `e`, and gives the error of the call. */
  private def stopped(journal: Journal, e: Throwable): Left[DspyError, Nothing] =
    val reason = s"the call stopped: $e"
    if journal.state.position != Position.NoTurn then
      journal.run(Command.Abort(reason), Source.Harness): Unit
      journal.commit(repair(journal.state)*): Unit
    Left(RuntimeError("harness", reason))
