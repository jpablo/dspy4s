package dspy4s.harness.host

import dspy4s.harness.HarnessLimits
import dspy4s.harness.guest.SessionSchemas.given
import dspy4s.harness.guest.{Mode, StrategyName}
import dspy4s.harness.kernel.TurnLimit
import zio.blocks.schema.Schema

import scala.concurrent.duration.*

/** Modes available for a work session opened by the CLI. The read-only mode also removes shell access. The mode with
  * children adds `rlm` and `rlmBatched` to the work mode, with read-only children (`WorkRuntime.childCeiling`).
  */
enum WorkMode(val key: String, val label: String) derives Schema, CanEqual:
  case Work     extends WorkMode("work", "Work mode")
  case ReadOnly extends WorkMode("read-only", "Read-only files")
  case Children extends WorkMode("children", "Work mode with read-only children (rlm)")

  def capabilities: Mode =
    this match
      case Work     => WorkRuntime.workMode
      case ReadOnly => WorkRuntime.workMode.meet(Mode.readOnly)
      case Children => WorkRuntime.childrenMode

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

  private[host] def limitsFrom(default: HarnessLimits): HarnessLimits =
    import RuntimeLimit.*
    def value(limit: RuntimeLimit, fallback: Int): Int = limitOverrides.getOrElse(limit.key, fallback)
    default.copy(
      steps = value(Steps, default.steps),
      budget = value(ContextChars, default.budget),
      viewChars = value(MemoryChars, default.viewChars),
      cellTimeout = limitOverrides.get(CellSeconds.key).fold(default.cellTimeout)(_.seconds),
      execTimeout = value(CommandSeconds, default.execTimeout),
      maxObservation = value(ObservationChars, default.maxObservation),
      cellLimit = value(CellsPerRepl, default.cellLimit),
      modelCalls = value(ModelCalls, default.modelCalls),
      depth = value(ChildDepth, default.depth),
      batch = value(BatchSize, default.batch),
      summaryCalls = if memorySummaries then value(SummaryCalls, default.summaryCalls) else 0,
      callsPerCell = value(CallsPerCell, default.callsPerCell),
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

/** The stored keys and ranges of the additional runtime limits. */
enum RuntimeLimit(
    val key    : String,
    val label  : String,
    val builtin: Int,
    val min    : Int = 1,
    val max    : Int = Int.MaxValue
):
  case Steps extends RuntimeLimit("steps", "Steps per turn", RuntimeLimit.builtins.steps)
  // The runtime adds the two character budgets and the memory header in an Int.
  case ContextChars extends RuntimeLimit(
        "budget",
        "Context budget (characters)",
        RuntimeLimit.builtins.budget,
        max = Int.MaxValue / 3
      )
  case MemoryChars extends RuntimeLimit(
        "viewChars",
        "Memory view budget (characters)",
        RuntimeLimit.builtins.viewChars,
        max = Int.MaxValue / 3
      )
  case CellSeconds
      extends RuntimeLimit("cellSeconds", "Cell code time (seconds)", RuntimeLimit.builtins.cellTimeout.toSeconds.toInt)
  case CommandSeconds
      extends RuntimeLimit("execTimeout", "Shell command time (seconds)", RuntimeLimit.builtins.execTimeout)
  case ObservationChars
      extends RuntimeLimit("maxObservation", "Cell output (characters)", RuntimeLimit.builtins.maxObservation)
  case CellsPerRepl extends RuntimeLimit("cellLimit", "Cells per REPL", RuntimeLimit.builtins.cellLimit)
  case ModelCalls   extends RuntimeLimit("modelCalls", "Model calls per turn", RuntimeLimit.builtins.modelCalls)
  case ChildDepth   extends RuntimeLimit("depth", "Child depth", RuntimeLimit.builtins.depth, min = 0)
  case BatchSize    extends RuntimeLimit("batch", "Parallel calls", RuntimeLimit.builtins.batch)
  case SummaryCalls extends RuntimeLimit(
        "summaryCalls",
        "Memory summary calls per turn",
        RuntimeLimit.builtins.summaryCalls,
        min = 0
      )
  case CallsPerCell extends RuntimeLimit("callsPerCell", "Tool calls per cell", RuntimeLimit.builtins.callsPerCell)

  def accepts(value: Int): Boolean = value >= min && value <= max

object RuntimeLimit:
  private[host] lazy val builtins: HarnessLimits = HarnessLimits()
