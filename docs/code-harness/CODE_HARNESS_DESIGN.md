# Code harness: the design

Status: design, 2026-11-01. This document is the current design of the dspy4s harness. It takes the place of section 4
of [CODE_HARNESS.md](CODE_HARNESS.md), which keeps the analysis and the history. Nothing here exists in the code of
dspy4s yet. The sketches of the kernel and of the guest API compile and ran in checks (section 12). Section 14 lists
the choices that are new in this document. [CODE_HARNESS_ATLAS.html](CODE_HARNESS_ATLAS.html) has six diagrams of this
design, and [CODE_HARNESS_EVENTS.html](CODE_HARNESS_EVENTS.html) has its events, their catalog and their sequences.
Open them in a browser. [CODE_HARNESS_BLUEPRINT.html](CODE_HARNESS_BLUEPRINT.html) shows the plan of section 15 as a
graph, with the state of each node and the work that can run at the same time. `scripts/blueprint/blueprint.py` makes
it from [blueprint.toml](blueprint.toml) and the build results.

## Summary

The harness is a coding agent that acts only by writing Scala. A session is one journal, and four pure functions
decide everything about it. Small interpreters do the effects. The compiler, the handlers and an OS sandbox limit the
authority of a session. Each LM call is a `Predict` leaf, so the dspy4s optimizers can tune the full harness.

The controller, a work session, a child and an optimizer rollout are the same thing: a session with a different
configuration. So the design has one kernel.

## 1. The seven ideas

| # | Idea | Why |
|---|---|---|
| 1 | **Code is the only action.** The model writes Scala against a typed API, and the source of that API is its reference. | One cell can do the work of many tool calls. Its values stay in the REPL, outside the LM context. |
| 2 | **A session is one journal.** Only committed state is observable. | A live session, a reopened session and a test have one model. |
| 3 | **The kernel is pure.** `evolve`, `next`, `decide` and `repair` hold all the decisions, and threads only interpret them. | The laws can run with no thread, no model and no REPL. |
| 4 | **Authority has three levels.** A mode for the compiler, a guard for each call, and a sandbox for each process. | Each level stops what the level above it cannot see. |
| 5 | **The context is a projection.** A strategy changes only what the model sees, and the journal keeps all. | Compaction loses nothing, and the model can get each detail back. |
| 6 | **All work is a session.** A session can start other sessions, up to a limit that its capability holds. | Delegation needs no second mechanism. |
| 7 | **Each LM call is a leaf.** The policy, the summaries, the goal check and the reviewer are `Predict` leaves. | The optimizers see the full harness. |

## 2. What each project gives

| Project | What this design takes | What it leaves |
|---|---|---|
| atc | One action language, the API source as the reference, capabilities as `using` parameters, compile errors as observations, safe mode | The lock for the full JVM, compaction that loses detail |
| pi | The session as an append-only list, one file for each session, the context as a pure projection, `store` and `load` kept in the session | JSON tools as the action language |
| `pi-durable` | "Only committed state is observable", an intent and an outcome for each effect, request ids, version checks | Each task as a state machine, a deterministic JavaScript sandbox |
| uniichat | The memory tree, `zoom`, a cheaper model for summaries, the goal check, a report as a message | JSON tools, one chat for all work |
| deepseek-harness | Crash repair by append, the mark for optional entries, a sandbox that fails closed, recorded model streams, tests that kill a process | Agent teams with a task graph, the opt-in REPL that is never durable |
| Codex | Commit on success for the store, soft and hard stops as two commands, world-state diffs, taint, an LLM reviewer, best-of-N, a SQLite view that the session files can rebuild | Four levels of loops, the yield protocol, the message board |
| tacit | Results that show that capability-safe Scala works for agents, a timed-out cell that keeps the earlier state, an early MCP server | A validator as a boundary |
| dspy4s `RLM` | Inputs as REPL values, `llmQuery`, recursion that returns a typed value | The Python interpreter |
| dspy4s | `Predict`, `History`, `Module`, the optimizers | `AgentLoop.run` for this loop (`next` holds the limit) |
| Kyo | The claim token as a fence | `kyo-actor` for the first session host and `kyo-sql-sqlite` for the journal (choice 7), `kyo-mcp` for the MCP server (choice 10), `kyo-flow` for the turn, `kyo-ai` for `Predict`, `kyo-compat` for pluggable programs |

The analysis of each project is in [CODE_HARNESS.md](CODE_HARNESS.md) (sections 2 and 9),
[CODE_HARNESS_LOOPS.md](CODE_HARNESS_LOOPS.md), [CODE_HARNESS_RUNTIME.md](CODE_HARNESS_RUNTIME.md),
[CODE_HARNESS_DURABILITY.md](CODE_HARNESS_DURABILITY.md) and [CODE_HARNESS_KYO.md](CODE_HARNESS_KYO.md).

## 3. The words

These words settle section 4 of [CODE_HARNESS_CONCEPTS.md](CODE_HARNESS_CONCEPTS.md). Each word has one meaning. The
older documents keep their words: [CODE_HARNESS.md](CODE_HARNESS.md) and the Phase 0 report call the protections of
Phase 0 "guards".

| Word | Meaning | Do not use it for |
|---|---|---|
| Session | A durable conversation: an id and a journal | The live objects |
| Activation | The live part of a session in one process: the REPL, the threads, the mailbox | |
| Host | The harness process that runs the REPL and the handlers: host code, as against guest code | A machine, and a network host of the host list |
| Journal | The append-only list of the entries of a session | `History`, the transcript, the trace |
| Writer | The one thread of a session that takes messages from its mailbox and commits to its journal | The worker, which runs the turn |
| Feed | The view of one client: the committed entries of a session, in a bounded queue | The journal |
| Entry | One fact in a journal | An event for clients, which is a published event |
| Input | An `Input` entry: a message that enters a session | The values of a program call, which are its input fields |
| Commit | One atomic write of entries to a journal | A git commit, which is always "git commit" |
| Catalog | The derived list of the sessions, with one row for each session | The journal |
| Derivation | A fold of the journal that makes derived data and can call the model, for example the memory tree (7.2) | `Projection`, the input of one step |
| Builder | The thread of a session that runs its derivations in the background (7.2) | The worker, which runs the turn |
| Build number | The number of one write of a derivation to its store. The numbers only go up (7.2). | The `seq` of a journal entry |
| Tail | The newest turns that ended and that the history shows as their full messages (7.3) | The end of a text or of a file |
| Turn | From `TurnStarted` to `TurnEnded` | One model reply |
| Step | One policy call and what it starts | The result of `AgentLoop` |
| Cell | One unit of code that the REPL runs | |
| Effect | One guest API call | A tool call |
| Job | A command that runs after its cell ends | |
| Policy | The `Predict` leaf that writes the next cell | Guard rules, a sandbox profile |
| Guard | The rules of the `guarded` handler. Each says `Allow`, `Ask` or `Deny` (5.5). | The five protections of Phase 0 |
| Mode | The capabilities of a session, and their views | Code mode, a sandbox mode |
| Scope | The place of the work of a session: a directory, a worktree or a scratch directory | The range of a graph query, which is a `GraphRange` |
| Task | The work that a session gets at its start | A row of a task set, which is a rollout task |
| Goal | A condition that the work must meet | |
| Preamble | The text that a new REPL compiles before its first cell: the types, `submit` and the input fields of a session | A prompt |
| Pending call | A rule in `pending`: a call that waits for the answer of a person (5.5) | A plain question in the text of the model |
| Grant | The answer of a person to a pending call, or a permission in advance: a guard rule and a lifetime | A change of mode |
| Report | The message that a session sends to the session that owns it, after a turn, while it owes one (8.6) | The value of `rlm` |
| Steer | A message that enters between two steps (`Send` in a turn) | |
| Abort | The hard stop of a turn | `Thread.interrupt`, which is the only meaning of "interrupt" |
| Fork | Say which one: a journal fork, a workspace fork or a session fork | |
| Replay | A new run of cells with recorded results | Recovery, which is a fold |

## 4. The kernel

The kernel is pure data and pure functions. It has no thread, no REPL and no LM call. `tmp/design-check/` holds the
code in this section.

### 4.1 The journal

```scala
final case class Logged(seq: Long, meta: Meta, entry: Entry) derives Schema

// The data that the model never sees. `required` tells a reader what to do with an entry that it cannot decode.
final case class Meta(atMillis: Long, source: Source, taint: Taint, required: Boolean) derives Schema

enum Entry derives Schema:
  case Activated(versions: Versions, config: SessionConfig)    // a start, a reopen, or the first entry after a crash
  case Input(request: RequestId, text: String, values: Map[String, Json], from: Source) // a message from `from`
  case TurnStarted
  case StepStarted(step: Int)                                  // the intent of the LM call
  case Acted(reasoning: String, text: String, code: Option[String]) // the LM outcome, and the intent of the cell
  case EffectStarted(id: EffectId, op: String, args: Json)     // the intent of a guest API call
  case EffectDone(id: EffectId, result: EffectResult)          // the outcome of the guest API call
  case Observed(output: String, outcome: CellOutcome, writes: Map[String, Json]) // the outcome of the cell
  case StopRequested(reason: String)
  case JobsStopRequested(which: JobSelector, reason: String)   // a stop of jobs, apart from the turn (10.3)
  case Granted(request: RequestId, rule: GuardRule, lifetime: GrantLifetime) // a person widened the guard (5.5)
  case ScopeRecorded(head: String, clean: Boolean)             // the git head of the scope, at the end of each turn
  case TurnEnded(outcome: TurnOutcome)
  case Ended(outcome: SessionOutcome, reason: String)
  case ModelChanged(model: ModelChoice)                        // a person changed the model (CLI_SCREEN.md, 14)
  case StrategyChanged(strategy: StrategyName)                 // a person changed the context strategy (CONTEXT, 8.1)
  case JobEnded(job: EffectId, end: JobEnd)                    // the end of a job, from its host (10.3)
  case Unparsed(error: String, start: String)                  // a reply that did not parse: the LM outcome (9)
  case Overflowed(facts: OverflowFacts)                        // an overflow error of a policy call (CONTEXT, 8.1)

final case class EffectId(cell: Long, n: Int)                  // `cell` is the `seq` of the `Acted` entry

enum EffectResult derives Schema:
  case Value(value: Json, rendered: String)                    // the value for a replay, and the text for a reader
  case Error(message: String)
  case NeedsApproval(rule: GuardRule)                          // a pending call (5.5)
  case Unknown                                                 // a stop or a crash cut the call

enum TurnOutcome derives Schema:
  case Replied(text: String)
  case Submitted(value: Json)
  case Exhausted, Aborted, Crashed
  case Failed(error: String)
```

The entries of one turn form a small language. `Input`, `StopRequested`, `JobsStopRequested`, `JobEnded`, `Granted`,
`ScopeRecorded`, `ModelChanged` and `StrategyChanged` can occur at any place:

```text
Turn  ::= TurnStarted Step* TurnEnded
Step  ::= StepStarted [ Acted [ Cell ] | Unparsed ]
Cell  ::= ( EffectStarted | EffectDone )* Observed
```

Five rules about the journal:

- **The commit.** `commit` returns after the write reaches the backend, so an intent is in the journal before its
  effect starts. A stream delta to a client is not state: a client can show it, and a crash can lose it.
- **One journal.** One commit writes to one journal. A commit across sessions needs all sessions in one database.
  Without it, each backend of `Journal` stays possible: a file on a local disk, a Pekko journal or a server database.
  Section 8.6 says how a message goes from one journal to another.
- **The flush.** A normal commit survives a crash of the process, and a power loss can remove it. A commit with an
  entry that `needsFlush` also reaches the disk before `commit` returns. A flush covers all earlier commits, so after
  a power loss the journal is a prefix. A read that a power loss removes does no harm, because nothing outside
  changed.
- **Unknown entries.** A reader that cannot decode an entry stops a rebuild if `required` is true, and it skips the
  entry if `required` is false.
- **The values.** A value in an entry is `Json`, which has only the six JSON cases. `Data` gives each value its form
  (5.1), and `parse(print(j)) == j` for that form. So a state from the journal equals the live state. The JSON codec
  of `DynamicValue` does not have this law (12).

| Effect | Intent | Outcome |
|---|---|---|
| The LM call of the policy | `StepStarted` | `Acted`, or `Unparsed` for a reply that does not parse (9) |
| A cell | `Acted` with code | `Observed` |
| A guest API call, with `llmQuery` and `rlm(...)` | `EffectStarted` | `EffectDone` |

```scala
// The operations that change nothing outside the session. Each other operation flushes, so a new one is safe.
val readOnlyOps = Set("read", "keys", "load", "sessions", "jobOutput", "waitJob", "now", "zoom", "observe", "llmQuery",
  "llmQueryBatched")

def needsFlush(entry: Entry): Boolean = entry match
  case Entry.EffectStarted(_, op, _)             => !readOnlyOps(op)
  case Entry.Input(_, _, _, _) | Entry.Activated(_, _) => true // a sender has an answer, or a parent has a child
  case _                                         => false
```

### 4.2 The state is a fold

The state is a product of the data that each life has and a sum of the lives. Each case holds only the data that has a
meaning in it, so a state that no journal makes has no value. SESSION_STATE.md gives the design and its laws.

```scala
final case class SessionData(config: SessionConfig, nextSeq: Long, waiting: Int, store: Map[String, Json], ...)
final case class LiveParts(grants: Set[ActiveGrant], pending: Set[GuardRule], loop: Option[GoalLoop])

enum Phase:
  case BeforeStep(step: Int)
  case InPolicy(step: Int)
  case InCell(step: Int, cell: Long, code: String, open: Map[EffectId, OpenCall], lastCall: Int)
  case Answered(text: String)
  case Finished(value: Json)

enum Life:
  case Closed                                                       // no live parts
  case Idle(live: LiveParts)
  case Releasing(live: LiveParts)                                   // no turn
  case InTurn[+P <: Phase](live: LiveParts, phase: P, stopping: Boolean)

final case class At[+L <: Life](common: SessionData, life: L)            // the old flat fields are methods of `At`
type SessionState = At[Life]

def evolve(s: SessionState, logged: Logged): Either[EntryRefused, SessionState]   // pure
def state(journal: Vector[Logged]): Either[EntryRefused, SessionState]
```

`evolve` is the only place where state changes. It sends each entry to its transition in `Moves`, and it refuses an
entry that no transition makes. `state(journal)` folds the journal from `SessionState.initial` in `Either`, so a fold of
a prefix continues to the same state: the journal is a free monoid, and the fold is a homomorphism from it to the
functions on the state. `state` is a function and not a method of `SessionState`, because the type `SessionState` comes
before `evolve`, and `evolve` comes before the fold. A reader that only shows the state uses `foldedPrefix`, the state
after the longest prefix that folds.

Each other view of a journal is also a fold, for example the note of lost names (6), the ledger, the usage totals and
the deterministic part of a `SessionCard`. Folds compose, so several views need one pass:

```scala
final case class Fold[-E, S, +A](initial: S, step: (S, E) => S, done: S => A):
  def apply(entries: Iterable[E]): A = done(entries.foldLeft(initial)(step))
  def map[B](f: A => B): Fold[E, S, B] = Fold(initial, step, s => f(done(s)))
  def zip[F <: E, T, B](that: Fold[F, T, B]): Fold[F, (S, T), (A, B)] =
    Fold(
      (initial, that.initial),
      { case ((s, t), e) => (step(s, e), that.step(t, e)) },
      { case (s, t) => (done(s), that.done(t)) }
    )
```

### 4.3 The next piece of work is an unfold

`next` reads the state and says what comes next. So a session is an unfold of work and a fold of results.

```scala
enum Next:
  case Wait                                    // no open turn, or an effect is in progress
  case CallPolicy(turn: Running[Phase.BeforeStep], mustAnswer: Boolean)
  case RunCell(turn: Running[Phase.InCell])
  case End(turn: TurnAt[Phase], outcome: TurnOutcome)
  case CheckGoal(idle: At[Life.Idle], goal: String, blocker: String)

def next(s: SessionState): Next
```

Each case holds the typed state that its work needs, so the worker makes its moves with the transitions. `Running` is a
turn with no stop request, so a turn that stops gives no intent. With a stop, `next` gives `End(Aborted)`. A step below
the limit gives `CallPolicy`, the limit of a chat turn gives a last `CallPolicy` that must answer, and a later step or a
cell at the limit gives `End(Exhausted)`. A cell gives `RunCell`, an answer `End(Replied)`, and a value of `submit`
`End(Submitted)`.
A reply that does not parse (`Unparsed`) goes to the next step, so it counts toward the limit. At the last
step, the step after which `next` gives no `CallPolicy` (`Moves.lastStep`), the worker ends the turn `Failed` in
its place (9).

```mermaid
stateDiagram-v2
  [*] --> NoTurn
  NoTurn --> BeforeStep: TurnStarted
  BeforeStep --> InPolicy: StepStarted
  InPolicy --> InCell: Acted with code
  InPolicy --> Answered: Acted with no code
  InPolicy --> BeforeStep: Unparsed
  InCell --> BeforeStep: Observed
  InCell --> Finished: Observed with submit
  Answered --> NoTurn: TurnEnded(Replied)
  Finished --> NoTurn: TurnEnded(Submitted)
  BeforeStep --> NoTurn: TurnEnded(Exhausted)
```

A stop can end a turn from each of these states. The two stop rules are one rule in `next`:

| Event | Chat turn | Program call |
|---|---|---|
| A cell calls `submit(...)` | `Submitted` | The value is the output. |
| A reply with no cell | `Replied`, and the text is the answer | `Replied`, and the `finisher` leaf makes the output |
| The step limit | One more policy call with a note to answer. The harness runs no cell from it. | `Exhausted`, and the `finisher` leaf makes the output |

### 4.4 The repair

```scala
// From a cell: an EffectDone(Unknown) for each open call, in the order of the ids, and Observed(Failed). Then TurnEnded.
def closeTurn(t: TurnAt[Phase], outcome: TurnOutcome): Vector[Move[Life]]   // in Moves

def repair(s: SessionState): Vector[Move[Life]] = s.asTurn.fold(Vector.empty)(Moves.closeTurn(_, TurnOutcome.Crashed))
```

A stop and a crash close a turn with the same entries. The old entries never change. Nothing runs an effect with an
unknown outcome again automatically.

### 4.5 The guard

`decide` says which entries a command can commit. It keeps each journal inside the language of 4.1: the entries of
each command must fold from the state, and else the command gets `EntryRefused`.

```scala
enum Command:
  case Activate(versions: Versions, config: SessionConfig)
  case Send(request: RequestId, text: String, values: Map[String, Json])
  case Commit(moves: Vector[Move[Life]])                // moves of the transitions of `Moves`
  case Abort(reason: String)
  case StopJobs(which: JobSelector, reason: String)
  case Grant(request: RequestId, rule: GuardRule, lifetime: GrantLifetime)
  case Close(outcome: SessionOutcome, reason: String)
  case ChangeModel(model: ModelChoice)
  case RecordJobEnd(job: EffectId, end: JobEnd)

def decide(command: Command, s: SessionState, sender: Source): Either[Rejection, Vector[Entry]]
def react(s: SessionState): Vector[Move[Life]]   // the end of a loop at its limit, then the start of a turn
```

| Command | What it commits |
|---|---|
| `Activate` | `repair(s)`, then `Activated`. |
| `Send` with a known request id | Nothing |
| `Send` to a session that has ended | Nothing. The command gets the rejection `SessionClosed`. |
| `Send` with no open turn | `Input` |
| `Send` in a turn | `Input`. The projection shows it at the next `StepStarted`. |
| `Commit` | The entries of the moves, if each one is valid at its place now (the rules below). |
| `Abort` in a turn | `StopRequested`, which also clears the inputs that wait. It changes no job. |
| `StopJobs` | `JobsStopRequested`. It needs no open turn, and it changes no turn. |
| `Grant` with a known request id | Nothing |
| `Grant` to a session that has ended | Nothing. The command gets the rejection `SessionClosed`. |
| `Grant` that answers a pending call | `Granted` and an `Input` from the harness. |
| `Grant` with no pending call | `Granted` |
| `Close` | `Ended`, only with no open turn |
| `ChangeModel` | `ModelChanged`, also in a turn. With the model of the session, nothing. A session that has ended gives the rejection `SessionClosed`. The fold puts the model in the configuration, so the next call to the policy and a reopen use it (CLI_SCREEN.md, 14.4). |
| `ChangeStrategy` | `StrategyChanged`, also in a turn. With the strategy of the session, nothing. A session that has ended gives the rejection `SessionClosed`. The fold puts the strategy in the configuration and in the base of the overrides, so the next call to the policy and a reopen use it (CODE_HARNESS_CONTEXT.md, 8.1, rule 9). |
| `RecordJobEnd` | `JobEnded`, also with no open turn and in a release (10.3). For a job with an end, or a job that the session does not have, nothing. A session that has ended gives the rejection `SessionClosed`. |

After the entries of each command, `decide` adds the moves of `react`: the state alone asks for them. With no open
turn, a message that waits and that the limit of the unattended turns does not hold starts a turn (8.7). So `Activate`,
`Send`, `Grant`, `StartLoop`, a goal check and the `TurnEnded` of a `Commit` start a turn when a message waits for it,
and no command adds `TurnStarted` by itself.

The rules for `Commit`:

- A writer makes its moves with the public transitions of `Moves`. A `Commit` gives only the entries of the work of a
  turn and of a release, and `ScopeRecorded`. `ModelChanged`, `StrategyChanged` and `JobEnded`, for example, come only
  from `ChangeModel`, `ChangeStrategy` and `RecordJobEnd`.
- A move was legal at the state that its writer read. The journal checks each entry again at its state now, because a
  message or a stop can come after the read.
- After `StopRequested`, only outcomes can commit: `EffectDone`, `Observed` and `TurnEnded`.
- The kernel gives each call its id: the cell, and the next `n` of the cell. So a late message from an old cell cannot
  enter a later cell.
- A late `EffectDone` of a closed effect adds nothing, because an interrupt does not wait for a commit in progress.

Two questions have one answer here. An input that no step saw gets a turn, also after a crash. An input from before a
stop starts no turn, and the next turn shows it.

### 4.6 The worker

The worker interprets `next`. It holds no decision and no state of its own:

```scala
trait TurnEffects:
  def callPolicy(state: SessionState, mustAnswer: Boolean): Either[String, PolicyReply]
  def runCell(cell: Long, code: String): CellResult

trait Journal:
  def state: SessionState
  def run(command: Command, sender: Source): Either[Rejection, SessionState]
  final def commit(moves: Move[Life]*): Either[Rejection, SessionState] = run(Command.Commit(moves.toVector), Source.Harness)

@tailrec def drive(journal: Journal, effects: TurnEffects): SessionState =
  val state = journal.state
  next(state) match
    case Next.Wait => state
    case Next.CallPolicy(turn, mustAnswer) =>
      val started = turn.startStep
      journal.commit(started).foreach { _ =>
        effects.callPolicy(mustAnswer) match
          case Right(reply) => Running.of(started.after).foreach(r => journal.commit(r.act(reply.reasoning, reply.text, reply.code)))
          case Left(error)  => journal.commit(started.after.endTurn(TurnOutcome.Failed(error)))
      }
      drive(journal, effects)
    case Next.RunCell(turn) =>
      val result = effects.runCell(turn.cell, turn.code)
      journal.state.asCell.foreach(cell => journal.commit(cell.finishCell(result.output, result.outcome, result.writes)*))
      drive(journal, effects)
    case Next.End(turn, outcome) =>
      journal.commit(Moves.closeTurn(turn, outcome)*)
      drive(journal, effects)
```

A test gives `TurnEffects` as a script. The harness gives a `Predict` leaf and a REPL. A journal can be a value in
memory or a writer with SQLite behind it, and `drive` stays the same.

An example journal: a user asks a question, the model runs one cell with one guest API call, and then it answers.

```text
Activated  Input  TurnStarted
  StepStarted(0)  Acted(code)  EffectStarted  EffectDone  Observed
  StepStarted(1)  Acted(no code)
TurnEnded(Replied)  ScopeRecorded
```

The same journal, with a stop during the guest API call:

```text
Activated  Input  TurnStarted
  StepStarted(0)  Acted(code)  EffectStarted  StopRequested  EffectDone(Unknown)  Observed(Failed)
TurnEnded(Aborted)
```

### 4.7 The laws of the kernel

| Law | Statement |
|---|---|
| Fold | `SessionState` is the fold of the journal. |
| Homomorphism | `state(a ++ b)` is the fold of `b` from `state(a)`. |
| Language | Each journal is a word of the language of 4.1. `state(j)` is a `Right` exactly when each entry of `j` is legal at its place by the table of the transitions (SESSION_STATE.md, S1). |
| Sound writers | Each move that a writer makes folds from its state to the state of the move (SESSION_STATE.md, S3). |
| Reactions | After each `decide`, and after `react` itself, `react` gives nothing (SESSION_STATE.md, S4). |
| Commit | A reader sees an entry only after its commit. |
| Flush | After a power loss, the journal is a prefix that ends at the last flush. Each effect that changed the world has its intent in it, and so does each `Input` for which a sender got an answer. |
| Effect | An intent commits before its effect, and the outcome commits after the effect. Each intent has exactly one outcome after a repair. |
| Stop | After `StopRequested`, `next` starts no new work, and `decide` accepts no new intent. An intent needs a `Running` turn, and a turn that stops gives none (SESSION_STATE.md, S5). |
| One journal | One commit writes to one journal. |
| Input | Two `Send` commands with one request id give one `Input`. |
| Report | After the report pass of 8.6, each `TurnEnded` or `Ended` that needs a report has exactly one `Input` in the journal of an open owner. |
| Rest | With no open turn, no input waits, apart from a message that the limit of the unattended turns holds (8.7, 8.5). |
| Grant | A `Once` grant covers one call. A `Turn` grant ends at the next `TurnEnded`. A `Session` grant stays after its turn, and an `Activated` ends it and keeps the other grants. No grant stays after `Ended`, and a journal fork starts with no grants. A repeat of a `Grant` commits nothing. |
| Pending call | A pending call has no active grant that covers it. `TurnStarted` and `Ended` empty `pending`, and a journal fork starts with no pending calls. A session with no person never gets a pending call. |
| Guard | `verdict` is a homomorphism from `Guard` to `Verdict`. A grant changes only `Ask`, and more grants never make a result stronger. |
| Job | An `Abort` changes no job. A stop covers only the jobs with an intent before it. After `Abort` and then `StopJobs(OfLastTurn)`, no job of that turn starts or runs. `Ended` stops all jobs, and a journal fork starts with no jobs. A job has at most one `JobEnded`, after its `spawn`. A `JobEnded` changes only the end of its job, and a later stop mark keeps that end. |
| Repair | `repair` closes each open part, and `repair(state after repair)` is empty. After the moves of `closeTurn`, no turn is open (SESSION_STATE.md, S6). |
| Store | The store holds only the writes of cells that completed. |
| Names | The note after a restart lists the names of the cells that completed, and no name of a failed cell. |
| Secret | No known secret value is in a committed entry, and a second mask changes nothing. |
| Submit | A cell that called `submit` ends its turn with the first value, and the host refuses each later call of that cell. |
| Data | `decode(encode(v)) == Right(v)` for each value with a `Data`. An `encode` never throws. |
| Text | `parse(print(encode(v))) == encode(v)`. So a commit changes no value. |
| Form | Only `Data` reads the form of `Data`. The host reads the value of `submit` with `Data[O]`. |
| Shape | A type that a preamble defines from `shape` reads each value of the first type, and it writes the same `Json`. |
| Inputs | `inputs` is the fold of the `values` of the `Input` entries. A repeat adds nothing, a fork keeps them, and the store does not hold them. |
| Loop | Only `StartLoop` from the person and `Begin` with a loop start a loop, and N is 1 or more. While a loop is on, its N is the limit of the unattended turns, and the turns that the session gave count. `Activate` ends a loop with `Restarted`. The end of a loop starts no turn: a message that waits then waits for the person. `StartLoop` starts the turn of a message that it frees. A stop of the person ends a loop with `Stopped`, a stop of the harness keeps it, and no loop stays after `Ended`. A journal fork starts with no loop. |
| Goal check | `next` gives `CheckGoal` only with a loop, a goal, no open turn, no pending call and no turn that can start, and once after each `TurnEnded`. A check with "not met" gives one goal message, which starts a turn, or one end. A check after the end of its loop commits nothing. |
| Blocked | The count of the blocker is the number of checks in a row with a blocker, from the first new one. At 3 the loop ends with `Blocked`. |
| Loop report | While a loop is on, a `TurnEnded` gives no report, and each `GoalLoopEnded` of a session with an owner session gives exactly one. |
| Pool | A loop that a session gives has at most the turns that its own loop has left. `loopChildren` gives each session that got turns from the current loop. |
| Log | No part of the harness changes or removes an entry. |

## 5. Authority

### 5.1 The guest API

The guest API is one trait for each effect. The bare type is the read-only view, and `T^` is the full view. Each
definition that a cell can use has `@assumeSafe`, because safe mode rejects the other definitions.

```scala
@assumeSafe trait Cap extends caps.Stateful, caps.ExclusiveCapability

@assumeSafe trait Files extends Cap:
  def read(path: String): String
  update def write(path: String, content: String): Unit

@assumeSafe trait Shell extends caps.ExclusiveCapability:
  def exec(command: String)(using Files^): String
  def spawn(command: String, report: Boolean = false)(using Files^): JobId
  def jobOutput(job: JobId): String
  def waitJob(job: JobId, maxSeconds: Int): JobStatus
  def stopJob(job: JobId): Unit

@assumeSafe trait Store extends Cap:
  def keys: Vector[String]
  def load[A: Data](key: String): Option[A]
  update def store[A: Data](key: String, value: A): Unit

@assumeSafe trait Sessions extends Cap:
  def list(): Vector[String]
  update def tell(session: String, message: String): Unit

@assumeSafe trait Children extends Cap:
  update def rlm[A: Data](task: String, inputs: Map[String, String]): A
  update def rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])]): Vector[Either[String, A]]

@assumeSafe object api:
  def println(value: Any): Unit = scala.Console.println(value)
  def read(path: String)(using f: Files): String = f.read(path)
  def write(path: String, content: String)(using f: Files^): Unit = f.write(path, content)
  def exec(command: String)(using s: Shell^, f: Files^): String = s.exec(command)
  def load[A: Data](key: String)(using s: Store): Option[A] = s.load[A](key)
  def store[A: Data](key: String, value: A)(using s: Store^): Unit = s.store(key, value)
  def now()(using t: Turn): Long                               // milliseconds since the epoch
  def input[A: Data](name: String)(using t: Turn): A           // the value of an input field of this session
  // and the other functions
```

`now()` and `input` take the given `Turn`, which the preamble of each mode binds. `Turn` is not a capability, so each
mode has it, and a cell cannot make one. The host gives the clock through it as a recorded guest API call, and the
input values from `SessionState.inputs`.

The sketch shows the shape. The full API also has `edit`, `httpGet`, `llmQuery`, `llmQueryBatched`, `rlm`, `start`,
`observe` and `zoom`. `submit` comes from the preamble of the session. This section gives no signature for `edit` and
`httpGet`, so the code of `harness-guest` proposes `edit(path, oldText, newText)` on `Files^` and a `Network` trait
with `get(url)` behind `httpGet`, for the review. `Sessions` has the signatures of 8.2. The source text of these traits, with a
notation header, is the API reference in the prompt. A search function and the reference on demand can come later, for
a large API.

The rules of the API reference:

- The reference holds only the parts of that text that compile in the mode of the session. A trait whose capability
  the mode does not give goes, an `update def` needs `C^`, and a function of `api` needs each capability of its
  `using` clauses. A part that goes takes its doc comment with it. `ApiReference` of `harness-repl` reads the source
  text and the table that also makes the givens of the REPL, so the reference and the compiler agree. The harness and
  the MCP server give this reference.
- The session types `SessionRef`, `Scope` and `StrategyName` are `@assumeSafe`, so a cell can make them, for example
  for `start`. Their `Schema` comes from a file with no capture checking, because the derivation of a `Schema` with
  capture checking exceeds the recursion limit of the compiler.
- The file of the session types belongs to `Sessions`. Only the calls of `Sessions` take or give these types, so the
  file stays only in a mode that gives the bare `Sessions` or `Sessions^`. In a mode with no `Sessions`, the
  reference has no word of the session API, also in a comment or a type. A comment outside the `Sessions` trait and
  the file of the session types names no call of `Sessions`.
- The source text holds no `given` that a cell cannot use. Safe code cannot name a `Schema`, so the `Schema` givens of
  the session types are in `SessionSchemas`, outside the text of the reference. The kernel imports them. The reference
  of the full mode is the whole source text, so the filter cannot remove a given, and the source text keeps none.
- The live sessions of 2026-11-10 gave these rules. The reference was the whole text, and a model in a work session
  told the person that it could use the network, other sessions and `rlm`. A cell that called them did not compile.
  In a live session of 2026-11-10, the work mode had no `Sessions`, and the model still named `tell`, `observe`,
  `zoom` and `Sessions.start`, from the comments of the session types.

**`Data` is the type of a value that a later cell, another session or the host reads back with a type.** Text has no
`Data`: `println`, the printed result of a cell, `write`, `exec` and `tell` take text. Safe code cannot name the
`Schema` of zio-blocks: `store("k", 1)` with `A: Schema` gives "Cannot refer to value int in object Schema from safe
code". A `Schema.derived` inside an inline of the guest API also fails: in a capture-checked cell, the macro crashes
the compiler with `RecursionOverflow`. So the guest API owns a small type class, which derives from `Mirror`:

```scala
@assumeSafe trait Data[A]:
  def encode(value: A): Json
  def decode(value: Json, path: String): Either[DataError, A]
  def shape: DataShape                             // what a value looks like, for the preamble of a new REPL

enum DataShape:                                    // a record and a union are lazy, because a type can hold itself
  case Plain(name: String)
  case Applied(name: String, args: Vector[DataShape])
  case Record(name: String, fields: () => Vector[(String, DataShape)])
  case Union(name: String, cases: () => Vector[(String, DataShape)])

@assumeSafe trait DataAuto:
  inline given auto[A](using m: Mirror.Of[A]): Data[A] = Data.derived[A]

@assumeSafe object Data extends DataAuto:
  given Data[Int] = ...                            // and the other numbers, String, Char, Boolean, Unit, Instant, Duration
  given [A: Data]: Data[Vector[A]] = ...           // and List, Seq, IndexedSeq, Set
  given [K: Data, V: Data]: Data[Map[K, V]] = ...
  given [H: Data, T <: Tuple: Data]: Data[H *: T] = ...
  given [A: Data]: Data[Option[A]] = ...           // and Some, None, Either, Left, Right
  inline def derived[A](using m: Mirror.Of[A]): Data[A] = // from the names and the elements of `m`
```

A case class or an enum needs no other code. A cell can write `case class Point(x: Int, y: String)`, and then
`store("p", Point(1, "a"))`. A recursive type, for example `case class Dir(name: String, kids: Vector[Dir])`, and two
types that hold each other need no other code either, because `derived` takes the `Data` of each field as a by-name
given. The sketch of section 12 needed one more line for them, `given Data[Dir] = Data.derived`, and the line still
works.

| Value | Its `Json` form |
|---|---|
| A number | A number. NaN, the infinities and -0.0 are strings. A `BigInt` or a `BigDecimal` with more than 34 digits is a string, because the reader rounds to 34 digits. |
| `Char`, `Instant`, `Duration` | A string |
| `Vector`, `List`, `Seq`, `IndexedSeq`, `Set`, a tuple | An array |
| A case class | An object with one field for each parameter |
| An enum, a sealed trait, `Option`, `Either` | An object with one field, the name of the case: `{"Failed":{"reason":"x"}}` |
| `Map[String, V]` | An object |
| Another `Map` | An array of pairs |

The rules of `Data`:

- A capability, a function, `Any`, a plain class, an `Array`, an `Iterator`, a `LazyList` and a mutable collection
  have no `Data`. The compile error names the type and says what can leave a cell. A `var` in a case class does not
  pass the capture checker, so a value has no cycle.
- `load` gives `None` for a key with no value. A value that does not fit the type throws a `DataError` with its path,
  and the cell fails: `at a.y: expected a field of P, found {x}`. `load` ignores an extra field.
- The journal holds no type. `load` reads a value with the type of the cell that calls it, so a later cell can define
  the type again.
- A cell can also write `derives Data`, but the reference does not show it. The capture checker rejects `derives Data`
  in a cell that also has a `def` or a lambda with a capability. The second try of section 6 covers this case.

**Where a typed value crosses.** Both ends use `Data`:

| Place | From and to | The reader |
|---|---|---|
| `store`, `load` | A cell to a later cell | `Data` in the later cell |
| `submit` in a program call | A cell to the host | `Data[O]` in the host |
| `submit` in a child | A child to its parent | `Data[A]` in the parent |
| The input fields of a program call | The host to a cell | `Data` in the cell, through `input` |
| The `inputs` of `rlm` | A parent to a child | `input[String]` in the child |

**Only `Data` reads the form of `Data`.** `Data` and `Schema` write different JSON, and each fails on the text of the
other:

| Value | `Data` writes | `Schema` writes |
|---|---|---|
| `Some("n")` | `{"Some":"n"}` | `"n"` |
| `None` | `{"None":{}}` | No field |
| An enum case with no fields | `{"Fix":{}}` | `"Fix"` |
| `Map(1 -> "a")` | `[[1,"a"]]` | `{"1":"a"}` |
| `Right(1)` | `{"Right":1}` | `{"Right":{"value":1}}` |
| `NaN` | `"NaN"` | The encode throws |

So `Harness[I: Data, O: Data]` reads the value of `submit` with `Data[O]` (9), and the compiler derives it.
`Schema[O]` stays for the LM side, so the `finisher` leaf gives an `O` as before. This takes the place of the decode
in F3. `Data` is a second codec next to `Schema`, only at the boundary of a cell. A field with a hand-written `Schema`
needs a hand-written `Data`, and the compile error names the type.

**The preamble.** A new REPL compiles a text before its first cell. The harness writes this text from `shape`, because
the REPL of a child has none of the types of its parent:

```scala
// the cell of the parent
case class Point(x: Int, note: Option[String])
val p = rlm[Point]("find the point", Map("doc" -> text))

// the preamble of the child: the types, a companion with one given for each type, and an object with `submit` and
// one `val` for each input
case class Point(x: Int, note: Option[String])
object Point:
  given _root_.dspy4s.harness.guest.Data[Point] = _root_.dspy4s.harness.guest.Data.derived
object Preamble:
  def submit(x: Int, note: Option[String]): Nothing = ...
  val doc: String = input[String]("doc")
import Preamble.*
```

- The givens are in the companion objects, and `submit` and the vals are in an object, because of a defect of the
  compiler (6): in safe mode, a top-level given of `Data.derived`, or a top-level `def` or `val` whose type has a
  collection or a type of the same chunk, breaks each later Array chain. The full name of `Data` stays right when a
  case of the type has the name `Data`. A val of `Preamble` reads its input when a cell first uses the object.

- `SessionConfig.preamble` holds the text (8.1), and the journal holds no `DataShape`. A new REPL after a crash or a
  reopen compiles the same text. The text holds no value, so it holds no secret.
- A new REPL compiles the givens of its mode before safe mode starts, and then the preamble of the session in safe
  mode. So a cell can use the types, `submit` and the inputs, and it cannot name the host.
- The API reference in the prompt also shows the preamble, so the model sees the types and `submit`.
- A program makes its preamble from `Data[O].shape` and `Data[I].shape` when it is built. A child gets its preamble
  from `Data[A].shape` when `rlm` is called. A session with no output type has `submit(value: String)`.
- A record gives `submit` one parameter for each field (F3). Another type gives `submit(value: T)`.
- The JSON of a value does not hold the name of a type. So the preamble can write `Box[Int]` as a class with an `Int`
  field, and a sealed trait as an enum, with the same form.
- Five things have no preamble: two types with one name and two forms, a sealed trait inside a sealed trait, an input
  with the name of a guest API function, and a type or an input with the name `Preamble`. A program fails at its
  build, and `rlm` fails with a plain error.

**The values of the input fields.** The input fields of a program call and the `inputs` of `rlm` are in the `values`
of the `Input` entry. `SessionState.inputs` is their fold, apart from the store, so a `store` cannot change an input.
`input[A](name)` reads this fold. It needs no capability, because it reads only what the session got. It is not an
effect, because the journal already holds the value. The `inputs` of `rlm` stay `Map[String, String]` in the first
version. A typed value in `inputs` can come later by the same route.

**A child that gives no value.** `rlm[A]` gets its value only from `submit`. The `finisher` leaf makes an `O` and not
an `A`, so it cannot help. A child that ends with `Replied` or `Exhausted` makes the call fail, and the error holds
the last text of the child. In `rlmBatched`, a child that fails gives `Left` with its error in its place, and the
other children give `Right` with their values (8.2, 2026-12-08).

**How `submit` ends a cell.** `submit` has the type `Nothing` (F3). It records its value with the host, and then it
throws a `ControlThrowable`. A `catch` of `Exception`, `scala.util.Try` and `finally` do not stop the signal, and safe
mode rejects `NonFatal`. A `catch` of `Throwable` stops it, and the compiler warns. So the rule is in the host:

- A cell that called `submit` ends its turn with the first value, whatever the cell does after the call.
- After `submit`, the host refuses each later guest API call of that cell, and a second `submit`.
- The store writes before `submit` commit, as for a cell that completes.
- The host removes the line of the signal from the output of the cell.
- A cell that ends by `submit` defines no name, because the signal leaves the cell.

**`now()` gives the time.** Safe mode rejects `System.currentTimeMillis` and `System.nanoTime`, and models write them.
`now()` is a guest API call like the others, so `recorded` stores its value. It closes nothing: safe mode allows
`java.time.Instant.now()`, `scala.util.Random` and `Math.random()`, so a cell is not deterministic by its type. Choice
9 leaves this for a later replay.

### 5.2 Modes

A mode is a set of givens that the compiler checks. As a value, a mode is an element of a bounded meet-semilattice: a
product of chains `None < Read < Full`.

```scala
enum Access:
  case None, Read, Full

final case class Mode(files: Access, shell: Access, network: Access, llm: Access, sessions: Access, children: Access, store: Access):
  def <=(that: Mode): Boolean
  def meet(that: Mode): Mode
```

`Access` and `Mode` are in `harness-guest` (10.5). A mode says which capabilities of the guest API a session gets, so
the REPL uses it for the preamble. `SessionConfig` (8.1) holds two modes, so the kernel uses it too.

| Mode | Givens in the preamble |
|---|---|
| Full | `files: Files^`, `shell: Shell^`, `net: Network^`, `llm: Llm^`, `peers: Sessions^`, `children: Children^`, `state: Store^` |
| Local | `files: Files^`, `shell: Shell^`, `llm: Llm^`, `peers: Sessions^`, `children: Children^`, `state: Store^` |
| Read-only | `files: Files`, `llm: Llm^`, `peers: Sessions`, `state: Store^` |
| Controller | `files: Files`, `llm: Llm^`, `peers: Sessions^`, `children: Children^`, `state: Store^` |
| Open, a work session (5.4, choice 23) | `files: Files^`, `shell: Shell^`, `net: Network^`, `llm: Llm^`, `children: Children^`, `state: Store^` |
| A child, a rollout | The givens of its base mode, with the bare `peers: Sessions` and with `children: Children^` |

Each mode has `Store^`, because the store changes only the state of the session. A change of mode needs a new REPL,
because the preamble changes, so it is a new activation.

**The ceiling law.** A `Sessions^` or a `Children^` capability holds a ceiling. The mode of a new session is at most
that ceiling. For a work session, the ceiling is its own mode, so a child never has more authority than its parent.
For the controller, the ceiling comes from the configuration of the user. So the controller can start a session with
`Files^`, but it cannot write a file itself.

**The closed law.** A child and a rollout have the mode `base.meet(Mode.closed)`, where `Mode.closed` is `Mode.full`
with `sessions = Read`. They keep `rlm`, with its depth limit, and the compiler rejects `start` and `tell`. So nothing
that they start can outlive them, and an optimizer run stays inside its own fork.

### 5.3 Handlers

The value behind each given is a handler. Handler transformers form a monoid under composition, for example
`recorded(guarded(Files.overlay(base), guard))`.

| Handler | Purpose |
|---|---|
| `Files.local(root)`, `Files.overlay(base)`, `Files.memory(snapshot)` | Real files, copy on write for one rollout, or files in memory for tests |
| `Shell.sandboxed(root, profile)`, `Shell.denied` | Commands in an OS sandbox, or no commands. If no sandbox works, `exec` fails. |
| `Store.snapshot(state)` | A snapshot for one cell and a write buffer. `CellResult.writes` holds the buffer. |
| `HttpNetwork(net)` | `httpGet` from the harness process, with the network of the session (5.4, choice 23) |
| `recorded(h)` | Commits `EffectStarted` before each call and `EffectDone` after it |
| `replayed(journal)` | Answers each call from a journal |
| `guarded(h, guard)` | Calls `guardCheck` before each call (5.5). A deny rule wins. |
| `reviewed(h, leaf)` | Asks a `Predict` leaf about a call that the rules do not settle. It fails closed. |

Laws:

- `guarded` is a monoid homomorphism: `guarded(allowAll)(h)` behaves as `h`, and `guarded(p)(guarded(q)(h))` behaves
  as `guarded(p and q)(h)`.
- For the calls in a journal, `replayed(journal)` gives the same results as the handler from which `recorded` wrote
  it.

### 5.4 The sandbox

Capture checking stops at the process boundary. A command that a session can start can run code that the session
wrote. So each command runs in an OS sandbox, with a profile from the capabilities at the call. F7 and F8 of
[CODE_HARNESS.md](CODE_HARNESS.md) have the threat model and the backends.

| Capabilities at the `exec` call | Profile of the child process |
|---|---|
| No `Shell` | No child process |
| `Shell^` and `Files^` | Writes only under the scope and a private temporary directory, apart from the control paths. No network. |
| `Shell^`, `Files^` and `Network^` | The same, plus the network through a proxy that applies the host list. With the pattern `*`, each host apart from this computer, with no proxy (choice 23). |
| Each mode | Secrets and classified paths are not readable. Other paths outside the scope are read-only. The control paths in the scope are read-only. |

Law: `profile` is monotone in the mode, and the authority of a child process is at most the authority of the
capabilities at its `exec` call.

The folder of the journals is closed to each profile and to `Files`. So `zoom` and `observe`, through `Sessions`, are
the only ways to read another session.

Seatbelt on macOS and bubblewrap on Linux come first. `kyo-pod` is a possible later backend for rollouts.

**Control paths and git (choice 19, 2026-11-13).** Before this choice, all of `.git` in the scope stayed read-only,
so a session could not commit, make a branch or switch a branch. In the live session 61ee1bb2 (2026-11-12), the model
could not run `git switch master` for the person. The code has this rule since 2026-11-14 (`ControlPath`,
`Profiles.controls`, `Layout.hooksFolder`, and the rules of `Seatbelt` and `Bubblewrap`).

The sandbox protects two things. No code of a session runs outside the sandbox (containment). No command reads a
secret or reaches a host that is not on the list (confidentiality). The sandbox does not protect the honesty of the
history that git shows to the person. A session can write each source file, so a review must compare the work with
a reference that the session cannot write, for example the remote or the pull request.

A control path is a path in the scope that a program outside the sandbox runs as code, or reads as settings that
start a program, with no step of the person first. A control path is read-only in each mode. The control paths are a
class of paths, as the secrets are, so they do not depend on the mode. Thus they compose with each capability:
`canWrite(p)` is true only when the mode lets a child write, `p` is under a writable root, `p` is not hidden, and `p`
is not a control path. Build files and tests are not control paths, because the person runs them with a step, and a
session runs them only in the sandbox.

The control paths are data (`Profiles.controls`, with the files of the tools in `Profiles.ToolFiles`), as the secret
names are, so `Profiles.forMode` names no tool. The layout holds the hooks folder of the configuration. The fixed
list, with each path relative to the top of the scope:

| Control path | The program that runs it |
|---|---|
| `.git/hooks`, and the folder that `core.hooksPath` names when that folder is in the scope | git, for example at a commit of the person |
| `.git/config` and `.git/config.worktree` | git. `core.fsmonitor`, `core.sshCommand`, `core.hooksPath`, `include.path`, a filter driver and an alias can start a program. |
| `.git/commondir` | git. With this file, git reads the configuration and the hooks of another folder. |
| `.git/modules/**/hooks`, `.git/modules/**/config`, `.git/modules/**/config.worktree` and `.git/modules/**/commondir` | git, in each submodule |
| `.git` itself, which is a file at the top of a linked worktree, and `commondir`, `gitdir` and `config.worktree` in each folder of `.git/worktrees` | git. These files tell git where the folder of a repository and its settings are. A rule on `.git` itself stops its removal and its move, and not a write in it. |
| A file or a folder with the name `.git` below the top of the scope | git. A `git status` of the person runs git in each submodule, and a shell prompt runs git in a nested repository. Each such git reads the configuration of that repository. |
| `.vscode/settings.json` and `.vscode/tasks.json` | VS Code. A setting can name a program that an extension starts, and a task can run when the folder opens. |
| `.idea` | IntelliJ. A startup task runs when the project opens, and the next sbt reload uses the launcher of the settings. |
| `.claude/settings.json` and `.claude/settings.local.json` | Claude Code, which runs the hooks of these files |

These files are not control paths, because the person takes a step first: `.vscode/launch.json` (the person starts
it), `.mcp.json` (Claude Code asks first) and `.claude/commands` (text for a model, not code). `refs/replace` is not a
control path either: it changes what git shows, but it runs no code.

- The host reads `core.hooksPath` once for each activation (`Layout.hooksFolder`), with git with no fsmonitor and no
  optional lock, only `PATH`, `HOME` and `LANG`, and a time limit. A relative path is relative to the top of the work
  tree, as git reads it. A change of the setting applies after a reopen. A folder outside the scope needs no entry,
  because it is outside the writable roots. A hooks folder that is the scope itself makes the whole scope read-only,
  which is the safe answer for a rare setting.
- The class applies only in the scope. In the private temporary directory, a command can make and use a repository,
  for example in a test, because no program of the person runs there.
- Each entry has a label for the model, and a note when the model needs more than the path. `Profiles.words` lists
  the labels of the closed entries, and then their notes, so its code names no tool. The note of `.git/config` says
  that git cannot change its configuration. It also says that three commands print an error about `.git/config`: a
  new branch that tracks a remote branch, a rename of a branch and a removal of a branch. The change of the branch
  still happens. The note of a nested `.git` says that `git init`, `git clone` and `git submodule add` fail in the
  scope. On a backend that cannot close a name, the note of `.git` says that all of `.git` stays read-only.
- A probe with Seatbelt on 2026-11-13, with a deny rule on `.git/config` only, gave these results. `git switch foo`,
  when only `origin/foo` exists, switches with the exit code 0. It prints `could not write config file` two times,
  and then a false line that says that the branch tracks `origin/foo`. `git branch -m` renames the branch, but it
  prints a fatal error and exits with 128. `git branch -D` removes the branch, with a warning and the exit code 0.
  `git switch -c`, `git commit` and `git switch main` work with no error.
- The file calls `write` and `edit` use the same `canWrite` as a command. So they refuse the control paths, and they
  can write the other parts of `.git`.
- Seatbelt closes each control path with a deny of writes: a `subpath`, a `literal` for `.git` itself, or for a rule
  on names a `require-all` of a `subpath`, an optional `require-not` of a `subpath`, and a regex of the names. So the
  regex holds no path of the host. A rule on names reads each part of the path, as `ControlPath.covers` does. A probe
  on macOS (2026-11-13) showed that `.git/index` and the refs stay writable, and that a write to `.git/config`, a
  rename onto it, the removal and the move of `.git`, a write to the configuration or the hooks of a submodule, and a
  nested `.git` fail.
- The walk of Linux (`Profiles.forShell`, below) does not enter a `.git` folder or a control path.
- A backend that cannot close a name (`Backend.closesNames` is false) keeps all of `.git` in the scope read-only, so
  its observations stay true. So on bubblewrap a command cannot commit, as before choice 19. bubblewrap closes each
  other control path that exists with a read-only mount. A mount at a path that does not exist makes an empty file in
  the folder of the person. So on Linux, a control path that does not exist yet stays writable. This is a gap of
  Linux, as for a `.env` file that is made after the start of an activation. The profile of such a backend holds only the control paths that exist when the profile is
  made, so it does not claim a rule that the backend cannot apply. The escape probes on Linux (2026-11-14) first
  found that claim: a command could make `.vscode/settings.json`, and the profile said that it could not.
- A command that needs the network, for example `git fetch`, `git pull` or `git push`, fails in a mode with no
  network. This is the expected result of the mode, and git needs no rule for it.
- A commit fails when the settings of the person turn on `commit.gpgsign`, because `~/.gnupg` is a secret path.
- When the scope is a subfolder of a repository, the `.git` of that repository is outside the scope. Then each git
  command that writes fails. The person starts the session at the top of the repository, or uses a `Worktree` scope.

The guarantee has one assumption: the tools of the person run nothing from the scope by themselves. Some tools break
it. Examples are an IDE that reloads the build after a change, a language server that compiles on each change
(Scala macros run inside the compiler), and a watcher such as `sbt ~test` or a dev server with hot reload. In a
folder where a session works, the person turns these off. A `Worktree` scope is the stronger setup: the tools of the
person run in another folder, and the work reaches that folder only through a merge.

**Worktree scopes (choice 19).** A linked worktree keeps its index, its objects and its branch in the repository of
the person, outside the scope. So the narrow rule does not let it commit. Instead, a `Worktree` scope becomes a local
clone: `git clone --shared --single-branch --branch <base>`, and then a new branch. The name `Worktree` stays.

- The `.git` of the clone is in the scope, so the rules above apply with no change, and a session writes only its
  scope.
- The clone reads the objects of the person through `objects/info/alternates`. Those objects are outside the scope,
  so they stay read-only. The clone copies no object and makes no hard link.
- `make` refuses a branch that exists in the repository, as `git worktree add -b` did. It makes the branch in the
  clone and in the repository, at the base. A step that fails after the clone removes the clone.
- After each turn that moved the tip of the branch, the host puts the tip into the repository of the person
  (`Scopes.publish`). This is one compare-and-swap: `git push --force-with-lease=refs/heads/<branch>:<old>` from the
  clone, where `<old>` is the last tip that the host put there. The clone keeps that tip and the branch of the scope
  in its configuration (`dspy4s.published` and `dspy4s.branch`). That configuration is a control path, so a session
  cannot change them. A rebase of the session also works, because the swap needs no fast-forward. A push takes the
  place of the `fetch` and `update-ref` of the first design, because it is one step, and because git refuses to move
  a branch that is checked out in the repository of the person.
- git clears the `-c` values for the receiving side of a push. A probe on 2026-11-14 showed that a plain push runs
  `pre-receive`, `update`, `reference-transaction`, `post-receive` and `post-update` of the repository. So the push
  names its own receive-pack command, `git -c core.hooksPath=/dev/null -c core.fsmonitor=false receive-pack`, and
  runs no hook of the clone (`--no-verify`).
- When git refuses the swap, the branch of the repository stays, and the model gets one message with the reason, the
  branch and the folder of the clone, so it can tell the person. A later refusal gives no other message until a
  publish moves the branch again. So the message cannot start a turn after each turn.
- So the person can run `git log <branch>` and `git merge <branch>` in the main checkout. `Scopes.stateOf` publishes
  first, and then it reads `refs/heads/<branch>` as before.
- The release item `RemoveWorktree` publishes first, and then it removes the folder of the clone. The clone stays when
  a branch or the head of the clone is in no ref of the repository, also with a confirmation, because the removal
  would lose those commits. A failed publish alone does not keep the clone, so a clone whose branch the person merged
  and then removed goes. With no confirmation, a clone with a change also stays, as a linked worktree stayed with
  `git worktree remove`. A linked worktree of a host before choice 19 still goes with `git worktree remove`.
- A new clone does not copy the configuration of the repository, so a smudge filter of that configuration does not
  run. The guard of `LocalHost.make` stays.
- A risk stays: `git gc` in the repository of the person can remove an object that the clone needs. This needs a
  rewrite of the base branch, and the end of the expiry times of git, which are two weeks or more by default.

**The first version (phase 3).** `Profile.forMode(mode, scope, layout, hosts)` gives the profile. Four observations
are its meaning: `canRun`, `canRead(path)`, `canWrite(path)` and `canConnect(host)`. The laws and the escape tests
compare each backend with these observations. Since choice 21 (2026-12-01), a fifth observation, `canUseSocket(path)`,
tells where a child can make and reach a UNIX socket.

- The layout names the private temporary directory, the folder of the journals, the secret paths and the names of the
  secret files. The secret paths are `~/.ssh`, `~/.aws`, `~/.azure`, `~/.gnupg`, `~/.kube`, `~/.docker`, `~/.netrc`,
  `~/.npmrc`, `~/.pypirc`, `~/.git-credentials`, `~/.password-store`, `~/.config/gcloud`, `~/.config/gh`,
  `~/Library/Keychains`, and the credential files of common tools: `~/.config/git/credentials`, `~/.config/op`,
  `~/.codex/auth.json`, `~/.claude/.credentials.json`, `~/.m2/settings.xml`, `~/.gradle/gradle.properties`,
  `~/.sbt/.credentials`, `~/.ivy2/.credentials`, `~/.cargo/credentials`, `~/.cargo/credentials.toml`,
  `~/.local/share/keyrings`, `~/.pgpass`, `~/.vault-token` and `~/.terraform.d/credentials.tfrc.json`. A file or a
  folder with the name `.env` or `.env.*` is secret in each folder. A file call refuses such a name. On macOS a
  command cannot reach it either, and on Linux a command cannot reach such a file that was there at the start of the
  activation (the walk of Linux, below). A proposal: the design names only `~/.ssh`, `~/.aws` and `.env`.
- The host list is a set of patterns: `name`, `name:port` or `name:*`. A name `*.d` matches each subdomain of `d`. A
  pattern with no port allows only the ports 80 and 443. A proposal: the design gives the host list no type. The
  pattern `*` is not for the proxy: it gives the direct network of the Open mode (choice 23, below).
- Seatbelt denies by default, as in Codex. A child can start programs, read files, and look only at the processes of
  its own sandbox. It cannot reach launchd and the other services of the system, so it cannot start a process outside
  the sandbox. `sh`, `git`, `python3` and `java` run with these rules.
- bubblewrap keeps the network closed in each mode, also with `Network^`, because the proxy needs a bridge into the
  network namespace, as in Codex. Less network is less authority, so the law holds. Since choice 23,
  `Backend.givesNetwork` is false for bubblewrap. So the profile of a Linux shell has `Net.Closed`, and the words of
  the task say that a command has no network. Before, the words named the hosts of the list.
- A read-only mount does not stop a connection to a UNIX socket of the host, and a network namespace covers only the
  abstract sockets. Through the D-Bus bus of the user, a command can start a process outside the sandbox, and
  docker.sock gives root. So bubblewrap loads a seccomp filter: `socket` for `AF_UNIX` gets `EPERM`, and so do
  `socketpair` for a datagram pair, `io_uring_setup`, and each call of another ABI. A stream pair from `socketpair`
  stays allowed. The filter exists for aarch64 and x86_64, and on another host bubblewrap does not work. Seatbelt
  denies these connections by default. Since choice 21, Seatbelt allows a UNIX socket only in the temporary folder of
  the session (below).
- The commands of a shell use one profile (`Profiles.forShell`), which the shell makes at its start, with no walk
  before a command. The host makes one shell for each activation. Until 2026-11-12, the shell walked the writable
  roots for secret names before each command, and it read the times of each folder. So each command waited in a large
  scope: the first `exec` waited 34 s in a scope of 1.75 million entries, and 9.7 s in a scope of 300,000 folders, and
  a command waited 30.6 s in a scope of about 202,000 folders. Commit 51a9123a removed that walk. A backend that can
  close a name (`Backend.closesNames`) gets the secret names in its profile (`Profile.hiddenNames`). Seatbelt closes
  each name with one rule on the path, a regex for each folder (`Seatbelt.nameRule`). A probe on macOS showed that the
  rule also stops a read through a symbolic link, a hard link, a move and a new file with a secret name, and that
  `.envrc` and `notes.env.txt` stay open. macOS has no walk. The words of the task tell the model which rule its host
  has.
- **The walk of Linux (2026-11-15).** From 2026-11-12 to 2026-11-15, a command on Linux could read, write, link or
  move a file named `.env` or `.env.*`, against the rule of CODE_HARNESS.md that `.env` is not readable. The person
  chose this rule on 2026-11-15. bubblewrap cannot close a name, so the shell of each activation walks the writable
  roots once, at its start (`Profiles.forShell`, `SecretIndex`). The walk does not enter a folder with the name `.git`,
  `node_modules` or `target` below a writable root (`SecretIndex.Skipped`), a control path or a hidden part, and it
  does not follow a link. bubblewrap covers each file and folder that the walk found: the null device over a file, and
  an empty read-only folder over a folder. The profile keeps the secret names of the walk (`Profile.foundNames`), so
  the words of the task give the rule and its limit. The file calls of a work session use the profile of the shell
  too.
  - The limit: a file with a secret name that is made after the start of an activation stays readable and writable
    to a command until the session opens again. This is true for a file of a command and for a file of the person. A
    file with a secret name in `.git`, `node_modules` or `target` also stays readable to a command.
  - The cost: the activation waits for the walk. One walk of `~/GitHub` on macOS (2026-11-15) listed 61,000 folders in
    4.9 s to 5.4 s, with a warm file cache. With no skip of `node_modules` and `target`, it listed 127,000 folders in
    19.2 s the first time, and in 9.5 s to 10.2 s after that. The walk shows no progress and has no stop.
  - A command cannot move a mount, but it can move a folder above a mount, and the mount goes with the folder. The
    escape probes on Linux showed that the next command then read the file at its new path. So bubblewrap also mounts
    each folder between a writable root and a covered path on itself (`Bubblewrap.flags`). A command cannot move or
    remove such a folder. These mounts come before the mounts of the control paths, so they do not cover a control
    path in such a folder.
  - bwrap cannot mount at a path through a symbolic link, and then each command fails. So bubblewrap covers only a
    real path. For a link with a secret name, the walk also gives the real target, and bubblewrap covers the target. A
    command can remove or change such a link, but it cannot read the target through it.
- The walk of Linux is the only automatic walk. A later full scan must start only on request, show progress and
  accept a stop, and a normal command must not wait for it. Other automatic checks must have a fixed work limit and
  use paths that the harness already has. The harness can suggest a full scan from those paths, but must not start one
  to decide whether to suggest it. There is no client command for an on-demand scan yet.
- Seatbelt escapes a quote, a backslash, a newline and a return in a path, so a file name cannot stop the next
  commands.
- A backend works when `/bin/sh -c true` runs under its own command line. A probe with other arguments can pass in a
  container where each command fails, for example where bwrap can mount `/dev` but not `/proc`.
- In a container, the JVM can be PID 1 with no init. Then an orphan of a command stays a zombie after it ends, and
  `ProcessHandle.isAlive` is true for it. The handler counts a zombie as stopped, so the time limit does not wait for
  it. A zombie uses no memory, but only an init reaps it, so run the harness with an init in a container.
- `scripts/sandbox-linux/run.sh` runs the laws on Linux in a podman container, as a normal user.
- The proxy listens on the loopback address, for plain HTTP and for `CONNECT`. A host or a port that is not on the
  list gets 403, and the proxy opens no connection for it. The proxy resolves the names, so a child needs no DNS. It
  sends the `Host` header of the URL that it checked, and it refuses a folded header. It serves at most 64
  connections at a time, and a connection above the limit gets 503. A side that is silent for the idle time ends the
  connection.
- Two limits stay. A tunnel of `CONNECT` can carry another host in its TLS name or in its inner `Host` header, as
  with any proxy that does not open TLS. A second request in one plain connection keeps its own `Host` header, but the
  proxy asks the host to close after the first answer.
- A proposal: `exec` gives the standard output and the standard error as one text. A last line tells about a cut of
  the output, the end of the time limit, and an exit code that is not 0. The time limit stops the command and each
  child that the handler saw.
- A person can delete the folder of the scope after `open`. So the shell checks the folder before each command of
  `exec` and of `spawn`. When the folder is not there, the call fails with a text that names the folder and says that
  it does not exist. The text of the JDK names only the program, and a model read it as a missing `bash`. The live
  sessions of 2026-11-10 gave this rule.

**UNIX sockets and the temporary folder (choice 21, 2026-12-01).** In the live session 824430d9, the model could not
run sbt. Each try stopped with `Trace/BPT trap: 5` (exit code 133), with no output and no `hs_err` file. A review
found three causes:

- The launcher of sbt writes a lock in `~/.sbt/boot`, and sbt writes its own folders in `~/.sbt/1.0` and `~/.ivy2`.
  These folders are read-only to a command, and they stay read-only, because the sbt of the person runs the code of
  `~/.sbt/1.0/plugins`. A command can give sbt folders in TMPDIR, with `-Dsbt.global.base=$TMPDIR/sbt` and
  `-Dsbt.ivy.home=$TMPDIR/ivy2`. Then the launcher gets sbt from the cache of Coursier, with no network. The words of
  the task tell the model that a tool needs such an option when it keeps a folder or a lock file in the home folder.
  The words name no tool.
- In the sandbox, `java.io.tmpdir` of a JVM is TMPDIR, because the per-user folder of macOS needs a lookup of a system
  service that the profile denies. sbt 1.12 binds its boot socket at `java.io.tmpdir` and
  `/.sbt/sbt-socket-<hash>/sbt-load.sock`. The temporary folder was under `/private/var/folders`, so that path had 142
  characters. A socket path on macOS has at most 103 bytes. For a longer path, the JNI code of ipcsocket stops the JVM
  with SIGTRAP, also with no sandbox: a probe showed that 103 characters work and 108 characters stop the JVM. So
  `Layout.forSession` now makes the temporary folder under `/tmp` (`Layout.newTemp`, `Layout.TempRoot`). Its real path
  has at most 40 characters, and only the owner can open it. When `/tmp` is not a writable folder, the folder goes in
  the temporary folder of the JVM.
- Seatbelt denied each UNIX socket. Now a backend can limit a UNIX socket to a folder (`Backend.socketsInTemp`, true
  for Seatbelt), and the profile then names the temporary folder of the session as the only root of the sockets
  (`Profile.sockets`, `canUseSocket`). Seatbelt gives two rules for that root: `network-bind` and `network-inbound` on
  a `local unix-socket`, and `network-outbound` on a `remote unix-socket`. A probe on macOS showed that a command can
  then bind, accept and connect in that folder, and that a socket of the host, a symbolic link to it and a TCP bind
  stay denied. A bind makes a file, so the denials of the files stop a bind in a hidden path. A connection reads and
  writes no file, so a hidden path or a secret name in the temporary folder gets its own denial of
  `network-outbound`. Only the programs of the session can make a socket in that folder.
- bubblewrap keeps its seccomp filter, so on Linux a command can make no UNIX socket, and sbt does not start there.
  The words of the task give the rule of the backend: "A command can make and reach a UNIX socket only in the
  temporary folder in TMPDIR." on macOS, and "A command can make no UNIX socket." on Linux.

The loopback address stays closed in each mode, by the choice of the person. A forked test JVM of sbt connects to sbt
over TCP on 127.0.0.1, so a forked test fails in a session with `java.net.SocketException: Operation not permitted`.
A rule for the loopback address would let a command reach each TCP service of the host, for example the inspector on
port 7411, which serves the journals of each session, and the proxy of another session. A check through
`SandboxedShell` and `Layout.forSession` (2026-12-01) ran sbt in a session with the two options: sbt compiled a small
project and ran a test with no fork, and a forked test failed as above.

**The Open mode (choice 23, 2026-12-10).** The person wants to use the harness for real work. Real work needs a
session that changes files and reaches the internet. Before this choice, no mode of a work session had `Network^`. The
CLI gave the proxy an empty host list, so the proxy refused each host. The work runtime had no handler for `httpGet`,
and `recorded` refused a handler of the network. The person chose a mode with the sandbox on, and not a mode with no
sandbox.

- `WorkMode.Open` (the key `open`) gives `WorkRuntime.openMode`: the mode of `WorkMode.Children`, with `Network^`.
  The children keep the ceiling of 8.2, so a child has no network.
- The host list of the CLI is `HostList.internet`, the pattern `*`. A list with `*` gives a mode with `Network^` the
  direct network (`Net.Internet`): a command reaches each host at each port, with no proxy. A mode with no `Network^`
  gets no network, so the list changes nothing for the other modes. The proxy runs outside the sandbox, so
  `HostList.allows` gives false for `*`, and a list with `*` never goes to the proxy.
- The loopback address stays closed, also in the Open mode, by the choice of 2026-12-01. Seatbelt allows
  `network-outbound` to `remote ip "*:*"`, and then it denies `remote ip "localhost:*"`. A probe on macOS
  (2026-12-10) showed that this denial also covers each address of this computer, for example its address on the
  local network. So a server of the person that listens on `0.0.0.0` stays closed too.
- The person confirmed this choice on 2026-12-10. The cost: an sbt test that forks a JVM fails, and so do Gradle and
  a test that connects to its own local server. The risk of an open loopback was larger. On that day this computer
  had 63 local TCP listeners, for example the inspector (7411), Chrome (9222, the usual port of remote debugging)
  and IntelliJ (64342, the usual port of its MCP server, which runs terminal commands). An approval for each command
  was the other choice, and it stays open for later. Its limit: an approval of `sbt test` also approves the code of
  the build, and the model can change that code. For sbt, `sbt 'set Test / fork := false' test` runs the tests in one
  JVM, with no TCP connection.
- A direct connection needs DNS. Seatbelt allows `network-outbound` to the UNIX socket
  `/private/var/run/mDNSResponder`. The probe showed that the lookup of `com.apple.dnssd.service` does not give DNS.
  With these rules, curl, git over HTTPS and the HTTP client of the JDK reach a host by its name.
- A program does not need the proxy variables, so a JVM reaches the network with no options. A tool still cannot
  write its cache in the home folder (choice 21), because the build of the person runs the jars of that cache. So a
  new download of a tool needs a cache in TMPDIR, for example `COURSIER_CACHE=$TMPDIR/coursier`. That cache is gone
  at the end of the session. A shared cache folder for the sessions comes later.
- `httpGet` runs in the harness process, outside the sandbox, so its handler (`HttpNetwork`) applies the network of
  the session itself. For a list, it allows only the hosts of the list. For `Net.Internet`, it resolves the name, and
  it refuses an address of this computer. Such an address is a loopback address, the wildcard address, or an address
  of an interface of this computer. It checks each redirect in the same way, and it follows at most 5 of them. It reads at most 200,000
  characters of a body, and a last line tells about a cut. A status that is not 2xx fails the call.
- A gap stays: the HTTP client of the JDK resolves the name again before it connects. The JDK keeps a resolved name
  for 30 seconds, so the two lookups give the same addresses in practice. The inspector also refuses a request whose
  `Host` header names another host.
- `recorded` writes `httpGet` as each other call: `EffectStarted` with the URL, and `EffectDone` with the body. The
  `EffectDone` of `httpGet` has `Taint.External` (5.6). The kernel function `taintOf` gives the mark, and each writer
  of a journal uses it.
- In a mode with `Network^`, `exec` and `spawn` of `git push` ask the person (5.5). A push over SSH still fails,
  because `~/.ssh` is a secret path.

### 5.5 Approvals: a cell never waits for a person

Each rule of a session says `Allow`, `Ask` or `Deny` for the calls that it matches. The strongest verdict wins, and a
call that no rule matches is allowed. A grant changes only `Ask` to `Allow`.

A call with `Ask` and no grant does not run. The cell gets a `NeedsApproval` error, and `EffectDone` holds the rule of
that call as `EffectResult.NeedsApproval`. The rule stays in `pending`, and it is a pending call. A client reads it
from the journal and asks the person, so a `catch` in the cell cannot hide it. The model ends its turn and asks. The
person answers through a client, which sends `Grant(request, rule, lifetime)`. The new turn makes the call again.

```scala
enum ArgMatch derives Schema:
  case Exact(value: Json)                                      // only these arguments
  case Prefix(field: String, text: String)                     // a text argument that starts with `text`
  case AnyArgs                                                 // each call of `op`

final case class GuardRule(op: String, args: ArgMatch) derives Schema:
  def matches(callOp: String, callArgs: Json): Boolean         // pure and total
  def covers(call: GuardRule): Boolean                         // a grant of this rule allows that pending call

enum Verdict derives Schema:                                   // a chain, so `join` is a semilattice
  case Allow, Ask, Deny
  def join(that: Verdict): Verdict                             // the stronger verdict

final case class VerdictRule(rule: GuardRule, verdict: Verdict) derives Schema

final case class Guard(rules: Vector[VerdictRule]) derives Schema: // `and` is a monoid, and `allowAll` is its identity
  def verdict(op: String, args: Json): Verdict                 // the join of the rules that match, or `Allow`
  def and(that: Guard): Guard = Guard(rules ++ that.rules)

enum GrantLifetime derives Schema:
  case Once, Turn, Session

final case class ActiveGrant(rule: GuardRule, lifetime: GrantLifetime) derives Schema

enum GuardResult:
  case Run
  case NeedsPerson(rule: GuardRule)
  case Refused(reason: String)

// The handler `guarded` calls this after the commit of `EffectStarted`.
def guardCheck(s: SessionState, op: String, args: Json): GuardResult =
  val granted = s.grants.exists(_.rule.matches(op, args))
  s.config.guard.verdict(op, args) match
    case Verdict.Allow                           => GuardResult.Run
    case Verdict.Deny                            => GuardResult.Refused("a rule denies this call")
    case Verdict.Ask if granted                  => GuardResult.Run
    case Verdict.Ask if s.config.owner.hasPerson => GuardResult.NeedsPerson(GuardRule(op, ArgMatch.Exact(args)))
    case Verdict.Ask                             => GuardResult.Refused("no person can answer in this session")

def forked(prefix: Vector[Logged]): SessionState =
  state(prefix).copy(grants = Set.empty, pending = Set.empty, jobs = Map.empty)

// Three examples. `args` gives the `Json` of the arguments of the call.
Grant(request, GuardRule("exec", ArgMatch.Exact(args("git push origin main"))), GrantLifetime.Once)
Grant(request, GuardRule("write", ArgMatch.AnyArgs), GrantLifetime.Turn)
Grant(request, GuardRule("exec", ArgMatch.Prefix("command", "git push")), GrantLifetime.Session)
```

| Lifetime | Use | `evolve` removes the grant at |
|---|---|---|
| `Once`, the default | One call | The `EffectDone` of the first call that the rule matches |
| `Turn` | A loop of calls | The next `TurnEnded` |
| `Session` | Work that the person trusts | The next `Activated`, or `Ended` |

**The normal form of `Prefix`.** A raw `startsWith` lets a cell dodge a rule with `//etc`, `/./etc` or two spaces, so
`Prefix` compares a normal form:

- A rule text that starts with `/` is a path rule. Both sides lose their empty parts and their `.` parts, and a `..`
  removes the part before it. The value matches when its parts start with the parts of the rule, so `/etc` matches
  `/etc/hosts` and not `/etcetera`. A relative path never matches, so a handler gives absolute normal paths.
- Another rule text is a text rule. Each run of whitespace becomes one space on both sides. The value matches when it
  starts with the rule text and its next character cannot go on with a word: it is not a letter, a digit, `-`, `_` or
  `.`. So `git push` matches `git push;rm x` and `git push origin`, and not `git pushx`.

`decide` also refuses an `EffectStarted` whose id is not above each id that its cell started, open or closed, so one
id names one call. `SessionState.lastCall` holds the largest one.

`Ended` removes all grants. The next `Activated` removes the `Session` grants, so after a quit or a restart of the
host, the session asks again. The controller never ends, so `Activated` is the end of its `Session` grants. The
lifetime is in the grant, because only the person knows how much they trust that call.

**The answer.** A `Grant` that answers a pending call commits `Granted`, an `Input` and, with no open turn,
`TurnStarted` in one commit. So the client sends one command. The harness writes the text of the `Input`, and
`meta.source` is `Source.Harness`. The text gives the exact call, `op(args)`, and tells the model to make the call
again with the same arguments, because the grant covers only them (`approvedText`). A model that got only the name
of the operation made the call again with another goal text, and it got a second question. The arguments of a
long call stay out of the text. While the work is open, the owner gets a report of that turn (8.6). A repeat with
the same request id commits nothing, so one OK gives one grant. To refuse, a person sends a plain message. A new turn
empties `pending`, and the model asks again if it still needs the call.

**A session with no person.** `hasPerson` is true for an owner that is the user or a session. It is false for a cell
and an optimizer. So in a child and a rollout, `Ask` gives a plain error, and `pending` stays empty. The model of a
child can try another way. If it cannot finish, `rlm` fails in the parent, and the parent can make the call with its
own approval.

**The first rules.** `SessionConfig.guard` holds the rules, so a change of rules is a new `Activated`, as a change of
mode is. The default has one rule, only in a mode with `Network^`: `exec` with the prefix `git push` gets `Ask`. In
local mode the sandbox already stops a push. A rule on the text of a command is only a help, because `sh -c` goes
around it. The sandbox is the real limit (5.4), and a grant cannot open what the sandbox closes.

**The cost.** One approval costs two more LM calls: one to ask and one to continue. A cell with no `catch` also loses
its values, and a `catch` of `NeedsApproval` keeps them (12). `Turn` and `Session` grants make repeats rare. A short
wait in the handler can come later with no kernel change, because `Granted` can already commit during a cell.

- No thread waits for days, so a restart loses nothing.
- Only a client of the user can send `Grant`. The model and the controller cannot.
- A grant widens the guard rules. It does not change the mode, and a deny rule still wins.
- A cell cannot make a `NeedsApproval` error, because safe mode rejects its constructor (12).
- A power loss can remove a `Granted` with no `Input`. The next call then asks again, so this does no harm.
- The `NeedsApproval` error holds the narrowest rule, with `Exact`. A client can offer a wider rule.
- `guarded` reads the state after the commit of `EffectStarted`, so a `Once` grant must stay until the outcome. A
  crash still uses up the grant, because `closing` commits `EffectDone(Unknown)`. The call then needs a new approval.
- The calls of one cell run one at a time, so the next call sees the removal. A later version with parallel guest
  calls must change this rule (condition 3 of section 6).
- A `Once` grant that no call uses stays until `Ended`.
- `Exact` compares `Json` values, so a grant matches its call before and after a restart.
- A grant belongs to one session. A child or a session from `start` does not get it, and `forked` drops all grants of
  a journal fork. So a rollout never gets an approval that a person gave for other work.

### 5.6 Secrets and taint

**A secret never enters a cell.** So a secret never enters the journal, a derivation or a prompt. Four rules hold:

- A handler adds a secret to a request (`secretHeaders`), and a cell never sees the value.
- Each mode keeps the secret paths unreadable (5.4), for example `~/.ssh`, `~/.aws` and `.env`.
- A command from `exec` or `spawn` gets only an allowlist of environment variables: `PATH`, `HOME`, `SHELL`, `TMPDIR`,
  `TMP`, `TEMP`, `LANG`, `LC_ALL`, `LC_CTYPE`, `LOGNAME`, `USER`, `TERM`, and the names in `SessionConfig.env`. A name
  that contains `KEY`, `SECRET`, `TOKEN`, `PASSWORD`, `PASSWD`, `CREDENTIAL` or `AUTH` never goes through, also if the
  session adds it. `GIT_AUTHOR_NAME`, `GIT_AUTHOR_EMAIL` and `GIT_AUTHOR_DATE` are not secret, because `AUTH` is in
  `AUTHOR`. The harness process holds the keys of the LM provider, and Java and Codex pass all variables by default.
- The writer masks each known secret value in each string of an entry before the commit, as `«secret:NAME»`. The known
  values are the values behind `secretHeaders` and the values of the secret-like variables of the harness process. A
  longer value goes first, so a value inside another value is not cut. This rule is a second guard: it does not find a
  value that a command cuts across two lines or encodes.

- `Meta.taint` marks each entry from external content. The model does not see this mark. The reviewer and the graph
  read it. Since choice 23, the `EffectDone` of `httpGet` has the mark (`taintOf`). The output of a command has no
  mark, also when the command reads a web page.

**`Classified` comes later.** atc and tacit have a type `Classified[A]`: code can send its value to an allowed place,
but it cannot print or read the value. The first version has no such type, because no call gives a classified value. A
later `Classified` must be a plain class with no `Data`, so the compiler keeps it out of `store`, `submit` and the
`values` of an `Input`. Two points are open for it. A trusted LM for the classified parts needs the clear value, and
the journal does not hold it. A function that `Classified.map` runs can leak a bit through an exception or its time.

## 6. The REPL

- **One REPL for each activation.** `ReplDriver` runs in the same JVM, with capture checking and safe mode. The five
  protections of Phase 0 stay ([CODE_HARNESS.md](CODE_HARNESS.md), section 11, calls them guards).
- **One cell at a time, on its own thread,** with `Console.withOut` and the stop flag.
- **A cell commits only if it completes.** After `CompileError`, `Failed` or `TimedOut`, a later cell sees only the
  definitions from before the cell, and the store writes are gone.
- **One call at a time in a cell.** Safe mode rejects `Thread`, `Future`, `Executors` and `CompletableFuture`, so
  model code cannot start concurrent work. The guest API has two batch calls for this need: `llmQueryBatched` and
  `rlmBatched`. Each is one guest API call with one result, and the host runs its work at the same time, with a limit.
- **The clock of a cell.** The timeout counts only the time of guest code, as in atc. It stops during a guest API
  call, and each call has its own limit: `timeoutSeconds` for `exec`, `maxSeconds` for `waitJob`, and the budget and
  the depth limit for `rlm`.
- **The wall time of a cell** (D1, decided on 2026-11-16). The limits of the calls have no sum, so a loop of slow
  calls ran for hours, for example 20 calls of `exec("sleep 590")`. A second clock counts all the time of the cell,
  also its guest API calls: `HarnessLimits.cellWallTime`, 15 minutes by default. At the limit, the cell stops as at
  the timeout, with `TimedOut`, and the interrupt also stops a command that runs. The output tells the model to start
  long work as a job with `spawn` and to wait for it with `waitJob` in later cells. The client flag
  `--cell-wall-minutes N` sets it, and `0` gives no wall limit. The facts of each activation hold it
  (`Limits.cellWallMillis`), so `/config` shows it. Long tasks of hours or days use many short cells, jobs and the
  sessions of `start`, so this limit does not stop them. A cell that waits for `rlm` children longer than the limit
  stops.
- **A second try in two parts.** The capture checker can reject a cell that defines a type and uses a capability. The
  error says "is not included in the allowed capture set of the enclosing object". The same code compiles when the
  type definitions come first. So after this error, the host parses the cell, and it compiles the type definitions and
  then the rest. The host compiles all other cells as written, because a class can use a `val` of its own cell.
- **A failed second part.** The host adds the first part to `invalidObjectIndexes`, and it keeps the `objectIndex` of
  the REPL. If a later cell uses that index again, the REPL throws `NoClassDefFoundError` from a class that did not
  initialize.
- **A compiler crash.** `ReplDriver.run` can throw, for example `RecursionOverflow`. The host catches this at the
  cell, or the process stops.
- **Error hints.** The host adds a hint to the compile errors that models cannot read:

| The error | The cause | The hint |
|---|---|---|
| "Maximal number of successive inlines (32) exceeded" | A type that the inline derivation of `Data` cannot end on | `given Data[T] = Data.derived` |
| "Mutable variable n is defined in a class that does not extend `Stateful`" | A top-level `var`, which capture checking refuses in a cell | A `val`, or the `var` in a block |
| "is not included in the allowed capture set" after the second try | A capability in a place that must be pure | The name of the capability |
| "cannot flow into capture set {} of value", with "in the type of value prefix1" | A lambda that splits a pair with a `Vector` into two names, for example `{ case (k, v) => ... }` after `groupBy`. It is a defect of the compiler in safe mode, and a plain compile gives it too (found on 2026-11-19 in 3.10.0, 3.10.1 and two nightlies): safe mode treats an `Array` as mutable, and a `Vector` keeps its elements in the `Array` field `prefix1`. The old hint found only `Vector[String]`, and its advice `.toList` after `groupBy` does not compile | One name for the pair, for example `foreach(p => ...)`, or `.toList` before `groupBy` |
| "Found: ((Array[(String)?]^{any.rd}))?^{x1.rd}" | `case Array(x, y)` inside `collect` | `.toList`, and then `case List(x, y)` |
| "Line 1: empty quoted identifier" | A Markdown fence ```` ```scala ```` around the code, which the harness did not remove (9) | The code field holds only Scala code, with no ```` ``` ```` fence |
| "Cannot refer to method error in package object sys from safe code" | `sys.error("...")`, which safe mode refuses. A model uses it to fail a cell with a message. | `throw IllegalStateException("the reason")`, which fails the cell with the message |

The session has two kinds of state between cells:

| State | What it holds | After a restart |
|---|---|---|
| The store | `Data` values under a key, as `Json`. It is a fold of the journal. | It comes back from the journal, and `load` reads it with the type of the cell. |
| The REPL state | Definitions and live objects. It is a cache. | A new REPL starts, and the model gets a note with the names that it lost. |

**Long work is a job.** A build or a test run can take minutes, and a cell must stay short. `spawn(command)` starts a
job and gives a `JobId`, which is plain data that holds the `EffectId` of the `spawn`. So it stays valid in a later
cell, and the store can hold it. The session owns each job: an `Abort` does not stop a job, and `StopJobs` and the end
of the session do (10.3). After a crash of the host, the process of a job is gone in the first version, and `status`
reports the job as lost. This takes the place of the yield protocol of Codex.

Two calls make a job useful. `waitJob(job, maxSeconds)` blocks until the job ends or the time is up. Safe mode rejects
`Thread.sleep`, and a model that polls pays for each step and uses up its step limit. `spawn(command, report = true)`
also sends a message when the job ends: a `Send` with `Source.Harness` and a request id from the `JobId`. So a repeat
gives one `Input`, and the message can start a turn. The default is no message. A job that a stop ended sends no
message. A cell has a timeout, and no second cell runs at the same time.

**Replay comes later.** Replay of cells ([CODE_HARNESS.md](CODE_HARNESS.md), 8.4) can rebuild the definitions, because
the journal already holds each typed result and the versions. The first version has no replay. After a restart, a new
REPL compiles the preamble (5.1), the store comes back, and the model gets a note of the names that it lost.

**The note of lost names.** After a crash the old REPL is gone, so the note comes from a fold of the journal. For each
cell that completed, the parser of the compiler finds the top-level names: `val`, `lazy val`, `def`, `class`, `trait`,
`object`, `enum`, `type`, the names in a pattern, extension methods and imports. A later cell that defines a name
again moves the name to that cell. A cell that failed defines nothing, as in the REPL, and so does a cell that ended
by `submit` (5.1). The note lists each name with its cell, and the model can read that cell with `zoom` and run it
again. The parser needs no state of the old REPL, so the note is the same after a crash, a reopen and a change of
mode.

**One restart for each cause.** A crash, a reopen, a change of mode, an unclean host (protection 3 of Phase 0) and the
cell limit (protection 5, about 300 cells) all start a new REPL in the same way: the preamble, the store and the note.
Replay would not suit the cell limit in any version. The limit exists because the memory of a REPL grows with its
cells, and a replay of 300 cells makes the same 300 cells again.

**The note after a new activation.** Each activation has a new REPL, so the names of the cells of the earlier
activations are gone. The live sessions of 2026-11-10 gave these rules: after a reopen, the model got no note, and it
only guessed that its `val` was gone.

- The first step after a new activation gets the note of a restart, with the same words, so the model sees one form.
  For example: "The harness started a new REPL, because the session opened again. These names of earlier cells are
  gone: total. Define them again if you need them."
- The projection of the open turn of a chat puts the note in the observation of that step, before the messages of
  the step (`NewReplNote.afterActivation`). The window and the memory tree both use this projection
  (`Window.openTurn`), so a work session gets the note with each strategy.
- The note comes from the journal: the journal has more than one `Activated`, and no `Acted` comes after the last
  one. The names come from the fold of the note of lost names. So the projection stays a pure function of the journal
  (7).
- A later step or turn of the same activation gets no note. A step whose policy call gave no `Acted` gets the note
  again at the next step.
- With no lost name, there is no note. A program call has one activation, so it gets no such note.

**A defect of the compiler, and its restart.** The compiler of the 3.10 nightly has a defect in a REPL with capture
checking and safe mode. After some top-level definitions, each later Array chain fails, for example
`Array(4, 5).map(_ + 1).sum` with `Found: Array[Int]^{any.rd}`, `Required: Array[Int]`. A plain compile with the same
options compiles the same code. A bare REPL with only capture checking and safe mode has the defect after a
top-level `val v = Vector(1, 2)`. The definitions that cause it in the REPL of the harness, as far as the probes of
2026-11-09 and 2026-11-10 found:

- a top-level `def` or `val` whose type has a collection (`Vector`, `List`, `Seq`, `Map`, `Set`), also in a bare REPL;
- a failed top-level `val` with no type, such as `val xs = Array(1, 2, 3)`, which safe mode refuses;
- a top-level `def` whose signature names a type of the same cell;
- a top-level given of `Data.derived`, and a top-level `val` that holds an object with capability fields.

The last three did not cause it in a bare REPL, so they need an earlier cell of the harness too, such as a capability
given. A draft of a report for the compiler is in `tmp/`, and it is not committed.

The same definitions in an object, used through an import, cause nothing. So the start cells have no `val` of the
bindings, and the preamble puts its givens in companion objects and `submit` and the vals in an object (5.1). A cell of
the model can still cause the defect. So `ScalaRepl.needsRestart` becomes true after the error of a failed `val` with no
type, and after the error of the defect itself in a cell after the first cell. In the first cell of a new REPL that
error is a real error, and a restart would repeat. Then the harness starts a new REPL in the way of this section, and the
observation of the cell ends with a note: the names of earlier cells that are gone, and that the model can run the cell
again. A cell that did not compile never ran, so it repeats no side effect. The first instructions of the policy also
say to prefer a `Vector` or a `List` to an Array and to convert the result of `split` at once. In the broken state a
Vector chain still works. The test "Known compiler defect" is an expected failure: when it passes, a fix of the
compiler came, and the restart can go.

**A full REPL, and the echo.** After the cell limit (`HarnessLimits.cellLimit`, 300 cells), the harness starts a new REPL as for the defect of the compiler, and the note gives that reason. Its names include the names of the last cell when that cell completed. The note says that the model can run the cell again only after a compile error, because a cell that completed can have side effects. The REPL shows the value of each `val` that a cell defines. The echo shows a plain type, with no capture set, no refinement of the capture checker and no flexible type, for example `Array[String]` for `split`. That echo is cut to 400 characters with a note, so a long value does not fill the observation a second time. `println` and the guest API keep their whole output, and the harness cuts the whole observation. A hint of a compile error that the cut removed comes after the cut text.

**When no restart comes.** No new REPL starts after a cell that ended by `submit`, or after the cell of the last step, because no cell can come after it. The parser of the note of lost names runs under one lock, because one parser state of the compiler is not safe for threads: two restarts at the same time made it throw.

**The text of a cell.** `CellRun.text` is the text that an agent sees: the output; for a compile error, its lines and
hints; for a failure, a timeout or a submit, the output and a note. The MCP server and the harness both show it, so the
model of the harness sees the hints and learns that a cell stopped at its time limit. The REPL cuts the frames of a
guest API call from a trace in the output (`ScalaRepl.shortTrace`), because the model cannot use them. These are the
frames up to the last frame of the harness, with the frames of the JDK that the host called. The first frame of the
harness stays for a developer, and one line `... N frames of the guest API call` replaces the others.

**The conditions for a later `parallel`.** The first version has no `parallel` (choice 18). A later version needs five
things:

1. A task has the type `A ->{caps.any.rd} B`, as the `map` of `Classified` in atc, so it can capture only read-only
   views. The compiler then rejects a write, `exec`, `store`, an LM call and a shared `var` in a task. The guest API
   gives read-only views such as `Files^{files.rd}`, because a task cannot read through the givens of the preamble.
2. Before a cell runs, the host refuses a task that uses a top-level definition of its own cell. Such a task waits for
   the class initializer of the cell, so the cell hangs. A definition of an earlier cell or of a block is safe. The
   parser finds these names, as for the note of lost names.
3. One call claims a `Once` grant at `EffectStarted`. A second call that matches it while it is claimed gets
   `NeedsApproval`, and the grant goes away at `EffectDone` (5.5).
4. The kernel simulation covers several open calls in one cell, with stops, crashes and repairs.
5. The clock of a cell stops while at least one call is open.

An LM call is not read-only, so batch calls stay the way to call an LM many times.

**The early MCP server.** In phase 2, a small module `harness-mcp` offers the REPL and the guest API to another agent,
for example Claude Code, before the harness has its own loop. So real models can try the guest API, `NeedsApproval`,
the preamble and the note of lost names before phase 4. The server uses the MCP Java SDK, which dspy4s already has in
its `mcp` module, and it runs on JDK 21. It has two tools: `run_cell(code)` gives the output of one cell, and a second
tool gives the API reference. Two rules hold:

- Only the transport writes to the stdout of the process, because stdout carries the protocol. At its start the server
  sends `System.out` to stderr, and a cell writes to its own buffer. In the check of section 12, one late print of a
  library broke each later call of a server with no such rule.
- Until the sandbox of phase 3 exists, the server starts only the read-only mode of 5.2, with no `Shell^` and no
  `Network^`. The other agent has its own shell, so the server only tests the guest API. The first server also has no
  LM and no other sessions, so it gives `files: Files` on the workspace and `state: Store^` in memory.
- `files` cannot read a file with a secret name or a secret path of the home folder (5.4), as for a command. The
  check takes the path as the cell writes it and its real path, so a link with a secret name is closed too.

## 7. The context

A strategy derives data from the journal and makes the policy input. It never changes the journal.

```scala
trait Derivation[D]:
  def empty: D
  def update(journal: Vector[Logged], d: D)(using RuntimeContext): Either[DspyError, D]  // can call Predict leaves

trait ContextStrategy[D] extends Derivation[D]:
  def project(journal: Vector[Logged], d: D, budget: Int): PolicyInput                   // pure
  def guestApi: GuestApi                                                                 // for example `zoom`

final case class PolicyInput(task: String, api: String, status: String, observation: String, history: History)
final case class PolicyStep(text: String, code: Option[String])
```

| Strategy | Derived data | Projection | Use |
|---|---|---|---|
| Window | None | The last entries that fit | A rollout, a child |
| Prefix summary | Summary entries | The last summary, then the entries after it | A work session |
| Memory tree | The nodes of a binary tree of summaries | A cut through the tree, then the full messages of the newest turns (7.3), with `zoom` in the guest API | The controller, a long work session |

- **Cheap steps first.** A strategy cuts long observations with no LM call, and it adds a note that says how to read
  the remainder. A summary that does not shrink is rejected.
- **The status section.** `status` holds the names in the REPL, the keys of the store, the scope, and the jobs with
  their states: running, exited, stopped or lost. It also holds the times of the open turn (see "The times"). It is
  typed, and it renders only its changes, so the prompt prefix stays the same.
- **The times.** These rules were made with the user on 2026-11-15. In session 00429ec8 (2026-11-11), the model saw no
  times, so it gave a false reason for a slow turn.
  - Each cell output that the model sees ends with its time on its own line, for example "The cell took 12.3 s." The
    time of a cell is the time of its `Observed` minus the time of its `Acted`. The note comes after the cut of the
    output, so a cut does not remove it, in the observation and in each message of the history. In a chat, the note
    comes right after the output, before the messages that came during the cell. A cell with no `Observed`, for
    example after a stop, has no note. An empty output gives only the note.
  - The status ends with the times of the open turn, for example "The turn has run for 19.7 s, and the last call to
    the model took 2.0 s." The time of the turn is the time of the last entry minus the time of the last
    `TurnStarted`. The time of the last call is the time of the last `Acted` of the open turn minus the time of its
    `StepStarted`, so it includes the memory update. Before the first `Acted` of the open turn, the status gives no
    time.
  - The seconds have one decimal and a dot, also in another locale (`Locale.ROOT`). A negative time, for example
    after a change of the clock, is 0.0 s.
  - The texts come from the times of the journal alone (`Logged.meta.atMillis`), so `project` stays a pure function
    of the journal. A shift of all the times gives the same projection. A chat, a program call (RLM) and the open turn
    of the memory tree get the same times. The memory messages of earlier turns (`MemoryLog`) keep their text, because
    a new text gives new keys, and the stored lines of each session then build again.
- **The calls that are left** (8.2, 2026-12-08). The status of each step of the top session ends with the model calls
  of the budget after the call of that step, for example "The budget of this turn has 17 model calls left for queries
  and children. It keeps 2 more calls for the next steps of this session." The first number is the shared calls that
  the cell of the step can spend (`Budget.leftAfterStep`), and the second is the calls of the reserve. The budget is
  not in the journal, so the effects add this note after the projection (`HarnessEffects`, `CallsLeft`), and not the
  strategy. A child gets no note, because its siblings spend from the same budget at the same time. Before this rule,
  only the error of a batch with too many items told the model the count, after a cell that failed.
- **The last step of a chat.** A chat has one more step after the step limit, which only answers (4.3). Before the
  step `steps - 1` of a chat, the status says "Step n of n. The next step only answers, with no code." Before the step
  `steps`, it says "The last step: answer with no code." A program call has no step that only answers, so its last
  step says only "Step n of n." The live sessions of 2026-11-10 gave this rule: the model read "Step 10 of 10" as the
  last step, answered with no code one step early, and lost a step that could run a cell.
- **The messages of a long turn.** In the 50-turn live pilot of 2026-11-19, the last turn ran 9 steps with large
  `zoom` outputs. The history kept only the newest steps that fit, so at step 8 the question of the person went out of
  the prompt, and the model answered only 7 of its 10 questions. Now the history of a chat step takes its messages in
  this order, for the window and for the open turn of the memory tree (`Window.openTurn`):
  1. The message of the newest step.
  2. Each step that heard a message (from the person, another session or the harness), newest first: the whole
     message, or else its short form. The short form has a note in place of the output of the cell
     (`Window.leftOutNote`), then the time note and the messages of the step. A step that fits in neither form stays
     out, and an older step that fits comes.
  3. The other steps and the earlier turns, newest first, until one does not fit, as before.

  The kept messages stay in the order of the journal, and the projection never passes the budget. A defect stays
  open: `seen` cuts a cell output and the messages after it as one text, so an output longer than the cut removes a
  message that came during that cell.
- **Laws.** `project` depends only on the journal and the derived data. Two updates give the same structure as one
  update on the full journal. The memory tree has the laws Coverage, Zoom, Prefix, Immutability, Order, Size and Roots
  ([CODE_HARNESS.md](CODE_HARNESS.md), 6.2).
- **Derived data has a journal of its own.** An LM makes it, so a new derivation costs money and gives a different
  result.
- **The first version.** Phase 4 has the window strategy. The end of section 9 has its proposals: `project` gives a
  `Projection`, the derived data is a type member, and the budget counts characters.

### 7.1 The memory tree (phase 8)

Phase 8 brings the memory tree of [CODE_HARNESS.md](CODE_HARNESS.md), section 6, for long work sessions. The plan is
a typed skeleton, as in 10.6: each type is complete, each new function and method has a `???` body, and the laws are
tests that fail until the bodies exist. These choices were made with the user on 2026-11-10:

- One message of the memory log is one step: a message of the person or of the harness, a cell with its output, a
  step whose reply did not parse (9, since 2026-12-08), or the reply of a turn. The control entries stay out. `MemoryLog.messages` is a fold of the journal, so a longer
  journal gives a longer log with the same start.
- The strategy builds the summary lines in `update`, before each policy call, with the leaves `compress` and
  `merge`. No new thread runs. A background builder can come later, if the steps are too slow. Choice 20 (7.2)
  moves the leaf calls to a builder in the background.
- A cell reads a part of its own session with `zoom(ref)`, a function of `Turn`. So each mode has it, with no new
  capability. `zoom(session, ref)` of `Sessions^` stays for phase 9.
- The metric uses planted facts: generated long sessions with facts in the early turns, and late questions that need
  them. The score is the share of right answers, and the size of the view.

The parts of the plan:

| Part | Types and functions | Laws |
|---|---|---|
| The algebra | `MessageKind`, `MemoryMessage`, `NodeId`, `MemoryLine`, `Memory`, `LineKey`, `View` with `advance`, `MemoryLog` | `Memory:`, `Memory log:` |
| The strategy | `CompressInput`, `MergeInput`, `Summary`, `LineStore`, `MemoryState`, `MemoryTree`, `ZoomSource`, `ContextStrategy.zoom`, `HarnessLimits.summaryCalls` | `Memory tree:` |
| The guest API | `Turn.zoom`, `api.zoom(ref)`, and `zoom` in `JournalTurn`, `recorded`, `GatedTurn` and the other turns, and `ZoomSource` in `HarnessEffects` | `Mode givens:`, and the zoom laws of `Memory tree:` |
| The host | the table `memory` of the session file, `FileLines`, and `WorkRuntime.strategyOf` | the memory laws of `File:` and `Work:` |
| The metric | `MemoryTasks`, `MemoryLiveRun` | `Memory tasks:` |

The laws of the algebra are the laws of [CODE_HARNESS.md](CODE_HARNESS.md), 6.2: Coverage, Zoom, Prefix,
Immutability, Order, Size and Roots. The strategy also has the law of section 7: two updates give the same structure
as one update on the full journal.

These points are proposals for the review:

- A message id is the `Long` index of the message in the log, not an opaque type.
- `MemoryLine.of` cuts a text to 512 bytes of UTF-8 at the end of a character, so a leaf never gives a longer line. A
  source of 512 bytes or less is its own line, with no LM call.
- `Memory.buildNode` of a node that is not ready gives the same memory, so the algebra has no error case. `Memory.zoom`
  gives `None` for a node outside the log, or for a node whose halves are not built.
- The size of a view is its number of parts. A line has at most 512 bytes, so a view of `high` parts has at most
  `high * 512` bytes. `fit` merges the oldest pairs first, while the view has more than `high / 2` parts. The Size law
  holds when `roots(n)` has at most `high / 2` nodes. Choice 10 of 7.2 changed this on 2026-11-20: the memory tree
  counts the characters of the lines, at most `viewChars`, and the laws of the algebra count parts with a size of 1.
- The view of a step covers the messages up to the reply of the last turn, so it stays the same during a turn, and the
  prompt cache keeps it. The messages and the steps of the open turn come as in the window strategy. Choice 22 (7.3)
  changed this on 2026-12-05: with a tail, the view ends at the turn before the tail.
- A reference is `level.index`, for example `3.5`. The render of a view gives each line with its reference, so the
  model can zoom.
- The built lines are derived data with a journal of their own (7): the table `memory` of the session file, through
  `LineStore`. A reopen reads them, so it makes no new LM call. A program call keeps them in memory.
- A program call, a child and a rollout keep the window, so the structure of an optimizer has no summary leaf yet.
- The leaves `compress` and `merge`, and `shorten` of 7.2, use the model of the session. A cheaper model for
  summaries comes later.

**The spec review of the plan (2026-11-10).** A subagent read the plan, and it found 15 problems. These choices were
made with the user:

- The view takes its room of the budget first: `MemoryTree.room(high)` characters, in full, never cut and never
  dropped, so the prompt cache keeps it. The default of `high` is 24, about 12,600 characters of the budget of 40,000.
  Choice 10 of 7.2 changed this on 2026-11-20: the view has its own room of `MemoryTree.room(viewChars)` characters,
  on top of the budget, and the open turn gets the whole budget.
- A failed `compress` or `merge` gives the line of the source, and the store keeps it, so one bad message never blocks
  a session. The input of `compress` is cut to `MemoryTree.MaxSource` characters first.
- The summary calls run through the `PolicyRunner` of the activation, so a hard stop cuts them. They have a budget of
  their own for each turn, `HarnessLimits.summaryCalls`, apart from `modelCalls`. A spent budget or a stop gives the
  line of the source as a stand-in (`Memory.standIns`), but not to the store. A node above a stand-in is a stand-in
  too, with no leaf call, so a merge never uses a stand-in and the store never keeps a line made from one. The next
  update with a call in its budget takes the stand-ins out and builds them again. While the budget of the turn is
  spent, the stand-ins stay. Before this rule, the stand-ins stayed until a reopen (session 00429ec8, 2026-11-11).
- A work session gets its strategy from `config.strategy` (`WorkRuntime.strategyOf`). A new session has the memory
  tree. A reopened session of phase 7 keeps the window of its journal. `PrefixSummary` has no code, so its activation
  fails with a clear error.

The other findings changed the plan with no choice:

- `fit` depends on the view before it. With `high = 3`, an update at 4 messages and then at 6 gives
  `[2.0, 0.4, 0.5]`, but one update at 6 gives `[2.0, 1.2]`. So the view of `n` messages is
  `View.advance(View.empty, m, high, n)`: one `extend` and one `fit` for each message. Then two updates give the
  state of one update, and a law checks it with `high = 3` at each entry.
- `MemoryLog.beforeOpenTurn` counts the messages up to the reply of the last `TurnEnded`. A `Cell` message comes at
  its `Observed`, so a report during a cell comes before it, and a crashed cell gives none.
- A key of the store holds a SHA-256 of the texts under the node (`LineKey`), and each store keeps the first line of a
  key. So a store never gives a line of other messages, also after a change of `MemoryLog`.
- A reference has a level from 0 to 62 and an index below `2^(62 - level)`, so its span fits a `Long`. The model
  writes the reference, so `parse` refuses the others.
- `render` gives one line for each part: a newline of a line becomes a space.
- Each connection of the session file waits up to 5 seconds for the other (`busy_timeout`), and the lines of one
  update go to the file in one transaction. `SessionFile` sets the same timeout.
- `JournalTurn` and `HarnessEffects` get a `ZoomSource`. After each update, the effects set the reader
  `strategy.zoom` of the new derived data, and a cell reads it.
- The laws of a work session use a model that answers the summary requests, so they hold with the memory tree. The
  stop law counts only the policy requests.
- Two laws pin `fit`: after a change, a view has at most `high / 2` parts or the roots, and its levels do not grow
  from the oldest part to the newest.
- The metric has near tasks as a control, which the window can answer, and facts in messages and replies too. The
  score is also given for each distance from the fact to the question.

**The proofs (2026-11-10).** Each law of the plan passes, and the bodies follow the plan. The points that the plan did
not fix:

- `fit` is one pass with a stack, with the newest part on top. The parts under the top have no pair that can join, so
  the pair of the top two is always the oldest pair that can join, as the plan says.
- `Memory.key` gives each kind and each text with its length first, so two other logs never give the same bytes to
  SHA-256.
- The runner of a work session reads the stop before each call. So after a stop, each summary of the rest of the
  update gets the line of its source with no call, and the store keeps none of these lines. The policy call after the
  update stops too, and the turn ends `Aborted`. A law checks a leaf call that a stop cut.
- `FileLines` holds derived data: a failed read gives no line, and a failed write keeps no line. Neither one ends a
  turn, so the next update makes the line again.
- The error of `zoom` with no memory tree is `ContextStrategy.NoMemory`. A cell gets it as an exception with a plain
  message.
- `MemoryLiveRun` is in `harness-host`, because it needs a real work session: `zoom` in a cell, and the file of a
  session. Each strategy has one session with the journal of the tasks, and each question is the next turn, so the
  memory builds its lines once.
- The harness has 10 new mutants, each one killed: `fit` that stops at `high`, `advance` in one step, a key with no
  text, a node before its halves, a view over the open turn, `render` with newlines, a budget that does not stop the
  calls, a store that keeps the line of a stopped call, a projection with no room for the view, and a projection with
  no view. The laws of `harness-host` pass in the Linux container too.

**The first live run of the metric (2026-11-10).** It failed: the first update of the memory tree did not end in 30
minutes, so the first question got no answer. A probe of the endpoint showed why. The model wrote 5,000 to 10,000
reasoning tokens for each merge of two lines, so one merge took 36 to 70 seconds, and the 180 merges of the session
would take more than 2 hours. With `{"chat_template_kwargs": {"enable_thinking": false}}` on the request, a merge took
0.5 to 0.7 seconds. The test wrote its results only at its end, so the scores of the window were lost too. The fixes,
each with a law that failed first:

- Each summary request gets the option bag of the provider in `DSPY_SUMMARY_OPTIONS`, a JSON object, through
  `Predict.config`. `WorkEnv.summaryOptions` reads it for the CLI and the live run, and a text that is not a JSON object
  is an error.
- The leaf calls of one round need only the rounds before, so they run at the same time, at most
  `HarnessLimits.batch` at a time. The runner of a work session keeps each call that runs, and a stop cuts all of
  them.
- The store gets the lines of each round, so an update that stops in the middle keeps the rounds that it ended.
- The live run adds each answer to its file at once, with the seconds of the turn. A question with no answer after 30
  minutes is a wrong answer, and the session asks no more questions.
- Three more mutants, each one killed: one call at a time, no line in the store for a round, and no summary options.

The second run, with the summary options, ended in about 2 minutes. The memory tree answered 6 of 6 questions right,
and the window 2 of 6: the window answered the two facts of the last turns, and it found none of the four facts of the
first quarter. The first question of the memory tree took 56 seconds, with the build of all lines of the session.
Section 12 has the numbers.

**A session with no memory calls (2026-11-15).** The CLI flag `--no-memory-calls` gives the host
`HarnessLimits(summaryCalls = 0)`. The flag is for a comparison of the cost and the replies of a session with and
without the memory calls. In session 7c377cf6, the 22 leaf calls took 424 seconds, and the 12 policy calls took 17
seconds.

- Each update of the memory tree makes no `compress` or `merge` call. Each message of more than 512 bytes shows its
  first 512 bytes (`MemoryLine.of`), and a part above two halves shows the start of their two lines.
- `zoom` still reads the whole message. The store does not keep these lines, so a later run with the memory calls
  builds the summaries.
- The prefix summary makes no `summarize` call (`SummaryCalls.Off`, since 2026-12-09). Each turn that leaves the tail
  leaves with no summary at once, and the field memory names the references of its messages. A summary that an
  earlier run stored stays in use.
- The limits belong to the runtime, not to the configuration of a session. So the flag applies to each session of the
  host, also to a session that opens again and to the controller.
- The law `Work: with summaryCalls 0, ...` holds the behavior of the host, and the law `CLI: parse reads
  --no-memory-calls, ...` holds the limits of the flag.

**No reasoning in the summaries (2026-11-15).** `DSPY_SUMMARY_OPTIONS` was not set in three live sessions in a row
(00429ec8, 70e1947a and 7c377cf6), so the summaries reasoned. In 7c377cf6, one summary reasoned 23,455 tokens for one
line. A probe sent the recorded requests of 7c377cf6 again to the same endpoint and model:

| Option | Compress | Merge |
|---|---|---|
| None | 5.19 s, 1,474 reasoning tokens | 23.14 s, 6,654 reasoning tokens |
| `reasoning_effort` `low` | 5.37 s, 1,453 | 16.26 s, 4,588 |
| `reasoning_effort` `minimal` | 4.39 s, 1,066 | not sent |
| `reasoning_effort` `none` | 0.65 s, 0 | 0.70 s, 0 |
| `chat_template_kwargs` `{"thinking": false}` | 0.61 s, 0 | 0.67 s, 0 |

So `WorkEnv.summaryOptions` gives `{"reasoning_effort": "none"}` (`WorkEnv.NoReasoning`) to a model with native
reasoning when `DSPY_SUMMARY_OPTIONS` is not set. The level `none` is the level of the client that turns the reasoning
off (CLI_SCREEN.md, 14.6). The list of levels of the endpoint gave only `low` and `high`, but the endpoint took `none`.

- The variable wins. `DSPY_SUMMARY_OPTIONS={}` sends no option, and another object gets no effort.
- A model with no native reasoning gets no default. Another endpoint can refuse the key, and the store keeps the cut
  message of a failed summary.
- The law `Work: with native reasoning and no DSPY_SUMMARY_OPTIONS, ...` holds the rule.

**Near-markers in the summaries (2026-12-03).** In the live session de4b77a3, gpt-6-luna ended its summaries with
`[[ ## completed ##]]`, with no space before `]]`. The leaves read each reply with the chat adapter of the context, and
that adapter finds only the exact marker. So the near-marker became a part of three lines of the memory, and each later
prompt showed them. With `[[ ## line ##]]` as the header, the single-output fallback of the chat parser makes the whole
reply the line.

- Each leaf call of an update has the adapter of the context in a `MarkerAdapter` (9). Its parse reads the markers of
  the reply with the rules of `PolicyAdapter.apart` first, with the names `line` and `completed`. Then the chat adapter
  parses the reply. So a near-marker counts as the exact marker, and it is no part of the line.
- The repair is in `MemoryTree.update`, so each caller gets it: the effects of a turn, the builder (7.2) and a law
  with a chat adapter in its context. The chat adapter stays strict, as in DSPy.
- The laws `Memory tree: a summary with ... gives its line with no marker` hold the rule.

### 7.2 The builder (choice 20)

The memory tree of 7.1 builds its lines in `update`, before each policy call, so each step waits for the summary
calls. [CODE_HARNESS.md](CODE_HARNESS.md), 7.2, has another plan: "One builder runs all derivations of a log in the
background". Section 7.1 put that plan off until the steps became too slow. The live runs of 2026-11-15 show that they
are too slow now. These choices were made with the user on 2026-11-15. Choice 10 and the new order of the work were
made with the user on 2026-11-20, after the large-view test.

**The live comparison (2026-11-15).** 22 live sessions ran on `main` (`cf682a11`) with DeepSeek-V4.1-Flash-1017, half
with the summary calls and half with `--no-memory-calls`. Each question needed a fact after byte 512 of its message,
so the cut line of a session with no calls did not show the fact.

| Test | Runs | Right answers: calls, no calls | Time in the turns: calls, no calls |
|---|---|---|---|
| Two turns, a fact of the person | 4 and 4 | 4 of 4, 4 of 4 | Turn 1: 4.3 s, 2.9 s. Turn 2: 1.6 s, 1.7 s. |
| Two turns, a fact of a reply, a new host for turn 2 | 4 and 4 | 4 of 4, 4 of 4 | Turn 1: 9.3 s, 4.2 s. Turn 2: 3.9 s, 2.9 s. |
| 15 turns, 7 facts, a view with lines of levels 1 to 4 | 3 and 3 | 20 of 21, 21 of 21 | 81.5 s, 35.0 s |

- With no calls, the model read the cut text with `zoom` each time that it needed it.
- In the 15-turn sessions, the summary calls took 41 to 44 s in each session. That is more than all the policy calls,
  which took 28 to 39 s. One summary call took 0.4 to 0.8 s, but the rounds of calls run one after the other, before
  each step.
- With the calls, one of the three long sessions answered in one step from the lines of the view. The other two used
  `zoom`, as the sessions with no calls did. In the wrong answer, the model printed only the first 400 characters of a
  `zoom` text, so it did not see the sum. Then it said that it never gave a sum.
- `merge` asks for at most 400 characters, but its replies had a median of 555 to 591 bytes, and the longest had about
  1,070. So `MemoryLine.of` cut nearly each line of level 2, and each line of levels 3 to 5, at 512 bytes. The cut
  removes the end of a line, so a high line loses the newest messages of its span. For example, the line `4.0` of one
  session ended with "Team chose 9900 as zulu staging port, not in fi".
- The view of the last turn showed 4 lines above level 0. These lines and the lines under them need about 26 merges,
  but each session made 46 to 49.
- One summary line said "REPL restarted, earlier names lost", but its source said that no names were lost.

**UniiChat (2026-11-19).** UniiChat ([CODE_HARNESS.md](CODE_HARNESS.md), 2.3) has the same memory tree, but its turns
do not wait as the turns of this harness do. A read of its code (`Memory.ts`, `Server.ts`, `Agent.ts` and `Config.ts`)
gives these differences:

| Topic | UniiChat | This harness before choice 20 |
|---|---|---|
| The start of a summary | When its message goes into the log (`Memory.push`, then `pump`). The tool results of a turn go into the log during the turn, so their summaries start during the turn. | In `update`, before each policy call |
| The calls at the same time | At most 64 (`JOBS`), in the order of the messages | At most 4 (`width`), in rounds one after the other |
| What a turn waits for | At the start of a turn, the level-0 lines of the messages before the new messages (`Memory.settle`). A turn never waits for a merge. | Each step waits for each node that can build, the merges too, also nodes that the view does not show |
| The steps of a turn | One agent call. Its tool steps run inside the call, with one fixed view. | One `update` before each step |
| The size of the view | 64 to 128 KB of lines (`HIGH`) | 24 parts, about 13,000 characters |
| A merge | Only when the view passes 128 KB. A pair joins only when the line of its parent is ready, so the view never waits for a merge. | Each node that can merge gets its merge at once |
| The summary model | A cheaper model, Haiku 5.5 by default (`COMPACTOR`) | The model of the session, with no reasoning |
| A line that is too long | A new call with a note that gives its size and the cut point, at most 5 calls, and the shortest line stays. The task shows a ruler of 512 dashes. | One `shorten` call (choice 8) |
| The input of a summary | The system prompt of a turn and a view of 16 to 32 KB of its own, so the prompt cache holds most of the input. A merge can read the messages of its span in that view. | A small call with its own instructions |

- The size of the view makes the largest difference. The 15-turn sessions of the live comparison had 45 to 50
  messages. Their lines fit in about 25 KB, so UniiChat makes no merge for them. This harness made 46 to 49 merges.
  UniiChat starts to merge after about 250 to 400 messages.
- A turn of UniiChat can still wait. When a long message goes into the log at the end of a turn, and the next message
  comes at once, the next turn waits for its `compress` call.
- Choices 2 and 5 do what UniiChat does. Choice 1 goes further: a turn of this harness waits for no line, and it shows
  a stand-in. Choice 9 makes fewer merges than before, but UniiChat makes a merge only when the view is too large. The
  open points give the other ideas of UniiChat as proposals.

**The 50-turn comparison (2026-11-19).** 6 live sessions ran with DeepSeek-V4.1-Flash-1017 and with the fix of a long
turn (7, "The messages of a long turn"): 3 with the summary calls and 3 with `--no-memory-calls`. Each session had 50
turns and about 170 messages. The turns 2 to 34 gave 10 facts, with 14 points in all, and the last turn asked for all
of them.

| | Summary calls | No summary calls |
|---|---|---|
| Points | 38 of 42 (12, 12 and 14) | 37 of 42 (14, 13 and 10) |
| Time in the turns | 383.5 s | 113.7 s |
| Summary calls of a session | about 72 `compress`, 175 `merge` and 97 `shorten`, 235.7 s | none |
| Mean time of a turn, turns 1 to 10 and turns 41 to 50 | 6.4 s and 11.2 s | 2.0 s and 3.5 s |
| The last turn | 46.8 s, 10.0 steps, 12.7 `zoom` calls | 18.8 s, 9.7 steps, 8.3 `zoom` calls |

- A pilot with no summary calls, with the same build and the same task, got 9 of 14 points.
- At the start of the last turn, the memory field showed at most 1 of the 10 facts, with or without the summary calls.
  The field had 4,000 to 8,000 characters. Its oldest line covered 128 messages in 512 bytes, so it could not hold the
  facts. In each session, the model found the facts with `zoom`, and with the summary calls it made more `zoom` calls.
- Each miss came with "I can't answer" or "you never told me", not with a false value. Two of these replies said that
  the person never gave a fact, but the person did.
- Nearly each last turn used all 10 of its steps.
- About 97 summary replies of each session got a `shorten` call, but about 52 of the 175 stored lines above level 0
  were still cut at 512 bytes. So with this model, the reply of `shorten` was too long about half of the time.
- So at 50 turns too, the summary calls gave no better answers, and the turns took 3.4 times as long. The view is too
  small for its summaries to hold the facts: about 13,000 characters for 24 parts. With the 64 to 128 KB of UniiChat,
  the view would hold each of these 170 messages as its own line.

**The large-view test (2026-11-20).** 3 more live sessions ran the same 50-turn task with the same model and
`--no-memory-calls`, but with a view of 200 parts in place of 24. The budget of the input was 135,744 characters in
place of 40,000: 40,000 + `room(200)` - `room(24)`. So the open turn got the same characters as before, and only the
view changed. Two switches of a test build set these two values, and the code of `main` does not have them.

| | Summary calls, 24 parts | No summary calls, 24 parts | No summary calls, 200 parts |
|---|---|---|---|
| Points | 38 of 42 | 37 of 42 | 42 of 42 (14, 14 and 14) |
| Time in the turns | 383.5 s | 113.7 s | 97.6 s |
| Mean time of a turn, turns 1 to 10 and turns 41 to 50 | 6.4 s and 11.2 s | 2.0 s and 3.5 s | 2.1 s and 2.1 s |
| The last turn | 46.8 s, 10.0 steps, 12.7 `zoom` calls | 18.8 s, 9.7 steps, 8.3 `zoom` calls | 3.5 s, 2.0 steps, 1.3 `zoom` calls |
| Prompt tokens of the policy calls of a session | 724,339, 82% from the cache | 696,372, 80% from the cache | 1,174,755, 91% from the cache |

- A pilot with the same build got 14 of 14 points too.
- At the start of the last turn, the view had 148 to 156 parts in 46,000 to 52,000 characters. Each part was a message
  of level 0, and the view held each of the 10 facts. No message of a fact had more than 512 bytes, so
  `MemoryLine.of` cut none of them.
- In two of the three last turns, the model made no `zoom` call. It answered from the view.
- The view only gets new lines at its end, so the prompt cache held 91% of the prompt tokens. A session sent about
  105,000 tokens that were not in the cache. With the view of 24 parts, a session sent about 127,000 with the summary
  calls and about 141,000 without them.
- So at 50 turns, the size of the view decides the answers, not the summaries. A view that holds each message as its
  own line gives each fact to the model, and with no summary calls it is also the fastest of the three.
- The test has limits:
  - It used one task, with short messages, and about 150 messages. With no summary calls, a message of more than 512
    bytes keeps only its first 512 bytes in its line.
  - At more than 200 parts, `fit` joins old parts until the view has 100 parts. With no summary calls, a joined part
    keeps only the first 512 bytes of the lines of its two halves. So a longer session still needs the summaries, or
    a larger view.
  - The view of 200 parts takes about 109,000 characters of each prompt.
  - The test did not run the summary calls with the large view. Step 3 did (the next paragraph).

**The 50-turn task after step 3 (2026-11-21).** 3 more live sessions ran the same task with the same model and the code
of steps 2 and 3, with the summary calls: a view of 100,000 characters on top of the budget of 40,000, and only the
merges that the view needs. The other columns come from the two paragraphs above.

| | Summary calls, 24 parts | No summary calls, 200 parts | Summary calls, after step 3 |
|---|---|---|---|
| Points | 38 of 42 | 42 of 42 | 42 of 42 (14, 14 and 14) |
| Time in the turns | 383.5 s | 97.6 s | 145.4 s |
| Mean time of a turn, turns 1 to 10 and turns 41 to 50 | 6.4 s and 11.2 s | 2.1 s and 2.1 s | 3.0 s and 3.1 s |
| Summary calls of a session | about 72 `compress`, 175 `merge` and 97 `shorten`, 235.7 s | none | about 56 `compress`, no `merge` and 0.7 `shorten`, 28.3 s |
| The last turn | 46.8 s, 10.0 steps, 12.7 `zoom` calls | 3.5 s, 2.0 steps, 1.3 `zoom` calls | 5.2 s, 1.7 steps, 0.7 `zoom` calls |
| Prompt tokens of the policy calls of a session | 724,339, 82% from the cache | 1,174,755, 91% from the cache | 948,855, 92% from the cache |

- At the start of the last turn, the view had 152 to 163 parts of level 0, in 31,700 to 34,500 characters, and it
  held each of the 10 facts. The `compress` lines of the long cells make the view smaller than the view of the test,
  which had 46,000 to 52,000 characters.
- A session sent about 71,000 prompt tokens that were not in the cache, the fewest of the four kinds of run.
- The turns took 2.6 times less time than with the summary calls and 24 parts, but 1.5 times as long as with no
  summary calls. The `compress` calls of each step cause the difference: the step waits for them until the builder
  of step 5 comes.
- So with the large view, the summary calls give the same answers as no summary calls in these 50 turns. They make
  the view smaller, so a longer session can keep each message as a part for longer.

**The 50-turn task after step 5 (2026-11-21).** 3 more live sessions ran the same task with the summary calls and
the builder of step 5: the summary calls run in the background, and a turn never waits for them.

| | Summary calls, after step 3 | Summary calls, after step 5 | No summary calls, 200 parts |
|---|---|---|---|
| Points | 42 of 42 | 42 of 42 (14, 14 and 14) | 42 of 42 |
| Time in the turns | 145.4 s | 127.3 s | 97.6 s |
| Mean time of a turn, turns 1 to 10 and turns 41 to 50 | 3.0 s and 3.1 s | 2.4 s and 2.4 s | 2.1 s and 2.1 s |
| Summary calls of a session, and their time | about 56 `compress`, 28.3 s, in the turns | about 59 `compress` and 0.7 `shorten`, 43.0 s, in the background | none |
| Time of the policy calls | 108.4 s | 119.2 s | 89.5 s |
| The last turn | 5.2 s, 1.7 steps, 0.7 `zoom` calls | 2.5 s, 1.3 steps, 0.3 `zoom` calls | 3.5 s, 2.0 steps, 1.3 `zoom` calls |

- The turns took 12% less time than after step 3, because no step waits for a summary call.
- The policy calls took 11 s more. A summary call that runs goes on when a policy call starts, and both share the
  endpoint. The gate stops only the start of a new summary call.
- The script sends the next message right after a turn, so the builder runs during the next turn. With the time of
  a person between the messages, the builder has the time between the turns (the next paragraph).

**The 50-turn task after step 6 (2026-11-21).** 3 more live sessions ran the same task with the same model, with the
summary calls, the builder of step 5 and the stop fix of 10.3. The script had the line `/wait 5` of the CLI between the
messages. In the script mode, this line waits for the end of the turn, then 5 s. A person needs more time to write a
message, so 5 s is a low value. The other columns come from the paragraphs above.

| | Summary calls, after step 5, no wait | Summary calls, a wait of 5 s | No summary calls, 200 parts |
|---|---|---|---|
| Points | 42 of 42 | 42 of 42 (14, 14 and 14) | 42 of 42 |
| Time in the turns | 127.3 s | 105.5 s | 97.6 s |
| Mean time of a turn, turns 1 to 10 and turns 41 to 50 | 2.4 s and 2.4 s | 2.3 s and 2.2 s | 2.1 s and 2.1 s |
| Time of the policy calls | 119.2 s | 97.2 s | 89.5 s |
| Summary calls of a session, and their time | about 60 `compress` and `shorten` calls, 43.0 s | about 42 `compress`, 22.9 s | none |
| Summary calls that ran during a policy call | 59 of 60 | 11 of 42 | none |
| Stand-ins in the memory field at the start of a turn | 44.7 parts in 36 of 50 turns | none | no summary lines |
| The last turn | 2.5 s, 1.3 steps, 0.3 `zoom` calls | 2.5 s, 1.0 steps, no `zoom` call | 3.5 s, 2.0 steps, 1.3 `zoom` calls |
| Prompt tokens of the policy calls of a session | 1,014,014, 89% from the cache | 1,035,293, 94% from the cache | 1,174,755, 91% from the cache |

- A stand-in is a part of the memory field whose stored line has a build number above the `DerivedRead` of the turn.
  With the wait, no turn read a stand-in.
- After the end of a turn, the builder ended its calls in 0.30 s on average, and in at most 1.24 s. So the wait of 5 s
  was more than enough with this model.
- The turns took 17% less time than with no wait, and 8% more than with no summary calls. 11 summary calls of each
  session still ran during a policy call: they started during a cell, and they went on into the next policy call. The
  gate stops only the start of a call.
- The number of `compress` calls changes with the cells that the model writes: 35 to 64 in one session. Each call
  gave one stored line, apart from the last call of each session. That call started at the end of the last turn, and
  the close of the session cut it 0.2 s later, because the script ends after the last turn.
- A session sent about 64,000 prompt tokens that were not in the cache, against about 110,000 with no wait. The likely
  cause: a stand-in changes when its line comes in a later turn, so the cache cannot hold the part of the prompt after
  it. With no stand-in, the view only gets new parts at its end.
- So with the time of a person between the messages, the builder gives the lines of the summaries to each turn, and
  the turns are nearly as fast as with no summary calls.
- The longest turns had 5 steps, so these runs do not show a turn with many short steps (open points).

**The words.** The user calls these folds projections, as the read models of event sourcing
([CODE_HARNESS.md](CODE_HARNESS.md), 8.2). In this code, `Projection` is the input of one step, and `project` makes it.
So this section uses the word derivation, as [CODE_HARNESS.md](CODE_HARNESS.md), 7.2, does. Section 3 has the three
new words:

- A **derivation** is a fold of the journal that makes derived data, and it can call the model. The memory tree is the
  first derivation. The graph of phase 10 is the next one, and later derivations can extract other data, with or
  without an ontology.
- The **builder** of a session is the thread that runs its derivations in the background.
- A **build number** is the number of one write of a derivation to its store. The numbers of a store only go up.

**The choices.**

1. **A turn never waits for a derivation.** At the first step of a turn, the strategy reads the lines that the store
   has. Each node with no line gets the line of its source as a stand-in, as with a spent budget (7.1). So a
   derivation that is behind gives a worse view for a short time, but it never stops a turn. The live runs show that
   the model reads a cut line with `zoom`. This choice replaces the rule of [CODE_HARNESS.md](CODE_HARNESS.md), 6.5: "A
   turn must wait for the nodes that it needs."
2. **The view stays the same for the whole turn.** The strategy runs `update` one time, at the first step of the turn,
   and the later steps of the turn use that derived data. A line that the builder stores during the turn comes to the
   view in the next turn. So the memory field of the prompt does not change during a turn, and the prompt cache keeps
   it.
   - Step 4 built this rule on 2026-11-21 (`HarnessEffects.derivedFor`). Until the builder comes, the update of the
     first step still makes the summary calls. So a long cell output gets its line at the first step of the next turn,
     and the cell output of the last turn of a host gets it in the next host.
3. **Each turn records what it read.** Before the first policy call of a turn, the harness commits
   `DerivedRead(derivation, build)` for each derivation that the strategy reads. `build` is the newest build number of
   the store at that time, and `update` reads only the lines up to it. A later read up to the same number gives the
   same lines. So `project` still depends only on the journal and the derived data, and a replay or the inspector can
   make the same prompt again. The fold of the state ignores the entry. The window strategy reads no derivation, so its
   turns have no such entry.
   - Step 4 built this rule on 2026-11-21. The kernel accepts a `DerivedRead` only during a policy call, after its
     `StepStarted`. `ContextStrategy.reads` gives the derivations and their newest build numbers, and the memory tree
     gives `DerivationName.Memory`. In step 4 the update still writes lines, so the effects commit the read after the
     update, with the newest number after its writes. `MemoryTree.withLeaves(upTo = n)` reads only the lines up to
     `n`, so a replay of a `DerivedRead` reads the same lines.
   - Since the review of 2026-12-09 (finding 6), the effects commit the reads when the request of the update goes
     out, and not in the update. After an overflow error, the update of the call again leaves no read when its request
     is not smaller and does not go out (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
   - A policy exchange of the first step of a turn starts after the `DerivedRead`, so its `after` is the seq of the
     `DerivedRead` (law L7 of [OBSERVABILITY.md](OBSERVABILITY.md)). The inspector shows the read as a part of the step.
   - A step can also hold a `PromptRecorded` before its `Acted` (2026-11-29, [PROMPT_PARTS.md](PROMPT_PARTS.md), 4.3):
     the text and the labeled parts of the task of its policy call. The effects commit it at the first policy call of
     an activation, and again when the task changes. The fold ignores it, and the kernel accepts it only during a
     policy call, as a `DerivedRead`. Then the `after` of the policy exchange is the seq of the last of these records.
   - A step of a work session can also hold an `Overflowed` (the live check of 2026-12-09): the record of an overflow
     error of its policy call, after the reads of the refused request and before the reads of the call again
     (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). The fold ignores it, and the kernel accepts it only during a policy call.
4. **The policy call comes first.** The summary calls and the policy calls go to the same endpoint. The builder runs at
   most `HarnessLimits.batch` leaf calls at the same time. It starts no new leaf call while a policy call of its session
   waits for its reply, and the calls that already run go on to their end.
5. **The builder lives as long as the activation.** The host starts the builder after the open of a session, on a
   virtual thread, as the writer. The builder starts with the whole journal. The store keys each line by its source
   texts (`LineKey`), so a reopen makes no new call for a line that the store has. After each commit, the writer wakes
   the builder (`onCommit`). The close of the activation stops the builder and its leaf calls, and the store keeps the
   lines of the rounds that ended. A stop of a turn does not stop the builder, because no turn waits for it.
   - Step 5 built choices 1 and 4 to 7 on 2026-11-21. `Builder` is a virtual thread for each activation, and
     `Activation.committed` wakes it after each commit of the writer. `MemoryBuilder` holds a memory tree with the
     leaves, and the turn gets a tree that only reads (`MemoryTree.withLeaves(readOnly = true)`): it makes no LM call,
     it gives a stand-in to each needed node with no line, and it takes the stand-ins out at each update. Both trees
     share the store. `PolicyGate` marks the policy calls, and `GatedRunner` makes each summary call wait at the gate.
     The summary calls have a runner of their own, so a stop of a turn does not cut them.
   - The host makes an activation at the first turn after an open, not at the open. So the builder starts at that
     first turn, and a reopen with no new message starts no builder.
   - The update of a turn writes no line, so it reads up to the newest build number at its start, and the
     `DerivedRead` gives that number.
6. **The budget stays for each turn.** `HarnessLimits.summaryCalls` is now the most leaf calls that the builder makes
   for each turn of the journal. When the budget is spent, the builder waits for the next `TurnStarted`. With
   `--no-memory-calls`, the limit is 0, so the host starts no builder, and each line is a stand-in, as before. The
   prefix summary then has no calls at all (`SummaryCalls.Off`), so its turns leave with no summary at once.
7. **`zoom` reads the newest lines.** A cell gets the newest memory of the builder, not the memory of the first step of
   its turn. The output of the cell goes to the journal in `Observed`, so a replay keeps what `zoom` gave. With no
   builder, `zoom` reads the derived data of the turn, as before.
8. **A leaf line keeps its limit.** A reply of `compress` or `merge` of more than 512 bytes of UTF-8 gets one more call
   to a third leaf, `shorten`, with the long reply as its input. The call spends one call of the budget. When the reply
   of `shorten` is also too long, `MemoryLine.of` cuts it, as before. The instructions of `compress` and `merge` keep
   their limit of 400 characters. A spent budget or a stop before the reply of `shorten` gives a stand-in, so a later
   update makes both calls again. A failed `shorten` call gives the cut of the first reply, and the store keeps it, as
   a failed leaf gives the line of its source. The progress of a client counts a node with its `shorten` call as one
   summary.
9. **The builder makes only the merges that a view needs.** The builder makes a line above level 0 only for a part of
   the newest view, or for a node under such a part. The newest view is `View.advance(View.empty, m, viewChars, n)`
   for the `n` messages of the journal, with a stand-in for each node that has no line. Each message of more than 512
   bytes gets its `compress` line, because each message is under a part. A `zoom` into a part reads the lines of its
   halves, and these are under the part, so they have lines too. In the 15-turn sessions, this rule makes about 26
   merges in place of 46 to 49. With the large view of choice 10, these sessions make no merge. Until the builder
   comes, `update` keeps the same rule.
   - Step 3 built this rule in `update` on 2026-11-21. The newest view is the view of `Memory.planned`: the memory
     with a line of no text for each node that has no line. The size of a part (`ViewLimit.lineChars`) reads only the
     messages, so the newest view, and the nodes that it needs (`View.needed`), are known before the summary calls.
   - A root of the tree can now have no line. So the error of a `zoom` names the parts of the view and the range
     `0.0` to `0.n` of the messages, which always zoom, in place of the roots.
10. **The view has a large limit in characters.** The view gets a limit in characters, `HarnessLimits.viewChars`, in
    place of its number of parts, `high`. The default is 100,000 characters. When the lines of the view take more than
    the limit, `View.fit` joins the oldest pairs, until the lines take at most half of the limit or no pair can join.
    This is the rule of now, with characters in place of parts.
    - The view has its own room, `MemoryTree.room(viewChars)`, on top of the budget of the input. The budget stays
      40,000 characters, and the open turn gets all of it, in place of about 27,000. `ContextStrategy.maxSize` gives
      the largest projection of a strategy, and the footer of the CLI shows it as the budget.
    - The user chose this on 2026-11-20. With one budget of 127,000 for the view and the open turn, the window
      strategy of the programs got 127,000 too, and the memory benchmark of phase 8 (`MemoryTaskLaws`) kept its far
      facts in the window. Now the window strategy does not change.
    - The size of a part is an upper bound of its line, with its reference and its newline. A message of 512 bytes
      or less is its own line, so it counts its characters, and each other part counts 512. In step 2 the size was the
      length of the line, so the view depended on the summaries, and each update made the view again. Step 3 needs a
      view that does not depend on them (choice 9). The bound also keeps the text of the view in its limit.
    - The limit counts characters, as the budget of the input does. UniiChat counts bytes. For text in English, the
      two counts are nearly the same.
    - The view of 200 parts of the large-view test reserved about 109,000 characters, and its lines took 46,000 to
      52,000. UniiChat uses 64 to 128 KB.
    - With this limit, each message of the 15-turn and 50-turn tasks stays a part of level 0, and these sessions make
      no merge. With choice 9, a session makes a merge only after its view passes the limit. A message of more than
      512 bytes still gets its `compress` line.
    - This choice needs no builder, so it comes first in the order of the work.

**The flow of a turn.**

1. The worker commits `TurnStarted` and `StepStarted(0)`.
2. The effects read the newest build number of each derivation, commit one `DerivedRead` for each, and run `update` up
   to these numbers. `update` makes no LM call.
3. `project` makes the input. The builder starts no leaf call until the policy call has its reply.
4. The later steps of the turn use the derived data of step 2.
5. Each commit wakes the builder. It builds the nodes that the newest journal needs, between the policy calls and
   after the turn, and it writes each round to the store with a new build number.

**The parts of the plan.** These names are proposals for the skeleton:

| Part | Types and functions | Laws |
|---|---|---|
| The limit of a line | the leaf `shorten`, `ShortenInput`, `MemoryTree.shortenInstructions` | `Memory tree:` |
| The large view | `HarnessLimits.viewChars`, `ViewLimit`, `View.fit` and `View.advance` with a limit in characters, `View.line` and `ViewLimit.lineChars`, `MemoryTree.room`, and `ContextStrategy.maxSize` | `Memory:`, `Memory tree:`, `Work:` |
| The merges that a view needs | `View.needed`: the parts of the newest view and the nodes under them. `Memory.planned` gives the newest view, `MemoryLine.fits` the short messages, and the errors of `zoom` name the parts of the view. `update` uses them first, and `MemoryBuilder` later. | `Memory:`, `Memory tree:` |
| The store | `LineStore.get(key, upTo)`, `LineStore.newest`, `putAll` that gives the build number of the write, the column `build` of the table `memory`, with 0 for a line of an older file | `Memory tree:`, `File:` |
| The read of a turn | `Entry.DerivedRead`, the last case of `Entry`, and one `update` for each turn in `HarnessEffects` | `Decide:`, `Memory tree:`, `Work:` |
| The builder | `DerivationName`, `BuiltDerivation` with `build` and `newest`, `MemoryBuilder`, `Builder`, `PolicyGate` and `GatedRunner`, the tree of a turn that only reads, and the wake in `Activation.committed` | `Builder:`, `Gate:`, `Memory builder:`, `Work:` |

`Derivation.update` of section 7 can call `Predict` leaves. After this choice, `update` makes no LM call, and
`BuiltDerivation.build` makes them. The builder has the `RuntimeContext` of the activation, so its calls go to the
exchange file as before, and it reports its summaries through `MemoryProgress`, so the footer of the CLI shows them,
also between turns.

**The laws.** Each law fails first, and then the code comes:

- `Memory tree:` a reply of `compress` or `merge` of more than 512 bytes gets one `shorten` call, and the store keeps
  the line of `shorten`. A reply of `shorten` of more than 512 bytes gets the cut of `MemoryLine.of`.
- `Memory tree:` `update` makes no LM call.
- `Memory tree:` `update` up to a build number gives the same view after later writes to the store.
- `Memory tree:` a line that the builder stores during a turn does not change the memory field of a later step of that
  turn.
- `Memory tree:` when a pair can join, `View.fit` gives a view whose lines take at most `viewChars` characters. A view
  whose lines take at most `viewChars` characters stays the same.
- `Memory tree:` the open turn of a projection gets the whole budget of the input, and the field memory takes at most
  `MemoryTree.room(viewChars)` characters on top of it.
- `Memory tree:` with the default limit, a journal of the shape of the 50-turn sessions gives a view with each message
  as a part of level 0.
- `Memory tree:` after an update with stand-ins, the next update with a budget gives the view of an update with no
  stand-in.
- `Memory tree:` `update`, and later the builder, makes a merge only for a part of the newest view or a node under one.
  A journal of the shape of the 15-turn sessions with a small view makes fewer merges than the whole tree, and the
  count of the leaf calls has only them. With the default limit, the journal of the 50-turn shape makes no merge.
- `Memory:` `ViewLimit.lineChars` is at least the characters of a line and its newline, exact for a message of 512
  bytes or less, and it reads only the messages. `View.needed` gives each part of a view and each node under it.
- `Memory tree:` a summary does not change the view, and each message of the open turn gets its line.
- `Memory tree:` the error of a `zoom` names the parts of the view and the messages, and each of them zooms.
- `Decide:` `DerivedRead` changes no part of the state.
- `Work:` a policy call does not wait for a leaf call. A fake model holds each summary reply until the law frees it, and
  the turn ends first.
- `Work:` each turn of a session with the memory tree has one `DerivedRead` before its first `Acted`, with the newest
  build number of the store.
- `Work:` the builder starts no leaf call while a policy call waits for its reply.
- `Work:` the builder makes at most `summaryCalls` leaf calls for each turn, and with `summaryCalls` 0 no builder
  starts.
- `Work:` the close of a session stops the leaf calls of the builder, and the store keeps the lines of the rounds that
  ended. A reopen makes no leaf call for a line that the store has.
- `Memory builder:` a build stores the lines that the view needs, and `zoom` reads the newest memory of the builder.
  A tree that only reads makes no LM call, and it reads the lines that the builder stored.
- `Builder:` a build runs at the start, many wakes during a build give one more build, and the close stops the calls
  and the builds. `Gate:` a summary call waits while a policy call runs, and a closed gate never waits.
- `File:` a session file from before the column `build` opens, and its lines have the build number 0.

**The mutants.** Each one must die: a `fit` that joins a view under its limit, a `fit` that counts parts in place of
characters, a `project` that takes the room of the view from the budget of the open turn, an `update` that makes each
ready merge, a count of the leaf calls with each ready merge, a size that reads the built line, a `needed` with no
nodes under its parts, a view that joins only the nodes that have a line, a `needed` from the view of the last reply,
an error of `zoom` that names the roots, an `update` at each step, a first step with no `DerivedRead`, a read with the
build number 0, a `DerivedRead` with no open policy call, a fold that a `DerivedRead` changes, a store that reads the
lines of later builds, a store that numbers a write with no new line, a file with no column `build` after its open, a
file that numbers each write 1, a tree of a turn that keeps its stand-ins, a `zoom` that does not read the memory
of the builder, a build that does not clear its wake, a writer that does not wake the builder, a turn that waits for
the builder, a read with no limit of build number, a builder
that does not wait for the policy call, a builder that makes each ready merge, a long reply with no `shorten` call, a
`shorten` call that spends no budget, and a close that does not stop the builder.

**The order of the work.** Each step ends with all laws green. The user chose this order on 2026-11-20, after the
large-view test. Before, the builder came first, and the merges that a view needs came last.

1. The limit of a line: `shorten` and its laws. A law fails first, and then a subagent makes the fix. Done on
   2026-11-18.
2. The large view (choice 10): `viewChars`, the limit in characters of `View.fit`, and the room of the view on top of
   the budget of the input. The leaf calls do not change. Done on 2026-11-20, with 11 new or changed mutants killed.
3. The merges that a view needs (choice 9), first in `update`. Then the 50-turn task runs again live, with the summary
   calls and the large view, because the large-view test ran with no summary calls. Done on 2026-11-21, with 8 new
   mutants killed: the 3 live sessions got 42 of 42 points with no merge ("The 50-turn task after step 3").
4. The build numbers of the store, `DerivedRead`, and one `update` for each turn. In this step, `update` still makes
   the leaf calls, at the first step of the turn only. Done on 2026-11-21, with 12 new mutants killed in the kernel,
   the harness and the host. A live 50-turn session with the summary calls got 14 of 14 points in 130.0 s, with 45
   `compress` calls and 50 `DerivedRead` entries for its 50 turns. The last read had the newest build number of the
   store, 30.
5. The builder. The leaf calls move to `MemoryBuilder` on the thread of the builder, with the gate and the budget, and
   `update` makes no LM call. `MemoryBuilder` keeps the rule of step 3. Done on 2026-11-21, with 11 new mutants
   killed in the harness and the host. The 3 live sessions got 42 of 42 points in 127.3 s ("The 50-turn task after
   step 5").
6. The live comparison of this section again, with the same tasks, so that the numbers can be compared. Done on
   2026-11-21 with the 50-turn task and a wait of 5 s between the messages: the 3 live sessions got 42 of 42 points in
   105.5 s, and no turn read a stand-in ("The 50-turn task after step 6").

**Open points.**

- The comparisons of 15 and 50 turns did not show that the summaries give better answers. The large-view test of
  2026-11-20 showed that the size of the view is the change that helps.
- These ideas come from UniiChat. Choice 10 takes the first one, with a limit in characters. Choices 9 and 10 together
  give the third one. The others are proposals, not choices:
  - A view that counts bytes, with a much larger limit. With a limit near that of UniiChat, the sessions of the live
    comparison make no merge. The budget of the input must grow too. This change does not need the builder.
  - A cheaper model for the summaries. Section 7.1 says that it comes later.
  - A merge only when the view passes its limit.
  - New calls with the cut point in place of `shorten`, and a ruler in the task.
  - A summary input with the system prompt and a view, so the prompt cache holds most of it, and a merge reads more
    detail.
- Fixed on 2026-11-21: the law "Work: a stop during a long exec ends the command and its process" failed under load,
  also before the builder. The cause was in the stop path, apart from choice 20: a second interrupt of the cell thread
  cut the stop of the wrapper of the `exec` (10.3). The builds after each commit add load, so the failure came more
  often after step 5.
- The gate can hold the builder for a long time in a turn with many short steps. In the live comparison of step 6,
  the longest turns had 5 steps, and the builder ended at most 1.24 s after the end of a turn. A task with long turns
  of many steps can still show it.
- A summary call that runs goes on when a policy call starts. In step 6, 11 of about 42 summary calls of a session ran
  during a policy call, and the policy calls took 8% more time than with no summary calls.
- The controller has the memory tree too, so it gets the builder too.
- The graph of phase 10 is the second derivation. Its extraction runs at the end of each turn on the same builder, and
  phase 10 gives its read functions for a cell.

### 7.3 The tail (choice 22)

The memory tree of 7.1 and 7.2 shows each turn that ended as lines of at most 512 bytes. So the turn after a long
output sees only the start of that output. These choices were made with the user on 2026-12-05, after the research of
[CODE_HARNESS_CONTEXT.md](CODE_HARNESS_CONTEXT.md), whose section 8 has the plan. This section is step 1 of that plan.

**The live session 3e49e531 (2026-12-03).** A cell printed the model catalog: 104 model IDs in 3,397 characters,
under three headings. The person then asked a question about the list. The next turn showed the output as one line of
512 bytes, so the model did not see most of the IDs. The summary calls do not help in this case: a line cannot hold
104 IDs. The large-view test of 7.2 gave the same result: the size of the view decided the answers, and the summary
calls did not.

**The eight harnesses.** [CODE_HARNESS_CONTEXT.md](CODE_HARNESS_CONTEXT.md) compares the context rules of eight
harnesses. Each of them keeps the newest messages word for word, and it makes a summary only when the context is
nearly full. This harness made a line of each message at once.

**The three choices.**

| Question | Choice |
|---|---|
| Where does the full text of a turn that ended go? | In the history, as the messages that the turn had while it was open. |
| When does a turn get its summary lines? | When it leaves the full text, and not before. |
| How large is a request? | At most 100,000 tokens, and a change brings the full text down to 50% of its limit. |

**The rules.**

1. **The tail.** The tail is the newest turns that ended. The history of a step holds the full messages of the tail,
   oldest first, and then the steps of the open turn. The field memory holds only the turns before the tail.
2. **The messages of a turn.** A turn of the tail has one message for each step that acted: the same message that the
   history had while the turn was open (`Window.turnMessages`). So a turn that ends adds messages at the end of the
   history, and it changes no earlier message. The provider keeps its prompt cache up to the new messages.
3. **The closing message.** A turn that ended with a reply ends with the message of its last step, which has the
   reply as its text. Each other turn gets a closing message. Its observation holds the output of the last cell, and
   the messages of a last step that did not act. Its text is the report of the outcome (`TurnOutcome.report`).
4. **The limit.** The full messages of the tail take at most `TailLimit.chars` characters. `HarnessLimits.tail` gives
   the limit from the new limit `contextTokens` (100,000 by default) and the context window of the model:

   | Part | Default |
   |---|---|
   | The tokens of a request: `contextTokens`, or the window minus 16,384 tokens for a reply, if that is less | 100,000 |
   | The characters of these tokens, at 4 characters for each token, the start of a work session | 400,000 |
   | Minus the open turn (`budget`) | 40,000 |
   | Minus the room of the field memory of the memory tree (`MemoryTree.room(viewChars)`) | 100,117 |
   | Minus the fixed parts: the instructions, the task with its project files, the API reference | 56,000 |
   | The limit of the tail | 203,883 |

   The harness counts characters, as before. The recorded summary requests of 2026-12 had 3.1 to 3.8 characters for each
   prompt token, so 3 keeps a request below its limit of tokens. Since 2026-12-08 a work session uses the value of its
   last policy call in place of 3 (`TokenEstimate`, from 1 to 4). Since the live check of 2026-12-09, that value is the
   characters of the text of each message of the request for each prompt token (`RequestSize`). That check also measured
   the fixed parts of a request: 28,270 to 51,742 characters, so `FixedChars` became 54,000 (it was 30,000). With
   `llmQueryImages` and `httpDownload` (choices 24 and 25), the most was 54,320 characters in the Open mode, so
   `FixedChars` is 56,000 since 2026-12-10. The value
   applies at the end of a turn, before the builder wakes, and only when it changes by more than 10 % (2026-12-09).
   Since the review of 2026-12-09 the value belongs to the model and to the session (`SessionEstimate`): the table
   `estimate` of the session file keeps it (`FileEstimates`), so a reopen gets the tail of the activation before, and
   the window or the part of an overflow error stays after the next pin (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8).
   Only a work session reads the estimate (`OverflowRule.Learn`). A program call and a child use the window with no
   tail, so an overflow gives the error at once (`OverflowRule.NoRetry`). Since 2026-12-10 a work session starts at 4
   characters for each token (`TokenEstimate.Start`). An overflow error with counts also teaches the ratio of the
   refused request. A caller with no estimate keeps 3, the default of `HarnessLimits.tail`. It cannot repair a value
   that is too high (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8). The room of the field memory comes from the
   strategy: `PrefixSummary.room(summaryChars)` for the prefix summary, and none for the window. At the start value, a
   model with a window of 64,913 tokens or less gets no tail (81,089 at 3 characters for each token). The window comes from the provider files (`ModelResolver.window`): the
   `window` of the model entry, else the window of the listed model. A session with limits of its own (the session
   settings of the configuration pages) gets its tail from those limits: a larger budget or a larger view gives a
   smaller tail.
5. **The start of the tail.** `Tail.start` gives the first turn of the tail from the sizes of the turns:
   - While the tail and the new turn take at most the limit, the start stays.
   - Else the oldest turns leave the tail until it takes at most the target, which is half of the limit. The fewest
     turns leave.
   - The newest turn stays when it fits the limit alone, also when it is more than the target.

   So the start moves seldom. With the default limit and turns of 5,000 characters, the start moves one time in
   about 14 turns. Between two moves, the field memory does not change.
6. **The view.** With a tail, the view ends at the reply of the turn before the tail (`MemoryTree.viewEnd`). The view
   never goes back: after a larger limit, the tail starts at the end of the view.
7. **The lines.** With a tail, an update builds only the lines that the view needs. So a turn gets its `compress` and
   `merge` calls when it leaves the tail. The builder of 7.2 has the same limit as the turn tree, so it makes the
   lines of the same view, in the background.
8. **`zoom`.** `zoom("0.i")` reads the message `i` of the memory log, also for a message of a turn of the tail.
9. **No tail.** A limit of no characters gives no tail. Then each rule of 7.1 and 7.2 holds as before: each turn that
   ended is a part of the view, and the builder makes the lines of each new message. `contextTokens = 0` gives this.
10. **The journal.** The choice changes no entry and no rule of the kernel. The tail is a function of the journal, the
    limits and the window of the model at the time of an update.

**The texts for the model.** Two field descriptions and the header of the field memory changed, so they are true with
a tail and with no tail. Since 2026-12-08 the descriptions are true for each strategy:

- `memory`: "What the context strategy keeps of the turns before the history: lines or a summary, with references, or
  empty. Its first line tells its form. zoom(ref) reads a part, and search(words) finds a message."
- `history`: "The steps before this one, oldest first: earlier turns, then this turn. The newest earlier turns are
  complete while they fit. A note can take the place of a part that was left out, and the note tells how to read it."
- The header: "The memory of the older turns of this session, oldest first. Each line is [ref] summary. Read a part
  with zoom(ref)."

**The laws.** `TailLaws` has 19 laws: the fold of `Tail.start`, the full messages of a turn, and the memory tree with
a tail. One of them is the case of session 3e49e531: the long output is whole in the next turn, with no summary call.
`WorkLaws` and `ModelResolverLaws` have 4 laws of a work session with a tail. 25 new mutants in the harness and 6 in
the host break one rule each, and the laws kill all of them. 5 older mutants of the harness have the new text of the
code, and the laws kill them as before. 12 laws of the builder and of the lines in the host now
run with no tail, because they need a line for each new message.

**The live check (2026-12-05).** Acceptance case 1 of [CODE_HARNESS_CONTEXT.md](CODE_HARNESS_CONTEXT.md), 8.3, ran 5
times with `openai/gpt-6.1-terra` at low reasoning effort. Each run used a copy of the journal of session 3e49e531
through entry 53, with an empty folder as its scope, and asked for five IDs from the middle of the list. Each of the
5 runs passed: the first policy request held all 104 IDs, the answer was right, and the turn had one policy call, no
cell, no summary call and no `zoom` call. A turn used 11,883 prompt tokens, and took 3.2 to 4.6 seconds. One more
run after the merge with the session settings (`8640fdaa`) gave the same result.

**Open points.**

- The room of the view stays 100,000 characters, also while the view is small. A tail that takes the free room of
  the view can hold more turns.
- The count is in characters, with a factor from the usage of the last policy call (`TokenEstimate`, 2026-12-08).
- A turn of more than the limit is not in the tail, so the next turn sees it only as lines.
- The cut of a long reply in the history has the note of a cut value, which tells the model to print a smaller part.
  That note does not fit a reply.
- The flag `--context-tokens N` and the limit `contextTokens` of the configuration pages are built (2026-12-08). A
  person can also set a smaller `window` in the model entry of a provider file.
- Step 2 of the plan is built (2026-12-08): before a turn leaves the tail, the old outputs of the tail take a short
  form with a `zoom` reference, with no model call (`Tail.fold`, `Window.outputNote`;
  [CODE_HARNESS_CONTEXT.md](CODE_HARNESS_CONTEXT.md), 8.4). Step 3 is built (2026-12-08): `StrategyName.PrefixSummary`
  keeps the same tail and one summary of the turns that leave it (`PrefixSummary`). Since 2026-12-09 the chain of its
  summaries never goes back. The table `chain` of the session file links each move that has a summary, and an update
  follows these links before the moves of the limit of now. Each step of a turn projects with the limit of the update
  of the turn. Also since 2026-12-09, each move has one outcome of a closed enum (`PrefixSummary.Outcome`). After
  `PrefixSummary.MaxFailedCalls` failed calls for one input in one activation, the turns of the move leave with no
  summary (`FailedCalls`). A stop and a spent budget are no failure. The field memory merges adjacent ranges with no
  summary, and its notes take at most `PrefixSummary.NotesChars` ([CODE_HARNESS_CONTEXT.md](CODE_HARNESS_CONTEXT.md),
  8.4). Step 4 is built (2026-12-08): `search(query)` finds the messages of the session by their words
  (`MemorySearch`).

## 8. Sessions

### 8.1 One kernel, four configurations

```scala
final case class SessionConfig(
    kind    : TurnKind,          // Chat or Program
    steps   : Int,
    mode    : Mode,
    ceiling : Mode,              // the most that a session started from here can get
    strategy: StrategyName,
    scope   : Scope,
    owner   : Owner,             // the user, an optimizer, a session (`start`) or a cell (`rlm`)
    guard   : Guard,             // the rules of 5.5
    preamble: String,            // the types, `submit` and the input fields of this session (5.1)
    model   : ModelChoice,
    goal    : Option[String],
    env     : Set[String],       // more names of variables for a command (5.6)
    host    : Option[HostFacts] = None // the limits and the sandbox of this activation
)
```

`Activated` holds this value, so a journal keeps it for good, and it must hold no secret (5.6). The host puts the
facts of the runtime of each open in `host`: the limits of the harness (`Limits`, for example the time and the
guest API calls of a cell) and the sandbox (`SandboxFacts`: the backend, the hosts, the closed paths and names, and
the variables of a command). A reopen gets the facts of its own runtime, not the facts of the journal. So the
journal shows what acted on each turn, and `/config` and the inspector show the same facts. The fields of the facts
have no default values, because the JSON codec leaves out a field with its default value, and a later default
would then change an old record. A journal of an older host has no facts. The kernel reads one fact: the limit
of the unattended turns (`Limits.unattendedTurns`, 8.7). Since the review of 2026-12-09 (finding 7), the facts also
hold the tokens of a request (`Limits.contextTokens`), and the activation of a work session reads each runtime limit
from the facts (`RuntimeLimit.activated`). A journal of an older host has no such field, and it decodes with none:
then the activation keeps the tokens of its runtime, and `/config` says that the facts do not hold them. The entry before an
`Activated` says why the session came alive: nothing for a start, `Ended` for a reopen, and `TurnEnded(Crashed)` for a
return after a crash in a turn. A crash with no open turn and a change of mode look alike, apart from the new
configuration. Neither one cut any work.

[PROVIDERS.md](PROVIDERS.md) gives the plan for `model`: a provider and a model id, with no key (2026-12-03).

| Session | Mode | Strategy | Scope | Lifetime | Started by |
|---|---|---|---|---|---|
| Controller | Controller | Memory tree | The home of the user | Never ends | The harness, one for each user |
| Work session | Full or local | The choice of the user | A directory, a worktree or a scratch directory | Until the user closes it | The user or `start` |
| Child | At most the mode of the parent, and closed | Window | The scope of the parent, or a fork | Until `submit` | `rlm(...)` |
| Rollout | Local, and closed | Window | A workspace fork | One task | An optimizer |

### 8.2 The operations

| Function | Needs | Meaning |
|---|---|---|
| `rlm[A: Data](task, inputs): A` | `Children^` | Runs a child inside the cell and gives its value. It is one effect of the parent, and the child has its own journal. A child that ends with no `submit` makes the call fail (5.1). |
| `rlmBatched[A: Data](tasks): Vector[Either[String, A]]` | `Children^` | Runs several children at the same time inside the cell. Each task has its inputs, as the inputs of `rlm`. It gives one result for each task, in the order of the tasks: `Right` with the value of the child, or `Left` with the error of a child that failed. It is one effect of the parent, and each child has its own journal. |
| `start(goal, scope, strategy): SessionRef` | `Sessions^` | Starts a session in the background. Its report comes back as an `Input` with `Source.Child`, and this starts a turn (8.6). |
| `tell(session, message): Delivery` | `Sessions^` | `Send` to that session, with `Source.Controller` or `Source.Child`. It returns after the receiver commits (8.6). It gives `WaitsForPerson(turns, limit)` when the message waits for the person of the receiver (8.7), else `InTurn`. |
| `observe(session, question): String` | `Sessions`, `Llm^` | A read-only `rlm` with the journal of that session as an input. It changes nothing in that session. |
| `zoom(session, ref): String` | `Sessions` | Reads a part of a journal. |
| `search(session, query): String` | `Sessions` | Finds the messages of a journal that hold each word of the query (2026-12-08). |
| `list(): Vector[SessionCard]` | `Sessions` | The cards of the sessions. The catalog gives the deterministic part (10.2). |

**The reserve** (step 2 of the RLM plan, 2026-12-07, a proposal for the review). `rlm` shares the budget of the
parent, and the queries take from it too. Before this step, a batch of children could spend the whole budget, and the
next policy call of the top session then ended the turn `Failed`, so the person got no answer. Now the top session
keeps the calls of its next steps. After each of its policy calls, it keeps the number of steps that it can still make
(`Budget.keep`): a chat turn has one more step after its limit, which only answers (4.3). A query, a policy call of a
child and a probe spend only the calls that are not kept (`Budget.spendShared`). So the cell of a child that finds no
call fails, and the top session still tells the person what happened. A batch call checks first:
`llmQueryBatched` and `rlmBatched` with more items than the shared calls that are left fail before their first call,
and the error gives the number that is left. A batch that failed in its middle spent its calls for nothing. Since
2026-12-08, the status of each step of the top session names the shared calls that are left after the call of the
step, and the calls that it keeps (7, "The calls that are left"), so the model can size a batch before it sends it. The
default of `HarnessLimits.modelCalls` goes from 60 to 200, so a cell can send about 150 parts of a large file to the
model in one turn. The person can set a lower limit in the settings of the inspector (`Model calls per turn`), and
the facts of each activation show the limit (8.1).

**The children of a work session** (step 3 of the RLM plan, 2026-12-07, a proposal for the review). A work session
in the opt-in mode `WorkMode.Children` (`WorkRuntime.childrenMode`) has `Children^`. Each `rlm` or `rlmBatched` call
makes a tree of children (`SessionTree`), with these differences from a program call:

| Part | A child of a program call | A child of a work session |
|---|---|---|
| Mode | The mode of the parent `meet` `Mode.closed` | The mode of the session `meet` `WorkRuntime.childCeiling`: the bare `Files`, `Llm^`, `Store^` and `Children^`, with no shell, no network and no sessions |
| Files | The copy of the workspace of the call | The scope of the session, with no copy. A child that cannot write needs no copy. |
| Budget | The budget of the call | The budget of the turn of the call, shared calls only |
| Policy calls | On the thread of the child (`PolicyRunner.Direct`) | Through the runner of the activation, so a hard stop cuts them (10.3) |
| Stop | An interrupt of the thread of the call | The stop of the session also stops the cell of a child |
| Journal | `HarnessEnv.journals`, at the end of the child (`ChildJournals.atEnd`) | `<root>/children/<session>.<child>.db` (`WorkRuntime.childPath`), as the rows commit (`ChildFiles`) |
| Exchanges | The sink of the call | The exchange file of the session, with the key `child` and the name of the child (`ExchangeFile.forChild`) |

A child still has its own journal in memory while it runs, `Guard.allowAll` (it makes no call that a rule asks for),
the window, and the model of its session. Children that write come later: they need a copy of the scope and a way to
give their changes back to the session.

**The batch, the count, the journal and the depth of the children** (2026-12-08, the choices of the user after the
review of the RLM plan). Four rules change:

- **A failed child keeps the values of the others.** `rlmBatched` gives `Vector[Either[String, A]]`: one result for
  each task, in the order of the tasks. A child that fails gives `Left` with the plain message of its error, for
  example the last text of a child with no `submit`. Each other child runs and gives `Right` with its value, also a
  child that starts after the failure (`eachInBatch`). Before, the first failed child made the call throw: the values
  of the other children were lost, and the children that still ran kept their spend. The errors of the call stay
  errors of the call: a closed budget, or more tasks than the shared calls that are left, throws before the first
  child. An interrupt of the cell and an `Error` of a child also end the batch, as before. The type is `Either`,
  because a model knows it, `Data` has a form for it, and a `Left` holds the text that the model reads.
- **The calls that are left.** The status of each step of the top session names the shared calls that are left after
  the call of the step, and the calls that it keeps (7, "The calls that are left").
- **The journal of a child as it runs.** The sink of the journal of a child (`ChildJournals`) opens at the start of the
  child, gets the masked rows of each commit inside the lock of the journal of the child, and gets the whole journal
  at its end. A work session writes the rows of each commit to the file of the child (`ChildFiles`), in the format of
  the journal of a session (`SessionFile`), with a flush for a row that `needsFlush` (4.1). So a stop of the JVM keeps
  the rows that committed, and the file holds a prefix of the journal, in the order of `seq`. While the child runs,
  the folder also holds the `-wal` and `-shm` files of SQLite, as the folder of the sessions does, so a reader takes
  only the `.db` files. A failed write does not change the value of the child: the next commits write nothing, and the
  end of the child writes the rest once more. A program call keeps the old rule: `HarnessEnv.journals` gets the
  journal of a child at its end (`ChildJournals.atEnd`).
- **The depth limit is 1.** `HarnessLimits.depth` is 1 by default, so a child has no `Children^`, and a call has no
  grandchildren. The research of 2026-12-07 found mixed results for a deeper tree, and Codex and deepseek-harness also
  use 1 (`CODE_HARNESS_DESIGN_SPACE.md`). A person can set a larger limit (`Child depth` in the settings of the
  inspector).

`rlm` shares the budget of the parent and has a depth limit, 1 by default. `start` has no budget of its parent, and
the new session knows only its goal: it has no view of the conversation of its parent. There is no third form of
subagent. The `spawn(command)` of `Shell` is a job (10.3), and it stays.

### 8.3 What the controller sees

Information goes from the sessions to the controller. A session reads the graphs only on demand, and nothing goes into
its context automatically. The decisions of [CODE_HARNESS.md](CODE_HARNESS.md), 7.10 stay.

| Layer | What it is | LM |
|---|---|---|
| Ledger | A fold of the effects of a session: what it read and what it made | No |
| Graph | Facts and links with time. An LM extracts them at the end of each turn, and they are a derivation. The ontology is a value, and it is pluggable. | Yes |
| Probes | `observe(session, question)` | Yes |

The controller journal gets an entry only when a layer changes in a way that matters. Sections 7.5 to 7.8 of
[CODE_HARNESS.md](CODE_HARNESS.md) have the ontology, the time queries and `Graph`, with `GraphRange` as the name of
`GraphScope`.

### 8.4 The end of a session

The end is an entry, and the journal stays. A pure function makes a release plan from the state of the scope:
`releasePlan(scope, outcome): Vector[ReleaseItem]`. A reversible item runs automatically, and an item that stays
irreversible needs a `Grant`. Section 7.9 of [CODE_HARNESS.md](CODE_HARNESS.md) has the plans and their laws.

### 8.5 The goal

A goal stays in the configuration, but the permission to continue by itself is live, and a person must give it again
after a restart. After a turn, the `goal` leaf answers "is the goal met now?". On `false`, the harness sends a message
with `Source.Harness`, and this starts a turn. A goal is "blocked" after three turns with the same blocker. The check
does not run while `pending` has a pending call, so a session that waits for a person uses no LM calls.

The user made the choices below on 2026-11-17. A long task, for example a code review of two hours with many
sessions or a proof in Lean of some days, uses short cells, jobs and sessions. The loop lets such a session go on
with no message of the person.

**The loop.** `/goal on [N]` of a client sends `StartLoop(N)`, and the kernel commits `GoalLoopStarted(N)`. Only the
person (`Source.User`) starts a loop, apart from `start` with a loop (below). N must be 1 or more, and it has no
maximum. With no number, N is `SessionState.LoopTurns` (50). A new `/goal on` starts the loop again with its N. The
loop does two things:

- It changes the limit of the unattended turns of 8.7 from the limit of the activation (`SessionConfig.unattendedLimit`:
  8, or the value of `--unattended-turns`) to N for this session. The count starts at 0 with the loop. A message or a
  grant of the person sets it to 0 again, as before.
- On a session with a goal, it turns on the goal check. A session with no goal, for example the controller, gets
  only the new limit. So the reports of its sessions and the messages of its jobs go on to start turns.

`/goal set TEXT` sends `ChangeGoal(TEXT)`, and the kernel commits `GoalChanged(TEXT)`. The fold puts the goal in the
configuration, as it does with `ModelChanged`, so a reopen keeps the goal. It works on each open session. `/goal off`
sends `StopLoop`, and a bare `/goal` shows the state of the loop.

**The check.** While the loop is on, `next` gives `Next.CheckGoal` after each `TurnEnded`, also after a failed turn,
and once at the start of a loop with no open turn. It needs a goal, no open turn, no pending call, and no turn that
can start. So a session that waits for a person uses no LM calls. The worker asks the `goal` leaf, one `Predict`
call:

```scala
final case class GoalQuestion(goal: String, turn: String, lastBlocker: String)
final case class GoalAnswer(met: Boolean, reason: String, blocker: String, same: Boolean)
```

`turn` is the text of the last turn (`turnText`): its first message, the text and the code of each step, the output
of each cell, each step whose reply did not parse (`A failed step:` and the text of `UnparsedNote.step`, 9), and the
outcome. A long text keeps its end, up to `HarnessLimits.turnTextChars`: the budget, and at least two whole outputs
of a cell (the review of 2026-12-09, finding 2; a fixed 12,000 characters before). `lastBlocker` is the blocker of
the last check, or an empty text. The worker sends the answer as `RecordGoalCheck(GoalCheck(...))`, and the kernel
commits `GoalChecked`. A check that fails gives the answer "not met", with the error as the reason and as the blocker. The
blocker of the last failed check gives `same`. A check that comes after the end of its loop commits nothing.

**The goal message.** After a `GoalChecked` with `met = false`, the kernel commits an `Input` from `Source.Harness`,
and it starts a turn. The kernel writes the text (`goalText`): the goal, the reason of the leaf, the blocker if any,
and "Go on with the work." The request id holds the `seq` of the `GoalChecked`. The goal message opens no debt of
8.6.

**The same blocker.** The leaf answers `same` against the last blocker. The fold counts the checks in a row with a
blocker: a new blocker sets the count to 1, `same = true` adds 1, and no blocker sets it to 0. At 3 the loop ends.

**The end.** The loop ends with the entry `GoalLoopEnded(end)`. After the end, the limit of the activation applies
again.

| End | When |
|---|---|
| `Met(reason)` | A check says that the goal is met. |
| `Blocked(blocker)` | Three checks in a row have the same blocker. |
| `Limit` | The count of the unattended turns is at N after a turn, and the goal is not met. A session with no goal ends the loop with the `TurnEnded` of that turn. |
| `Off` | `/goal off`, or the end of the loop of the owner (below). |
| `Stopped` | A stop of the person: `/stop`, `/stopall` or Ctrl-C. It ends the loop also with no open turn. |
| `Restarted` | An `Activate`. A restart takes the permission back, as it does with a `Session` grant. |

`Ended` also ends a loop, with no `GoalLoopEnded`. A stop or a failure of the harness does not end the loop. The
leaf sees the failure, and three failures with the same blocker end the loop as blocked.

The end of a loop starts no turn by itself. When a message waits at a `GoalLoopEnded`, `held` holds it and each later
message, apart from a message of the person, until a turn or a new loop starts (`afterLoop`). So a goal message or a
message of a job that waits starts its turn when the person writes or types `/goal on`. With no message that waits,
the end holds nothing, and the limit of the activation applies to the next messages.

The live runs and the random runs of 2026-11-17 gave these rules. A `/quit` during a turn of a loop ended the turn as
failed, and the check that came after it failed at once and sent a goal message. Without the hold of `afterLoop`, the
restart started a turn for that message, with no permission. Now the host fences the worker before it closes the
activation (10.2), so a `/quit` leaves the turn open, and the reopen ends it `Crashed` with no goal message. The hold
of `afterLoop` stays for each other message that waits at the end of a loop. A loop of N below 8 held a message, and `/goal off` then
freed it with no turn. A message that waits with no hold starts no check, so `StartLoop` with no open turn starts the
turn of each message that the new limit frees. And a `Grant` of the person with no pending call frees a held message,
because `held` reads `personWaits`, so that grant starts the turn of the message too.

**The owner.** While the loop is on, a `TurnEnded` gives no report to an owner session. Each `GoalLoopEnded` gives
one report with the end and the outcome of the last turn, also when no debt is open. An `Ended` while the loop is on
gives its report too. Outside the loop, the rules of 8.6 hold. The controller reads the progress of a loop with
`list`, `zoom` or `observe`.

**A loop from a pool.** The controller can give a loop to a session that it starts:
`start(goal, scope, strategy, loop = k)`. The k turns come from the turns that the loop of the controller has left:
N, minus the count of its unattended turns, minus the turns that it gave (`loopLeft`). The `start` effect holds k in
its arguments, and the fold of the controller adds k after the outcome of the effect. The handler refuses a k above
the turns left. A k of 0 starts no loop. A message of the person to the controller sets the turns that it gave to 0,
so the pool is full again. `Begin` with k commits `GoalLoopStarted(k)` after `Activated`, in the same commit.

`/goal off` and a stop of the person in the controller also end the loop of each session that got turns from that
loop (`loopChildren`). The host sends `StopLoop` to each one, one commit for each journal. A limit or a met goal of
the controller does not end those loops. Each sender can end a loop, because the end only takes authority away.

**What the person sees.** `/status` and a bare `/goal` give the goal, on or off, the turns used of N, the last
check, and the count of the blocker of 3. `/config` gives the goal and the limit N, or `off`. The card of a session
(`SessionCard.loop`, from `loopWords`) gives `on 12/50` while the loop is on. Else it gives the last end (`met`,
`blocked`, `limit`, `off`, `stopped` or `restarted`), or `off` for a session with no loop. The terminal shows the
start and the end of a loop, and no line for each check. The goal message shows as a message of the harness.

The task of a session with a goal gives the goal, also on a session of the person. While the loop is on, the task
of an owned session says that the owner gets its report at the end of the loop.

**The live runs of 2026-11-17** (model `gpt-6.1-terra`, a work session of the person):

- A goal that needs one number in each of 12 turns, with `/goal on 20`. The first check ran at once, and the loop ran
  12 turns with no message of the person: 12 goal messages, 13 checks, and the end `Met`.
- A goal of 40 turns with `/goal on 30`, then `/quit` during the fifth turn and `--session` again. The new host
  committed `TurnEnded(Crashed)`, `GoalLoopEnded(Restarted)` and `Activated`, and no turn started in 45 s. `/status`
  showed the notice of the message that waited. `/goal on 3` started the turn of that message, and the loop ended
  with `Limit` after 3 turns.
- After the fence of 10.2, a goal of 40 numbers with `/goal on 30`, then `/quit` during the policy call of step 2 of
  the third turn. The journal ends with that `StepStarted`, with no entry of the worker after the close. The reopen
  committed `TurnEnded(Crashed)`, `GoalLoopEnded(Restarted)` and `Activated`, and no turn started in 20 s. `/status`
  gave the end of the loop, and no message waited.

### 8.6 Messages between sessions

One commit writes to one journal (4.1). So a message between two sessions is two commits, and a crash can occur
between them. A second send is safe, because `Send` with a known request id commits nothing (4.5).

| Operation | The order of the commits | After a crash between them |
|---|---|---|
| `tell` | The sender commits `EffectStarted`, the receiver commits `Input`, and the sender commits `EffectDone`. | The effect gets `Unknown`. Nothing sends the message again automatically, and the model sees the outcome. |
| `start` | The parent commits `EffectStarted`, the new session commits `Activated` and its task in one commit, and the parent commits `EffectDone`. | The effect gets `Unknown`. The new session can exist, and its reports still reach the parent. |
| `rlm` | The parent commits `EffectStarted`, the child runs until `submit`, and the parent commits `EffectDone`. | The effect gets `Unknown`, as in scenario 6 of section 11. |
| A report | The session commits `TurnEnded`, and its owner commits `Input`. | The report pass sends the report again. |

The handler of `tell` waits for the commit of the receiver through `Journal.run`. So `EffectDone` with a value means
that the `Input` is in the journal of the receiver.

A report is a pure function of the journal of the session. So a second send has the same request id and the same text:

```scala
// An `Input` of the owner opens a debt at the first step or stop that sees it. One `Send` for each `TurnEnded` and
// for `Ended` while the debt is open. `Submitted`, `Exhausted`, `Aborted` and `Ended` close the debt.
// The request id holds the session and the `seq` of that entry.
def reports(session: SessionId, journal: Vector[Logged]): Vector[Command.Send]

def missing(session: SessionId, journal: Vector[Logged], owner: SessionState): Vector[Command.Send] =
  reports(session, journal).filterNot(send => owner.requests(send.request))
```

A message of the owner opens a debt. While a session owes its owner a report, each turn ends with a report, whatever
started the turn. That covers a message of the owner, a message that a person types, the message at the end of a job,
a goal message and the message after a grant. The debt closes when the work ends: a turn that ends in `Submitted`,
`Exhausted` or `Aborted`, or the end of the session. A turn that ends in `Replied` can hold a question, so it keeps
the debt open. So a person can answer a question of the session by typing, and the owner still gets the result. After
the work ends, a typed chat turn gives no report until the owner sends a new message.

While the work is open, each turn of the session starts a turn of its owner, so the owner pays one LM call for each.
The policy instructions tell a session with an owner to end the work with `submit` and its result. A model that only
replies keeps the debt open, and it keeps reporting. A child of `rlm` and a rollout have no report. The owner of a
child is a cell, which gets the value through the effect. The owner of a rollout is an optimizer, which reads the
journal.

The task asks for `submit` only while the session owes a report. Each call to the policy reads the debt from the
journal so far (`owes` in Reports.scala, and `WorkRuntime.taskOf`). After the work ends, the task says that the owner
gets no report, and that a step with no code gives the reply to the person. The terminal of the session shows the
value of `submit` as the reply of the turn (CLI_SCREEN.md, 7). In the live session 8b418720 (2026-11-16), a stop
closed the debt. The task still asked for `submit`, so two typed turns ended with a value that reached nobody.

**The report pass.** The host runs `missing`, in the order of `seq`, for each session that has a session as its owner.
It does this at its own start, and again when an owner opens. A session with an open turn first gets `Activate`, so
the repair commits `TurnEnded(Crashed)`, and the report says so. An owner that has ended rejects `Send` with
`SessionClosed`, and the pass sends the report when that owner opens.

### 8.7 The controller (phase 9)

Phase 9 brings the controller of [CODE_HARNESS.md](CODE_HARNESS.md), section 7: one session above the work sessions.
The plan is a typed skeleton, as in 10.6: each type is complete, each new function and method has a `???` body, and
the laws are tests that fail until the bodies exist. These choices were made with the user on 2026-11-10:

- The controller comes first, and the graph comes later. Phase 9 has the controller session, `Sessions^`, the report
  pass, the ledger, probes and release plans. The graph of 8.3 gets its own plan as phase 10. A card shows the goal,
  the scope, the status and the ledger of a session, and `observe` answers each other question.
- One CLI process holds the controller and each session that it starts, because a host holds a lock on each open
  session. `--controller` opens the controller, `/open ID` shows another session, and `/controller` shows the
  controller again. The reports reach the controller while the CLI runs. The sessions stop when the CLI ends, as in
  phase 7.
- The host makes the scope of `start`. `Scope.Worktree` holds the repository and the base branch, and `start` runs
  `git worktree add` before the open, inside the recorded `start` effect. The controller still has no `Shell`, and the
  same handler of the host runs the release plans. Choice 19 replaces `git worktree add` with a local clone (5.4).
- `observe(session, question)` is a probe, as 8.2 says: a program call of a harness with the journal of that session
  as an input, and only `Llm^`. Its model calls come from the budget of the current turn of the controller.

The parts of the plan:

| Part | Types and functions | Laws |
|---|---|---|
| A. The controller | `Controller`, `Peers`, `HostSessions`, `LocalHost.startWith`, `openWith`, `runAs`, `journalOf` and `zoomInto`, `WorkRuntime.taskOf`, `ownedConfig` and `forHost`, the record of `Sessions` in `recorded`, `Scope.Worktree` with `repo` and `base`, `SessionCard` with the scope and the ledger, and in the CLI `--controller`, `Desk`, `HostDesk`, `cardText`, `/sessions`, `/open ID` and `/controller` | `Controller:`, `Sessions:`, the sessions law of `Recorded:`, and the first laws of `Desk:` |
| B. The report pass | `ReportPass.owed` and `repairable`, `LocalHost.reportTo`, the live report of `OpenSession`, `HostHooks` | `Report pass:`, and the report law of `Crash:` |
| C. The ledger | `Ledger`, `LedgerState`, `ledger`, `Scopes.snapshot`, the `ScopeRecorded` of each turn, `CatalogRow` with the goal, the scope and the ledger | `Ledger:`, the scope laws of `Work:`, and the row law of `Catalog:` |
| D. Probes | `Probe`, `ProbeLink`, `HarnessProbe` | `Probe:` |
| E. Release plans | `ScopeState`, `ReleaseItem`, `ReleaseResult`, `ReleaseStep`, `ReleasePlans`, `releasePlan`, `irreversible`, `Entry.Released` and its mask, `Scopes` and `GitScopes`, `LocalHost.planOf` and `release`, and in the CLI `planText` and `/close OUTCOME` | `Release:`, `Scopes:`, `Host release:`, and the release laws of `Desk:` |

The proofs go in the order A, B, C, E, D, so a controller that starts and hears its sessions comes first.

The groups of the blueprint have no cycle. So `Peers` is a part of the host API beside `SessionHandle`, `HostHooks`
is a host type, the functions of the report pass are pure and the host runs their sends, and the handler of
`Sessions` gets the configuration of a new session through a function, `WorkRuntime.ownedConfig`. A probe gets the
home and the secrets, not `WorkEnv`. The types of a release are apart from the plans, so `Entry` uses the types and
the plans use `SessionOutcome`.

These points are proposals for the review:

- The controller has the fixed id `controller` in the root of a host, the scope `Home`, the memory tree, the owner
  `User`, and the mode `Controller.mode`: `Mode.controller` with no `Children^`, as a work session has no `rlm`
  apart from the opt-in mode with children (8.2).
- The source of a message of `tell` is `Source.Controller` from the controller, and `Source.Child(sender)` from another
  session (8.2). The request id of `tell` and of the task of `start` holds the sender and the effect, so a second send
  after a crash commits nothing (8.6).
- `start` commits the `Activated` of the new session and its task in one commit (8.6): the command `Begin`, through
  `LocalHost.openWith`. The new session has the owner `Owner.Session(caller)`, the goal, the strategy of the call, the mode
  `WorkRuntime.workMode` met with the ceiling of the caller, and the model of the caller. While it owes a report, its
  task tells it to end the work with `submit` and its result (8.6).
- `tell` to a session that has ended gives an error, and it does not open the session again. `tell` opens a session of
  the catalog that is not open in this host, with the configuration of its journal. The check reads the journal, not
  the row of the catalog, which can lag.
- `zoom(session, ref)` reads the memory of that session from its file: the journal and the table `memory`, with no LM
  call. A node with no built line gives the line of its source, as a spent budget does (7.1).
- The live report: after a `TurnEnded` or an `Ended` of a session whose owner is a session, the host gives the
  missing reports to one reporter thread, which puts them into the mailbox of the owner with `Writer.tryPost` when the
  owner is open in this host. The report pass runs when an owner opens. At the start of a host, the pass opens each
  session with a session owner and an open turn, so the repair commits `TurnEnded(Crashed)`, and the report says so.
  The sends of the start wait for the open of the owner, because a host opens no owner by itself.
- A report holds the outcome of the turn or of the session with its text, as `reports` gives it: the reply, the value
  of `submit`, or the reason of the end.
- The ledger is a `Fold` of the journal (11: Derived): the files that the session read, the files that it wrote or
  edited, the number of commands, the last `ScopeRecorded`, and each `Released`. An effect counts with a value. A write
  with `Unknown` counts too, because it can have changed the file.
- After each `TurnEnded` in a git folder, the host commits `ScopeRecorded(head, clean)` (decision 10 of
  [CODE_HARNESS.md](CODE_HARNESS.md), 7.10). The git commands run on one ordered thread for each session, outside the
  sandbox, with the rules of `Scopes` for git. The controller gets no snapshot: its scope is the `Home` of the person,
  it writes nothing there, and `git status` of a home can take a long time.
- The catalog row holds the goal, the scope and the ledger, so `list` reads no journal. The host puts the row when
  its status or its ledger changes.
- `list`, `/sessions` and `--list` give the newest session first: by the time of the last entry, then by the id
  (decided on 2026-11-19). Before, `list` and `/sessions` gave the order of the ids, which is random for a UUID, and
  the cut of the cell output could hide the newest session of a root with many sessions.
- The journal of a probe goes to `<root>/probes/<caller>.<cell>.<n>.db`, so `list` does not show it, and its name
  links it to the `observe` call. The top session of a harness call has no source of a parent, so the name holds the
  link.
- A release runs at `/close OUTCOME` in the client of the person. The client shows the plan, the host commits
  `Releasing(plan)`, stops the jobs, runs each reversible item, and runs an irreversible item only after the person
  confirms it in the client. Each step commits `Released(step)` before `Ended`, so the ledger records it. The
  controller cannot end a session. It asks the person to do it (7.9).
- The default plans of 7.9 have only reversible items. A `KeepRef` comes before each `DeleteBranch` of a branch that
  is not merged, and an archive comes before the removal of a scratch directory.
- The goal check of 8.5 stays for later.

**The spec review of the plan (2026-11-11).** A subagent read the plan, the skeleton and the laws, and found 20
problems. Each one held against the code. These choices were made with the user:

- The host makes and owns the folders of `start`. A `Scratch` or a `Worktree` of `start` has an empty path, and the
  host makes `<work>/<id>`, a folder beside the root of the host, because the sandbox hides the root. A `Worktree`
  gets a new branch from its base. `start` refuses `Home`, `Fork`, a path that is not absolute, a path that exists, a
  branch equal to its base, and a repository inside the scope of a session that has not ended. A `Directory` must
  exist, and the guard of the controller asks for it (`Controller.guard`). A release plan removes only a folder that
  the host made and that no other open session uses (`ScopeState.owned` and `shared`).
- A release is a part of the journal. The kernel entry `Releasing(plan)` comes first, only with no open turn, and it
  flushes. After it, `Send` and `Grant` give `Rejection.Releasing`, and no turn starts. The host stops the jobs first,
  and after a crash it goes on from the first item with no `Released`.
- The turns that no person starts have a limit. After `SessionState.UnattendedTurns` (8) such turns in a row, a message
  from another session, the harness or a job waits in the journal, and the next message of the person starts the turn
  that sees it. A restart starts no such turn either. So `decide` gets the sender of a `Send`.
- The limit is a setting, and a person sees it (decided on 2026-11-17). The host records it in the facts of each
  activation (`Limits.unattendedTurns: Option[TurnLimit]`, `AtMost(n)` or `NoLimit`), and `held` reads it through
  `SessionConfig.unattendedLimit`. An activation with no facts, or with the facts of an older host, gets
  `AtMost(8)`, because that host held a message after 8 turns. The client flag `--unattended-turns N` sets it for
  each session of the host, and `0` gives `NoLimit`. A restart with a higher limit starts the turn of a message
  that waits. `waitsForPerson` is true while the limit holds a message with no open turn. Then the client prints
  a notice after the message, and `/status` shows the notice and the count of the turns. `/config` and the
  inspector show the limit. The client prints the notice one time for each wait: after the first message that
  waits after the last turn, also in the replay of `/open`. The goal loop of 8.5 changes the limit to its N for one
  session, until the loop ends.
- `tell` gives the controller the same fact (decided on 2026-11-17). It returns a `Delivery`, which the handler
  reads from the state that the commit of the receiver gives (`HostSessions.deliveryOf`):
  `WaitsForPerson(turns, limit)` when `waitsForPerson` holds, else `InTurn`. Before, `tell` returned `Unit`, so
  the model of the controller did not know that its message waited. The turn of the goal of `start` counts as a
  turn with no person, so a session at the limit 1 holds the next message of the controller. While a goal loop is
  on, `turns` and `limit` are the turns of the loop and its N. After the end of a loop, a message can wait below
  the limit (`afterLoop`), and with no limit, `limit` is `turns`.
- The authority of the controller stays narrow in phase 9. The person ends a session in a client, so
  [CODE_HARNESS.md](CODE_HARNESS.md), 7.9 changes. The person makes the commits of a worktree, because its `.git`
  stays read-only in the sandbox (F7). So the rows of 7.9 for a merged branch apply to the commits of the person.
  Choice 19 changes this: a `Worktree` scope becomes a local clone, and a session commits to its own branch (5.4).
  `--session` refuses a session whose owner is a session (`openRefusal`), because its reports reach only a host
  where its owner is open, and only an owned session reports.

The other findings changed the plan with no choice:

- The git of the host can run code that a session wrote in a repository: a hook or an fsmonitor. So each git command
  of `Scopes` runs with no hooks and no fsmonitor, with only `PATH`, `HOME` and `LANG`, and a read takes no lock of
  the index. A ref comes after `--`, and a branch that starts with `-` or that git refuses gives an error. A risk
  stays: a smudge filter in the configuration of a repository runs when `git worktree add` checks out the files, and
  git has no option to ignore the configuration of a repository. The guard of phase 9 is that `start` refuses a
  repository inside the scope of a session that has not ended. With choice 19, a new clone does not copy the
  configuration of the repository, so this risk goes away for a `Worktree` scope (5.4).
- A `SessionRef` reached the file system: `zoom(SessionRef("../../x"), ...)` made a database outside the root. So
  `SessionId.valid` checks each id that comes from outside the host, `zoom` and `observe` need a row of the catalog,
  and a read opens the file read-only (`SessionFile.readOnly`).
- `decide` could not give `Activated` and the task in one commit. So the kernel has the command `Begin`, which only a
  journal with no entry takes (`Rejection.NotNew`), and `sourceOf` gives its `Activated` the source `Harness`.
- A kept ref named no branch, and the head of a worktree is not always the tip of its branch. So `ScopeState` has
  `tip`, `KeepRef` names its branch, `DeleteBranch` names the commit that it expects, and `irreversible` needs a
  `KeepRef` of the same branch and commit. The host asks `irreversible` again before each step, so a failed `KeepRef`
  makes its delete wait for a confirmation.
- `Scopes.release` takes `confirmed`, and only a confirmed step uses `--force`. An ignored file counts as a change,
  because `git worktree remove` deletes it.
- The live report ran on the thread of the writer, so it could block it or wait for the lock of the host. Now one
  reporter thread puts each report with `Writer.tryPost`, and the pass runs on the thread that opens an owner.
- `runAs` reopened a session that had ended. Now it gives `Ended`. `/open` of an ended session says so, and `/reopen ID`
  opens it.
- A mode with `Files` and no `Shell` read no file, because `Profile.canRead` needed `canRun`. So the controller could
  not read. A law of the controller now fails until the fix.
- The CLI shows another session: `deskStep` gives the session that the client shows, and the client subscribes to its
  feed. `/close` with a desk goes through the release, and `/close` of the controller prints that it never ends.
- The window showed each message of a session as "Another session wrote". Now it names the session, so the controller
  can answer it.
- `DeleteBranch` comes only after the `RemoveWorktree` of the scope, and a worktree with changes keeps its branch too.
- `taskOf` gets the id of the session, the card has the number of reads, `clean`, and a scope that can be none, and
  the catalog has the status `Releasing`.

## 9. Programs and optimization

`Harness` is a dspy4s `Module`, so the current optimizers can tune it:

```scala
final case class Harness[I: Data, O: Data](
    signature: Signature[I, O],
    policy   : Predict[PolicyInput, PolicyStep],
    finisher : Predict[FinishInput, O],
    subQuery : Predict[Query, Answer],
    goal     : Predict[GoalInput, GoalVerdict],
    strategy : Strategy,               // its leaves join the leaves of the harness
    env      : HarnessEnv,             // handlers, workspace, REPL factory, mode; not optimizable
    limits   : HarnessLimits           // not optimizable
) extends Module[I, O]
```

`forward` makes a journal in memory and a REPL in a workspace fork. It sends an `Input` with the values of the input
fields (5.1), runs `drive`, and reads the last `TurnEnded`. `Submitted` gives the output through `Data[O]`. `Replied`
and `Exhausted` run the `finisher` leaf. This path needs no writer and no thread other than the cell thread. The
finisher reads the steps of the call as one text (`Harness.transcript`) of `HarnessLimits.turnTextChars` characters. A
longer text keeps its newest steps whole, after a note of the cut. Before the review of 2026-12-09 (finding 2), the cut
kept the start, so a call with long outputs gave the finisher only its first steps.

| Leaf | Where | What it decides |
|---|---|---|
| `policy` | Each step | The next cell or reply |
| `finisher` | The end of a program call | The output, from the journal |
| `subQuery` | `llmQuery` | The answer to a question from code |
| `goal` | After a turn | If the goal is met |
| `compactor`, or `compress` and `merge` | A strategy | What a summary keeps |
| `extract`, `card` | The controller layers | The facts and the card of a session |
| `reviewer` | `reviewed` | If a call is safe |

- **What the optimizers tune.** The work rules in the policy instructions. The API reference is an input field, so
  GEPA cannot change it.
- **The thought.** The policy has `text` and `code`. A `reasoning` field is an option of the leaf, and it is on only
  for a model with no native reasoning. `Acted.reasoning` holds either one.
- **Metrics.** A `FeedbackMetric` runs the tests in the fork of the rollout. A memory metric asks questions about old
  messages. A graph metric compares the graph with probes. Critical-path time can be a second score.
- **Rollout tasks.** The first source is the history of this repository: a commit that makes a test pass gives a
  rollout task and a metric.
- **Tests with no model.** A script of `TurnEffects`, and later recorded model streams.

**The first version (phase 4).** The module `harness` holds the worker of 4.6, a journal in memory, the mask of 5.6,
the handlers of a call (5.3), the window strategy (7) and `Harness`. These choices were made on 2026-11-09:

- A call of phase 4 has the mode `Files^`, `Shell^` and `Store^`, and nothing else (`HarnessEnv.taskMode`). The mode
  of a rollout in 8.1 gives `Llm^`, `Children^` and the bare `Sessions`, and their handlers come later. Phase 5 adds
  `Llm^` and `Children^`.
- `Harness` has only the leaves `policy` and `finisher`, the leaves that run in a program call. So an optimizer sees
  only leaves that run. `subQuery` comes with `llmQuery` in phase 5, and `goal` with the goals of sessions in phase 7.
- `forward` copies the workspace to a new private temporary folder. `Files.local` and `Shell.sandboxed` work on the
  copy, so both see the same files, and the copy is deleted at the end of the call.

And these are proposals for the review:

- `Journal.run` takes the sender, which gives the source of each entry through `sourceOf`, so the `Acted` of a step
  comes from the policy. `Journal.log` gives the entries to a strategy.
- The journal in memory is the writer of one call. It masks each entry before the commit, as the writer of 5.6 does.
- `Secrets.known` keeps no value shorter than 8 characters, because its mask would change common text, and no value
  that is a part of a mask, because a second mask would change the first one.
- The recorder is `recorded(h)` of 5.3: each guest API call commits `EffectStarted` and `EffectDone`, also `read`,
  `load` and `now`. `input` reads the journal, so it is not an effect. `guarded` stays in phase 7.
- `Files.local` applies the profile of 5.4 itself: a write only under a writable root and not in a control path, and
  no read or write of a hidden path or of a secret file that exists.
- A strategy gives a `Projection`: the status, the last observation and the history. The harness adds the task and
  the API reference, which do not come from the journal. The derived data is a type member of `ContextStrategy`, so
  `Harness` has no third type parameter, and `guestApi` waits for the memory tree.
- The window holds the steps of the open turn, oldest first. The last observation is always in it, cut to half of the
  budget. The budget counts characters, so the projection needs no tokenizer. The status renders in full at each step.
- `HarnessEnv.journals` gets the journal of each call, because the owner of a rollout is an optimizer, which reads the
  journal (8.6).
- `OptimizableStructure` and `ProgramRunner` of a harness are givens of its companion, which each optimizer of dspy4s
  needs: `P: {OptimizableStructure, ProgramRunner}`. The runner puts the encoded output in `RawPrediction.values`,
  where a metric reads it.

The proofs of phase 4 added these points, also for the review:

- The window gives the output of the last cell as the observation, its start and its end in half of the budget. An
  earlier step is a message of the history with the input field `observation`, and the output fields `text` and
  `code`. Each field has an eighth of the budget. The field `observation` holds the output before that step and the
  messages that the step heard after the cell. The output keeps its start and its end, and the messages that the step
  heard keep their start. The two are cut apart, and each keeps at least half of the field (the review of 2026-12-09,
  finding 2: one cut of the two texts removed a message after a long output). The newest messages that fit the rest
  of the budget stay, so the last step stays when the status is short. The doc of `HarnessLimits` gives each size as
  a function of `budget` and `maxObservation`.
- `recorded` takes the root of the copy, so the path of a file call in the journal is absolute and normal. A path
  rule of a guard needs that (5.5).
- The journal keeps at most `HarnessLimits.maxObservation` characters of the output of a cell.
- The task of a call holds the instructions of the signature and the value of each input field. The preamble also
  has a `val` for each input field, so a cell reads the whole value.
- `Harness` keeps `Data[I]` and `Data[O]` as values, because a replace of its leaves needs `copy`.
- The chat adapter keeps the text `null` of an optional string field, as DSPy does. So the harness reads a code of
  `null` or `None` as no code, and the first instructions of the policy tell the model to leave out the field `code`
  in a step with no code. Since round 6 of docs/signatures/PROMPT_FORMS.md (7.9), the field is an
  `Option[Code["scala"]]`, and each null text (empty, `null`, `none` or `n/a`, in any case) is no code.
- The field `code` holds only Scala code. A model can put the code in one Markdown fence, with ```` ``` ```` and an
  optional word for the language on the first line, and ```` ``` ```` at the end. A fence does not parse. The live
  sessions of 2026-11-10 gave this rule: the model put each cell in a fence, the window showed the fence of the failed
  step again, and one habit cost five steps of ten. Before round 6, `callPolicy` removed one outer fence of any
  language, and `Acted` and the history held the code with no fence. Since round 6 the field is a `Code["scala"]`
  (docs/signatures/PROMPT_FORMS.md, 7.9). The prompt asks for one ```` ```scala ```` fence. The read takes the body of
  the first fence of `scala` in any case, else of the first fence with no language, else the text when it has no fence
  line. A fence of another language is a read error, so the step fails (a reply that does not parse, below). A code with
  no line of code, for example an empty fence or a lone fence line, is no cell (`PolicyStep.cell`): at a step with no
  code, the model wrote such a fence in 30% of the replies of an experiment (2026-11-30). `Acted` holds the code with no
  fence. The history shows the code of each earlier step in its fence, as the prompt asks for it, so the model sees the
  form of its own replies. A fence inside the code, for example in a string, stays. A fence that the harness does not
  find gets the hint of 6.
- A policy call has the adapter of the context in a `PolicyAdapter`. When that adapter cannot parse a reply, the harness
  reads the reply with these rules, so the step costs one model call. A reply with a field `code`: the text is the field
  `text`, else the part before the first marker. A reply with no field markers and exactly one ```` ```scala ```` fence:
  the text is the reply with no such fence, and the code is the code in the fence. A reply with no field markers and no
  ```` ```scala ```` fence: the whole reply is the text, with no code. A fence of another language, or with no language,
  is a part of the text, so a reply with an example of a shell command ends the turn and does not run the example
  (2026-11-11). Each other reply, for example one with two ```` ```scala ```` fences or with a fence that does not end,
  gets the error of the adapter. Until 2026-12-03, the JSON fallback of the adapter then made a second model call, and
  the error of the turn showed the first 200 characters of the reply. Since 2026-12-03, such a reply is a failed step,
  and the next step tells the model (a reply that does not parse, below). The journal masks the secrets of the start of
  the reply. A live session of 2026-11-11 gave these rules: with native reasoning, 25 of 30 replies to the first policy
  request had no field `text`, and each such reply ended the turn `Failed("JSON parse failed and no fallback was
  applied")`.
- A note of 2026-12-03: before the parse, a marker at the end of a line, after other text, goes to a line of its own
  (`PolicyAdapter.apart`). The rule applies to a marker of an output field or of the end. A marker with more text
  after it on its line stays text, for example in a string of a cell. The draft of the live block has the same rule
  (CLI_SCREEN.md, 13).
- The reason for that rule: the chat format finds a marker only at the start of a line. In the live session 33594be9,
  a model wrote `I’ll ask about three other works.[[ ## code ## ]]`. So the whole reply was the text, no cell ran, and
  the turn ended. 1 of 432 stored replies had this form.
- A second note of 2026-12-03: before the parse, a near-marker becomes the exact marker of its name
  (`PolicyAdapter.apart`). A near-marker has the parts of a marker, `[[`, `##`, the name, `##` and `]]`, with any count
  of spaces or tabs between two parts, also none. Examples: `[[ ## completed ##]]`, `[[## code ## ]]` and
  `[[ ##code## ]]`. The rule applies only where an exact marker counts as a marker: at the start of a line, after
  spaces or tabs, and at the end of a line, after other text (the rule above). A near-marker with other text before it
  and after it on its line stays text, for example `println("[[ ## completed ##]]")` in a cell. A near-marker of a name
  that is not an output field or the end also stays. The draft of the live block has the same rule.
- The reason for that rule: the chat format finds only the exact marker. In the live session 0bac937d, the model
  gpt-6-luna wrote the end marker as `[[ ## completed ##]]` in 22 of 23 replies, with no space before `]]`. The parse
  did not see the end marker, so the field `code` held that line. Each cell failed to compile, the model gave the same
  reply at each step, and each turn ran to the limit of the steps: 11 steps and 10 failed cells for an answer of one
  line.
- Also since 2026-12-03, the first rule above fits a reply with the fields `text` and `code` and no field `reasoning`.
  The prompt of a model with no native reasoning asks for that field, and the chat adapter needs it.
- A third note of 2026-12-03: before the parse, a marker in the middle of a line, after other text, with spaces or
  tabs and then ```` ``` ```` right after it, gets a line end before it and a line end after it (`PolicyAdapter.apart`,
  the rule `Fenced`). So the marker is alone on its line, the text before it stays in the section before, and the
  fence starts the next line. The rule applies to a marker of an output field or of the end, exact or near. A marker
  with other text between it and the fence, for example a word, stays text, and so does a marker of another name. The
  draft of the live block has the same rule, and the end of a last line waits while it can still become such a marker
  with a fence after it.
- The reason for that rule: in the live session de4b77a3 (gpt-6-luna, effort high), the model wrote the marker
  `[[ ## code ## ]]` after the text of a line, with ```` ```scala ```` right after it on the same line. No rule saw
  that marker, so the parse failed, and the JSON fallback call lost the code. The turn ended with the text of a
  promise as its reply. A test of the rule on 533 stored policy replies of 39 sessions changed only this one reply.
- A fourth note of 2026-12-03: each other leaf of the harness that reads the chat format reads the markers of its
  reply with the rules of `PolicyAdapter.apart` (`MarkerAdapter`). These leaves are the summary leaves `compress`,
  `merge` and `shorten` (7.1), the `goal` leaf (8.5), the `finisher` leaf and the `subQuery` leaf. Only the policy
  has the rules of `PolicyAdapter.values`. The chat adapter is a port of DSPy, so it stays strict, and the rules stay
  in the harness. The names of the rules are the output fields of the leaf and `completed`.
- The reason for that rule: in the same session, the replies of the summary leaves ended with `[[ ## completed ##]]`,
  so the near-marker became a part of three lines of the memory (7.1). A check of the code found the same gap in the
  `finisher`, `goal` and `subQuery` leaves: a near-marker became a part of a value, or hid a field, so the call failed
  or needed the JSON fallback. A law with a fake model holds the rule for each of these leaves.

**A reply that does not parse (2026-12-03).** In the live session de4b77a3 (gpt-6-luna), a policy reply did not
parse. The chat adapter then made its JSON fallback call (`Adapter.fallback`, upstream `use_json_adapter_fallback`),
and the model answered the JSON request with only the first sentence of its reply. `PolicyAdapter.values` read that
sentence as a step with no code, and a step with no code ends the turn. So the turn ended with a promise ("I'll
retrieve ...") as its reply. The journal did not record the second call, and the footer said "1 step" for two calls.
The user chose on 2026-12-03: a policy reply that does not parse goes back to the model as the result of its step, as
the error of a cell does, and the model tries again in the same turn. These rules hold the choice:

- **No fallback for the policy.** `PolicyAdapter.fallback` is none, so a policy call makes one model call, and each
  model call of the policy has its own step in the journal. Each other leaf keeps the fallback of its adapter: the
  summary leaves, the `goal` leaf, the `finisher` leaf and the `subQuery` leaf (`MarkerAdapter`).
- **A failed step.** A `ParseError` of the policy call, after the rules of `PolicyAdapter` above, is the result of its
  step. The worker commits `Unparsed(error, start)` after the `StepStarted` of the step, in place of an `Acted`: the
  message of the parse error, and the start of the reply. No cell runs. The kernel goes to the next step, so the failed
  step counts toward the step limit (4.1, 4.3). An empty reply is a parse error too, with an empty start.
- **The start of the reply.** The start has at most 200 characters of the reply, with no white space at its two ends,
  and ` [cut]` after a cut. A cut keeps each surrogate pair whole (`textPrefix`), because the writer of a session file
  refuses a surrogate with no pair. The harness masks the known secrets of the whole reply before the cut, so a cut
  cannot keep a part of a secret that the mask does not find. The journal masks the error and the start again (5.6).
  The error text of a failed turn uses the same start.
- **What the next step sees.** The observation of the next step starts with the note of the failed step
  (`UnparsedNote`): `Your last reply did not follow the field format, so no cell ran. Write the next reply in the field
  format. The parse error: ...`, then `The start of the reply: ...` for a start that is not empty. The history shows
  the failed step as a message: the output before that step, the text
  `[This reply did not follow the field format, so no cell ran.]`, and no code. So the note is the output of the
  failed step, as the output of a cell is the output of its step, and a later step sees the note in its history. The
  messages that the failed step heard stay in its message. The notes of a new activation and of refused calls come
  again at the next step, because no `Acted` came (6, 5.5).
- **The other readers of a failed step (2026-12-08).** The transcript of the finisher, the memory log (7.1) and the
  text of a turn for the goal leaf (`turnText`, 8.5) show a failed step at its place, with the text of
  `UnparsedNote.step`: the text of `UnparsedNote.placeholder`, `The parse error: ...` and `The start of the reply: ...`
  for a start that is not empty. A reply that the provider cut has no line of the parse error, because the placeholder
  names the cut. The memory log gives an `Unparsed` message, `The model wrote a failed step: ...`, and the text of a
  turn gives `A failed step: ...`. Before, these three readers left the failed step out, so the finisher, the memory
  and the goal leaf did not see it. The laws `Harness: the transcript of the finisher shows a step whose reply did not
  parse, with its error and start`, `Memory log: a step whose reply did not parse gives one Unparsed message with the
  error and the start` and `Goal leaf: turnText shows a step whose reply did not parse, with its error and the start
  of the reply` hold the rule.
- **The last step.** At the last step of a turn, a reply that does not parse ends the turn `Failed`, as before, with
  the message of the parse error and the start of the reply. The last step is the step after which `next` gives no
  call to the policy (`Moves.lastStep`): the step `steps` of a chat, which must answer, and the step `steps - 1` of a
  program call. So a turn whose replies never parse makes one model call for each step, and then it fails.
- **A stop.** A stop during the call still ends the turn `Aborted`. The journal refuses the `Unparsed` of a turn that
  stops, because the entry needs a `Running` turn, and the next round of `drive` ends the turn.
- **The time of the last call.** The status gives the time of the last call to the model from the last `Acted` or
  `Unparsed` of the open turn (7).
- **The screen and the inspector.** The screen shows the failed step with one line, as a cell that failed:
  `✗ The reply did not follow the field format · ` and the first line of the parse error (CLI_SCREEN.md, 3). The full
  detail also shows the start of the reply. The inspector shows the entry in its step: a `MODEL` row with the mark of
  an error in the trajectory, a step line with `✗` in the chat view, and a card with the error and the start
  (OBSERVABILITY.md, 5.7).
- The laws `Harness: a reply that fits no rule goes back to the model at the next step, and the turn goes on` and
  `Harness: a turn whose replies all fit no rule fails at its last step with the start of the reply` hold the rules.

A code review of phase 4 on 2026-11-09 added these rules:

- `Files.local` refuses a path with a part that is a symbolic link to a place that does not exist, and a file with
  more than one hard link. It opens a file for a read or a write with no link at the last part. A command in the
  sandbox can make these links, and the JVM is not in the sandbox. One limit stays: a job can swap a folder for a link
  between the check and the open.
- After a cell whose thread still runs, or after the heap guard closed the REPL, the recorder refuses each later
  call, and the harness stops the turn. The error of the call gives the reason. The thread of the cell can still run
  in the JVM, but it cannot reach a handler. A full REPL starts a new REPL instead (6).
- The recorder chooses the id of a call and commits its intent under one lock. So two calls of one cell on two
  threads cannot get a false refusal. Today only a thread that did not stop can make a second call, and in phase 5
  `llmQueryBatched` can too.
- `forward` gives a `DspyError` when the copy of the workspace fails, and it deletes the part of the copy. The copy
  leaves out a named pipe, a socket and a device, because the open of a named pipe can wait with no limit. On JDK 21,
  `Files.copy` clones a file on APFS and on a Linux file system with reflinks, so the copy costs mostly the walk.
- An exception during a call stops the turn with its reason and closes it with `TurnEnded(Crashed)`, as a repair does
  (4.4). So the journal of a call is always one turn. The stop comes first, because the kernel starts a new turn for
  an input that no step saw.
- Only the status says that a step is the last one, and the code of that step does not run.

The first live run of phase 4 on 2026-11-09 added these rules. It used a private OpenAI-compatible endpoint with an
open model of 27B parameters that sends its reasoning apart from its text:

- The task of the policy shows the source of the preamble. Before, the model knew `submit` only from the
  instructions, so it wrote `submit(13)` for `submit(answer: String)` and lost a step to a compile error.
- `PolicyStep` has the output field `reasoning` with the type `Reasoning`, as `ChainOfThought` has. For a model that
  declares native reasoning, the prompt has no such field, and the adapter fills it from the reply. A model with no
  native reasoning writes the field. So `Acted.reasoning` holds either one. Before, it was always empty.
- Each message of the history has an empty `reasoning`, because the window keeps no thought. With no such key, the
  adapter shows the text `None` for the field, as DSPy does, and a model can copy it.
- The port declares no capability for a server that is not OpenAI. With `LmCapabilities(reasoning = true)`, dspy4s
  sends its default effort `low`, and this server obeyed it: the reasoning of a step fell from 9,000 to 27,000
  characters to 100 to 400, and a call took 1 to 2 s in place of 20 to 60 s. One task needed two more steps, because
  of a compile error.

**The first version (phase 5).** Phase 5 adds `Llm^` and `Children^` to a harness call. These choices were made on
2026-11-10, while the user was away, with the permission to make the proofs with no spec review first:

- The task mode gives `Llm^` and `Children^`, as 8.1 gives a rollout. `recorded` records `llmQuery`,
  `llmQueryBatched`, `rlm` and `rlmBatched`, with their arguments and their values through `Data`.
- A third leaf, `subQuery: Predict[SubQuery, SubAnswer]`, answers `llmQuery`. The names are not `Query` and `Answer`,
  because the tests have a type `Answer`. The structure of a harness has three leaves: `policy`, `finisher` and
  `subQuery`.
- `llmQueryBatched` runs at most `HarnessLimits.batch` queries at the same time on host threads, and it keeps the order
  of the prompts. A cell cannot start threads, but the host can.
- `rlm[A]` runs a child turn inside the cell. The child has its own journal, which `env.journals` gets, a new REPL with
  a preamble from `Data[A].shape` and one `String` input for each key of `inputs`, the same `policy` leaf, the window
  strategy and the same copy of the workspace. Only `submit` gives its value (5.1). `rlmBatched` runs at most
  `HarnessLimits.batch` children at the same time, and it keeps the order of the tasks.
- The budget `HarnessLimits.modelCalls` counts each policy call of the whole tree and each query of one program call.
  The finisher does not count. A policy call with a spent budget ends the turn `Failed`, and a query with a spent
  budget fails its cell.
- The depth limit `HarnessLimits.depth` is 2. The top call has depth 0. A REPL at depth d has `Children^` only when d is
  below the limit, so at the limit `rlm` does not compile. Since 2026-12-08 the default is 1 (8.2).

The proofs of phase 5 added these points, also for the review:

- `HostThreads` runs each query and each child with the context of the program call, and it keeps their trace. The
  harness adds that trace to the trace of the call after each cell, so an optimizer sees `subQuery` and the policy of
  a child. It works like `ContextPropagation.futureExecuted`.
- After one failure, an item of a batch that did not start does not run, and an item that runs is not stopped. The
  error gives the first failure in the order of the items. Since 2026-12-08 this rule holds for `llmQueryBatched`
  only: each child of `rlmBatched` runs, and a failed child gives its error in its place (8.2).
- A child has the mode `env.mode.meet(Mode.closed)`, `Owner.Cell`, and its task has the source `User`, because the
  kernel has no source for a cell. The inputs of `rlm` go in the order of their names.
- The structure is two nested pairs. The inner pair has no name, so the names of `policy` and `finisher` stay.
- `ChildTurns` gets a `ChildStart` from the harness and does not name `Harness`, so the plan has no cycle. A child and
  the top call share one path in `Harness.scala`.
- `HarnessEnv.journals` can run on several threads at the same time, because the children of `rlmBatched` end on
  several threads.

A code review of phase 5 on 2026-11-10 added these rules:

- A program call has one cancel for its whole tree, in its budget. The end of the top call closes it. After that, each
  spend fails, and the recorder of each session of the tree refuses each guest API call, so a child that outlives its
  parent cannot spend, write or exec.
- An interrupt of a program call repairs its open turn, sets the interrupt flag again, and gives an error.
  `env.journals` gets each journal in a `finally`, so an interrupted call and an interrupted child give a journal with
  a closed turn. `ScalaRepl` stops its cell when its own wait is interrupted.
- A batch that ends early, by an interrupt or by an `Error` of an item, interrupts its items and waits at most 3 s for
  them. That is shorter than the 5 s that the REPL waits for a cell to stop.
- Only the top session joins the trace of the host threads, and the join sorts the trace and the history by their
  timestamps, so the entries of the tree come in the order of the steps.
- A child checks the budget before it makes its journal and its REPL, so a spent budget starts no child.

**The review of the choices (2026-11-10).** The user reviewed the choices of phase 5 after the work. The choices above
stay, with these changes and notes:

- `rlmBatched` takes a task and its inputs for each child: `rlmBatched[A: Data](tasks: Vector[(String, Map[String,
  String])])`. With only a task text, the usual RLM pattern, one child for each part of a long text, put each part into
  the task. The task goes in full into each policy prompt of the child. An input goes into the prompt only as a
  preview of 2,000 characters, and the child reads all of it in a `val`.
- The instructions of `subQuery` are "Answer the prompt of the code." They set no length, because a cell can ask for a
  list or a long extract.
- The names `SubQuery` and `SubAnswer` stay, because the signature of a user often has its own type `Answer`, and a
  wildcard import would clash with it.
- The children of a batch share the copy of the workspace, as 8.1 says. The API reference tells the model to give each
  child its own file to write.
- The task of a child keeps the source `User` until phase 7. Phase 7 brings session ids, and with them a source for a
  parent cell and a link from the journal of a child to the journal of its parent.

**Images for a query (choice 24, 2026-12-10).** In the live session 45a2683c, the model downloaded a JPEG with a
command and could not look at it. A cell gives the model only text, and each request of the harness is text. The model
also told the person to upload the image in the chat, and the terminal client cannot do that. The model of the
session can read images, and `Message.parts` of the LM layer can hold them. The person chose a separate model call for
images, and not images in the history of the session:

- The guest API has `llmQueryImages(prompt: String, paths: Vector[String])(using Llm^, Files): String`. The model of
  the session gets the prompt and the images in one request, and the answer is text. `Llm.queryImages` has a body that
  throws, as `Shell.execOutput` has, so an `Llm` of a test or of a program needs no change.
- A path has the rules of `read`, and it can also be an absolute path in the TMPDIR of the session, where a command
  saves a download. A child has no shell, so its paths are only in the folder of the session. A call has at most 8
  paths, and a file has at most 20 MB. The first bytes of a file give its kind: PNG, JPEG, GIF or WebP. Each other
  file fails the call.
- A PNG, JPEG or GIF with a side longer than 2,048 pixels goes as a smaller copy with a long side of 2,048 pixels. The
  copy has fewer bytes and fewer tokens. A WebP file goes as it is, because the JDK cannot decode WebP.
- The request has one user message: a text part with the prompt, and one `image_url` part for each image, with a
  `data:` URI. It has the options of the model of the session, as `llmQuery` has, and no adapter. The text of the
  first output is the answer, and an empty answer fails the call.
- A model declares that it takes images: `LmCapabilities.imageInput` and `LanguageModel.supportsImageInput`. The
  official OpenAI address declares it. The model entry of a provider file can say `"images": true` or `false`, and the
  entry wins. The handler sends no image to a model that does not declare it, and the error names the field. A text
  model behind another server can drop an image part with no error, and then it answers about an image that it never
  saw.
- The Chat wire sends an `image_url` part as `{"type": "image_url", "image_url": {"url": ...}}`, the form of the OpenAI
  chat API. Before, it sent `{"type": "image_url", "text": ...}`, a form that the API refuses. The harness uses the
  chat mode for each provider, so each image call needs this form.
- `recorded` writes `llmQueryImages` with the prompt and the paths, and the answer. The journal holds no image bytes.
  The exchange file holds each request in full, so it grows by the size of the images. The answer has no taint mark,
  as the output of a command or of `read` has none (5.6). The guard gates the call as `llmQuery`, and the call is in
  `readOnlyOps`, as `llmQuery` is.
- The instructions of a work session tell the model that the person sends only text, and that `llmQueryImages` looks
  at an image file.
- `httpGet` gives only text. A body with the media type `image/*`, `audio/*`, `video/*`, `font/*`,
  `application/octet-stream`, `application/pdf`, `application/zip` or `application/gzip` fails the call, and the call
  reads none of it. A type that ends in `+xml` or `+json` is text, for example `image/svg+xml`. Another body fails when its first 8,000 bytes have a NUL byte, as in the rule of git. Before, the
  bytes of an image went to the cell as up to 200,000 characters of wrong text.

Invariants and assumptions:

1. A call with images spends at most one call of the budget, and a call that the handler refuses spends none. The
   handler checks the model and each file before `Budget.spendShared`. A law counts the calls that are left.
2. The journal holds no image bytes. `recorded` gets only the prompt and the paths. A law reads the arguments of
   `EffectStarted`.
3. A path that `read` refuses is refused, and TMPDIR is the only other place. The handler reads through `LocalFiles`,
   with one instance for TMPDIR. A law tries a secret name, a path outside the folder and a path in TMPDIR.
4. No image goes to a model that does not declare image input. A law uses a model with no capability and counts its
   requests.
5. The Chat wire form of an image is the form of the OpenAI chat API, and the Responses form stays. Laws on both wires.
6. `httpGet` never gives a binary body as text. Laws with a local server for a media type and for a NUL byte.
7. Assumption: a long side of 2,048 pixels keeps the detail that the model uses. Text only, and the person can check
   it live.
8. Assumption: the first bytes give the kind of a file. A file whose first bytes lie fails at the provider, and its
   error reaches the cell.

The outcomes of the model call are an answer, an error of the provider, and an error with no answer, for example a
timeout. Each error fails the cell with its text. The call runs on the thread of the cell through `HostThreads`, as
`llmQuery` does, so it has no new owner. The paths stay plain `String` values at the guest API, as the path of `read`
does. The handler parses each path into a checked file before the request.

**Downloads for a cell (choice 25, 2026-12-10).** After choice 24, a model got an image from the web only with a
command. On Linux a command has no network, so a model there could not get an image at all. The person chose a call
that saves a body to a file.

- `httpDownload(url: String): String` (`Network^`) sends a GET request with the rules of `httpGet`: the network of the
  session, the check of this computer, and at most 5 redirects. It saves the body to a new file in TMPDIR and gives
  the path of the file. `llmQueryImages` and a command take this path.
- The call takes each media type, and it does not decode the body.
- The name of the file comes from the last part of the path of the URL of the call. The name keeps ASCII letters,
  digits, `.`, `_` and `-`, and each other character becomes `_`. The dots at the start go, so a name is never `..`
  or hidden. An empty name is `download`. A name with no dot gets an extension from the media type, for example
  `.jpg` for `image/jpeg`. A long name keeps its extension and at most 64 characters. When a file has the name, the
  call adds `-2`, `-3` and so on.
- The call opens the file with `CREATE_NEW`. Thus it never writes through a link, or over a file that a command made.
- A body of more than 50 MB fails the call. A `Content-Length` over the limit fails the call before a read. Else the
  call stops at the limit. A status that is not 2xx fails the call with no file. Each failure deletes the file.
- The activation removes TMPDIR at its end, so a file lives as long as the activation. After a restart, a path in the
  journal names no file.
- `recorded` writes `httpDownload` with the URL, and the path as the value. The outcome has the mark `External` (5.6),
  because the file holds content from outside. The call is not in `readOnlyOps`, so its intent reaches the disk
  before the request.
- The error of `httpGet` for a binary body now tells the model to use `httpDownload`.

Invariants and assumptions:

1. The call writes only new files in TMPDIR. The handler joins the folder and a name of safe characters, and it opens
   the file with `CREATE_NEW`. Laws use a URL with `..` and with encoded slashes, and a link that has the name.
2. A failed call leaves no file. Laws use a status 404, and a body over the limit with and without `Content-Length`.
3. The network rules are the rules of `httpGet`. One function gives the answer for both calls. A law uses a host
   outside the list.
4. A file holds the exact bytes of the body. A law compares the bytes.
5. The journal holds the URL and the path, and not the body. A law reads `EffectStarted` and `EffectDone`.
6. The network handler cannot exist with no folder for downloads. `HttpNetwork.of` takes the folder as a parameter
   with no default.
7. Assumption: 50 MB is enough for an image, a PDF or an archive of a task, and the disk has room for it. Text only.

The outcomes of the call are a path, an error of the network, of the status or of the size, and an error of the disk.
Each error fails the cell with its text and deletes the file. The activation owns TMPDIR and each file in it. The
path is a plain `String` at the guest API, as the path of `read` is.

## 10. The runtime

### 10.1 The layers

A runtime enters in two places. The middle stays the same in each option, because the model writes direct-style code
and a cell needs a thread.

```text
Session host: mailbox, writer, worker start and stop, feeds     <- pluggable; first version on a plain thread
Kernel: evolve, next, decide, repair                            pure, one implementation
Worker, cell, REPL: drive on plain threads                      one implementation
Guest API handlers: LM, files, shell, network                   <- pluggable; each handler can use Kyo inside
```

```scala
trait SessionHost:
  def open(id: SessionId, config: SessionConfig): Either[DspyError, SessionRef]

trait SessionRef:
  def send(command: Command): Either[DspyError, Unit]   // into the mailbox; it does not wait for the commit
  def state: SessionState                               // the committed state
  def subscribe(capacity: Int): Feed                    // only committed entries

trait Feed:
  def poll(): Option[Either[Behind, Logged]]            // `Behind`: this client lost entries (10.2)
```

Each of the kernel functions, `drive`, `Journal` and `SessionHost` is free of the types of a runtime. So a Kyo, ZIO or
Pekko host stays possible.

### 10.2 The first session host

- **A thread and a queue.** One virtual thread for each session takes messages from a bounded mailbox, and it is the
  one writer of its journal. A worker commit puts a message with a `CompletableFuture` and waits for it. An interrupt
  of a cell thread reaches only its own wait, so the commit stands.
- **`sqlite-jdbc` for the journal.** One file for each session, at `<root>/sessions/<id>.db`. The writer holds one
  connection for the full activation, and no pool replaces it. One row for each entry, with a primary key on the
  session and `seq`. The primary key rejects a stale writer of that file. The `session` column stays in each file, so
  a copy of the rows moves a session to another file or to a server database. A JSONL file stays possible behind
  `Journal`.
- **A catalog for `list` and search.** `<root>/catalog.db` has one row for each session: the id, the owner, the parent
  of a fork, the status and the last `seq`. This row is the deterministic part of a `SessionCard`, so it is a `Fold`
  of the journal. The writer updates the row after a turn ends or when the status changes. After a crash a row can
  lag, so the host lists the folder at its start and folds each journal that differs from its row. A removal of the
  catalog file loses nothing.
- **The flush on SQLite.** Each file uses WAL, `synchronous=NORMAL` and `fullfsync=ON`. For a commit that `needsFlush`
  (4.1), the writer sets `synchronous=FULL` and then sets `NORMAL` again. `synchronous` belongs to a connection, so
  the writer holds one connection. On macOS `fullfsync` uses `F_FULLFSYNC`. On other systems it does nothing, and
  `FULL` uses a plain `fsync`.
- **The end of a session.** The writer sets a flag and then fails each message in the mailbox. A caller checks the
  flag after its put, so a message after the last drain also fails. So a call after the end gets an error, and it does
  not wait for ever.
- **A failed write.** It ends this session only. Each caller that waits gets the error, and the other sessions go on.
- **The close of a session by the host.** `LocalHost.close` and `/quit` are a crash for the open turn. Before the
  activation closes, the host fences its ticket, and also the ticket of an activation that starts. An activation that
  starts after that runs no turn, and a start that fails after it commits nothing. So the worker commits nothing after
  the close starts, also when the close makes a call of the policy fail. The turn stays open, and the next `Activate`
  ends it `Crashed` (4.4). The end of a job has no ticket, so it still reaches the journal before the writer ends
  (10.3). A live run of 2026-11-17 gave this rule: a `/quit` during a turn of a goal loop ended the turn as failed,
  and the loop went on during the close.
- **The folder of the scope.** `open` with a configuration refuses a `Home`, `Directory` or `Worktree` scope whose
  path is not an existing folder. `OpenFailed` names the path. The check comes before the lock and the file, so a
  refused open makes no journal. The harness makes the folder of a `Scratch` or a `Fork` scope, so these have no
  check. An open with no configuration has no check, so a client can still read the journal of a session whose
  folder is gone. The live sessions of 2026-11-10 gave this rule.
- **Feeds.** The writer publishes an entry only after its commit, and it never waits for a client. If the queue of a
  client is full, the writer empties it and marks the client as `Behind`. The client subscribes again, reads the
  journal from its last `seq`, and skips each entry with a `seq` that it has. So it misses nothing.
- **Timers.** A stop starts a timer for the grace period of 10.3. The timer only puts a message in the mailbox, so the
  writer stays the one place that commits.
- **The JDK.** The host needs no Kyo and no JDK 25. The checks of section 12 ran on JDK 21 and on JDK 25, and dspy4s
  stays on JDK 21 (choice 8).

One file for each session makes a session one item on disk. A person can remove or archive it as one file. A corrupt
file, a stuck transaction or a large WAL stops only one session, and two terminals need no coordination. The graph of
a session can stay in its file.

Throughput does not decide this, because an LM step takes seconds. The wait time does. The lock of SQLite has no fair
order. In the check of section 12, a writer on one shared file waited for up to 2.7 s. A shared file would need one
writer for all sessions, and that works only inside one process.

The costs: `list` needs the catalog, and a report needs the report pass of 8.6. The parent of a journal fork must stay
until each fork has copied its prefix. 10,000 rollouts also make 10,000 files of at least 16 KB. The primary key holds
the session, so a later version can put the rollouts of one optimizer run into one file. Phase 6 shows if this is
necessary.

[CODE_HARNESS_KYO.md](CODE_HARNESS_KYO.md) has the measurements and the limits.

### 10.3 The path of a hard stop

1. `Abort` arrives as a message, and the writer commits `StopRequested`.
2. The host sets the stop flag and interrupts the cell thread. The worker thread gets no interrupt, so its commits
   complete.
3. The host stops the LM transport and the process groups of the running `exec` calls: TERM, a grace period, then
   KILL.
4. The cell ends, and the worker commits the closing entries and `TurnEnded(Aborted)`.
5. If the cell does not end after a grace period, the host marks the process as unclean (protection 3 of Phase 0). The
   writer then commits the closing entries. A later commit from that worker gets a rejection.

A stop never cuts a commit, because the commit runs in the writer.

A stop also never cuts the stop of an `exec`. Each `exec` runs under `ProcessWrapper`, and the watcher of the wrapper
stops the group and the tree of the command. A signal of the handler to a wrapper that runs ends its watcher. The cell
thread gets two interrupts in a stop: step 2, and the wait of the REPL for the cell. So the handler waits for the end of
the wrapper, also after a second interrupt. Then it stops only the processes that are left: TERM, a grace period, then
KILL. An interrupt does not end the grace period either. The handler keeps a record of each interrupt, and it sets the
interrupt again at its end.

This rule came on 2026-11-21. Before it, the second interrupt ended the wait for the wrapper, and the handler sent TERM
to the wrapper during its stop. A host law then left a `sleep` with no parent, under load.

**The stop of a job.** An `Abort` stops no job, because a job must be able to outlive a turn, for example `sbt ~test`.
`StopJobs` stops jobs, and it also works with no open turn:

```scala
enum JobSelector derives Schema:
  case One(job: EffectId)
  case OfLastTurn                   // the open turn, or the last turn if no turn is open
  case All

enum JobEnd derives Schema:
  case Exited(code: Int)
  case Stopped                      // a stop mark, or the close of the host, stopped the job

final case class JobRecord(turn: Long, stopRequested: Boolean, end: Option[JobEnd] = None) derives Schema
```

1. The writer commits `JobsStopRequested`, and `evolve` marks the jobs that the selector covers.
2. The host copies the marks to its job table. It stops the process groups of these jobs: TERM, a grace period, then
   KILL.
3. A `spawn` in flight finds the mark in the job table. It does not start its process, and it returns an error.

The list of jobs is a fold of the journal: `EffectStarted` with the op `spawn` adds a job. So a stop also covers a
`spawn` that has an intent and no process yet. It also covers a `spawn` that a stop cut, whose `EffectDone` is
`Unknown`. The job table holds only the live part: the process groups, the output and the marks. `stopJob(job)` in a
cell is `StopJobs(One(job))`, and `Ended` marks all jobs.

A client has two controls:

- **Stop** sends `Abort`. If a job of that turn still runs, the client says so and offers to stop it.
- **Stop all** sends `Abort`, then `StopJobs(OfLastTurn)`. After `StopRequested`, `decide` accepts no new intent, so
  no job of that turn can start later.

**The end of a job.** When a job ends, the host commits `JobEnded` with the exit code of the job, or with `Stopped`
after a stop. The host commits it for each job, also for a job with no `report` and for a job that the close of the
host stops. The close of a session stops its jobs before its writer ends, so these ends reach the journal. A job that
ends after `Ended` commits nothing. `evolve` puts the end in the `JobRecord`, and `RecordJobEnd` gives one end for
each job. The entry holds no output, so the output of a job stays lost after a restart.

This rule came on 2026-11-15. In the live scenario store-reopen of 2026-11-10, `waitJob` in a new host gave `Lost` for
a job that ended with the code 0, because the journal kept no end of a job.

**A crash of the host.** A process can outlive its host. So each job runs under a small wrapper that holds a pipe to
the host. When the pipe closes, the wrapper stops the process group. After a restart the job table is empty. `status`
then gives the end that the journal recorded. A job with no end is `Stopped` with a stop mark, and lost with no mark:
it ran when its host crashed.

### 10.4 Distribution

Distribution comes later. "Sessions in a cluster" means three different things:

| Meaning | What it needs | Sharding? |
|---|---|---|
| Rollouts on many machines | A job queue. A failed rollout runs again. | No |
| A session on one machine, and its tools on another | A remote handler behind `Files` and `Shell` | No |
| Many sessions on many machines, addressed by id | One writer for each session, and routing | Yes |

Only a multi-user server needs the third meaning. An idle session with a clean scope has its state in the journal and
in a git commit, so it can reopen on another machine. A session in a turn cannot move.

With files, this move is a copy of one file. The host closes the file first, and SQLite then moves the WAL into it. A
copy has no fence, because each machine then has its own file. So the first machine must stop all writes to that
session. The files stay on a local disk, because WAL needs one machine.

The third meaning needs one database that all machines can reach, behind `Journal`, with the same table. The primary
key of the journal is the fence there. JDBC also reaches a server database, but no check has run one.

### 10.5 The modules

| Module | Contents | Depends on |
|---|---|---|
| `harness-guest` | The guest API traits, `Data`, `Access`, `Mode`, `Scope`, `StrategyName`, `SessionRef` and `SessionCard`. The source text is the API reference. | zio-blocks only |
| `harness-kernel` | `Entry`, `SessionState`, `evolve`, `next`, `decide`, `repair`, `reports`, `Fold` | `harness-guest`, zio-blocks |
| `harness-repl` | `ScalaRepl`, the protections of Phase 0, the note of lost names | `harness-guest`, `harness-kernel`, `scala3-repl` |
| `harness-mcp` | The early MCP server of section 6 | `harness-repl`, `harness-sandbox` for the secret paths and names, the MCP Java SDK |
| `harness-sandbox` | The profiles, Seatbelt, bubblewrap, the proxy of the host list, the allowlist of variables, and the handler of `Shell` | `harness-kernel` |
| `harness` | `Harness`, `drive`, the journal in memory, the mask of secrets, the handlers, the context strategies and the memory tree, the leaves. A strategy needs `RuntimeContext`, `DspyError` and `History` of dspy4s, so it is not in the kernel. | The modules above, dspy4s `programs` and `adapters` |
| `harness-host` | The session host, the SQLite journal, the feeds, the timers, the catalog, the jobs, and the runtime of a work session. The report pass comes with phase 9. | `harness`, `sqlite-jdbc` |
| `harness-cli` | The terminal client: the loop, the views, and the line editor | `harness-host`, JLine |

### 10.6 The first version (phase 7)

Phase 7 makes a coding agent for daily use, one session at a time. The plan is a typed skeleton: each type is
complete, each new function and method has a `???` body, and the laws are tests that fail until the bodies exist.
These choices were made with the user on 2026-11-10:

- The phase has four parts: (A) the host and its journal, with chat sessions, (B) jobs and the hard stop, (C)
  approvals, and (D) the CLI. The skeleton and the laws cover all four. The proofs go in the order A, C, D, then B,
  so a usable CLI comes before the jobs.
- The window strategy gives a chat step the earlier turns of the session: each message and its last reply, the
  newest that fit the budget, and the message of the open turn. Phase 8 brings the memory tree for long sessions.
- `Source.Parent(session, effect)` is the source of the task of an `rlm` child. It links the journal of the child to
  the `rlm` call in the journal of its parent. Each session of a program call has its own id, and `env.journals`
  gets the id with the journal.
- The CLI runs on JDK 21. Its start time is a check, and an AOT cache on JDK 25 comes only if the start is too
  slow (choice 8).
- A work session has `WorkRuntime.workMode`: local mode with no `Sessions^` and no `Children^`. `Sessions^` comes
  with phase 9, and the network of a work session comes with a recorded handler of `Network^`. So the CLI has no
  flag for the mode, and a work session has no `rlm`. `rlm` stays in program calls, with the link of
  `Source.Parent`. Changed on 2026-12-07: the opt-in mode `WorkMode.Children` gives a work session `rlm` with
  read-only children (8.2, the children of a work session). Changed on 2026-12-10: the opt-in mode `WorkMode.Open`
  also gives `Network^` and a recorded handler of `httpGet` (5.4, choice 23).
- An `exec` runs under the same wrapper as a job (`ProcessWrapper`), so a crash of the host stops it on each system.
  The time limit of an `exec` is a loop in the JVM, so after a crash nothing else stops it.
- Each chat turn gets a new budget of `HarnessLimits.modelCalls` model calls. `HarnessEffects` and `LeafLlm` take a
  function that gives the budget of the current turn, and a program call gives its one budget.

The parts of the plan:

| Part | Types and functions | Laws |
|---|---|---|
| A. The host | `SessionFile`, `Writer`, `WriterJournal`, `Feeds`, `Timers`, `Catalog`, `Rebuilt`, `catalogRow`, `SessionHost`, `SessionHandle`, `SessionRuntime`, `Activation`, `LocalHost`, `WorkRuntime` | `File:`, `Writer:`, `Timer:`, `Feed:`, `Catalog:`, `Host:`, `Work:`, `Chat window:`, `Link:` |
| B. Jobs and the hard stop | `JobTable`, `JobShell`, `ProcessWrapper`, `SandboxedShell.launch`, `SandboxedShell.stopAll`, `ScalaRepl.stopCell`, `Writer.expire`, the fence of `WorkerTicket` | `Jobs:`, `Wrapper:`, `Shell stop:`, `Stop cell:`, `Hard stop:`, `Crash:`, and the job laws of `Work:` |
| C. Approvals | `guarded`, `GuardStop`, and the client side of `Grant` in `commandsFor` | `Guarded:`, and the approval laws of `Work:` and `CLI:` |
| D. The CLI | `CliArgs`, `Line`, `parseLine`, `commandsFor`, `entryText`, `Cli` | `CLI:`, `CLI start:` |

These points are proposals for the review:

- The host trait of 10.1 is `SessionHandle`, because the guest API already has the data type `SessionRef`. It also
  has `run`, which waits for the commit, so a client can show a refusal.
- A session id is a random UUID. The root of the CLI is `<home>/.dspy4s/harness`, and its command line is
  `[--root DIR] [--session ID] [--script] [--no-memory-calls] [--list] [FOLDER]`. `--session` also takes the start of an id when only one
  session of the root has it. Since 2026-12-03, the last line of the client gives the way back (`Back`): the command
  that opens the session that the client shows again, with `--root` and the settings of the host of the client when
  they are not the defaults (`CliArgs.again`). A session whose owner is a session opens only in the controller, so
  its line names `--controller` and `/open ID`, or `/reopen ID` after its end. After a release that ran, the client
  names `/reopen ID` for the session that ended.
- A live test drives the CLI with no person (2026-11-10). With `--script`, each line waits until the session has no
  open turn, each command goes through `run`, and the end of the input waits for the open turn. So each message
  starts its own turn, in the order of the lines. A live test reads the exchange file of the session (below) to see
  each request and reply, and `scripts/live/exchanges.py` prints one line for each exchange. Until 2026-11-12,
  `DSPY_TRACE=FILE` wrote one JSON line for each model call, and O5 of [OBSERVABILITY.md](OBSERVABILITY.md) removed
  it. `scripts/dspy4s-harness` runs the CLI, and it builds the CLI first when
  a source file is newer than the class path. `scripts/live/chat.sh` runs it in the script mode, or for a
  person when its input is a terminal. Since 2026-12-03, the CLI runs from a snapshot of the class folders in
  `~/.cache/dspy4s-harness`. Before, a compile in the checkout deleted class files under a CLI that ran, and its next
  cell failed with a `NoClassDefFoundError`. `scripts/test_dspy4s_harness.py` holds the laws of the launcher.
- A study of the TUI libraries for Scala and Java (2026-11-11) found no Scala library that fits better than JLine:
  termflow uses only the alternate screen, and TamboUI and termflow bring the JLine 3 bundle, a second copy of the
  JLine packages. TamboUI, with its inline runner, is the choice for a richer client later.
- On macOS, a work session starts no walk for secret files: the profile of the shell closes the secret names with one
  rule (5.4). On Linux, the shell of each activation walks the scope once at its start, since 2026-11-15. No command
  waits for a walk before `exec` or `spawn`.
- The line editor has the screen of [CLI_SCREEN.md](CLI_SCREEN.md), phase A (2026-11-11). `Screen` reads each entry: a
  finished step goes into the history as its text and one summary line of its cell, for example `▸ Ran 2 commands, read
  1 file · 1.4 s #17`, and the reply shows in full. The step that runs is the live block, above a rule and the prompt `›
  `, with a status line such as `⠹ 9 s · step 3 of 10 · ctrl-c stops`. The status line shows a label only for a wait
  that needs a reason: the summaries of the memory (`Activity.MemorySummaries`) and a stop. The footer is a JLine
  `Status` with the folder, the mode, the model, the memory (`SessionHandle.memoryUse`), the jobs and the calls that
  wait. Ctrl-O switches the detail of a cell, `/show ID`
  prints a cell or a call in full, and Tab completes the commands. The live block is a prompt of several lines, which a
  timer redraws every 125 ms through a widget of JLine, because only a widget can change the line of a read from another
  thread. A law with a model of the screen (`FakeScreen`) shows that a smaller live block leaves no old row, and that
  Enter leaves only the line of the person in the history. The cursor is a blinking block during a turn. The script mode
  keeps the plain lines of `entryText`.
- During a call to the policy, the live block shows the draft of the step: the reasoning and the text that the model
  writes now (CLI_SCREEN.md, 13). The host keeps the draft of the call that runs (`Drafts`), and a client polls it
  through `SessionHandle.draft`, as it polls the activity. The draft never goes into the journal. The stream of the
  policy is a preview, so a step does not depend on a client. Since 2026-12-03 the policy has no fallback adapter (9),
  so a step makes one model call and has one draft.
- Each activation writes the HTTP exchanges of its model calls to `<root>/sessions/<id>.http.jsonl`
  ([OBSERVABILITY.md](OBSERVABILITY.md), 4, 2026-11-12). A request line has the exact body, the session, the `seq`
  before the call and the predictor. A reply line has the status, the headers, and the body or each line of the
  stream. The mask of 5.6 covers each text. `DSPY_EXCHANGES=off` turns the file off.
- `dspy4s-harness --inspect` serves the inspector of a root on 127.0.0.1:7411 ([OBSERVABILITY.md](OBSERVABILITY.md),
  5). It only reads: a list of the sessions, a session as a tree with each exchange after its entry, three views of
  each entry (card, Scala and JSON), the raw rows, and the follow of a session that runs. The page of one exchange has
  a chat view, the exact request and reply, and a diff against the earlier request of the same predictor. A read-only connection to a
  closed SQLite file with WAL made a `-wal` and a `-shm` file that stayed, so `SessionFile.readOnly` now opens a file
  with no `-wal` file with `immutable=1`.
- Until a real configuration file exists, the CLI reads its variables also from `<home>/.dspy4s/harness/.env`
  (2026-11-10). It reads this file also with another `--root`, so a live scenario with a temporary root finds it. A
  variable of the process wins over the file. The base URL and the key are the exception: both come from the file when
  the file gives one of them, else both come from the process. So a key of a shell never goes to a base URL of the
  file. The mask covers the secrets of the process and of the file.
- `HostError` holds a rejection, a failed write, the end of a session, a fenced activation and an open that failed.
  `WriterJournal` gives a rejection as a `Rejection`, and it throws for the other errors, so `drive` stops and the
  turn stays open, as after a crash.
- The grace period of a hard stop is 5 seconds, and a mailbox holds 256 messages.
- The recorder calls `guarded` for each call of each session. A program call has `Guard.allowAll`, so it does not
  change.
- A work session reuses `HarnessEffects`. The REPL lives as long as the activation, so a value of a turn stays for
  the next turns.
- A chat turn has its own task, `WorkRuntime.chatTask`: the folder of the session, the rules of its shell and the
  files of the project. When a rule of the guard of the session can ask, the task also has `Controller.approvalRule`:
  the person types `/allow`, and a message refuses the call (2026-11-19). The instructions of the policy come one time,
  in the system message, so the task does not repeat them (2026-11-12). The controller gets its own instructions as
  the instructions of its policy (`WorkRuntime.policyOf`), and its task holds only the home folder.
  The task is typed parts (`WorkTask`): the folder, the approval rule, the shell, the files of the project and the
  goal with the rule of its owner. `WorkTask.render` gives the text and an outline with a label for each part
  (docs/signatures/PROMPT_FORMS.md, 2026-11-29). The text is the same as the text of the builders before the parts.
  A chat turn ends with a step with no code, so the task has no text about input fields and no text about `submit`.
  Before this rule, a chat turn had the task of a program call, which told the model to give the result with
  `submit`. The live sessions of 2026-11-10 gave this rule.
- The task of a chat turn with a shell also gives the limits of the shell, from the profile of the activation
  (`WorkRuntime.shellWords`, `Profiles.words`): the places that a command and the file calls can write, the control
  paths with their notes (choice 19), the closed paths and the network. It tells the model to stop and tell the person
  when a task needs a write that the shell refuses. In the live session 00429ec8 (2026-11-11), each `git worktree add`
  failed with "Operation not permitted", and the model used three steps to find the cause.
- The task of a work session also holds the files of the project (`ProjectFiles`), after the shell rules and before a
  goal: `AGENTS.md`, then the first of `README.md`, `README`, `README.rst` and `README.txt`, at the top of the folder.
  The activation reads them once through the file calls of the session, so the rules of `read` apply, and the task
  stays the same during the activation. A change of a file shows after a reopen. Each file has at most 8,000
  characters, cut at a line end, with a note that gives its size and names `read(path)`. The text tells the model to
  do what `AGENTS.md` says when it agrees with the rules above it. The controller gets no files, because it works in
  the home folder. In a live session (2026-11-12), the model used one more step to read the README with a cell.
- The task of each session that the person talks to holds the manual of the harness (`Manual`, the requests of
  2026-12-01 and 2026-12-02, session 824430d9). It has a core: what the harness is, what makes it different from
  other agent harnesses, its words, its limits and its setup (`Manual.Core`). Then it has the commands of the client,
  how the controller and the work sessions work, the ways to start the client and the usage text of the command line
  (`Manual.usage`, which `CliArgs.usage` is; the client prints it after an argument that is not right, also for
  `--help`, which is not a flag). Last, it names the pages of the full manual (`Manual.Pages`). The model explains
  the harness from it, and tells the person what to type or which flag to pass. Only the person types a command or
  passes a flag; a later step can let the model run some commands. The controller gets `Manual.forController`, and a
  work session of the person gets `Manual.forWork`, after the files of the project and before the goal. Each one
  starts by telling the model which kind of session it is. A session of another session gets no manual, because the
  person does not talk to it, and each of its calls would pay for the text. harness-cli depends on harness-host, so
  `ViewLaws` checks that each manual names each command of `/help`, holds the usage text and names each way to start
  the client.
- The full manual is the pages of site/docs/harness. The build puts them in the resources of the harness module, with
  the files of the cells that they include, and a cell reads a page or one part of a page with `manual(topic)`, a
  call of `Turn` that needs no capability (`HarnessManual`). The empty topic gives the list of the pages and their
  parts, a page (for example `memory`) gives the start of the page and the list of its parts, and a page and the title
  of a part (for example `sessions/Scopes`) gives that part. The model sees at most `HarnessLimits.maxObservation`
  characters (16,000 by default) of the output of a cell, so a longer text comes in pieces (`sessions/Scopes#2`), and
  the end of each piece names the next one. The size of a piece comes from the limit of the session
  (`HarnessManual.pieceChars`, the review of 2026-12-09, finding 13). In a live check of 2026-12-02,
  `manual("memory")` gave all of the page, and the model saw only its first 4,000 characters. A law keeps each answer
  below the limit, for each limit of a cell output. The journal records each call as
  a read-only operation. An audit of the pages against the code (2026-12-02)
  found 13 stale or false facts, which were fixed before the model read the pages.
- Phase 2 of the manual (the request of 2026-12-02): a cell runs some commands of the client with `command(line)`, a
  call of `Turn` with no capability. The person chose the set and the approval. `/status`, `/config`, `/jobs`,
  `/reasoning` and `/goal` show a state, so they run at once. `/reasoning LEVEL`, `/goal set TEXT`, `/goal off` and
  `/inspect` change something, so they wait for the person: the guard of a session of the person and the guard of the
  controller have the rule `ClientCommand.AskRule` (`WorkRuntime.personGuard`, `Controller.guard`). The person keeps
  `/goal on` and `/close`, because the kernel starts a goal loop only for the person (`Rejection.NotPerson`) and
  refuses `/close` while a turn is open; the person keeps `/allow`, `/stop`, `/stopall`, `/stopjob` (a cell has
  `stopJob`), the navigation and the commands that change only the client. `ClientCommand.kindOf` sorts a line, and
  the recorder gives each call the arguments `line` and `kind` (`view` or `change`), so the guard tells them apart. A
  line that a cell cannot run fails with the reason and leaves no record. Only a session that the person owns (owner
  `User`: a work session of the person, or the controller) can run a change (`JournalTurn.command`). A session of
  another session keeps `defaultGuard`, so its task has no text about `/allow`, and it runs only the views; the kernel
  counts it as a session with a person (`Owner.hasPerson`), so a guard rule alone would not stop its change. The client runs the line with its own parser, views and `commandsFor` (`ModelCommands`), and gives the host
  this as `WorkEnv.client` (`ClientCommands`), because harness-cli depends on harness-host. A session that was made
  before this change keeps its old guard, so there a change runs with no approval.
- The names of the commands of the reasoning (the request of 2026-12-02): `/reasoning [LEVEL]` shows and sets the
  reasoning effort (until then `/effort`), and `/reasoning-display [off|line|short|full]` shows and sets how much of
  the reasoning the client shows (until then `/reasoning`). The footer says `reasoning low`. An old name, or a view
  after `/reasoning`, gives a hint and sends nothing. Each command reports what it did or why it did nothing: a command
  that would change nothing (the same effort or goal, `/goal off` with no loop, `/stop` or `/stopall` with nothing to
  stop) says so and sends no command (`noChange` of the client), for the person and for a cell.
- The request of a call to the policy (2026-11-12). A measured request had no description of a field, the memory as a
  fake first step of the history with an empty reply, and the large fields after the history. So each later step
  reused only 256 of about 3,200 tokens from the cache of the endpoint.
  - Each field of the policy has a description (`Harness.policyFields`), and each policy has the signature of
    `Harness.policySignature`.
  - The view of the memory is the input field `memory`, and the history holds only the steps of the open turn.
  - Each message of the memory log starts with its speaker: `The person wrote:`, another sender (`Window.speaker`),
    `The model ran a cell:`, `The model wrote a failed step:` (9) or `The model replied:`. The summary instructions
    keep who wrote each part. In session
    70e1947a (2026-11-11), the model read its own earlier reply in the memory as its instructions. A new text of a
    message gives new keys of the store, so an existing session builds its lines again one time.
  - The policy adapter moves the fields `task`, `apiReference` and `memory` to the end of the system message
    (`PolicyAdapter.moved`). The steps of the turn and the last user message, with the status and the observation,
    come after it. So each request of a turn starts with the same messages, and the endpoint can reuse them from its
    cache. An empty field does not move, and a request that does not match stays as it is. The chat adapter of DSPy
    does not change.
  - The chat adapter strips the white space at the two ends of the whole user text, as `strip()` in DSPy. `memory` is
    the last fixed field, so the text of the fixed fields alone loses the white space at the end of the memory. The
    last message keeps it, because the status comes after it. So the rule accepts white space after the fixed fields
    up to a blank line, and it removes all of it. In the live sessions of 2026-11-15 and 2026-11-16, 17 policy
    requests had a memory line that was cut after a space. The first rule wanted an exact blank line, so each step of
    those turns kept the fixed fields after the history, with no reuse from the cache. With an empty memory, the first
    rule also left a line end at the start of the last message. Fixed on 2026-11-22.
  - Since 2026-11-29 the adapter does not cut the text of the chat adapter ([PROMPT_PARTS.md](PROMPT_PARTS.md), 4.4).
    It formats the prompt with no fixed field, and it adds the fixed fields that are not empty to the end of the system
    message (`PolicyAdapter.format` and `withFixed`). The chat adapter leaves out a field that has no value, so no other
    message has a fixed field, and no request can keep them after the history. Where the rule `moved` matched, the
    request is the same (laws P6 and P7 in `PolicyPromptLaws`).
  - A live run with two turns after these changes: the endpoint reused 3,072 of 3,418 prompt tokens at the second step
    of a turn, and 3,072 of 3,443 at the first step of the next turn. Each instruction text came one time.
  - Since 2026-12-09 the memory goes to the start of the first user message, and only `task` and `apiReference` go to
    the end of the system message ([PROMPT_PARTS.md](PROMPT_PARTS.md), 4.4). The OpenAI endpoint of the live sessions
    de4b77a3 and 0bac937d reused only a system message that it saw before, so the first step of each turn, with a new
    memory, had no cached token. Now the system message is the same in each request of a session (law P7).
  - The policy takes no demos (the review of 2026-12-09, finding 14). The chat adapter puts the demos before the
    request, so the first user message would be a demo, and the memory would go into it. `PolicyAdapter.format`
    gives a `ConfigurationError` for an invocation with demos, before a request goes out.
- The job table belongs to the open session in the host, not to the activation, so a new activation keeps the jobs.
  `spawn` finds its `JobId` from its own open effect in the journal. `stopJob` is `StopJobs(One(job))`, and the table
  gives the end of a job with `report` to the host, which posts the message to the writer.
- `CatalogRow.parent` is the parent of a journal fork. Phase 7 makes no fork, so it is `None`.
- The `test->test` dependency of `harness-host` and `harness-cli` on `harness` lets their tests use the scripted
  effects and models of the tests of `harness`.

**The review of the plan (2026-11-10).** A subagent that read the skeleton and the laws, and not the conclusions of
the plan, found 15 gaps. The four choices above about the mode, `rlm`, `exec` and the budget came from it. These
rules of the plan came from it too:

- A ticket belongs to one activation, and `activate` gets the `WriterJournal` with that ticket. So the fence after a
  hard stop also reaches the commits of the effects and of the recorder of a stuck activation.
- The grace timer calls `Writer.expire` with the turn of the stop. The writer checks and closes that turn on its own
  thread, so the timer never touches a later turn that the same worker runs.
- The hard stop has its own operations: `ScalaRepl.stopCell` stops one cell and keeps the REPL, and
  `SandboxedShell.stopAll` stops the running `exec` calls. An interrupt of the thread of an `exec` stops its process
  tree first.
- The job table starts each process on one launcher thread for its life. On Linux, `--die-with-parent` stops a
  process when the thread that started it ends, and a cell thread ends with its cell. `sync` returns at once.
- `LocalHost` holds an exclusive lock on `<root>/sessions/<id>.lock`, so a second host gets `OpenFailed` for an open
  session. The catalog has a busy timeout, and a failed write of the catalog never ends a session.
- `rebuild` gives a result for each file, so one bad file does not stop the start of the host. The file has a column
  `required`, so a reader skips a row that it cannot decode when the row is not required (4.1). The writer gives the
  next entry the `seq` after the largest `seq` of the file.
- `open` takes `Option[SessionConfig]`: `None` keeps the configuration of the journal, and a mode above the ceiling of
  the session gives `OpenFailed`.
- A feed has an end, so a client ends after `Close` or a failed write.
- The laws of a stop now send the stop while a turn is open, check that the processes end, and use a latch in place
  of a sleep. The report of a job waits for a file that the test makes, so its order is fixed.

**The review of the proofs of parts A, C and D (2026-11-10).** A second subagent read the bodies of the host, of the
approvals and of the CLI, and found 12 defects, most of them with a probe. Each fix has a law that failed first. The
rules that came from it:

- A session has one end, `shutdown`, for each path: `Ended`, a failed write, and the close of the host. It runs once,
  and it closes the activation, stops the jobs, ends the writer and frees the lock. After it, a commit starts no
  worker. A failed write calls a hook of the writer, so the session ends, and a reopen in the same host works at once.
  `LocalHost.open` waits for an ending session with no lock of the host held.
- A failure of the turn machinery ends the turn and waits for the next command: the harness sends `Abort`, so the
  waiting messages count as seen, and then commits the end of the turn. A failed activation and an exception of the
  effects never start the same turn again by themselves. After a fatal error, no worker starts again.
- The ticket of an activation exists before the activation, so a stop while a REPL starts gets its grace timer.
- `JobTable.close` waits for each stop, also for a stop that `sync` started, and a second close does nothing. The report
  of a job waits for the end of its output.
- The recorder compares the arguments of a call with the mask, as the journal holds the pending rule and the grant. The
  first rules of 5.5 cover `spawn` too.
- A message after the last step of a turn belongs to the next turn in the window, as in the kernel.
- The CLI uses `Secrets.known`, so a short placeholder key is not a known value. It ignores an empty line, removes the
  control characters of each text, reads the state before its feed, and gives the exit code 1 after a failed write.
- The guest API label of the journals is `phase-7`.

**Part B: the jobs and the hard stop (2026-11-10).** Each rule has a law that failed first.

- `exec` and each job run under `ProcessWrapper`, a bash script that holds a pipe to the host. The end of the pipe is
  the one signal of a stop: the host closes it, or the host crashes. Then the wrapper stops the process group of the
  command with STOP, reads the tree of the command from `ps`, and gives TERM to the group and the tree, then CONT. It
  waits until no process of them runs, at most the grace period and one second more, and gives KILL. The wrapper ends
  after the stop, so the end of the wrapper is the end of the stop.
- The tree is necessary on Linux. bwrap puts the sandbox in a new session (`--new-session`, against TIOCSTI), so the
  group does not hold it. A stop during the start of bwrap killed the first bwrap before `--die-with-parent` of the
  second one worked, and the sandbox and its command stayed. In the container, a stop 5 ms after the start left the
  processes in 2 of 4 runs. The STOP comes first, so no new process starts between the read of the tree and the TERM.
- The wait does not count a zombie. A JVM that is PID 1 with no init does not reap its orphans.
- The host sends no signal to a wrapper that runs, because a TERM to the watcher of the wrapper stops the stop.
  `stopAll` and the job table only close the pipe. After the end of the wrapper, the host stops each process that it
  saw and that still runs.
- A stop cuts a long policy call. The LM call runs on a thread of its own through `PolicyRunner`, and the stop of the
  activation cancels it. The update of the derived data of the strategy stays on the worker thread. A call that a stop
  cut fails, and `drive` then commits no `TurnEnded(Failed)`: the next round ends the turn `Aborted`. A stop that comes
  before the call starts is in the journal, so the call reads it and stops too.
- `ScalaRepl` reads the stop of the turn (`stops`) while it waits for a cell, and the reset of the stop flag moved from
  the cell thread to `dispatch`. So a stop just before the start of a cell also ends the cell, and the REPL stays.
- The laws of `harness-host` also run on Linux: `MODULE=harness-host scripts/sandbox-linux/run.sh`. That run found the
  start race of bwrap, and a law of `list` that read the row before the end of the turn.
- The blueprint gives the complete phases no row of their own, because they can use each other. A row made flat edges
  between them, and dot failed on a flat edge with a label when phase 7 became complete.

**The gaps of the terminal client (2026-11-10).** A review of the CLI after phase 8 found eight gaps. One gap was
against 10.3. After a Stop, the client must say that a job of the turn still runs, and it must offer a stop. The other
gaps were features that a person needs. Each rule has a law, and a live run in a real pseudo-terminal checked the
rules together (12).

- `SessionHandle.jobStatus` gives the status of each job from the job table. After a turn that ends `Aborted`, the
  client names each job of that turn that runs and has no stop mark. It also gives the command that stops the job.
- A job has one name: the cell and the number of its `spawn`, for example `12.0`. The report of the host and the
  model (`JobId(12, 0)`) use the same two numbers. `/jobs` lists the jobs, and `/stopjob 12.0` sends
  `StopJobs(One(job))`.
- A pending call has one number: the `seq` of the last entry that asked for it. The prompt and `/status` show the
  number, and `/allow N` grants that call only while it is pending. The number of a call does not change when other
  calls change. `/allow` with no number still grants each pending call.
- The stop notice offers only `/stopjob`. `/stopall` stops the jobs of the newest turn, and a new turn can start after
  the notice.
- `/status` shows the folder, where the turn stands, the pending calls, the active grants with their lifetimes, and
  how many jobs run. `/config` shows each setting that acts on the session and on its turns: the session, the
  model, the mode, the guard, the grants, the limits, the sandbox and the files (2026-11-16). The client printed one
  line at each `StepStarted`, so the person saw that the model worked during a long model call. The status line of the
  editor now shows this with a spinner and the time, so the client prints no line at a `StepStarted` (2026-11-11). The
  call to the model has no words: `/status` says `Step 2 of 30.`, because "the model works" read as a claim that the
  model is correct, and a study of seven harnesses found that most of them show no words there.
- The client shows the reasoning of a step, each line after a bar. `/reasoning-display off|short|full` (until
  2026-12-02, `/reasoning`) sets how much the next steps show. `short` is the default, and it shows the first 400 characters.
- Each text of the client goes through `printable`. It removes control characters, and it makes a mark of the
  direction of the text visible. A command or an argument that a model chose shows in quotes on one line. It has an
  escape for each control character, each format character and each surrogate with no pair. So a model cannot hide a
  pending call, and it cannot change the terminal.
- The catalog row also has the folder, the time of the last entry and the first message on one line. The journal
  fixes each field, so the row stays a fold. The fields have no default values. So a row of an earlier catalog does
  not decode, and `rebuild` folds its journal again. The cut of the first message keeps whole characters, because a
  JSON writer refuses a surrogate with no pair.
- `--list` prints the sessions, the newest first, and each journal file that it cannot list, with the reason. It
  opens no session, and it makes no file in a root with no journals. Since 2026-12-03 (`SessionList`), `--list` shows
  only the sessions of the folder with a message, one line for each: the shortest start of the id that `--session`
  finds (8 characters or more), the time since the last entry, the status when it is not idle, and the first message.
  Notes count the hidden sessions and the journals that do not open. `--list --all` shows each session in a group of
  its folder, with the reason of each journal that does not open. `--resume` shows a picker of the same sessions
  (`Picker`), as `claude --resume` does: the arrow keys move, a typed text searches, Ctrl+A switches to each folder,
  Enter opens the session, and Esc ends with none. `/sessions` in a client with a desk prints the form of
  `--list --all` (`SessionList.deskText`) in place of the cards of `cardText`. A line also shows the goal loop when
  the session has one, and the number of the files that the session made when it made a file. A new line in a name or a folder shows as an
  escape, so it adds no line to the list. A failed write of the catalog does not hide a session, because the catalog
  is a copy of the journals. `rebuild` also removes a row with no file that does not decode. `--session` takes an id, or the start of an id that only one session
  has. The journal files give the ids, so a session with no catalog row still opens.
- At a terminal, the client reads with the line editor of JLine 4, at the version of the REPL. The person can edit a
  line, and the up key gives the earlier lines. `<root>/history` keeps the lines after the mask of the secrets (5.6).
  The text of the session goes above the line of the person. In the script mode and for a pipe, the client reads
  plain lines as before. `scripts/live/chat.sh` runs the line editor when its input is a terminal.
- Enter after an odd number of `\` at the end of the line changes the last `\` into a new line, and the line goes
  on. A paste goes into the line as it is, so a pasted `\` stays. The event expansion of JLine is off, so a `!` in a
  message stays.
- The editor turns off the signals of the terminal (ISIG) and the software signals of JLine, so Ctrl-C is a key. On
  an empty line, it is `/stop` during a turn, and a hint with no open turn. On a line with text, it clears the text.
  A Ctrl-C while no read waits stays in the input, and the next read gets it. So the terminal never sends SIGINT to
  the process group, which holds the wrappers of the jobs. A wrapper that a SIGINT stopped left its command with no
  owner, and the job table then gave a wrong status.
- At its end, the client gives the terminal back before it closes the host, because that close can wait for the stop
  of jobs. It first ends a read that waits, at most for 2 s, and it writes the texts that turn off bracketed paste
  and the keypad mode. A shutdown hook does the same at a SIGTERM.
- JLine asks the terminal for its modes while it makes the terminal, and it reads the answers from the input. So the
  client makes its console before it starts the host. A line that the person types after the start of the host
  stays.
- The laws of the line editor use a `DumbTerminal` or an `ExternalTerminal` of streams. A terminal of
  `TerminalBuilder` with streams uses a pseudo-terminal of the system. That terminal drops its input at Ctrl-C and at
  the end of the stream, so its results depend on the machine.
- `/help` shows the one list of the commands, and a law parses each command of that list. The start of the client
  took 0.9 s in `CLI start:`, so the AOT cache of choice 8 stays out.

These points are proposals for the review:

- the names of the commands
- one history file for each root
- Ctrl-C as `/stop`
- the first message as the label of a session, until the goal of phase 9
- Ctrl-C as a key: it does not stop a client that hangs, and Ctrl-Z does not suspend the client

**The review of the client (2026-11-11).** A review at the highest level found 15 defects in the first version of
these rules. Ten angles found the candidates, and a verifier checked each candidate. Each fix has a law that the
change wrote before the fix. The worst defects:

- The new views printed the command of a model with its control characters. So a return could show a pending call
  as a different call.
- The approval prompt showed a command with new lines on several lines, and it removed the other control characters
  with no mark.
- A row of an earlier catalog decoded with empty fields, so `--list` showed the time 1970-01-01.
- The cut of a first message could break a surrogate pair. Then each write of the row failed, and `--list` hid the
  session.
- A paste lost each `\` before a new line, and Ctrl-C outside a read stopped the JVM.
- The end of the client left bracketed paste on.

A review of the fixes, in three parts with the cases of each part, found 19 more defects. Most of them were in the
fixes, and each fix has a law or a check in a real pseudo-terminal. The worst:

- A Ctrl-C while no read waited kept the JVM alive, but the terminal also stopped the wrappers of the jobs.
- JLine 4 gave one Ctrl-C two times: as a signal, and as a key. So a Ctrl-C on a line with text could stop the turn.
- The report of a job could cut a surrogate pair. Then the journal refused the message, and the session ended.
- `--list` called a good journal "not a journal" when the write of the catalog failed.

The rule of the report now holds for each cut of a text for the journal or for a model. These cuts keep each
character whole: the text of a value of a call, the cut of the window, the source of a compress call, and the output
buffer of a job. One set of functions in `Texts.scala` of `harness` makes each cut, and the laws `Cut:` test them. The
reader of the output of a job also keeps a character whole when its bytes come in two reads.

## 11. The kinds of state, and the questions that test them

[CODE_HARNESS_CONCEPTS.md](CODE_HARNESS_CONCEPTS.md) lists eight kinds of state. Each kind has one model:

| Kind | Model |
|---|---|
| Control | `Position`, `stopping` and `closed`: a fold of the journal |
| Record | The journal |
| Data | `SessionConfig` in `Activated`, and the store: a fold of the journal |
| Derived | A `Fold` if it is pure. A `Derivation` with a journal of its own if an LM makes it. |
| Live | The activation. Nothing outside it depends on it, and a restart makes a new one. |
| World | A handler. `ScopeRecorded` records the head, and a turn reads the world again. |
| Remote | Not modeled. The prompt cache is a benefit of a stable prefix, and a provider handle is stored as data. |
| Transient | A published event or a stream delta. It is never state. |

The answers to the scenarios of [CODE_HARNESS_CONCEPTS.md](CODE_HARNESS_CONCEPTS.md), section 5:

| # | Scenario | Answer |
|---|---|---|
| 1 | A message during a 10-minute cell | The cell does not see it and does not stop. The `Input` commits at once, and the policy reads it at the next step. |
| 2 | `sbt ~test` with `spawn`, and the turn ends | The session owns the job. It stays until `stopJob`, `StopJobs` or the end of the session. An `Abort` does not stop it. |
| 3 | A session closes and opens the next day on another machine | It is the same session: one id and one journal, which moves as one file (10.4). A new activation and a new REPL start, and the store comes back. The scope comes from `ScopeRecorded` if it was clean. |
| 4 | `val x`, then the next line throws | A later cell gets `Not found: x`, and it still sees the earlier definitions. |
| 5 | A rollout forks a session at entry `k` | A journal fork is a pointer to the parent and `k`. The workspace fork starts at the last clean `ScopeRecorded` at or before `k`. The REPL is new, and the store is the fold up to `k`. The fork has no grants. No process comes along, and the prompt prefix stays the same. |
| 6 | `rlm(...)`, and the parent crashes during the call | Both views hold: it is an effect of the parent, and a session of its own. The effect gets `Unknown`. The child gets `Crashed` at its next activation, and nothing runs it again. |
| 7 | A reply with text and no code | In a chat turn, it ends the turn. In a program call, the `finisher` leaf makes the output. |
| 8 | An approval that comes two days later | A cell never waits for a person (5.5). The answer is a `Grant` and a new turn. |
| 9 | A compaction between two steps | It belongs to no unit. The derivation runs in the background, and a step reads what is built. An `Abort` does not cut it. |
| 10 | A cell yields after 10 s | A cell does not yield. Long work is a job, so no new step runs during a cell. |

## 12. What ran

The checks used Scala `3.10.2-RC1-bin-20261015-88be2f5-NIGHTLY` and JDK 25.0.5, and the plain session host, Phase 0
and the start probe also ran on JDK 21.0.11. The code is in `tmp/design-check/`, `tmp/kyo-check/` and
`tmp/plain-host/`, and it is not committed.

| Check | Result |
|---|---|
| The kernel under random schedules, with no threads | 200,000 runs with 318,283 crashes, 223,402 stops, 70,885 late messages, 684,647 grants, 55,191 calls under a `Once` grant, 65,382 jobs and 19,289 `spawn` calls that a stop refused. The calls go through `guardCheck`: 50,606 gave a pending call, 11,733 grants answered a pending call, and 189,989 grants were repeats from a client. Each crash read the journal through the JSON codec of `Logged`: 7,785,588 entries, with no change. No run broke a checked law of 4.7. A second phase of 50,000 runs had 132,952 power losses, which cut the journal at the last flush, and no run broke a law. The 485,904 values of inputs stayed a fold of the journal. The law One journal did not run. For the law Report, only `reports` ran: 448,426 reports match the turns of an open debt. |
| The check of that check | Thirty-eight mutants. Fifteen for the kernel: keep the waiting inputs after a stop (78,443 runs fail), accept an effect of any cell (8,584), keep a late outcome (17,704), remove a `Once` grant at `EffectStarted` (45,405), keep a `Once` grant after its call (21,636), keep a `Turn` grant after its turn (117,250), keep a grant after `Ended` (48,318), let an `Abort` stop jobs (50,090), keep the jobs after `Ended` (11,205), let `OfLastTurn` reach other turns (15,957), take the list of jobs only from the live table (9,548), no flush at all (43,719 runs of the second phase fail), a flush at the outcome in place of the intent (205), no flush for `Input` (32,374), no flush for `Activated` (13,946). Eleven for approvals: nothing in `pending` (33,116), keep a pending call after a new turn (17,465), no check of a repeated `Grant` (98,346), no `Input` after an answer (14,913), the old rule of reports (140,087), a debt that never closes (105,531), a debt that closes on a reply (46,407), a pending call in a session with no person (33,430), a grant above a deny rule (14,216), the first rule wins (39,446), and a goal check while a pending call waits. Only the fixed flows find the last one: 6 turns in place of 1. Six for the values: a wrong field in a preamble (17 problems), a preamble with no givens (2), a host that reads with `Schema` (1), no values in the state (138,589 runs), values in the store (138,589), and a fork with no values (138,589). Six for the plain session host: no drain at the end, no answer after a failed write, no timer, a writer that waits for a client, a silent drop, and a publish before the commit. Each one fails a fixed flow of the host. |
| `drive` with scripts | A chat answer, `submit`, the step limit of both kinds, a failed cell, a failed LM call, a stop during a cell, and a crash during a cell give the expected journals. |
| The fixed flows of an approval | A session from `start` asks, the person approves, and the owner gets two reports, the last with the result. A repeat of the `Grant` commits nothing, also after the call. A typed message after the result gives no report. A session asks a plain question, the person answers by typing, and the owner gets the result. A new message of the owner opens a new debt, and the end of a session that owes gives a report. A session with a goal uses one turn while it waits. A child and a rollout get a plain error. `Verdict` is a semilattice, `verdict` is a homomorphism from `Guard`, and a grant never widens a deny rule. |
| A denied call in a real REPL with safe mode, with a stub of the handler | With no `catch`, the cell stops, and a later cell does not see its `val`. With a `catch` of `NeedsApproval` or `Exception`, or with `scala.util.Try`, the cell continues and keeps its values. Safe mode rejects `NeedsApproval(...)` in a cell. |
| `Mode` | The semilattice laws hold over 81 modes. A meet with `Mode.closed` never gives `Sessions^`, and it keeps `Children^`. |
| Modes as givens in a real REPL, with capture checking and safe mode | Read-only mode: `read` compiles, and `write`, `exec`, `spawn`, `stopJob` and `tell` do not. Controller: `tell` compiles, and `write`, `exec` and `stopJob` do not. Local: all compile. Read-only also rejects `rlm` and `start`. Controller: `rlm` and `start` compile. Closed: `rlm`, `write` and `exec` compile, and `start` and `tell` do not. `rlmBatched` follows `rlm`, `waitJob` needs `Shell^`, and `llmQueryBatched` compiles in all four modes. |
| Safe mode in the same REPL | It rejects `asInstanceOf`, the name of the host, `caps.unsafe`, `@assumeSafe`, `Thread`, `Future`, `CompletableFuture`, `Executors`, `System.exit`, `System.currentTimeMillis`, `System.nanoTime`, `System.getenv`, `sys.env`, `java.io.File`, `java.nio.file.Files`, `scala.io.Source`, `Runtime`, `Predef.println`, `java.util.Random`, `UUID.randomUUID` and the `Schema` of zio-blocks. It allows `java.time.Instant.now()`, `java.time.Clock`, `scala.util.Random`, `Math.random()` and `Object.hashCode`. |
| The JSON codec of `DynamicValue` | 19 of 30 kinds of value change or throw. `Long(5)` comes back as `Int(5)`, `Double(2.5)` as a `BigDecimal`, a `Variant` and a `Map` as a `Record`. NaN, the infinities and a record as a map key throw at the encode. A `GuardRule` with `Exact` matches its call before the codec, and it does not match after the codec. |
| The lost names from the journal, with the parser only | 51 cells: 21 that cover patterns, givens, extension methods, imports, enums, types, a name that a later cell defines again, a compile error and a failure at run time, and 30 from a model. The parser read the 44 cells that completed in 9 ms. It found each name that the old REPL completes and a new REPL does not, apart from the names that the REPL makes: `res0`, the wrapper objects and the names of anonymous givens. It also found two types that the completion of the REPL does not list. The names of the 7 failed cells were absent from the old REPL too. |
| The environment of a command and the mask of secrets, with fake values | With all variables, `env` showed 3 of 3 secret variables, and with the allowlist of 5.6 it showed 0. A normal command ran, and a secret name that a session adds did not go through. The mask hid a key that a command printed from a file, and a key in JSON. On 100,000 random texts, no known value stayed, and a second mask changed nothing. A key cut across two lines and a key in base64 stayed. |
| A read-only task type, `A ->{caps.any.rd} B`, in a real REPL on JDK 21 | Pure work and a local `var` in one task compile and run. A write, `exec`, `store`, an LM call and a shared `var` are rejected. A plain `read` is rejected, because the task captures the object of the preamble. A `read` through a view `Files^{files.rd}`, in a block or in an earlier cell, runs with no hang, and a write through that view is rejected. |
| `submit` in a real REPL, on JDK 21 | 12 cases. `submit` records its value and throws a `ControlThrowable`. A `catch` of `Exception`, `Try` and `finally` let the signal through, and safe mode rejects `NonFatal`. After a `catch` of `Throwable`, a `store` and a second `submit` got a refusal, and the first value stayed. A `store` before `submit` happened, and a `val` of that cell was gone in the next cell. |
| The early MCP server on the MCP Java SDK 2.1.0, with a real REPL, on JDK 21 | 35 calls of `run_cell` with prints, definitions, a compile error, an exception, and a library that prints to stdout during a cell and 50 ms after it. With stdout as the wire and no rule: 6 calls worked, and after the late print each later call timed out. With the rule of section 6: 35 of 35 worked, with a median of 14 ms for each call. |
| A model value with the name of a given of the preamble | `val files`, `val state`, `val shell`, `val llm`, `val peers` and `val children` did not hide the capability from a later cell. |
| `Data` with `decode`, in a real REPL | Enums, sealed traits, recursion, mutual recursion, generic types, tuples, named tuples and maps come back equal through the journal text. The compiler rejects capabilities, functions, `Any`, plain classes, iterators, lazy lists and mutable buffers. |
| The laws of `Data` on random values | 300,000 values, with 0 failures. The first run found that the reader rounds a number to 34 digits. |
| The forms of `Data` and `Schema` | Of 13 kinds of value, 7 differ, and each reader fails on the text of the other. A plain record, an enum case with fields, a `Map` with string keys, a `Set`, an `Instant` and a tuple have one form. |
| A child from a `shape`, in two real REPLs with capture checking and safe mode | 15 kinds of value: records, `Option`, enums, nested types, recursion, mutual recursion, generic types, reserved words, maps, tuples, named tuples, `Either`, `Set`, `Instant` and sealed traits. 13 go from the parent to the child and back, and they come back equal. 2 give the plain error of 5.1. |
| A program call in a real REPL | The host has `In` and `Out`, and the REPL has only the preamble. The cell sees the input fields as typed values, a wrong argument is a compile error, and `Data[Out]` reads the value. `Schema[Out]` fails on the same text. A new REPL with the same text gives the same output. |
| Cells that models wrote, from 30 tasks | Haiku and Sonnet did not know the design, and each wrote the 30 cells twice. A local model wrote 8. See the table after this one. |
| `Schema.derived` inside an inline of the guest API | In a capture-checked cell, the compiler crashes with `RecursionOverflow`, and the exception stops the process. |
| `parallelMap(items)(f)` on real threads, in a real REPL with the stop flag | The work runs at the same time: 8 tasks of 200 ms took 389 ms, and 16 took 591 ms with a limit of 8. The results keep their order, a failed task waits for the others, and a stop ended a loop and a blocked call in a task, with no task left. It has three problems. A task that uses a `val` of its own cell hangs until the stop, and so does a `def` of the cell that holds the call. A thread dump shows the cause: the cell runs in the class initializer of its wrapper object and waits for the tasks, and each task waits on the class initialization monitor of that object. The capture checker accepts a local `var` that tasks share, and 8 tasks gave 840,409 of 1,600,000 updates. It also accepts two tasks that write with one `Files^`. |
| Batch calls and job calls in the same REPL | `llmQueryBatched`, `rlmBatched`, `waitJob` and `spawn(..., report = true)` compile, and a batch has no hang with a definition of its cell. Their handlers are stubs. |
| The second try, with the parser of the compiler | After a failed second part, a later cell cannot use the class, as a term or as a type, and it can define the name again. A class that needs a `val` of its cell compiles only with no split, so the host does not split each cell. |
| A session host on `kyo-actor` with threads | 2,000 sessions with a stop at a random time: no violation ([CODE_HARNESS_KYO.md](CODE_HARNESS_KYO.md), 4.1). |
| A commit through `kyo-actor` to SQLite | About 140 µs from a plain thread and back, with no full flush of the disk cache. |
| A plain session host against a session host on `kyo-actor` and `kyo-sql-sqlite`, each with one SQLite file for each session, on JDK 25 | Both: 2,000 sessions with a stop at a random time and the disk equal to the live state, and SIGKILL in 20 rounds with no lost answer and no corrupt file. A normal commit: 49 µs against 355 µs. A commit with a flush: 4.2 ms against 5.1 ms. 2,000 open sessions: heap +15 MB against +35 MB. The two hosts have 80 and 75 lines, with no feeds and no timer ([CODE_HARNESS_KYO.md](CODE_HARNESS_KYO.md), section 9). |
| The pool of the Kyo driver | It replaces an idle connection, by default after 10 minutes, and `fullfsync` goes from 1 to 0 with no error. With an idle time of 2 s, a commit with a flush went from 7.5 ms to 2.0 ms. |
| The plain session host of 10.2 on JDK 21 and on JDK 25 | 2,000 sessions one after the other and 256 at the same time: no problem, and the disk equals the live state. SIGKILL in 20 rounds: 35,736 and 61,326 commits with an answer, none lost, and no corrupt file. A normal commit: 59 µs and 66 µs. A commit with a flush: 4.0 ms and 4.4 ms. With the feeds, the timer and the rules for the end, the host has about 145 lines. |
| The plain session host with fixed flows | A call after the close gets an error. A failed write gives the error to the caller, and another session goes on. A cell that ignores a stop ends at the timer, and later commits from its worker get a rejection. A client that reads too slowly does not stop the writer, and it gets 20,005 entries once and in order. A client saw 200 of 200 entries only after their commit. |
| The two file layouts of 10.2, with Python's SQLite 3.49.1 and not `sqlite-jdbc` | 64 writers: 5,300 commits per second and a longest wait of 45 ms with one file for each session, and 3,500 and 2.7 s with one shared file. Section 2 of [CODE_HARNESS_KYO.md](CODE_HARNESS_KYO.md) has all the numbers. |
| `PRAGMA fullfsync` in the same check | One writer: 5 to 9 ms for each commit, against 75 µs without it. |
| A flush for only some commits, with the same SQLite and one writer | A commit that flushes: a median of 4.4 ms. A normal commit: a median of 48 µs, and 266 µs right after a flush. A cell of 100 `write` calls spends 0.54 s in commits, and a cell of 100 `read` calls spends 0.03 s. |
| SIGKILL of a writer with normal commits, with the same SQLite | 50 rounds with 29,016 commits that got an answer: none lost, and no corrupt file. |
| dspy4s on JDK 25 | A compile from no classes passes, and 2,172 tests have no failures (6 skipped). |
| The Phase 0 experiment on JDK 21.0.11 and on JDK 25.0.5 | The same 43 checks pass on both, and the same 3 known problems fail. The first REPL in a JVM: 1,048 ms and 1,026 ms. The heap after 600 cells: 349 MiB and 348 MiB. |
| A new JVM up to the end of the first harness cell, with the preamble of 5.2 | JDK 21: 2.51 s. JDK 25: 2.51 s. JDK 25 with an AOT cache from one training run: 1.69 s, and the cache file has 64 MB. Each number is a median of 5 runs. |
| `sqlite-jdbc` on JDK 25 | It prints a warning about native access, and the warning names the flag `--enable-native-access=ALL-UNNAMED`. JDK 21 prints no warning. |
| The laws of `harness-sandbox` on Linux, with `scripts/sandbox-linux/run.sh`: Ubuntu 24.04, bwrap and JDK 21 on arm64, in a privileged podman container, as a normal user | 63 tests: 57 pass, and 6 of Seatbelt skip. Each probe of 5.4 gives what the profile allows. The first run found three errors, fixed here. A command made a new file `.env.new`, because a mount of bubblewrap cannot hide a name, so 5.4 now protects the secret files that exist when a command starts. The probe of bubblewrap passed in a container where each command failed. The time limit waited 2 s for a zombie when the JVM was PID 1. |
| The laws of `harness-sandbox` and `harness-host` on Linux after part B of phase 7, in the same container | `harness-sandbox`: 72 tests, 66 pass, and 6 of Seatbelt skip. `harness-host`: 78 tests, and 78 pass. The first run of the host laws found that a stop during the start of bwrap left the sandbox and its command, because `--new-session` puts the sandbox out of the process group. The fix in the wrapper (10.6) passed a stop at 0 to 1000 ms after the start, with no process left. |
| A live chat through the CLI of phase 7: JDK 21, Seatbelt on macOS, the private endpoint with the open model of 27B parameters, and a script that sends one message at a time | Five turns in 64 s, and the first model call took most of the first 44 s. `exec` listed the 3 files of the folder. A cell defined `val x = 41` and started the job `sleep 301` with `spawn`, and `waitJob` gave `Running`. `stopJob` and `waitJob` gave `Stopped`, with no process left. `/stop` during `exec("sleep 302")` ended the turn `Aborted` 0.2 s later, with no process left. The next turn computed `x + 1 = 42`, so the REPL stayed. `/quit` gave the exit code 0, and the journal has 53 entries. The run found one problem, fixed with a law that failed first: the output of the stopped cell showed the stack trace of the `InterruptedException` of the stop to the model. |
| The terminal client after the work on its gaps (10.6), with its line editor in a real pseudo-terminal that a Python script drives: JDK 21, Seatbelt on macOS, and the private endpoint with the open model of 27B parameters | 20 of 20 checks passed in the second run. A message over two lines started a turn, and `/help` and `/status` answered. A cell started the job `sleep 301` and then ran `exec("sleep 60")`, and Ctrl-C 4 s later ended the turn `Aborted`. The notice named the job, `/jobs` showed that it runs, `/stopjob 1` stopped it, and no process stayed. The up key gave the last line again. `--list` showed the session with its first message, and `--session` with 8 characters of the id opened it. The first run found that JLine lost a line that came during its questions to the terminal. After the fix, three runs that typed `/quit` at once all ended with the code 0. |
| The terminal client after the fixes of its review (10.6), in the same pseudo-terminal setup | 20 of 20 checks passed. `/help`, typed at once after the line that opens the session, answered. Ctrl-C on a typed line cleared the line, and Ctrl-C during `/wait 3` gave the hint and kept the client alive. A real bracketed paste kept its `\`, and `--list` showed it. The stop notice named the job `14.0`, and `/stopjob 14.0` stopped it, with no process left. After `/close`, bracketed paste was off, and the output had no exception. |
| The live memory metric of phase 8 (`MemoryLiveRun`): one generated chat of 60 turns with 6 planted facts, a work session for each strategy with that journal, and each question as the next turn. The private endpoint with the open model of 27B parameters, Seatbelt on macOS, and `DSPY_SUMMARY_OPTIONS` that turns off the reasoning of the summaries | The memory tree: 6 of 6 right. The window: 2 of 6 right, the two near facts, and none of the four facts of the first quarter. The window said that it had no information on a far fact, or it looked for it in the files. The first question of the memory tree took 56 s, with the build of the lines of the whole session, and the others took 1 to 9 s. A first run with the reasoning on did not end its first question in 30 minutes: one merge took 36 to 70 s with 5,000 to 10,000 reasoning tokens, and 0.5 to 0.7 s with the reasoning off (7.1). |
| A code review of phases 1 to 3 at the high level, and the fixes | 10 findings, each fixed with a test that failed first. The worst: bwrap let a command reach the UNIX sockets of the host, so the D-Bus bus or docker.sock could start a process outside the sandbox. A probe reproduced it on Linux, and a seccomp filter fixed it. The others: the MCP files read `.env`, the proxy kept the `Host` header of the client and allowed each port with no limit of connections, the secret paths missed common credential files, `Prefix` compared raw text, `decide` took an effect id two times, `AUTH` matched `AUTHOR`, each command walked the whole scope, and the preamble did not escape a name. A review of the fixes found 6 more cases, fixed too. The sandbox has 36 mutants, the kernel 27, and each one is killed. |
| A code review of phase 4 at the high level, and the fixes | 10 findings. 9 are fixed, each with a test that failed first, and 1 needed no change. The worst: `Files.local` wrote through a symbolic link to a place that does not exist, so a command could make the JVM write outside the root and outside the sandbox. The others: a cell thread that did not stop, or a REPL that the heap guard closed, ran on into the next cells; two calls of one cell could get a false refusal; a code field `null` ran as a cell; a copy that failed threw out of `forward` and left its part; a long text or code dropped the whole history; and three cleanups. The full copy of the workspace needed no change, because `Files.copy` on JDK 21 clones each file. A review of the fixes found 2 more cases, fixed too: a read through a link at the last part, and an exception that left the turn of the journal open. The harness has 70 laws and 29 mutants, and each mutant is killed. |
| A first live run of `Harness` with a real model: `HarnessLiveRun`, five small tasks, Seatbelt on macOS, a private OpenAI-compatible endpoint with an open model of 27B parameters | Run 1: 5 of 5 answers right, with 1 to 3 model calls a task and 5 to 84 s a task, nearly all in the first call, with 9,000 to 27,000 characters of reasoning. The model used `read`, `exec` and `write` well. It found two gaps: the model did not see the preamble, so it wrote `submit(13)`, and `Acted.reasoning` was empty. Run 2, after the fixes and with native reasoning declared: 5 of 5 right, 1 to 4 calls and 1 to 6 s a task. The shell task now ended with `submit` and needed no finisher. A run with a reasoning field in the prompt found that the history showed `None` for that field, fixed too. The suite runs only with `HARNESS_LIVE=true`. The harness has 74 laws and 32 mutants, and each mutant is killed. |
| The raw vLLM trace of a live call, and the Array chains of a cell | The trace showed that a cell refused `split(...)` then `take(5).foreach(...)`, so the model added the numbers by eye. Probes in the REPL, in a bare `ReplDriver` and in a plain compile found a defect of the compiler in a REPL with capture checking and safe mode, with the triggers of 6. Each REPL of the harness had it from its start: through the start cell `val host`, and through the top-level `given Data[T] = Data.derived` of the preamble. The fixes: no `val host`, a preamble with companion objects and an object for `submit` and the vals, a restart after the error that shows the defect, the hint of an explicit type, and one text of a cell for the MCP server and the harness, so the model sees the hints. The same trace showed no defect of dspy4s: the reminder of the format in each history turn, the `None` of a missing field, the note "valid Python str" of a `Reasoning` field and the absent `temperature` all follow upstream DSPy. A live run after the fixes: 5 of 5 right, 1 to 2 calls and 1 to 6 s a task, no restart, and the CSV task added the amounts with Vector code. The REPL has 41 laws with one expected failure (the defect), the harness 79 laws and 34 mutants, and each mutant is killed. |
| A task set of 30 live tasks, `HarnessTasks`, with a metric, in one workspace with a folder for each task, so one harness and an optimizer can run each task | The tasks read, parse and sum files (CSV, JSON, a log, 5000 rows), use the shell and Python, write and edit files, use the store across cells, and need dates, a regex and a median. The test code computes each expected answer from the same generated data. `TaskSetLaws` checks the metric with no model, and it found that the metric took the quotes off before the period at the end. The baseline with the private endpoint and native reasoning declared: 30 of 30 right, 1 to 6 model calls and 0 to 14 s a task, and no restart. A first run of the first 20 tasks gave 19 of 20: the model gave the 32nd Fibonacci number for the 30th. |
| A first GEPA run on the task set (`HarnessGepaRun`): the 15 tasks with an even index train and the 15 others validate, the reflection model is the model of the endpoint, and the metric gives 1.0 for a correct answer in one step, 0.1 less for each more step down to 0.5, and 0 for a wrong answer | GEPA gives a metric an empty trace for a validation run, as upstream gives `trace=None`, so the metric reads the steps from the journal of each call. The run made 120 metric calls in 15 iterations and 4 candidates in about 17 minutes. The validation score went from 0.820 to 0.900 with an instruction to finish in one cell. Two more evaluations of the seed and of the best candidate on all 30 tasks did not confirm it: the seed was right 58 of 60 times with a mean score of 0.834 and 140 steps, and the best 52 of 60 times with 0.822 and 104 steps. So the best candidate takes 26 % fewer steps, but it skips a look at the data and gives more wrong answers, and the gain on the validation set was mostly chance. The reasons: the seed already solves nearly each task, the step penalty rewards a skip of the inspection, and one score of each of 15 validation tasks cannot tell candidates apart. A next run needs harder tasks, several scores of each validation task, and a smaller weight for the steps. The best instruction also says that safe mode refuses `ChronoUnit.DAYS`; this note of the model is not checked. |
| Phase 5: `llmQuery`, `llmQueryBatched`, `rlm` and `rlmBatched` in the harness, with the leaf `subQuery`, the shared budget and the depth limit | `RlmLaws` has 14 laws: the answer of the leaf and its effect, the trace of a query, the order of a batch with at most 4 calls at the same time, the index or the task in the error of a batch, one budget for the whole tree, a typed value of a child for a record too, a child that replies with no code, the depth limit, a property of the mode at each depth, and the shared copy of the workspace. The structure has three leaves. The harness has 99 laws and 50 mutants, and each mutant is killed. A live run with the private endpoint: a task that asks for `llmQuery` got `merci` with one query, and a task that asks for `rlm` got 541 from a child, with 7 model calls in 12 s. |
| A code review of phase 5 and of the other work of 2026-11-10, by a subagent that read the code and not the conclusions, and the fixes | 6 findings, each fixed with a law that failed first. The worst: one parser state for all threads, so two restarts at the same time threw `RecursionOverflow` (3074 of 16000 calls on 8 threads), and later calls in the same JVM failed too. The others: an interrupt skipped the repair and lost the journal, a child went on after its call ended and wrote into the deleted copy of the workspace, the trace of two children came out of order, a restart came after the last step, and a child started before the check of its budget. The harness has 112 laws and 62 mutants, and each mutant is killed. After these fixes, the baseline of the 32 tasks gave 31 of 32 right answers with 77 model calls in 120 s and no restart. The model used `llmQuery` and `rlm` only in the two tasks that ask for them, and the one miss was again the 32nd Fibonacci number for the 30th. |
| The review of the phase 5 choices with the user, and the changes | The other choices stay. `rlmBatched` takes a task and its inputs for each child, and a new law shows that each child gets its own inputs. The instructions of `subQuery` set no length. The task of a child keeps the source `User` until phase 7. The harness has 113 laws and 63 mutants. The new mutant and the 9 other mutants of the batch, the budget and the children are killed. The code of the other 53 mutants did not change. |
| The laws of `harness` (phase 4), with scripts of `TurnEffects`, a real REPL, the sandbox of the host, and a scripted model through the chat adapter | 60 tests pass: `drive` with the scripts of this table, the journal in memory, the mask, the handlers, the window, a harness that submits, a reply and the step limit that run the finisher, a call in a copy of the workspace, `exec` in the sandbox, and the leaves for the optimizers. 18 mutants, each one killed. The runner of the optimizers puts the output in `RawPrediction.values`. A first run found that the chat adapter reads the text `null` in the field `code` as code. |
| The acceptance test of the RLM plan (2026-12-07): a work session in the mode with children, `gpt-6.1-terra` through the terminal client in a temp home, and a log of 3.0 GB (41.4 million lines) with 8 incidents. Each incident is an ERROR line, and its cause is a WARN line 52 to 177 lines before it. The message asked for one child for each incident | One turn of 204 s found the 8 ERROR lines and the 8 cause lines, each with the right line number. The session found the ERROR lines with `exec("grep -n ...")` and started 8 children with `rlmBatched`. Each child ended with `submit` after 3 to 6 steps. The turn made 42 of its 200 model calls: 3 of the session and 39 of the children, with 229,527 prompt tokens. Each child journal is in the children folder, and each exchange of a child has the key `child`. The children used `grep` 18 times on the whole file, and one `grep` took 3 to 57 s with 4 children at the same time. So most of the time of a child went to whole-file reads. A child that knows the line of its error needs a `grep` in a range of lines. One child wrote a cell that did not compile, and its next cell was right. |
| The second acceptance test of the RLM plan (2026-12-07), after `grep` got the range `from` and `to`: the same model, mode, message and log of 3.0 GB as the first test | One turn of 155 s found the 8 ERROR lines and the 8 cause lines, each with the right line number. The first test took 204 s. The turn made 36 of its 200 model calls: 3 of the session and 33 of the children, with 175,012 prompt tokens. Each child ended with `submit` after 3 to 6 steps. Each child first read about 20 lines near its error with `readLines`, and its cause was not in them. Then the children used `grep` 16 times. Each of these calls had `to` just before the error, but 15 had `from = 1`, so they searched all the lines before the error. These calls took 0.1 to 74 s with 4 children at the same time, and most of their patterns were case-insensitive alternatives, for example `(?i)disk|space|...`. The one call with a narrow range (1,235 lines near the end of the file) took 1.2 s. So the range alone does not make a child fast: a child does not know how far before its error the cause is, and a search from the line 1 reads all the lines before the error. |
| The third acceptance test of the RLM plan (2026-12-07), after the fast path of `grep` for words with `|`: the same model, mode, message and log as the first two tests | One turn of 101 s found the 8 ERROR lines and the 8 cause lines, each with the right line number. The first two tests took 204 s and 155 s. This time the session found the ERROR lines with `grep` of the whole file in 2.8 s, not with `exec`, and `rlmBatched` took 72 s. The turn made 42 of its 200 model calls: 3 of the session and 39 of the children, with 237,982 prompt tokens. Each child ended with `submit` after 3 to 6 steps. The children used `grep` 27 times, each with `to` before the error: 13 calls searched a range of 9,234 to 2 million lines, and 14 started at the line 1. Most patterns were words with `|` and `(?i)`, for example `(?i)dns|servfail|resolver|zone`. Each call took 0.0 to 4.6 s with 4 children at the same time, 32 s in all. In the second test, one call took up to 74 s, and the calls took 223 s in all. |

The cells that models wrote. A cell counts if it compiled, so the table does not say that the cell does its task. The
last column has this `Data` and the second try of section 6:

| Model and reference | The earlier `Data` | This `Data` |
|---|---|---|
| Sonnet, the earlier reference | 4 of 30 | 27 of 30 |
| Haiku, the earlier reference | 9 of 30 | 25 of 30 |
| A local model, the earlier reference | 0 of 8 | 5 of 8 |
| Sonnet, the reference of 5.1 | Not run | 29 of 30 |
| Haiku, the reference of 5.1 | Not run | 30 of 30 |

None of the 128 cells had a `Data` error with this `Data`, and the 96 values that reached `store` came back equal.
Twelve other cells failed. Seven used `System.currentTimeMillis` or `nanoTime`, three had model errors or a cut, and
two have the forms in the hints of section 6. With the reference of 5.1, no cell used `System` or `derives Data`, and
each recursive type had its given. A cell took a median of 265 ms and at most 813 ms, with no baseline for comparison.

These checks found errors in the earlier design. They are fixed here:

- A stop before the first step started a new turn.
- On Kyo, an interrupted `ask` ended the session actor.
- `store[A: Schema]` cannot compile in safe mode.
- `DynamicValue` in an entry changed values at a commit, and a grant with `Exact` did not match after a restart.
- A NaN or a record as a map key threw at the encode. So a value of a model could stop a commit.
- The `Data` of the earlier design had no sum types and no `decode`, and it rejected most cells that models wrote.
- A job had no way to wait and no message at its end. The timeout of a cell had no rule for a long guest API call.
- The design had dropped `llmQueryBatched` from the guest API with no decision, and RLM needs it.
- A reading of 5.5 found more errors. The journal held a pending call only as text. A goal asked the person again. A
  child could never get an answer. A repeat of a `Grant` could allow a second call. An owner missed the result of an
  approved turn. The rules had no verdict and no default.
- A reading of 5.1 found more errors. The host read the value of `submit` with `Schema`, which cannot read the form of
  `Data`. A child could not know the type that its parent wants. The design had no route for typed input fields.
- A reading of open question 8 found that the owner never got the result of a turn that a person started by typing.
- A reading of choice 11 found that a command got the full environment of the harness, with its API keys. Choice 11
  also covered a type that the first version does not have.
- A reading of choice 10 found that the plan put the early MCP server under "Later". It also found that `kyo-mcp`
  would bring in Kyo and JDK 25.
- A reading of choice 9 found two more errors. The note of lost names had no source after a crash. Guards 3 and 5 of
  Phase 0 still used replay.
- A reading of 10.2 found that the pool of the Kyo driver can drop the flush settings of choice 17 with no error. The
  design had also chosen Kyo with no plain session host to compare.

What did not run:

- The kernel with a real REPL and a real LM.
- The AOT cache with a real CLI, on Linux, and after a change of the class path.
- A hard stop that reaches the LM transport and a process group.
- bubblewrap on a Linux host that is not a container, for example Ubuntu 24.04, which limits user namespaces with
  AppArmor. The run of the table used a privileged podman container.
- A real power loss. The kernel check only cuts the journal at the last flush, and the SQLite check only measures the
  time. That a flush reaches the disk and covers the earlier commits comes from the SQLite documentation.
- The flush on Linux, and a `tell` across two journals with a power loss.
- A process kill of the real host during a commit.
- A real model that reads the note of lost names.
- Real models that end delegated work with `submit`, and a real controller that gets the reports.
- A real `exec` handler with the allowlist, the mask in the real writer, and a key that a model builds again from
  parts.
- A real agent that uses the early MCP server, its tool for the API reference, and the server with the kernel and a
  journal.
- `zoom` on the journal of its own session.
- The length of a note for a long session.
- `load` after a real restart, in a new REPL. The check has one REPL and text from the same process.
- `rlm`, `start`, `observe` and `zoom`. The check has a stub of `rlm`, so its cells only compile.
- `now()` through `recorded`. The check calls the clock directly.
- A real `waitJob`, a real batch, a message at the end of a job, and the clock rule of a cell.
- The conditions 2 to 5 for a later `parallel` (6): the check of the host, the claim of a `Once` grant, several
  open calls in the kernel simulation, and the clock.
- The plain session host with a real REPL, a real LM and a real client. Its cells in the checks are plain threads.
- The idle time of 10 minutes of the Kyo pool. The check used 2 s, and the 10 minutes comes from the Kyo source.
- The catalog, `missing` and the report pass.
- A real job: `spawn`, `stopJob`, the job table, the process groups and the wrapper. The kernel check has the job
  table as a small value, with no process. The laws of phase 7 check them now.
- `guarded` as a real handler, and a client that sends `Grant`. The kernel check has only `guardCheck`, with no
  handler behind it.
- What real models do after `NeedsApproval`. No test shows that a model ends its turn and asks.
- A denied call in a real child of `rlm`.
- A model that catches `Throwable` on purpose, `submit` in a real child of `rlm`, and `submit` in a real cell thread
  with the stop flag.
- A model that reads a preamble, a real child with an LM, and a child that ends with no value.
- The values of a real `Send`. In the REPL checks they come from a system property.
- The full `SessionConfig` of 8.1. The kernel check has only `kind`, `steps`, `guard` and `owner`.
- Any metric or optimizer run.

## 13. What the design leaves out

| Left out | Reason |
|---|---|
| `spawn` for subagents | `rlm` and `start` cover both uses. |
| The yield protocol | Jobs cover long work. |
| Replay in the first version | The store, the preamble and the note are enough for a restart, and replay does not suit the cell limit (6). The journal keeps the option. |
| Fresh cells | A persistent REPL lets the model build on its values. The store covers what must survive. |
| Effects as values for guest code | Models write direct-style code with fewer errors, and handlers give record, replay and guard. |
| `A < S` or `F[_]` as the program type of the harness | A cell needs a thread in each case. The question for `Predict` stays open (RUNTIME 5.4). |
| Agent teams, shared boards | The controller and `tell` cover them. |
| A merge of graphs across sessions | The first version has one graph for each session. |
| Pekko and Cluster Sharding | The session host contract keeps the option (RUNTIME 5.5). |
| `Classified` in the first version | No call gives a classified value, and the rules of 5.6 keep secrets out of cells. |
| `kyo-mcp` for the early MCP server | It needs Kyo and JDK 25 (choices 7 and 8). The MCP Java SDK is already in dspy4s, and it runs on JDK 21 (12). |
| A move to JDK 25 in the first version | It gives only a faster start of a new process, and the CLI comes in phase 7 (12). |
| Kyo for the first session host | The plain session host has the same safety and about the same code, with no pool, no bridge and no release candidate (12). The contracts keep Kyo possible. |
| A cell that waits for a person | A wait of two days holds a thread, and a restart loses it. The cost of the other way is in 5.5. |
| `parallel` in the first version | The hang and the lost updates of section 12. Batch calls cover the main need. Section 6 lists the conditions for a later version. |
| Code that outlives its cell | A cell commits only if it completes. A job or `start` covers this need. |
| `Data` as a wrapper around `Schema` | The macro crashes the compiler in a capture-checked cell (12). |
| `Data` that writes the form of `Schema` | `Schema` throws on NaN and on a record as a map key, so a value from a model could stop a commit (12). |
| `rlm` that gives only text, or only the output type of the program | A parent cell then parses text, and the compiler cannot check it. |
| A `finisher` leaf for a child | It needs a `Schema[A]`, and a type from a cell has none. |
| `DynamicValue` in an entry | Its JSON codec changes most kinds of value (12). |

## 14. The choices

The decisions of [CODE_HARNESS.md](CODE_HARNESS.md), 7.10 and 8.7 stay, except decision 1 of 8.7, as item 7 says.
These choices are new in this document, and all of them are confirmed:

| # | Choice | Answers |
|---|---|---|
| 1 | Confirmed on 2026-11-03. The kernel has four pure functions, and `drive` takes the place of `AgentLoop.run` in the harness. RLM stays on `AgentLoop` for now. | |
| 2 | Confirmed on 2026-11-04. `Activated` takes the place of `Started` and `Reopened`, and it holds the configuration. `Child` and `Submitted` are not entries. | |
| 3 | Confirmed on 2026-11-04. All work is a session. `Sessions` and `Children` take the place of `Agents`, and each holds a ceiling. `spawn` for subagents goes away. `rlm` needs `Children^`, and `start` and `tell` need `Sessions^`. A child and a rollout have only `Children^` (5.2). | Question 5 of section 11 |
| 4 | Confirmed on 2026-11-04. Long work is a job. There is no yield protocol. A job has `waitJob` and an optional message at its end, and the clock of a cell stops during a guest API call (6). | Question 2 of 9.4 |
| 5 | Confirmed on 2026-11-04. A cell never waits for a person. A rule says `Allow`, `Ask` or `Deny`. A call with `Ask` fails with `NeedsApproval`, and the journal holds the pending call. A `Grant` with a request id answers it and starts a turn (5.5). A child and a rollout cannot ask. A goal waits for the answer (8.5), and the turn after a grant has a report (8.6). | |
| 6 | Confirmed on 2026-11-05. `Data` is the type of a value that a later cell, another session or the host reads back with a type. Only `Data` reads its form. `Data` has `shape`, and the preamble of a session holds its types and `submit`. An `Input` holds the values of a program call. A child with no `submit` makes `rlm` fail (5.1). | |
| 7 | Confirmed on 2026-11-05. The session host is one plain thread and one mailbox for each session, and the journal is on `sqlite-jdbc`, behind contracts. The turn stays on plain threads. Decision 1 of 8.7 stays, and a Kyo host stays possible (10.2). | Question 2 of 8.7 |
| 8 | Confirmed on 2026-11-05. dspy4s stays on JDK 21 in the first version. The CLI of phase 7 can run on JDK 25 with an AOT cache, and that decision comes with the CLI (12). | |
| 9 | Confirmed on 2026-11-05. Replay is not in the first version. After each restart, a new REPL gets the preamble and the store, and the model gets a note of the lost names, which the parser finds in the journal. The cell limit and an unclean host restart in the same way (6). | Question 1 of 8.7, open question 6 |
| 10 | Confirmed on 2026-11-05. The early MCP server uses the MCP Java SDK, and it comes in phase 2 as `harness-mcp`. Only the transport writes to stdout. Until the sandbox of phase 3, the server starts only the read-only mode (6). | Question 4 of 9.4 |
| 11 | Confirmed on 2026-11-05. A secret never enters a cell: `secretHeaders`, unreadable secret paths, an allowlist of environment variables for a command, and a mask of the known values at each commit (5.6). `Classified` comes later. | Question 5 of 9.4 |
| 12 | Confirmed on 2026-11-05. The words of section 3, with the rows Host, Input, Guard and Pending call. The protections of Phase 0, a machine, the input fields of a program call and the items of a release plan have their own words. | Section 4 of the concept inventory |
| 13 | Confirmed on 2026-11-03. One commit writes to one journal (4.1). The journal has one SQLite file for each session, with a catalog that a fold can rebuild (10.2). The report pass sends again a report that a crash cut (8.6). | Open question 1 below |
| 14 | Confirmed on 2026-11-03. Each `Grant` holds a lifetime: `Once` (the default), `Turn` or `Session`. `GuardRule` is data with a pure `matches`. A journal fork has no grants (5.5). Changed on 2026-11-16: the next `Activated` also ends a `Session` grant, so a grant of the controller does not stay forever. | Open question 2 below |
| 15 | Confirmed on 2026-11-03. An `Abort` does not stop jobs. `StopJobs` does, also with no open turn, and a client can send both with one key. The list of jobs is a fold of the journal (10.3). After a crash, a job is lost in the first version. | Open question 3 below |
| 16 | Confirmed on 2026-11-03. `Data` derives from `Mirror.Of`, and a guest does not write `derives Data` (5.1). A value in an entry is `Json` (4.1). The guest API has `now()`. After one capture error, the host compiles the type definitions of a cell first (6). | Open question 4 below |
| 17 | Confirmed on 2026-11-03. A commit does a full flush for the intent of a call that can change something outside the session, for each `Input` and for each `Activated` (4.1, 10.2). A power loss can remove the other commits, and a process crash cannot. | Open question 5 below |
| 18 | Confirmed on 2026-11-04. A cell runs one call at a time. `llmQueryBatched` and `rlmBatched` are one call each, and the host runs their work at the same time. `parallel` is not in the first version (12). | |
| 19 | Confirmed on 2026-11-13. A session can run the local git commands. In the scope, only the control paths stay read-only: a class of paths in `Layout` that does not depend on the mode, with entries for git, editors and agents. A nested `.git` is a control path. A backend that cannot close a name keeps all of `.git` read-only. A `Worktree` scope is a local clone, and after each turn the host puts its branch into the repository with a compare-and-swap (`git push --force-with-lease`). The sandbox protects containment and confidentiality, not the honesty of git history (5.4). The code has this choice since 2026-11-14. | The live session 61ee1bb2 (2026-11-12) |
| 20 | Confirmed on 2026-11-15. One builder for each session runs its derivations in the background, on a virtual thread. A turn never waits for it: the strategy reads the store one time, at the first step of the turn, with a stand-in for each line that is not built, and the turn records the build number that it read (`DerivedRead`). The policy call comes first. A leaf line of more than 512 bytes gets one `shorten` call, and the builder makes only the merges that a view needs (7.2). This choice replaces the rule "A turn must wait for the nodes that it needs" of [CODE_HARNESS.md](CODE_HARNESS.md), 6.5. Changed on 2026-11-20: the view has a limit of 100,000 characters in place of 24 parts, with its own room on top of the budget of 40,000, and this change comes before the builder, because the large-view test showed that the size of the view decides the answers (7.2, choice 10). | The large-view test of 7.2 |
| 21 | Confirmed on 2026-12-01. A command can make and reach a UNIX socket only in the temporary folder of its session, on a backend that can limit a socket to a folder (Seatbelt). The temporary folder is under `/tmp`, with a real path of at most 40 characters, so a socket path in it fits the limit of macOS. The loopback address stays closed in each mode, so a forked test of sbt fails in a session. On Linux, a command can make no UNIX socket (5.4). | Session 824430d9 |
| 22 | Confirmed on 2026-12-05. The memory tree has a tail: the newest turns that ended stay in the history as their full messages, at most `HarnessLimits.tail` characters. A request has at most `contextTokens` tokens (100,000). When the tail is full, the oldest turns leave it until it takes half of its limit, and only then they get their summary lines (7.3). | |
| 23 | Confirmed on 2026-12-10. The Open mode is the mode with children, with `Network^` and the sandbox on. A command reaches the internet directly, and no port of this computer. `httpGet` has a handler, and its outcome has the mark `External` (5.4). | The person confirmed on 2026-12-10 that the loopback stays closed. |
| 24 | Confirmed on 2026-12-10. A cell shows images to the model of the session with `llmQueryImages`, a separate model call with a text answer. The history of a session stays text. A model declares that it takes images, and `httpGet` refuses a binary body (9). | Images in the history of a session are a later choice. |
| 25 | Confirmed on 2026-12-10. `httpDownload` saves the body of a GET request to a new file in TMPDIR, with the network rules of `httpGet`, and gives its path. Thus a session with no network for commands can get an image (9). | A download into the folder of the session is a later choice. |

Open questions:

1. Closed by choice 13: one SQLite file for each session.
2. Closed by choice 14: each grant holds its lifetime.
3. Closed by choice 15: an `Abort` does not stop jobs, and `StopJobs` does.
4. Closed by choice 16: `Mirror` is enough, with `Json` in the entries.
5. Closed by choice 17: a commit does a full flush only where a power loss can do harm.
6. Closed by choice 9: the first version needs no check of the clock and random numbers. A later replay stops at the
   first divergence ([CODE_HARNESS.md](CODE_HARNESS.md), 8.4).
7. Closed: section 6 lists five conditions for a later `parallel`. The first version has none (choice 18).
8. Closed: a message of the owner opens a debt, and each turn reports until the work ends (8.6). So a typed answer
   also reaches the owner.
9. Closed: `submit` records its value and then throws a `ControlThrowable` (5.1). The host keeps the first value, also
   if the cell catches the signal.

## 15. The plan

Each phase ends with something that runs.

| Phase | Work | Result |
|---|---|---|
| 1. Kernel | `harness-kernel`, with `pending`, `inputs`, `Guard` and `guardCheck`, the laws as ScalaCheck properties and the mutants of section 12. No REPL and no LM. | The laws of 4.7 run in CI. |
| 2. Guest API and REPL | `harness-guest`, `harness-repl`, the modes, the protections of Phase 0, the laws of `Data` as properties, `shape` and the preamble, the note of lost names, the end of a cell by `submit`, the second try of a cell, the catch around `ReplDriver.run`, the clock of a cell, the error hints, negative tests for modes, and `harness-mcp`. | Model code runs against the guest API in each mode, and another agent can run cells through MCP. |
| 3. Sandbox | `harness-sandbox`: Seatbelt and bubblewrap, profiles from modes, the allowlist of environment variables, and escape tests. | `exec` runs only in a sandbox. |
| 4. One task | `Harness`, `drive`, the window strategy, `OptimizableStructure`, `ProgramRunner`, the mask of secrets. | A harness for one task that the optimizers accept. |
| 5. RLM | `llmQuery`, `llmQueryBatched`, `rlm` and `rlmBatched` behind `Children^`, a child from a `shape`, the shared budget, the depth limit. | RLM in the harness. |
| 6. Optimization | A metric from tests, a small task set, one GEPA run. | A first measured improvement, or a reason for its absence. |
| 7. The session host | `harness-host`: the writer, feeds, timers, one SQLite file for each session, the catalog, the path of a hard stop, `StopJobs`, `waitJob`, the message of a job and the job table, crash tests with SIGKILL that also check that no job process stays. `guarded`, and the client side of `Grant`. A source for the task of an `rlm` child and a link from its journal to the journal of its parent (9). The window with the earlier turns of a chat. The wrapper of each `exec` and each job (10.6). `harness-cli`, its JDK and an AOT cache (choice 8). | A coding agent for daily use, one session at a time. |
| 8. Memory | The memory tree and its metric. | Long sessions that lose no detail. |
| 9. The controller | `Sessions`, the report pass with a crash test, the ledger, probes, release plans (8.7). | One controller above all sessions. |
| 10. The graph | The ontology, the extraction leaf at the end of each turn on the builder of 7.2, the graph queries and `Graph` (8.3). | Questions about the history of a session that a graph answers. |
| Later | Replay, the reviewer, jobs across a restart, `parallel` if batch calls are not enough, with the conditions of section 6, a container backend, LSP as a guest API, prompt-cache marks. | |

Phase 6 comes before the session host on purpose. The optimizers are what makes this harness different from the
others, so the design must meet them early.

The order of the table is an order of priority. The blueprint shows the phases that can run at the same time: phases
1 and 2 first, phase 3 after phase 1, phase 4 after phases 2 and 3, phases 5 to 8 after phase 4, phase 9 after
phases 7 and 8, and phase 10 after phase 9. In phase 1, the kernel uses `Access` and `Mode` of phase 2, so these two types come first. In phase
2, the REPL uses the journal types of the kernel, so the REPL waits for the journal.
