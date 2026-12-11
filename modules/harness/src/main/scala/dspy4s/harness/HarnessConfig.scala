package dspy4s.harness

import dspy4s.harness.guest.{Access, Mode}
import dspy4s.harness.kernel.{HostFacts, Limits, Logged, SandboxFacts, SessionId, SessionState, TurnLimit}
import dspy4s.harness.sandbox.{Backend, Environment, HostList, Layout}
import zio.blocks.schema.Schema

import java.nio.file.Path
import scala.concurrent.duration.*

/** What a harness needs that an optimizer must not change (CODE_HARNESS_DESIGN.md, 9).
  *
  * @param workspace
  *   the folder of the task. Each call works in a copy (9), and `None` gives an empty folder.
  * @param home
  *   the home folder, for the secret paths of the layout (5.4)
  * @param journals
  *   gets the id and the journal of each call at its end. The owner of a rollout is an optimizer, which reads the
  *   journal (8.6). It also gets the id and the journal of each child of `rlm` at the end of the child, before the
  *   journal of its parent (8.2). Each session of a call has its own id, and the task of a child holds the id of its
  *   parent in `Source.Parent` (phase 7). The children of `rlmBatched` end on several threads, so this function can run
  *   on several threads at the same time.
  */
final case class HarnessEnv(
    workspace: Option[Path],
    home     : Path,
    hosts    : HostList,
    backend  : Option[Backend],
    secrets  : Secrets,
    mode     : Mode                                = HarnessEnv.taskMode,
    journals : (SessionId, Vector[Logged]) => Unit = (_, _) => ()
)

object HarnessEnv:

  /** The mode of a program call: `Files^`, `Shell^`, `Llm^`, `Children^` and `Store^`, as 8.1 gives a rollout. Phase 4
    * had no `Llm^` and no `Children^`, and phase 5 adds them. The bare `Sessions` comes with the sessions of phase 9.
    */
  val taskMode: Mode = Mode(Access.Full, Access.Full, Access.None, Access.Full, Access.None, Access.Full, Access.Full)

/** The limits of a call, which an optimizer must not change (9). `budget` counts the characters of a projection, apart
  * from the view and the tail of the memory tree. After `cellLimit` cells, the REPL is full, and the harness starts a
  * new REPL (6).
  *
  * The sizes that come from `budget` and `maxObservation` (the review of 2026-12-09, finding 2). The journal keeps at
  * most `maxObservation` characters of an output, its start and its end (`Window.cellPreview`). Each other size is a
  * function of these two limits, and no size is a fixed number:
  *   - the observation of the next step has half of `budget` (`Window`). When `maxObservation` is at most half of
  *     `budget`, as with the defaults (16,000 and 20,000), the next step sees a whole output;
  *   - a field of a message of the history has an eighth of `budget` (`Window.fieldChars`, 5,000 with the defaults). An
  *     earlier output keeps its start and its end there, and the messages that its step heard after the cell share the
  *     field with it: each of the two keeps at least half of the field (`Window.seen`). The tail uses the same field
  *     (`tail`), so a turn keeps its messages when it ends;
  *   - the text of the work of a turn that a leaf reads has `turnTextChars`: `budget`, and at least two whole outputs;
  *   - a piece of `manual` has `HarnessManual.pieceChars(maxObservation)` characters, so a cell output holds it whole.
  *
  * @param budget
  *   the characters of a projection, apart from the field memory and the tail of the memory tree: the window, or the
  *   open turn of the memory tree (7.2, choice 10)
  * @param maxObservation
  *   the most characters of the output of a cell that the model sees: its start and its end, with a note that tells how
  *   to read the rest (`Window.cellPreview`). 16,000 since the choice of 2026-12-08: a test of 10 runs for each value
  *   cut 59 to 71% of the outputs at 4,000 characters, and 2 to 15% at 16,000, with the same or a lower token cost.
  * @param viewChars
  *   the most characters of the view of the memory tree (7.2, choice 10). A larger view joins its oldest parts. The
  *   field memory takes at most `MemoryTree.room(viewChars)` characters, on top of `budget`.
  * @param modelCalls
  *   the model calls of one program call, or of one turn of a work session, for the whole tree (8.2): each policy call
  *   of the top session and of each child, and each query. The finisher does not count. The top session keeps the calls
  *   of its next steps, so the queries and the children cannot spend them (`Budget.keep`). A proposal for the review
  *   (step 2 of the RLM plan, 2026-12-07): 200 in place of 60, so a cell can send a batch of about 150 parts of a large
  *   file to the model, or run a batch of children of 10 steps each, in one turn.
  * @param depth
  *   the depth limit of `rlm` (8.2). The top call has the depth 0, and a child has the depth of its parent and 1. A
  *   REPL at the limit has no `Children^`. The default 1 gives children and no grandchildren (2026-12-08): the research
  *   of 2026-12-07 found mixed results for a deeper tree, and Codex and deepseek-harness also use 1.
  * @param batch
  *   the most queries or children that one batch call runs at the same time (6)
  * @param summaryCalls
  *   the calls of the leaves `compress`, `merge` and `shorten` of the memory tree in one turn (7.1), apart from
  *   `modelCalls`. After them, a node gets the line of its source, and a later turn builds it again.
  * @param callsPerCell
  *   the guest API calls of one cell. After them, each later call of the cell fails at once (`ScalaRepl`).
  * @param cellWallTime
  *   the wall-clock limit of one cell, with its guest API calls (`ScalaRepl`). `cellTimeout` counts only the guest
  *   code, so a loop of slow calls has no other end. None gives no wall limit.
  * @param unattendedTurns
  *   the turns in a row that no message of the person starts (8.7). At the limit, a message of another session, the
  *   harness or a job waits for the person. `TurnLimit.NoLimit` never holds a message.
  * @param contextTokens
  *   the most tokens of a policy request of a work session (7.3, choice 22). The tail of the context strategy takes the
  *   tokens that the other parts of the request leave (`tail`). A model with a smaller context window gets a smaller
  *   limit. A limit of 0 gives no tail. The facts of an activation hold it (`Limits.contextTokens`), so an override of
  *   a session reaches the tail of that session (the review of 2026-12-09, finding 7).
  */
final case class HarnessLimits(
    steps          : Int                    = 10,
    budget         : Int                    = 40_000,
    viewChars      : Int                    = MemoryTree.DefaultViewChars,
    cellTimeout    : FiniteDuration         = 30.seconds,
    execTimeout    : Int                    = 600,
    maxObservation : Int                    = 16_000,
    cellLimit      : Int                    = 300,
    modelCalls     : Int                    = 200,
    depth          : Int                    = 1,
    batch          : Int                    = 4,
    summaryCalls   : Int                    = 64,
    callsPerCell   : Int                    = 10_000,
    cellWallTime   : Option[FiniteDuration] = Some(15.minutes),
    unattendedTurns: TurnLimit              = TurnLimit.AtMost(SessionState.UnattendedTurns),
    contextTokens  : Int                    = 100_000
) derives CanEqual:

  /** The limit of the tail for a model with a context window of `window` tokens, or with a window that is not known
    * (7.3, choice 22), with `charsPerToken` characters for each token and no counts of pieces (`TokenMeasure.ratio`).
    * The default is `HarnessLimits.CharsPerToken`, for a caller with no estimate.
    */
  def tail(
      window       : Option[Long],
      room         : Int    = MemoryTree.room(viewChars),
      charsPerToken: Double = HarnessLimits.CharsPerToken.toDouble
  ): TailLimit = tail(window, room, TokenMeasure.ratio(charsPerToken), None)

  /** The limit of the tail in tokens for a model with a context window of `window` tokens, or with a window that is not
    * known (7.3, choice 22; CODE_HARNESS_CONTEXT.md, 8.5, layer 2). `measure` counts the tokens of a message of the
    * tail.
    *
    *   - A request has at most `contextTokens` tokens, and at most the window apart from the tokens of a reply
    *     (`HarnessLimits.ReplyTokens`).
    *   - The tail takes the tokens that stay after the open turn (`budget`), the room of the field memory of the
    *     strategy (`room`), and the fixed parts of a request (`HarnessLimits.FixedChars`). The budget and the room are
    *     in characters, so they count at the ratio of the measure. The room of the memory tree is the room of its view
    *     (`MemoryTree.room`), the room of the prefix summary is the room of its summary (`PrefixSummary.room`), and the
    *     window strategy has no field memory.
    *   - The window strategy puts each text of its budget in it with the same measure (`TokenMeasure.budgetChars`,
    *     CODE_HARNESS_CONTEXT.md, 8.5, D6). So its texts with a count take at most the budget at the ratio. The open
    *     turn of the memory tree and of the prefix summary counts characters.
    *   - With the count of the system message of the last counted request (`system`), the fixed parts are that count,
    *     and the characters of `FixedChars` that stay after the system message, at the ratio. These characters hold the
    *     frames of the fields of the request. With no such count, the fixed parts are `FixedChars` at the ratio.
    *
    * With nothing left, the limit has no tokens, and the strategy has no tail. A field of a message counts as in the
    * open turn (`Window.fieldChars`).
    */
  def tail(window: Option[Long], room: Int, measure: TokenMeasure, system: Option[SystemCount]): TailLimit =
    val tokens = window.fold(contextTokens.toLong)(w => contextTokens.toLong.min(w - HarnessLimits.ReplyTokens))
    val ratio  = measure.charsPerToken
    // The characters of the fixed parts at the ratio, and the tokens of the system message with a count. The division
    // comes last, so a whole ratio gives the exact number of the characters that stay, divided by the ratio.
    val (fixedChars, systemTokens) = system.fold((HarnessLimits.FixedChars, 0.0)) { count =>
      ((HarnessLimits.FixedChars - count.chars).max(0), count.tokens * measure.scale)
    }
    val chars = tokens * ratio - budget.toLong - room - fixedChars
    val left  = math.floor(chars / ratio - systemTokens)
    TailLimit(left.max(0.0).min(Int.MaxValue.toDouble).toInt, Window.fieldChars(budget), measure)

  /** The most characters of the text of the work of a turn that a leaf reads: the transcript of the finisher (9) and
    * the text of the last turn of a goal check (8.5). It is `budget`, the size of the projection of a policy call, and
    * at least two whole outputs of a cell (`maxObservation`), so the leaf sees the newest outputs whole. A longer text
    * keeps its newest part, with a note of the cut (`Harness.transcript`, `turnText`). Before the review of 2026-12-09
    * (finding 2), the goal check had a fixed 12,000 characters, a size for outputs of 4,000 characters.
    */
  def turnTextChars: Int = (2L * maxObservation).min(Int.MaxValue.toLong).toInt.max(budget)

  /** These limits, the backend `backend`, the hosts `hosts` and the secrets of the home folder `home` as the facts of
    * an activation (`HostFacts`). The host gives them in each `Activate`, so the journal shows them. `env` holds the
    * more names of variables of the session (`SessionConfig.env`).
    */
  def facts(backend: Option[Backend], hosts: HostList, home: Path, env: Set[String]): HostFacts =
    HostFacts(
      Limits(
        cellMillis = cellTimeout.toMillis,
        cellWallMillis = cellWallTime.map(_.toMillis),
        callsPerCell = callsPerCell,
        cellsPerRepl = cellLimit,
        commandSeconds = execTimeout,
        observationChars = maxObservation,
        memoryChars = budget,
        modelCalls = modelCalls,
        summaryCalls = summaryCalls,
        batch = batch,
        depth = depth,
        unattendedTurns = Some(unattendedTurns),
        contextTokens = Some(contextTokens)
      ),
      SandboxFacts(
        backend = backend.map(_.name),
        hosts = hosts.patterns.toVector.sorted,
        secretPaths = Layout.secretsUnder(home).map(_.toString),
        secretNames = Layout.secretNames.toVector.sorted,
        env = (Environment.allowed ++ env).filterNot(Environment.isSecret).toVector.sorted
      )
    )

object HarnessLimits:

  /** The characters that count as one token for a caller with no estimate (7.3, choice 22; the decision of 2026-12-10):
    * the default of `tail`. Such a caller is a program call or a child (`OverflowRule.NoRetry`). It cannot call again
    * after an overflow error, so it cannot repair a value that is too high. So it keeps the lower value 3. The recorded
    * summary requests of 2026-12 had 3.1 to 3.8 characters for each prompt token, and other live requests 3.01. So 3
    * keeps a request below its limit of tokens. A work session has an estimate, which starts at `TokenEstimate.Start`
    * (4) and learns the ratio of the model.
    */
  val CharsPerToken = 3

  /** The tokens of a context window that stay free for a reply, with its reasoning (7.3, choice 22). */
  val ReplyTokens = 16_384

  /** The most characters of the fixed parts of a policy request that the tail leaves free (7.3, choice 22): each part
    * of the messages of a request but the projection and the field memory. These are the system message with the
    * instructions, the task with at most two project files of 8,000 characters each (`ProjectFiles`), and the API
    * reference, and the names and the markers of the fields. A law of the host measures them for each mode of the
    * client, with no project files and with two long project files (`WorkLaws`, the live check of 2026-12-09). It
    * measured 28,270 to 35,253 characters with no files, and 44,758 to 51,742 with two long files (the most: the mode
    * with children). The live system message of that check had 33,164 characters. The value before, 30,000, came from
    * an API reference of about 9,000 characters, so the tail had too little room for these parts. A goal of the session
    * adds its text, and the law has no goal. After the first counted request of a model, the count of its system
    * message takes the place of the characters of that message (`SystemCount`, CODE_HARNESS_CONTEXT.md, 8.5, D2).
    *
    * The calls `llmQueryImages` and `httpDownload` (choices 24 and 25) made the API reference longer. On 2026-12-10 the
    * law measured 29,694 to 37,832 characters with no files, and 46,182 to 54,320 with two long files (the most: the
    * Open mode). So the value went from 54,000 to 56,000.
    */
  val FixedChars = 56_000

/** The input of the finisher leaf (9): the task, and the steps of the call as text. */
final case class FinishInput(task: String, transcript: String) derives Schema
