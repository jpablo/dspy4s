package dspy4s.harness.host

import dspy4s.harness.HarnessLimits
import dspy4s.harness.guest.SessionSchemas.given
import dspy4s.harness.guest.{Mode, StrategyName}
import dspy4s.harness.kernel.{ActivationSettings, Limits, SessionConfig, TurnLimit}
import zio.blocks.schema.Schema

import scala.concurrent.duration.*

/** Modes available for a work session opened by the CLI. The read-only mode also removes shell access. The mode with
  * children adds `rlm` and `rlmBatched` to the work mode, with read-only children (`WorkRuntime.childCeiling`). The
  * Open mode adds the network to the mode with children (`WorkRuntime.openMode`, CODE_HARNESS_DESIGN.md 5.4, choice
  * 23).
  */
enum WorkMode(val key: String, val label: String) derives Schema, CanEqual:
  case Work     extends WorkMode("work", "Work mode")
  case ReadOnly extends WorkMode("read-only", "Read-only files")
  case Children extends WorkMode("children", "Work mode with read-only children (rlm)")
  case Open     extends WorkMode("open", "Open mode: work mode with the internet and rlm")

  def capabilities: Mode =
    this match
      case Work     => WorkRuntime.workMode
      case ReadOnly => WorkRuntime.workMode.meet(Mode.readOnly)
      case Children => WorkRuntime.childrenMode
      case Open     => WorkRuntime.openMode

/** Preferences for a CLI launch. For the optional wall and unattended limits, zero removes the limit. The default
  * context strategy of a work session is the prefix summary (CODE_HARNESS_CONTEXT.md, 8.2, the choice of 2026-12-08).
  */
final case class SessionDefaults(
    mode                  : WorkMode         = WorkMode.Work,
    memorySummaries       : Boolean          = true,
    cellWallMinutes       : Option[Int]      = None,
    unattendedTurns       : Option[Int]      = None,
    workAccess            : Mode             = Mode.full,
    workStrategy          : StrategyName     = StrategyName.PrefixSummary,
    workInstructions      : Option[String]   = None,
    controllerInstructions: Option[String]   = None,
    exchangeLog           : Option[Boolean]  = None,
    limitOverrides        : Map[String, Int] = Map.empty
) derives Schema, CanEqual:

  def workCapabilities: Mode                              = mode.capabilities.meet(workAccess)
  def workPrompt: String                                  = workInstructions.getOrElse(WorkRuntime.instructions)
  def controllerPrompt: String                            = controllerInstructions.getOrElse(Controller.instructions)
  def exchangesEnabled(env: Map[String, String]): Boolean =
    ExchangeFile.enabled(env) && exchangeLog.getOrElse(true)

  def limits: HarnessLimits = limitsFrom(RuntimeLimit.builtins)

  /** `default` with each override of `limitOverrides` (`RuntimeLimit.set`), the wall time of a cell and the limit of
    * the unattended turns. With no memory summaries, the summary calls are 0. A key that names no limit changes
    * nothing.
    */
  private[host] def limitsFrom(default: HarnessLimits): HarnessLimits =
    val each = RuntimeLimit.values.foldLeft(default)((limits, limit) =>
      limitOverrides.get(limit.key).fold(limits)(value => limit.set(limits, value))
    )
    each.copy(
      summaryCalls = if memorySummaries then each.summaryCalls else 0,
      cellWallTime = cellWallMinutes.fold(default.cellWallTime)(minutes => Option.when(minutes > 0)(minutes.minutes)),
      unattendedTurns = unattendedTurns.fold(default.unattendedTurns)(turns =>
        if turns > 0 then TurnLimit.AtMost(turns) else TurnLimit.NoLimit
      )
    )

object SessionDefaults:
  /** A `FiniteDuration` must fit in a long count of nanoseconds. */
  val MaxWallMinutes: Int = Long.MaxValue.nanos.toMinutes.toInt

  val workStrategies: Vector[StrategyName] =
    Vector(StrategyName.MemoryTree, StrategyName.PrefixSummary, StrategyName.Window)

/** The stored keys and ranges of the additional runtime limits. The value of each limit has one place in
  * `HarnessLimits` (`of` and `set`) and one place in the facts of an activation (`activated`). Each of the three is a
  * match with a case for each limit, so a new limit gives a compile error until each place handles it (the review of
  * 2026-12-09, finding 7: the activation had no copy of `ContextTokens`, so an override of a session had no effect).
  */
enum RuntimeLimit(
    val key  : String,
    val label: String,
    val min  : Int = 1,
    val max  : Int = Int.MaxValue
):
  case Steps extends RuntimeLimit("steps", "Steps per turn")
  // The runtime adds the two character budgets and the memory header in an Int.
  case ContextChars     extends RuntimeLimit("budget", "Context budget (characters)", max = Int.MaxValue / 3)
  case MemoryChars      extends RuntimeLimit("viewChars", "Memory view budget (characters)", max = Int.MaxValue / 3)
  case CellSeconds      extends RuntimeLimit("cellSeconds", "Cell code time (seconds)")
  case CommandSeconds   extends RuntimeLimit("execTimeout", "Shell command time (seconds)")
  case ObservationChars extends RuntimeLimit("maxObservation", "Cell output (characters)")
  case CellsPerRepl     extends RuntimeLimit("cellLimit", "Cells per REPL")
  case ModelCalls       extends RuntimeLimit("modelCalls", "Model calls per turn")
  case ChildDepth       extends RuntimeLimit("depth", "Child depth", min = 0)
  case BatchSize        extends RuntimeLimit("batch", "Parallel calls")
  case SummaryCalls     extends RuntimeLimit("summaryCalls", "Memory summary calls per turn", min = 0)
  case CallsPerCell     extends RuntimeLimit("callsPerCell", "Tool calls per cell")
  // The tokens of a policy request (CODE_HARNESS_CONTEXT.md, 8.1): they give the limit of the tail. 0 gives no tail. The
  // tail counts the characters in a long, so the upper bound only refuses a value that has no use.
  case ContextTokens extends RuntimeLimit(
        "contextTokens",
        "Request tokens (0: no tail)",
        min = 0,
        max = RuntimeLimit.MaxContextTokens
      )

  def accepts(value: Int): Boolean = value >= min && value <= max

  /** The value of this limit in the default limits of the harness. */
  def builtin: Int = of(RuntimeLimit.builtins)

  /** The value of this limit in `limits`, in the unit of its key: the time of a cell in whole seconds. */
  def of(limits: HarnessLimits): Int =
    this match
      case Steps            => limits.steps
      case ContextChars     => limits.budget
      case MemoryChars      => limits.viewChars
      case CellSeconds      => limits.cellTimeout.toSeconds.toInt
      case CommandSeconds   => limits.execTimeout
      case ObservationChars => limits.maxObservation
      case CellsPerRepl     => limits.cellLimit
      case ModelCalls       => limits.modelCalls
      case ChildDepth       => limits.depth
      case BatchSize        => limits.batch
      case SummaryCalls     => limits.summaryCalls
      case CallsPerCell     => limits.callsPerCell
      case ContextTokens    => limits.contextTokens

  /** `limits` with `value` as the value of this limit, in the unit of its key: an override of a launch or of a session.
    */
  def set(limits: HarnessLimits, value: Int): HarnessLimits =
    this match
      case Steps            => limits.copy(steps = value)
      case ContextChars     => limits.copy(budget = value)
      case MemoryChars      => limits.copy(viewChars = value)
      case CellSeconds      => limits.copy(cellTimeout = value.seconds)
      case CommandSeconds   => limits.copy(execTimeout = value)
      case ObservationChars => limits.copy(maxObservation = value)
      case CellsPerRepl     => limits.copy(cellLimit = value)
      case ModelCalls       => limits.copy(modelCalls = value)
      case ChildDepth       => limits.copy(depth = value)
      case BatchSize        => limits.copy(batch = value)
      case SummaryCalls     => limits.copy(summaryCalls = value)
      case CallsPerCell     => limits.copy(callsPerCell = value)
      case ContextTokens    => limits.copy(contextTokens = value)

  /** `limits` with the value of this limit in an activation of `config`: from the facts `facts` of its host, from the
    * settings `settings` of the activation, or, for the steps, from the configuration. The time of the guest code of a
    * cell keeps the duration of `limits` when the facts hold the same milliseconds. Facts of a host before 2026-12-09
    * hold no tokens of a request, so `limits` keeps its own tokens, the limit of the runtime, as that host did.
    */
  def activated(
      limits  : HarnessLimits,
      config  : SessionConfig,
      facts   : Limits,
      settings: ActivationSettings
  ): HarnessLimits =
    this match
      case Steps        => limits.copy(steps = config.steps)
      case ContextChars => limits.copy(budget = facts.memoryChars)
      case MemoryChars  => limits.copy(viewChars = settings.memoryViewChars)
      case CellSeconds  =>
        val same = facts.cellMillis == limits.cellTimeout.toMillis
        limits.copy(cellTimeout = if same then limits.cellTimeout else facts.cellMillis.millis)
      case CommandSeconds   => limits.copy(execTimeout = facts.commandSeconds)
      case ObservationChars => limits.copy(maxObservation = facts.observationChars)
      case CellsPerRepl     => limits.copy(cellLimit = facts.cellsPerRepl)
      case ModelCalls       => limits.copy(modelCalls = facts.modelCalls)
      case ChildDepth       => limits.copy(depth = facts.depth)
      case BatchSize        => limits.copy(batch = facts.batch)
      case SummaryCalls     => limits.copy(summaryCalls = facts.summaryCalls)
      case CallsPerCell     => limits.copy(callsPerCell = facts.callsPerCell)
      case ContextTokens    => limits.copy(contextTokens = facts.contextTokens.getOrElse(limits.contextTokens))

object RuntimeLimit:
  private[host] lazy val builtins: HarnessLimits = HarnessLimits()

  /** The most tokens of a request: 100 times the default. The value is a constant, because the case `ContextTokens`
    * reads it while this object starts, and a plain `val` is still 0 then.
    */
  inline val MaxContextTokens = 10_000_000
