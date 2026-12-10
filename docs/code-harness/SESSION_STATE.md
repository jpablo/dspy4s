# The typed session state

Status: accepted, 2026-12-02. Steps 1, 2 and the first part of step 4 are built on the branch
`worktree-typed-session-state` (6.1 to 6.3). Steps 3 and 5, and the second part of step 4, are not built (6.3).

A sketch of sections 4.1 to 4.6 compiled against the classes of `harness-kernel` before step 1, with `-Wunused:all` and
strict equality: [session-state/TypedSessionState.scala](session-state/TypedSessionState.scala). It is not part of the
build, and after step 1 it does not compile, because it calls the old total `evolve`. The code in this file comes from
that sketch, apart from the blocks that say "not compiled". Section 6.1 gives the names that step 1 uses in the kernel.

This proposal changes sections 4.1 to 4.5 of CODE_HARNESS_DESIGN.md: the journal, the fold, the next piece of work, the
repair and the guard.

## 1. What the kernel has now

- **One flat state.** `SessionState` is one case class with 20 fields. Only the phase of a turn is a type: `Position`, an
  enum. The other states are flags and options: `closed`, `releasing`, `stopping`, `loop`. Thus the type allows states
  that the protocol never makes:
  - `closed = true` with `position = InCell(...)`.
  - `releasing = true` with an open turn.
  - `stopping = true` with `position = NoTurn`.
  - items in `open` (the calls with no outcome) when the position is not `InCell`.
  - grants or a goal loop in a closed session.
- **Two tables of the transitions.** `evolve` is total: it accepts each entry in each state. The order of the entries is
  in `allowed` (Decide.scala:202), a second table. The two tables must agree, and only tests check that they do.
- **Raw entries from the writers.** `Command.Commit(entries)` takes entries that the writer made. `allowed` checks them
  after the fact. 18 places in `harness` and `harness-host` commit raw entries, directly or through the helper `commit`
  (Worker.scala:48).
- **One rule in nine places.** `decide` adds `TurnStarted` after a command in 9 places (Decide.scala:55, 61, 68, 84,
  109, 112, 136, 158 and 162). The conditions are almost the same, but not exactly (4.6). `limitEnd` adds
  `GoalLoopEnded(Limit)` in a tenth place.
- **Meaning in the metadata.** `evolve` reads `logged.meta.source` to set `personWaits` (SessionState.scala:149). So two
  `Input` entries with the same fields can change the state in two different ways, and the entry alone does not show
  which way.
- **No format number.** `SessionFile.readFrom` decodes each row with the `Schema` of today. An old row must decode with
  it, and a change of a case or a field can make old journals unreadable. `Meta.required` lets a reader skip a row that
  does not decode, but each writer sets `required = true`.
- **One flat enum of entries.** `Entry` has 24 cases for six concerns: the life of the session, the turn, the person,
  the goal loop, the jobs and the notes.

One fact makes the change cheap: the code never stores `SessionState`. It has no `Schema`, and each reader makes it
again with a fold. So the shape of the state can change with no migration. Only the stored entries need migrations.

## 2. The goals

- An invalid state cannot be written as a value.
- One table of transitions. The fold and the writers use the same table.
- A writer cannot make an entry that the fold refuses.
- An old journal stays readable after a change of the format.
- Each journal of today folds to the same state as before.

## 3. The laws

The laws of 4.7 of CODE_HARNESS_DESIGN.md stay. These laws are new or more exact:

| Law | Statement | How it holds |
|---|---|---|
| S1 Language | `state(j)` is a `Right` exactly when each entry of `j` is legal at its place by the table of 4.4. This table makes the language of 4.1 exact. | `evolve` is the table. |
| S2 Same states | For each journal that the old kernel folds, the new fold gives the same values of the old fields after each entry. | A check (5). |
| S3 Sound writers | For each `Move` `m` that a writer commits, `evolve` from the state before `m`, with the entry of `m`, gives `Right(m.after)`. | By construction: the fold calls the same transition. |
| S4 Reactions | After each `decide`, `react` of the new state gives no move. | A test. |
| S5 Stop | An intent needs a `Running` value, and `Running.of` gives none after `StopRequested`. | By construction. |
| S6 Finish | After the moves of `closeTurn`, the life is `Idle`. | A test. |
| S7 Migration | Each fixture journal of an old format, after its upcasts, folds to its recorded state. | A test (4.8). |

S3 and S5 make the laws Language and Stop of 4.7 true by construction on the write side.

## 4. The design

### 4.1 The state

The state is a product of the data and the control state. The control state is a sum, and each case holds only the data
that has a meaning in it.

```scala
/** The parts of the state that each life has. They stay after an `Ended`, so a reopen sees them. */
final case class SessionData(
    config     : SessionConfig,
    nextSeq    : Long,
    waiting    : Int, // inputs that no step has seen, since the last stop
    store      : Map[String, Json],
    inputs     : Map[String, Json],
    requests   : Set[RequestId],
    lastTurn   : Long, // the `seq` of the last `TurnStarted`
    jobs       : Map[EffectId, JobRecord],
    unattended : Int,
    personWaits: Boolean,
    loopEnd    : Option[LoopEnd],
    afterLoop  : Boolean
) derives CanEqual

/** The parts that only an open session has. An `Ended` removes them, so a closed session has no grant and no loop. */
final case class Live(grants: Set[ActiveGrant], pending: Set[GuardRule], loop: Option[GoalLoop]) derives CanEqual

/** The phase of an open turn. Only a cell has open calls and a count of calls. */
enum Phase derives CanEqual:
  case BeforeStep(step: Int)
  case InPolicy(step: Int)
  case InCell(step: Int, cell: Long, code: String, open: Map[EffectId, OpenCall], lastCall: Int)
  case Answered(text: String)
  case Finished(value: Json)

/** Where the session stands. Each case holds only the data that has a meaning in it. */
enum Life derives CanEqual:
  case Closed
  case Idle(live: Live)
  case Releasing(live: Live)
  case InTurn[+P <: Phase](live: Live, phase: P, stopping: Boolean)

/** A state whose life has the type `L`. The state of a session is `At[Life]`. */
final case class At[+L <: Life](common: SessionData, life: L)

type SessionState = At[Life]

/** A turn at the phase `P`. */
type Turn[+P <: Phase] = At[Life.InTurn[P]]

type Open        = Life.Idle | Life.Releasing | Life.InTurn[Phase]
type Accepting   = Life.Idle | Life.InTurn[Phase] // the lives that take a message, a grant and a goal loop
type Activatable = Life.Closed.type | Life.Idle | Life.Releasing
type Endable     = Phase.BeforeStep | Phase.InPolicy | Phase.Answered | Phase.Finished
```

Each invalid state of section 1 has no value now:

- `Closed` has no phase and no `Live`.
- `Releasing` has no phase.
- `stopping` exists only in `InTurn`.
- `open` and `lastCall` exist only in `InCell`.

The type parameter of `At` and of `InTurn` lets a function ask for a state in a given life or phase, for example
`At[Life.Idle]` or `Turn[Phase.InCell]` (4.3).

**The readers.** `At` keeps the old fields as methods, so a reader that only reads the state does not change. The sketch
has `config`, `nextSeq`, `closed`, `open` and `position`. Step 1 adds the others, for example `grants`, `stopping` and
`loop`.

```scala
// The class At of the block above, with some of its methods.
final case class At[+L <: Life](common: SessionData, life: L):
  def config: SessionConfig = common.config
  def closed: Boolean       = life == Life.Closed

  def open: Map[EffectId, OpenCall] = life match
    case Life.InTurn(_, cell: Phase.InCell, _) => cell.open
    case _                                     => Map.empty
```

A method cannot be a field of `copy`. Outside the main code of the kernel, about 60 places write a state with `copy`, and
all of them are tests in the kernel, the harness, the host and the CLI. (An earlier count of 6 matched only some names.)
Step 1 gives them the test helper `edit` (6.1).

### 4.2 The diagram

The state is a hierarchy. `Phase` is the inner machine of `InTurn`, and the open calls of `InCell` are a third level.
The goal loop, the grants and the pending calls are regions of `Live`, so they exist only in the open lives. The jobs are
a region of `SessionData`, because a record of a job stays after `Ended`.

```mermaid
stateDiagram-v2
  [*] --> Closed
  Closed --> Idle: Activated
  Idle --> Idle: Activated (a restart)
  Idle --> Releasing: Releasing
  Releasing --> Releasing: Released, Activated (a restart)
  Idle --> Closed: Ended
  Releasing --> Closed: Ended
  Idle --> InTurn: TurnStarted
  InTurn --> Idle: TurnEnded
  state InTurn {
    [*] --> BeforeStep
    BeforeStep --> InPolicy: StepStarted
    InPolicy --> InCell: Acted with code
    InPolicy --> Answered: Acted with no code
    InPolicy --> BeforeStep: Unparsed
    InCell --> InCell: EffectStarted, EffectDone
    InCell --> BeforeStep: Observed
    InCell --> Finished: Observed(Submitted)
    BeforeStep --> [*]
    InPolicy --> [*]
    Answered --> [*]
    Finished --> [*]
  }
```

The arrows to `[*]` inside `InTurn` are the phases from which a `TurnEnded` can come (`Endable`). A `TurnEnded` cannot
come from `InCell`. A stop or a crash in a cell first closes the open calls and the cell, so the turn ends from
`BeforeStep` (4.6).

### 4.3 The transitions

A transition is a function on the state that permits it. It returns a `Move`: the `seq` of its entry, the entry, and the
state after it.

```scala
/** A legal transition: the `seq` of its entry, the entry, and the state after it. Only the kernel makes one, so each
  * entry that a writer commits is legal at the state from which the writer made it.
  */
final case class Move[+L <: Life] private (seq: Long, entry: Entry, after: At[L])

/** A turn with no stop request at the phase `P`. Only `Running.of` makes one, so each intent needs a turn that does
  * not stop (the law Stop of 4.7).
  */
final class Running[+P <: Phase] private (val turn: Turn[P])

object Running:
  def of[P <: Phase](turn: Turn[P]): Option[Running[P]] = Option.when(!turn.life.stopping)(new Running(turn))
```

The constructor of `Move` is private, so only the kernel makes a move. The type of `after` tells the next transitions
that a writer can call. Two examples:

```scala
extension (r: Running[Phase.BeforeStep])
  def startStep: Move[Life.InTurn[Phase.InPolicy]] =
    val t    = r.turn
    val step = t.life.phase.step
    Move.of(t, Entry.StepStarted(step), turnAt(stepped(t.common).copy(waiting = 0), t.life.live, Phase.InPolicy(step), false))

extension (t: Turn[Phase.InCell])
  /** None while a call is open. */
  def observe(
      output : String,
      outcome: CellOutcome,
      writes : Map[String, Json]
  ): Option[Move[Life.InTurn[Phase.BeforeStep | Phase.Finished]]] =
    val cell = t.life.phase
    Option.when(cell.open.isEmpty) {
      val phase: Phase.BeforeStep | Phase.Finished = outcome match
        case CellOutcome.Submitted(value) => Phase.Finished(value)
        case _                            => Phase.BeforeStep(cell.step + 1)
      val common = stepped(t.common).copy(store = t.common.store ++ writes)
      Move.of(t, Entry.Observed(output, outcome, writes), turnAt(common, t.life.live, phase, t.life.stopping))
    }
```

`startStep` takes the step from the phase, so a writer cannot give a wrong step. In the same way, `startCall` gives each
call its id, `EffectId(cell, lastCall + 1)`. Today the recorder of a cell counts the ids itself (Handlers.scala:54).

### 4.4 The table of transitions

The types hold most of the table. Four rules about data stay as checks at runtime.

| Entry | The state that takes it | Transition | A check at runtime |
|---|---|---|---|
| `Activated` | `At[Activatable]` | `activate` | |
| `Releasing` | `At[Life.Idle]` | `release` | |
| `Released` | `At[Life.Releasing]` | `released` | |
| `Ended` | `At[Life.Idle \| Life.Releasing]` | `end` | |
| `TurnStarted` | `At[Life.Idle]` | `startTurn` | |
| `StepStarted` | `Running[Phase.BeforeStep]` | `startStep` | |
| `DerivedRead`, `PromptRecorded`, `Overflowed` | `Running[Phase.InPolicy]` | `note` | |
| `Acted` | `Running[Phase.InPolicy]` | `act` | |
| `Unparsed` | `Running[Phase.InPolicy]` | `unparsed` | |
| `EffectStarted` | `Running[Phase.InCell]` | `startCall` | |
| `EffectDone` | `Turn[Phase.InCell]` | `endCall` | the call is open |
| `Observed` | `Turn[Phase.InCell]` | `observe` | no call is open |
| `StopRequested` | `Running[Phase]` | `stop` | |
| `TurnEnded` | `Turn[Endable]` | `endTurn` | |
| `Input`, `Granted`, `GoalLoopStarted` | `At[L]` for `L <: Accepting` | `input`, `grant`, `startLoop` | |
| `GoalChecked` | `At[Life.Idle]` | `checkGoal` | a loop is on |
| `ModelChanged`, `GoalChanged`, `JobEnded`, `JobsStopRequested`, `ScopeRecorded` | `At[L]` for `L <: Open` | `changeModel`, `changeGoal`, `endJob`, `stopJobs`, `recordScope` | |
| `GoalLoopEnded` | `At[L]` for `L <: Open` | `endLoop` | a loop is on |

`Unparsed` (2026-12-03) is the outcome of a call to the policy whose reply did not parse
([CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md), 9). It goes to `BeforeStep` of the next step, so the step counts
toward the limit, and no cell runs. `Moves.lastStep` tells the worker when a step is the last call to the policy of
its turn: then the worker ends the turn `Failed` in place of an `Unparsed`.

A transition with a check at runtime returns an `Option[Move]`. An `EffectDone` of a call that is not open gives `None`:
a late outcome after a stop adds nothing, as today.

### 4.5 The fold

`evolve` sends each entry to its transition. It refuses an entry that no transition makes.

```scala
/** An entry that the state does not accept, so the journal is not a word of the language of 4.1. */
final case class EntryRefused(seq: Long, entry: Entry, life: Life) derives CanEqual

def evolve(s: SessionState, logged: Logged): Either[EntryRefused, SessionState] =
  val c = s.common.copy(nextSeq = logged.seq)
  val move: Option[Move[Life]] = (s.life, logged.entry) match
    case (l: Activatable, Entry.Activated(v, config)) => Some(At[Activatable](c, l).activate(v, config))
    case (l: Life.Idle, Entry.TurnStarted)            => Some(At(c, l).startTurn)
    case (Life.InTurn(live, p: Phase.BeforeStep, st), Entry.StepStarted(_)) =>
      Running.of(turnAt(c, live, p, st)).map(_.startStep)
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.Observed(output, outcome, writes)) =>
      turnAt(c, live, p, st).observe(output, outcome, writes)
    // ... one case for each row of 4.4
    case _ => None
  // A transition computes some data of its entry (the step, the id of a call). The entry on disk must have the same data.
  move.filter(_.entry == logged.entry).map(_.after).toRight(EntryRefused(logged.seq, logged.entry, s.life))

def state(journal: Vector[Logged]): Either[EntryRefused, SessionState] =
  journal.foldLeft[Either[EntryRefused, SessionState]](Right(SessionState.initial))((s, logged) => s.flatMap(evolve(_, logged)))
```

The fold goes into `Either`, so the law Homomorphism of 4.7 still holds: a prefix folds to the same state, and the fold
of the rest goes on from it. A caller of `state` must handle a `Left`. Today no real journal gives one (5).

The entry gets the `seq` of its row, as today. So a gap in the `seq` numbers, for example after a skipped row, changes
nothing.

### 4.6 The writers: moves, work and reactions

**Moves in place of raw entries.** `Command.Commit(entries)` becomes `Command.Commit(moves: Vector[Move[Life]])`. A
commit checks only the `seq` numbers: the `seq` of the first move is the next `seq` of the journal, and the `seq` of
each next move is one more. Each state comes from the journal or from a move, and the journal only grows. So this check
shows that the moves start at the current state. A stop between the read of a writer and its commit makes the check
fail, and the writer reads the state again. Today `allowed` refuses the entry in that case. `Rejection.OutOfOrder(entry)`
becomes a rejection of a stale state.

The 18 places of section 1 make their moves with the transitions of 4.3. For example, the worker makes `StepStarted`
with `startStep`, and the recorder of a cell makes `EffectStarted` with `startCall`.

**Typed work.** `next` gives the typed state that the work needs, so the worker calls the transitions directly:

```scala
enum Work:
  case Wait
  case CallPolicy(turn: Running[Phase.BeforeStep], mustAnswer: Boolean)
  case RunCell(turn: Running[Phase.InCell])
  case End(turn: Turn[Phase], outcome: TurnOutcome)
  case CheckGoal(idle: At[Life.Idle], goal: String, blocker: String)
```

`closeTurn(t, outcome)` replaces `closing(s) :+ TurnEnded(outcome)`. From a cell, it gives an `EffectDone(Unknown)` for
each open call, an `Observed(Failed)`, and then the `TurnEnded`. The type of the move after `observe` is a turn in
`BeforeStep` or `Finished`, so `endTurn` accepts it with no check (S6).

**One rule for the reactions.** A reaction is a function of the state alone. `decide` adds it after the moves of each
command:

```scala
/** The end of a goal loop with no goal at its limit, then the start of a turn for a message that waits and is not held. */
def react(s: SessionState): Vector[Move[Life]] =
  s.life match
    case l: Life.Idle =>
      val atLimit = l.live.loop.exists(loop => s.config.goal.isEmpty && used(s) >= loop.limit)
      val ended   = if atLimit then At(s.common, l).endLoop(LoopEnd.Limit) else None
      val now     = ended.fold(s)(_.after)
      ended.toVector ++ starts(now)
    case _ => Vector.empty

private def starts(s: SessionState): Vector[Move[Life]] =
  s.life match
    case l: Life.Idle if s.common.waiting > 0 && !held(s) => Vector(At(s.common, l).startTurn)
    case _                                                => Vector.empty
```

A command in the sketch, as an example:

```scala
def send(s: SessionState, request: RequestId, text: String, values: Map[String, Json], from: Source)
    : Either[Rejection, Vector[Move[Life]]] =
  if s.common.requests(request) then Right(Vector.empty)
  else
    s.life match
      case Life.Closed       => Left(Rejection.SessionClosed)
      case _: Life.Releasing => Left(Rejection.Releasing)
      case l: Accepting =>
        val m = At(s.common, l).input(request, text, values, from)
        Right(m +: react(m.after))
```

`react` gives the same entries as the ten places of today, with one exception. This table compares them:

| Place | Command | The condition today | The same as `react`? |
|---|---|---|---|
| Decide.scala:55 | `Activate` | a message waits, it is not held, and no release runs. After the repair, no turn is open. | Yes. |
| Decide.scala:61 | `Begin` | none | Yes, but only when no limit of turns is 0 or less (Q1). |
| Decide.scala:68 | `Send` | no turn is open, and the message is not held. Only a message that the person did not send is held. | Yes. A message from the person sets `personWaits`, so `held` is false. A message from another sender does not change `held`. |
| Decide.scala:84 | `Commit` | after the commit no turn is open, a message waits, it is not held, no release runs, and the commit is not empty | Yes, if S4 holds. An empty commit does not change the state, and `react` gave nothing after the last command. |
| Decide.scala:109 | `Grant` with no pending call | no turn is open, a message waits, it is not held, and no release runs | Yes. |
| Decide.scala:112 | `Grant` of a pending call | no turn is open | Yes. `Granted` sets `personWaits`, and the `Input` adds a message. |
| Decide.scala:136 | `StartLoop` | no turn is open, a message waits, it is not held, and no release runs | Yes. |
| Decide.scala:158 | a goal check that ends the loop | a message waits, it is not held, and no release runs. A check is due only with no open turn. | Yes. |
| Decide.scala:162 | a goal check that goes on | none | Yes. The loop is below its limit here, and `afterLoop` is false while a loop is on, so `held` is false. |
| Decide.scala:167 | `limitEnd` after a `TurnEnded` | no goal, and the loop is at its limit | Yes. The count of the loop grows only in a turn, so the first state at the limit comes right after a `TurnEnded`. |

The exception is `Begin` with a limit of 0 turns and a sender that is not the person. Today `Begin` starts its turn,
and `react` holds the message. No source makes such a limit today: the CLI changes a limit of 0 into `NoLimit`, and
`StartLoop` refuses a limit below 1. But the type `TurnLimit.AtMost(turns: Int)` allows it (Q1).

### 4.7 The commands and the sender

Only the sender in the entry is built. The command types are not built (6.3).

With 4.6, only a person, a client, another session or the host sends a command. The worker and the recorder commit
moves. Two changes make the sender a type:

- **The sender in the entry.** `Input` gets a field `from: Sender`. `evolve` then reads `personWaits` from the entry,
  not from `Meta`. This changes the JSON of `Input`, so it needs the format change of 4.8.
- **A command type for each sender.** A client of the person can make only the commands of the person. Then
  `Rejection.NotPerson` cannot occur, and `decide` needs no `sender` argument.

```scala
// Not compiled. The split needs a review of each caller (Q6).
enum PersonCommand:
  case Send(request: RequestId, text: String, values: Map[String, Json])
  case Grant(request: RequestId, rule: GuardRule, lifetime: GrantLifetime)
  case Abort(reason: String)          // also ends the goal loop (8.5)
  case StartLoop(limit: Int)
  case StopLoop
  case ChangeModel(model: ModelChoice)
  case ChangeGoal(goal: String)
  case StopJobs(which: JobSelector, reason: String)
  case Close(outcome: SessionOutcome, reason: String)

enum HostCommand:
  case Activate(versions: Versions, config: SessionConfig)
  case Begin(versions: Versions, config: SessionConfig, request: RequestId, text: String, from: Sender, loop: Int)
  case Deliver(request: RequestId, text: String, values: Map[String, Json], from: Sender) // a session, a job, the harness
  case Abort(reason: String)          // keeps the goal loop (8.5)
  case RecordJobEnd(job: EffectId, end: JobEnd)
  case RecordGoalCheck(check: GoalCheck)
```

### 4.8 The change of the format

Not built (6.3).

**A format number.** The table `journal` gets a column `format`, with the default 1 for the rows of today. The writer
writes the current format. The reader reads the column before it decodes the row.

**Upcasts.** An upcast is a function that changes a row of one format into a row of the next format. The reader applies
the upcasts from the format of the row to the current format, and then it decodes the row with the `Schema` of today.
So the old rows never change, as 4.4 of CODE_HARNESS_DESIGN.md requires, and the code has only the current `Entry`.

```scala
// Not compiled.
trait Upcast:
  def from: Int                         // it reads a row of this format
  def apply(entry: Json): Option[Json]  // the row in the format `from + 1`, or none
```

An upcast gives at most one row for a row. Other entries refer to a `seq`: `EffectId.cell` is the `seq` of an `Acted`,
and `JobRecord.turn` is the `seq` of a `TurnStarted`. Two rows from one row would need new `seq` numbers, and these
references would break. An upcast may give no row only for an entry that changes no state, for example a note (4.9).

**Changes that need no new format.** A new case of `Entry`, and a new field with a default value, decode from the old
rows. The test "Journal codec" of StateLaws already checks such a change.

**Fixtures.** Each new format adds fixture journals of the old format, with their states after the fold (S7). Real
journals hold private text, so the fixtures must come from test sessions or from a scrubbed copy (Q2).

### 4.9 The groups of `Entry` (optional)

Not built (6.3).

After 4.8, the 24 cases of `Entry` can go into groups, one for each concern:

```scala
// Not compiled.
enum Entry:
  case Life(e: LifeEntry)     // Activated, Releasing, Released, Ended
  case Turn(e: TurnEntry)     // TurnStarted, StepStarted, Acted, EffectStarted, EffectDone, Observed, StopRequested, TurnEnded
  case Person(e: PersonEntry) // Input, Granted
  case Config(e: ConfigEntry) // ModelChanged, GoalChanged
  case Loop(e: LoopEntry)     // GoalLoopStarted, GoalChecked, GoalLoopEnded
  case Jobs(e: JobEntry)      // JobsStopRequested, JobEnded
  case Note(e: NoteEntry)     // ScopeRecorded, DerivedRead, PromptRecorded, Overflowed
```

A note changes no state. So one case of `evolve` covers all notes, and a writer can set `required = false` for a note.
A reader of an older version then skips a note that it cannot decode. This is the use for which `Meta.required` exists.
The cost: each match on `Entry` changes, also in the CLI and in the inspector (Q5).

## 5. The checks so far

- The sketch compiles against the classes of `harness-kernel` (Scala 3.10.1) with `-Wunused:all` and
  `-language:strictEquality`, and with no warning.
- [session-state/CheckJournals.scala](session-state/CheckJournals.scala) folds each journal in
  `~/.dspy4s/harness/sessions` with the old `evolve` and with the sketch. After each entry it compares the 20 fields of the old state with the same values of the
  new state. The result on 2026-12-02: **83 of 83 journals give the same state after each entry, and the sketch refuses
  no entry.** The journals hold 3,165 entries of 20 kinds. This includes the ids that `startCall` gives: no real
  journal has a gap in the ids of a cell.
- Two mutants show that the check can fail. With `step + 2` in place of `step + 1` after a cell, 42 journals give a
  different state. With `lastCall + 2` as the id of a call, 43 journals have an entry that the sketch refuses.
- No local journal has `GoalLoopStarted`, `GoalChecked`, `GoalLoopEnded` or `GoalChanged`. The transitions of the goal
  loop compile, but no real data tested them.

To run the check again, compile the modules with sbt, and write the class path of `harnessHost` to a file. `export`
does not compile, so the classes of the modules must be current:

```bash
sbt -batch "export harnessHost/Compile/fullClasspath" | tail -1 > target/session-state-classpath.txt
```

Then fold the journals with the sketch. `scala-cli` takes each item of the class path as its own `--extra-jars`
option:

```bash
cd docs/code-harness/session-state
args=(); while IFS= read -r e; do args+=(--extra-jars "$e"); done < <(tr ':' '\n' < ../../../target/session-state-classpath.txt)
scala-cli run --server=false --scala 3.10.1 "${args[@]}" TypedSessionState.scala CheckJournals.scala \
  --main-class dspy4s.harness.kernel.typed.checkJournals -- ~/.dspy4s/harness/sessions
```

The last line of the output gives the count of the journals that fold to the same state. A journal that does not
gives one line, with the first entry that the sketch refuses or the first entry after which the states differ.

## 6. The steps

1. **The typed state and the fold.** The types of 4.1, the transitions of 4.3, and `evolve` as in 4.5. `allowed` calls
   `evolve`. The old fields stay as methods. `state` returns an `Either`. The laws S1, S2, S5 and S6, and a test that
   folds synthetic journals with both versions while the old `evolve` still exists. Built (6.1): in the kernel only
   `SessionState.scala` and `Decide.scala` changed, because the other files read the old fields through the methods.
   The readers and writers of the fold in the harness, the host and the CLI changed, and so did the tests.
2. **Moves for the writers, and `react`.** `Commit(moves)`, `Work` in place of `Next`, `closeTurn` in place of `closing`,
   the ids of calls from `startCall`, and `react` in place of the ten places of 4.6. The laws S3 and S4. Files: the 18
   places of section 1, `Decide.scala` and `Next.scala`. Built (6.2).
3. **The format number and the upcasts.** The column, the reader, the fixtures (Q2), and the law S7. Files:
   `SessionFile.scala` and a new file for the upcasts. Not built (6.3).
4. **The sender.** `Input(from: Sender)` (format 2), and the command types of 4.7 (Q6). The sender in the entry is
   built, and the command types are not (6.3).
5. **The groups of `Entry`** (optional, Q5). Format 3. Not built (6.3).

Each step keeps the tests green and keeps S2 true for the local journals.

### 6.1 Step 1 as built

Step 1 is on the branch `worktree-typed-session-state`, 2026-12-02. It differs from sections 4.1 to 4.5 in these points:

- **Names.** The kernel uses `LiveParts` for `Live`, `TurnAt` for `Turn` and `OpenLife` for `Open`. 51 files import
  `kernel.*`, and the CLI has its own `Live`, and the guest API and the inspector have their own `Turn`. The same name
  in two places of one file does not compile. After step 4, three more names changed, so that the check of the
  blueprint (`scripts/blueprint/blueprint.py`) finds each name in one place only: `SessionData` for `Common`,
  `closeTurn` for `finish`, and `EntryRefused` for the error of the fold, which had the name of `Rejection.OutOfOrder`.
  This file uses the new names.
- **The files.** `SessionState.scala` holds the types, `Moves.scala` the transitions, and `Evolve.scala` the router,
  the folds and `checkedMove`. In the code, `Move.checked` of 6.2 is `checkedMove`, because a function of the
  companion of `Move` and the router in another file made a cycle in the plan of the blueprint.
- **The transitions are `private[kernel]`.** In step 1 only `evolve` calls them, so the files that import `kernel.*` do
  not see names such as `stop`, `end` and `input`. Step 2 decides how the writers reach them.
- **The id of a call.** `startCall` takes the id of the entry, and it keeps the rule of today: the cell of the id, and an
  `n` above `lastCall`. Step 2 makes the kernel give the id.
- **`decide` checks its entries.** `decide` folds the entries of each command from the state, and an entry that does not
  fold gives `Rejection.OutOfOrder` (S3 for `decide`). `allowed` is a check of the kinds that a `Commit` can give, then
  `evolve`.
- **The writers.** `Writer` and `MemoryJournal` fold the masked rows before they write them, so a row that does not fold
  is never on disk. The host folds the journal when it opens a session, refuses a journal that does not fold, and gives
  the fold to the `Writer`.
- **The readers that only show the state.** `foldedPrefix(journal)` gives the state after the longest prefix that
  folds. `Window`, `Context` and the row of the catalog use it.
- **The tests.** `TestStates` in the kernel tests has `folded`, `evolved`, `forkedOf` and `edit`. `edit` builds a state
  from the fields of the flat state, and it fails the test for a combination that no journal makes. The harness depends
  on the kernel tests (`test->test`), so the harness, the host and the CLI use the same helpers. 11 kernel laws applied
  an entry where no journal has it, for example `Ended` in a turn, and now apply it only where `decide` can give it. 2
  CLI tests built a closed session with a pending call, and now build an open one.
- **The oracle.** `FlatState.scala` in the kernel tests is a frozen copy of the flat state and its total `evolve`. The
  law S2 compares the two folds after each entry of the random runs.

The checks: 183 kernel tests (with 8 new laws), 334 harness tests, 249 host tests, 190 CLI tests and 130 inspector tests
pass, and `fmtCheck` passes. Two mutants of the router show that S1 and S2 can fail. The fold of the 84 local journals
(3,174 entries) with the new kernel gives the fields of the oracle after each entry.

### 6.2 Step 2 as built

Step 2 is on the same branch, 2026-12-02. It differs from 4.3 and 4.6 in these points:

- **The check of a commit.** `Command.Commit` takes moves, but the journal does not compare only the `seq` numbers. It
  checks each entry of a move again with `evolve` at its state now, as `allowed` did. A message of the person can come
  while a cell runs, and a check of the `seq` numbers would make each later intent of the cell stale. A move shows that
  its entry was legal at the state that its writer read. The check at the commit covers a stop or another change after
  that read.
- **`Moves`.** The transitions are in `object Moves`. The ones that a `Commit` can give are public, and the others are
  `private[kernel]`. A writer imports `Moves.*`. `checkedMove` and `checkedMoves` turn a raw entry into a move at
  runtime, for the tests and for a tool.
- **The narrowing.** `At` has `asIdle`, `asReleasing`, `asOpen`, `asTurn`, `asPolicy` and `asCell`, so a writer gets the
  typed state that a transition needs.
- **`Next`.** The enum keeps its name. Each case holds the typed state of its work: `CallPolicy` a `Running` turn
  before a step, `RunCell` a `Running` cell, `End` the turn, and `CheckGoal` the idle session.
- **The ids of the calls.** `startCall` gives the id, and `evolve` refuses an `EffectStarted` with another id. The
  recorder of a cell has no counter now.
- **The end of a turn.** `closeTurn`, `closeCalls` and `finishCell` replace `closing`, and `repair` gives moves.
- **`react`.** One rule after each command (4.6). Q1 is decided: `Begin` follows the same rule as each other command.
  One test changed: it built a session with no goal and a loop at its limit with the raw fold, but through `decide` the
  end of that turn ends the loop with `Limit`. The test now uses a session with a goal.
- **The tests.** The kernel tests have `commitOf`, `moveOf`, `movesOf` and `nextPlan`, and the harness tests have
  `commitEntries`. The run generator makes its moves with the transitions, and a late entry is a move from an old
  state. Two laws of `decide` changed: an id must be the next id of the cell, and a late outcome is a move from the time
  when the call was open.
- **The laws.** S3 checks each move that a writer can make at each state of the runs, and S4 checks `react` after each
  command and after `react` itself.

The checks: 185 kernel tests, 334 harness tests, 249 host tests, 190 CLI tests and 130 inspector tests pass, and
`fmtCheck` passes. The fold of the 85 local journals (3,190 entries) gives the fields of the oracle after each entry,
so each real journal has the ids that the kernel gives.

### 6.3 Steps 3 to 5 as decided

On 2026-12-02 the user said that the harness has no users, and no session worth keeping. So a change can break the
format of the journal when it makes the system simpler. These decisions follow from that, and from a review of the
callers:

- **Step 3 is not built.** The format number and the upcasts of 4.8 exist only to read old journals. A change of the
  format now makes an old journal unreadable, with a clear error from the reader. The first change of the format after
  real users exist adds them.
- **The first part of step 4 is built.** `Input` has a last field `from: Source`. `evolve` reads the sender of a
  message from the entry, so the fold reads nothing from `Meta`. `sourceOf` gives an `Input` its own `from`, so the
  meta and the entry agree. `decide` gives the sender to the `Input` of `Send` and `Begin`, and the harness to the
  message of a grant and to the goal message. The readers that show who wrote a message (the CLI, the inspector, the
  window, the memory, the goal leaf and the reports of 8.6) read `from`.
- **The second part of step 4 is not built.** The only command that only the person can send is `StartLoop`, and only
  the `/goal` line of the CLI makes it. A second command enum with its own path in `decide` would replace one check at
  runtime, and it would add more code than it removes. `Rejection.NotPerson` stays.
- **Step 5 is not built.** The groups of 4.9 change each match on `Entry` in five modules. Their main use was a reader
  of an older version that skips the notes that it cannot decode, and no such reader exists. The router of `evolve`
  already takes all the notes in one case.

The effect on old journals: a journal from before step 4 does not decode, because each `Input` in it has no `from`. The
reader says `missing required field "from"`. 60 of the 85 local journals have an `Input`. Move `~/.dspy4s/harness`
away before a host of this branch starts.

The checks: 185 kernel tests, 334 harness tests, 249 host tests, 190 CLI tests and 130 inspector tests pass, and
`fmtCheck` passes. The law S2 still compares the typed fold with the frozen flat fold on the random runs, where the
meta of each `Input` holds its sender.

## 7. What stays out

- **Types for the order of a whole journal**, for example indexed monads or session types. The journal comes from disk,
  so each design keeps one check at runtime when it reads a journal. 4.3 gives the same safety to the writers at a lower
  cost.
- **A flat product of independent regions.** The regions share entries and guards: one `TurnStarted` changes the turn,
  the pending calls, the loop and the unattended count. A flat product would make invalid states possible again, for
  example a goal loop in a closed session.
- **Stored snapshots of the state.** The code never stores the state, and so the shape of the state can change freely.
  A snapshot would need its own migrations.

## 8. Open questions

- **Q1.** Decided on 2026-12-02: `Begin` follows the one rule of `react` (6.2). `TurnLimit.AtMost(turns: Int)` still
  allows a count of 0 or less, which no source makes.
- **Q2.** Decided on 2026-12-02: no fixtures, because step 3 is not built (6.3).
- **Q3.** Keep the old fields as methods for good, or move each reader to a match on `life` after step 1?
- **Q4.** Decided on 2026-12-02: the sketch and the check are in git, in `session-state/` next to this file.
- **Q5.** Decided on 2026-12-02: step 5 is not built (6.3).
- **Q6.** Decided on 2026-12-02: no split of the commands (6.3).
