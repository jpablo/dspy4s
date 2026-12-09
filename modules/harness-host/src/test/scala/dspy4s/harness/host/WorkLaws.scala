package dspy4s.harness.host

import dspy4s.core.contracts.{DynamicValues, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.{
  ClientCommand, HarnessLimits, MemoryTree, Models, Place, PolicyRunner, ProjectFiles, RequestLm, Secrets, StreamLm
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
  private def work(model: LanguageModel, guard: Option[Guard] = None, settings: HarnessLimits = limits)(
      check: (Path, SessionHandle) => Unit
  ): Unit =
    val place = Place()
    try withRoot { root =>
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), Secrets.none, root)
        val runtime = Models.withModel(model)(WorkRuntime.forWork(env, settings))
        val base    = WorkRuntime.config(place.root, "fake-model", settings, strategy = StrategyName.MemoryTree)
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
    val rule = "When a call needs an approval, end the turn and tell the person to type /allow, with no number. " +
      "A message of the person instead of /allow refuses the call."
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

  /** The journals of the children of the session `id(1)` under `root` (`WorkRuntime.childPath`). */
  private def childJournals(root: Path): Vector[Vector[Logged]] =
    val folder = root.resolve("children")
    if !Files.isDirectory(folder) then Vector.empty
    else
      Files.list(folder).iterator().asScala.toVector.filter(_.getFileName.toString.startsWith(s"${id(1).value}."))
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
      assertEquals(config.mode, WorkRuntime.childrenMode.meet(WorkRuntime.childCeiling))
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
    val place = Place()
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
      val most = limits.budget + MemoryTree.room(limits.viewChars) + limits.tail(None).chars
      assertEquals(handle.memoryUse.map(_.budget), Some(most))
    }
  }

  test("Work: a turn that leaves the tail becomes lines of the memory, and the builder makes its summary") {
    // The tail has about 2,200 characters. A turn with a long output has about 1,350 characters, so one such turn
    // fits and two do not, and the first turn leaves the tail when the second one ends.
    val rest  = limits.budget + MemoryTree.room(limits.viewChars) + HarnessLimits.FixedChars
    val small = limits.copy(contextTokens = (rest + 2_200) / HarnessLimits.CharsPerToken)
    assert(small.tail(None).chars > 2_100 && small.tail(None).chars <= 2_200, small.tail(None).toString)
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
      val refused = Vector("httpGet", "rlm", "rlmBatched", "tell", "start", "sessions", "observe")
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
