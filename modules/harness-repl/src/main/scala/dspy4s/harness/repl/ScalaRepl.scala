package dspy4s.harness.repl

import dotty.tools.dotc.ast.untpd
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.reporting.Diagnostic
import dotty.tools.dotc.util.SourceFile
import dotty.tools.repl.{HarnessDriver, Newline, ParseResult, Parsed, State, SyntaxErrors}
import dspy4s.harness.guest.*
import dspy4s.harness.kernel.{CellOutcome, timeWords}
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import java.io.{ByteArrayOutputStream, File, OutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Paths
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.{nowarn, tailrec}
import scala.concurrent.duration.*

/** The values behind the givens of a REPL (5.2): a handler for each capability, and the `Turn`. The mode says which of
  * them the preamble binds, and how: the bare type reads, and `T^` also writes.
  */
final case class Bindings(
    turn     : Turn,
    files    : Option[Files]     = None,
    shell    : Option[Shell]     = None,
    network  : Option[Network]   = None,
    llm      : Option[Llm]       = None,
    store    : Option[Store]     = None,
    sessions : Option[Sessions]  = None,
    children : Option[Children]  = None,
    hostShell: Option[HostShell] = None
)

/** The result of one cell: the text that it printed, and its outcome. */
final case class CellRun(output: String, outcome: CellOutcome):

  /** The text of the cell for an agent (6). The MCP server and the harness both show this text, so the two agents see
    * the same cell in the same words:
    *   - for a cell that completed, its output
    *   - for a compile error, the lines of the error with their hints
    *   - for a failure, a timeout or a submit, the output and a note of the outcome
    */
  def text: String =
    def withOutput(note: String) = Vector(output, note).filter(_.nonEmpty).mkString("\n")
    outcome match
      case CellOutcome.Ok                  => output
      case CellOutcome.CompileError(lines) => lines.mkString("\n")
      case CellOutcome.Failed(error)       => withOutput(s"The cell failed: $error")
      case CellOutcome.TimedOut(millis)    => withOutput(s"The cell stopped after $millis ms.")
      case CellOutcome.Submitted(value)    => withOutput(s"The cell submitted ${value.print}.")

/** One REPL for each activation (6), in the same JVM, with capture checking and safe mode. The protections of Phase 0
  * hold:
  *   - one cell at a time on its own thread with `Console.withOut`, and `System.out` routed to the cell
  *   - the stop flag at the timeout, and a catch around the run
  *   - an invalid wrapper for a cell that does not complete or does not compile, so a later cell sees only the
  *     definitions from before it
  *   - the unclean flag for a thread that does not stop, the heap guard, and the cell limit
  *
  * After a compile error that confuses the compiler (`confusesCompiler`), `needsRestart` is true, and the host starts a
  * new REPL. A compile error that shows the effect of the defect (`showsArrayDefect`) also sets it, but only after an
  * earlier cell of `run`.
  *
  * Each guest API call goes through a gate: the clock of the guest code stops during a call, and after `submit` or
  * after `callLimit` calls the gate refuses each later call of the cell. A second clock, the wall clock, counts the
  * whole cell with its calls, so a loop of slow calls also stops (`cellWallTimeout`). An interrupt of the thread of
  * `run` stops the cell with the stop flag and an interrupt of the cell thread, waits for the cell as at a timeout, and
  * then goes on to the caller. A cell that the capture checker rejects for the capture set of the enclosing object gets
  * a second try in two parts: the type definitions first, then the rest.
  *
  * @param preamble
  *   the preamble of the session (5.1): its types, `submit` and its inputs
  * @param cellTimeout
  *   the time of the guest code of one cell, with its compile and with no guest API call
  * @param cellWallTimeout
  *   the wall time of one cell, with its compile and its guest API calls. At the limit, the REPL stops the cell as at
  *   `cellTimeout`, and the output gets a hint about jobs. None gives no wall limit.
  * @param cellLimit
  *   the number of cells after which the REPL is full, and the host starts a new one (protection 5 of Phase 0)
  * @param callLimit
  *   the number of guest API calls of one cell. The gate refuses each later call of the cell at once. A call inside a
  *   handler does not count. The default keeps the journal of a cell small, and real cells make far fewer calls.
  * @param secondTry
  *   false only for a check of the second try
  * @param stops
  *   true while the turn of the cell stops (10.3). The wait of `run` reads it, so a stop just before the start of a
  *   cell, which `stopCell` does not see, also ends the cell. A REPL with no host gives false.
  */
final class ScalaRepl(
    mode           : Mode,
    bindings       : Bindings,
    preamble       : String                 = "",
    cellTimeout    : FiniteDuration         = 30.seconds,
    cellWallTimeout: Option[FiniteDuration] = Some(15.minutes),
    cellLimit      : Int                    = 300,
    callLimit      : Int                    = 10000,
    secondTry      : Boolean                = true,
    stops          : () => Boolean          = () => false
) extends AutoCloseable:
  import ScalaRepl.*

  private val absent = absentHandlers(mode, bindings)
  require(absent.isEmpty, s"the mode gives ${absent.mkString(", ")}, and the bindings have no handler for it")

  private val key                                = s"repl-${UUID.randomUUID()}"
  private val capture                            = BoundedOutput(4 * 1024 * 1024)
  private val out                                = PrintStream(capture, true, UTF_8)
  private val driver                             = HarnessDriver(compilerArgs, out, SandboxLoader())
  private val gate                               = CallGate(() => HostBindings.submitted(key).isDefined, callLimit)
  private var state: State                       = driver.initialState
  private var cells                              = 0
  @volatile private var worker: Thread | Null    = null
  @volatile private var cellStart: Long          = 0L
  @volatile private var uncleanThread: Boolean   = false
  @volatile private var memoryStop: Boolean      = false
  @volatile private var hostStop: Boolean        = false
  @volatile private var closedForMemory: Boolean = false
  private var confused: Boolean                  = false

  HostBindings.register(key, gated(bindings, gate))
  HeapGuard.watch(this)
  // The givens read the bindings before safe mode starts. The preamble of the session comes after, in safe mode, so a
  // cell can use its types, `submit` and its inputs.
  for
    chunk <- givensFor(mode, key, bindings.hostShell.nonEmpty) :+ "import language.experimental.safe" :+ preamble
    if chunk.trim.nonEmpty
  do
    val result = execute(chunk)
    if result.outcome != CellOutcome.Ok then
      close()
      throw IllegalStateException(s"the preamble failed: ${result.outcome}\n${result.output}")
  cells = 0

  /** Runs one cell. */
  def run(code: String): CellRun =
    cells += 1
    execute(code)

  /** True when a cell did not stop after its timeout, so its thread still runs (protection 3 of Phase 0). The host then
    * starts a new process at the next safe point.
    */
  def unclean: Boolean = uncleanThread

  /** True when the heap guard stopped a cell of this REPL (protection 4 of Phase 0). The host starts a new REPL. */
  def outOfMemory: Boolean = closedForMemory

  /** True after `cellLimit` cells. The memory of a REPL grows with the square of its cells, so the host starts a new
    * REPL with the preamble, the store and the note of lost names.
    */
  def full: Boolean = cells >= cellLimit

  /** True after a cell with a compile error that confuses the compiler (`confusesCompiler`), and it stays true. Each
    * later Array chain in this REPL fails to compile, so the host starts a new REPL with the preamble, the store and
    * the note of lost names (6).
    *
    * A compile error that shows the effect of the defect (`showsArrayDefect`) also sets it, when an earlier cell of
    * `run` ran in this REPL. The preamble and the givens are not cells of `run`. A cell can cause the defect with no
    * error of its own, so the error of the next Array chain is the first sign. In the first cell, the REPL has no state
    * of an earlier cell, so the same error is a real error, and a new REPL would give it again.
    */
  def needsRestart: Boolean = confused

  /** Steps 2 and 4 of the hard stop (CODE_HARNESS_DESIGN.md, 10.3, phase 7): it interrupts the thread of the running
    * cell, and returns at once. The cell ends with a failure, and the REPL and the definitions of the earlier cells
    * stay. A cell thread that does not end in the wait of `run` makes the REPL `unclean`. With no running cell, it does
    * nothing. The thread that waits in `run` gets no interrupt, so the commits of the worker complete.
    *
    * A proposal for the review: `close` also interrupts the cell, but it removes the bindings, so a stop must not use
    * it.
    */
  def stopCell(): Unit =
    val t = worker
    if t != null then
      hostStop = true
      driver.setStopFlag(true)
      t.interrupt()

  def close(): Unit =
    driver.setStopFlag(true)
    val t = worker
    if t != null then t.interrupt()
    HostBindings.remove(key)
    HeapGuard.unwatch(this)

  /** The bytes that the running cell allocated, for the heap guard. */
  private[repl] def allocatedInCell: Option[Long] =
    val t = worker
    if t == null then None else HeapGuard.allocated(t).map(_ - cellStart)

  /** Stops the running cell for the heap guard, and closes the REPL. */
  private[repl] def stopForMemory(): Unit =
    val t = worker
    if t != null then
      memoryStop = true
      closedForMemory = true
      driver.setStopFlag(true)
      t.interrupt()

  private def execute(code: String): CellRun =
    val whole = executeOnce(code)
    whole.outcome match
      case CellOutcome.CompileError(lines) if secondTry && isCaptureOfObject(lines.mkString(" ")) =>
        split(code).fold(whole)(inTwoParts)
      case _ => whole

  /** The second try (6): the type definitions first, then the rest. A failed second part also hides the first. */
  private def inTwoParts(types: String, rest: String): CellRun =
    val before = state
    val first  = executeOnce(types)
    if first.outcome != CellOutcome.Ok then
      state = before.copy(objectIndex = state.objectIndex)
      first
    else
      val typesIndex = state.objectIndex
      val second     = executeOnce(rest)
      if second.outcome != CellOutcome.Ok then invalidate(typesIndex)
      CellRun(Vector(first.output, second.output).filter(_.nonEmpty).mkString("\n"), second.outcome)

  private def executeOnce(code: String): CellRun =
    capture.reset()
    HostBindings.clearSubmit(key)
    gate.reset()
    ParseResult(code.stripTrailing() + "\n")(using state) match
      case parsed: Parsed             => dispatch(parsed)
      case SyntaxErrors(_, errors, _) => compileError(errors.map(describe).toVector)
      case Newline                    => CellRun("", CellOutcome.Ok)
      case other                      => CellRun("", CellOutcome.Failed(s"the REPL gave $other"))

  private def dispatch(parsed: Parsed): CellRun =
    val before         = state
    val result         = AtomicReference[Either[Throwable, State] | Null](null)
    val body: Runnable = () =>
      result.set(
        try
          Console.withOut(out):
            Console.withErr(out):
              driver.resetEvaluationError()
              Right(driver.runParsed(parsed)(using before))
        // The thread of a cell gives each failure to the host: a compiler crash, and the stop of the stop flag.
        catch case t: Throwable @nowarn("id=E235") => Left(t)
      )
    val thread = Thread(null, body, key, 64L << 20)
    thread.setDaemon(true)
    memoryStop = false
    hostStop = false
    // The flag belongs to the loader, not to the thread. A reset here, and not on the thread of the cell, keeps a stop
    // that comes before the cell thread runs.
    driver.setStopFlag(false)
    cellStart = HeapGuard.allocated(thread).getOrElse(0L)
    worker = thread
    thread.start()
    val started = System.nanoTime()
    // The clock of the cell counts only the guest code: the gate takes out the time of the guest API calls.
    def guestNanos = System.nanoTime() - started - gate.callNanos
    // The wall clock counts the guest API calls too, so a loop of slow calls also stops (D1).
    def wallSpent = cellWallTimeout.exists(limit => System.nanoTime() - started >= limit.toNanos)
    try
      try
        while
          thread.isAlive && guestNanos < cellTimeout.toNanos && !wallSpent && !memoryStop && !hostStop && !stops()
        do thread.join(10)
      catch
        case interrupt: InterruptedException =>
          // The caller of `run` stops, for example at the end of a program call (9). The stop flag does not reach host
          // code, such as a child of `rlm`, so the cell also gets an interrupt, and it ends before the caller goes on.
          stop(thread, before): Unit
          throw interrupt
      if memoryStop then stoppedForMemory(thread, before)
      else if hostStop || stops() then
        CellRun(stop(thread, before), CellOutcome.Failed("the host stopped the cell, because the turn stops"))
      else if thread.isAlive then
        // The guest limit comes first, so the wall limit applies only to a cell with guest time left.
        cellWallTimeout match
          case Some(wall) if guestNanos < cellTimeout.toNanos => wallTimedOut(thread, before, wall)
          case _                                              => timedOut(thread, before)
      else
        result.get() match
          case Left(t) =>
            invalidate(before.objectIndex + 1)
            CellRun(shortTrace(capture.text), CellOutcome.Failed(t.toString))
          case Right(newState) =>
            state = newState
            HostBindings.submitted(key) match
              case Some(value) =>
                // A cell that ended by `submit` defines no name, because the signal leaves the cell (5.1).
                // `withoutSignal` removes each line `at ...`, so the output has no frame for `shortTrace`.
                invalidate(newState.objectIndex)
                CellRun(withoutSignal(capture.text), CellOutcome.Submitted(value))
              // The REPL hides the wrapper of a cell that does not compile (`afterFailedCompilation`).
              case None if parsed.reporter.hasErrors => compileError(capture.text.linesIterator.toVector)
              // The error is the text of the exception, not the first line of the output: the cell can print before
              // it throws. The output keeps the printed lines and the short trace.
              case None => driver.evaluationError match
                  case Some(error) =>
                    invalidate(newState.objectIndex)
                    CellRun(shortTrace(capture.text), CellOutcome.Failed(error))
                  case None => CellRun(shortTrace(capture.text), CellOutcome.Ok)
          case null => CellRun(shortTrace(capture.text), CellOutcome.Failed("the cell gave no result"))
    finally worker = null

  private def stop(thread: Thread, before: State): String =
    driver.setStopFlag(true)
    thread.interrupt()
    thread.join(5000)
    if thread.isAlive then uncleanThread = true
    invalidate(state.objectIndex.max(before.objectIndex + 1))
    // The cut of the stop trace comes first, so it reads the trace as the REPL printed it. Then `shortTrace` cuts only
    // the traces that stay.
    shortTrace(withoutStopTrace(capture.text))

  private def timedOut(thread: Thread, before: State): CellRun =
    CellRun(stop(thread, before), CellOutcome.TimedOut(cellTimeout.toMillis))

  /** Stops a cell at its wall limit `wall`, as `timedOut` does, and adds the hint of `wallHint` to the output. */
  private def wallTimedOut(thread: Thread, before: State, wall: FiniteDuration): CellRun =
    val output = Vector(stop(thread, before), wallHint(wall.toMillis)).filter(_.nonEmpty).mkString("\n")
    CellRun(output, CellOutcome.TimedOut(wall.toMillis))

  private def stoppedForMemory(thread: Thread, before: State): CellRun =
    CellRun(
      stop(thread, before),
      CellOutcome.Failed("the heap was full, so the host stopped the cell and closes the REPL")
    )

  /** Hides the wrapper of a cell that did not complete, as atc does. The earlier definitions stay. */
  private def invalidate(index: Int): Unit =
    state = state.copy(
      objectIndex = state.objectIndex.max(index),
      invalidObjectIndexes = state.invalidObjectIndexes + index
    )

  private def compileError(diagnostics: Vector[String]): CellRun =
    val text = diagnostics.mkString("\n")
    // `run` counts the current cell too, so `cells > 1` means an earlier cell of `run`.
    if confusesCompiler(text) || (cells > 1 && showsArrayDefect(text)) then confused = true
    CellRun(text, CellOutcome.CompileError(diagnostics ++ hint(text).map(h => s"Hint: $h")))

  /** The type definitions and the rest of a cell, with the imports in both parts, or `None` when a part is empty. */
  private def split(code: String): Option[(String, String)] =
    given Context = state.context
    ParseResult(SourceFile.virtual("cell", code))(using state) match
      case parsed: Parsed =>
        val trees   = parsed.trees
        val imports = trees.collect { case i: untpd.Import => i }
        val types   = trees.filter {
          case _: untpd.TypeDef | _: untpd.ModuleDef => true
          case _                                     => false
        }
        val rest = trees.filter {
          case _: untpd.TypeDef | _: untpd.ModuleDef | _: untpd.Import => false
          case _                                                       => true
        }
        def text(part: List[untpd.Tree]): String = (imports ++ part).map(t =>
          code.substring(t.sourcePos.start, t.sourcePos.end)
        ).mkString("\n")
        if types.isEmpty || rest.isEmpty then None else Some((text(types), text(rest)))
      case _ => None

object ScalaRepl:

  /** The options of Phase 0 and of the checks of section 12. */
  private lazy val compilerArgs: Array[String] = Array(
    "-classpath",
    guestClasspath,
    "-color:never",
    "-language:experimental.captureChecking",
    "-language:experimental.modularity",
    "-Yexplicit-nulls",
    "-Xrepl-interrupt-instrumentation:true"
  )

  /** The compile classpath of a cell: the Scala library, the guest API, its JSON, and the host bindings. */
  private lazy val guestClasspath: String =
    StdRouting.install()
    List(
      Class.forName("scala.Predef$"),
      classOf[scala.deriving.Mirror],
      classOf[Files],
      classOf[Json],
      classOf[Chunk[?]],
      classOf[Bindings]
    ).map(c => Paths.get(c.getProtectionDomain.getCodeSource.getLocation.toURI).toString).distinct
      .mkString(File.pathSeparator)

  /** The preamble of a mode (5.2): one given for each capability that the mode gives (`Capability.all`), and the
    * `Turn`. The bindings come from the registry with the key of this REPL. Each given reads its handler inline from
    * the registry, before safe mode starts, so a cell cannot name the bindings.
    *
    * The preamble has no top-level val of the `Bindings`. With such a val, the capture checker of the 3.10 nightly gave
    * each Array result of a later cell in safe mode a capture set, so `xs.map(f).sum` did not compile.
    */
  def givensFor(mode: Mode, key: String, hostExec: Boolean = false): Vector[String] =
    val bindings = s"""dspy4s.harness.repl.HostBindings.take("$key")"""

    def bind(c: Capability): Option[String] =
      val value = s"$bindings.${c.field}.get"
      if c.givenIn(mode, full = true, hostExec = hostExec) then
        Some(s"@assumeSafe given ${c.givenName}: (${c.name}^) = $value")
      else if c.givenIn(mode, full = false, hostExec = hostExec) then
        Some(s"@assumeSafe given ${c.givenName}: ${c.name} = $value")
      else None
    Vector(
      """import language.experimental.captureChecking
        |import caps.*
        |import dspy4s.harness.guest.*
        |import dspy4s.harness.guest.api.*""".stripMargin,
      s"@assumeSafe given turn: Turn = $bindings.turn",
      s"""@assumeSafe def submitValue[A](value: A)(using d: Data[A]): Nothing =
         |  dspy4s.harness.repl.HostBindings.submit("$key", d.encode(value))""".stripMargin
    ) ++ Capability.all.flatMap(bind)

  /** The capabilities that the mode gives and that the bindings do not have. */
  private def absentHandlers(mode: Mode, b: Bindings): Vector[String] =
    Capability.all.collect { case c if c.givenIn(mode, full = false) && c.handler(b).isEmpty => c.field }

  /** The error of the capture checker that the second try answers (6). Its text spans two lines of the diagnostic. */
  private def isCaptureOfObject(text: String): Boolean =
    text.contains("is not included in the allowed capture set") && text.contains("of the enclosing object")

  private def describe(d: Diagnostic): String =
    val pos = d.pos
    if pos.exists then s"Line ${pos.line + 1}: ${d.message}" else d.message

  /** Removes the trace that the REPL prints when a stop ends a cell: the trace of the stop flag, and the trace of an
    * `InterruptedException`, because the stop also interrupts the cell thread, for example in a guest call. The model
    * reads the output in the next turn, and the outcome of the cell already gives the reason of the stop.
    *
    * The trace of the stop flag starts with the line `java.lang.ThreadDeath`, and its first frame is in `StopRepl`. The
    * cut starts at the first line of the trace, not at the frame, so no line of the trace stays.
    */
  private def withoutStopTrace(output: String): String =
    val lines = output.linesIterator.toVector
    val last  = lines.lastIndexWhere(l =>
      l.startsWith("java.lang.ThreadDeath") || l.contains("StopRepl") || l.startsWith("java.lang.InterruptedException")
    )
    if last < 0 then output
    else
      val start = lines.lastIndexWhere(l => !isFrame(l), last).max(0)
      lines.take(start).mkString("\n").stripTrailing()

  /** The hint of a cell that the wall limit stopped (D1). The wall time counts the guest API calls too. */
  private def wallHint(millis: Long): String =
    s"Hint: The cell used its wall time of ${timeWords(millis)}, with its guest API calls, so the host stopped it. " +
      "Long work needs a job: start it with spawn, and wait for it with waitJob in later cells."

  /** True for a frame line of a trace that the REPL prints: `at ...`, `... 35 elided`, or `... 3 more`. The line of
    * `shortTrace`, `... 9 frames of the guest API call`, is also a frame, so the walk of `withoutStopTrace` goes over
    * it.
    */
  private def isFrame(line: String): Boolean =
    val text = line.trim
    text.startsWith("at ") || callFrames.matches(text) ||
    (text.startsWith("... ") && (text.endsWith(" elided") || text.endsWith(" more")))

  /** The line of `shortTrace` that counts the frames of a guest API call that it cut. */
  private val callFrames = """\.\.\. \d+ frames? of the guest API call""".r

  /** Cuts the frames of a guest API call from each trace in the output of a cell. The model reads the output in each
    * later prompt, and the memory summaries read it too, but the model cannot use these frames. The first frame of the
    * harness stays, because it shows a developer where the host threw or called the JDK.
    *
    * The rule applies to each run of frame lines (`isFrame`). A line that is not a frame ends a run, for example
    * `Caused by: ...` or a printed line. A frame of the harness is a line whose trimmed text starts with `at dspy4s.`.
    * The frames of a run up to its last frame of the harness are in a guest API call: no guest API call takes a
    * function of the cell, so a frame of the cell is never above a frame of the harness. These frames become the first
    * frame of the harness and one line `... N frames of the guest API call`, with the indent of the frames. The frames
    * after the last frame of the harness stay, for example the frames of a lambda of the cell and the line
    * `... 35 elided`. A run with no frame of the harness, or with one at its top, does not change. A line that is not a
    * frame never changes.
    */
  private[repl] def shortTrace(output: String): String =
    def isHarness(line: String) = line.trim.startsWith("at dspy4s.")

    def cut(run: Vector[String]): Vector[String] =
      val first = run.indexWhere(isHarness)
      val last  = run.lastIndexWhere(isHarness)
      // The lines 0 to `last` are the frames of the call. The first frame of the harness stays, so `last` frames go.
      if first < 0 || last == 0 then run
      else
        val indent = run(first).takeWhile(_.isWhitespace)
        val noun   = if last == 1 then "frame" else "frames"
        run(first) +: s"$indent... $last $noun of the guest API call" +: run.drop(last + 1)
    @tailrec def walk(rest: Vector[String], done: Vector[String]): Vector[String] =
      if rest.isEmpty then done
      else
        val (text, tail)    = rest.splitAt(rest.segmentLength(l => !isFrame(l)))
        val (frames, after) = tail.splitAt(tail.segmentLength(isFrame))
        walk(after, done ++ text ++ cut(frames))
    val lines = output.linesIterator.toVector
    val short = walk(lines, Vector.empty)
    if short == lines then output else short.mkString("\n")

  /** Removes the line of the signal of `submit`, and its trace (5.1). */
  private def withoutSignal(output: String): String =
    output.linesIterator.filterNot(l => l.contains("SubmitSignal") || l.trim.startsWith("at ")).mkString("\n")

/** The signal of `submit`. A `ControlThrowable` has no stack trace, and `NonFatal` and `Try` do not catch it. */
final class SubmitSignal extends scala.util.control.ControlThrowable("submit")

/** The bindings of each REPL, with the key of that REPL. The preamble reads them before safe mode starts. */
object HostBindings:
  private val bindings = ConcurrentHashMap[String, Bindings]()
  private val submits  = ConcurrentHashMap[String, Json]()

  def register(key: String, value: Bindings): Unit = bindings.put(key, value): Unit

  def take(key: String): Bindings =
    Option(bindings.get(key)).getOrElse(throw IllegalStateException(s"no bindings for $key"))

  def remove(key: String): Unit =
    bindings.remove(key): Unit
    submits.remove(key): Unit

  /** Records the first value of a cell, and ends the cell. A second `submit` of the cell is an error (5.1). */
  def submit(key: String, value: Json): Nothing =
    if submits.putIfAbsent(key, value) != null then
      throw IllegalStateException("submit: this cell has called submit, so it can make no more calls")
    throw SubmitSignal()

  def submitted(key: String): Option[Json] = Option(submits.get(key))

  def clearSubmit(key: String): Unit = submits.remove(key): Unit

/** The parent class loader of each REPL, as in Phase 0 and atc. It gives the shared packages from the class loader of
  * the host, and the JDK for the other names. It hides the class resources: with the interrupt instrumentation, the
  * REPL loader makes an instrumented copy of each class whose bytecode it can read, and the shared classes must stay
  * the classes of the host, for example the registry of the bindings.
  */
private final class SandboxLoader(app: ClassLoader = classOf[Bindings].getClassLoader)
    extends ClassLoader("repl-sandbox", ClassLoader.getPlatformClassLoader):
  private val shared = List("scala.", "dspy4s.harness.", "zio.blocks.")
  private val hidden = List("scala.quoted.runtime.impl.", "scala.tools.")

  override protected def loadClass(name: String, resolve: Boolean): Class[?] =
    if shared.exists(name.startsWith) && !hidden.exists(name.startsWith) then
      val c = app.loadClass(name)
      if resolve then resolveClass(c)
      c
    else super.loadClass(name, resolve)

  override def getResource(name: String): java.net.URL | Null =
    if name.endsWith(".class") then null else super.getResource(name)

/** Sets `System.out` and `System.err` one time to streams that write to `Console.out` and `Console.err` of the current
  * thread. So a guest `System.out.println` goes to the buffer of its REPL, with no lock (protection 2 of Phase 0).
  */
private object StdRouting:
  @volatile private var installed = false

  def install(): Unit =
    synchronized:
      if !installed then
        val _ = (Console.out, Console.err)
        System.setOut(PrintStream(Forward(() => Console.out), true))
        System.setErr(PrintStream(Forward(() => Console.err), true))
        installed = true

  private final class Forward(target: () => PrintStream) extends OutputStream:
    override def write(b: Int): Unit                             = target().write(b)
    override def write(b: Array[Byte], off: Int, len: Int): Unit = target().write(b, off, len)
    override def flush(): Unit                                   = target().flush()

/** An output buffer that keeps at most `limit` bytes. */
private final class BoundedOutput(limit: Int) extends OutputStream:
  private val buffer = ByteArrayOutputStream(8192)

  override def write(b: Int): Unit = synchronized(if buffer.size() < limit then buffer.write(b))

  override def write(b: Array[Byte], off: Int, len: Int): Unit =
    synchronized:
      val room = limit - buffer.size()
      if room > 0 then buffer.write(b, off, math.min(len, room))

  def reset(): Unit = synchronized(buffer.reset())
  def text: String  = synchronized(buffer.toString(UTF_8)).trim
