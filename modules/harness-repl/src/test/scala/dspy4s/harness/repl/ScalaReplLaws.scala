package dspy4s.harness.repl

import dspy4s.harness.guest.*
import dspy4s.harness.kernel.CellOutcome
import zio.blocks.schema.json.Json

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

/** The files of a test whose read waits for `released`, at most 30 seconds. The read keeps its thread, `reached` counts
  * down when the read starts, and `interrupted` is true when an interrupt ended the wait.
  */
final class BlockingFiles extends Files:
  val reached: CountDownLatch          = CountDownLatch(1)
  val released: CountDownLatch         = CountDownLatch(1)
  @volatile var reader: Option[Thread] = None
  @volatile var interrupted: Boolean   = false

  def read(path: String): String =
    reader = Some(Thread.currentThread())
    reached.countDown()
    try released.await(30, TimeUnit.SECONDS): Unit
    catch
      case e: InterruptedException =>
        interrupted = true
        throw e
    s"the text of $path"

  def fileSize(path : String): Long                                                             = 0L
  def readLines(path: String, from   : Long, count    : Int): Vector[String]                    = Vector.empty
  def grep(path     : String, pattern: String, max    : Int, from: Long, to: Long): Vector[Hit] = Vector.empty
  def write(path    : String, content: String): Unit                                            = ()
  def edit(path     : String, oldText: String, newText: String): Unit                           = ()

/** The files of a test: each read gives a fixed text after `delayMillis`, and the writes go to a list. */
final class FakeFiles(delayMillis: Long = 0L) extends Files:
  @volatile var reads: Vector[String]            = Vector.empty
  @volatile var writes: Vector[(String, String)] = Vector.empty

  def read(path: String): String =
    if delayMillis > 0 then Thread.sleep(delayMillis)
    reads = reads :+ path
    s"the text of $path"

  def fileSize(path : String): Long                                                    = 0L
  def readLines(path: String, from: Long, count: Int): Vector[String]                  = Vector(s"the line $from of $path")
  def grep(path: String, pattern: String, max: Int, from: Long, to: Long): Vector[Hit] =
    Vector(Hit(1L, s"a line of $path"))

  def write(path: String, content: String): Unit                  = writes = writes :+ (path -> content)
  def edit(path : String, oldText: String, newText: String): Unit = writes = writes :+ (path -> s"$oldText>$newText")

/** The `Turn` of a test, with fixed inputs and a fixed clock. */
final class FakeTurn(inputs: Map[String, Json] = Map.empty) extends Turn:
  def now(): Long                         = 1000L
  def input(name  : String): Option[Json] = inputs.get(name)
  def zoom(ref    : String): String       = s"the part $ref of the memory"
  def search(query: String): String       = s"the hits of [$query]"
  def manual(topic: String): String       = s"the topic [$topic] of the manual"
  def command(line: String): String       = s"the client ran [$line]"

/** The files of a test in memory: a read sees each earlier write and edit. A read of a missing file fails, and an edit
  * fails, and changes nothing, when the old text is not in the file one time.
  */
final class MemoryFiles(initial: Map[String, String] = Map.empty) extends Files:
  @volatile var texts: Map[String, String] = initial

  def read(path: String): String = texts.getOrElse(path, throw IllegalArgumentException(s"no file $path"))

  def fileSize(path: String): Long = read(path).getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toLong

  /** The lines of the text with no limit: a line end at the end of the text starts no line. */
  private def lines(path: String): Vector[String] =
    val text = read(path)
    if text.isEmpty then Vector.empty else text.stripSuffix("\n").split("\n", -1).toVector

  def readLines(path: String, from: Long, count: Int): Vector[String] =
    lines(path).slice(from.toInt - 1, from.toInt - 1 + count)

  def grep(path: String, pattern: String, max: Int, from: Long, to: Long): Vector[Hit] =
    val regex = java.util.regex.Pattern.compile(pattern)
    lines(path).zipWithIndex.collect {
      case (line, i) if i + 1L >= from && i + 1L <= to && regex.matcher(line).find() => Hit(i + 1L, line)
    }.take(max)

  def write(path: String, content: String): Unit = texts = texts.updated(path, content)

  def edit(path: String, oldText: String, newText: String): Unit =
    val text = read(path)
    val at   = text.indexOf(oldText)
    if at < 0 || text.indexOf(oldText, at + 1) >= 0 then
      throw IllegalArgumentException(s"the old text is not in $path one time")
    texts = texts.updated(path, text.substring(0, at) + newText + text.substring(at + oldText.length))

/** The commands of a test: `exec` gives a fixed text, and each job ends at once with the exit code 0. The commands go
  * to a list, and the `n` of a job is its place in the list.
  */
final class FakeShell extends Shell:
  @volatile var commands: Vector[String]    = Vector.empty
  @volatile private var stopped: Set[JobId] = Set.empty

  def exec(command: String)(using Files): String =
    commands = commands :+ command
    s"the output of $command"

  def spawn(command: String, report: Boolean)(using Files): JobId =
    commands = commands :+ command
    JobId(1L, commands.size)

  def jobOutput(job: JobId): String                     = s"the output of ${commands.lift(job.n - 1).getOrElse("no job")}"
  def waitJob(job  : JobId, maxSeconds: Int): JobStatus = if stopped(job) then JobStatus.Stopped else JobStatus.Exited(0)
  def stopJob(job  : JobId): Unit                       = stopped = stopped + job

/** The network of a test: each GET gives a fixed body. */
final class FakeNetwork extends Network:
  def get(url     : String): String = s"the body of $url"
  def download(url: String): String = s"/fake/tmp/the file of $url"

/** The LM of a test: the answer names the first line of the prompt. */
final class FakeLlm extends Llm:
  def query(prompt        : String): String                 = s"the answer to ${prompt.linesIterator.nextOption().getOrElse("")}"
  def queryBatched(prompts: Vector[String]): Vector[String] = prompts.map(query)

/** The store of a test in memory, with the keys in the order of their first store. A value goes in at once. */
final class FakeStore extends Store:
  @volatile var values: Vector[(String, Json)] = Vector.empty

  def keys: Vector[String] = values.map(_._1)

  def load[A: Data](key: String): Option[A] =
    values.collectFirst { case (k, v) if k == key => summon[Data[A]].decode(v, key).fold(e => throw e, identity) }

  def store[A: Data](key: String, value: A): Unit =
    val json = summon[Data[A]].encode(value)
    values =
      if keys.contains(key) then values.map((k, v) => if k == key then k -> json else k -> v)
      else values :+ (key -> json)

/** The other sessions of a test: one idle session `s-1`. Each message and each goal goes to a list, and `tell` gives
  * `Delivery.InTurn`.
  */
final class FakeSessions extends Sessions:
  @volatile var told: Vector[(SessionRef, String)] = Vector.empty
  @volatile var goals: Vector[String]              = Vector.empty

  val card: SessionCard = SessionCard(
    session = SessionRef("s-1"),
    goal = "fix the build",
    scope = Some(Scope.Directory("/work/app")),
    owner = "the person",
    parent = None,
    status = "idle",
    lastSeq = 12L,
    read = 3,
    made = Vector("build.sbt"),
    commands = 2,
    head = Some("abc1234"),
    clean = Some(true),
    loop = "off"
  )

  def list(): Vector[SessionCard] = Vector(card)

  def tell(session: SessionRef, message: String): Delivery =
    told = told :+ (session -> message)
    Delivery.InTurn

  def start(goal: String, scope: Scope, strategy: StrategyName, loop: Int): SessionRef =
    goals = goals :+ goal
    SessionRef(s"s-${goals.size + 1}")

  def observe(session: SessionRef, question: String)(using Llm): String = s"the answer of ${session.id} to $question"
  def zoom(session   : SessionRef, ref     : String): String            = s"the part $ref of ${session.id}"
  def search(session : SessionRef, query   : String): String            = s"the hits of [$query] in ${session.id}"

/** The children of a test: each child submits the JSON that `result` gives for its task, by default a text. In a batch,
  * a child whose JSON does not decode gives the error of the decode in its place.
  */
final class FakeChildren(result: String => Json = task => Json.String(s"the result of $task")) extends Children:
  def rlm[A: Data](task: String, inputs: Map[String, String]): A =
    summon[Data[A]].decode(result(task), "rlm").fold(e => throw e, identity)

  def rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])]): Vector[Either[String, A]] =
    tasks.map((task, _) => summon[Data[A]].decode(result(task), "rlmBatched").left.map(_.getMessage))

/** The laws of the REPL: the givens of the modes, the preamble from a shape, submit, and the protections of Phase 0. */
class ScalaReplLaws extends munit.FunSuite:

  override val munitTimeout: Duration = 5.minutes

  private val nothing    = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
  private val readFiles  = nothing.copy(files = Access.Read)
  private val writeFiles = nothing.copy(files = Access.Full)

  private def repl(
      mode       : Mode              = readFiles,
      files      : FakeFiles         = FakeFiles(),
      preamble   : String            = "",
      inputs     : Map[String, Json] = Map.empty,
      cellTimeout: FiniteDuration    = 10.seconds,
      secondTry  : Boolean           = true
  ) =
    ScalaRepl(mode, Bindings(FakeTurn(inputs), files = Some(files)), preamble, cellTimeout, secondTry = secondTry)

  /** A REPL in the mode of the controller, with no children, and the fake sessions. */
  private def controllerRepl() =
    val bindings = Bindings(
      FakeTurn(),
      files = Some(FakeFiles()),
      llm = Some(FakeLlm()),
      store = Some(FakeStore()),
      sessions = Some(FakeSessions())
    )
    ScalaRepl(Mode.controller.copy(children = Access.None), bindings, "", 10.seconds)

  /** The cell of the controller in the live session of 2026-11-15: it groups the cards of sessions() and matches each
    * pair. The compiler defect of `showsVectorPairDefect` refuses it.
    */
  private val groupedCards = "sessions().groupBy(_.status).toVector.sortBy(_._1).foreach { case (status, cards) =>\n" +
    "  println(s\"$status ${cards.size}\")\n}"

  /** The form of the hint for a pair with a Vector: one name for the pair. */
  private val onePair = "foreach(p => println(s\"${p._1} ${p._2.size}\"))"

  private def compileError(run: CellRun): Boolean =
    run.outcome match
      case CellOutcome.CompileError(_) => true
      case _                           => false

  private def pointPreamble(inputs: Vector[(String, DataShape)] = Vector.empty): String =
    preamble(summon[Data[ReplPoint]].shape, inputs).fold(e => fail(e), identity)

  // ── The givens of the modes (5.2) ──

  test("Mode givens: with the bare Files, a cell can read and cannot write") {
    val files = FakeFiles()
    val r     = repl(readFiles, files)
    try
      val read = r.run("""println(read("a.txt"))""")
      assertEquals(read.outcome, CellOutcome.Ok, read.output)
      assert(read.output.contains("the text of a.txt"), read.output)
      assert(compileError(r.run("""write("a.txt", "x")""")), "a cell wrote with the bare Files")
      assert(compileError(r.run("""edit("a.txt", "x", "y")""")), "a cell edited with the bare Files")
      assertEquals(files.writes, Vector.empty)
    finally r.close()
  }

  test("Mode givens: with Files^, a cell can write and edit") {
    val files = FakeFiles()
    val r     = repl(writeFiles, files)
    try
      assertEquals(r.run("""write("a.txt", "x")""").outcome, CellOutcome.Ok)
      assertEquals(r.run("""edit("a.txt", "x", "y")""").outcome, CellOutcome.Ok)
      assertEquals(files.writes, Vector("a.txt" -> "x", "a.txt" -> "x>y"))
    finally r.close()
  }

  test("Mode givens: a capability that the mode does not give does not compile") {
    val r = repl(readFiles)
    try for cell <- Vector(
                      """println(exec("ls"))""",
                      """println(httpGet("https://example.com"))""",
                      """store("k", 1)""",
                      """println(llmQuery("hi"))""",
                      """println(sessions())"""
                    )
      do assert(compileError(r.run(cell)), s"$cell compiled with only the bare Files")
    finally r.close()
  }

  test("Mode givens: zoom(ref) needs no capability, so it compiles in each mode, and it reads the turn") {
    for mode <- Vector(nothing, readFiles, writeFiles) do
      val r = ScalaRepl(mode, Bindings(FakeTurn(), files = Option.when(mode.files != Access.None)(FakeFiles())))
      try assertEquals(r.run("""println(zoom("3.5"))""").output, "the part 3.5 of the memory")
      finally r.close()
  }

  // The request of 2026-12-02: the model reads the manual of the harness when the person asks about the harness, in
  // each kind of session, also in the controller, which has no shell.
  test(
    "Mode givens: manual(topic) needs no capability, so it compiles in each mode, and the empty topic is the default"
  ) {
    for mode <- Vector(nothing, readFiles, writeFiles) do
      val r = ScalaRepl(mode, Bindings(FakeTurn(), files = Option.when(mode.files != Access.None)(FakeFiles())))
      try
        assertEquals(
          r.run("""println(manual("sessions/Scopes"))""").output,
          "the topic [sessions/Scopes] of the manual"
        )
        assertEquals(r.run("""println(manual())""").output, "the topic [] of the manual")
      finally r.close()
  }

  test("Mode givens: a cell cannot name the host bindings") {
    val r = repl(writeFiles)
    try
      assert(compileError(r.run("""val f = host.files""")), "a cell named the bindings of the preamble")
      assert(compileError(r.run("""val b = dspy4s.harness.repl.HostBindings""")), "a cell named the host registry")
    finally r.close()
  }

  test("Mode givens: the bindings must have a handler for each capability that the mode gives") {
    val error =
      intercept[IllegalArgumentException](ScalaRepl(Mode.readOnly, Bindings(FakeTurn(), files = Some(FakeFiles()))))
    assert(error.getMessage.contains("llm, store, sessions"), error.getMessage)
  }

  // ── The preamble and submit (5.1) ──

  test("Shape: a type that a preamble defines from shape reads a value of the first type") {
    val shape = summon[Data[ReplPoint]].shape
    val value = ReplPoint(3, Some("n"))
    val r     =
      repl(preamble = pointPreamble(Vector("p" -> shape)), inputs = Map("p" -> summon[Data[ReplPoint]].encode(value)))
    try
      val run = r.run("""println(p.x + 1); println(p.note)""")
      assertEquals(run.outcome, CellOutcome.Ok, run.output)
      assertEquals(run.output.linesIterator.toVector, Vector("4", "Some(n)"))
    finally r.close()
  }

  test("Submit: a cell that calls submit ends with the first value, and defines no name") {
    val r = repl(preamble = pointPreamble())
    try
      val run = r.run("""val before = 1; submit(5, None); submit(6, None)""")
      assertEquals(run.outcome, CellOutcome.Submitted(summon[Data[ReplPoint]].encode(ReplPoint(5, None))), run.output)
      assert(compileError(r.run("println(before)")), "a cell that ended by submit defined a name")
    finally r.close()
  }

  // In a live run of 2026-11-16, the model wrote api.submit(...), as it writes api.read(...). submit comes from the
  // preamble, so the cell did not compile, and the error had no hint.
  test("Hints: api.submit does not compile, and its hint names submit with no api") {
    val r = repl(preamble = pointPreamble())
    try r.run("""api.submit(5, None)""").outcome match
        case CellOutcome.CompileError(lines) =>
          val hints = lines.filter(_.startsWith("Hint:"))
          assert(hints.exists(h => h.contains("submit(") && !h.contains("api.submit(")), lines.mkString("\n"))
        case other => fail(s"api.submit compiled: $other")
    finally r.close()
  }

  // In a live run of 2026-11-16, write in a mode that only reads files gave the raw error "Found: (files : Files)
  // Required: Files^", with no hint. The controller and the MCP server have such a mode.
  test("Hints: a call that the mode gives only to read does not compile, and its hint says that the mode only reads") {
    val r = repl()
    try r.run("""write("x.txt", "y")""").outcome match
        case CellOutcome.CompileError(lines) =>
          val hints = lines.filter(_.startsWith("Hint:"))
          assert(hints.exists(h => h.contains("Files") && h.contains("only")), lines.mkString("\n"))
        case other => fail(s"write compiled in a mode that only reads: $other")
    finally r.close()
  }

  test("Submit: after submit, the host refuses each later call of the cell and a second submit") {
    val files = FakeFiles()
    val r     = repl(files = files, preamble = pointPreamble())
    try
      val run = r.run(
        """try submit(5, None) catch case _: Throwable => ()
          |val afterRead = scala.util.Try(read("a.txt")).isFailure
          |val afterSubmit = scala.util.Try(submit(6, None)).isFailure
          |println(s"$afterRead $afterSubmit")""".stripMargin
      )
      assertEquals(run.outcome, CellOutcome.Submitted(summon[Data[ReplPoint]].encode(ReplPoint(5, None))), run.output)
      assert(run.output.contains("true true"), run.output)
      assertEquals(files.reads, Vector.empty)
      val next = r.run("""println(read("b.txt"))""")
      assertEquals(next.outcome, CellOutcome.Ok, "a later cell must run again")
    finally r.close()
  }

  // ── The protections of Phase 0 and the clock of a cell (6) ──

  test("A definition stays for later cells, and a compile error changes nothing") {
    val r = repl()
    try
      assertEquals(r.run("val xs = Vector(1, 2, 3)").outcome, CellOutcome.Ok)
      val broken = r.run("""val broken: Int = "x"""")
      assert(compileError(broken), s"${broken.outcome}: ${broken.output}")
      val sum = r.run("println(xs.sum)")
      assertEquals((sum.outcome, sum.output), (CellOutcome.Ok, "6"))
    finally r.close()
  }

  test("A cell that fails at run time defines no name") {
    val r = repl()
    try
      val failed = r.run("val boom: Int = 1 / 0")
      assert(failed.outcome.isInstanceOf[CellOutcome.Failed], failed.toString)
      assert(compileError(r.run("println(boom)")), "a failed cell defined a name")
    finally r.close()
  }

  // In a live session of 2026-11-16, a cell printed a line and then a guest call threw. The outcome of the cell named
  // the printed line and not the exception, so the screen and the journal gave a false reason.
  test("A cell that prints and then throws fails with the text of its exception, and keeps its output") {
    val r = repl()
    try
      val run = r.run("""println("FAKE-LINE")
                        |throw IllegalStateException("FAKE-FAIL")""".stripMargin)
      assertEquals(run.outcome, CellOutcome.Failed("java.lang.IllegalStateException: FAKE-FAIL"))
      assert(run.output.contains("FAKE-LINE"), run.output)
      assert(run.text.contains("The cell failed: java.lang.IllegalStateException: FAKE-FAIL"), run.text)
    finally r.close()
  }

  // In a live session of 2026-11-19, a zoom of the controller with the reference "top" threw in the host. The output of
  // the cell gave the model 10 frames of the harness, which the model cannot use, in each later prompt and in the
  // memory. The first frame of the harness shows where the host threw, so it stays for the developer.
  test("Trace: the trace of a guest call keeps the first frame of the harness and counts the others in one line") {
    val message = "java.lang.IllegalArgumentException: zoom: top is not a reference of the memory."
    val live    = Vector(
      message,
      "  at dspy4s.harness.host.HostSessions.zoom$$anonfun$1(HostSessions.scala:77)",
      "  at scala.util.Either.fold(Either.scala:232)",
      "  at dspy4s.harness.host.HostSessions.zoom(HostSessions.scala:77)",
      "  at dspy4s.harness.Handlers$package$$anon$7.zoom$$anonfun$4(Handlers.scala:361)",
      "  at dspy4s.harness.Recorder.call(Handlers.scala:72)",
      "  at dspy4s.harness.Handlers$package$$anon$7.zoom(Handlers.scala:361)",
      "  at dspy4s.harness.repl.GatedSessions.zoom$$anonfun$2(Guards.scala:99)",
      "  at dspy4s.harness.repl.CallGate.apply(Guards.scala:39)",
      "  at dspy4s.harness.repl.GatedSessions.zoom(Guards.scala:99)",
      "  at dspy4s.harness.guest.api$.zoom(Guest.scala:218)",
      "  ... 35 elided"
    ).mkString("\n")
    assertEquals(
      ScalaRepl.shortTrace(s"FAKE-LINE\n$live\nFAKE-AFTER"),
      Vector(
        "FAKE-LINE",
        message,
        "  at dspy4s.harness.host.HostSessions.zoom$$anonfun$1(HostSessions.scala:77)",
        "  ... 9 frames of the guest API call",
        "  ... 35 elided",
        "FAKE-AFTER"
      ).mkString("\n")
    )
  }

  // In the live check of the cut, a read of a missing file gave 8 frames of the JDK above the first frame of the
  // harness. The host called the JDK, so these frames are in the guest API call too.
  test("Trace: the frames of the JDK above the first frame of the harness go into the count of the guest API call") {
    val read = Vector(
      "java.nio.file.NoSuchFileException: /ws/missing.txt",
      "  at sun.nio.fs.UnixException.translateToIOException(UnixException.java:92)",
      "  at sun.nio.fs.UnixException.rethrowAsIOException(UnixException.java:106)",
      "  at java.nio.file.Files.newByteChannel(Files.java:379)",
      "  at java.nio.file.Files.newInputStream(Files.java:159)",
      "  at dspy4s.harness.LocalFiles.read(Handlers.scala:122)",
      "  at dspy4s.harness.Recorder.call(Handlers.scala:72)",
      "  at dspy4s.harness.guest.api$.read(Guest.scala:200)",
      "  ... 35 elided"
    ).mkString("\n")
    assertEquals(
      ScalaRepl.shortTrace(read),
      Vector(
        "java.nio.file.NoSuchFileException: /ws/missing.txt",
        "  at dspy4s.harness.LocalFiles.read(Handlers.scala:122)",
        "  ... 6 frames of the guest API call",
        "  ... 35 elided"
      ).mkString("\n")
    )
    // With one frame of the harness, the frames of the JDK above it go into the count too.
    val one = Vector(
      "java.lang.IllegalStateException: FAKE",
      "  at java.util.Optional.orElseThrow(Optional.java:403)",
      "  at dspy4s.harness.guest.api$.now(Guest.scala:1)",
      "  ... 32 elided"
    ).mkString("\n")
    assertEquals(
      ScalaRepl.shortTrace(one),
      Vector(
        "java.lang.IllegalStateException: FAKE",
        "  at dspy4s.harness.guest.api$.now(Guest.scala:1)",
        "  ... 1 frame of the guest API call",
        "  ... 32 elided"
      ).mkString("\n")
    )
  }

  test("Trace: a trace with no frame of the harness stays, and the frames after the last frame of the harness stay") {
    val own = Vector(
      "java.lang.ArithmeticException: / by zero",
      "  at scala.math.BigInt.$div(BigInt.scala:10)",
      "  ... 32 elided"
    ).mkString("\n")
    assertEquals(ScalaRepl.shortTrace(own), own)
    val one = Vector(
      "java.lang.IllegalStateException: FAKE",
      "  at dspy4s.harness.guest.api$.now(Guest.scala:1)",
      "  ... 32 elided"
    ).mkString("\n")
    assertEquals(ScalaRepl.shortTrace(one), one)
    // A lambda of the cell called the guest API in a map: its frame and the frame of the map stay.
    val mapped = Vector(
      "java.lang.IllegalArgumentException: no file a.txt",
      "  at dspy4s.harness.repl.MemoryFiles.read$$anonfun$1(ScalaReplLaws.scala:58)",
      "  at scala.collection.immutable.Map$EmptyMap$.getOrElse(Map.scala:262)",
      "  at dspy4s.harness.repl.MemoryFiles.read(ScalaReplLaws.scala:58)",
      "  at dspy4s.harness.guest.api$.read(Guest.scala:200)",
      "  at rs$line$2$.$init$$$anonfun$1(rs$line$2:1)",
      "  at scala.collection.immutable.List.map(List.scala:247)",
      "  ... 30 elided",
      "Caused by: java.lang.IllegalStateException: FAKE-CAUSE",
      "  at dspy4s.harness.host.Jobs.run(Jobs.scala:5)",
      "  at dspy4s.harness.host.Jobs.call(Jobs.scala:9)",
      "  ... 8 more"
    ).mkString("\n")
    assertEquals(
      ScalaRepl.shortTrace(mapped),
      Vector(
        "java.lang.IllegalArgumentException: no file a.txt",
        "  at dspy4s.harness.repl.MemoryFiles.read$$anonfun$1(ScalaReplLaws.scala:58)",
        "  ... 3 frames of the guest API call",
        "  at rs$line$2$.$init$$$anonfun$1(rs$line$2:1)",
        "  at scala.collection.immutable.List.map(List.scala:247)",
        "  ... 30 elided",
        "Caused by: java.lang.IllegalStateException: FAKE-CAUSE",
        "  at dspy4s.harness.host.Jobs.run(Jobs.scala:5)",
        "  ... 1 frame of the guest API call",
        "  ... 8 more"
      ).mkString("\n")
    )
  }

  test("Trace: a cell that a guest call fails gives one frame of the harness in its output") {
    val r = ScalaRepl(readFiles, Bindings(FakeTurn(), files = Some(MemoryFiles())), "", 10.seconds)
    try
      val run = r.run("""println(read("missing.txt"))""")
      assertEquals(run.outcome, CellOutcome.Failed("java.lang.IllegalArgumentException: no file missing.txt"))
      val frames = run.output.linesIterator.map(_.trim).filter(_.startsWith("at ")).toVector
      assertEquals(frames.size, 1, run.output)
      assert(frames.head.contains("MemoryFiles"), run.output)
      assert(
        run.output.linesIterator.exists(_.trim.matches("""\.\.\. \d+ frames? of the guest API call""")),
        run.output
      )
    finally r.close()
  }

  // In a live session of 2026-11-15, the controller grouped the cards of sessions() and matched each pair in a
  // foreach. The cell did not compile: "capability `any` cannot flow into capture set {} of value v".
  //
  // This is a defect of the compiler in safe mode (`showsVectorPairDefect`). A plain compile with no code of the
  // harness gives the same error in Scala 3.10.0, 3.10.1 and the nightlies of 2026-10-15 and 2026-11-08. Each lambda
  // that splits a pair with a Vector into two names fails, with each type of element. The REPL gives a hint. This test
  // is an expected failure: when it passes, a compiler fix came, and the hint can go.
  test("Known compiler defect: a controller cell groups the cards of sessions() and matches each pair".fail) {
    val r = controllerRepl()
    try
      val grouped = r.run(groupedCards)
      assertEquals((grouped.outcome, grouped.output.trim), (CellOutcome.Ok, "idle 1"), grouped.toString)
      val sorted = r.run("for card <- sessions().sortBy(_.lastSeq) do println(card.session.id)")
      assertEquals((sorted.outcome, sorted.output.trim), (CellOutcome.Ok, "s-1"), sorted.toString)
    finally r.close()
  }

  // The old check of the hint read only a Vector of String. The cell of the live session, a Vector of a plain pair and
  // a lambda with two parameters and no case got no hint.
  test("Hints: a lambda that splits a pair with a Vector into two names gets the hint of one name for the pair") {
    val r = controllerRepl()
    try
      for cell <- Vector(
                    groupedCards,
                    "Vector((\"idle\", 1)).groupBy(_._1).foreach { case (k, v) => println(s\"$k ${v.size}\") }",
                    "sessions().groupBy(_.status).foreach((status, cards) => println(s\"$status ${cards.size}\"))"
                  )
      do
        r.run(cell).outcome match
          case CellOutcome.CompileError(lines) =>
            val hints = lines.filter(_.startsWith("Hint:"))
            assert(hints.exists(h => h.contains(onePair) && h.contains(".toList.groupBy(")), lines.mkString("\n"))
          case other => fail(s"$cell compiled, so the compiler defect is gone: $other")
      assert(!r.needsRestart, "the defect does not confuse the compiler, so the REPL needs no restart")
    finally r.close()
  }

  test("Hints: the two forms of the hint for a pair with a Vector compile, also after the error in the same REPL") {
    val r = controllerRepl()
    try
      assert(compileError(r.run(groupedCards)), "the cell of the compiler defect")
      val oneName = r.run(s"sessions().groupBy(_.status).toVector.sortBy(_._1).$onePair")
      assertEquals((oneName.outcome, oneName.output.trim), (CellOutcome.Ok, "idle 1"), oneName.toString)
      val listFirst = r.run(groupedCards.replace("sessions().groupBy(", "sessions().toList.groupBy("))
      assertEquals((listFirst.outcome, listFirst.output.trim), (CellOutcome.Ok, "idle 1"), listFirst.toString)
    finally r.close()
  }

  // A live run found that a chain of Array operations did not compile in a cell: the result of `take` or `map` had
  // the type `Array[...]^{any.rd}`, and the next Array operation needs an Array with no capture set. A plain compile
  // with the same options compiles the same code.
  test("Arrays: a chain of Array operations compiles in a cell, at the top and in a def") {
    val r = repl()
    try
      val chain = r.run("println(Array(1, 2, 3).map(_ + 1).sum)")
      assertEquals((chain.outcome, chain.output.trim), (CellOutcome.Ok, "9"), chain.toString)
      val lines = r.run("val lines = \"a\\nb\\nc\".split(\"\\n\")\nprintln(lines.take(2).toList)")
      assertEquals(lines.outcome, CellOutcome.Ok, lines.toString)
      assert(lines.output.contains("List(a, b)"), lines.output)
      val total =
        r.run("def total(text: String): Int = text.split(\",\").map(_.trim.toInt).sum\nprintln(total(\"1, 2, 3\"))")
      assertEquals(total.outcome, CellOutcome.Ok, total.toString)
      assert(total.output.contains("6"), total.output)
    finally r.close()
  }

  // The cause was a top-level val that holds a value with capabilities. A cell of the model can make such a val too.
  test("Arrays: a chain compiles after a cell that keeps an Array or a capability in a typed val") {
    val r = repl(writeFiles)
    try
      val kept = r.run("val kept: Array[Int] = Array(1, 2, 3)")
      assertEquals(kept.outcome, CellOutcome.Ok, kept.toString)
      val handler = r.run("val handler: Files^ = summon[Files]")
      assertEquals(handler.outcome, CellOutcome.Ok, handler.toString)
      val chain = r.run("println(Array(4, 5).map(_ + 1).sum)")
      assertEquals((chain.outcome, chain.output.trim), (CellOutcome.Ok, "11"), chain.toString)
      val again = r.run("println(kept.map(_ * 2).sum)")
      assertEquals((again.outcome, again.output.trim), (CellOutcome.Ok, "12"), again.toString)
    finally r.close()
  }

  // A defect of the compiler of the 3.10 nightly, also in a bare REPL with no code of the harness: in safe mode, after a
  // failed top-level val with no type, such as `val inferred = summon[Files]`, a later Array chain does not compile.
  // The REPL hides the wrapper of the failed cell, so the compiler keeps the state. The harness starts a new REPL
  // (`needsRestart`). This test is an expected failure: when it passes, a compiler fix came, and the restart can go.
  test("Known compiler defect: after a failed val with no type, a later Array chain compiles".fail) {
    val r = repl(writeFiles)
    try
      assert(compileError(r.run("val inferred = summon[Files]")), "the val needs an explicit type in safe mode")
      val chain = r.run("println(Array(4, 5).map(_ + 1).sum)")
      assertEquals((chain.outcome, chain.output.trim), (CellOutcome.Ok, "11"), chain.toString)
    finally r.close()
  }

  test("Restart: a compile error that confuses the compiler sets needsRestart, and another compile error does not") {
    val r = repl(writeFiles)
    try
      assert(compileError(r.run("println(noSuchName)")))
      assert(!r.needsRestart, "a compile error of a name confuses nothing")
      assert(compileError(r.run("val xs = Array(1, 2, 3)")))
      assert(r.needsRestart, "a failed val with no type confuses the compiler")
    finally r.close()
  }

  // A cell of the model can break the Array chains of later cells with no error of its own: a top-level def whose
  // signature names a type of the same cell. The error of the next chain is the symptom, so it sets needsRestart.
  test("Restart: the Array symptom after an earlier cell sets needsRestart") {
    val r = repl()
    try
      val trigger = r.run("case class I(x: Int)\ndef f(i: I): Int = i.x")
      assertEquals(trigger.outcome, CellOutcome.Ok, trigger.toString)
      assert(!r.needsRestart, "the cell compiled, so nothing asks for a restart yet")
      assert(compileError(r.run("println(Array(4, 5).map(_ + 1).sum)")), "the chain shows the symptom")
      assert(r.needsRestart, "the symptom after an earlier cell asks for a new REPL")
    finally r.close()
  }

  // An explicit empty capture set on a new Array gives the text of the symptom in each REPL, so it is a real error. A
  // new REPL has no state of an earlier cell, so the same error in its first cell does not set needsRestart. The failed
  // cell also breaks the later Array chains, and the next chain then sets needsRestart, as after each earlier cell.
  test("Restart: the Array symptom in the first cell of a new REPL does not set needsRestart") {
    val r = repl()
    try
      val run = r.run("locally { val pure: Array[Int]^{} = Array(1, 2); println(pure.sum) }")
      assert(compileError(run) && showsArrayDefect(run.output), run.toString)
      assert(!r.needsRestart, "the first cell has no earlier cell, so the error is a real error")
    finally r.close()
  }

  // A preamble of each kind of type must leave a new REPL clean: a recursive type, and a record with a field of another
  // type of the preamble. A top-level `def` that names a type of the same chunk breaks later Array chains, so `submit`
  // is a member of an object.
  test("Arrays: a chain compiles after a preamble with a recursive type and a nested record") {
    Vector(summon[Data[ReplTree]].shape, summon[Data[ReplOuter]].shape).foreach { shape =>
      val r = repl(preamble = preamble(shape).fold(e => fail(e), identity))
      try
        val chain = r.run("println(Array(1, 2, 3).map(_ + 1).sum)")
        assertEquals((chain.outcome, chain.output.trim), (CellOutcome.Ok, "9"), s"$shape: $chain")
      finally r.close()
    }
  }

  // A top-level def or val whose type has a collection, such as `Vector[String]`, also breaks later Array chains. An
  // input of a task is often a collection.
  test("Arrays: a chain compiles after a preamble with an input val of a collection type") {
    val r = repl(
      preamble = pointPreamble(Vector("docs" -> summon[Data[Vector[String]]].shape)),
      inputs = Map("docs" -> Json.Array(Json.String("a"), Json.String("b")))
    )
    try
      val chain = r.run("println(Array(1, 2, 3).map(_ + 1).sum)")
      assertEquals((chain.outcome, chain.output.trim), (CellOutcome.Ok, "9"), chain.toString)
      val docs = r.run("println(docs.size)")
      assertEquals((docs.outcome, docs.output.trim), (CellOutcome.Ok, "2"), docs.toString)
    finally r.close()
  }

  test("Preamble: an enum with a case named Data compiles in a REPL") {
    val r = repl(preamble = preamble(summon[Data[ReplMessage]].shape).fold(e => fail(e), identity))
    try
      val run = r.run("println(ReplMessage.Ack)")
      assertEquals((run.outcome, run.output.trim), (CellOutcome.Ok, "Ack"), run.toString)
    finally r.close()
  }

  // Each harness REPL has a preamble from a shape. A top-level given that `Data.derived` builds gave each Array result
  // of a later cell a capture set, so the REPL of each harness call was broken before its first cell.
  test("Arrays: a chain compiles in a REPL with a preamble from a shape and an input field") {
    val r = repl(
      preamble = pointPreamble(Vector("label" -> summon[Data[String]].shape)),
      inputs = Map("label" -> Json.String("fake"))
    )
    try
      val chain = r.run("println(Array(1, 2, 3).map(_ + 1).sum)")
      assertEquals((chain.outcome, chain.output.trim), (CellOutcome.Ok, "9"), chain.toString)
      val typed = r.run("println(ReplPoint(1, None).x + label.length)")
      assertEquals((typed.outcome, typed.output.trim), (CellOutcome.Ok, "5"), typed.toString)
    finally r.close()
  }

  test("Arrays: a top-level val of a new Array with no type gets the hint of an explicit type") {
    val r = repl()
    try
      val run = r.run("val xs = Array(1, 2, 3)")
      run.outcome match
        case CellOutcome.CompileError(lines) =>
          val hints = lines.filter(_.startsWith("Hint:"))
          assert(hints.exists(_.contains("explicit type")), lines.mkString("\n"))
          assert(!hints.exists(_.contains("case Array(x, y)")), lines.mkString("\n"))
        case other => fail(s"the cell must not compile in safe mode: $other")
    finally r.close()
  }

  // In the live runs of 2026-11-10 to 2026-11-19, the echo of a val showed the marks of the capture checker and of
  // explicit nulls: `SessionRef^{}`, `((Array[(String)?]^{}))?^{}` and
  // `Vector[String]{val prefix1: Array[Object^{}]^}`. The model reads each echo, and it cannot write these marks in a
  // cell.
  test("Echo: the type of a val shows no capture set, no refinement of the capture checker and no flexible type") {
    val r = repl()
    try
      def echo(code: String): String =
        val run = r.run(code)
        assertEquals(run.outcome, CellOutcome.Ok, run.toString)
        run.output.trim
      assertEquals(echo("val n = 3"), "val n: Int = 3")
      assertEquals(echo("val lines = \"a,b\".split(\",\")"), "val lines: Array[String] = Array(\"a\", \"b\")")
      assertEquals(echo("val v = Vector(\"a\")"), "val v: Vector[String] = Vector(\"a\")")
      assertEquals(echo("val o = Option(Map(\"k\" -> 1))"), "val o: Option[Map[String, Int]] = Some(Map(\"k\" -> 1))")
      // A type that the cell writes stays, also with Null.
      assertEquals(echo("val m: String | Null = null"), "val m: String | Null = null")
    finally r.close()
    val c = controllerRepl()
    try
      val run = c.run("val s = SessionRef(\"s-1\")")
      assertEquals(run.output.trim, "val s: SessionRef = SessionRef(\"s-1\")", run.toString)
    finally c.close()
  }

  // The plain type keeps the types that a cell can write. A function that captures a capability shows `=>`, and a pure
  // function shows `->`. A refinement of a tracked field comes from the typer and not from the capture checker.
  test("Echo: the plain type keeps the arrow of a function, a tracked refinement and the form of a lazy val") {
    val r = repl()
    try
      def declaration(code: String): String =
        val run = r.run(code)
        assertEquals(run.outcome, CellOutcome.Ok, run.toString)
        val text = run.output.trim
        if text.contains(" = ") then text.substring(0, text.lastIndexOf(" = ")) else text
      assertEquals(declaration("val g: Int => Int = x => x"), "val g: Int => Int")
      assertEquals(declaration("val h = (x: Int) => x + 1"), "val h: (x: Int) -> Int")
      assertEquals(declaration("val k: () ->{files} Unit = () => ()"), "val k: () => Unit")
      assertEquals(declaration("class T(tracked val n: Int)"), "// defined class T")
      assertEquals(declaration("val t = T(1)"), "val t: T{val n: 1}")
      assertEquals(declaration("lazy val z = 4"), "lazy val z: Int")
    finally r.close()
  }

  // The REPL shows the value of each val that a cell defines. A long value then fills the observation a second time.
  test("Echo: a long val gets a short echo, and println shows its whole text") {
    val r = repl()
    try
      val kept = r.run("val big = \"x\" * 5000")
      assertEquals(kept.outcome, CellOutcome.Ok, kept.toString)
      assert(kept.output.length < 1_000, s"${kept.output.length} characters of echo")
      val printed = r.run("println(\"y\" * 5000)")
      assertEquals(printed.output.count(_ == 'y'), 5_000)
    finally r.close()
  }

  test("Cell clock: the timeout stops a loop in guest code, and a later cell runs") {
    val r = repl(cellTimeout = 1.second)
    try
      // Capture checking refuses a top-level `var`, so the loop is in a block.
      val loop = r.run("locally { var n = 0L; while true do n += 1 }")
      assertEquals(loop.outcome, CellOutcome.TimedOut(1000L))
      assert(!r.unclean, "the thread of the cell did not stop")
      assertEquals(r.run("println(1 + 1)").output, "2")
    finally r.close()
  }

  // In a live run of 2026-11-16, the output of a cell that timed out began with the line "java.lang.ThreadDeath".
  test("Cell clock: a cell that times out shows no trace of the stop") {
    val r = repl(cellTimeout = 1.second)
    try
      val loop = r.run("locally { var n = 0L; while true do n += 1 }")
      assertEquals(loop.outcome, CellOutcome.TimedOut(1000L))
      assert(!loop.output.contains("ThreadDeath"), loop.output)
      assert(!loop.text.contains("ThreadDeath"), loop.text)
    finally r.close()
  }

  // In a live run of 2026-11-16, a cell called now() in a loop for 40 s: 251,090 guest API calls and 502,180 journal
  // entries in 158 MB. The clock of a cell stops during each guest call, so the timeout did not end the loop.
  test("Cell clock: a cell that makes too many guest API calls fails, and its code after the limit does not run") {
    val r = repl()
    try
      val run =
        r.run("""locally { var i = 0; while i < 50000 do { val t = now(); i += 1 }; println("ALL-CALLS-RAN") }""")
      run.outcome match
        case CellOutcome.Failed(error) => assert(error.contains("guest API calls"), error)
        case other                     => fail(s"the cell did not fail: $other, ${run.output.take(300)}")
      assert(!run.output.contains("ALL-CALLS-RAN"), run.output.take(300))
      assertEquals(r.run("println(1 + 1)").output, "2")
    finally r.close()
  }

  test("Cell clock: the clock stops during a guest API call") {
    val r = repl(files = FakeFiles(delayMillis = 2500L), cellTimeout = 2.seconds)
    try
      val slow = r.run("""println(read("a.txt").length)""")
      assertEquals((slow.outcome, slow.output), (CellOutcome.Ok, "17"), slow.toString)
    finally r.close()
  }

  test("Cell clock: the wall limit counts the guest API calls too, so a loop of slow calls stops (D1)") {
    // The clock of the guest code stops during each call, so a loop of slow calls had no end (D1, 2026-11-16).
    val files = FakeFiles(delayMillis = 300L)
    val r     = ScalaRepl(
      readFiles,
      Bindings(FakeTurn(), files = Some(files)),
      cellTimeout = 30.seconds,
      cellWallTimeout = Some(1.second)
    )
    try
      val started = System.nanoTime()
      val loop    = r.run("""(1 to 40).foreach(i => read(s"$i.txt")); println("FAKE-END")""")
      val seconds = (System.nanoTime() - started) / 1e9
      assertEquals(loop.outcome, CellOutcome.TimedOut(1000L), loop.toString)
      assert(!loop.output.contains("FAKE-END"), loop.output)
      // The model gets the cause and the way to do long work.
      Vector("wall time", "spawn", "waitJob").foreach(word => assert(loop.output.contains(word), loop.output))
      assert(seconds < 8, s"the cell took $seconds s")
      assert(files.reads.size < 40, files.reads.size.toString)
      assertEquals(r.run("println(1 + 1)").output, "2")
    finally r.close()
  }

  test("Cell clock: with no wall limit, a loop of slow calls runs to its end, as before") {
    val r = ScalaRepl(
      readFiles,
      Bindings(FakeTurn(), files = Some(FakeFiles(delayMillis = 100L))),
      cellTimeout = 2.seconds,
      cellWallTimeout = None
    )
    try
      val loop = r.run("""(1 to 30).foreach(i => read(s"$i.txt")); println("FAKE-END")""")
      assertEquals((loop.outcome, loop.output), (CellOutcome.Ok, "FAKE-END"), loop.toString)
    finally r.close()
  }

  // The parallel executor interrupts the thread of a program call, and that thread waits in `run` (9).
  test(
    "Cell clock: an interrupt of the thread that runs a cell stops the cell, so the cell does not outlive the caller"
  ) {
    val files = BlockingFiles()
    val r     = ScalaRepl(readFiles, Bindings(FakeTurn(), files = Some(files)), cellTimeout = 30.seconds)
    try
      val thrown = AtomicBoolean(false)
      val caller = Thread(() =>
        try r.run("""println(read("a.txt"))"""): Unit
        catch case _: InterruptedException => thrown.set(true)
      )
      caller.start()
      assert(files.reached.await(30, TimeUnit.SECONDS), "the cell did not reach the read")
      caller.interrupt()
      caller.join(30_000)
      assert(thrown.get, "the interrupt did not go on to the caller of run")
      assert(files.reader.exists(!_.isAlive), "the thread of the cell still runs after the interrupt")
      assert(files.interrupted, "the read did not get the interrupt")
    finally
      files.released.countDown()
      r.close()
  }

  test("Second try: a cell that the capture checker rejects for the enclosing object compiles in two parts") {
    val cell = """case class P(n: Int) derives Data
        |def size(path: String): Int = read(path).length""".stripMargin
    val once = repl(secondTry = false)
    try
      val whole = once.run(cell)
      assert(
        whole.outcome match
          case CellOutcome.CompileError(lines) => lines.exists(_.contains("of the enclosing object"))
          case _                               => false
        ,
        s"the cell must fail in one part: $whole"
      )
    finally once.close()
    val r = repl()
    try
      assertEquals(r.run(cell).outcome, CellOutcome.Ok)
      assertEquals(r.run("""println(size("a.txt") + P(1).n)""").output, "18")
    finally r.close()
  }

  test("Heap guard: under heap pressure, the guard stops the running cell, and its REPL closes") {
    val r      = repl(cellTimeout = 60.seconds)
    val before = HeapGuard.pressure
    try
      HeapGuard.pressure = () => true
      val stopped = r.run("locally { var n = 0L; while true do n += 1 }")
      HeapGuard.pressure = before
      assert(stopped.outcome.isInstanceOf[CellOutcome.Failed], stopped.toString)
      assert(r.outOfMemory, "the REPL must close after the heap guard stops its cell")
    finally
      HeapGuard.pressure = before
      r.close()
  }

  test("A recursive type and two types that hold each other need no extra given in a cell") {
    val r = repl()
    try
      val recursive = r.run(
        """case class Dir(name: String, kids: Vector[Dir])
          |val d = Dir("a", Vector(Dir("b", Vector.empty)))
          |println(summon[Data[Dir]].decode(summon[Data[Dir]].encode(d), "d") == Right(d))""".stripMargin
      )
      assertEquals(
        (recursive.outcome, recursive.output.linesIterator.next()),
        (CellOutcome.Ok, "true"),
        recursive.output
      )
      val mutual = r.run(
        """case class A(b: Option[B])
          |case class B(a: Option[A])
          |val a = A(Some(B(Some(A(None)))))
          |println(summon[Data[A]].decode(summon[Data[A]].encode(a), "a") == Right(a))""".stripMargin
      )
      assertEquals((mutual.outcome, mutual.output.linesIterator.next()), (CellOutcome.Ok, "true"), mutual.output)
    finally r.close()
  }

  test("Hints: sys.error does not compile in a safe cell, and its hint names a throw that fails the cell") {
    // In a live session of 2026-11-10, the model used sys.error to fail with a message, and the error had no hint.
    val r = repl()
    try
      r.run("""sys.error("FAKE-FAIL")""").outcome match
        case CellOutcome.CompileError(lines) =>
          val hints = lines.filter(_.startsWith("Hint:"))
          assert(hints.exists(_.contains("throw IllegalStateException(")), lines.mkString("\n"))
        case other => fail(s"sys.error compiled: $other")
      r.run("""throw IllegalStateException("FAKE-FAIL")""").outcome match
        case CellOutcome.Failed(error) => assert(error.contains("FAKE-FAIL"), error)
        case other                     => fail(s"the throw of the hint did not fail the cell: $other")
    finally r.close()
  }

/** A record for the preamble tests. It is top-level, so the host and the REPL have the same shape. */
final case class ReplPoint(x: Int, note: Option[String])

/** A recursive type for the preamble tests. */
final case class ReplTree(name: String, kids: Vector[ReplTree])

object ReplTree:
  given Data[ReplTree] = Data.derived

/** A record with a field of another type of the preamble. */
final case class ReplOuter(point: ReplPoint, label: String)

/** An enum with a case that has the name of the type class `Data`. */
enum ReplMessage:
  case Data(n: Int)
  case Ack
