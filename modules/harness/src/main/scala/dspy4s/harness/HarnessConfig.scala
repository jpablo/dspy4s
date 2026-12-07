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
  * @param budget
  *   the characters of a projection, apart from the field memory and the tail of the memory tree: the window, or the
  *   open turn of the memory tree (7.2, choice 10)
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
  *   REPL at the limit has no `Children^`.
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
  *   the most tokens of a policy request of a session with the memory tree (7.3, choice 22). The tail of the memory
  *   tree takes the tokens that the other parts of the request leave (`tail`). A model with a smaller context window
  *   gets a smaller limit. A limit of 0 gives no tail.
  */
final case class HarnessLimits(
    steps          : Int                    = 10,
    budget         : Int                    = 40_000,
    viewChars      : Int                    = MemoryTree.DefaultViewChars,
    cellTimeout    : FiniteDuration         = 30.seconds,
    execTimeout    : Int                    = 600,
    maxObservation : Int                    = 4_000,
    cellLimit      : Int                    = 300,
    modelCalls     : Int                    = 200,
    depth          : Int                    = 2,
    batch          : Int                    = 4,
    summaryCalls   : Int                    = 64,
    callsPerCell   : Int                    = 10_000,
    cellWallTime   : Option[FiniteDuration] = Some(15.minutes),
    unattendedTurns: TurnLimit              = TurnLimit.AtMost(SessionState.UnattendedTurns),
    contextTokens  : Int                    = 100_000
) derives CanEqual:

  /** The limit of the tail of the memory tree for a model with a context window of `window` tokens, or with a window
    * that is not known (7.3, choice 22). A request has at most `contextTokens` tokens, and at most the window apart
    * from the tokens of a reply (`HarnessLimits.ReplyTokens`). The harness counts characters, so a token counts as
    * `HarnessLimits.CharsPerToken` characters. The tail takes the characters that stay after the open turn (`budget`),
    * the room of the view (`MemoryTree.room`), and the fixed parts of a request (`HarnessLimits.FixedChars`). With
    * nothing left, the limit has no characters, and the memory tree has no tail. A field of a message counts as in the
    * open turn (`Window.fieldChars`).
    */
  def tail(window: Option[Long]): TailLimit =
    val tokens = window.fold(contextTokens.toLong)(w => contextTokens.toLong.min(w - HarnessLimits.ReplyTokens))
    val rest   = budget.toLong + MemoryTree.room(viewChars) + HarnessLimits.FixedChars
    val chars  = tokens * HarnessLimits.CharsPerToken - rest
    TailLimit(chars.max(0L).min(Int.MaxValue.toLong).toInt, Window.fieldChars(budget))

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
        unattendedTurns = Some(unattendedTurns)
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

  /** The characters that count as one token (7.3, choice 22). The recorded summary requests of 2026-12 had 3.1 to 3.8
    * characters for each prompt token, so 3 keeps a request below its limit of tokens.
    */
  val CharsPerToken = 3

  /** The tokens of a context window that stay free for a reply, with its reasoning (7.3, choice 22). */
  val ReplyTokens = 16_384

  /** The most characters of the fixed parts of a policy request that the tail leaves free (7.3, choice 22): the
    * instructions, the task with at most two project files of 8,000 characters each (`ProjectFiles`), and the API
    * reference of about 9,000 characters.
    */
  val FixedChars = 30_000

/** The input of the finisher leaf (9): the task, and the steps of the call as text. */
final case class FinishInput(task: String, transcript: String) derives Schema
