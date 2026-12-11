package dspy4s.harness

import dspy4s.core.contracts.{DspyError, DynamicValues, LmUsage, ParseError, RuntimeContext}
import dspy4s.core.runtime.{UsageScope, UsageTracker}
import dspy4s.core.prompt.Doc
import dspy4s.harness.kernel.{
  CellOutcome, Command, CountFacts, DerivationName, Entry, GoalCheck, Logged, ModelChoice, OverflowFacts,
  OverflowLesson, OverflowResult, Position, PromptField, PromptPart, Running, Source, TurnKind
}
import dspy4s.harness.kernel.Moves.*
import dspy4s.harness.repl.{CellRun, ScalaRepl, lostNames, topLevelNames}
import dspy4s.lm.contracts.LmRequest
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import zio.blocks.schema.DynamicValue
import zio.blocks.schema.json.Json

/** The effects of a turn of a harness (CODE_HARNESS_DESIGN.md, 4.6 and 9).
  *
  *   - `callPolicy` takes from `strategies` the strategy of the configuration of the session in the state of `journal`.
  *     It updates the derived data of the strategy at the first call of each turn (`project`, 7.2, choices 2 and 3),
  *     and at the first call after a `StrategyChanged` (CODE_HARNESS_CONTEXT.md, 8.1, rule 9). It projects the log of
  *     `journal` into the budget of `limits`, spends one call of the budget that `budget` gives (the budget of the
  *     program call, or of the turn of a work session), and calls `policy` with the task and the API reference. The
  *     task is `task` of the same log, a typed value, so the task of a work session can change with the debt of a
  *     report (8.6). The first call of the effects, and each call whose recorded fields differ from the last record,
  *     commits a `PromptRecorded` first, with the text and the labeled parts of each formed field of the policy input
  *     (docs/code-harness/PROMPT_PARTS.md, 4.3). These come from the view of the policy signature (`recordedFields`),
  *     as the text of the request does (docs/signatures/PROMPT_FORMS.md, 7.8, H2), so the effects never render the task
  *     themselves. A spent budget fails the call with a plain error, so the turn ends `Failed` (8.2). With `top`, the
  *     call is a call of the top session (`Budget.spend`), and after it the budget keeps the calls of the next steps of
  *     the turn (`Budget.keep`, `stepsAfter`). Else it is a call of a child (`Budget.spendShared`). With `top`, the
  *     status of the projection ends with the calls of the budget after the call of the step (`CallsLeft`): the calls
  *     that the queries and the children of its cell can spend, and the calls that the session keeps. The budget is not
  *     in the journal, so the effects add this note, and not the strategy. The status says when a step is the last one,
  *     and the code of a step that must answer does not run. The call has the adapter of the context in a
  *     `PolicyAdapter`, so a reply with no text field gets a step from the rules of `PolicyAdapter.values`. A marker at
  *     the end of a line, after other text, starts its field, and a near-marker, for example `[[ ## completed ##]]`,
  *     counts as the exact marker of its name (`PolicyAdapter.apart`). The `PolicyAdapter` has no fallback, so a call
  *     makes one model call. A reply that did not parse after these rules gives an `UnparsedReply`: the message of the
  *     parse error and the start of the reply (`unparsed`, 9). The code of a step is a `Code["scala"]`
  *     (docs/signatures/PROMPT_FORMS.md, 7.9): its read takes the body of a fence, and a null text is no code. An empty
  *     code, for example an empty fence, is no cell (`PolicyStep.cell`). So `Acted` holds the code with no fence. The
  *     trace of the call goes to the `RuntimeContext`, so an optimizer sees it. The call of `policy` runs through
  *     `runner`, so a work session can cut it (10.3). After the update, `zooms` gets the reader `strategy.zoom` of the
  *     new derived data, so `zoom` of a cell reads it (7.1). After the projection, `progress` gets the size of the view
  *     with the calls note and the budget of the strategy, so a client shows them (10.6). With `drafts`, the call
  *     streams: each model call of the policy writes its draft there while it runs, and the draft goes away at the end
  *     of the call (CLI_SCREEN.md, 13). The stream is a preview, so the step is the same as with no `drafts`. Each call
  *     has the options of the model of the session in the state of the journal, so a `ModelChanged` of this activation
  *     applies to the next call (CLI_SCREEN.md, 14.4). At the end of the call, `progress` gets the prompt and
  *     completion tokens of its last model call, when the reply had a usage. With `OverflowRule.Learn`, the estimate
  *     records the request of that call for the model of the call: the characters of the text of each message of the
  *     request, its pieces, and its prompt tokens (`RequestMeasure`, `CountedRequest`, CODE_HARNESS_CONTEXT.md, 8.1,
  *     rule 1, and 8.5). The step commits a `Counted` with these tokens and the estimate of the tail for the request.
  *     The effects do not pin the estimate: the owner of the activation pins it at the end of a turn. `onOverflow`
  *     gives what the step does after an overflow error of the provider (rule 8, `afterOverflow`). With
  *     `OverflowRule.Learn`, the step records each overflow, what the estimate learned and what the step did
  *     (`Entry.Overflowed`).
  *   - `runCell` starts the calls of the cell in `recorder`, takes the snapshot of the store, and runs the code in the
  *     current REPL. The writes of the store go into the result only when the cell completes. The output in the journal
  *     is `CellRun.text`, the text that the MCP server also shows (6): the hints of a compile error, and a note of a
  *     failure, a timeout or a submit. The preview keeps both ends within `limits.maxObservation` and shows how to read
  *     any saved command results. Each compile hint that the cut removed comes after the preview. When the thread of
  *     the cell still runs, or the heap guard closed the REPL (6), `runCell` closes `recorder` and stops the turn (9).
  *     After the cell, `host` joins the trace of the queries and the children of the cell into the trace of this
  *     thread. Only the top session has `host`. A child gives its trace to the queue and does not join, so the top
  *     session gets the trace of the whole tree in the order of the timestamps (`HostThreads.join`).
  *   - When another cell can come after this cell, and the compiler cannot go on after the error of the cell
  *     (`ScalaRepl.needsRestart`) or the REPL is full (`ScalaRepl.full`), `runCell` closes the REPL and starts a new
  *     one from `newRepl`, with the same mode, bindings, preamble and limits (6). The store, the files and the journal
  *     stay. After the output, the observation has a note with the reason and with the names of the cells that the new
  *     REPL does not have, from `lostNames`. Each restart starts a new REPL. No cell comes after a cell that ended by
  *     `submit` (5.1), after the cell of the last step (4.3), or after a stop, so these cells start no new REPL.
  *
  * The effects own the current REPL: the first one starts with the effects, and `close` closes the current one. When a
  * new REPL cannot start, its exception goes on to the caller.
  */
final class HarnessEffects[T](
    task      : Vector[Logged] => T,
    reference : ApiText,
    policy    : Predict[PolicyInput[T], PolicyStep],
    strategies: Strategies,
    journal   : Journal,
    newRepl   : () => ScalaRepl,
    recorder  : Recorder,
    store     : SnapshotStore,
    limits    : HarnessLimits,
    budget    : () => Budget,
    host      : Option[HostThreads],
    onOverflow: OverflowRule,
    runner    : PolicyRunner                              = PolicyRunner.Direct,
    zooms     : ZoomSource                                = ZoomSource(),
    progress  : MemoryProgress                            = MemoryProgress.none,
    drafts    : Option[Drafts]                            = None,
    goalLeaf  : Option[Predict[GoalQuestion, GoalAnswer]] = None,
    top       : Boolean                                   = true
)(using RuntimeContext)
    extends TurnEffects:

  /** The derived data of the strategy of the last update, or none before the first update. A change of the strategy
    * starts the data of the new strategy from its empty value.
    */
  private var derived: Option[Derived] = None
  private var repl: ScalaRepl          = newRepl()

  /** The fields of the last `PromptRecorded` that these effects committed, or none before the first one. */
  private var recorded: Option[Vector[PromptField]] = None

  /** Commits a `PromptRecorded` with `fields` when they differ from the last record of these effects
    * (docs/code-harness/PROMPT_PARTS.md, 4.3). New effects start each activation, so its first policy call records
    * them. A refused commit, for example after a stop, leaves the last record as it is.
    */
  private def record(fields: Vector[PromptField]): Unit =
    if !recorded.contains(fields) then
      journal.state.asPolicy.flatMap(t => Running.of(t)).foreach { policy =>
        journal.commit(policy.note(Entry.PromptRecorded(fields))).foreach(_ => recorded = Some(fields))
      }

  /** The context of a policy call: the context of the effects, with the adapter in a `PolicyAdapter` (9). */
  private val policyContext: RuntimeContext = PolicyAdapter.around(summon[RuntimeContext])

  /** The context of a call of the goal leaf: the context of the effects, with the adapter in a `MarkerAdapter` (9). */
  private val goalContext: RuntimeContext = MarkerAdapter.leafContext(summon[RuntimeContext])

  /** The projection for this step, with its strategy and the reads of its update (`update`). The first step of a turn
    * updates the derived data. The later steps project from the same derived data, so it stays the same for the whole
    * turn (7.2, choice 2), and they have no reads. A step after a `StrategyChanged` updates the data of the new
    * strategy (CODE_HARNESS_CONTEXT.md, 8.1, rule 9).
    */
  private def project(log: Vector[Logged]): Either[String, (ContextStrategy, Projection, Vector[Entry.DerivedRead])] =
    val turn = HarnessEffects.turnStart(log)
    strategies.of(journal.state.config.strategy).flatMap { strategy =>
      derived.filter(_.strategy.name == strategy.name) match
        case Some(last) if turn.isDefined && last.turn == turn =>
          Right((last.strategy, last.strategy.project(log, last.data, limits.budget), Vector.empty))
        case last => update(log, turn, last.getOrElse(Derived(strategy))).map((view, reads) => (strategy, view, reads))
    }

  /** Updates the data of `last` for the turn `turn`, and gives the projection of the new data with the reads of the
    * update: the build of each derivation, and the nodes selected for the memory field. The effects commit the reads
    * when they send the request (`send`).
    */
  private def update(
      log : Vector[Logged],
      turn: Option[Long],
      last: Derived
  ): Either[String, (Projection, Vector[Entry.DerivedRead])] =
    val strategy: last.strategy.type = last.strategy
    strategy.update(log, last.data).left.map(_.message).map { data =>
      derived = Some(last.next(data, turn))
      zooms.setReader(ref => strategy.zoom(data, ref))
      zooms.setLog(MemoryLog.messages(log))
      val view  = strategy.project(log, data, limits.budget)
      val reads = strategy.reads.map { (derivation, build) =>
        val refs = if derivation == DerivationName.Memory then view.memoryNodes.map(_.map(_.ref)) else None
        Entry.DerivedRead(derivation, build, refs): Entry.DerivedRead
      }
      (view, reads)
    }

  /** A request of a step before its call (`prepare`): the strategy, its projection, the view with the calls note
    * (`withCalls`), the input of the policy, its recorded fields, and the reads of the update of the strategy. The
    * effects commit the reads and the fields only when they send the request, so a request that does not go out leaves
    * no record.
    */
  private final case class Prepared(
      strategy : ContextStrategy,
      projected: Projection,
      view     : Projection,
      input    : PolicyInput[T],
      fields   : Vector[PromptField],
      reads    : Vector[Entry.DerivedRead]
  )

  /** The request of this step from the journal now. */
  private def prepare(): Either[String, Prepared] =
    val log = journal.log
    project(log).flatMap { (strategy, projected, reads) =>
      val view  = withCalls(projected)
      val input =
        PolicyInput(task(log), reference, view.memory, view.userRequest, view.status, view.observation, view.history)
      HarnessEffects.recordedFields(policy.signature, input).left.map(_.message)
        .map(fields => Prepared(strategy, projected, view, input, fields, reads))
    }

  /** Sends `request` with the options of `model`: commits the reads of its update and its recorded fields, gives the
    * size of its view to `progress`, and calls the policy (`ask`).
    */
  private def send(
      request   : Prepared,
      mustAnswer: Boolean,
      model     : ModelChoice
  ): Either[String | UnparsedReply | Overflow, PolicyReply] =
    if request.reads.nonEmpty then
      journal.state.asPolicy.flatMap(t => Running.of(t)).foreach(policy =>
        journal.commit(notes(policy, request.reads)*): Unit
      )
    progress.projected(request.view.size, request.strategy.maxSize(limits.budget))
    if request.fields.nonEmpty then record(request.fields)
    ask(request.input, mustAnswer, model)

  def callPolicy(mustAnswer: Boolean): Either[String | UnparsedReply, PolicyReply] =
    // The model of the session now: a `ModelChanged` of this activation changes the next call (CLI_SCREEN.md, 14).
    val model = journal.state.config.model
    prepare().flatMap { sent =>
      send(sent, mustAnswer, model) match
        case Left(overflow: Overflow)      => afterOverflow(sent, overflow, mustAnswer, model)
        case Left(error: String)           => Left(error)
        case Left(unparsed: UnparsedReply) => Left(unparsed)
        case Right(reply)                  => Right(reply)
    }

  /** The end of a step whose request `sent` got the overflow error `overflow` (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
    * With `OverflowRule.NoRetry`, the error ends the step at once. With `OverflowRule.Learn`, the estimate of the model
    * of the call learns from the error (`TokenEstimate.learn`). It learns the window of the counts, and the ratio of
    * the refused request when the measure saw it (the decision of 2026-12-10). So a known window with a ratio that is
    * too high still gives a smaller tail. The derived data gets an update with the smaller tail. The step then calls
    * again one time, but only with the proof that the new projection has fewer characters than the projection of `sent`
    * (`Smaller`). Else the error ends the step with no second call, because the same request would get the same error
    * (the review of 2026-12-09, finding 5). Each error with no call again says so. The error comes before the cell of
    * the step, so no cell runs again. The call again spends one more call of the budget. With `OverflowRule.Learn`, the
    * step commits an `Overflowed` when it knows its result: before the reads of the call again, or before it ends
    * (`overflowed`, the live check of 2026-12-09).
    */
  private def afterOverflow(
      sent      : Prepared,
      overflow  : Overflow,
      mustAnswer: Boolean,
      model     : ModelChoice
  ): Either[String | UnparsedReply, PolicyReply] =
    onOverflow match
      case OverflowRule.NoRetry         => Left(HarnessEffects.noCallAgain(overflow, HarnessEffects.NoTail))
      case OverflowRule.Learn(estimate) =>
        val learned = estimate.overflowed(model.fullName, overflow)
        // The data stays, and the next projection updates it with the smaller tail.
        derived = derived.map(last => last.next(last.data, None))
        prepare() match
          case Left(error) =>
            overflowed(model, overflow, learned, OverflowResult.NoRequest)
            Left(error)
          case Right(retry) => Smaller.below(sent, retry)(_.projected.size) match
              case Some(smaller) =>
                overflowed(model, overflow, learned, OverflowResult.CalledAgain)
                again(smaller, mustAnswer, model, estimate)
              case None =>
                overflowed(model, overflow, learned, OverflowResult.NotSmaller)
                Left(HarnessEffects.noCallAgain(overflow, HarnessEffects.NotSmaller))

  /** The call again of a step after an overflow, with the proof that its request is smaller. A second overflow ends the
    * step: the estimate learns from it too, and no third call goes out.
    */
  private def again(
      smaller   : Smaller[Prepared],
      mustAnswer: Boolean,
      model     : ModelChoice,
      estimate  : SessionEstimate
  ): Either[String | UnparsedReply, PolicyReply] =
    send(smaller.request, mustAnswer, model) match
      case Left(overflow: Overflow) =>
        overflowed(model, overflow, estimate.overflowed(model.fullName, overflow), OverflowResult.RefusedAgain)
        Left(overflow.message)
      case Left(error: String)           => Left(error)
      case Left(unparsed: UnparsedReply) => Left(unparsed)
      case Right(reply)                  => Right(reply)

  /** Commits the record of the overflow error `overflow` of a policy call to `model` (`Entry.Overflowed`), with what
    * the estimate learned and the result of the step. The text of the error has the known secrets masked, and at most
    * `ReplyStart` characters (`HarnessEffects.start`). A refused commit, for example after a stop, leaves no record, as
    * with a read.
    */
  private def overflowed(
      model   : ModelChoice,
      overflow: Overflow,
      learned : OverflowLesson,
      result  : OverflowResult
  ): Unit =
    val error = HarnessEffects.start(overflow.message, recorder.maskOutput)
    val facts = OverflowFacts(model.fullName, learned, result, error)
    journal.state.asPolicy.flatMap(t => Running.of(t)).foreach(policy =>
      journal.commit(policy.note(Entry.Overflowed(facts))): Unit
    )

  /** Commits the record of the count of a policy call to `model` (`Entry.Counted`, CODE_HARNESS_CONTEXT.md, 8.5,
    * invariant I5): the tokens of the request `request`, and the estimate `estimate` of the tail for it. A refused
    * commit, for example after a stop, leaves no record, as with a read.
    */
  private def countedCall(model: ModelChoice, request: CountedRequest, estimate: RequestEstimate): Unit =
    val facts = CountFacts(model.fullName, request.tokens, estimate.tokens, estimate.known)
    journal.state.asPolicy.flatMap(t => Running.of(t)).foreach(policy =>
      journal.commit(policy.note(Entry.Counted(facts))): Unit
    )

  /** The call of `policy` with `input` and the options of `model`. A reply that did not parse is the result of its
    * step, so the call gives it in the place of an error, and a stop that cuts the call still gives the error of the
    * runner (9). The call decides from the typed error of the LM layer if it is an overflow (`Overflow.of`), before the
    * error becomes a text (the review of 2026-12-09, finding 6). The overflow gets the characters of the refused
    * request from the measure of the call (`RequestMeasure.sent`, the decision of 2026-12-10). With
    * `OverflowRule.Learn`, the size of the request of the last model call with a usage goes to the estimate of `model`
    * (`RequestMeasure`).
    */
  private def ask(
      input     : PolicyInput[T],
      mustAnswer: Boolean,
      model     : ModelChoice
  ): Either[String | UnparsedReply | Overflow, PolicyReply] =
    val number             = drafts.map(d => d -> d.begin())
    val streamed           = number.fold(policyContext)((d, n) => PolicyStream.around(policyContext, d, n))
    val (measure, context) = RequestMeasure.of(streamed)
    // The pieces of a request that went out: the texts of the fields of the input, and its system message (8.5).
    def sentOf(request: LmRequest): SentRequest = SentRequest.of(model.fullName, Piece.texts(input), request)
    val options                                 = HarnessEffects.optionsOf(model.options)
    val tokens                                  = UsageTracker()
    val call                                    = () =>
      UsageScope.track(tokens)(policy(input, options)(using context)) match
        case Left(error: ParseError) => Right(Left(HarnessEffects.unparsed(error, recorder.maskOutput)))
        case Left(error)             => Overflow.of(error, measure.sent.map(sentOf)).map(overflow => Right(Left(overflow)))
            .getOrElse(Left(error.message))
        case Right(step) => Right(Right(step))
    try
      spendOne().flatMap(_ => runner.run(call)).flatMap {
        case Left(refused) => Left(refused)
        case Right(step)   =>
          val code = step.output.cell
          // The code of the last step of a chat does not run (4.3).
          Right(PolicyReply(step.output.reasoning, step.output.text, if mustAnswer then None else code))
      }
    finally
      number.foreach((d, n) => d.end(n))
      HarnessEffects.lastUsage(tokens).foreach(u => progress.used(u.promptTokens, u.completionTokens))
      onOverflow match
        case OverflowRule.Learn(estimate) => measure.counted.foreach { (request, usage) =>
            val counted = CountedRequest.of(sentOf(request), usage)
            countedCall(model, counted, estimate.observed(model.fullName, counted))
          }
        case OverflowRule.NoRetry => ()

  /** `view` with the calls that are left after the call of this step at the end of its status, for a step of the top
    * session (8.2, `CallsLeft`). `spendOne` spends that call, and then the budget keeps the calls of the next steps, so
    * the note gives the calls that the cell of this step can spend. A child gets no note.
    */
  private def withCalls(view: Projection): Projection =
    if !top then view
    else
      val now   = budget()
      val calls = keptAfter()
      view.copy(status = s"${view.status} ${CallsLeft(now.leftAfterStep(calls), calls, now.of).render}")

  /** The calls that the top session keeps after the call of the open step: the steps that it can still make. */
  private def keptAfter(): Int =
    val state = journal.state
    HarnessEffects.stepsAfter(state.config.kind, state.config.steps, state.position)

  /** Spends the call of a policy step: a call of the top session that keeps the calls of its next steps, or a shared
    * call of a child (8.2, the reserve).
    */
  private def spendOne(): Either[String, Unit] =
    val now = budget()
    if top then now.spend().map(_ => now.keep(keptAfter()))
    else now.spendShared()

  /** The answer of `goalLeaf` about `goal` after the last turn of the journal (8.5): one call with the text of the last
    * turn in `limits.turnTextChars` characters (`turnText`), `blocker`, and the options of the model of the session. It
    * runs through `runner`, so a stop of the session cuts it. Effects with no leaf give an error. The call has the
    * adapter of the context in a `MarkerAdapter`, so a near-marker of the reply, for example `[[ ## completed ##]]`,
    * counts as the exact marker.
    */
  override def checkGoal(goal: String, blocker: String): Either[String, GoalCheck] =
    goalLeaf.toRight("this session has no goal leaf").flatMap { leaf =>
      val question = GoalQuestion(goal, turnText(journal.log, limits.turnTextChars), blocker)
      val options  = HarnessEffects.optionsOf(journal.state.config.model.options)
      runner.run(() => leaf(question, options)(using goalContext).map(_.output.check).left.map(_.message))
    }

  def runCell(cell: Long, code: String): CellResult =
    val last = HarnessEffects.lastStep(journal)
    recorder.startCell(cell)
    store.begin(journal.state.store)
    val run = repl.run(code)
    host.foreach(_.join())
    val stop = HarnessEffects.unsafe(repl)
    stop.foreach { reason =>
      // A thread of the cell can still run. After the close, its calls get no id and reach no handler.
      recorder.close()
      journal.run(Command.Abort(reason), Source.Harness): Unit
    }
    val writes = run.outcome match
      case CellOutcome.Ok | CellOutcome.Submitted(_) => store.writes
      case _                                         => Map.empty
    // A turn that stops, a cell that submitted and the cell of the last step have no next cell, so no new REPL (6).
    val next        = stop.isEmpty && !last && !HarnessEffects.submitted(run.outcome)
    val note        = if next then HarnessEffects.restartReason(repl).map(restart(code, run, _)) else None
    val observation = HarnessEffects.observation(run, limits.maxObservation, cell, recorder)
    CellResult((observation ++ note).mkString("\n"), run.outcome, writes)

  /** Closes the current REPL. */
  def close(): Unit = repl.close()

  /** Stops the running cell of the current REPL, and keeps the REPL (10.3, phase 7: the hard stop of a session). */
  def stopCell(): Unit = repl.stopCell()

  /** True when a cell thread of the current REPL did not stop (protection 3 of Phase 0). */
  def unclean: Boolean = repl.unclean

  /** Closes the current REPL, starts a new one, and gives the note of the lost names (6). The journal does not have the
    * `Observed` of this cell yet. So the note takes the names of the earlier cells from the log, and the names of this
    * cell from its code when it completed. A failed cell defines nothing.
    */
  private def restart(code: String, run: CellRun, reason: String): String =
    repl.close()
    repl = newRepl()
    val defined = if run.outcome == CellOutcome.Ok then topLevelNames(code).distinct else Vector.empty
    val earlier = lostNames(journal.log).map(_._1).distinct.filterNot(defined.contains)
    HarnessEffects.restartNote(reason, earlier ++ defined, run.outcome)

/** The derived data `data` of `strategy`, with `turn`, the seq of the `TurnStarted` of the turn of its last update. The
  * type of `data` is the type of the data of `strategy`, so the effects give each strategy only its own data.
  */
private[harness] sealed trait Derived:
  val strategy: ContextStrategy
  val data: strategy.D
  val turn: Option[Long]

  /** The data `fresh` of the same strategy, after an update for the turn `at`. */
  def next(fresh: strategy.D, at: Option[Long]): Derived = Derived.of(strategy)(fresh, at)

private[harness] object Derived:

  /** The empty data of `strategy`, before its first update. */
  def apply(strategy: ContextStrategy): Derived = of(strategy)(strategy.empty, None)

  def of(s: ContextStrategy)(d: s.D, at: Option[Long]): Derived =
    new Derived:
      val strategy: s.type = s
      val data: s.D        = d
      val turn             = at

/** What the effects of a session do after an overflow error of the provider (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
  * Each session gives its rule explicitly (the review of 2026-12-09, finding 6), so no session gets an estimate that no
  * strategy reads.
  */
enum OverflowRule:

  /** The error ends the step at once, with no second call. The strategy of the session reads no estimate, so a call
    * again would send the same request. A program call and a child of `rlm` have this rule: the plain window has no
    * tail. Such a session cannot repair a ratio that is too high. So a tail that a caller gives it with no estimate
    * counts `HarnessLimits.CharsPerToken` (3). That is fewer than the start of a work session (`TokenEstimate.Start`).
    */
  case NoRetry

  /** The estimate of the tokens of the session learns from each call and from each overflow error, and the strategy of
    * the session reads it. After an overflow, the step calls again one time when its new request is smaller
    * (`Smaller`), else the error ends the step at once. A work session has this rule.
    */
  case Learn(estimate: SessionEstimate)

/** A request `request` for a call again after an overflow error, whose context has fewer characters than the context of
  * the refused request (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). Only `below` makes a value, so each call again after an
  * overflow has this proof (the review of 2026-12-09, finding 5).
  */
private[harness] final class Smaller[A] private (val request: A)

private[harness] object Smaller:

  /** `retry` with the proof, when the characters of its context (`chars`) are fewer than those of `refused`, else none.
    */
  def below[A](refused: A, retry: A)(chars: A => Int): Option[Smaller[A]] =
    Option.when(chars(retry) < chars(refused))(new Smaller(retry))

object HarnessEffects:

  /** The reason of an overflow with no call again in a session with `OverflowRule.NoRetry`. */
  private[harness] val NoTail = "this session has no tail, so its context cannot get smaller"

  /** The reason of an overflow with no call again when the new projection is not smaller (`Smaller`). */
  private[harness] val NotSmaller = "the context of the step did not get smaller after the overflow"

  /** The error of the overflow `overflow` after which the step makes no call again, for the reason `reason`
    * (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). The text of the provider comes first.
    */
  private[harness] def noCallAgain(overflow: Overflow, reason: String): String =
    s"${overflow.message} (The harness made no call again: $reason.)"

  /** The policy calls that a session can still make after the call of the step at `position` of a turn of the kind
    * `kind` with `steps` steps (8.2, the reserve). A program turn has the steps 0 to `steps - 1`. A chat turn has one
    * more step after them, which only answers (4.3). A position with no open step gives 0.
    */
  def stepsAfter(kind: TurnKind, steps: Int, position: Position): Int =
    val last = if kind == TurnKind.Chat then steps else steps - 1
    position match
      case Position.InPolicy(step)   => (last - step).max(0)
      case Position.BeforeStep(step) => (last - step).max(0)
      case _                         => 0

  /** The recorded form of the input field `name` with the document `doc`: its text, and a part for each span of the
    * outline (docs/code-harness/PROMPT_PARTS.md, 4.3).
    */
  def field(name: String, doc: Doc): PromptField =
    PromptField(name, doc.layout, doc.outline.map(s => PromptPart(s.start, s.end, s.path)))

  /** The recorded fields of a call of a leaf with `signature` and `input` (docs/signatures/PROMPT_FORMS.md, 7.8): the
    * text and the parts of each formed field of the input, from the Docs of the view of `signature`
    * (`PromptView.docs`). The adapter of the call shows the same Docs (V9), so the recorded text is the text of the
    * request (H2). A field with no form is not recorded. A value that its form cannot decode is an error, as in the
    * adapter.
    */
  def recordedFields[I](signature: Signature[I, ?], input: I): Either[DspyError, Vector[PromptField]] =
    signature.view.docs(signature.inputShape.encode(input)).map(_.map(field))

  /** The option bag of the provider of `options`, the options of the model of a session: the options of each request of
    * a call to the policy, for example `reasoning_effort` (CLI_SCREEN.md, 14.4).
    */
  private[harness] def optionsOf(options: Map[String, Json]): DynamicValue.Record =
    DynamicValues.recordFromEntries(options.toVector.sortBy(_._1).map((key, value) => key -> value.toDynamicValue))

  /** The usage of the last model call of `tokens`, or none. The policy has no fallback adapter since 2026-12-03, so a
    * step makes one model call (9). When a call makes more, the prompt of the last call is the context of the step.
    */
  private def lastUsage(tokens: UsageTracker): Option[LmUsage] =
    tokens.usageData.values.flatMap(_.lastOption).lastOption

  /** The most characters of the start of a reply in the error of a policy call, and of the start of the text of an
    * overflow error in its record.
    */
  private val ReplyStart = 200

  /** The start of `text` for a record: `mask` masks the known secrets of the whole text before the cut, so the cut
    * cannot keep a part of a secret that the mask does not find (5.6). The start has at most `ReplyStart` characters,
    * and a cut start ends with `[cut]`. A surrogate pair stays whole, because the writer of a session file refuses a
    * surrogate with no pair.
    */
  private def start(text: String, mask: String => String): String =
    val masked = mask(text.strip)
    if masked.length <= ReplyStart then masked else s"${textPrefix(masked, ReplyStart)} [cut]"

  /** The reply of a policy call that did not parse (9): the message of the parse error, and the start of the reply. The
    * parse error of an adapter does not show the reply, so the start has at most `ReplyStart` characters of it, and the
    * model and a person see what the model wrote. An empty reply has an empty start. `mask` masks the known secrets of
    * the whole reply before the cut, so the cut cannot keep a part of a secret that the mask does not find (5.6). The
    * journal masks the two texts again, as it does for each entry.
    */
  private def unparsed(error: ParseError, mask: String => String): UnparsedReply =
    UnparsedReply(error.message, start(error.raw.getOrElse(""), mask))

  /** The preview of a cell, then any compile hint that the cut removed. */
  private def observation(run: CellRun, max: Int, cell: Long, recorder: Recorder): Vector[String] =
    val text  = recorder.maskOutput(run.text)
    val shown = if text.length <= max then text else Window.cellPreview(text, max, cell, recorder.savedCommands(cell))
    val hints = run.outcome match
      case CellOutcome.CompileError(lines) =>
        lines.filter(_.startsWith("Hint:")).map(recorder.maskOutput).filterNot(shown.contains)
      case _ => Vector.empty
    shown +: hints

  /** True when the open cell of `journal` is in the last step that can run a cell (4.3). A program turn ends after the
    * step `steps - 1`, and the step `steps` of a chat only answers, because its code does not run.
    */
  private def lastStep(journal: Journal): Boolean =
    journal.state.position match
      case Position.InCell(step, _, _) => step + 1 >= journal.state.config.steps
      case _                           => false

  /** The seq of the last `TurnStarted` of `log`: the start of the open turn. None for a log with no turn. */
  private def turnStart(log: Vector[Logged]): Option[Long] =
    log.reverseIterator.collectFirst { case Logged(seq, _, Entry.TurnStarted) => seq }

  /** True for a cell that ended by `submit`, which ends the turn (5.1). */
  private def submitted(outcome: CellOutcome): Boolean =
    outcome match
      case CellOutcome.Submitted(_) => true
      case _                        => false

  /** The reason for a new REPL after a cell (6), or none. The compiler reason comes first, because its note tells the
    * policy that it can run the failed cell again.
    */
  private def restartReason(repl: ScalaRepl): Option[String] =
    if repl.needsRestart then Some("the compiler could not go on after this error")
    else if repl.full then Some("the REPL ran its limit of cells")
    else None

  /** The note after a new REPL (6), with its reason and the names of the cells that the new REPL does not have. A new
    * activation gives the same text (`NewReplNote`). A cell that did not compile never ran, so it repeats no side
    * effect, and the note tells the policy that it can run the cell again. A cell that ran can have side effects, so
    * the note does not tell the policy to run it again.
    */
  private def restartNote(reason: String, names: Vector[String], outcome: CellOutcome): String =
    val again = outcome match
      case CellOutcome.CompileError(_) => " Then you can run the failed cell again."
      case _                           => ""
    NewReplNote.text(reason, names) + again

  /** The reason to stop the turn after a cell, when the REPL cannot run the next cell safely (6). A full REPL does not
    * stop the turn: the harness starts a new REPL for it (`restartReason`).
    */
  private def unsafe(repl: ScalaRepl): Option[String] =
    val reasons = Vector(
      repl.unclean     -> "the thread of a cell did not stop after its timeout",
      repl.outOfMemory -> "the heap guard stopped a cell and closed the REPL"
    ).collect { case (true, reason) => reason }
    Option.when(reasons.nonEmpty)(reasons.mkString("; ") + ", so the harness stopped the turn")
