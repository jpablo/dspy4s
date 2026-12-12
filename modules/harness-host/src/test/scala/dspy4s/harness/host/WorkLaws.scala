package dspy4s.harness.host

import dspy4s.core.contracts.{ContextWindowExceededError, DynamicValues, RuntimeContext, RuntimeError}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.{
  ClientCommand, CountingLm, HarnessEffects, HarnessLimits, MemoryTree, Models, Place, PolicyRunner, PrefixSummary,
  ProjectFiles, RequestLm,
  Secrets,
  StreamLm, Tail, TailLimit, TokenEstimate, Window
}
import dspy4s.harness.Models.policy
import dspy4s.harness.guest.{Access, JobStatus, Mode, Scope, StrategyName}
import dspy4s.harness.kernel.*
import dspy4s.harness.host.HostSupport.*
import dspy4s.harness.sandbox.{Backends, HostList}
import dspy4s.lm.contracts.LanguageModel
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import java.nio.file.{Files, Path}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** The laws of a work session (CODE_HARNESS_DESIGN.md, 8.1, 5.5 and 10.3): a host with a `WorkRuntime`, a real REPL,
  * the sandbox of this machine and a scripted model.
  */
class WorkLaws extends munit.FunSuite:

  // A work session starts a real REPL, and a turn compiles cells.
  override val munitTimeout: scala.concurrent.duration.Duration = scala.concurrent.duration.Duration(3, "min")

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private val limits = HarnessLimits(steps = 3)

  /** The characters for each token at the start of a model in a work session, as a whole number (`TokenEstimate.Start`,
    * the decision of 2026-12-10).
    */
  private def startRatio: Int = TokenEstimate.Start.toInt

  /** The limits of a session with no tail (7.3, choice 22): each turn that ended is a part of the memory at once, so
    * the builder makes its lines after the turn. The laws of the lines and of the builder use these limits.
    */
  private val noTail = limits.copy(contextTokens = 0)

  /** The options of a model with the reasoning effort `high` (CLI_SCREEN.md, 14.4). */
  private val high: Map[String, Json] = Map("reasoning_effort" -> Json.String("high"))

  /** The text of the option `key` of `request`, or none. */
  private def optionText(request: dspy4s.lm.contracts.LmRequest, key: String): Option[String] =
    dspy4s.core.contracts.DynamicValues.recordGet(
      request.options,
      key
    ).flatMap(dspy4s.core.contracts.DynamicValues.asString)

  /** An `Ask` rule for each call of `op`. */
  private def ask(op: String): Guard = Guard(Vector(VerdictRule(GuardRule(op, ArgMatch.AnyArgs), Verdict.Ask)))

  private def command(text: String): Json = Json.Object(Chunk(("command", Json.String(text))))

  /** Runs a work session in a new place with `model`, and gives the folder of the scope and the handle to `check`. The
    * session has the memory tree, because the laws of the builder and of the memory field use this helper.
    */
  private def work(
      model   : LanguageModel,
      guard   : Option[Guard] = None,
      settings: HarnessLimits = limits,
      strategy: StrategyName  = StrategyName.MemoryTree
  )(
      check: (Path, SessionHandle) => Unit
  ): Unit =
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, settings))
        val base    = WorkRuntime.config(place.root, "fake-model", settings, strategy = strategy)
        withHost(root, runtime) { host =>
          check(place.root, opened(host, id(1), Some(guard.fold(base)(g => base.copy(guard = g)))))
        }
      }
    finally place.close()

  /** The outputs of the cells of a handle. */
  private def outputs(handle: SessionHandle): Vector[String] =
    entries(handle).collect { case Entry.Observed(output, _, _) => output }

  private def sandboxed(): Unit = assume(Backends.detect().nonEmpty, "no OS sandbox works on this host")

  // ── The configuration ──

  // In the live session of 2026-11-15, the controller did not know /allow, so it told the person to use a "host UI".
  // A fix gave the task of the controller the answer of an approval. The task of a work session still had no such
  // text, and only its instructions said "end the turn and ask". An optimizer can change the instructions.
  // The task of a work session has the text only when a rule of its guard can ask. The default guard of a work session
  // asks for no call, and the text costs tokens at each turn.
  test("Work: a task says that the person types /allow when the guard of the session can ask, as the controller says") {
    val rule                     = Controller.approvalRule
    def count(task: String): Int = task.split(java.util.regex.Pattern.quote(rule), -1).length - 1

    val scope = Path.of("/tmp/fake-scope")
    // A session of the person asks before a change of the client (phase 2 of the manual), so its guard can ask.
    val mine  = WorkRuntime.config(scope, "fake-model", limits).copy(guard = Guard.allowAll)
    val asks  = mine.copy(guard = WorkRuntime.defaultGuard(Mode.local.copy(network = Access.Full)))
    val owned = asks.copy(owner = Owner.Session(Controller.id), goal = Some("Fix the fake build"))
    val once  = Vector(
      WorkRuntime.taskOf(id(1), asks, scope, "FAKE-SHELL"),
      WorkRuntime.taskOf(id(1), asks.copy(goal = Some("Fix the fake build")), scope, "FAKE-SHELL", looping = true),
      WorkRuntime.taskOf(id(2), owned, scope, "FAKE-SHELL", owes = true),
      WorkRuntime.taskOf(id(2), owned, scope, "FAKE-SHELL", owes = false),
      WorkRuntime.taskOf(id(2), owned, scope, "FAKE-SHELL", looping = true),
      Controller.task(Path.of("/tmp/fake-home")),
      WorkRuntime.taskOf(id(1), WorkRuntime.config(scope, "fake-model", limits), scope, "FAKE-SHELL")
    )
    once.foreach(task => assertEquals(count(task), 1, task))
    val never = Vector(
      WorkRuntime.taskOf(id(1), mine, scope, "FAKE-SHELL"),
      WorkRuntime.taskOf(
        id(2),
        mine.copy(owner = Owner.Session(Controller.id), goal = Some("Fix the fake build")),
        scope,
        "FAKE-SHELL",
        owes = true
      )
    )
    never.foreach(task => assertEquals(count(task), 0, task))
  }

  test("Work: the task of an owned session asks for the call submit(...) in a cell at the end of the work") {
    val owned = WorkRuntime.config(Path.of("/tmp/fake-scope"), "fake-model", limits)
      .copy(owner = Owner.Session(Controller.id), goal = Some("fake goal"))
    val task = WorkRuntime.taskOf(SessionId("fake-owned"), owned, Path.of("/tmp/fake-scope"), "FAKE-SHELL")
    assert(task.contains("fake goal"), task)
    assert(task.contains("submit("), task)
    assert(!task.contains("in one text"), task)
  }

  test("Work: the task of an owned session that owes no report asks for a reply, and not for submit (8.6)") {
    // Live session 8b418720 (2026-11-16): after a stop closed the debt, the task still asked for submit, and the model
    // ended two typed turns with a value that nobody saw.
    val scope = Path.of("/tmp/fake-scope")
    val owned = WorkRuntime.config(scope, "fake-model", limits)
      .copy(owner = Owner.Session(Controller.id), goal = Some("Fix the fake build"))
    val open   = WorkRuntime.taskOf(id(2), owned, scope, "FAKE-SHELL", owes = true)
    val closed = WorkRuntime.taskOf(id(2), owned, scope, "FAKE-SHELL", owes = false)
    assert(open.contains("submit(") && open.contains("gets a report at the end of each turn"), open)
    assert(closed.contains("Fix the fake build") && closed.contains("FAKE-SHELL"), closed)
    assert(!closed.contains("submit"), closed)
    assert(closed.contains("gives it no report") && closed.contains("the reply to the person"), closed)
    // A session of the person has no text about an owner, whatever the debt.
    val mine = WorkRuntime.config(scope, "fake-model", limits)
    assertEquals(
      WorkRuntime.taskOf(id(1), mine, scope, "FAKE-SHELL", owes = false),
      WorkRuntime.chatTask(id(1), scope, "FAKE-SHELL", asks = true)
    )
  }

  // Phase 2 of the manual (the request of 2026-12-02): the model runs some commands of the client, and the person
  // approves each change. A session of another session has no person to ask, so its guard has no such rule.
  test(
    "Work: a session of the person and the controller ask before a change of the client, an owned session does not"
  ) {
    val mine  = WorkRuntime.config(Path.of("/tmp/fake-scope"), "fake-model", limits)
    val owned = WorkRuntime.ownedConfig(
      "FAKE-GOAL",
      Scope.Directory("/tmp/fake-scope"),
      StrategyName.MemoryTree,
      Controller.id,
      Controller.config(Path.of("/tmp/fake-home"), "fake-model", limits),
      limits
    )
    assert(mine.guard.rules.contains(ClientCommand.AskRule), mine.guard.toString)
    assert(Controller.guard.rules.contains(ClientCommand.AskRule), Controller.guard.toString)
    assert(!owned.guard.rules.contains(ClientCommand.AskRule), owned.guard.toString)
  }

  test("Work: command(line) of a cell reaches the commands of the client with the id of its session") {
    val seen  = ConcurrentLinkedQueue[(SessionId, String)]()
    val model = sessionModel(policy("I'll look.", Some("println(command(\"/goal\"))")), policy("FAKE-REPLY", None))
    val place = Place()
    try withRoot { root =>
        val client: ClientCommands = (session, line) =>
          seen.add(session -> line): Unit
          Right(s"FAKE-VIEW of $line")
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root, client = client)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(WorkRuntime.config(place.root, "fake-model", limits)))
          assert(host.runAs(id(1), message("m1", "FAKE-ASK"), Source.User).isRight)
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assert(outputs(handle).exists(_.contains("FAKE-VIEW of /goal")), outputs(handle).toString)
          assertEquals(seen.asScala.toVector, Vector(id(1) -> "/goal"))
        }
      }
    finally place.close()
  }

  // The live session 3e49e531 (2026-12-03): the person asked for the id of the session. The task named only the
  // folder, and /status gave no id, so the model said that it could not see the id.
  test("Work: the task of a work session names the id of the session") {
    val model = sessionModel(policy("FAKE-HELLO", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val text = promptOf(model, 0)
      assert(text.contains(s"The id of the session: ${handle.id.value}."), text)
    }
  }

  // The live session 3e49e531 (2026-12-03): `/models enable openai/gpt-6.2-sol openai/gpt-6.1-luna` asked the person
  // first, and after /allow it failed, because the endpoint lists no gpt-6.1-luna. The failure used the grant, so the
  // next call asked again. The check of the client finds such an error before the guard asks.
  test("Work: a change line that the check of the client refuses fails at once in its cell, with no approval") {
    val seen  = ConcurrentLinkedQueue[String]()
    val model = sessionModel(
      policy("I'll enable it.", Some("println(command(\"/models enable FAKE-UNKNOWN\"))")),
      policy("FAKE-REPLY", None)
    )
    val place = Place()
    try withRoot { root =>
        val client = new ClientCommands:
          def run(session: SessionId, line: String): Either[String, String] =
            seen.add(line): Unit
            Right(s"FAKE-DONE $line")
          override def check(session: SessionId, line: String): Either[String, Unit] =
            if line.contains("FAKE-UNKNOWN") then Left("No known model is named FAKE-UNKNOWN.") else Right(())
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root, client = client)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(WorkRuntime.config(place.root, "fake-model", limits)))
          assert(host.runAs(id(1), message("m1", "FAKE-ASK"), Source.User).isRight)
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assert(outputs(handle).exists(_.contains("No known model is named FAKE-UNKNOWN.")), outputs(handle).toString)
          assertEquals(handle.state.pending, Set.empty[GuardRule])
          assertEquals(seen.asScala.toVector, Vector.empty)
          assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("FAKE-REPLY")))
        }
      }
    finally place.close()
  }

  test("Work: each call to the policy of an owned session gets the task of the debt after the journal so far (8.6)") {
    val model = sessionModel(
      policy("I'll give the result.", Some("submit(\"FAKE-RESULT\")")),
      policy("FAKE-REPLY", None),
      policy("FAKE-AGAIN", None)
    )
    val place = Place()
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val parent = Controller.config(place.home, "fake-model", limits)
        val owned  = WorkRuntime.ownedConfig(
          "FAKE-GOAL",
          Scope.Directory(place.root.toString),
          StrategyName.MemoryTree,
          Controller.id,
          parent,
          limits
        )
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(owned))
          // The owner gives the work, and the turn ends with submit. That closes the debt.
          assert(host.runAs(id(1), message("m1", "FAKE-WORK"), Source.Controller).isRight)
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          // The person types, and the debt stays closed.
          assertEquals(handle.send(message("m2", "FAKE-QUESTION")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          // A new message of the owner opens the debt again.
          assert(host.runAs(id(1), message("m3", "FAKE-MORE"), Source.Controller).isRight)
          assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
          assertEquals(
            outcomes(handle),
            Vector(
              TurnOutcome.Submitted(Json.String("FAKE-RESULT")),
              TurnOutcome.Replied("FAKE-REPLY"),
              TurnOutcome.Replied("FAKE-AGAIN")
            )
          )
        }
        val tasks = model.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString("\n"))
          .filterNot(isSummary)
        assertEquals(tasks.size, 3, tasks.mkString("\n=====\n"))
        val asks = tasks.map(_.contains("write a cell that calls submit"))
        assertEquals(asks, Vector(true, false, true), tasks.mkString("\n=====\n"))
      }
    finally place.close()
  }

  test("Work: config gives a chat turn of the user in workMode, the prefix summary and the guard of the person") {
    val scope  = Path.of("/tmp/fake-scope")
    val config = WorkRuntime.config(scope, "fake-model", limits)
    assertEquals(config.kind, TurnKind.Chat)
    assertEquals(config.steps, limits.steps)
    assertEquals(config.owner, Owner.User)
    assertEquals((config.mode, config.ceiling), (WorkRuntime.workMode, WorkRuntime.workMode))
    assertEquals(config.scope, Scope.Directory(scope.toString))
    assertEquals(config.guard, WorkRuntime.personGuard(WorkRuntime.workMode))
    assertEquals(config.model.model, "fake-model")
    assertEquals(config.strategy, StrategyName.PrefixSummary)
    assertEquals(config.strategy, SessionDefaults().workStrategy)
  }

  test("Work: workMode is local mode with no Sessions^ and no Children^") {
    assertEquals(WorkRuntime.workMode.copy(sessions = Mode.local.sessions, children = Mode.local.children), Mode.local)
    assertEquals(WorkRuntime.workMode.sessions, dspy4s.harness.guest.Access.None)
    assertEquals(WorkRuntime.workMode.children, dspy4s.harness.guest.Access.None)
  }

  test("Work: defaultGuard asks for git push only in a mode with Network^") {
    assertEquals(WorkRuntime.defaultGuard(Mode.full).verdict("exec", command("git push origin main")), Verdict.Ask)
    assertEquals(WorkRuntime.defaultGuard(Mode.full).verdict("exec", command("git status")), Verdict.Allow)
    assertEquals(WorkRuntime.defaultGuard(Mode.full).verdict("spawn", command("git push origin main")), Verdict.Ask)
    assertEquals(WorkRuntime.defaultGuard(Mode.local), Guard.allowAll)
  }

  test("Work: taskOf gives the task of the controller, the goal and submit for an owned session, else chatTask (8.7)") {
    val scope = Path.of("/tmp/fake-scope")
    val home  = Path.of("/tmp/fake-home")
    val mine  = WorkRuntime.config(scope, "fake-model", limits)
    assertEquals(
      WorkRuntime.taskOf(id(1), mine, scope, "FAKE-SHELL"),
      WorkRuntime.chatTask(id(1), scope, "FAKE-SHELL", asks = true)
    )
    assertEquals(
      WorkRuntime.taskOf(Controller.id, Controller.config(home, "fake-model", limits), home, "FAKE-SHELL"),
      Controller.task(home)
    )
    val owned = mine.copy(owner = Owner.Session(Controller.id), goal = Some("Fix the fake build"))
    val task  = WorkRuntime.taskOf(id(2), owned, scope, "FAKE-SHELL")
    assert(task.contains("Fix the fake build") && task.contains("submit") && task.contains(scope.toString), task)
    assert(task.contains("FAKE-SHELL"), task)
  }

  test("Work: ownedConfig gives the owner, the goal, the strategy, workMode met with the ceiling and the model (8.7)") {
    val parent = Controller.config(Path.of("/tmp/fake-home"), "fake-parent-model", limits)
    val scope  = Scope.Directory("/tmp/fake-scope")
    val c      = WorkRuntime.ownedConfig("Fix it", scope, StrategyName.Window, Controller.id, parent, limits)
    assertEquals(
      (c.kind, c.steps, c.owner, c.goal),
      (TurnKind.Chat, limits.steps, Owner.Session(Controller.id), Some("Fix it"))
    )
    assertEquals((c.strategy, c.scope, c.model), (StrategyName.Window, scope, parent.model))
    assertEquals((c.mode, c.ceiling), (WorkRuntime.workMode, WorkRuntime.workMode))
    assertEquals(c.guard, WorkRuntime.defaultGuard(WorkRuntime.workMode))
    val narrow = parent.copy(ceiling = Mode.readOnly)
    val low    = WorkRuntime.ownedConfig("Fix it", scope, StrategyName.Window, Controller.id, narrow, limits)
    assertEquals(low.mode, WorkRuntime.workMode.meet(Mode.readOnly))
  }

  test(
    "Work: after each turn in a git folder, the journal has ScopeRecorded with the head, and no git gives none (8.7)"
  ) {
    def git(dir: Path, args: String*): String =
      val process = ProcessBuilder(("git" +: "-C" +: dir.toString +: args)*).redirectErrorStream(true).start()
      val output  = String(process.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim
      assert(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0, output)
      output
    assume(scala.util.Try(ProcessBuilder("git", "--version").start().waitFor() == 0).getOrElse(false), "no git")
    val model = sessionModel(policy("one", None), policy("two", None))
    work(model) { (folder, handle) =>
      git(folder, "init", "-q", "-b", "main"): Unit
      git(
        folder,
        "-c",
        "user.email=fake@example.test",
        "-c",
        "user.name=Fake",
        "commit",
        "-q",
        "--allow-empty",
        "-m",
        "x"
      ): Unit
      val head = git(folder, "rev-parse", "HEAD")
      assertEquals(handle.send(message("m1")), Right(()))
      assert(
        eventually(60)(entries(handle).exists {
          case Entry.ScopeRecorded(`head`, _) => true
          case _                              => false
        }),
        entries(handle).toString
      )
    }
    work(sessionModel(policy("one", None))) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1))
      Thread.sleep(500)
      assert(
        !entries(handle).exists {
          case Entry.ScopeRecorded(_, _) => true
          case _                         => false
        },
        entries(handle).toString
      )
    }
  }

  // ── Turns ──

  test("Work: a message runs a cell in the scope of the session, and the reply ends the turn Replied") {
    val model = sessionModel(policy("read", Some("""println(read("a.txt"))""")), policy("FAKE-DONE", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("FAKE-DONE"))), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("FAKE-A")), outputs(handle).toString)
    }
  }

  // The live session of 2026-11-11 came through this path. A second model call for a step would take the next reply,
  // and the turn would not end Replied.
  test("Work: a step with one fence and no field markers runs its cell, and a step with only a text is the reply") {
    val model = sessionModel("Let me read it.\n\n```scala\nprintln(read(\"a.txt\"))\n```", "FAKE-DONE")
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("FAKE-DONE"))), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("FAKE-A")), outputs(handle).toString)
    }
  }

  test("Work: a val of one turn is there in the next turn") {
    val model = sessionModel(
      policy("define", Some("val x = 41")),
      policy("ok", None),
      policy("use", Some("println(x + 1)")),
      policy("FAKE-SECOND", None)
    )
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1))
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("42")), outputs(handle).toString)
    }
  }

  test("Work: the REPL of a work session has no rlm, so a cell that calls it does not compile") {
    val model = sessionModel(policy("delegate", Some("""rlm[String]("FAKE-CHILD")""")), policy("FAKE-NO-RLM", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(entries(handle).exists {
        case Entry.Observed(_, CellOutcome.CompileError(_), _) => true
        case _                                                 => false
      })
    }
  }

  // ── Children of rlm (step 3 of the RLM plan, 2026-12-07) ──

  /** Runs a work session in the mode with children (`WorkMode.Children`) in a new place with `model`, and gives the
    * folder of the scope, the root of the host and the handle to `check`.
    */
  private def withChildren(model: LanguageModel)(check: (Path, Path, SessionHandle) => Unit): Unit =
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, limits))
        val base    = WorkRuntime.config(place.root, "fake-model", limits, preset = WorkMode.Children)
        withHost(root, runtime)(host => check(place.root, root, opened(host, id(1), Some(base))))
      }
    finally place.close()

  /** The journals of the children of the session `id(1)` under `root` (`WorkRuntime.childPath`). A child writes its
    * file while it runs, so the folder can also hold the `-wal` and `-shm` files of SQLite. Only a `.db` file is a
    * journal, as for the journals of the sessions (`Catalog.journalFiles`).
    */
  private def childJournals(root: Path): Vector[Vector[Logged]] =
    val folder = root.resolve("children")
    if !Files.isDirectory(folder) then Vector.empty
    else
      Files.list(folder).iterator().asScala.toVector
        .filter(path => path.getFileName.toString.startsWith(s"${id(1).value}.") && path.toString.endsWith(".db"))
        .map { path =>
          val child = SessionId(path.getFileName.toString.stripPrefix(s"${id(1).value}.").stripSuffix(".db"))
          SessionFile.readOnly(path, child).flatMap(file =>
            try file.readFrom(0)
            finally file.close()
          ).fold(e => fail(e), identity)
        }

  test("Work: childrenMode is workMode with Children^, and a child gets no shell, no network and no sessions") {
    assertEquals(WorkMode.Children.capabilities, WorkRuntime.workMode.copy(children = Access.Full))
    assertEquals(modeName(WorkMode.Children.capabilities), "work mode with children")
    val child = WorkRuntime.childrenMode.meet(WorkRuntime.childCeiling)
    assertEquals(
      child,
      Mode(Access.Read, Access.None, Access.None, Access.Full, Access.None, Access.Full, Access.Full)
    )
  }

  // ── The Open mode (CODE_HARNESS_DESIGN.md 5.4, choice 23) ──

  test("Work: openMode is childrenMode with Network^, and a child of the Open mode gets no network") {
    assertEquals(WorkMode.Open.capabilities, WorkRuntime.childrenMode.copy(network = Access.Full))
    assertEquals(modeName(WorkMode.Open.capabilities), "open mode")
    assertEquals(
      WorkRuntime.openMode.meet(WorkRuntime.childCeiling),
      WorkRuntime.childrenMode.meet(WorkRuntime.childCeiling)
    )
    assertEquals(WorkMode.values.map(_.key).toVector, Vector("work", "read-only", "children", "open"))
    // Only the Open mode reads the host list of the CLI: each other mode has no Network^.
    WorkMode.values.filterNot(_ == WorkMode.Open).foreach(m => assertEquals(m.capabilities.network, Access.None))
  }

  test(
    "Work: in the Open mode, a cell gets httpGet and httpDownload, both refuse this computer, and each outcome has the external mark"
  ) {
    val model = sessionModel(
      policy(
        "fetch",
        Some(
          """try println(httpGet("http://127.0.0.1:1/")) catch case e: Exception => println("FAKE-ERROR " + e.getMessage)
            |try println(httpDownload("http://127.0.0.1:1/a.png")) catch case e: Exception => println("FAKE-ERROR " + e.getMessage)""".stripMargin
        )
      ),
      policy("FAKE-DONE", None)
    )
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.internet, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, limits))
        val base    = WorkRuntime.config(place.root, "fake-model", limits, preset = WorkMode.Open)
        withHost(root, runtime) { host =>
          val handle = opened(host, id(1), Some(base))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("FAKE-DONE")))
          assert(
            outputs(
              handle
            ).exists(_.contains("FAKE-ERROR httpGet: the network of this session does not allow 127.0.0.1")),
            outputs(handle).toString
          )
          assert(
            outputs(handle).exists(_.contains("FAKE-ERROR httpDownload: the network of this session does not allow")),
            outputs(handle).toString
          )
          val text = promptOf(model, 0)
          assert(defines(text, "httpGet") && defines(text, "httpDownload"), text.take(3_000))
          // A backend that gives no network, as bubblewrap, keeps the words of a closed network (choice 23).
          if Backends.detect().forall(_.givesNetwork) then
            assert(text.contains("A command reaches each host of the internet at each port"), text.take(6_000))
          else assert(text.contains("A command has no network."), text.take(6_000))
          val logged = handle.read(-1)
          val calls  = logged.collect {
            case Logged(_, _, Entry.EffectStarted(effect, op, _)) if op == "httpGet" || op == "httpDownload" => effect
          }
          assertEquals(calls.size, 2, entries(handle).toString)
          val marks =
            logged.collect { case Logged(_, meta, Entry.EffectDone(id, _)) if calls.contains(id) => meta.taint }
          assertEquals(marks, Vector(Taint.External, Taint.External))
          assert(logged.forall {
            case Logged(_, meta, Entry.EffectDone(other, _)) if !calls.contains(other) => meta.taint == Taint.Trusted
            case Logged(_, meta, _: Entry.EffectStarted)                               => meta.taint == Taint.Trusted
            case _                                                                     => true
          })
        }
      }
    finally place.close()
  }

  // ── Images for a query (CODE_HARNESS_DESIGN.md 9, choice 24) ──

  test(
    "Work: a cell asks the model about an image of the folder and one in TMPDIR, and the journal holds only the paths"
  ) {
    sandboxed()
    val code = """val t = exec("cp chart.png \"$TMPDIR/t.png\" && printf %s \"$TMPDIR/t.png\"")
        |println("got: " + llmQueryImages("FAKE-WHAT-IS-IN-THE-CHART", Vector("chart.png", t)))""".stripMargin
    val next  = java.util.concurrent.atomic.AtomicInteger(0)
    val steps = Vector(policy("look", Some(code)), "FAKE-IMAGE-ANSWER", policy("FAKE-DONE", None))
    val model = RequestLm(
      text =>
        if isSummary(text) then Right(summaryReply(text))
        else steps.lift(next.getAndIncrement()).toRight("the script has no more replies"),
      images = true
    )
    val place = Place()
    try withRoot { root =>
        val picture = java.awt.image.BufferedImage(3, 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
        assert(javax.imageio.ImageIO.write(picture, "png", place.root.resolve("chart.png").toFile))
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, limits))
        val base    = WorkRuntime.config(place.root, "fake-model", limits)
        withHost(root, runtime) { host =>
          val handle = opened(host, id(1), Some(base))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("FAKE-DONE")))
          assert(outputs(handle).exists(_.contains("got: FAKE-IMAGE-ANSWER")), outputs(handle).toString)
          val sent = model.requests.asScala.toVector.filter(_.messages.exists(_.parts.nonEmpty)) match
            case Vector(one) => one
            case other       => fail(s"${other.size} image requests")
          val parts = sent.messages.flatMap(_.parts)
          assertEquals(parts.map(_.kind), Vector("text", "image_url", "image_url"))
          assertEquals(parts.head.payload, "FAKE-WHAT-IS-IN-THE-CHART")
          assert(parts.tail.forall(_.payload.startsWith("data:image/png;base64,")), parts.toString.take(500))
          val started = entries(handle).collect { case Entry.EffectStarted(_, "llmQueryImages", args) => args.print }
          assertEquals(started.size, 1)
          assert(started.head.contains("chart.png") && started.head.contains("t.png"), started.head)
          assert(!started.head.contains("base64"), started.head)
          // The model reads the call in the API reference, and the instructions say that the person sends only text.
          val text = promptOf(model, 0)
          assert(defines(text, "llmQueryImages"), text.take(3_000))
          assert(text.contains("The person can send you only text."), text.take(3_000))
        }
      }
    finally place.close()
  }

  test(
    "Work: in the mode with children, a cell runs a read-only child with rlm; the child reads the scope, cannot write, and its journal goes to the children folder"
  ) {
    val model = sessionModel(
      policy("delegate", Some("""println("got: " + rlm[String]("FAKE-CHILD-TASK"))""")),
      policy("try", Some("""write("b.txt", "FAKE-B")""")),
      policy("read", Some("""submit(read("a.txt").trim)""")),
      policy("FAKE-DONE", None)
    )
    withChildren(model) { (scope, root, handle) =>
      Files.writeString(scope.resolve("a.txt"), "FAKE-CONTENT\n"): Unit
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("FAKE-DONE")))
      assert(outputs(handle).exists(_.contains("got: FAKE-CONTENT")), outputs(handle).toString)
      assert(!Files.exists(scope.resolve("b.txt")))
      // The prompt of the session names rlm and rlmBatched.
      val text = promptOf(model, 0)
      assert(defines(text, "rlm") && defines(text, "rlmBatched"), text.take(3_000))
      val logged = childJournals(root) match
        case Vector(log) => log
        case other       => fail(s"the session has ${other.size} child journals")
      val child  = logged.map(_.entry)
      val config = child.collectFirst { case Entry.Activated(_, c) => c }.getOrElse(fail("no Activated"))
      // The default depth limit is 1, so the child is at the limit and has no Children^ (8.2).
      assertEquals(config.mode, WorkRuntime.childrenMode.meet(WorkRuntime.childCeiling).copy(children = Access.None))
      assertEquals(config.owner, Owner.Cell)
      assert(config.host.nonEmpty, config.toString)
      assert(child.exists {
        case Entry.Observed(_, CellOutcome.CompileError(_), _) => true
        case _                                                 => false
      })
      assert(child.exists {
        case Entry.TurnEnded(TurnOutcome.Submitted(value)) => value.print.contains("FAKE-CONTENT")
        case _                                             => false
      })
      // The task of the child links it to the rlm call of the session.
      val rlmCall = entries(handle).collectFirst { case Entry.EffectStarted(effect, "rlm", _) => effect }
      assert(rlmCall.nonEmpty, entries(handle).toString)
      assert(
        logged.exists {
          case Logged(_, meta, Entry.Input(_, _, _, _)) => meta.source == Source.Parent(id(1), rlmCall.get)
          case _                                        => false
        },
        logged.toString
      )
    }
  }

  test("Work: the steps of a child spend the shared calls of the budget of the turn, and the session keeps its own") {
    // 3 steps and 5 calls: the first step of the session spends 1 and keeps 3 (a chat has one more step), so the child
    // gets 1 shared call. Its second step finds no call, and the session still answers.
    val model = sessionModel(
      policy("delegate", Some("""println(rlm[String]("FAKE-CHILD-TASK"))""")),
      policy("wait", Some("""println("FAKE-WAIT")""")),
      policy("FAKE-ANSWERED", None)
    )
    val place = Place()
    try withRoot { root =>
        val env      = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val settings = limits.copy(modelCalls = 5)
        val runtime  = Models.withModel(model)(WorkRuntime.forWork(env, settings))
        val base     = WorkRuntime.config(place.root, "fake-model", settings, preset = WorkMode.Children)
        withHost(root, runtime) { host =>
          val handle = opened(host, id(1), Some(base))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("FAKE-ANSWERED")))
          assert(
            outputs(handle).exists(_.contains("the last 3 stay for the next steps of the session")),
            outputs(handle).toString
          )
        }
      }
    finally place.close()
  }

  // Before 2026-12-08, the journal of a child reached its file only at the end of the child, so a stop of the JVM
  // during a child lost it.
  test(
    "Work: the journal file of a child holds each entry of the child that committed while the child runs, and its whole journal at its end"
  ) {
    val release               = CountDownLatch(1)
    val held                  = CountDownLatch(1)
    def isChild(text: String) = text.contains("FAKE-CHILD-TASK") && !text.contains("rlm[String]")
    val model                 = RequestLm(
      text =>
        if isSummary(text) then Right(summaryReply(text))
        else if isChild(text) then Right(policy("give", Some("""submit("FAKE-CHILD-VALUE")""")))
        else if text.contains("FAKE-CHILD-VALUE") then Right(policy("FAKE-DONE", None))
        else Right(policy("delegate", Some("""println(rlm[String]("FAKE-CHILD-TASK"))"""))),
      text =>
        if isChild(text) then
          held.countDown()
          release.await(30, TimeUnit.SECONDS): Unit
        0L
    )
    try withChildren(model) { (_, root, handle) =>
        assertEquals(handle.send(message("m1")), Right(()))
        assert(held.await(30, TimeUnit.SECONDS), entries(handle).toString)
        // The child waits in its first policy call, so its file holds the entries before that call.
        val early = childJournals(root) match
          case Vector(log) => log
          case other       => fail(s"the session has ${other.size} child journals while the child runs")
        val kinds = early.map(_.entry)
        assert(
          kinds.exists {
            case Entry.Activated(_, _) => true
            case _                     => false
          },
          kinds.toString
        )
        assert(
          kinds.exists {
            case Entry.Input(_, _, _, _) => true
            case _                       => false
          },
          kinds.toString
        )
        assert(
          kinds.exists {
            case Entry.StepStarted(_) => true
            case _                    => false
          },
          kinds.toString
        )
        assert(
          !kinds.exists {
            case Entry.TurnEnded(_) => true
            case _                  => false
          },
          kinds.toString
        )
        release.countDown()
        assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
        assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("FAKE-DONE")))
        val whole = childJournals(root) match
          case Vector(log) => log
          case other       => fail(s"the session has ${other.size} child journals")
        assertEquals(whole.take(early.size), early)
        assertEquals(whole.map(_.seq), whole.map(_.seq).sorted.distinct)
        assert(
          whole.exists {
            case Logged(_, _, Entry.TurnEnded(TurnOutcome.Submitted(_))) => true
            case _                                                       => false
          },
          whole.toString
        )
      }
    finally release.countDown()
  }

  test("Work: a stop cuts the policy call of a child that ignores the interrupt, in time, and the REPL stays") {
    // The calls of the top session: 1 and 2 define x, 3 starts the child, 4 and 5 use x. The policy call of the child
    // waits for `release` and ignores the interrupt, as a model call that does not see the interrupt flag.
    val calls                 = java.util.concurrent.atomic.AtomicInteger(0)
    val release               = CountDownLatch(1)
    val held                  = CountDownLatch(1)
    def isChild(text: String) = text.contains("FAKE-CHILD-TASK") && !text.contains("rlm[String]")
    def hold(): Unit          =
      held.countDown()
      val end = System.nanoTime() + 30_000_000_000L
      while release.getCount > 0 && System.nanoTime() < end do
        try release.await(100, TimeUnit.MILLISECONDS): Unit
        catch case _: InterruptedException => ()
    val model = RequestLm(
      text =>
        if isSummary(text) then Right(summaryReply(text))
        else if isChild(text) then Right(policy("late", Some("""submit("late")""")))
        else
          Right(calls.get match
            case 1 => policy("define", Some("val x = 41"))
            case 2 => policy("defined", None)
            case 3 => policy("delegate", Some("""println(rlm[String]("FAKE-CHILD-TASK"))"""))
            case 4 => policy("use", Some("println(x + 1)"))
            case _ => policy("FAKE-USED", None))
      ,
      text =>
        if isSummary(text) then 0L
        else if isChild(text) then
          hold()
          0L
        else
          calls.incrementAndGet(): Unit
          0L
    )
    try withChildren(model) { (_, root, handle) =>
        assertEquals(handle.send(message("m1")), Right(()))
        assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
        assertEquals(handle.send(message("m2")), Right(()))
        assert(held.await(30, TimeUnit.SECONDS), entries(handle).toString)
        val start = System.nanoTime()
        assertEquals(handle.send(Command.Abort("FAKE-STOP")), Right(()))
        assert(eventually(20)(outcomes(handle).size == 2), entries(handle).toString)
        // Before the grace period of 5 s, so no fence: the activation and its REPL stay.
        assert((System.nanoTime() - start) / 1_000_000L < 4_000L, "the stop waited for the call of the child")
        assertEquals(outcomes(handle).last, TurnOutcome.Aborted)
        // The child ended, and its journal is in the children folder.
        assert(eventually(10)(childJournals(root).size == 1), root.toString)
        assertEquals(handle.send(message("m3")), Right(()))
        assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
        assert(outputs(handle).exists(_.contains("42")), outputs(handle).toString)
      }
    finally release.countDown()
  }

  test("Work: each turn gets a new budget of model calls") {
    val model = sessionModel(
      policy("one", Some("val a = 1")),
      policy("FAKE-FIRST", None),
      policy("two", Some("val b = 2")),
      policy("FAKE-SECOND", None)
    )
    work(model, settings = HarnessLimits(steps = 3, modelCalls = 2)) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1))
      assertEquals(handle.send(message("m2")), Right(()))
      assert(
        eventually(60)(outcomes(handle) ==
          Vector(TurnOutcome.Replied("FAKE-FIRST"), TurnOutcome.Replied("FAKE-SECOND"))),
        entries(handle).toString
      )
    }
  }

  // ── Approvals (5.5) ──

  test("Work: host execution is limited to the selected session and uses one exact approval per run") {
    val originalCommand = "printf x >> ../outside/host-exec.txt"
    val changedCommand  = "printf y >> ../outside/host-exec.txt"
    val original        = s"""println(hostExec("$originalCommand"))"""
    val changed         = s"""println(hostExec("$changedCommand"))"""
    val model           = sessionModel(
      policy("try without opt-in", Some(original)),
      policy("unavailable", None),
      policy("ask", Some(original)),
      policy("waiting", None),
      policy("try a different command", Some(changed)),
      policy("run the approved command", Some(original)),
      policy("try the same command again", Some(original)),
      policy("waiting again", None)
    )
    val place = Place()
    try withRoot { root =>
        val marker = place.outside.resolve("host-exec.txt")
        val env    = WorkEnv(place.home, HostList.empty, None, Secrets.none, root, hostExecSession = Some(id(1)))
        val base   = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
          .copy(guard = Guard.allowAll)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, limits))
        withHost(root, runtime) { host =>
          val other = opened(host, id(2), Some(base))
          assertEquals(other.send(message("other")), Right(()))
          assert(eventually(60)(outcomes(other).size == 1), entries(other).toString)
          assert(outputs(other).exists(_.contains("HostShell")), outputs(other).toString)
          assert(other.state.pending.isEmpty)
          assert(!model.requests.peek().messages.flatMap(_.text).mkString.contains("def hostExec"))

          val selected = opened(host, id(1), Some(base))
          assert(selected.state.config.hostExec)
          assertEquals(selected.send(message("selected")), Right(()))
          assert(eventually(60)(outcomes(selected).size == 1), entries(selected).toString)
          assert(!Files.exists(marker))
          val (rule, number) = selected.state.pendingNumbers.headOption.getOrElse(fail("no pending host command"))
          assertEquals(rule.op, GuardRule.HostExecOp)
          assert(rule.args.toString.contains(place.root.toString))
          val firstStatus = fieldOf(model, 3, "status")
          assert(
            firstStatus.linesIterator.exists(line =>
              line.contains(s"/allow $number once") && line.contains(originalCommand)
            ),
            firstStatus
          )
          assertEquals(
            selected.run(Command.Grant(RequestId("session-grant"), rule, GrantLifetime.Session)),
            Left(HostError.Rejected(Rejection.HostApproval))
          )
          val once = Command.GrantHost(RequestId("once"), number)
          assertEquals(host.runAs(selected.id, once, Source.Harness), Left(HostError.Rejected(Rejection.HostApproval)))
          assert(selected.run(once).isRight)
          assert(eventually(60)(outcomes(selected).size == 2), entries(selected).toString)
          assertEquals(Files.readString(marker), "x")
          assert(selected.state.grants.isEmpty)
          assert(selected.state.pending.contains(rule))
          val approvedStatus = fieldOf(model, 4, "status")
          assert(!approvedStatus.contains(s"/allow $number once"), approvedStatus)
          val pending      = selected.state.pendingNumbers
          val nextStatus   = fieldOf(model, 7, "status")
          val repeatNumber = pending(rule)
          val otherNumber  = pending.collectFirst { case (other, n) if other != rule => n }
            .getOrElse(fail("no pending request for the different command"))
          assert(
            nextStatus.linesIterator.exists(line =>
              line.contains(s"/allow $repeatNumber once") && line.contains(originalCommand)
            ),
            nextStatus
          )
          assert(
            nextStatus.linesIterator.exists(line =>
              line.contains(s"/allow $otherNumber once") && line.contains(changedCommand)
            ),
            nextStatus
          )
          assert(!nextStatus.contains(s"/allow $number once"), nextStatus)
          assertEquals(
            selected.run(Command.GrantHost(RequestId("stale"), number)),
            Left(HostError.Rejected(Rejection.HostApproval))
          )
          assertEquals(
            entries(selected).count {
              case Entry.EffectDone(_, EffectResult.NeedsApproval(r)) => r.op == GuardRule.HostExecOp
              case _                                                  => false
            },
            3
          )
          assert(model.requests.asScala.exists(_.messages.flatMap(_.text).mkString.contains("def hostExec")))
        }
        val disabled = Models.withModel(model)(WorkRuntime.forWork(env.copy(hostExecSession = None), limits))
        withHost(root, disabled) { host =>
          val resumed = opened(host, id(1), None)
          assert(!resumed.state.config.hostExec)
          assert(resumed.state.pending.isEmpty)
        }
      }
    finally place.close()
  }

  test("Work: an Ask call with no grant does not run, and pending holds its rule; after a Grant the new turn runs it") {
    val model = sessionModel(
      policy("write", Some("""write("b.txt", "FAKE-B")""")),
      policy("I need an approval to write b.txt.", None),
      policy("write", Some("""write("b.txt", "FAKE-B")""")),
      policy("FAKE-WRITTEN", None)
    )
    work(model, Some(ask("write"))) { (scope, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(!Files.exists(scope.resolve("b.txt")))
      val rule = handle.state.pending.headOption.getOrElse(fail("no pending call"))
      assert(entries(handle).exists {
        case Entry.EffectDone(_, EffectResult.NeedsApproval(r)) => r == rule
        case _                                                  => false
      })
      assertEquals(handle.send(Command.Grant(RequestId("g1"), rule, GrantLifetime.Once)), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      assertEquals(Files.readString(scope.resolve("b.txt")), "FAKE-B")
    }
  }

  test("Work: a catch of NeedsApproval in the cell does not hide the pending call") {
    val model = sessionModel(
      policy("try", Some("""try write("b.txt", "x") catch case e: NeedsApproval => println("caught")""")),
      policy("FAKE-TRIED", None)
    )
    work(model, Some(ask("write"))) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("caught")), outputs(handle).toString)
      assertEquals(handle.state.pending.size, 1)
    }
  }

  // ── Jobs and the hard stop (10.3) ──

  test(
    "Work: under the sandbox a job runs on after its cell, Abort during a cell stops no job, and " +
      "StopJobs(OfLastTurn) stops the job of that turn"
  ) {
    sandboxed()
    val model = sessionModel(
      policy("start", Some("""val j = spawn("sleep 331")""")),
      policy("look", Some("println(waitJob(j, 1))")),
      policy("wait", Some("waitJob(j, 60)")),
      policy("again", Some("println(waitJob(j, 10))")),
      policy("FAKE-WAITED", None)
    )
    work(model, settings = HarnessLimits(steps = 4)) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(
        eventually(60)(handle.state.position match
          case Position.InCell(2, _, _) => true
          case _                        => false),
        entries(handle).toString
      )
      assertEquals(handle.send(Command.Abort("FAKE-STOP")), Right(()))
      assert(eventually(20)(outcomes(handle) == Vector(TurnOutcome.Aborted)), entries(handle).toString)
      assert(running("sleep 331").nonEmpty, "Abort stopped the job")
      assertEquals(handle.send(Command.StopJobs(JobSelector.OfLastTurn, "FAKE-STOP-JOBS")), Right(()))
      assert(eventually(15)(running("sleep 331").isEmpty), "the job stays after StopJobs")
      assert(handle.state.jobs.values.forall(_.stopRequested))
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("Running")), outputs(handle).toString)
      assert(outputs(handle).exists(_.contains("Stopped")), outputs(handle).toString)
    }
  }

  test("Work: in a new host, waitJob of a job that ended in the earlier host gives its exit code, not Lost") {
    // In the live scenario store-reopen (2026-11-10), a job ended with the code 0, and after a reopen in a new host
    // waitJob gave Lost, because the journal kept no end of a job (10.3). Lost is for a job that ran when its host
    // ended. The job ends during the turn, so its end must be in the journal before the first host ends.
    sandboxed()
    val first = sessionModel(
      policy("start", Some("""val j = spawn("exit 3"); store("job", j); println("FAKE-FIRST " + waitJob(j, 30))""")),
      policy("FAKE-STARTED", None)
    )
    val again = sessionModel(
      policy("look", Some("""load[JobId]("job").foreach(j => println("FAKE-AFTER " + waitJob(j, 1)))""")),
      policy("FAKE-LOOKED", None)
    )
    val place = Place()
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", limits)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(config))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assert(outputs(handle).exists(_.contains("FAKE-FIRST Exited(3)")), outputs(handle).toString)
        }
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          assert(outputs(handle).exists(_.contains("FAKE-AFTER Exited(3)")), outputs(handle).toString)
        }
      }
    finally place.close()
  }

  test("Work: a cut preview gives the model a line read that still works after a reopen") {
    sandboxed()
    // The output has about 8,000 characters, so the law uses the preview of 4,000 characters that came before the
    // choice of 2026-12-08.
    val limits = this.limits.copy(maxObservation = 4_000)
    val place  = Place()
    try withRoot { root =>
        val output = (1 to 100).map { line =>
          val label = line match
            case 1   => "FIRST-LINE"
            case 35  => "OMITTED-LINE"
            case 100 => "LAST-LINE"
            case _   => ""
          s"$line $label ${"x" * 75}"
        }.mkString("\n")
        val file = place.root.resolve("output.txt")
        Files.writeString(file, "\n" + output + "\n"): Unit
        val first = sessionModel(
          policy("read", Some("""println(exec("cat output.txt"))""")),
          policy("done", None)
        )
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", limits)
        val read   = withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(config))
          assertEquals(handle.send(message("first")), Right(()))
          assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("done"))), entries(handle).toString)
          assert(outputs(handle).head.length <= 4_000)
          val observation = fieldOf(first, 1, "observation")
          assert(observation.contains("FIRST-LINE") && observation.contains("LAST-LINE"), observation)
          assert(!observation.contains("OMITTED-LINE"), observation)
          """println\(execOutput\(\d+, \d+, 20\)\)""".r.findFirstIn(observation)
            .getOrElse(fail("no command output read in the preview"))
        }
        Files.delete(file)
        val again = sessionModel(policy("read saved output", Some(read)), policy("done again", None))
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("again")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          assert(outputs(handle).last.contains("OMITTED-LINE"), outputs(handle).last)
          val calls = entries(handle).collect { case Entry.EffectStarted(_, op, _) => op }
          assertEquals(calls, Vector("exec", "execOutput"))
        }
      }
    finally place.close()
  }

  test("Work: each activation records the limits and the sandbox of its runtime, also after a reopen") {
    val model                                   = sessionModel(policy("FAKE-DONE", None))
    val place                                   = Place()
    def facts(handle: SessionHandle): HostFacts = handle.state.config.host.getOrElse(fail("the config has no facts"))
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", limits)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val first = facts(opened(host, id(1), Some(config)))
          assertEquals(first.limits.cellMillis, limits.cellTimeout.toMillis)
          assertEquals(first.limits.cellWallMillis, limits.cellWallTime.map(_.toMillis))
          assertEquals(first.limits.callsPerCell, limits.callsPerCell)
          assertEquals(first.limits.summaryCalls, limits.summaryCalls)
          assertEquals(first.limits.memoryChars, limits.budget)
          assertEquals(first.limits.unattendedTurns, Some(limits.unattendedTurns))
          assertEquals(first.sandbox.backend, Backends.detect().map(_.name))
          assertEquals(first.sandbox.secretNames, Vector(".env"))
          assert(first.sandbox.secretPaths.exists(_.endsWith("/.ssh")), first.sandbox.secretPaths.toString)
          assert(first.sandbox.env.contains("PATH"), first.sandbox.env.toString)
        }
        // The reopen takes the configuration of the journal, and the facts of the new runtime.
        val fewer = limits.copy(summaryCalls = 0, callsPerCell = 7)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, fewer))) { host =>
          val again = facts(opened(host, id(1), None))
          assertEquals((again.limits.summaryCalls, again.limits.callsPerCell), (0, 7))
        }
        // A restart with another limit of the unattended turns records it, and the kernel uses it (8.7).
        withHost(
          root,
          Models.withModel(model)(WorkRuntime.forWork(env, limits.copy(unattendedTurns = TurnLimit.NoLimit)))
        ) {
          host =>
            val again = opened(host, id(1), None)
            assertEquals(facts(again).limits.unattendedTurns, Some(TurnLimit.NoLimit))
            assertEquals(again.state.config.unattendedLimit, TurnLimit.NoLimit)
        }
      }
    finally place.close()
  }

  test("Work: the wall limit of a cell comes from the limits of the host, and it stops a command that runs (D1)") {
    sandboxed()
    val model = sessionModel(
      policy("sleep", Some("""println(exec("sleep 30; echo FAKE-LATE"))""")),
      policy("FAKE-DONE", None)
    )
    work(model, settings = limits.copy(cellWallTime = Some(2.seconds))) { (_, handle) =>
      val started = System.nanoTime()
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val seconds  = (System.nanoTime() - started) / 1e9
      val observed = entries(handle).collect { case Entry.Observed(output, outcome, _) => (outcome, output) }
      assert(observed.exists(_._1 == CellOutcome.TimedOut(2000L)), observed.toString)
      assert(!outputs(handle).exists(_.contains("FAKE-LATE")), outputs(handle).toString)
      assert(seconds < 20, s"the turn took $seconds s")
    }
  }

  test("Work: the limit of the guest API calls of a cell comes from the limits of the host") {
    val model = sessionModel(
      policy("loop", Some("""(1 to 5).foreach(_ => now()); println("FAKE-END")""")),
      policy("FAKE-DONE", None)
    )
    work(model, settings = limits.copy(callsPerCell = 3)) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("more than 3 guest API calls")), outputs(handle).toString)
    }
  }

  test("Work: a job with report = true sends a message with the source Harness at its end, and it starts a turn") {
    sandboxed()
    val model = sessionModel(
      policy("start", Some("""spawn("while [ ! -f go ]; do sleep 0.1; done", report = true)""")),
      policy("started", None),
      policy("FAKE-REPORTED", None)
    )
    work(model) { (scope, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("started"))), entries(handle).toString)
      Files.writeString(scope.resolve("go"), ""): Unit
      assert(
        eventually(60)(outcomes(handle) ==
          Vector(TurnOutcome.Replied("started"), TurnOutcome.Replied("FAKE-REPORTED"))),
        entries(handle).toString
      )
      assert(handle.read(-1).exists {
        case Logged(_, meta, Entry.Input(_, _, _, _)) => meta.source == Source.Harness
        case _                                        => false
      })
      // The model reads the message, so it gives the status of the job in words.
      val text = handle.read(-1).collectFirst {
        case Logged(_, meta, Entry.Input(_, text, _, _)) if meta.source == Source.Harness => text
      }.getOrElse(fail("no message of the job"))
      assert(text.contains("exited with the code 0") && !text.contains("Exited("), text)
    }
  }

  test("Work: a call of a job that the session does not have names the job as /jobs does, with no Scala value") {
    sandboxed()
    val model = sessionModel(policy("ask", Some("jobOutput(JobId(99, 0))")), policy("FAKE-DONE", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val failures = entries(handle).collect { case Entry.Observed(_, CellOutcome.Failed(exception), _) => exception }
      assert(failures.exists(_.contains("this session has no job 99.0")), failures.toString)
      assert(!failures.exists(_.contains("JobId(")), failures.toString)
    }
  }

  test("Work: the handle gives the draft of the policy while the model writes it, and none after the turn") {
    sandboxed()
    val reply   = policy("The file has 42 lines.", None)
    val reached = CountDownLatch(1)
    val hold    = CountDownLatch(1)
    // Before the chunk 16 of 4 characters, the reply is at "The file " of its text field (CLI_SCREEN.md, 13).
    val model = StreamLm(
      text => Right(if isSummary(text) then summaryReply(text) else reply),
      size = 4,
      gate = i =>
        if i == 16 then
          reached.countDown()
          hold.await(60, TimeUnit.SECONDS): Unit
    )
    work(model) { (_, handle) =>
      assertEquals(handle.draft, None)
      assertEquals(handle.send(message("m1")), Right(()))
      val draft =
        try
          assert(reached.await(60, TimeUnit.SECONDS), entries(handle).toString)
          handle.draft
        finally hold.countDown()
      assertEquals(draft.map(d => (d.thought, d.text)), Some(("a fake thought", "The file")))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(outcomes(handle), Vector(TurnOutcome.Replied("The file has 42 lines.")))
      assertEquals(handle.draft, None)
      assertEquals(model.streams.get, 1)
    }
  }

  test("Work: a stop during a call that streams ends the turn, and leaves no draft") {
    sandboxed()
    val reached = CountDownLatch(1)
    val model   = StreamLm(
      text => Right(if isSummary(text) then summaryReply(text) else policy("FAKE-LATE", None)),
      size = 4,
      gate = i =>
        if i == 16 then
          reached.countDown()
          // The thread of the call ignores the stop for a while, and then writes the rest of its draft.
          try Thread.sleep(2_000)
          catch case _: InterruptedException => Thread.sleep(2_000)
    )
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(reached.await(60, TimeUnit.SECONDS), entries(handle).toString)
      assert(handle.draft.nonEmpty)
      assertEquals(handle.send(Command.Abort("FAKE-STOP")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(outcomes(handle), Vector(TurnOutcome.Aborted))
      assertEquals(handle.draft, None)
      Thread.sleep(3_000)
      assertEquals(handle.draft, None)
    }
  }

  test("Work: stopJob in a cell commits JobsStopRequested(One(job))") {
    sandboxed()
    val model =
      sessionModel(policy("stop", Some("""val j = spawn("sleep 332"); stopJob(j)""")), policy("FAKE-STOPPED", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(entries(handle).exists {
        case Entry.JobsStopRequested(JobSelector.One(_), _) => true
        case _                                              => false
      })
      assert(eventually(15)(running("sleep 332").isEmpty), "the job stays after stopJob")
    }
  }

  // The kernel now refuses a stop of a job that has ended (live run of 2026-11-16). A cell that stops a job that has
  // just ended must not fail for that: the job is already where the cell wants it.
  test("Work: stopJob in a cell of a job that has ended does nothing, and the cell goes on") {
    sandboxed()
    val model = sessionModel(
      policy("start", Some("""val j = spawn("exit 0")""")),
      policy("FAKE-STARTED", None),
      policy("stop", Some("""stopJob(j); println("AFTER-STOP")""")),
      policy("FAKE-STOPPED", None)
    )
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      def ended =
        entries(handle).exists {
          case Entry.JobEnded(_, _) => true
          case _                    => false
        }
      assert(eventually(30)(ended), entries(handle).toString)
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      val observed = entries(handle).collect { case Entry.Observed(output, outcome, _) => (output, outcome) }
      assert(
        observed.lastOption.exists((output, outcome) => outcome == CellOutcome.Ok && output.contains("AFTER-STOP")),
        observed.toString
      )
    }
  }

  test("Work: jobStatus gives Running for a job that runs after its turn, and Stopped after StopJobs") {
    sandboxed()
    val model = sessionModel(policy("start", Some("""spawn("sleep 333")""")), policy("FAKE-STARTED", None))
    work(model) { (_, handle) =>
      assertEquals(handle.jobStatus, Map.empty)
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(handle.jobStatus.values.toVector, Vector(JobStatus.Running))
      assertEquals(handle.jobStatus.keySet, handle.state.jobs.keySet)
      assertEquals(handle.send(Command.StopJobs(JobSelector.All, "FAKE-STOP-JOBS")), Right(()))
      def stopped =
        handle.jobStatus.values.toVector match
          case Vector(JobStatus.Stopped) => true
          case _                         => false
      assert(eventually(15)(stopped), handle.jobStatus.toString)
      assert(eventually(15)(running("sleep 333").isEmpty), "the job stays after StopJobs")
    }
  }

  // ── The memory tree (7.1) ──

  test("Work: a work session has the memory tree, and a cell reads a part of its memory with zoom") {
    val model = sessionModel(policy("look", Some("""println(zoom("0.0"))""")), policy("FAKE-DONE", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1", "FAKE-FIRST-MESSAGE")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("FAKE-FIRST-MESSAGE")), outputs(handle).toString)
      assert(entries(handle).exists {
        case Entry.EffectStarted(_, "zoom", _) => true
        case _                                 => false
      })
    }
  }

  test("Work: a reopen reads the built lines, so it makes no compress call for a message of an earlier host") {
    val long  = "y" * 700
    val first = sessionModel(
      policy("one", Some(s"""println("FAKE-OUT-ONE $long")""")),
      policy("FAKE-ONE", None),
      policy("two", Some(s"""println("FAKE-OUT-TWO $long")""")),
      policy("FAKE-TWO", None)
    )
    val again = sessionModel(policy("FAKE-THREE", None))
    val place = Place()
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", noTail, strategy = StrategyName.MemoryTree)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(host, id(1), Some(config))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assertEquals(handle.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          // The builder of the first host makes the lines of the two cells in the background (7.2, choice 5).
          assert(
            eventually(60)(Vector("FAKE-OUT-ONE", "FAKE-OUT-TWO").forall(out =>
              summaryRequests(first).exists(_.contains(out))
            )),
            "the builder of the first host made no compress call"
          )
        }
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m3")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
        }
        assert(!summaryRequests(again).exists(r => r.contains("FAKE-OUT-ONE") || r.contains("FAKE-OUT-TWO")))
      }
    finally place.close()
  }

  test("Work: each turn has one DerivedRead before its first Acted, with the newest build number of the store") {
    val long  = "y" * 700
    val model = sessionModel(
      policy("one", Some(s"""println("FAKE-OUT-ONE $long")""")),
      policy("FAKE-ONE", None),
      policy("FAKE-TWO", None)
    )
    val place = Place()
    try withRoot { root =>
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(
            host,
            id(1),
            Some(WorkRuntime.config(place.root, "fake-model", noTail, strategy = StrategyName.MemoryTree))
          )
          checkReads(root, model, handle)
        }
      }
    finally place.close()
  }

  test(
    "Work: a StrategyChanged applies to the next turn of a live session, and the builder of the memory tree makes " +
      "summaries only while the session uses the tree"
  ) {
    // CODE_HARNESS_CONTEXT.md, 8.1, rule 9. A cell output of 700 characters gets a summary in the memory tree.
    val long  = "y" * 700
    val model = sessionModel(
      policy("one", Some(s"""println("FAKE-OUT-ONE $long")""")),
      policy("FAKE-ONE", None),
      policy("FAKE-TWO", None),
      policy("three", Some(s"""println("FAKE-OUT-THREE $long")""")),
      policy("FAKE-THREE", None),
      policy("FAKE-FOUR", None)
    )
    def summarized(mark: String): Boolean = summaryRequests(model).exists(_.contains(mark))
    val place                             = Place()
    try withRoot { root =>
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(
            host,
            id(1),
            Some(WorkRuntime.config(place.root, "fake-model", noTail, strategy = StrategyName.Window))
          )
          // The memory reads of each turn, in order.
          def reads: Vector[Vector[DerivationName]] =
            val log    = entries(handle)
            val starts = log.indices.filter(i => log(i) == Entry.TurnStarted) :+ log.size
            starts.zip(starts.drop(1)).map((start, end) =>
              log.slice(start, end).collect { case Entry.DerivedRead(derivation, _, _) => derivation }
            ).toVector
          def turn(request: String, count: Int): Unit =
            assertEquals(handle.send(message(request)), Right(()))
            assert(eventually(60)(outcomes(handle).size == count), entries(handle).toString)
          def change(name: StrategyName): Unit =
            assert(handle.run(Command.ChangeStrategy(name)).isRight)
            assertEquals(handle.state.config.strategy, name)
          turn("m1", 1)
          change(StrategyName.MemoryTree)
          turn("m2", 2)
          // The builder of the tree starts at the first turn with the tree, and it makes the summary of turn 1.
          assert(eventually(60)(summarized("FAKE-OUT-ONE")), summaryRequests(model).toString)
          change(StrategyName.Window)
          turn("m3", 3)
          // A short wait gives a builder that does not stop the time to make the summary of turn 3.
          Thread.sleep(500)
          assert(!summarized("FAKE-OUT-THREE"), summaryRequests(model).toString)
          change(StrategyName.MemoryTree)
          turn("m4", 4)
          assert(eventually(60)(summarized("FAKE-OUT-THREE")), summaryRequests(model).toString)
          val memory = Vector(DerivationName.Memory)
          assertEquals(reads, Vector(Vector.empty, memory, Vector.empty, memory))
          assertEquals(
            entries(handle).collect { case Entry.StrategyChanged(name) => name },
            Vector(StrategyName.MemoryTree, StrategyName.Window, StrategyName.MemoryTree)
          )
        }
        // A reopen keeps the strategy of the last change.
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, noTail))) { host =>
          assertEquals(opened(host, id(1), None).state.config.strategy, StrategyName.MemoryTree)
        }
      }
    finally place.close()
  }

  /** The checks of the law of `DerivedRead` for the session of `handle`, whose journals are in `root`. */
  private def checkReads(root: Path, model: RequestLm, handle: SessionHandle): Unit =
    assertEquals(handle.send(message("m1")), Right(()))
    assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
    // The builder makes the line of the cell output in the background, and stores it (7.2, choice 5).
    def newest =
      FileLines.readOnly(SessionFile.pathOf(root, id(1)), id(1)).map { lines =>
        try lines.newest
        finally lines.close()
      }
    assert(eventually(60)(newest == Right(1L)), s"the builder stored no line: $newest")
    assert(summaryRequests(model).exists(_.contains("FAKE-OUT-ONE")), summaryRequests(model).toString)
    assertEquals(handle.send(message("m2")), Right(()))
    assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
    val log    = entries(handle)
    val starts = log.indices.filter(i => log(i) == Entry.TurnStarted) :+ log.size
    val builds = starts.zip(starts.drop(1)).map { (start, end) =>
      val turn  = log.slice(start, end)
      val acted = turn.indexWhere {
        case Entry.Acted(_, _, _) => true
        case _                    => false
      }
      val reads = turn.zipWithIndex.collect { case (Entry.DerivedRead(derivation, build, _), at) =>
        (derivation, build, at)
      }
      assertEquals(reads.size, 1, turn.toString)
      assertEquals(reads.head._1, DerivationName.Memory)
      assert(reads.head._3 < acted, s"the DerivedRead comes after the first Acted: $turn")
      reads.head._2
    }
    // Turn 1 read no line. The builder stored the line of the cell before turn 2, so turn 2 read its build number.
    assertEquals(builds, Vector(0L, 1L))
    assertEquals(newest, Right(1L))

  // ── The builder of the memory tree (7.2, choices 4 to 6) ──

  /** A session model whose summary replies wait for `free`, and whose policy gets `steps` in order. Each line of a
    * summary reply goes to `lines`.
    */
  private def heldModel(free: CountDownLatch, lines: ConcurrentLinkedQueue[String], steps: Vector[String])(
      onPolicy: Int => Unit = _ => ()
  ): RequestLm =
    val next = java.util.concurrent.atomic.AtomicInteger(0)
    RequestLm { text =>
      if isSummary(text) then
        free.await(60, TimeUnit.SECONDS): Unit
        val reply = summaryReply(text)
        lines.add(reply.linesIterator.drop(1).next()): Unit
        Right(reply)
      else
        val n = next.getAndIncrement()
        onPolicy(n)
        steps.lift(n).toRight("the script has no more policy replies")
    }

  test("Work: a policy call does not wait for a summary call, so a turn ends while its summary waits") {
    val free  = CountDownLatch(1)
    val model = heldModel(free, ConcurrentLinkedQueue(), Vector(policy("FAKE-ONE", None), policy("FAKE-TWO", None)))()
    try work(model, settings = noTail) { (_, handle) =>
        assertEquals(handle.send(message("m1", "FAKE-LONG " + "y" * 700)), Right(()))
        assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
        assert(eventually(30)(summaryRequests(model).nonEmpty), "the builder made no summary call")
        // The summary still waits, and the next turn runs too.
        assertEquals(handle.send(message("m2")), Right(()))
        assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
        assertEquals(free.getCount, 1L)
      }
    finally free.countDown()
  }

  test("Work: the builder starts no summary call while a policy call waits for its reply") {
    // A long message of the person comes while the first policy call of the turn waits, so its summary becomes needed
    // during that call. The summary call starts only after the reply (7.2, choice 4).
    val asked = CountDownLatch(1)
    val held  = CountDownLatch(1)
    val next  = java.util.concurrent.atomic.AtomicInteger(0)
    val steps = Vector(policy("FAKE-ONE", None), policy("FAKE-TWO", None))
    val model = RequestLm { text =>
      if isSummary(text) then Right(summaryReply(text))
      else
        val n = next.getAndIncrement()
        if n == 0 then
          asked.countDown()
          held.await(60, TimeUnit.SECONDS): Unit
        steps.lift(n).toRight("the script has no more policy replies")
    }
    try work(model, settings = noTail) { (_, handle) =>
        assertEquals(handle.send(message("m1")), Right(()))
        assert(asked.await(60, TimeUnit.SECONDS), "the policy call did not start")
        assertEquals(handle.send(message("m2", "FAKE-LATE " + "y" * 700)), Right(()))
        Thread.sleep(700)
        assertEquals(summaryRequests(model), Vector.empty, "a summary call started while a policy call waited")
        held.countDown()
        assert(eventually(30)(summaryRequests(model).exists(_.contains("FAKE-LATE"))), "the builder made no call")
        assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      }
    finally held.countDown()
  }

  test("Work: the builder makes at most summaryCalls summary calls for each turn") {
    // With one call for each turn, the second long message of a turn gets its line in the next turn (choice 6).
    val model = sessionModel(
      policy("look", Some("""println("FAKE-OUT " + "y" * 700)""")),
      policy("FAKE-ONE", None),
      policy("FAKE-TWO", None)
    )
    work(model, settings = noTail.copy(summaryCalls = 1)) { (_, handle) =>
      assertEquals(handle.send(message("m1", "FAKE-LONG " + "y" * 700)), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assert(eventually(30)(summaryRequests(model).size == 1), summaryRequests(model).toString)
      Thread.sleep(500)
      assertEquals(summaryRequests(model).size, 1, "the builder made a second summary call in the same turn")
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(summaryRequests(model).size == 2), summaryRequests(model).toString)
    }
  }

  test("Work: the close of a session stops the summary calls of its builder, and the store keeps the ended lines") {
    val free  = CountDownLatch(1)
    val first = RequestLm { text =>
      if isSummary(text) then
        // The summary of the second message waits until the close cuts it.
        if text.contains("FAKE-SECOND") then free.await(60, TimeUnit.SECONDS): Unit
        Right(summaryReply(text))
      else Right(policy("FAKE-DONE", None))
    }
    val again              = sessionModel(policy("FAKE-THREE", None))
    val place              = Place()
    def newest(root: Path) =
      FileLines.readOnly(SessionFile.pathOf(root, id(1)), id(1)).map { lines =>
        try lines.newest
        finally lines.close()
      }
    try
      withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", noTail, strategy = StrategyName.MemoryTree)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(host, id(1), Some(config))
          assertEquals(handle.send(message("m1", "FAKE-FIRST " + "y" * 700)), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assert(eventually(30)(newest(root) == Right(1L)), s"the first line is not in the store: ${newest(root)}")
          assertEquals(handle.send(message("m2", "FAKE-SECOND " + "y" * 700)), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          assert(eventually(30)(summaryRequests(first).exists(_.contains("FAKE-SECOND"))), "no second summary call")
        }
        // The close cut the second summary call, and the store kept the first line only.
        assertEquals(newest(root), Right(1L))
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m3")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
          assert(eventually(30)(summaryRequests(again).exists(_.contains("FAKE-SECOND"))), "no new second summary")
        }
        assert(!summaryRequests(again).exists(_.contains("FAKE-FIRST")), summaryRequests(again).toString)
      }
    finally
      free.countDown()
      place.close()
  }

  test("Work: a prefix summary makes its calls in a builder, a turn does not wait for one, and a reopen reads them") {
    // The choice of 2026-12-08: a background builder makes the summary of the turns that leave the tail, and the
    // session file keeps it. Before, the summary call ran in the update of the turn, and the turn waited 13 to 22 s.
    val free                              = CountDownLatch(1)
    def isPrefix(text: String): Boolean   = text.contains(PrefixSummary.instructions)
    def prefixReply(text: String): String =
      s"[[ ## summary ## ]]\nFAKE-SUMMARY-${(text.hashCode & 0x7fffffff) % 100000}\n\n[[ ## completed ## ]]"
    def texts(lm: RequestLm): Vector[String] = lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
    val first                                = RequestLm { text =>
      if isPrefix(text) then
        // The first summary waits, so each turn after it starts while its summary is not ready.
        free.await(60, TimeUnit.SECONDS): Unit
        Right(prefixReply(text))
      else Right(policy("FAKE-DONE", None))
    }
    val again    = RequestLm(text => Right(if isPrefix(text) then prefixReply(text) else policy("FAKE-DONE", None)))
    val room     = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    val settings = limits.copy(contextTokens = (limits.budget + room + HarnessLimits.FixedChars + 4_000) / startRatio)
    val tail     = settings.tail(None, room, TokenEstimate.Start)
    val place    = Place()
    try
      withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", settings, strategy = StrategyName.PrefixSummary)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, settings))) { host =>
          val handle = opened(host, id(1), Some(config))
          (1 to 4).foreach { n =>
            assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + "y" * 2_500)), Right(()))
            assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
          }
          // Four turns ended while the first summary call waited.
          assertEquals(texts(first).count(isPrefix), 1)
          val moves = Tail.starts(Window.turnSizes(handle.read(-1), tail), tail).map(_.first).distinct.count(_ > 0)
          assert(moves >= 2, s"$moves moves")
          val waited = texts(first).filterNot(isPrefix).exists(_.contains("their summary is not ready"))
          assert(waited, texts(first).filterNot(isPrefix).mkString("\n---\n"))
          free.countDown()
          // The builder makes one call for each move of the tail, and the store keeps each summary.
          assert(eventually(30)(texts(first).count(isPrefix) == moves), texts(first).count(isPrefix).toString)
        }
        // The reopen reads the summaries in the session file, so it makes no call for them again.
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, settings))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m5")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 5), entries(handle).toString)
          val policyText = texts(again).filterNot(isPrefix).head
          assert(policyText.contains("FAKE-SUMMARY-"), policyText)
          assert(!policyText.contains("not ready"), policyText)
          val before = texts(first).filter(isPrefix).toSet
          assert(texts(again).filter(isPrefix).forall(!before.contains(_)), "a summary call ran again after the reopen")
        }
      }
    finally
      free.countDown()
      place.close()
  }

  test("Work: a reopen starts from the estimate of the tokens of the activation before, so it finds its summaries") {
    // Finding 1 of the review of 2026-12-09. Each activation started its estimate at the start value, and the
    // activation before had pinned about 3.9. So the tail of the reopen had another limit, and Tail.starts gave other
    // moves. No key of the store matched: the first turn showed "their summary is not ready", and the builder made the
    // whole chain again. The fake model reports one prompt token for each 3.5 characters of a policy request. So the
    // estimate pins at about 3.5 at the end of turn 1, below the start value TokenEstimate.Start (4).
    def isPrefix(text: String): Boolean           = text.contains(PrefixSummary.instructions)
    def texts(lm     : RequestLm): Vector[String] = lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
    // A model that keeps each summary request with its summary, in the order of the calls.
    def model(made: ConcurrentLinkedQueue[(String, String)]): RequestLm =
      def reply(text: String): Either[String, String] =
        if isPrefix(text) then
          val summary = s"FAKE-SUMMARY-${(text.hashCode & 0x7fffffff) % 100000}"
          made.add(text -> summary): Unit
          Right(s"[[ ## summary ## ]]\n$summary\n\n[[ ## completed ## ]]")
        else Right(policy("FAKE-DONE", None))
      RequestLm(
        reply,
        usage = text =>
          Option.when(!isPrefix(text))(
            dspy4s.core.contracts.LmUsage(promptTokens = text.length * 2L / 7L, completionTokens = 1)
          )
      )
    val (madeFirst, madeAgain) = (ConcurrentLinkedQueue[(String, String)](), ConcurrentLinkedQueue[(String, String)]())
    val (first, again)         = (model(madeFirst), model(madeAgain))
    val room                   = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    // At 3.5 characters for each token, the estimate gives a tail of 9,000 characters: one and a half long turns. At
    // the start value (4), the tail has one seventh of the rest of a request more (HarnessLimits.tail). So it holds
    // more turns.
    val rest     = limits.budget + room + HarnessLimits.FixedChars
    val settings = limits.copy(contextTokens = (rest + 9_000) * 2 / 7)
    val start    = settings.tail(None, room, TokenEstimate.Start)
    // The tail of the value that the end of turn 1 stores in the session file.
    def pinned(root: Path): TailLimit =
      val stored = FileEstimates.open(SessionFile.pathOf(root, id(1)), id(1)).fold(e => fail(e), identity)
      val value  =
        try stored.get("fake-model").getOrElse(fail("no stored estimate"))
        finally stored.close()
      assert(math.abs(value.charsPerToken - 3.5) < 0.01, s"the stored estimate: $value")
      settings.tail(None, room, value.charsPerToken)
    def moves(journal: Vector[Logged], tail: TailLimit): Vector[Int] =
      Tail.starts(Window.turnSizes(journal, tail), tail).map(_.first).distinct.filter(_ > 0)
    val place = Place()
    try withRoot { root =>
        val env           = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config        = WorkRuntime.config(place.root, "fake-model", settings, strategy = StrategyName.PrefixSummary)
        val (chain, last) = withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, settings))) { host =>
          val handle = opened(host, id(1), Some(config))
          (1 to 6).foreach { n =>
            assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + "y" * 6_000)), Right(()))
            assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
          }
          val journal       = handle.read(-1)
          val (kept, other) = (moves(journal, pinned(root)), moves(journal, start))
          // The chains of the two values differ from their first move. So after a reopen at the start value, the turns
          // after the stored chain would wait for new summaries.
          assert(kept.nonEmpty && other.nonEmpty && kept.head != other.head, s"$kept and $other")
          // The builder makes the chain of the pinned value. The request of its last move holds the message of the last
          // turn that left the tail.
          val newest = s"FAKE-LONG-${kept.last} "
          assert(
            eventually(30)(madeFirst.asScala.exists(_._1.contains(newest))),
            s"${madeFirst.size} summary calls for the moves $kept"
          )
          val summary = madeFirst.asScala.collectFirst { case (request, made) if request.contains(newest) => made }
          (kept, summary.getOrElse(fail(s"no summary call for the move ${kept.last}")))
        }
        // The reopen reads the summaries of the session file, so its first turn shows the last one, and it makes no
        // summary call.
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, settings))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m7")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 7), entries(handle).toString)
          val policyText = texts(again).filterNot(isPrefix).headOption.getOrElse("")
          // The last memory marker of the request starts the field memory: the system message names the field too.
          val memory = policyText.drop(policyText.lastIndexOf("[[ ## memory ## ]]").max(0)).take(2_000)
          assert(
            policyText.contains(last) && !policyText.contains("not ready"),
            s"the first policy request after the reopen does not show the stored summary $last. Its memory:\n$memory"
          )
          // The turn after the reopen moves no start of the tail, so no summary call is necessary.
          assertEquals(moves(handle.read(-1), pinned(root)), chain)
          assertEquals(madeAgain.asScala.toVector.map(_._2), Vector.empty, "the summary calls after the reopen")
        }
      }
    finally place.close()
  }

  test("Work: after a turn that changes the estimate of the tokens, the builder builds the summary of the next turn") {
    // The live check of 2026-12-09: the turn pinned the new estimate at its first step, but the builder built after the
    // end of the turn before, with the old estimate. So the tail of the builder was not the tail of the turn, the
    // moves differed, and each turn showed "their summary is not ready". The estimate now applies at the end of a turn.
    def isPrefix(text: String): Boolean   = text.contains(PrefixSummary.instructions)
    def prefixReply(text: String): String =
      s"[[ ## summary ## ]]\nFAKE-SUMMARY-${(text.hashCode & 0x7fffffff) % 100000}\n\n[[ ## completed ## ]]"
    def texts(lm: RequestLm): Vector[String] = lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
    // The model reports no usage until the message FAKE-SWITCH. From then on it reports one token for each character,
    // so the estimate gets 1 character for each token, and the tail gets no room.
    val model = RequestLm(
      text => Right(if isPrefix(text) then prefixReply(text) else policy("FAKE-DONE", None)),
      usage = text =>
        Option.when(!isPrefix(text) && text.contains("FAKE-SWITCH"))(
          dspy4s.core.contracts.LmUsage(promptTokens = text.length.toLong, completionTokens = 1)
        )
    )
    val room                                                         = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    val settings                                                     = limits.copy(contextTokens = (limits.budget + room + HarnessLimits.FixedChars + 4_000) / startRatio)
    val before                                                       = settings.tail(None, room, TokenEstimate.Start)
    val after                                                        = settings.tail(None, room, TokenEstimate.Min)
    def moves(journal: Vector[Logged], tail: TailLimit): Vector[Int] =
      Tail.starts(Window.turnSizes(journal, tail), tail).map(_.first).distinct.filter(_ > 0)
    work(model, settings = settings, strategy = StrategyName.PrefixSummary) { (_, handle) =>
      (1 to 6).foreach { n =>
        val switch = if n == 6 then "FAKE-SWITCH " else ""
        assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n $switch" + "y" * 1_000)), Right(()))
        assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
      }
      val journal     = handle.read(-1)
      val (old, next) = (moves(journal, before), moves(journal, after))
      // The chains of the two estimates differ from their first move. The builder keeps the stored chain of the old
      // estimate, and adds the moves of the new estimate after it (the review of 2026-12-09, finding 3).
      assert(old.nonEmpty && next.nonEmpty && old.head != next.head, s"$old and $next")
      // The builder makes the last move of the new estimate before the next turn starts. Its request holds the message
      // of the last turn that left the tail. No move of the old estimate holds that turn.
      val newest = s"FAKE-LONG-${next.last} "
      assert(
        eventually(30)(texts(model).filter(isPrefix).exists(_.contains(newest))),
        s"${texts(model).count(isPrefix)} summary calls; no call for the move ${next.last} of $next"
      )
      val calls = texts(model).size
      assertEquals(handle.send(message("m7")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 7), entries(handle).toString)
      val policyText = texts(model).drop(calls).filterNot(isPrefix).head
      assert(policyText.contains("FAKE-SUMMARY-"), policyText)
      assert(!policyText.contains("not ready"), policyText)
    }
  }

  test(
    "Work: after a change of the tail limit, a turn keeps the stored summaries, and the builder calls only after them"
  ) {
    // Finding 3 of the review of 2026-12-09. Each update walked the moves of the tail from the first turn with the limit
    // of now, and the key of each move holds the summary before it. So after a change of the limit, no key of the store
    // matched: the memory said that the whole prefix was not ready, and the builder summarized it again. Here the
    // estimate changes the limit: the model reports no usage until the message FAKE-SWITCH, and from then on one token
    // for each character, so the end of that turn pins the estimate at TokenEstimate.Min, and the tail gets no room.
    def isPrefix(text: String): Boolean   = text.contains(PrefixSummary.instructions)
    def prefixReply(text: String): String =
      s"[[ ## summary ## ]]\nFAKE-SUMMARY-${(text.hashCode & 0x7fffffff) % 100000}\n\n[[ ## completed ## ]]"
    def texts(lm: RequestLm): Vector[String] = lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
    val model                                = RequestLm(
      text => Right(if isPrefix(text) then prefixReply(text) else policy("FAKE-DONE", None)),
      usage = text =>
        Option.when(!isPrefix(text) && text.contains("FAKE-SWITCH"))(
          dspy4s.core.contracts.LmUsage(promptTokens = text.length.toLong, completionTokens = 1)
        )
    )
    val room                                                         = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    val settings                                                     = limits.copy(contextTokens = (limits.budget + room + HarnessLimits.FixedChars + 4_000) / startRatio)
    val before                                                       = settings.tail(None, room, TokenEstimate.Start)
    val after                                                        = settings.tail(None, room, TokenEstimate.Min)
    def moves(journal: Vector[Logged], tail: TailLimit): Vector[Int] =
      Tail.starts(Window.turnSizes(journal, tail), tail).map(_.first).distinct.filter(_ > 0)
    val Waiting = """The messages 0\.(\d+) to 0\.(\d+) left, and their summary is not ready""".r
    work(model, settings = settings, strategy = StrategyName.PrefixSummary) { (_, handle) =>
      (1 to 7).foreach { n =>
        assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + "y" * 1_000)), Right(()))
        assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
      }
      // The builder makes the chain of the start value, and the session file keeps each summary of it.
      val stored = moves(handle.read(-1), before)
      assert(stored.size >= 2, s"the tail of the start value moved at $stored")
      assert(
        eventually(30)(texts(model).count(isPrefix) == stored.size),
        s"${texts(model).count(isPrefix)} summary calls for the moves $stored"
      )
      val made = texts(model).count(isPrefix)
      // The first message of the log after the turns of the stored chain.
      val end = PrefixSummary.span(dspy4s.harness.MemoryLog.messages(handle.read(-1)), 0, stored.last)._2
      assertEquals(handle.send(message("m8", "FAKE-LONG-8 FAKE-SWITCH " + "y" * 1_000)), Right(()))
      assert(eventually(60)(outcomes(handle).size == 8), entries(handle).toString)
      // The chain of the new limit differs from its first move, so a walk from the first turn finds no stored key.
      val next = moves(handle.read(-1), after)
      assert(next.nonEmpty && next.head != stored.head, s"$stored and $next")
      // The builder summarizes the turns after the stored chain with the new limit.
      assert(eventually(30)(texts(model).count(isPrefix) > made), "no summary call after the change of the limit")
      val calls = texts(model).size
      assertEquals(handle.send(message("m9")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 9), entries(handle).toString)
      // No summary call after the change reads a turn of the stored chain again.
      val again = texts(model).filter(isPrefix).drop(made)
        .flatMap(text => (1 to stored.last).filter(n => text.contains(s"FAKE-LONG-$n ")))
      assertEquals(
        again.distinct,
        Vector.empty,
        s"the turns of the stored chain (the moves $stored) in the summary calls after the change of the limit"
      )
      // The first policy request of the next turn shows a summary, and no turn of the stored chain waits for one.
      val policyText = texts(model).drop(calls).filterNot(isPrefix).head
      assert(policyText.contains("FAKE-SUMMARY-"), policyText)
      val waiting = Waiting.findAllMatchIn(policyText).map(_.group(1).toLong).toVector
      assert(
        waiting.forall(_ >= end),
        s"the messages from 0.${waiting.mkString(" and 0.")} wait for a summary, and the stored chain ends before 0.$end"
      )
    }
  }

  test(
    "Work: after an overflow error, the step calls the policy again one time with a smaller tail, and no cell runs"
  ) {
    // CODE_HARNESS_CONTEXT.md, 8.1, rule 8. The error gives counts that agree with the request: one token for each 4
    // characters. So the estimate learns a window of 1,000 tokens and about 4 characters for each token. Then the
    // window strategy has no tail, and the turn before shows its short form.
    val head                                              = "This model's maximum context length is 1000 tokens."
    def overflow(text: String): String                    = s"$head However, your messages resulted in ${text.length / 4} tokens."
    val next                                              = java.util.concurrent.atomic.AtomicInteger(0)
    val replies: Vector[String => Either[String, String]] = Vector(
      _ => Right(policy("look", Some("""println("FAKE-OUT-" + "y" * 3000)"""))),
      _ => Right(policy("FAKE-ONE", None)),
      text => Left(overflow(text)),
      _ => Right(policy("FAKE-TWO", None))
    )
    // The provider gives the overflow as a typed error (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
    val model = RequestLm(
      text =>
        replies.lift(next.getAndIncrement()).fold[Either[
          String,
          String
        ]](Left("the script has no more replies"))(_(text)),
      failure = message =>
        if message.startsWith(head) then ContextWindowExceededError(message) else RuntimeError("request", message)
    )
    // At the start value of 4 characters for each token, the 40,000 tokens leave a tail of 66,000 characters
    // (HarnessLimits.tail).
    work(model, settings = limits.copy(contextTokens = 40_000), strategy = StrategyName.Window) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      assertEquals(outcomes(handle).last, TurnOutcome.Replied("FAKE-TWO"))
      val texts = model.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
      assertEquals(texts.size, 4)
      val full = "y" * 3000
      assert(texts(2).contains(full), "the first call of turn 2 had no tail")
      assert(!texts(3).contains(full), "the call after the overflow had the same tail")
      assert(texts(3).contains("FAKE-ONE"), texts(3))
      // The cell of turn 1 ran once, and the step of turn 2 ran no cell.
      assertEquals(outputs(handle).size, 1)
    }
  }

  test(
    "Work: after an overflow error with counts, no later turn sends a request that the window of the error refuses"
  ) {
    // Finding 4 of the review of 2026-12-09. The overflow set a smaller estimate, but the call again recorded the real
    // value of its usage, and the pin at the end of the turn put that value back. The window of the model is not known,
    // so the next turn got the old tail, the provider refused its request again, and the step spent one more call.
    def isPrefix(text: String): Boolean = text.contains(PrefixSummary.instructions)
    // The fake model counts 8 characters as one token, so the estimate pins at its upper bound, TokenEstimate.Max.
    def tokens(text: String): Long = text.length / 8L
    val filler                     = "y" * 5_000
    // The window of the fake model, which the harness does not know: the tokens of its first policy request, and of
    // one and a half long messages more. So a request with one ended turn in full fits, and a request with two does not.
    val window                                      = java.util.concurrent.atomic.AtomicLong(0L)
    val refused                                     = ConcurrentLinkedQueue[String]()
    def reply(text: String): Either[String, String] =
      if isPrefix(text) then Right("[[ ## summary ## ]]\nFAKE-SUMMARY\n\n[[ ## completed ## ]]")
      else
        window.compareAndSet(0L, tokens(text) + filler.length * 3 / 2 / 8): Unit
        if tokens(text) <= window.get then Right(policy("FAKE-DONE", None))
        else
          refused.add(text): Unit
          Left(
            s"This model's maximum context length is ${window.get} tokens. However, you requested ${tokens(text)} " +
              "tokens."
          )
    val model = RequestLm(
      reply,
      usage = text =>
        Option.when(!isPrefix(text))(dspy4s.core.contracts.LmUsage(promptTokens = tokens(text), completionTokens = 1)),
      failure = message => ContextWindowExceededError(message)
    )
    val room = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    // At the upper bound of the estimate, the tail holds three long turns, and not four.
    val settings =
      limits.copy(contextTokens = (limits.budget + room + HarnessLimits.FixedChars + 18_000) / TokenEstimate.Max.toInt)
    work(model, settings = settings, strategy = StrategyName.PrefixSummary) { (_, handle) =>
      (1 to 4).foreach { n =>
        assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + filler)), Right(()))
        assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
      }
      // Each turn ends with its reply, because the call of the step again fits the window.
      assertEquals(outcomes(handle), Vector.fill(4)(TurnOutcome.Replied("FAKE-DONE")))
      // The first request of turn 3 holds turns 1 and 2 in full, and the provider refuses it.
      val first = Option(refused.peek()).getOrElse("")
      assert(
        Vector("FAKE-LONG-1 ", "FAKE-LONG-2 ", "FAKE-LONG-3 ").forall(first.contains),
        s"the first refused request is not the first request of turn 3: ${first.take(2_000)}"
      )
      // The window of the error applies to each later request, so the provider refuses no other request.
      assertEquals(refused.size, 1, "the number of the requests that the window of the model refused")
    }
  }

  // The live check of 2026-12-09, gap A (CODE_HARNESS_CONTEXT.md, 8.1, rule 1).

  test("Work: after one turn, the session file keeps about 4 characters of the messages of a request for each token") {
    // The fake model counts one prompt token for each 4 characters of the messages of its request, and it streams, as
    // the model of a work session does (CLI_SCREEN.md, 13). The estimate counted only the instructions and the input
    // texts of the policy signature, so the end of the turn stored a ratio far below the ratio of the provider.
    val model = CountingLm(policy("FAKE-DONE", None), charsPerToken = 4L)
    val place = Place()
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(config))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
        }
        assertEquals((model.calls.get, model.streams.get), (0, 1))
        val stored = FileEstimates.open(SessionFile.pathOf(root, id(1)), id(1)).fold(e => fail(e), identity)
        val ratio  =
          try stored.get("fake-model").map(_.ratioChars)
          finally stored.close()
        assert(ratio.exists(r => math.abs(r - 4.0) < 0.05), s"the stored ratio after one turn: $ratio")
      }
    finally place.close()
  }

  test("Work: the fixed parts of a policy request of a work session take at most HarnessLimits.FixedChars") {
    // With the ratio of the whole request, the tail takes the tokens of a request times the characters for each token,
    // minus the projection (`budget`), the room of the field memory and HarnessLimits.FixedChars. So FixedChars must
    // hold each other part of a request: the system message with the instructions, the task and the API reference,
    // and the markers of the fields. The live system message of 2026-12-09 had 33,164 characters. The law measures a
    // session of the person with no goal in each mode of the client, with no project files, and with AGENTS.md and a
    // README of more than ProjectFiles.MaxChars characters each, so the task holds the most text of its files.
    val long     = (1 to 400).map(i => s"Line $i of a long fake file for the task of the session.").mkString("\n")
    val measured =
      for
        preset <- WorkMode.values.toVector
        files  <- Vector(false, true)
      yield
        RuntimeEnvironment.resetForTests()
        val model = RequestLm(_ => Right(policy("FAKE-DONE", None)))
        val place = Place()
        try
          if files then
            Files.writeString(place.root.resolve(ProjectFiles.Agents), long): Unit
            Files.writeString(place.root.resolve("README.md"), long): Unit
          withRoot { root =>
            val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
            val config = WorkRuntime.config(place.root, "fake-model", limits, preset = preset)
            var fixed  = Option.empty[(Long, Long)]
            withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
              val handle = opened(host, id(1), Some(config))
              assertEquals(handle.send(message("m1")), Right(()))
              assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
              val request    = model.requests.asScala.headOption.getOrElse(fail("no request"))
              val projection = handle.memoryUse.map(_.chars).getOrElse(fail("no size of the projection"))
              val system     = request.messages.filter(_.role == dspy4s.lm.contracts.MessageRole.System)
                .flatMap(_.text).map(_.length.toLong).sum
              fixed = Some((CountingLm.chars(request) - projection, system))
            }
            val (chars, system) = fixed.getOrElse(fail("no request"))
            (s"${preset.key}, ${if files then "two long project files" else "no project files"}", chars, system)
          }
        finally place.close()
    val text = measured.map((name, chars, system) => s"$name: $chars characters, of which the system message $system")
    assert(
      measured.forall((_, chars, _) => chars <= HarnessLimits.FixedChars),
      s"FixedChars is ${HarnessLimits.FixedChars}, and the fixed parts of the requests are:\n${text.mkString("\n")}\n" +
        s"Two project files after the cut have ${2 * ProjectFiles.cut(long).length} characters."
    )
  }

  test("Work: the first turn counts 4 characters for each token in a new session, a reopen and after a model change") {
    // The decision of 2026-12-10, "Start at 4, learn ratio" (CODE_HARNESS_CONTEXT.md, 8.1, rule 1). A model with no
    // stored value starts at 4 characters for each token. The fake model gives no usage, so no turn stores a value,
    // and the reopen has no stored value.
    val model = RequestLm(_ => Right(policy("FAKE-DONE", None)))
    // The window strategy takes the budget of the open turn and its tail (`Window.withTail`).
    val start = limits.budget + limits.tail(None, 0, 4.0).chars
    val other = ModelChoice("fake-other", Map.empty)
    val place = Place()
    try withRoot { root =>
        val env                                              = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config                                           = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
        def turn(handle: SessionHandle, n: Int): Option[Int] =
          assertEquals(handle.send(message(s"m$n", "a fake message")), Right(()))
          assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
          handle.memoryUse.map(_.budget)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          assertEquals(turn(opened(host, id(1), Some(config)), 1), Some(start), "the first turn of a new session")
        }
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(turn(handle, 2), Some(start), "the first turn after a reopen with no stored value")
          assert(handle.run(Command.ChangeModel(other)).isRight)
          assertEquals(turn(handle, 3), Some(start), "the first turn after a model change")
        }
      }
    finally place.close()
  }

  test("Work: each policy call with a usage writes a Counted, and the session file keeps the counts of its pieces") {
    // CODE_HARNESS_CONTEXT.md, 8.5, layer 1 and invariant I5. The fake model counts one prompt token for each 3
    // characters of the text of its request. The first call has no counts. The pin at the end of turn 1 stores the
    // counts of its pieces and its system piece, so the call of turn 2 gets most of its estimate from the counts. A
    // reopen reads the counts from the session file.
    val model = RequestLm(
      _ => Right(policy("FAKE-DONE", None)),
      usage = text => Some(dspy4s.core.contracts.LmUsage(promptTokens = text.length / 3L, completionTokens = 1))
    )
    val place = Place()
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(config))
          (1 to 2).foreach { n =>
            assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + "y" * 2_500)), Right(()))
            assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
          }
          val counts = entries(handle).collect { case Entry.Counted(c) => c }
          assertEquals(counts.size, 2, entries(handle).toString)
          assertEquals(counts.map(_.model).distinct, Vector("fake-model"))
          assertEquals(counts.head.known, 0L)
          assert(counts(1).known > counts(1).estimate / 2, counts.toString)
          assert(math.abs(counts(1).estimate - counts(1).tokens) <= counts(1).tokens / 50, counts.toString)
        }
        val stored = FileEstimates.open(SessionFile.pathOf(root, id(1)), id(1)).fold(e => fail(e), identity)
        val value  =
          try stored.get("fake-model").getOrElse(fail("no stored estimate"))
          finally stored.close()
        assert(value.pieces.size >= 2 && value.systemCount.nonEmpty, value.toString)
      }
    finally place.close()
  }

  test("Work: each model keeps its own estimate and window, and a reopen reads the stored values of each model") {
    // The review of 2026-12-09, findings 1 and 4. The estimate of the tokens and the window of an overflow error belong
    // to the model of the call, and the session file keeps them. So a ModelChanged gets the values of the new model,
    // and a reopen gets the values of the activation before. The fake model counts one token for each character, so
    // each pinned value is the lower bound TokenEstimate.Min, below the start value. The first request with
    // FAKE-OVERFLOW gets an overflow error whose counts agree with the request, with a window of 2,000 tokens.
    val overflowed                                  = java.util.concurrent.atomic.AtomicBoolean(false)
    def reply(text: String): Either[String, String] =
      if text.contains("FAKE-OVERFLOW") && overflowed.compareAndSet(false, true) then
        Left(CountingLm.refusal(2_000L, text.length.toLong))
      else Right(policy("FAKE-DONE", None))
    def model(): RequestLm =
      RequestLm(
        reply,
        usage = text => Some(dspy4s.core.contracts.LmUsage(promptTokens = text.length.toLong, completionTokens = 1)),
        failure = message => ContextWindowExceededError(message)
      )
    val (first, again) = (model(), model())
    // The window strategy takes the budget of the open turn and its tail (`Window.withTail`).
    def budget(window: Option[Long], charsPerToken: Double): Int =
      limits.budget + limits.tail(window, 0, charsPerToken).chars
    val start   = budget(None, TokenEstimate.Start)
    val pinned  = budget(None, TokenEstimate.Min)
    val learned = budget(Some(2_000L), TokenEstimate.Min)
    assertEquals(Set(start, pinned, learned).size, 3, s"$start, $pinned and $learned")
    val other = ModelChoice("fake-other", Map.empty)
    val place = Place()
    try withRoot { root =>
        val env    = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val config = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
        // The budget of the last projection of the turn `n`.
        def turn(handle: SessionHandle, n: Int, text: String): Option[Int] =
          assertEquals(handle.send(message(s"m$n", text)), Right(()))
          assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
          handle.memoryUse.map(_.budget)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(config))
          assertEquals(turn(handle, 1, "a fake message"), Some(start))
          // The request of turn 2 has the pinned value and gets the error. The window of the error leaves no tail.
          // But the short turn 1 is the turn before, and the window strategy shows it in each case. So the request
          // cannot get smaller: the step makes no call again (finding 5).
          assertEquals(turn(handle, 2, "FAKE-OVERFLOW"), Some(pinned))
          val refused = first.requests.asScala.toVector.lift(1).fold(fail("no request of turn 2"))(StreamLm.textOf)
          assertEquals(
            outcomes(handle).last,
            TurnOutcome.Failed(
              s"${CountingLm.refusal(2_000L, refused.length.toLong)} " +
                s"(The harness made no call again: ${HarnessEffects.NotSmaller}.)"
            )
          )
          // The next turn of fake-model has the window of the error.
          assertEquals(turn(handle, 3, "a fake message"), Some(learned))
          // Another model starts at the start value with no window: the values of fake-model do not apply.
          assert(handle.run(Command.ChangeModel(other)).isRight)
          assertEquals(turn(handle, 4, "a fake message"), Some(start))
        }
        // The pin of turn 4 stored the value of fake-other: the ratio Min, and the counts of the pieces of its request
        // (CODE_HARNESS_CONTEXT.md, 8.5). The count of the system message also has its part of the tokens of the
        // separators of the fake text, so the limit of the tail is a few tokens below the limit of the ratio alone.
        val stored = FileEstimates.open(SessionFile.pathOf(root, id(1)), id(1)).fold(e => fail(e), identity)
        val other4 =
          try stored.get("fake-other").getOrElse(fail("no stored estimate of fake-other"))
          finally stored.close()
        assert(other4.systemCount.nonEmpty, s"the stored estimate of fake-other: $other4")
        val counted = limits.budget + other4.tail("fake-other", limits, None, 0).chars
        assert(counted <= pinned && pinned - counted <= 10, s"$counted and $pinned")
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), None)
          // The reopen has the model fake-other, with its value of turn 4, and not the window of fake-model.
          assertEquals(turn(handle, 5, "a fake message"), Some(counted))
          // After a change back, fake-model has its stored value and the window of its error.
          assert(handle.run(Command.ChangeModel(config.model)).isRight)
          assertEquals(turn(handle, 6, "a fake message"), Some(learned))
        }
      }
    finally place.close()
  }

  test("Work: a line that the builder stores during a turn does not change the memory field of a later step") {
    // The summary of the message of turn 1 waits until the first policy call of turn 2, and its line comes to the store
    // during the cell of that step. The memory field stays the same for the whole turn (7.2, choice 2).
    val free  = CountDownLatch(1)
    val lines = ConcurrentLinkedQueue[String]()
    val steps = Vector(
      policy("FAKE-ONE", None),
      policy("wait", Some("Thread.sleep(1500)")),
      policy("FAKE-TWO", None),
      policy("FAKE-THREE", None)
    )
    val model = heldModel(free, lines, steps)(n => if n == 1 then free.countDown())
    try work(model, settings = noTail) { (_, handle) =>
        assertEquals(handle.send(message("m1", "FAKE-LONG " + "y" * 700)), Right(()))
        assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
        assertEquals(handle.send(message("m2")), Right(()))
        assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
        assert(eventually(30)(!lines.isEmpty), "no summary line")
        assertEquals(handle.send(message("m3")), Right(()))
        assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
        val line = lines.peek()
        // The two steps of turn 2 show the stand-in, and turn 3 shows the line.
        Vector(1, 2).foreach { n =>
          val prompt = promptOf(model, n)
          assert(prompt.contains("FAKE-LONG") && !prompt.contains(line), s"policy call $n:\n$prompt")
        }
        assert(promptOf(model, 3).contains(line), promptOf(model, 3))
      }
    finally free.countDown()
  }

  test("Work: with summaryCalls 0, a session makes no compress or merge call, and the memory shows each message cut") {
    // The CLI flag --no-memory-calls gives a session no memory calls, so a person can compare the two. The law has
    // no tail, so the turn before is a part of the memory at once.
    val long  = "FAKE-HEAD " + "y" * 700 + " FAKE-TAIL"
    val model = sessionModel(policy("FAKE-ONE", None), policy("FAKE-TWO", None))
    work(model, settings = noTail.copy(summaryCalls = 0)) { (_, handle) =>
      assertEquals(handle.send(message("m1", long)), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      assertEquals(summaryRequests(model), Vector.empty)
      // The memory of turn 2 holds the first 512 bytes of the long message of turn 1 (MemoryLine.of).
      val second = promptOf(model, 1)
      assert(second.contains("FAKE-HEAD"), second)
      assert(!second.contains("FAKE-TAIL"), second)
    }
  }

  test("Work: with summaryCalls 0, the prefix summary makes no call, and the turns that leave the tail have a note") {
    // Finding 10 of the review of 2026-12-09. The CLI flag --no-memory-calls gives summaryCalls 0, and the default
    // strategy of a work session is the prefix summary. With no builder, the update of the turn had a budget of 0
    // calls, so it could never call, and the memory said "their summary is not ready" in each turn for ever. The law
    // above uses the memory tree, so it did not show this.
    def isPrefix(text: String): Boolean   = text.contains(PrefixSummary.instructions)
    def prefixReply(text: String): String =
      s"[[ ## summary ## ]]\nFAKE-SUMMARY-${(text.hashCode & 0x7fffffff) % 100000}\n\n[[ ## completed ## ]]"
    def texts(lm: RequestLm): Vector[String] = lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
    // The model replies to each summary request, so a summary call would show in the turns.
    val model    = RequestLm(text => Right(if isPrefix(text) then prefixReply(text) else policy("FAKE-DONE", None)))
    val room     = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    val settings = limits.copy(
      summaryCalls = 0,
      contextTokens = (limits.budget + room + HarnessLimits.FixedChars + 4_000) / startRatio
    )
    val tail = settings.tail(None, room, TokenEstimate.Start)
    work(model, settings = settings, strategy = StrategyName.PrefixSummary) { (_, handle) =>
      (1 to 4).foreach { n =>
        assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + "y" * 2_500)), Right(()))
        assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
      }
      val moves = Tail.starts(Window.turnSizes(handle.read(-1), tail), tail).map(_.first).distinct.filter(_ > 0)
      assert(moves.nonEmpty, "the tail did not move")
      // The first message of the log after the turns that left the tail.
      val end   = PrefixSummary.span(dspy4s.harness.MemoryLog.messages(handle.read(-1)), 0, moves.last)._2
      val calls = texts(model).size
      assertEquals(handle.send(message("m5")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 5), entries(handle).toString)
      assertEquals(texts(model).filter(isPrefix), Vector.empty, "the summary calls with summaryCalls 0")
      // The turns that left the tail have no summary, and the memory says so. No summary is on its way.
      val policyText = texts(model).drop(calls).filterNot(isPrefix).head
      assert(!policyText.contains("not ready"), s"the memory of turn 5: ${memoryOf(policyText)}")
      assert(
        policyText.contains(s"The messages 0.0 to 0.${end - 1} left with no summary"),
        s"the memory of turn 5: ${memoryOf(policyText)}"
      )
    }
  }

  test("Work: the builder stops the failed summary calls for one input at their limit, and the turns get a note") {
    // Finding 9 of the review of 2026-12-09. A summary call that failed for a reason other than a cut stored nothing,
    // and the walk stopped at its move. Each commit wakes the builder, so a failure that comes again for the same input
    // made one call in each build of each turn, with no end, and no later move got a summary or a note.
    def isPrefix(text: String): Boolean = text.contains(PrefixSummary.instructions)
    // The texts of the requests of `lm`.
    def texts(lm: RequestLm): Vector[String] = lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString)
    // The model fails each summary request with an error that is not a cut.
    val model =
      RequestLm(text => if isPrefix(text) then Left("FAKE-SUMMARY-FAILS") else Right(policy("FAKE-DONE", None)))
    val room     = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    val settings = limits.copy(contextTokens = (limits.budget + room + HarnessLimits.FixedChars + 4_000) / startRatio)
    val tail     = settings.tail(None, room, TokenEstimate.Start)
    // True when the model gets no new request for 500 ms.
    def quiet(): Boolean =
      val before = model.requests.size
      Thread.sleep(500)
      model.requests.size == before
    work(model, settings = settings, strategy = StrategyName.PrefixSummary) { (_, handle) =>
      (1 to 8).foreach { n =>
        assertEquals(handle.send(message(s"m$n", s"FAKE-LONG-$n " + "y" * 2_500)), Right(()))
        assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
      }
      val moves = Tail.starts(Window.turnSizes(handle.read(-1), tail), tail).map(_.first).distinct.filter(_ > 0)
      assert(moves.size >= 2 && moves.head <= 3, s"the tail moved at $moves")
      assert(eventually(30)(quiet()), "the builder did not stop its calls")
      val tries = texts(model).filter(isPrefix).groupMapReduce(identity)(_ => 1)(_ + _).values.toVector.sorted.reverse
      assert(
        tries.nonEmpty && tries.max <= PrefixSummary.MaxFailedCalls,
        s"the builder made ${tries.sum} summary calls in 8 turns; the calls for each input: ${tries.mkString(", ")}; " +
          s"the limit for one input is ${PrefixSummary.MaxFailedCalls}"
      )
      // The next turn shows a note for the turns of the first move, and they do not wait for a summary.
      val calls = texts(model).size
      assertEquals(handle.send(message("m9")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 9), entries(handle).toString)
      val policyText = texts(model).drop(calls).filterNot(isPrefix).head
      val memory     = memoryOf(policyText)
      assert("""The messages 0\.0 to 0\.\d+ left with no summary""".r.findFirstIn(memory).nonEmpty, memory)
      assert("""The messages 0\.0 to 0\.\d+ left, and""".r.findFirstIn(memory).isEmpty, memory)
    }
  }

  // ── The tail of the memory tree (7.3, choice 22) ──

  test("Work: the next turn shows a long output of the turn before whole, with no summary call (session 3e49e531)") {
    // A cell of the live session 3e49e531 (2026-12-03) printed 104 model IDs in 3,397 characters. The next turn saw
    // one line of 512 bytes of that output, so the model could not answer a question about the list.
    val listed = """println((1 to 104).map(i => f"fake-provider/fake-model-$i%03d-id").mkString("\n"))"""
    val model  = sessionModel(policy("list", Some(listed)), policy("FAKE-ONE", None), policy("FAKE-TWO", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      val second = promptOf(model, 2)
      (1 to 104).foreach(i => assert(second.contains(f"fake-provider/fake-model-$i%03d-id"), s"$i is not in $second"))
      // The messages of the first turn come in the order of the journal, before the message of the second turn.
      assert(second.indexOf("fake-model-104-id") < second.indexOf("FAKE-ONE"), second)
      assert(second.indexOf("FAKE-ONE") < second.lastIndexOf("a fake message"), second)
      assertEquals(summaryRequests(model), Vector.empty)
      // The budget of the session has the limit of the tail too.
      val most = limits.budget + MemoryTree.room(limits.viewChars) +
        limits.tail(None, charsPerToken = TokenEstimate.Start).chars
      assertEquals(handle.memoryUse.map(_.budget), Some(most))
    }
  }

  test("Work: a turn that leaves the tail becomes lines of the memory, and the builder makes its summary") {
    // The tail has about 2,200 characters. A turn with a long output has about 1,350 characters, so one such turn
    // fits and two do not, and the first turn leaves the tail when the second one ends.
    val rest  = limits.budget + MemoryTree.room(limits.viewChars) + HarnessLimits.FixedChars
    val small = limits.copy(contextTokens = (rest + 2_200) / startRatio)
    val tail  = small.tail(None, charsPerToken = TokenEstimate.Start)
    assert(tail.chars > 2_100 && tail.chars <= 2_200, tail.toString)
    // The end mark of an output is in two parts in the code, so only the output holds it.
    def printed(name: String): String = s"""println("FAKE-OUT-$name " + "y" * 1200 + " FAKE-END-" + "$name")"""
    val model                         = sessionModel(
      policy("one", Some(printed("ONE"))),
      policy("FAKE-ONE", None),
      policy("two", Some(printed("TWO"))),
      policy("FAKE-TWO", None),
      policy("FAKE-THREE", None)
    )
    work(model, settings = small) { (_, handle) =>
      (1 to 3).foreach { n =>
        assertEquals(handle.send(message(s"m$n", s"a fake message $n")), Right(()))
        assert(eventually(60)(outcomes(handle).size == n), entries(handle).toString)
      }
      // The second turn shows the first one whole.
      val second = promptOf(model, 2)
      assert(second.contains("FAKE-END-ONE"), second)
      assert(!second.contains(MemoryTree.Header), second)
      // The third turn shows the second turn whole. The first turn is in the field memory, as lines.
      val third = promptOf(model, 4)
      assert(third.contains("FAKE-END-TWO"), third)
      assert(!third.contains("FAKE-END-ONE"), third)
      assert(third.contains(MemoryTree.Header), third)
      assert(third.contains("a fake message 1"), third)
      // The builder makes the line of the cell of the first turn in the background, and of no cell of the tail.
      assert(eventually(60)(summaryRequests(model).exists(_.contains("FAKE-OUT-ONE"))), "no summary of the first turn")
      assert(!summaryRequests(model).exists(_.contains("FAKE-OUT-TWO")), summaryRequests(model).toString)
    }
  }

  // ── The model of the session (CLI_SCREEN.md, 14.4) ──

  test("Work: config and the config of the controller put the options of the model in the configuration") {
    assertEquals(WorkRuntime.config(Path.of("/tmp/fake-scope"), "fake-model", limits, high).model.options, high)
    assertEquals(Controller.config(Path.of("/tmp/fake-home"), "fake-model", limits, high).model.options, high)
    assertEquals(WorkRuntime.config(Path.of("/tmp/fake-scope"), "fake-model", limits).model.options, Map.empty)
  }

  test("Work: contextUse gives the tokens of the last call to the policy, and only that call gets the effort") {
    // The footer of a client shows the context of the model (CLI_SCREEN.md, 14.4). A long message makes a summary.
    val long  = "FAKE-LONG-MESSAGE " + "y" * 700
    val model = RequestLm(
      text => if isSummary(text) then Right(summaryReply(text)) else Right(policy("FAKE-DONE", None)),
      usage = text =>
        if isSummary(text) then
          Some(dspy4s.core.contracts.LmUsage(totalTokens = 100, promptTokens = 99, completionTokens = 1))
        else Some(dspy4s.core.contracts.LmUsage(totalTokens = 4_342, promptTokens = 4_321, completionTokens = 21))
    )
    val place = Place()
    try withRoot { root =>
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, noTail))) { host =>
          val handle = opened(
            host,
            id(1),
            Some(WorkRuntime.config(place.root, "fake-model", noTail, high, strategy = StrategyName.MemoryTree))
          )
          assertEquals(handle.contextUse, None)
          assertEquals(handle.send(message("m1", long)), Right(()))
          assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("FAKE-DONE"))), entries(handle).toString)
          assertEquals(handle.contextUse, Some(ContextUse(4_321L, 21L)))
        }
        val requests  = model.requests.asScala.toVector
        val summaries = requests.filter(r => isSummary(r.messages.flatMap(_.text).mkString))
        assert(summaries.nonEmpty, "the long message made no summary")
        assert(summaries.forall(optionText(_, "reasoning_effort").isEmpty), summaries.map(_.options).toString)
        val policies = requests.filterNot(summaries.contains)
        assertEquals(policies.map(optionText(_, "reasoning_effort")), Vector(Some("high")))
      }
    finally place.close()
  }

  /** True for a request of the subQuery leaf, which answers `llmQuery` (9). */
  private def isQuery(text: String): Boolean = text.contains(dspy4s.harness.Harness.subQueryInstructions)

  /** Runs one turn of a work session in `preset` at the effort `high`, with `reply` for each policy request, and gives
    * the effort of each request of the subQuery leaf. Each query gets the answer `FAKE-ANSWER`.
    */
  private def queryEfforts(preset: WorkMode)(reply: String => String): Vector[Option[String]] =
    val model = RequestLm { text =>
      if isSummary(text) then Right(summaryReply(text))
      else if isQuery(text) then Right("[[ ## answer ## ]]\nFAKE-ANSWER\n\n[[ ## completed ## ]]")
      else Right(reply(text))
    }
    val place = Place()
    try withRoot { root =>
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits))) { host =>
          val config = WorkRuntime.config(place.root, "fake-model", limits, high, preset = preset)
          val handle = opened(host, id(1), Some(config))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("FAKE-DONE"))), entries(handle).toString)
        }
        model.requests.asScala.toVector.filter(r => isQuery(r.messages.flatMap(_.text).mkString))
          .map(optionText(_, "reasoning_effort"))
      }
    finally place.close()

  test("Work: an llmQuery of a cell sends the options of the model of the session, as a call to the policy does") {
    // A review of 2026-12-03 found an llmQuery with no reasoning_effort in a session at the effort high (9).
    val asked   = java.util.concurrent.atomic.AtomicBoolean(false)
    val efforts = queryEfforts(WorkMode.Work) { _ =>
      if asked.getAndSet(true) then policy("FAKE-DONE", None)
      else policy("ask", Some("println(llmQuery(\"FAKE-QUESTION\"))"))
    }
    assertEquals(efforts, Vector(Some("high")))
  }

  test("Work: an llmQuery of a child of rlm sends the options of the model of the session, as its parent has them") {
    // A child starts with the model of its parent and its options (PROVIDERS.md, rule 8), so its queries have them.
    val child   = "FAKE-CHILD-TASK"
    val efforts = queryEfforts(WorkMode.Children) { text =>
      if text.contains(child) && !text.contains("rlm[String]") then
        policy("ask", Some("submit(llmQuery(\"FAKE-QUESTION\"))"))
      else if text.contains("rlm[String]") then policy("FAKE-DONE", None)
      else policy("delegate", Some(s"println(rlm[String](\"$child\"))"))
    }
    assertEquals(efforts, Vector(Some("high")))
  }

  test("Work: a reopen keeps the effort of a ChangeModel, and its next call to the policy sends it") {
    val first = sessionModel(policy("FAKE-ONE", None))
    val again = sessionModel(policy("FAKE-TWO", None))
    val low   = Map("reasoning_effort" -> Json.String("low"))
    val place = Place()
    try withRoot { root =>
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(WorkRuntime.config(place.root, "fake-model", limits, low)))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assert(handle.run(Command.ChangeModel(ModelChoice("fake-model", high))).isRight)
        }
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.state.config.model.options, high)
          assertEquals(handle.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
        }
        val sent = again.requests.asScala.toVector.filterNot(r => isSummary(r.messages.flatMap(_.text).mkString))
        assertEquals(sent.map(optionText(_, "reasoning_effort")), Vector(Some("high")))
      }
    finally place.close()
  }

  test("Work: summaryOptions reads the JSON object of DSPY_SUMMARY_OPTIONS, and refuses another text") {
    assert(WorkEnv.summaryOptions(Map.empty).exists(_.fields.isEmpty))
    val options =
      WorkEnv.summaryOptions(Map(WorkEnv.SummaryOptions -> """{"chat_template_kwargs": {"enable_thinking": false}}"""))
    assert(options.exists(_.fields.map(_._1) == Vector("chat_template_kwargs")), options.toString)
    assert(WorkEnv.summaryOptions(Map(WorkEnv.SummaryOptions -> "[1, 2]")).isLeft)
    assert(WorkEnv.summaryOptions(Map(WorkEnv.SummaryOptions -> "{not json")).isLeft)
  }

  test("Work: with native reasoning and no DSPY_SUMMARY_OPTIONS, the summary options turn the reasoning off") {
    // In session 7c377cf6 (2026-11-15), a summary reasoned up to 23,455 tokens for one line. A probe of the same
    // requests with reasoning_effort none gave 0 reasoning tokens in 0.7 s. The level low gave 1,453 and 4,588.
    def keys(env: Map[String, String]): Either[String, Vector[String]] =
      WorkEnv.summaryOptions(env).map(_.fields.toVector.map(_._1))
    def effort(env: Map[String, String]): Option[String] =
      WorkEnv.summaryOptions(env).toOption.flatMap(DynamicValues.recordGet(_, "reasoning_effort"))
        .flatMap(DynamicValues.asString)
    val native = Map("DSPY_NATIVE_REASONING" -> "true")
    assertEquals(keys(native), Right(Vector("reasoning_effort")))
    assertEquals(effort(native), Some("none"))
    // A blank variable is no variable.
    assertEquals(effort(native + (WorkEnv.SummaryOptions -> " ")), Some("none"))
    // The variable wins: an empty object sends no option, and another object gets no effort.
    assertEquals(keys(native + (WorkEnv.SummaryOptions -> "{}")), Right(Vector.empty))
    assertEquals(
      keys(native + (WorkEnv.SummaryOptions -> """{"chat_template_kwargs": {"thinking": false}}""")),
      Right(Vector("chat_template_kwargs"))
    )
    // With no native reasoning, the endpoint can refuse the key, and a failed summary keeps the cut message.
    assertEquals(keys(Map("DSPY_NATIVE_REASONING" -> "false")), Right(Vector.empty))
  }

  test("Work: the handle gives the summaries of the memory while they run, and memoryUse after the first policy call") {
    // A live session waited 63 s at one step for the summaries of the memory, and the screen gave no reason
    // (2026-11-11). The footer of a client also shows the size of the last view and its budget (10.6).
    val long  = "FAKE-LONG-MESSAGE " + "y" * 700
    val model = RequestLm(
      text => if isSummary(text) then Right(summaryReply(text)) else Right(policy("FAKE-DONE", None)),
      text => if isSummary(text) then 1_500L else 0L
    )
    work(model, settings = noTail) { (_, handle) =>
      assertEquals(handle.memoryUse, None)
      assertEquals(handle.send(message("m1", long)), Right(()))
      // The first policy call compresses the long message: one summary.
      assert(eventually(30)(handle.activity == Some(Activity.MemorySummaries(0, 1))), handle.activity.toString)
      assert(eventually(60)(outcomes(handle) == Vector(TurnOutcome.Replied("FAKE-DONE"))), entries(handle).toString)
      assert(eventually()(handle.activity.isEmpty), handle.activity.toString)
      // The budget of a memory session is the budget of the open turn and the room of the view (7.2, choice 10).
      val most = limits.budget + MemoryTree.room(limits.viewChars)
      handle.memoryUse match
        case Some(MemoryUse(chars, budget)) =>
          assert(chars > long.length && chars <= most, s"$chars")
          assertEquals(budget, most)
        case None => fail("no memory use after the policy call")
    }
  }

  test("Work: a stop cuts each call of the runner that runs at the same time") {
    val context = Models.withModel(sessionModel())(summon[RuntimeContext])
    val runner  = StoppablePolicy(context, () => false)
    val started = CountDownLatch(3)
    val results = ConcurrentLinkedQueue[Either[String, Int]]()
    val threads = (1 to 3).map { _ =>
      Thread.ofPlatform().start { () =>
        val result = runner.run { () =>
          started.countDown()
          Thread.sleep(30_000)
          Right(1)
        }
        results.add(result): Unit
      }
    }
    try
      assert(started.await(10, TimeUnit.SECONDS), "the calls did not start")
      runner.stop()
      threads.foreach(_.join(5_000))
      assert(threads.forall(!_.isAlive), "a call did not end after the stop")
      assertEquals(results.asScala.toVector, Vector.fill(3)(Left(PolicyRunner.Stopped)))
    finally runner.close()
  }

  test("Work: a stop during a long policy call ends the call, the turn ends Aborted in time, and the REPL stays") {
    // The calls of the model: 1 and 2 define x, 3 is the slow call of the stopped turn, 4 and 5 use x.
    val calls = java.util.concurrent.atomic.AtomicInteger(0)
    // The summary requests of the memory tree do not count, and they get a fixed line.
    val model = dspy4s.harness.RequestLm(
      text =>
        if isSummary(text) then Right(summaryReply(text))
        else
          Right(calls.get match
            case 1 => policy("define", Some("val x = 41"))
            case 2 => policy("defined", None)
            case 4 => policy("use", Some("println(x + 1)"))
            case _ => policy("FAKE-USED", None))
      ,
      text => if !isSummary(text) && calls.incrementAndGet() == 3 then 30_000L else 0L
    )
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(handle.send(message("m2", "FAKE-SLOW")), Right(()))
      assert(eventually(30)(calls.get == 3), entries(handle).toString)
      val start = System.nanoTime()
      assertEquals(handle.send(Command.Abort("FAKE-STOP")), Right(()))
      assert(eventually(20)(outcomes(handle).size == 2), entries(handle).toString)
      // Before the grace period of 5 s, so no fence: the activation and its REPL stay.
      assert((System.nanoTime() - start) / 1_000_000L < 4_000L, "the stop waited for the policy call")
      assertEquals(outcomes(handle).last, TurnOutcome.Aborted)
      assertEquals(handle.send(message("m3")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
      assert(outputs(handle).exists(_.contains("42")), outputs(handle).toString)
    }
  }

  test("Work: a stop during a long exec ends the command and its process, and the turn ends Aborted") {
    sandboxed()
    val model = sessionModel(policy("wait", Some("""exec("sleep 319")""")), policy("never", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(handle.state.open.values.exists(_.op == "exec")), entries(handle).toString)
      val start = System.nanoTime()
      assertEquals(handle.send(Command.Abort("FAKE-STOP")), Right(()))
      assert(eventually(20)(outcomes(handle) == Vector(TurnOutcome.Aborted)), entries(handle).toString)
      assert((System.nanoTime() - start) / 1_000_000_000L < 15)
      assert(eventually(15)(running("sleep 319").isEmpty), "the process of the exec stays after the stop")
    }
  }

  // ── The prompt and the folder (the live sessions of 2026-11-10) ──

  /** The text of the policy call `n` of `model`. A summary request of the memory tree is not a policy call. */
  /** The recorded fields `task` of the journal of `handle`, in their order. */
  private def recordedTasks(handle: SessionHandle): Vector[PromptField] =
    entries(handle).collect { case Entry.PromptRecorded(fields) => fields.filter(_.name == "task") }.flatten

  /** The field memory of the policy request `text`: the text after its last marker of the field, up to the next field.
    */
  private def memoryOf(text: String): String =
    text.split(java.util.regex.Pattern.quote("[[ ## memory ## ]]"), -1).last.split("\n\n\\[\\[ ## ", 2).head.trim

  private def promptOf(model: RequestLm, n: Int): String =
    model.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString("\n")).filterNot(isSummary).lift(n)
      .getOrElse(fail(s"no policy call $n"))

  /** True when `text` has a definition with the name `name`. */
  private def defines(text: String, name: String): Boolean =
    raw"\bdef\s+${java.util.regex.Pattern.quote(name)}\b".r.findFirstIn(text).nonEmpty

  test("Work: the prompt of a work session names the calls of workMode and no call that workMode refuses") {
    // The model of a live session said that it could use the network, other sessions and rlm.
    val model = sessionModel(policy("FAKE-HELLO", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val text = promptOf(model, 0)
      // zoom(ref) reads the memory of the session with no capability (7.1). zoom(session, ref) needs Sessions.
      val missing =
        Vector("read", "write", "edit", "exec", "spawn", "llmQuery", "store", "zoom").filterNot(defines(text, _))
      val refused = Vector("httpGet", "httpDownload", "rlm", "rlmBatched", "tell", "start", "sessions", "observe")
        .filter(defines(text, _))
      assert(missing.isEmpty && refused.isEmpty, s"missing: $missing; refused: $refused")
      assert(!text.contains("def zoom(session"), "the prompt names zoom(session, ref)")
    }
  }

  test("Work: the task of a chat turn names the folder, asks for no submit, and names no input fields") {
    // A chat ends a turn with a step with no code, so the text of a program call is wrong for it.
    val model = sessionModel(policy("FAKE-HELLO", None))
    work(model) { (scope, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val text = promptOf(model, 0)
      assert(text.contains(scope.toString), text)
      assert(!text.contains("Give the result with submit"), text)
      assert(!text.contains("The task has no input fields"), text)
      assert(!text.contains("The files of the project"), "a folder with no AGENTS.md and no README has no section")
    }
  }

  // ── The prompt (10.6) ──

  /** The number of times that `part` comes in `text`. */
  private def times(text: String, part: String): Int = text.split(java.util.regex.Pattern.quote(part), -1).length - 1

  test("Work: the instructions of a work session come one time in a request, in the system message") {
    // A measured request (2026-11-12) had the same 434 characters in the system message and in the task.
    val model = sessionModel(policy("FAKE-HELLO", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val request = model.requests.asScala.toVector.filterNot(r => isSummary(r.messages.flatMap(_.text).mkString)).head
      assertEquals(times(request.messages.flatMap(_.text).mkString("\n"), WorkRuntime.instructions), 1)
      assert(request.messages.head.text.exists(_.contains(WorkRuntime.instructions)), "not in the system message")
    }
  }

  test("Work: launch instructions reach the system messages of work and controller sessions") {
    val defaults = SessionDefaults(
      workInstructions = Some("Use the configured work instructions."),
      controllerInstructions = Some("Use the configured controller instructions.")
    )
    val model = sessionModel(policy("Work reply.", None), policy("Controller reply.", None))
    val place = Place()
    try withRoot { root =>
        val env = WorkEnv(
          place.home,
          HostList.empty,
          Backends.detect(),
          Secrets.none,
          root,
          workInstructions = defaults.workPrompt,
          controllerInstructions = defaults.controllerPrompt
        )
        val settings = limits.copy(summaryCalls = 0)
        val runtime  = Models.withModel(model)(WorkRuntime.forWork(env, settings))
        withHost(root, runtime) { host =>
          val worker = opened(host, id(1), Some(WorkRuntime.config(place.root, "fake-model", settings)))
          assertEquals(worker.send(message("work")), Right(()))
          assert(eventually(30)(outcomes(worker).size == 1), worker.state.toString)
          val controller = opened(host, Controller.id, Some(Controller.config(place.home, "fake-model", settings)))
          assertEquals(controller.send(message("control")), Right(()))
          assert(eventually(30)(outcomes(controller).size == 1), controller.state.toString)
          val system = model.requests.asScala.toVector.flatMap(_.messages.head.text)
          assertEquals(
            system.map(text => (text.contains(defaults.workPrompt), text.contains(defaults.controllerPrompt))),
            Vector((true, false), (false, true))
          )
        }
      }
    finally place.close()
  }

  test("Work: a reopen of a session with an override keeps a StrategyChanged, and an override of the strategy wins") {
    // CODE_HARNESS_CONTEXT.md, 8.1, rule 9. An override of the steps gives the configuration a base (`inherited`).
    val model = sessionModel()
    val place = Place()
    try withRoot { root =>
        val env                                 = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val base                                = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
        val store                               = SessionOverrideStore(root)
        val steps                               = SessionOverrides(limits = Map("steps" -> 5))
        def run(check: LocalHost => Unit): Unit =
          withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits)))(check)
        run { host =>
          opened(host, id(1), Some(base)): Unit
          assertEquals(store.save(id(1), "", steps), Right(()))
        }
        run { host =>
          val handle = opened(host, id(1), None)
          assert(handle.state.config.inherited.nonEmpty, handle.state.config.toString)
          assert(handle.run(Command.ChangeStrategy(StrategyName.MemoryTree)).isRight)
        }
        run(host => assertEquals(opened(host, id(1), None).state.config.strategy, StrategyName.MemoryTree))
        val revision = store.read(id(1)).fold(fail(_), identity).revision
        assertEquals(store.save(id(1), revision, steps.copy(strategy = Some(StrategyName.PrefixSummary))), Right(()))
        run(host => assertEquals(opened(host, id(1), None).state.config.strategy, StrategyName.PrefixSummary))
      }
    finally place.close()
  }

  test("Work: saved session overrides apply on reopen and clearing them restores the session defaults") {
    val model = sessionModel(policy("Override reply.", None))
    val place = Place()
    try withRoot { root =>
        val env           = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val base          = WorkRuntime.config(place.root, "fake-model", limits)
        val overrideStore = SessionOverrideStore(root)
        val chosen        = SessionOverrides(
          modelOptions = Map(ModelCatalog.EffortKey -> Json.String("high")),
          access = Mode.full.copy(files = Access.Read, shell = Access.None),
          strategy = Some(StrategyName.Window),
          instructions = Some("Use the session-specific instructions."),
          exchangeLog = Some(false),
          unattendedTurns = Some(0),
          limits = Map("steps" -> 5, "summaryCalls" -> 0, "modelCalls" -> 7)
        )
        def run(check: LocalHost => Unit): Unit =
          withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits)))(check)
        run { host =>
          val handle = opened(host, id(1), Some(base))
          assertEquals(overrideStore.save(id(1), "", chosen), Right(()))
          assertEquals(handle.state.config.steps, base.steps)
          assertEquals(handle.state.config.strategy, StrategyName.PrefixSummary)
        }
        val revision = overrideStore.read(id(1)).fold(fail(_), identity).revision
        run { host =>
          val one    = opened(host, id(1), None)
          val config = one.state.config
          assertEquals(config.baseline.mode, base.mode)
          assertEquals(config.mode.files, Access.Read)
          assertEquals(config.mode.shell, Access.None)
          assertEquals(config.strategy, StrategyName.Window)
          assertEquals(config.unattendedLimit, TurnLimit.NoLimit)
          assertEquals(config.steps, 5)
          assertEquals(config.host.map(_.limits.modelCalls), Some(7))
          assertEquals(config.host.flatMap(_.settings).map(_.revision), Some(revision))
          assertEquals(config.host.flatMap(_.settings).map(_.exchangeLog), Some(false))
          val other = opened(host, id(2), Some(base))
          assertEquals(other.state.config.steps, base.steps)
          assertEquals(other.state.config.mode, base.mode)
          assertEquals(one.send(message("test")), Right(()))
          assert(eventually(30)(outcomes(one).size == 1), one.state.toString)
          val request = model.requests.asScala.toVector.head
          assertEquals(optionText(request, ModelCatalog.EffortKey), Some("high"))
          assert(request.messages.head.text.exists(_.contains(chosen.instructions.get)))
          val temperature = Map("temperature" -> Json.Number(BigDecimal("0.3")))
          val live        = config.model.copy(options = config.model.options ++ temperature)
          assert(one.run(Command.ChangeModel(live)).isRight)
          assertEquals(overrideStore.save(id(1), revision, SessionOverrides()), Right(()))
        }
        run { host =>
          val restored = opened(host, id(1), None).state.config
          assertEquals(restored.mode, base.mode)
          assertEquals(restored.model, base.model.copy(options = Map("temperature" -> Json.Number(BigDecimal("0.3")))))
          assertEquals(restored.steps, base.steps)
          assertEquals(restored.strategy, base.strategy)
          assertEquals(restored.host.flatMap(_.settings).flatMap(_.instructions), Some(WorkRuntime.instructions))
          assertEquals(restored.host.map(_.limits.modelCalls), Some(limits.modelCalls))
        }
      }
    finally place.close()
  }

  test(
    "Work: an override of the request tokens of a session gives the tail of that session, not the tail of the host"
  ) {
    // Finding 7 of the review of 2026-12-09. The form of the inspector stores RuntimeLimit.ContextTokens in the
    // overrides of a session. The activation copied the limits field by field, with no copy of the tokens, so the tail
    // kept the tokens of the host (100,000), and the override had no effect.
    val model = sessionModel(policy("FAKE-DONE", None))
    val place = Place()
    try withRoot { root =>
        val env                                 = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val base                                = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.Window)
        val store                               = SessionOverrideStore(root)
        val small                               = SessionOverrides(limits = Map(RuntimeLimit.ContextTokens.key -> 32_000))
        def run(check: LocalHost => Unit): Unit =
          withHost(root, Models.withModel(model)(WorkRuntime.forWork(env, limits)))(check)
        run { host =>
          opened(host, id(1), Some(base)): Unit
          assertEquals(store.save(id(1), "", small), Right(()))
        }
        run { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          // The window strategy has no field memory, so the most characters of its projection are the budget of the
          // open turn and the tail (`Window.withTail`).
          val session         = limits.copy(contextTokens = 32_000)
          val (start, ofHost) = (session.tail(None, 0, TokenEstimate.Start), limits.tail(None, 0, TokenEstimate.Start))
          assertNotEquals(start, ofHost)
          assertEquals(
            handle.memoryUse.map(_.budget),
            Some(session.budget + start.chars),
            s"the tail of the host has ${ofHost.chars} characters"
          )
        }
      }
    finally place.close()
  }

  test(
    "Work: an override of each runtime limit of a session reaches the limits of its activation, and no other limit"
  ) {
    // Finding 7 of the review of 2026-12-09. The activation copied the facts field by field, and the copy had no field
    // for `ContextTokens`. Now `RuntimeLimit.activated` has a case for each limit. This law sends an override for each
    // case through `configure`, as an open does, and reads the limits that the activation uses.
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(sessionModel())(WorkRuntime.forWork(env, limits))
        val base    = WorkRuntime.config(place.root, "fake-model", limits)
        val store   = SessionOverrideStore(root)
        assertEquals(WorkRuntime.activationLimits(limits, base), limits, "a configuration with no facts")
        // The store keeps overrides only for a session with a journal.
        withHost(root, runtime)(host =>
          RuntimeLimit.values.indices.foreach(n => opened(host, id(n + 1), Some(base)): Unit)
        )
        RuntimeLimit.values.zipWithIndex.foreach { (limit, n) =>
          val value = if limit.of(limits) < limit.max then limit.of(limits) + 1 else limit.of(limits) - 1
          val saved = SessionOverrides(limits = Map(limit.key -> value))
          assertEquals(store.save(id(n + 1), "", saved), Right(()))
          val config = runtime.configure(id(n + 1), base).fold(error => fail(s"${limit.key}: $error"), identity)
          val active = WorkRuntime.activationLimits(limits, config)
          assertEquals(limit.of(active), value, limit.key)
          RuntimeLimit.values.filter(_.key != limit.key).foreach(other =>
            assertEquals(other.of(active), other.of(limits), s"the override of ${limit.key} changed ${other.key}")
          )
        }
      }
    finally place.close()
  }

  test(
    "Work: the facts of an older host hold no tokens of a request, and its activation keeps the tokens of the runtime"
  ) {
    // A journal of a host before 2026-12-09 decodes with no `contextTokens` (P3, T14). The tail of that activation
    // used the tokens of the runtime, and it still does.
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(sessionModel())(WorkRuntime.forWork(env, limits))
        val config  =
          runtime.configure(id(1), WorkRuntime.config(place.root, "fake-model", limits)).fold(fail(_), identity)
        val older = config.copy(host = config.host.map(h => h.copy(limits = h.limits.copy(contextTokens = None))))
        assertEquals(WorkRuntime.activationLimits(limits.copy(contextTokens = 7), older).contextTokens, 7)
        assertEquals(
          WorkRuntime.activationLimits(limits.copy(contextTokens = 7), config).contextTokens,
          limits.contextTokens
        )
      }
    finally place.close()
  }

  test("Work: manual gives pieces that fit the cell output of the session, so the model sees each piece whole") {
    // Finding 13 of the review of 2026-12-09. The size of a piece came from the default limits (16,000 less 400), not
    // from the limits of the session. So a session with a cell output of 4,000 characters got a piece of about 11,700
    // characters, and the preview of the output hid its middle.
    val topic = "inspector/The pages"
    val model = sessionModel(policy("read", Some(s"""println(manual("$topic"))""")), policy("FAKE-DONE", None))
    work(model, settings = limits.copy(maxObservation = 4_000), strategy = StrategyName.Window) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val output = outputs(handle).headOption.getOrElse(fail(s"no output: ${entries(handle)}"))
      val cut    = output.linesIterator.find(_.contains("characters were cut from the middle"))
      assert(cut.isEmpty, s"the preview cut the piece of ${output.length} characters: ${cut.mkString}")
      assert(output.length <= 4_000, output.length.toString)
      assert(output.contains(s"""manual("$topic#2") gives the next piece."""), output.takeRight(300))
    }
  }

  // ── The files of the project (10.6) ──

  test(
    "Work: taskOf puts the files of the project after the shell rules and before the goal, and not for the controller"
  ) {
    val scope = Path.of("/tmp/fake-scope")
    val home  = Path.of("/tmp/fake-home")
    val mine  = WorkRuntime.config(scope, "fake-model", limits)
    val files = Vector(ProjectFiles.Part("FAKE.md", "FAKE-PROJECT\n", 13))
    val task  = WorkRuntime.taskOf(id(1), mine, scope, "FAKE-SHELL", files)
    assertEquals(task, WorkRuntime.chatTask(id(1), scope, "FAKE-SHELL", files, asks = true))
    assert(task.indexOf("FAKE-PROJECT") > task.indexOf("FAKE-SHELL"), task)
    val owned   = mine.copy(owner = Owner.Session(Controller.id), goal = Some("fake goal"))
    val ownTask = WorkRuntime.taskOf(SessionId("fake-owned"), owned, scope, "FAKE-SHELL", files)
    assert(ownTask.indexOf("FAKE-PROJECT") > ownTask.indexOf("FAKE-SHELL"), ownTask)
    assert(ownTask.indexOf("FAKE-PROJECT") < ownTask.indexOf("The goal of the session"), ownTask)
    val control = Controller.config(home, "fake-model", limits)
    assert(!WorkRuntime.taskOf(Controller.id, control, home, "FAKE-SHELL", files).contains("FAKE-PROJECT"))
    assertEquals(
      WorkRuntime.chatTask(id(1), scope, "FAKE-SHELL", Vector.empty),
      WorkRuntime.chatTask(id(1), scope, "FAKE-SHELL")
    )
  }

  test("Work: the task holds AGENTS.md and the README of the folder from the open, and a reopen reads them again") {
    // In a live session the model used one more step to read the README with a cell (2026-11-12).
    val first = sessionModel(policy("FAKE-ONE", None), policy("FAKE-TWO", None))
    val again = sessionModel(policy("FAKE-THREE", None))
    val place = Place()
    try withRoot { root =>
        val readme = place.root.resolve("README.md")
        Files.writeString(place.root.resolve("AGENTS.md"), "FAKE-AGENTS-RULE"): Unit
        Files.writeString(readme, "FAKE-README-OLD"): Unit
        val env = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        withHost(root, Models.withModel(first)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), Some(WorkRuntime.config(place.root, "fake-model", limits)))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          Files.writeString(readme, "FAKE-README-NEW"): Unit
          assertEquals(handle.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          // The journal records the task with its parts one time for the activation, as the first policy call sent it
          // (docs/code-harness/PROMPT_PARTS.md, 4.3).
          val records = recordedTasks(handle)
          assertEquals(records.size, 1, entries(handle).toString)
          val task = records.head
          assert(promptOf(first, 0).contains(task.text), task.text)
          val parts = task.texts.toMap
          assertEquals(parts(Vector("folder")), s"The folder of the session: ${place.root}.")
          assert(parts(Vector("project", "AGENTS.md")).contains("FAKE-AGENTS-RULE"), parts.toString)
          assert(parts(Vector("project", "README.md")).contains("FAKE-README-OLD"), parts.toString)
        }
        Vector(promptOf(first, 0), promptOf(first, 1)).foreach { text =>
          assert(text.contains("FAKE-AGENTS-RULE") && text.contains("FAKE-README-OLD"), text)
          assert(!text.contains("FAKE-README-NEW"), "a change in the activation changed the task")
        }
        withHost(root, Models.withModel(again)(WorkRuntime.forWork(env, limits))) { host =>
          val handle = opened(host, id(1), None)
          assertEquals(handle.send(message("m3")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 3), entries(handle).toString)
          // A new activation records the task again, with the new README.
          val records = recordedTasks(handle)
          assertEquals(records.size, 2, entries(handle).toString)
          val readme = records.last.texts.toMap.get(Vector("project", "README.md"))
          assert(readme.exists(_.contains("FAKE-README-NEW")), readme.toString)
        }
        assert(promptOf(again, 0).contains("FAKE-README-NEW"), promptOf(again, 0))
      }
    finally place.close()
  }

  test("Work: the task names what a command can write, the control paths, the secret files and the network") {
    // In the live session 00429ec8 (2026-11-11), each git worktree add failed with "Operation not permitted", and the
    // model used three steps to find the cause. The task did not say that .git is read-only, that a command can write
    // only in the folder of the session. A file call refuses a .env file, and a command too when the sandbox closes
    // the name, or when the walk at the open of the session found the file (5.4). Since choice 19, the task names the
    // control paths and the git commands that fail.
    val model = sessionModel(policy("FAKE-HELLO", None))
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      val text   = promptOf(model, 0)
      val closes = Backends.detect().exists(_.closesNames)
      // A backend that closes names lists each control path. Another backend lists the ones that exist: here .git.
      val git =
        if closes then Vector(".git/config", "print an error about .git/config", ".vscode/settings.json")
        else Vector("all of .git stays read-only")
      (Vector("TMPDIR", ".env.local", "no network", "Operation not permitted") ++ git)
        .foreach(words => assert(text.contains(words), s"the task does not name $words:\n$text"))
      val alone = "A file call can neither read nor write a file or a folder whose name is .env"
      assertEquals(text.contains(alone), !closes, text)
      // A backend that cannot close a name covers the files of the walk at the open of the session (5.4).
      val walked = "A command can neither read nor write such a file or folder when it was there at the open"
      assertEquals(text.contains(walked), Backends.detect().exists(!_.closesNames), text)
    }
  }

  test(
    "Work: open refuses a new session whose folder does not exist or is a file, names the path, and makes no journal"
  ) {
    // A live session opened in a folder that did not exist, and its first exec gave an error that misled the model.
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(sessionModel())(WorkRuntime.forWork(env, limits))
        val missing = place.root.resolve("fake-missing")
        val file    = Files.writeString(place.root.resolve("fake-file.txt"), "FAKE")
        withHost(root, runtime) { host =>
          Vector(missing, file).zipWithIndex.foreach { (folder, n) =>
            host.open(id(n + 1), Some(WorkRuntime.config(folder, "fake-model", limits))) match
              case Left(HostError.OpenFailed(reason)) => assert(reason.contains(folder.toString), reason)
              case other                              => fail(s"$folder: $other")
            assert(!Files.exists(SessionFile.pathOf(root, id(n + 1))), s"the open made a journal for $folder")
          }
        }
      }
    finally place.close()
  }

  test("Work: after the folder of a session is gone, an exec names the folder and says that it does not exist") {
    sandboxed()
    val model = sessionModel(
      policy("FAKE-FIRST", None),
      policy("run", Some("""println(exec("pwd"))""")),
      policy("FAKE-SECOND", None)
    )
    val place = Place()
    try withRoot { root =>
        val folder  = Files.createDirectory(place.root.resolve("fake-folder"))
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, limits))
        withHost(root, runtime) { host =>
          val handle = opened(host, id(1), Some(WorkRuntime.config(folder, "fake-model", limits)))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          WorkRuntime.remove(folder)
          assertEquals(handle.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          // The model or the person reads the reason: in the output of the cell, or in the end of the turn.
          val seen = entries(handle).map(_.toString)
          assert(seen.exists(e => e.contains(folder.toString) && e.contains("does not exist")), seen.mkString("\n"))
          assert(!seen.exists(_.contains("Cannot run program")), seen.mkString("\n"))
        }
      }
    finally place.close()
  }

  /** The input field `name` of the last message of the policy call `n` of `model`, or an empty text. A summary request
    * of the memory tree is not a policy call.
    */
  private def fieldOf(model: RequestLm, n: Int, name: String): String =
    val policyCalls =
      model.requests.asScala.toVector.filterNot(r => isSummary(r.messages.flatMap(_.text).mkString("\n")))
    val text   = policyCalls.lift(n).getOrElse(fail(s"no policy call $n")).messages.lastOption.flatMap(_.text)
    val marker = s"[[ ## $name ## ]]"
    text.filter(_.contains(marker)).fold("") { t =>
      val body = t.substring(t.indexOf(marker) + marker.length)
      body.indexOf("[[ ##") match
        case -1  => body
        case end => body.substring(0, end)
    }

  /** The model of the laws of a reopen: turn 1 defines `fakeKept`, and turn 2 answers. */
  private def keeper(): RequestLm =
    sessionModel(policy("define", Some("val fakeKept = 41")), policy("FAKE-FIRST", None), policy("FAKE-SECOND", None))

  test("Work: after a reopen, the first step of the next turn names the vals that the new REPL lost") {
    // In a live session of 2026-11-10, a reopen started a new REPL with no note, and the model only guessed that its
    // val was gone. Spec 6 gives this note after a restart, and a new activation is a restart.
    val model = keeper()
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, limits))
        withHost(root, runtime) { host =>
          val first = opened(host, id(1), Some(WorkRuntime.config(place.root, "fake-model", limits)))
          assertEquals(first.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(first).size == 1), entries(first).toString)
          assert(first.run(Command.Close(SessionOutcome.Parked, "FAKE-CLOSE")).isRight)
          val again = opened(host, id(1), None)
          assertEquals(again.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(again).size == 2), entries(again).toString)
          val seen = fieldOf(model, 2, "observation") + fieldOf(model, 2, "status")
          assert(seen.contains("fakeKept"), seen)
        }
      }
    finally place.close()
  }

  test("Work: a turn in the same activation gets no note of lost names, because its REPL keeps them") {
    val model = keeper()
    work(model) { (_, handle) =>
      assertEquals(handle.send(message("m1")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
      assertEquals(handle.send(message("m2")), Right(()))
      assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
      val seen = fieldOf(model, 2, "observation") + fieldOf(model, 2, "status")
      assert(!seen.contains("fakeKept"), seen)
    }
  }
