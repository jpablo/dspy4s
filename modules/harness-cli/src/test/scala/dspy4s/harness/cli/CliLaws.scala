package dspy4s.harness.cli

import dspy4s.harness.{Draft, HarnessLimits, Support}
import dspy4s.harness.guest.{Access, JobStatus, Mode, StrategyName}
import dspy4s.harness.host.{
  Behind, Catalog, Feed, HostError, ListedModel, ListedModels, ModelCatalog, ModelEntry, ModelPair, ModelSettings,
  ProviderFile, ProviderStore, RuntimeLimit, SessionDefaults, SessionFile, SessionHandle, WorkMode
}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import java.io.{BufferedReader, ByteArrayOutputStream, PrintStream, StringReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/** The laws of the terminal client (CODE_HARNESS_DESIGN.md, 10.3, 5.5 and 15, phase 7). */
class CliLaws extends munit.FunSuite:

  private val home    = Path.of("/fake/home")
  private val cwd     = Path.of("/fake/work")
  private val request = RequestId("fake-request")

  private val pushRule = GuardRule("exec", ArgMatch.Exact(Json.Object(Chunk(("command", Json.String("git push"))))))
  private val pending  = SessionState.initial.edit(closed = false, pending = Set(pushRule))

  test("CLI: parse gives the folder, the root and the session, with the defaults") {
    assertEquals(CliArgs.parse(Vector.empty, home, cwd), Right(CliArgs(cwd, home.resolve(".dspy4s/harness"), None)))
    assertEquals(
      CliArgs.parse(Vector("--root", "/fake/root", "--session", "fake-id", "/fake/other"), home, cwd),
      Right(CliArgs(Path.of("/fake/other"), Path.of("/fake/root"), Some("fake-id")))
    )
  }

  test("CLI: --inspect gives the inspector of the root on the port 7411, or on the port of --port") {
    val root = home.resolve(".dspy4s/harness")
    assertEquals(
      CliArgs.parse(Vector("--inspect"), home, cwd).map(a => (a.inspect, a.port, a.root)),
      Right((true, 7411, root))
    )
    assertEquals(CliArgs.parse(Vector("--inspect", "--port", "0"), home, cwd).map(_.port), Right(0))
    assertEquals(
      CliArgs.parse(Vector("--root", "/fake/root", "--inspect"), home, cwd).map(_.root),
      Right(Path.of("/fake/root"))
    )
  }

  test("CLI: --host-exec applies to one work session and is not passed to another client") {
    for extra <- Vector(Vector.empty, Vector("--session", "fake-id"), Vector("--resume")) do
      val args = CliArgs.parse(Vector("--host-exec") ++ extra, home, cwd).fold(fail(_), identity)
      assert(args.hostExec)
      assert(!args.again(home).contains("--host-exec"))
    for flag <- Vector("--controller", "--list", "--inspect") do
      assert(CliArgs.parse(Vector("--host-exec", flag), home, cwd).isLeft)
  }

  test("CLI: /allow approves a sole pending host command once and requires a choice when other calls wait") {
    val host = GuardRule(
      GuardRule.HostExecOp,
      ArgMatch.Exact(Json.Object(Chunk(
        "command"   -> Json.String("ps -ax"),
        "directory" -> Json.String("/fake/work")
      )))
    )
    val live  = LiveParts.empty.copy(pending = Map(host -> 7L))
    val state = At(pending.common.copy(lastTurn = 5L, nextSeq = 9L), Life.Idle(live))
    val asked = (number: Long) => Option.when(number == 6 || number == 7)(host)
    for line <- Vector("/allow", "/allow once", "/allow 7") do
      assertEquals(commandsFor(parseLine(line), state, request, asked), Right(Vector(Command.GrantHost(request, 7L))))
    for line <- Vector("/allow session", "/allow turn", "/allow 7 session", "/allow 7 turn") do
      assert(commandsFor(parseLine(line), state, request, asked).isLeft, line)
    assert(commandsFor(parseLine("/allow 6"), state, request, asked).isLeft)
    assert(commandsFor(parseLine("/allow 7"), state.edit(pending = Set(pushRule)), request, asked).isLeft)
    val mixed = At(state.common, Life.Idle(live.copy(pending = live.pending.updated(pushRule, 8L))))
    assert(commandsFor(parseLine("/allow"), mixed, request, asked).left.exists(_.contains("/status")))
    assertEquals(callText(host), "Run \"ps -ax\" in \"/fake/work\" outside the sandbox")
  }

  test("CLI: --port gives the port of /inspect in a session too, and --port with --list is an error") {
    assertEquals(CliArgs.parse(Vector("--port", "7412"), home, cwd).map(_.port), Right(7412))
    assertEquals(CliArgs.parse(Vector("--controller", "--port", "0"), home, cwd).map(_.port), Right(0))
    assertEquals(CliArgs.parse(Vector.empty, home, cwd).map(_.port), Right(7411))
    assert(CliArgs.parse(Vector("--list", "--port", "7412"), home, cwd).isLeft)
    assert(CliArgs.usage.contains("/inspect"), CliArgs.usage)
  }

  test("CLI: --no-inspect applies to session launches and is not repeated in a resume command") {
    for extra <- Vector(
                   Vector.empty,
                   Vector("--session", "fake-id"),
                   Vector("--controller"),
                   Vector("--resume"),
                   Vector("--script")
                 )
    do
      val args = CliArgs.parse(Vector("--no-inspect") ++ extra, home, cwd).fold(fail(_), identity)
      assert(args.noInspect)
      assert(!args.again(home).contains("--no-inspect"))
    assert(CliArgs.parse(Vector("--no-inspect", "--inspect"), home, cwd).isLeft)
    assert(CliArgs.parse(Vector("--list", "--no-inspect"), home, cwd).isLeft)
  }

  test("CLI: --port takes a port from 0 to 65535, and --inspect takes no session, list or folder") {
    Vector(
      Vector("--inspect", "--port", "65536"),
      Vector("--inspect", "--port", "fake"),
      Vector("--inspect", "--port"),
      Vector("--inspect", "--session", "fake-id"),
      Vector("--inspect", "--list"),
      Vector("--inspect", "--controller"),
      Vector("--inspect", "--script"),
      Vector("--inspect", "--no-memory-calls"),
      Vector("--inspect", "/fake/folder")
    ).foreach(args => assert(CliArgs.parse(args, home, cwd).isLeft, args.toString))
  }

  test("CLI: parse gives an error with the usage for an unknown flag or a flag with no value") {
    Vector(Vector("--fake"), Vector("--full"), Vector("--root"), Vector("--session")).foreach { args =>
      assert(CliArgs.parse(args, home, cwd).left.exists(_.contains("--root")), args.toString)
    }
  }

  test("CLI: parse gives a normal path for the folder and the root, with no . or .. part") {
    // A live scenario of 2026-11-10 gave the folder ".", and the scope of the session was ".../ws/.".
    assertEquals(CliArgs.parse(Vector("."), home, cwd).map(_.scope), Right(cwd))
    assertEquals(CliArgs.parse(Vector("a/../b"), home, cwd).map(_.scope), Right(cwd.resolve("b")))
    assertEquals(CliArgs.parse(Vector("--root", "./r/."), home, cwd).map(_.root), Right(cwd.resolve("r")))
  }

  test("CLI: parse reads --script, which is off by default, and the usage names it") {
    assertEquals(CliArgs.parse(Vector("--script", "/fake/other"), home, cwd).map(_.script), Right(true))
    assertEquals(CliArgs.parse(Vector.empty, home, cwd).map(_.script), Right(false))
    assert(CliArgs.usage.contains("--script"), CliArgs.usage)
  }

  test("CLI: parse reads --cell-wall-minutes, 15 by default, and 0 gives no wall limit of a cell (D1)") {
    def wall(args: String*) = CliArgs.parse(args.toVector, home, cwd).map(_.limits.cellWallTime)
    assertEquals(wall(), Right(Some(15.minutes)))
    assertEquals(wall("--cell-wall-minutes", "120"), Right(Some(120.minutes)))
    assertEquals(wall("--cell-wall-minutes", "0"), Right(None))
    assertEquals(
      CliArgs.parse(Vector("--no-memory-calls", "--cell-wall-minutes", "30"), home, cwd).map(_.limits),
      Right(HarnessLimits(summaryCalls = 0, cellWallTime = Some(30.minutes)))
    )
    Vector(
      Vector("--cell-wall-minutes"),
      Vector("--cell-wall-minutes", "-1"),
      Vector("--cell-wall-minutes", "fake"),
      Vector("--inspect", "--cell-wall-minutes", "5")
    ).foreach(args => assert(CliArgs.parse(args, home, cwd).isLeft, args.toString))
    assert(CliArgs.usage.contains("--cell-wall-minutes"), CliArgs.usage)
  }

  test("CLI: parse reads --unattended-turns, 8 by default, and 0 gives no limit of the turns with no person (8.7)") {
    def limit(args: String*) = CliArgs.parse(args.toVector, home, cwd).map(_.limits.unattendedTurns)
    assertEquals(limit(), Right(TurnLimit.AtMost(8)))
    assertEquals(limit("--unattended-turns", "50"), Right(TurnLimit.AtMost(50)))
    assertEquals(limit("--unattended-turns", "0"), Right(TurnLimit.NoLimit))
    assertEquals(
      CliArgs.parse(Vector("--cell-wall-minutes", "30", "--unattended-turns", "3"), home, cwd).map(_.limits),
      Right(HarnessLimits(cellWallTime = Some(30.minutes), unattendedTurns = TurnLimit.AtMost(3)))
    )
    Vector(
      Vector("--unattended-turns"),
      Vector("--unattended-turns", "-1"),
      Vector("--unattended-turns", "fake"),
      Vector("--inspect", "--unattended-turns", "5")
    ).foreach(args => assert(CliArgs.parse(args, home, cwd).isLeft, args.toString))
    assert(CliArgs.usage.contains("--unattended-turns"), CliArgs.usage)
  }

  test("CLI: parse reads --context-tokens, which wins over the settings, and 0 gives no tail (CONTEXT.md, 8.1)") {
    def tokens(args: String*) = CliArgs.parse(args.toVector, home, cwd).map(_.limits.contextTokens)
    assertEquals(tokens(), Right(100_000))
    assertEquals(tokens("--context-tokens", "40000"), Right(40_000))
    assertEquals(tokens("--context-tokens", "0"), Right(0))
    assertEquals(tokens("--context-tokens", "0").map(t => HarnessLimits(contextTokens = t).tail(None).chars), Right(0))
    val saved = SessionDefaults(limitOverrides = Map(RuntimeLimit.ContextTokens.key -> 50_000, "steps" -> 7))
    val plain = CliArgs.parse(Vector.empty, home, cwd).map(_.limitsUsing(saved))
    assertEquals(plain.map(l => (l.contextTokens, l.steps)), Right((50_000, 7)))
    val flag = CliArgs.parse(Vector("--context-tokens", "20000"), home, cwd).map(_.limitsUsing(saved))
    assertEquals(flag.map(l => (l.contextTokens, l.steps)), Right((20_000, 7)))
    Vector(
      Vector("--context-tokens"),
      Vector("--context-tokens", "-1"),
      Vector("--context-tokens", "fake"),
      Vector("--context-tokens", (RuntimeLimit.MaxContextTokens + 1).toString),
      Vector("--inspect", "--context-tokens", "5")
    ).foreach(args => assert(CliArgs.parse(args, home, cwd).isLeft, args.toString))
    assert(CliArgs.usage.contains("--context-tokens"), CliArgs.usage)
  }

  test("CLI: parse reads --no-memory-calls, which is off by default, and its limits give no summary call") {
    val off = CliArgs.parse(Vector("--no-memory-calls", "/fake/other"), home, cwd)
    assertEquals(off.map(_.memoryCalls), Right(false))
    assertEquals(off.map(_.limits), Right(HarnessLimits(summaryCalls = 0)))
    val on = CliArgs.parse(Vector.empty, home, cwd)
    assertEquals(on.map(_.memoryCalls), Right(true))
    assertEquals(on.map(_.limits), Right(HarnessLimits()))
    assertEquals(
      CliArgs.parse(Vector("--session", "fake-id", "--no-memory-calls"), home, cwd).map(_.limits.summaryCalls),
      Right(0)
    )
    assert(CliArgs.usage.contains("--no-memory-calls"), CliArgs.usage)
  }

  // ── The script mode: an agent or a script drives a session ──

  /** True when `condition` holds within 10 seconds. */
  private def soon(condition: => Boolean): Boolean =
    val end = System.nanoTime() + 10_000_000_000L
    while !condition && System.nanoTime() < end do Thread.sleep(20)
    condition

  test("CLI: parseLine reads /wait with a number of seconds, and /wait with no number is not a command") {
    assertEquals(parseLine("/wait 5"), Line.Wait(5))
    assertEquals(parseLine("/wait 0"), Line.Wait(0))
    assertEquals(parseLine("/wait"), Line.Unknown("/wait"))
    assertEquals(parseLine("/wait -1"), Line.Unknown("/wait -1"))
    assertEquals(parseLine("/wait soon"), Line.Unknown("/wait soon"))
    assertEquals(commandsFor(Line.Wait(5), SessionState.initial, request), Right(Vector.empty))
  }

  test("CLI script: /wait holds the next line for its seconds, so a job can end before the script goes on") {
    val handle = TurnHandle()
    val start  = System.nanoTime()
    val loop   = Thread.ofPlatform().start { () =>
      Cli.loop(
        handle,
        BufferedReader(StringReader("/wait 1\nm1\n")),
        PrintStream(ByteArrayOutputStream(), true, UTF_8),
        script = true
      ): Unit
    }
    assert(soon(handle.messages == Vector("m1")), handle.messages.toString)
    assert((System.nanoTime() - start) / 1_000_000 >= 900, "the message did not wait for /wait 1")
    handle.endTurn()
    loop.join(10_000)
    assert(!loop.isAlive, "the loop did not end after the last turn")
  }

  test("CLI script: a line waits for the end of the turn before it, and the end of the input waits for the open turn") {
    val handle = TurnHandle()
    val loop   = Thread.ofPlatform().start { () =>
      Cli.loop(
        handle,
        BufferedReader(StringReader("m1\nm2\n")),
        PrintStream(ByteArrayOutputStream(), true, UTF_8),
        script = true
      ): Unit
    }
    assert(soon(handle.messages == Vector("m1")), handle.messages.toString)
    Thread.sleep(300)
    assertEquals(handle.messages, Vector("m1"), "the second line did not wait for the end of the first turn")
    handle.endTurn()
    assert(soon(handle.messages == Vector("m1", "m2")), handle.messages.toString)
    Thread.sleep(300)
    assert(loop.isAlive, "the loop ended before the end of the turn of the last line")
    handle.endTurn()
    loop.join(10_000)
    assert(!loop.isAlive, "the loop did not end after the last turn")
  }

  test("CLI script: a line waits for a turn that is open before the first line, as after a reopen") {
    val handle = TurnHandle(open = true)
    val loop   = Thread.ofPlatform().start { () =>
      Cli.loop(
        handle,
        BufferedReader(StringReader("m1\n")),
        PrintStream(ByteArrayOutputStream(), true, UTF_8),
        script = true
      ): Unit
    }
    Thread.sleep(300)
    assertEquals(handle.messages, Vector.empty, "the first line did not wait for the open turn")
    handle.endTurn()
    assert(soon(handle.messages == Vector("m1")), handle.messages.toString)
    handle.endTurn()
    loop.join(10_000)
    assert(!loop.isAlive, "the loop did not end after the last turn")
  }

  test("CLI script: a refused command prints the refusal, and the next line runs") {
    val handle = TurnHandle(refuse = true)
    val out    = ByteArrayOutputStream()
    val loop   = Thread.ofPlatform().start { () =>
      Cli.loop(handle, BufferedReader(StringReader("/close\nm1\n")), PrintStream(out, true, UTF_8), script = true): Unit
    }
    assert(soon(handle.messages == Vector("m1")), handle.messages.toString)
    handle.endTurn()
    loop.join(10_000)
    assert(!loop.isAlive, "the loop did not end after the last turn")
    assert(out.toString(UTF_8).contains("The session refused the command: a turn is open"), out.toString(UTF_8))
    assert(!out.toString(UTF_8).contains("Rejected("), out.toString(UTF_8))
  }

  test("CLI: parseLine reads the commands, and a text that does not start with / is a message") {
    assertEquals(parseLine("/stop"), Line.Stop)
    assertEquals(parseLine("/stopall"), Line.StopAll)
    assertEquals(parseLine("/allow once"), Line.Allow(GrantLifetime.Once, None))
    assertEquals(parseLine("/allow turn"), Line.Allow(GrantLifetime.Turn, None))
    assertEquals(parseLine("/allow session"), Line.Allow(GrantLifetime.Session, None))
    assertEquals(parseLine("/close"), Line.Close(SessionOutcome.Parked, "the person closed the session"))
    assertEquals(parseLine("/quit"), Line.Quit)
    assertEquals(parseLine("/fake"), Line.Unknown("/fake"))
    assertEquals(parseLine("fix the build"), Line.Message("fix the build"))
  }

  test("CLI: Stop gives Abort, and Stop all gives Abort and then StopJobs(OfLastTurn)") {
    commandsFor(Line.Stop, SessionState.initial, request) match
      case Right(Vector(Command.Abort(_))) => ()
      case other                           => fail(other.toString)
    commandsFor(Line.StopAll, SessionState.initial, request) match
      case Right(Vector(Command.Abort(_), Command.StopJobs(JobSelector.OfLastTurn, _))) => ()
      case other                                                                        => fail(other.toString)
  }

  test(
    "CLI: Allow gives one Grant for each pending call with the lifetime of the line, and with no pending call an error"
  ) {
    commandsFor(Line.Allow(GrantLifetime.Turn, None), pending, request) match
      case Right(Vector(Command.Grant(_, rule, GrantLifetime.Turn))) => assertEquals(rule, pushRule)
      case other                                                     => fail(other.toString)
    assert(commandsFor(Line.Allow(GrantLifetime.Once, None), SessionState.initial, request).isLeft)
  }

  test("CLI: a message gives one Send with the request id, Close gives Close, and Quit gives no command") {
    assertEquals(
      commandsFor(Line.Message("hello"), SessionState.initial, request),
      Right(Vector(Command.Send(request, "hello", Map.empty)))
    )
    commandsFor(Line.Close(SessionOutcome.Parked, "done"), SessionState.initial, request) match
      case Right(Vector(Command.Close(SessionOutcome.Parked, "done"))) => ()
      case other                                                       => fail(other.toString)
    assertEquals(commandsFor(Line.Quit, SessionState.initial, request), Right(Vector.empty))
    assert(commandsFor(Line.Unknown("/fake"), SessionState.initial, request).left.exists(_.contains("/help")))
  }

  test(
    "CLI: entryText shows the text and the code of a step, the output of a cell and a pending call, and hides a git head"
  ) {
    val log = Support.logOf(
      1000L,
      Entry.ScopeRecorded("FAKE-HEAD", true),
      Entry.Acted("", "FAKE-TEXT", Some("FAKE-CODE")),
      Entry.Observed("FAKE-OUTPUT", CellOutcome.Ok, Map.empty),
      Entry.EffectDone(EffectId(1L, 0), EffectResult.NeedsApproval(pushRule))
    )
    assertEquals(entryText(log(0)), None)
    assert(entryText(log(1)).exists(t => t.contains("FAKE-TEXT") && t.contains("FAKE-CODE")))
    assert(entryText(log(2)).exists(_.contains("FAKE-OUTPUT")))
    assert(entryText(log(3)).exists(t => t.contains("git push") && t.contains("/allow")))
  }

  test("CLI: entryText shows the start of an exec with its command, so a long command does not look stuck") {
    // A live session of 2026-11-11 waited 34 s in its first exec, and the screen showed nothing in that time.
    val log = Support.logOf(
      1000L,
      Entry.EffectStarted(EffectId(1L, 0), "exec", Json.Object(Chunk(("command", Json.String("ps aux | sort -k4"))))),
      Entry.EffectStarted(EffectId(1L, 1), "read", Json.Object(Chunk(("path", Json.String("notes.txt")))))
    )
    assert(entryText(log(0)).exists(_.contains("ps aux | sort -k4")), entryText(log(0)).toString)
    assertEquals(entryText(log(1)), None, "a quick call shows nothing")
  }

  test("CLI: loop sends a message, runs /close and shows its refusal, and ends when the feed ends") {
    val handle = FakeHandle()
    val out    = ByteArrayOutputStream()
    val lines  = "hello\n/close\n"
    val loop   = Thread.ofPlatform().start { () =>
      Cli.loop(handle, BufferedReader(StringReader(lines)), PrintStream(out, true, UTF_8)): Unit
    }
    loop.join(10_000)
    assert(!loop.isAlive, "the loop did not end at the end of its input")
    handle.sent.asScala.toVector match
      case Vector(Command.Send(_, "hello", _)) => ()
      case other                               => fail(s"sent: $other")
    handle.ran.asScala.toVector match
      case Vector(Command.Close(SessionOutcome.Parked, _)) => ()
      case other                                           => fail(s"ran: $other")
    assert(out.toString(UTF_8).contains("The session refused the command: a turn is open"), out.toString(UTF_8))
    assert(out.toString(UTF_8).contains("FAKE-REPLY"), out.toString(UTF_8))
  }

  test("CLI: loop ends with no error when the feed ends, also with no end of its input") {
    val handle = FakeHandle(endAfterFirst = true)
    val ended  = java.util.concurrent.atomic.AtomicReference[scala.util.Try[Boolean]]()
    // An input that never ends: only the end of the feed can end the loop.
    val input = java.io.PipedReader(java.io.PipedWriter())
    val loop  = Thread.ofPlatform().start { () =>
      ended.set(scala.util.Try(Cli.loop(
        handle,
        BufferedReader(input),
        PrintStream(ByteArrayOutputStream(), true, UTF_8)
      )))
    }
    loop.join(10_000)
    assert(!loop.isAlive, "the loop did not end at the end of the feed")
    assertEquals(Option(ended.get).flatMap(_.toOption), Some(true), String.valueOf(ended.get))
  }

  test("CLI: loop gives false when the feed ends and the session did not close, as after a failed write") {
    val handle = FakeHandle(endAfterFirst = true, closed = false)
    val input  = java.io.PipedReader(java.io.PipedWriter())
    val result = Cli.loop(handle, BufferedReader(input), PrintStream(ByteArrayOutputStream(), true, UTF_8))
    assertEquals(result, false)
  }

  test("CLI: an empty line gives no command") {
    Vector("", "   ", "\t").foreach { text =>
      assertEquals(commandsFor(parseLine(text), SessionState.initial, request), Right(Vector.empty), text)
    }
  }

  test("CLI: entryText removes the control characters of a cell output and of a text, apart from new lines") {
    val log = Support.logOf(
      1000L,
      Entry.Observed("FAKE\u001b[31mRED\u0007\nNEXT", CellOutcome.Ok, Map.empty),
      Entry.Acted("", "FAKE\u001b]0;TITLE\u0007TEXT", None)
    )
    log.foreach { logged =>
      val text = entryText(logged).getOrElse(fail("no text"))
      assert(!text.exists(c => c.isControl && c != '\n'), text.map(c => f"${c.toInt}%04x").mkString(" "))
    }
    assert(entryText(log(0)).exists(_.contains("NEXT")))
  }

  test("CLI: the mask of the CLI skips a short key, and covers each secret-like variable of the environment") {
    val secrets = Cli.secretsOf(Map("OPENAI_API_KEY" -> "unused", "FAKE_API_TOKEN" -> "fake-token-value-0123456789"))
    assertEquals(secrets.maskText("val unused = 1"), "val unused = 1")
    assert(!secrets.maskText("the token fake-token-value-0123456789").contains("fake-token-value"))
  }

  // ── The .env files of the import (docs/code-harness/PROVIDERS.md, 9) ──

  test("CLI: the variables file gives NAME=VALUE lines, skips blank lines and comments, and reads export and quotes") {
    val text = """# a comment
        |
        |A=1
        |export B = two
        |C="x y"
        |D='{"k": 1}'
        |E=http://fake-host/v1#part
        |F=
        |A=last
        |""".stripMargin
    assertEquals(
      EnvFile.parse(text),
      Right(Map(
        "A" -> "last",
        "B" -> "two",
        "C" -> "x y",
        "D" -> """{"k": 1}""",
        "E" -> "http://fake-host/v1#part",
        "F" -> ""
      ))
    )
  }

  test("CLI: a line of the variables file that is not right gives an error with its number and not its text") {
    assert(EnvFile.parse("A=1\nFAKE-KEY-0123 with no sign\n").left.exists(_.contains("2")))
    val badName = EnvFile.parse("A=1\nB=2\nFAKE-NAME=fake-secret-0123\n")
    assert(badName.left.exists(e => e.contains("3") && !e.contains("fake-secret")), badName.toString)
    assert(EnvFile.parse("=1").isLeft)
  }

  test("CLI: read gives no variable for a missing file, the variables of a file, and an error with the path") {
    val dir = Files.createTempDirectory("dspy4s-cli-env-")
    assertEquals(EnvFile.read(dir.resolve("missing.env")), Right(Map.empty))
    val file = Files.writeString(dir.resolve(".env"), "DSPY_MODEL=fake-model\n")
    assertEquals(EnvFile.read(file), Right(Map("DSPY_MODEL" -> "fake-model")))
    Files.writeString(file, "not a variable\n")
    assert(EnvFile.read(file).left.exists(_.contains(file.toString)))
    assertEquals(EnvFile.pathOf(home), home.resolve(".dspy4s/harness/.env"))
    Support.remove(dir)
  }

  test("CLI start: the first start imports the .env files once, and a later start does not import them again") {
    val home   = Files.createTempDirectory("dspy4s-cli-home-")
    val folder = Files.createDirectories(home.resolve(".dspy4s/harness"))
    Files.writeString(folder.resolve(".env.fake"), "OPENAI_BASE_URL=http://127.0.0.1:9/v1\nDSPY_MODEL=fake-model\n")
    Files.writeString(folder.resolve(".env"), "OPENAI_BASE_URL=http://127.0.0.1:9/v1\nDSPY_MODEL=fake-model\n")
    def run(): String =
      val cli = cliProcess(home, "--root", home.resolve("host").toString, "--script", home.toString)
      cli.getOutputStream.write("/model\n/quit\n".getBytes(UTF_8))
      cli.getOutputStream.close()
      assert(cli.waitFor(120, TimeUnit.SECONDS), "the client did not end")
      val output = String(cli.getInputStream.readAllBytes(), UTF_8)
      assertEquals(cli.exitValue(), 0, output)
      output
    val first = run()
    assert(first.contains("The import made the provider fake (http://127.0.0.1:9/v1)."), first)
    assert(first.contains("The model of the session is fake/fake-model."), first)
    assert(Files.isRegularFile(folder.resolve("providers/fake.json")), first)
    val second = run()
    assert(!second.contains("The import made"), second)
    assert(second.contains("The model of the session is fake/fake-model."), second)
    Support.remove(home)
  }

  test("CLI start: --model with a name that no enabled model has stops the client with the exit code 2") {
    val home = Files.createTempDirectory("dspy4s-cli-home-")
    val cli  = cliProcess(home, "--root", home.resolve("host").toString, "--model", "fake-missing", home.toString)
    cli.getOutputStream.close()
    assert(cli.waitFor(120, TimeUnit.SECONDS), "the client did not end")
    val output = String(cli.getInputStream.readAllBytes(), UTF_8)
    assertEquals(cli.exitValue(), 2, output)
    assert(output.contains("No enabled model is named fake-missing."), output)
    Support.remove(home)
  }

  test("CLI start: a new work session uses the saved defaults and explicit flags take priority") {
    val home     = Files.createTempDirectory("dspy4s-cli-home-")
    val root     = home.resolve("host")
    val pair     = ModelPair("test", "model")
    val defaults = SessionDefaults(
      WorkMode.ReadOnly,
      false,
      Some(8),
      Some(3),
      workAccess = Mode.full.copy(files = Access.None),
      workStrategy = StrategyName.Window,
      limitOverrides = Map("steps" -> 4, "cellSeconds" -> 12, "modelCalls" -> 7)
    )
    try
      val provider = ProviderFile("http://127.0.0.1:9/v1", models = Map(pair.model -> ModelEntry(enabled = true)))
      val listed   = ListedModels(0L, Vector(ListedModel(pair.model)))
      val catalog  =
        ModelCatalog(Map(pair.provider -> provider), Map(pair.provider -> listed), ModelSettings(Some(pair), defaults))
      assertEquals(ProviderStore.of(home).save(ModelCatalog(), catalog), Right(()))
      val cli = cliProcess(home, "--root", root.toString, "--script", "--cell-wall-minutes", "6", home.toString)
      try
        cli.getOutputStream.write("/quit\n".getBytes(UTF_8))
        cli.getOutputStream.close()
        assert(cli.waitFor(120, TimeUnit.SECONDS), "the client did not end")
        assertEquals(cli.exitValue(), 0, String(cli.getInputStream.readAllBytes(), UTF_8))
      finally if cli.isAlive then cli.destroyForcibly(): Unit
      val catalogFile = Catalog.readOnly(Catalog.pathOf(root)).fold(fail(_), identity)
      val session     =
        try catalogFile.rows.head.session
        finally catalogFile.close()
      val journal = SessionFile.readOnly(SessionFile.pathOf(root, session), session).fold(fail(_), identity)
      val config  =
        try journal.readFrom(0L).fold(fail(_), identity).collectFirst {
            case Logged(_, _, Entry.Activated(_, config)) => config
          }.getOrElse(fail("A new work session has no activation."))
        finally journal.close()
      assertEquals(config.model.fullName, pair.fullName)
      assertEquals(config.mode, WorkMode.ReadOnly.capabilities.copy(files = Access.None))
      assertEquals(config.ceiling, config.mode)
      assertEquals(config.strategy, StrategyName.Window)
      assertEquals(config.steps, 4)
      assertEquals(config.host.map(_.limits.cellMillis), Some(12.seconds.toMillis))
      assertEquals(config.host.map(_.limits.modelCalls), Some(7))
      assertEquals(config.host.flatMap(_.limits.cellWallMillis), Some(6.minutes.toMillis))
      assertEquals(config.host.map(_.limits.summaryCalls), Some(0))
      assertEquals(config.unattendedLimit, TurnLimit.AtMost(3))
    finally Support.remove(home)
  }

  test("CLI start: /reasoning saves the default for new sessions with the same model") {
    val home = Files.createTempDirectory("dspy4s-cli-home-")
    try
      val root  = home.resolve("host")
      val pair  = ModelPair("test", "model")
      val entry = ModelEntry(
        enabled = true,
        nativeReasoning = Some(true),
        options = Map("temperature" -> Json.Number(BigDecimal("0.2"))),
        summaryOptions = Some(Map(Effort.Key -> Json.String("none")))
      )
      val provider = ProviderFile("http://127.0.0.1:9/v1", models = Map(pair.model -> entry))
      val listed   = ListedModels(0L, Vector(ListedModel(pair.model, levels = Vector("low", "high"))))
      val store    = ProviderStore.of(home)
      val catalog  =
        ModelCatalog(Map(pair.provider -> provider), Map(pair.provider -> listed), ModelSettings(Some(pair)))
      assertEquals(store.save(ModelCatalog(), catalog), Right(()))

      def run(input: String, args: String*): String =
        val cli = cliProcess(home, (Vector("--root", root.toString, "--script", home.toString) ++ args)*)
        try
          cli.getOutputStream.write(input.getBytes(UTF_8))
          cli.getOutputStream.close()
          assert(cli.waitFor(30, TimeUnit.SECONDS), "the client did not end")
          val output = String(cli.getInputStream.readAllBytes(), UTF_8)
          assertEquals(cli.exitValue(), 0, output)
          output
        finally if cli.isAlive then cli.destroyForcibly(): Unit

      val changed = run("/reasoning high\n/reasoning\n/quit\n")
      val session =
        """The session ([\w-]+) is open""".r.findFirstMatchIn(changed).map(_.group(1)).getOrElse(fail(changed))
      val saved   = "The default reasoning effort for test/model is high."
      val updated = entry.copy(options = entry.options.updated(Effort.Key, Json.String("high")))
      assert(changed.contains("The reasoning effort is high.") && changed.contains(saved), changed)
      assertEquals(store.read()._1.entry(pair), Some(updated))

      // A session can already have the requested effort when the provider file has a different default.
      assertEquals(store.updateProvider(pair.provider)(_ => Right(provider)), Right(()))
      val reopened = run("/reasoning\n/reasoning high\n/quit\n", "--session", session)
      assert(reopened.contains("The reasoning effort is high.") && reopened.contains(saved), reopened)
      assertEquals(store.read()._1.entry(pair), Some(updated))

      val fresh = run("/reasoning\n/quit\n")
      assert(fresh.contains("The reasoning effort is high."), fresh)
    finally Support.remove(home)
  }

  /** The CLI in a child JVM with the class path of the tests, the home folder `home`, and no variable of the CLI from
    * the process, so the variables file of the person and their shell do not apply.
    */
  private def cliProcess(home: Path, args: String*): Process =
    val java    = ProcessHandle.current().info().command().toScala.getOrElse("java")
    val command =
      Vector(java, s"-Duser.home=$home", "-cp", System.getProperty("java.class.path"), "dspy4s.harness.cli.Cli")
    val builder = ProcessBuilder((command ++ args)*).redirectErrorStream(true)
    builder.environment().keySet().removeIf(name => name.startsWith("DSPY_") || name.startsWith("OPENAI_")): Unit
    builder.start()

  test("CLI start: the time from the start of a JVM to the first prompt, and the end at /quit, with no SLF4J warning") {
    val root  = Files.createTempDirectory("dspy4s-cli-test-")
    val scope = Files.createDirectories(root.resolve("work"))
    val start = System.nanoTime()
    val cli   = cliProcess(root, "--root", root.resolve("host").toString, scope.toString)
    cli.getOutputStream.write("/quit\n".getBytes(UTF_8))
    cli.getOutputStream.close()
    assert(cli.waitFor(120, TimeUnit.SECONDS), "the client did not end")
    val seconds = (System.nanoTime() - start) / 1e9
    val output  = String(cli.getInputStream.readAllBytes(), UTF_8)
    println(f"CLI start: $seconds%.1f s from the start of the JVM to the end at /quit")
    assertEquals(cli.exitValue(), 0, output)
    assert(output.contains("session"), output)
    // sqlite-jdbc logs through SLF4J when it finds SLF4J, and with no binding SLF4J prints three lines at each start.
    assert(!output.contains("SLF4J"), output)
    Support.remove(root)
  }

  // ── The screen of the line editor (CLI_SCREEN.md) ──

  private def at(seq: Long, millis: Long, entry: Entry): Logged =
    Logged(seq, Meta(millis, Source.Harness, Taint.Trusted, true), entry)

  private def screenTurn =
    Vector(
      at(1, 1000, Entry.TurnStarted),
      at(2, 1100, Entry.StepStarted(0)),
      at(3, 2000, Entry.Acted("", "FAKE-TEXT", Some("println(1)"))),
      at(4, 2500, Entry.Observed("1", CellOutcome.Ok, Map.empty)),
      at(5, 2600, Entry.StepStarted(1)),
      at(6, 3000, Entry.Acted("", "FAKE-REPLY", None)),
      at(7, 3100, Entry.TurnEnded(TurnOutcome.Replied("FAKE-REPLY")))
    )

  test("CLI: a rich console gets the rows of the screen, the live block, the footer and the action of Ctrl-O") {
    val console = RecordingConsole()
    try
      assert(Cli.loop(EntriesHandle(screenTurn), console, script = false, desk = None, home = "/home/a"))
      val rows = console.rows.asScala.toVector.map(_.plain)
      assert(rows.contains("  FAKE-TEXT"), rows.mkString("\n"))
      assert(rows.contains("  ▸ Ran a cell · 1 line of output · 0.5 s  #3"), rows.mkString("\n"))
      assert(rows.contains("● FAKE-REPLY"), rows.mkString("\n"))
      assert(!console.printed.asScala.exists(_.contains("> Ok")), "a rich console gets no line of entryText")
      val (live, footer) = Option(console.watched.get).getOrElse(fail("no watch"))
      assertEquals(live().rows, Vector.empty)
      assert(footer(120).isDefined)
      assert(Option(console.details.get).isDefined, "no action for Ctrl-O")
    finally console.release()
  }

  test("CLI: a rich console gets the reply as Markdown, wrapped to the width of the console (CLI_SCREEN.md, 15)") {
    val console = RecordingConsole(columns = 24)
    val reply   = "**Done**: the file has two lines of text now."
    val log     = Vector(
      at(1, 1000, Entry.TurnStarted),
      at(2, 1100, Entry.StepStarted(0)),
      at(3, 3000, Entry.Acted("", reply, None)),
      at(4, 3100, Entry.TurnEnded(TurnOutcome.Replied(reply)))
    )
    try
      assert(Cli.loop(EntriesHandle(log), console, script = false, desk = None, home = "/home/a"))
      val rows = console.rows.asScala.toVector.map(_.plain)
      assert(rows.containsSlice(Vector("● Done: the file has two", "  lines of text now.")), rows.mkString("\n"))
    finally console.release()
  }

  test("CLI: a message of another session that the limit holds shows the notice, and a message that runs does not") {
    val report = Logged(
      1,
      Meta(1000L, Source.Child(SessionId("s9")), Taint.Trusted, true),
      Entry.Input(RequestId("r"), "FAKE-REPORT", Map.empty, Source.Child(SessionId("s9")))
    )
    val held                                       = SessionState.initial.edit(closed = false, unattended = 8, waiting = 1)
    def printed(now: SessionState): Vector[String] =
      val console = RecordingConsole()
      try
        Cli.loop(EntriesHandle(Vector(report), now = now), console, script = false, desk = None, home = "/home/a"): Unit
        console.printed.asScala.toVector
      finally console.release()
    val notice = heldText(held).getOrElse(fail("no notice for a message that waits"))
    assert(printed(held).contains(notice), printed(held).mkString("\n"))
    val running = held.edit(position = Position.BeforeStep(0))
    assertEquals(heldText(running), None)
    assert(!printed(running).exists(_.contains("waits for you")), printed(running).mkString("\n"))
  }

  // In the live check of 2026-11-17, /open of a session that held a message of the controller showed the notice after
  // the goal of start, which had started a turn, and again after the message that waited.
  test("CLI: a replay shows the notice once for the messages after the last turn, and not after a message that ran") {
    def input(seq: Long, text: String): Logged =
      Logged(
        seq,
        Meta(1000L + seq, Source.Controller, Taint.Trusted, true),
        Entry.Input(RequestId(s"r$seq"), text, Map.empty, Source.Controller)
      )
    val ran = Vector(
      input(1, "FAKE-GOAL"),
      at(2, 1002, Entry.TurnStarted),
      at(3, 1003, Entry.StepStarted(0)),
      at(4, 1004, Entry.Acted("", "FAKE-DONE", None)),
      at(5, 1005, Entry.TurnEnded(TurnOutcome.Replied("FAKE-DONE")))
    )

    val now = SessionState.initial.edit(closed = false, unattended = 8, waiting = 2, lastTurn = 2L)

    def notices(log: Vector[Logged]): Int =
      val console = RecordingConsole()
      try
        Cli.loop(EntriesHandle(log, now = now), console, script = false, desk = None, home = "/home/a"): Unit
        console.printed.asScala.count(_.contains("A message waits for you"))
      finally console.release()
    assertEquals(notices(ran), 0)
    assertEquals(notices(ran ++ Vector(input(6, "FAKE-HELD-1"), input(7, "FAKE-HELD-2"))), 1)
  }

  test("CLI: the live block of a rich console shows the draft of the policy of the handle (CLI_SCREEN.md, 13)") {
    val console = RecordingConsole()
    val open    = Vector(at(1, 1000, Entry.TurnStarted), at(2, 1100, Entry.StepStarted(0)))
    val handle  = EntriesHandle(open, feedEnds = false, Some(Draft("", "[[ ## text ## ]]\nFAKE-DRAFT")))
    val ended   = CountDownLatch(1)
    val loop    = Thread { () =>
      try Cli.loop(handle, console, script = false, desk = None, home = "/home/a"): Unit
      finally ended.countDown()
    }
    loop.setDaemon(true)
    loop.start()
    try
      val deadline = System.currentTimeMillis() + 10_000
      def shows    = Option(console.watched.get).exists(_._1().rows.exists(_.plain == "  FAKE-DRAFT"))
      while !shows && System.currentTimeMillis() < deadline do Thread.sleep(20)
      assert(shows, Option(console.watched.get).map(_._1().rows.map(_.plain)).toString)
    finally
      console.release()
      ended.await(10, TimeUnit.SECONDS): Unit
  }

  // ── The wrap of a text at the width of the console (CLI_SCREEN.md, 15) ──

  test("CLI: wrapText breaks a long line at its spaces, keeps the indent of the line, and breaks only a long word") {
    assertEquals(wrapText("This client has no provider files.", 16), "This client has\nno provider\nfiles.")
    assertEquals(wrapText("  m1  enabled, window 128,000 tokens", 20), "  m1  enabled,\nwindow 128,000\ntokens")
    assertEquals(wrapText("short\n\nlines stay", 16), "short\n\nlines stay")
    assertEquals(
      wrapText("a https://fake.test/a/very/long/path b", 10),
      "a\nhttps://fa\nke.test/a/\nvery/long/\npath b"
    )
    // A wide character counts two columns, as in the terminal.
    assertEquals(wrapText("界界界界 ab", 5), "界界\n界界\nab")
    assertEquals(wrapText("no wrap at all", Int.MaxValue), "no wrap at all")
  }

  test("CLI: each row of wrapText fits the width, and a word breaks only when it is wider than the width") {
    val random = scala.util.Random(7)
    for _ <- 1 to 500 do
      val words = Vector.fill(random.nextInt(12))(random.alphanumeric.take(1 + random.nextInt(14)).mkString)
      // The first word has an indent of 0 to 2 spaces, and each other word 1 or 2 spaces before it.
      val text =
        words.zipWithIndex.map((w, i) => " " * (if i == 0 then random.nextInt(3) else 1 + random.nextInt(2)) + w)
          .mkString
      val width = 1 + random.nextInt(20)
      val rows  = wrapText(text, width).split("\n", -1).toVector
      val shown = s"$width: [$text]\n${rows.mkString("\n")}"
      assert(rows.forall(MarkdownRows.columns(_) <= width), shown)
      assertEquals(rows.mkString.filterNot(_ == ' '), text.filterNot(_ == ' '), shown)
      if words.forall(_.length <= width) then
        assertEquals(rows.flatMap(_.split(" ").filter(_.nonEmpty)), words, shown)
  }

  test("CLI: the text of a command breaks at spaces at the width of the console, and not inside a word") {
    // The terminal broke the text of /providers add in the middle of a word (2026-12-08).
    val console = RecordingConsole(Vector("/providers"), columns = 16)
    try
      assert(Cli.loop(EntriesHandle(Vector.empty, feedEnds = false), console, script = false))
      val printed = console.printed.asScala.toVector
      assert(printed.contains("This client has\nno provider\nfiles."), printed.mkString("\n---\n"))
    finally console.release()
  }

  // ── /inspect (docs/code-harness/OBSERVABILITY.md, 5.6) ──

  test("CLI: parseLine reads /inspect, and /inspect gives no command to the session") {
    assertEquals(parseLine("/inspect"), Line.Inspect(true))
    assertEquals(parseLine("/inspect on"), Line.Inspect(true))
    assertEquals(parseLine("/inspect off"), Line.Inspect(false))
    assertEquals(parseLine("/inspect now"), Line.Unknown("/inspect now"))
    for on <- Vector(true, false) do
      assertEquals(commandsFor(Line.Inspect(on), SessionState.initial, request), Right(Vector.empty))
  }

  /** A root with the journal of the session `fake-session` of `FakeHandle`, so the inspector has its page. */
  private def withSessionRoot[A](body: Path => A): A =
    dspy4s.harness.host.HostSupport.withRoot { root =>
      val session = SessionId("fake-session")
      val file    = dspy4s.harness.host.SessionFile.open(dspy4s.harness.host.SessionFile.pathOf(root, session), session)
        .fold(e => fail(e.toString), identity)
      try file.append(
          Vector(Logged(
            0L,
            Meta(1000L, Source.User, Taint.Trusted, true),
            Entry.Input(request, "FAKE-HI", Map.empty, Source.User)
          )),
          flush = true
        ).fold(e => fail(e.toString), identity)
      finally file.close()
      body(root)
    }

  /** A port of 127.0.0.1 that no process holds now. */
  private def freePort(): Int =
    val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    try socket.getLocalPort
    finally socket.close()

  private def withInspectorClient[A](root: Path, port: Int, noInspect: Boolean = false)(body: QueueConsole => A): A =
    val console = QueueConsole()
    val loop    = Thread.ofPlatform().start { () =>
      Cli.loop(
        FakeHandle(),
        console,
        false,
        None,
        "",
        _ => ModelFacts.unknown,
        ClientFacts(root, _ => "", false, port, noInspect),
        _ => (),
        _ => None,
        None
      ): Unit
    }
    try body(console)
    finally
      console.end()
      loop.join(10_000)
      assert(!loop.isAlive, "the client did not exit")

  private def inspectTwice(root: Path, port: Int): (String, String, Int, Int) =
    withInspectorClient(root, port) { console =>
      console.give("/inspect")
      val first = console.next(_.contains("http://"))
      console.give("/inspect")
      val second = console.next(_.contains("http://"))
      val link   = "http://127\\.0\\.0\\.1:(\\d+)/s/fake-session".r.findFirstMatchIn(first)
        .getOrElse(fail(s"no link to the session: $first"))
      val status = java.net.http.HttpClient.newHttpClient().send(
        java.net.http.HttpRequest.newBuilder(java.net.URI.create(link.matched)).GET().build(),
        java.net.http.HttpResponse.BodyHandlers.discarding()
      ).statusCode()
      (first, second, status, link.group(1).toInt)
    }

  private def refused(port: Int): Boolean =
    scala.util.Try(java.net.Socket("127.0.0.1", port).close()).isFailure

  /** Wait until the client handles input, and detect any inspector link printed during startup. */
  private def assertNoStartupLink(console: QueueConsole): Unit =
    console.give("/jobs")
    assertEquals(console.next(s => s.contains("http://") || s == "The session has no job."), "The session has no job.")

  test("CLI: the next client of the same root starts the inspector until /inspect off or --no-inspect") {
    withSessionRoot { root =>
      val port = freePort()
      withInspectorClient(root, port) { console =>
        assertNoStartupLink(console)
        assert(refused(port))
        console.give("/inspect")
        assert(console.next(_.contains("http://")).contains(s":$port/s/fake-session"))
      }
      assert(refused(port))
      withSessionRoot { other =>
        withInspectorClient(other, port)(assertNoStartupLink)
      }
      withInspectorClient(root, port) { console =>
        assert(console.next(_.contains("http://")).contains(s":$port/s/fake-session"))
        assert(!refused(port))
        console.give("/inspect off")
        console.next(_.contains("startup is off")): Unit
        assert(refused(port))
      }
      withInspectorClient(root, port) { console =>
        assertNoStartupLink(console)
        console.give("/inspect on")
        console.next(_.contains("http://")): Unit
      }
      withInspectorClient(root, port, noInspect = true) { console =>
        assertNoStartupLink(console)
        assert(refused(port))
      }
      withInspectorClient(root, port)(assertNoStartupLink)
    }
  }

  test("CLI: /inspect off in a client that shares the inspector leaves the owner running") {
    withSessionRoot { root =>
      val port = freePort()
      withInspectorClient(root, port) { owner =>
        owner.give("/inspect")
        owner.next(_.contains("http://")): Unit
        withInspectorClient(root, port) { guest =>
          assert(guest.next(_.contains("http://")).contains("another client"))
          guest.give("/inspect off")
          guest.next(_.contains("startup is off")): Unit
        }
        assert(!refused(port))
        withInspectorClient(root, port)(assertNoStartupLink)
      }
      assert(refused(port))
    }
  }

  test("CLI: /inspect prints the link to the page of the session, the same link again, and the end stops it") {
    withSessionRoot { root =>
      val port                          = freePort()
      val (first, second, status, used) = inspectTwice(root, port)
      assertEquals(used, port, first)
      assertEquals(status, 200, first)
      assertEquals(second, first)
      assert(first.contains("this client ends"), first)
      assert(refused(port), "the inspector runs after the end of the client")
    }
  }

  test("CLI: /inspect takes a free port when another program has the port, and says so") {
    withSessionRoot { root =>
      val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
      try
        val (first, _, status, used) = inspectTwice(root, socket.getLocalPort)
        assert(used != socket.getLocalPort, first)
        assertEquals(status, 200, first)
        assert(first.contains(s"The port ${socket.getLocalPort} is taken"), first)
        assert(refused(used), "the inspector runs after the end of the client")
      finally socket.close()
    }
  }

  test("CLI: /show prints a cell of the session in full, and an unknown id gives an error") {
    val console = RecordingConsole(Vector("/show 3", "/show 99"))
    assert(Cli.loop(EntriesHandle(screenTurn, feedEnds = false), console, script = false))
    val rows = console.rows.asScala.toVector.map(_.plain)
    assert(rows.contains("  ▾ Ran a cell · 1 line of output · 0.5 s  #3"), rows.mkString("\n"))
    assert(rows.contains("    │ println(1)"), rows.mkString("\n"))
    assert(console.printed.asScala.exists(_.contains("The session has no cell 99")), console.printed.toString)
  }

/** A session for the laws of `Cli.loop`: `send` keeps the commands, `run` refuses each command with `TurnOpen`, and the
  * feed gives one `Acted` with the text `FAKE-REPLY`. With `endAfterFirst`, the feed ends after that entry.
  */
private final class FakeHandle(endAfterFirst: Boolean = false, closed: Boolean = true) extends SessionHandle:
  val sent: ConcurrentLinkedQueue[Command] = ConcurrentLinkedQueue()
  val ran: ConcurrentLinkedQueue[Command]  = ConcurrentLinkedQueue()
  private val reply                        = Support.logOf(1000L, Entry.Acted("", "FAKE-REPLY", None)).head

  def id: SessionId                                   = SessionId("fake-session")
  def send(command: Command): Either[HostError, Unit] =
    sent.add(command): Unit
    Right(())
  def run(command: Command): Either[HostError, SessionState] =
    ran.add(command): Unit
    Left(HostError.Rejected(Rejection.TurnOpen))
  def state: SessionState                 = SessionState.initial.edit(closed = closed)
  def jobStatus: Map[EffectId, JobStatus] = Map.empty
  def read(after: Long): Vector[Logged]   = Vector(reply).filter(_.seq > after)
  def subscribe(capacity: Int): Feed      =
    new Feed:
      private val queue                                          = ConcurrentLinkedQueue[Either[Behind, Logged]](java.util.List.of(Right(reply)))
      def poll(waitMillis: Long): Option[Either[Behind, Logged]] =
        Option(queue.poll()).orElse { Thread.sleep(waitMillis.min(50)); None }
      def ended: Boolean = endAfterFirst && queue.isEmpty
      def close(): Unit  = ()

/** A session for the laws of the script mode. A `Send` through `send` or `run` keeps its text and opens a turn, and the
  * turn ends at `endTurn`. With `open`, a turn is open from the start. With `refuse`, each command that is not a `Send`
  * gets `TurnOpen`. The feed gives no entry.
  */
private final class TurnHandle(open: Boolean = false, refuse: Boolean = false) extends SessionHandle:
  private val texts            = ConcurrentLinkedQueue[String]()
  @volatile private var inTurn = open

  def messages: Vector[String] = texts.asScala.toVector
  def endTurn(): Unit          = inTurn = false

  def id: SessionId                                          = SessionId("fake-turns")
  def send(command: Command): Either[HostError, Unit]        = run(command).map(_ => ())
  def run(command: Command): Either[HostError, SessionState] =
    command match
      case Command.Send(_, text, _) =>
        texts.add(text): Unit
        inTurn = true
        Right(state)
      case _ if refuse => Left(HostError.Rejected(Rejection.TurnOpen))
      case _           => Right(state)
  def state: SessionState =
    SessionState.initial.edit(closed = false, position = if inTurn then Position.BeforeStep(0) else Position.NoTurn)
  def jobStatus: Map[EffectId, JobStatus] = Map.empty
  def read(after: Long): Vector[Logged]   = Vector.empty
  def subscribe(capacity: Int): Feed      =
    new Feed:
      def poll(waitMillis: Long): Option[Either[Behind, Logged]] =
        Thread.sleep(waitMillis.min(50))
        None
      def ended: Boolean = false
      def close(): Unit  = ()

/** A rich console that keeps each row and each text that it gets. It reads `lines` and then gives `End`. With no line,
  * its read waits until `release`, so the loop ends when the feed ends.
  */
private final class RecordingConsole(lines: Vector[String] = Vector.empty, columns: Int = Int.MaxValue)
    extends ClientConsole:
  val rows: ConcurrentLinkedQueue[Row]                           = ConcurrentLinkedQueue()
  val printed: ConcurrentLinkedQueue[String]                     = ConcurrentLinkedQueue()
  val watched: AtomicReference[(() => Live, Int => Option[Row])] = AtomicReference()
  val details: AtomicReference[() => Unit]                       = AtomicReference()
  private val left                                               = ConcurrentLinkedQueue[String](lines.asJava)
  private val gate                                               = CountDownLatch(1)

  override def rich: Boolean = true

  override def width: Int = columns

  def read(): Typed =
    Option(left.poll()).fold {
      if lines.isEmpty then gate.await()
      Typed.End
    }(Typed.Text(_))

  def print(text: String): Unit = printed.add(text): Unit

  override def printRows(more: Vector[Row]): Unit = more.foreach(rows.add)

  override def watch(live: () => Live, footer: Int => Option[Row]): Unit = watched.set((live, footer))

  override def onDetail(action: () => Unit): Unit = details.set(action)

  def release(): Unit = gate.countDown()

/** A plain console that a law drives: `give` types a line, `end` ends the input, and `next` waits for a printed text.
  */
private final class QueueConsole extends ClientConsole:
  private val lines   = java.util.concurrent.LinkedBlockingQueue[Typed]()
  private val printed = java.util.concurrent.LinkedBlockingQueue[String]()

  def give(text: String): Unit = lines.put(Typed.Text(text))
  def end(): Unit              = lines.put(Typed.End)

  /** The next printed text that meets `wanted`, after at most 10 s. */
  def next(wanted: String => Boolean): String =
    val end                    = System.nanoTime() + 10_000_000_000L
    def take(): Option[String] = Option(printed.poll(50, TimeUnit.MILLISECONDS))
    Iterator.continually(take()).takeWhile(_ => System.nanoTime() < end).flatten.find(wanted)
      .getOrElse(throw AssertionError("no such text was printed"))

  def read(): Typed             = lines.take()
  def print(text: String): Unit = printed.put(text)

/** A closed session whose feed gives `log` once. With `feedEnds`, the feed then ends. Its draft is `drafted`. */
private final class EntriesHandle(
    log     : Vector[Logged],
    feedEnds: Boolean       = true,
    drafted : Option[Draft] = None,
    now     : SessionState  = SessionState.initial.edit(closed = true)
) extends SessionHandle:
  override def draft: Option[Draft]                          = drafted
  def id: SessionId                                          = SessionId("fake-session")
  def send(command: Command): Either[HostError, Unit]        = Right(())
  def run(command: Command): Either[HostError, SessionState] =
    Left(HostError.Rejected(Rejection.TurnOpen))
  def state: SessionState                 = now
  def jobStatus: Map[EffectId, JobStatus] = Map.empty
  def read(after: Long): Vector[Logged]   = log.filter(_.seq > after)
  def subscribe(capacity: Int): Feed      =
    new Feed:
      private val queue                                          = ConcurrentLinkedQueue[Either[Behind, Logged]](log.map(Right(_)).asJava)
      def poll(waitMillis: Long): Option[Either[Behind, Logged]] =
        Option(queue.poll()).orElse { Thread.sleep(waitMillis.min(50)); None }
      def ended: Boolean = feedEnds && queue.isEmpty
      def close(): Unit  = ()
