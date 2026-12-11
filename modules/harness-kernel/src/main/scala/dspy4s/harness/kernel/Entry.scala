package dspy4s.harness.kernel

import dspy4s.harness.guest.SessionSchemas.given
import dspy4s.harness.guest.StrategyName
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json

import java.util.Locale

/** The sender of an entry (4.1). */
enum Source derives Schema, CanEqual:
  case User, Controller, Harness, Policy
  case Child(session: SessionId)

  /** The cell of a parent session: the sender of the task of an `rlm` child (8.2). `effect` is the `rlm` or
    * `rlmBatched` call in the journal of `session`, so the journal of a child links to the call of its parent.
    */
  case Parent(session: SessionId, effect: EffectId)

/** `External` marks a value that came from outside the session, for example a web page (5.6). */
enum Taint derives Schema, CanEqual:
  case Trusted, External

/** The data that the model never sees (4.1). `required` tells a reader what to do with an entry that it cannot decode:
  * it stops a rebuild if `required` is true, and it skips the entry if `required` is false.
  */
final case class Meta(atMillis: Long, source: Source, taint: Taint, required: Boolean) derives Schema, CanEqual

/** The outcome of a guest API call (4.1). */
enum EffectResult derives Schema, CanEqual:

  /** The value for a replay, and the text for a reader. */
  case Value(value: Json, rendered: String)

  case Error(message: String)

  /** A pending call (5.5). */
  case NeedsApproval(rule: GuardRule)

  /** A stop or a crash cut the call. */
  case Unknown

/** The outcome of a cell. The cases come from the sketch of section 12. */
enum CellOutcome derives Schema, CanEqual:
  case Ok
  case CompileError(diagnostics: Vector[String])
  case Failed(exception: String)
  case TimedOut(afterMillis: Long)
  case Submitted(value: Json)

  /** The outcome in words for a person, with no Scala value. The terminal shows these words on the first line of the
    * output of a cell:
    *
    *   - `Ok`: `ok`.
    *   - `CompileError`: `the cell did not compile`. The output of the cell holds the errors, so the words do not
    *     repeat them.
    *   - `Failed`: `the cell failed: ` and the exception.
    *   - `TimedOut`: `the cell stopped: it did not end in N s`, with N the whole seconds.
    *   - `Submitted`: `the cell submitted: ` and the value. A text value has no quotes, and another value is JSON.
    */
  def words: String =
    this match
      case Ok                            => "ok"
      case CompileError(_)               => "the cell did not compile"
      case Failed(exception)             => s"the cell failed: $exception"
      case TimedOut(afterMillis)         => s"the cell stopped: it did not end in ${afterMillis / 1000} s"
      case Submitted(Json.String(value)) => s"the cell submitted: $value"
      case Submitted(value)              => s"the cell submitted: ${value.print}"

/** The outcome of a turn (4.1, 4.3). */
enum TurnOutcome derives Schema, CanEqual:
  case Replied(text: String)
  case Submitted(value: Json)
  case Exhausted
  case Aborted
  case Crashed
  case Failed(error: String)

  /** The text of the report of a turn with this outcome (8.6). The owner reads it with a model, and the terminal shows
    * it, so it gives the outcome in words and not as a Scala value:
    *
    *   - `Submitted`: `The turn ended with submit: ` and the value. A text value has no quotes, and another value is
    *     JSON.
    *   - `Replied`: `The turn ended with a reply: ` and the reply.
    *   - `Exhausted`, `Aborted` and `Crashed`: one sentence that tells what ended the turn.
    *   - `Failed`: `The turn failed: ` and the error.
    */
  def report: String =
    this match
      case Submitted(Json.String(value)) => s"The turn ended with submit: $value"
      case Submitted(value)              => s"The turn ended with submit: ${value.print}"
      case Replied(reply)                => s"The turn ended with a reply: $reply"
      case Exhausted                     => "The turn ended: it used all its steps and gave no result."
      case Aborted                       => "The turn ended: a stop ended it."
      case Crashed                       => "The turn crashed: its host stopped during the turn."
      case Failed(message)               => s"The turn failed: $message"

/** The outcome of a session (8.4). The cases come from the sketch of section 12. */
enum SessionOutcome derives Schema, CanEqual:
  case Merged, Parked
  case Abandoned(reason: String)
  case Replaced(by: SessionId)

  /** The outcome in words, with no reason, for example `abandoned` or `replaced by s2`. The `Ended` entry holds the
    * reason, so a text that adds the reason shows it one time. The report to the owner and the terminal use these
    * words.
    */
  def words: String =
    this match
      case Merged       => "merged"
      case Parked       => "parked"
      case Abandoned(_) => "abandoned"
      case Replaced(by) => s"replaced by ${by.value}"

  /** The text of the end of a session with this outcome and `reason` (8.6): the report to the owner and the line of the
    * terminal. It gives the reason one time.
    */
  def report(reason: String): String = s"The session ended: $words, $reason."

/** Which jobs a stop covers (10.3). */
enum JobSelector derives Schema, CanEqual:
  case One(job: EffectId)

  /** The open turn, or the last turn if no turn is open. */
  case OfLastTurn

  case All

/** The end of a job that its host saw (10.3). `Stopped` is the end after a stop: a stop mark, or the close of the host.
  * The end holds no output, so the output of a job stays lost after a restart.
  */
enum JobEnd derives Schema, CanEqual:
  case Exited(code: Int)
  case Stopped

/** The answer of the `goal` leaf in the journal (8.5).
  *
  * @param met
  *   true when the goal is met now
  * @param reason
  *   why the goal is met or not met, in one or two sentences
  * @param blocker
  *   what stops the work now, or an empty text when nothing stops it
  * @param same
  *   true when `blocker` is the blocker of the last check
  */
final case class GoalCheck(met: Boolean, reason: String, blocker: String, same: Boolean) derives Schema, CanEqual

/** Why a goal loop ended (8.5). */
enum LoopEnd derives Schema, CanEqual:

  /** A check says that the goal is met. */
  case Met(reason: String)

  /** Three checks in a row have the same blocker. */
  case Blocked(blocker: String)

  /** The count of the unattended turns is at the limit of the loop, and the goal is not met. */
  case Limit

  /** `/goal off`, or the end of the loop of the owner. */
  case Off

  /** A stop of the person: `/stop`, `/stopall` or Ctrl-C. */
  case Stopped

  /** An `Activate`: a restart takes the permission back. */
  case Restarted

  /** One word for the card of a session and for `/goal`: `met`, `blocked`, `limit`, `off`, `stopped` or `restarted`.
    */
  def words: String =
    this match
      case Met(_)     => "met"
      case Blocked(_) => "blocked"
      case Limit      => "limit"
      case Off        => "off"
      case Stopped    => "stopped"
      case Restarted  => "restarted"

  /** The first line of the report to the owner at the end of the loop (8.5). The owner reads it with a model, so it
    * gives the end in words, and not as a Scala value.
    */
  def report: String =
    this match
      case Met(reason)      => s"The goal loop ended: the goal is met. $reason"
      case Blocked(blocker) => s"The goal loop ended: the work is blocked: $blocker"
      case Limit            => "The goal loop ended: it used all its turns, and the goal is not met."
      case Off              => "The goal loop ended: the person or the owner turned it off."
      case Stopped          => "The goal loop ended: the person stopped the session."
      case Restarted        => "The goal loop ended: the host started again."

/** The entries of a journal (4.1). The entries of one turn form a small language:
  * {{{
  * Turn ::= TurnStarted Step* TurnEnded
  * Step ::= StepStarted ( DerivedRead | PromptRecorded | Overflowed )* [ Acted [ Cell ] | Unparsed ]
  * Cell ::= ( EffectStarted | EffectDone )* Observed
  * }}}
  * `Input`, `StopRequested`, `JobsStopRequested`, `JobEnded`, `Granted`, `ScopeRecorded`, `ModelChanged`,
  * `StrategyChanged` and the entries of the goal loop (`GoalChanged`, `GoalLoopStarted`, `GoalChecked` and
  * `GoalLoopEnded`, 8.5) can occur at any place. `Releasing` occurs only with no open turn, and each `Released` comes
  * after it (8.7):
  * {{{
  * Release ::= Releasing JobsStopRequested? Released* Ended
  * }}}
  */
enum Entry derives Schema, CanEqual:

  /** A start, a reopen, or the first entry after a crash. */
  case Activated(versions: Versions, config: SessionConfig)

  /** A message from the sender `from` (SESSION_STATE.md, 6.3). The fold reads the sender from the entry, and `sourceOf`
    * gives the entry the same source.
    */
  case Input(request: RequestId, text: String, values: Map[String, Json], from: Source)

  case TurnStarted

  /** The intent of the LM call. */
  case StepStarted(step: Int)

  /** The outcome of the LM call, and the intent of the cell. */
  case Acted(reasoning: String, text: String, code: Option[String])

  /** The intent of a guest API call. */
  case EffectStarted(id: EffectId, op: String, args: Json)

  /** The outcome of the guest API call. */
  case EffectDone(id: EffectId, result: EffectResult)

  /** The outcome of the cell. */
  case Observed(output: String, outcome: CellOutcome, writes: Map[String, Json])

  case StopRequested(reason: String)

  /** A stop of jobs, apart from the turn (10.3). */
  case JobsStopRequested(which: JobSelector, reason: String)

  /** A person widened the guard (5.5). */
  case Granted(request: RequestId, rule: GuardRule, lifetime: GrantLifetime)

  /** The git head of the scope, at the end of each turn. */
  case ScopeRecorded(head: String, clean: Boolean)

  /** The start of the release of the session with its plan (CODE_HARNESS.md, 7.9; 8.7). After it the session takes no
    * message and no grant, and no turn starts, so a turn never runs in a folder that the release removes. After a
    * crash, the host goes on from the first item with no `Released`.
    */
  case Releasing(plan: Vector[ReleaseItem])

  /** One step of the release plan of the session, after its `Releasing` and before its `Ended` (CODE_HARNESS.md, 7.9;
    * 8.7).
    */
  case Released(step: ReleaseStep)

  case TurnEnded(outcome: TurnOutcome)

  case Ended(outcome: SessionOutcome, reason: String)

  /** A person changed the model of the session, for example its reasoning effort (CLI_SCREEN.md, 14.4). The fold puts
    * it in the configuration, so the next call to the policy and a reopen use it.
    */
  case ModelChanged(model: ModelChoice)

  /** A person changed the context strategy of the session (CODE_HARNESS_CONTEXT.md, 8.1, rule 9). The fold puts it in
    * the configuration, as `ModelChanged` does with the model, so the next update of the projection and a reopen use
    * it. Each strategy derives its data from the journal, so the change loses no text.
    */
  case StrategyChanged(strategy: StrategyName)

  /** The end of a job (10.3). The host commits it at the end of each job, also with no `report`, so a later host gives
    * the status of the job and not `Lost`. The fold puts the end in the record of the job.
    */
  case JobEnded(job: EffectId, end: JobEnd)

  /** The new goal of the session (8.5). The fold puts it in the configuration, as `ModelChanged` does with the model,
    * so a reopen keeps it.
    */
  case GoalChanged(goal: String)

  /** The start of a goal loop with the limit `limit` (8.5). Only the person starts it, or the owner in `Begin`. */
  case GoalLoopStarted(limit: Int)

  /** The answer of the goal leaf after a turn (8.5). */
  case GoalChecked(check: GoalCheck)

  /** The end of the goal loop (8.5). */
  case GoalLoopEnded(end: LoopEnd)

  /** The derived data that the first step of a turn read (CODE_HARNESS_DESIGN.md, 7.2, choice 3): the derivation and
    * the newest build number of its store. A memory read also records the node references in the projected policy
    * context. None means the journal has no record of the references. A later read up to the same build gives the same
    * saved lines. This entry comes after `StepStarted` and before `Acted`, and changes no session state.
    */
  case DerivedRead(derivation: DerivationName, build: Long, memoryRefs: Option[Vector[String]] = None)

  /** The recorded input fields of the policy call of a step (docs/code-harness/PROMPT_PARTS.md, 4.3): the text of each
    * field and its labeled parts. The harness records the fields at the first policy call of an activation, and again
    * when they change. It comes after the `StepStarted` and before the `Acted` of the step, as a `DerivedRead`, and the
    * fold ignores it. This case is the last one, so the earlier cases keep their places.
    */
  case PromptRecorded(fields: Vector[PromptField])

  /** A reply of the model of the session proved native reasoning (docs/code-harness/PROVIDERS.md, rules 12 and 13). The
    * host records it when it wrote `"nativeReasoning": true` in the provider file, and one time for each pair in a
    * session when the file says `false`. It can occur at any place of an open session, and the fold ignores it. This
    * case is the last one, so the earlier cases keep their places.
    */
  case ReasoningProved(proof: ReasoningProof)

  /** The outcome of an LM call whose reply did not parse (CODE_HARNESS_DESIGN.md, 9; the choice of 2026-12-03): the
    * message of the parse error, and the start of the reply. It comes in place of the `Acted` of the step, so no cell
    * runs, and the turn goes to the next step. This case is the last one, so the earlier cases keep their places.
    */
  case Unparsed(error: String, start: String)

  /** An overflow error of the policy call of a step, from which the estimate of the tokens of the model learned
    * (CODE_HARNESS_CONTEXT.md, 8.1, rule 8; the live check of 2026-12-09). The effects write it in the step of the
    * refused call, when the step knows its result: after the reads of the refused request, and before the reads of a
    * call again. It comes after `StepStarted` and before `Acted`, as a `DerivedRead`, and the fold ignores it. Only a
    * work session writes it (`OverflowRule.Learn`). With `OverflowRule.NoRetry`, the error of the step or of the turn
    * already names the refusal, and the estimate learns nothing. This case is the last one, so the earlier cases keep
    * their places.
    */
  case Overflowed(facts: OverflowFacts)

  /** The count of the tokens of the policy call of a step, and the estimate of the tail for its request
    * (CODE_HARNESS_CONTEXT.md, 8.5, invariant I5). The effects write it after a call whose reply has a usage, so each
    * such call shows the part of the estimate that came from the counts of its pieces. It comes after `StepStarted` and
    * before `Acted`, as a `DerivedRead`, and the fold ignores it. Only a work session writes it (`OverflowRule.Learn`).
    * This case is the last one, so the earlier cases keep their places.
    */
  case Counted(facts: CountFacts)

/** The facts of an overflow error of a policy call (CODE_HARNESS_CONTEXT.md, 8.1, rule 8): the model of the call
  * (`ModelChoice.fullName`), what the estimate of the tokens learned, what the step did, and the start of the text of
  * the error. The counts of the error are a part of the lesson (the decision of 2026-12-10). So an entry has counts
  * exactly when the error had counts. For an error with no counts, the text is the only proof of the reason that the
  * harness called the error an overflow.
  */
final case class OverflowFacts(
    model  : String,
    learned: OverflowLesson,
    result : OverflowResult,
    error  : String
) derives Schema, CanEqual:

  /** The counts of the error, or none for an error with no counts. */
  def counts: Option[OverflowCounts] = learned.errorCounts

  /** The line of the client and of the story of the inspector: the refusal, what the tail of the model uses now, and
    * what the step did.
    */
  def words: String =
    val head    = s"The provider refused a request to $model as too long"
    val refusal = counts.fold(s"$head, with no counts in the error.") { c =>
      s"$head: the request had ${grouped(c.requested)} tokens, and the window has ${grouped(c.window)}."
    }
    s"$refusal ${learned.words} ${result.words}"

/** The count of the tokens of one policy request and its estimate (CODE_HARNESS_CONTEXT.md, 8.5, invariant I5): the
  * model of the call (`ModelChoice.fullName`), the prompt tokens of the usage of the reply, the estimate of the measure
  * of the tail for the request, and the part of the estimate that came from the counts of its pieces. The rest of the
  * estimate came from the ratio of rule 1.
  */
final case class CountFacts(model: String, tokens: Long, estimate: Long, known: Long) derives Schema, CanEqual:

  /** The line of the story of the inspector, for example `The request to m had 1,200 tokens, and the estimate was
    * 1,180, with 900 from the counts of its pieces.`
    */
  def words: String =
    s"The request to $model had ${grouped(tokens)} tokens, and the estimate was ${grouped(estimate)}, with " +
      s"${grouped(known)} from the counts of its pieces."

/** The counts in the text of an overflow error (CODE_HARNESS_CONTEXT.md, 8.1, rule 8): the context window of the model
  * and the tokens of the request that the provider refused, both in tokens.
  */
final case class OverflowCounts(window: Long, requested: Long) derives Schema, CanEqual

/** What the estimate of the tokens of a model learned from an overflow error (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
  * Each case has each fact that it always has, and no other (the decision of 2026-12-10).
  */
enum OverflowLesson derives Schema, CanEqual:

  /** An error with the counts `counts`, of a request whose characters the harness did not measure: the window of the
    * estimate after the error, `tokens`. The ratio of the estimate did not change.
    */
  case ContextWindow(counts: OverflowCounts, tokens: Long)

  /** The part of its tokens that the tail takes, after an error with no counts. */
  case Part(part: Double)

  /** An error with the counts `counts`, of a request of `chars` characters: the window of the estimate after the error,
    * `tokens`, and its ratio, `ratio` characters for each token. The ratio is `chars` divided by the requested tokens
    * of the counts, in the bounds of the estimate.
    */
  case WindowAndRatio(counts: OverflowCounts, chars: Long, tokens: Long, ratio: Double)

  /** The counts of the error, or none for an error with no counts. */
  def errorCounts: Option[OverflowCounts] =
    this match
      case ContextWindow(counts, _)        => Some(counts)
      case Part(_)                         => None
      case WindowAndRatio(counts, _, _, _) => Some(counts)

  /** The lesson in words, for example `The tail of this model now takes 50% of its tokens.` A ratio has two decimals,
    * and the default locale does not change the text.
    */
  def words: String =
    this match
      case ContextWindow(_, tokens) => s"${OverflowLesson.windowWords(tokens)}."
      case Part(part)               => s"The tail of this model now takes ${math.round(part * 100)}% of its tokens."
      case lesson: WindowAndRatio   =>
        val ratio = "%.2f".formatLocal(Locale.ROOT, lesson.ratio)
        s"${OverflowLesson.windowWords(lesson.tokens)}, and $ratio characters for each token: the refused request had " +
          s"${grouped(lesson.chars)} characters."

object OverflowLesson:

  /** The words of the window that the tail uses now, for example `The tail of this model now uses a window of at most
    * 65,536 tokens`.
    */
  private def windowWords(tokens: Long): String =
    s"The tail of this model now uses a window of at most ${grouped(tokens)} tokens"

/** What a step did after an overflow error of its policy call (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). */
enum OverflowResult derives Schema, CanEqual:

  /** The step called the policy again, with a smaller request. */
  case CalledAgain

  /** The step ended with the error, because the new request was not smaller. */
  case NotSmaller

  /** The error came from the call again, so the step ended with it, with no third call. */
  case RefusedAgain

  /** The step could not make a new request, for example because the update of the derived data failed. The step ended
    * with the error of the new request.
    */
  case NoRequest

  /** What the step did, in words. */
  def words: String =
    this match
      case CalledAgain  => "The step sent a smaller request."
      case NotSmaller   => "The request did not get smaller, so the step ended with the error."
      case RefusedAgain => "The smaller request got this error too, so the step ended with it."
      case NoRequest    => "The step could not make a new request, so it ended with the error of that request."

/** The sign of native reasoning in a reply (docs/code-harness/PROVIDERS.md, 15.2). */
enum ReasoningSign derives Schema, CanEqual:

  /** The usage of the reply has `count` reasoning tokens, more than 0. */
  case Tokens(count: Long)

  /** An output of the reply has a reasoning text, and the usage has no reasoning tokens. */
  case Text

  /** The sign in words, for example `a reply had 335 reasoning tokens`. */
  def words: String =
    this match
      case Tokens(1)     => "a reply had 1 reasoning token"
      case Tokens(count) => s"a reply had ${grouped(count)} reasoning tokens"
      case Text          => "a reply had a reasoning text"

/** A reply of the model `provider/model` that proved native reasoning (docs/code-harness/PROVIDERS.md, 15.2): the sign,
  * the provider file as a person types its path, and `wrote`. `wrote` is true when the client wrote
  * `"nativeReasoning": true` in the file, and false when the file says `false`.
  */
final case class ReasoningProof(provider: String, model: String, sign: ReasoningSign, file: String, wrote: Boolean)
    derives Schema, CanEqual:

  def fullName: String = s"$provider/$model"

  /** The line of the screen (PROVIDERS.md, 15.2): what the client wrote, or the line of the file to correct. */
  def words: String =
    if wrote then s"""$fullName reasons on its own: ${sign.words}. The client wrote "nativeReasoning": true in $file."""
    else
      s"""$fullName reasons on its own: ${sign.words}, but $file says "nativeReasoning": false. Correct that line if """ +
        "the model reasons on its own."

/** A labeled part of a recorded field (docs/code-harness/PROMPT_PARTS.md, 4.3): the characters from `start` up to `end`
  * of the text of the field, and its labels, from the outermost one to the innermost one. It is a span of the `Doc` of
  * the field (docs/signatures/PROMPT_FORMS.md, 4).
  */
final case class PromptPart(start: Int, end: Int, path: Vector[String]) derives Schema, CanEqual

/** An input field of the policy as a policy call sends it: its name, its text, and its labeled parts. A field with no
  * labels has no parts.
  */
final case class PromptField(name: String, text: String, parts: Vector[PromptPart]) derives Schema, CanEqual:

  /** The text of each part, with its labels. A part that does not fit in the text, for example in a damaged journal, is
    * left out, so a reader of the journal does not fail.
    */
  def texts: Vector[(Vector[String], String)] =
    parts.filter(p => 0 <= p.start && p.start <= p.end && p.end <= text.length)
      .map(p => p.path -> text.substring(p.start, p.end))

/** A derivation of the journal (CODE_HARNESS_DESIGN.md, 7.2): a fold that makes derived data, with a store of its own.
  * The memory tree is the first one.
  */
enum DerivationName derives Schema, CanEqual:

  /** The built lines of the memory tree (7.1). */
  case Memory

  /** The summaries of the prefix summary (CODE_HARNESS_CONTEXT.md, 8.4, step 3). A builder makes them, and no
    * `DerivedRead` names them.
    */
  case Summary

/** One line of the journal: an entry with its `seq` and its meta (4.1). */
final case class Logged(seq: Long, meta: Meta, entry: Entry) derives Schema, CanEqual

/** The operations that change nothing outside the session (4.1). Each other operation flushes, so a new one is safe. */
val readOnlyOps: Set[String] = Set(
  "read",
  "fileSize",
  "readLines",
  "grep",
  "execOutput",
  "keys",
  "load",
  "sessions",
  "jobOutput",
  "waitJob",
  "now",
  "zoom",
  "search",
  "manual",
  "observe",
  "llmQuery",
  "llmQueryBatched",
  "llmQueryImages"
)

/** True for an entry that reaches the disk before `commit` returns (4.1): an `Input`, because a sender has an answer,
  * an `Activated`, because a parent has a child, an `EffectStarted` of an operation that is not read-only, a
  * `Releasing`, because the plan must survive a crash in it, and a `Released`, because its step changed the scope
  * (8.7).
  */
def needsFlush(entry: Entry): Boolean =
  entry match
    case Entry.EffectStarted(_, op, _)                   => !readOnlyOps(op)
    case Entry.Input(_, _, _, _) | Entry.Activated(_, _) => true
    case Entry.Releasing(_) | Entry.Released(_)          => true
    case _                                               => false
