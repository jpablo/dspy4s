package dspy4s.harness.host

import dspy4s.core.contracts.{History, RuntimeContext}
import dspy4s.core.prompt.Doc
import dspy4s.harness.{
  ApiText, Harness, HarnessLimits, HarnessManual, PolicyAdapter, PolicyInput, PolicyStep, ProjectFiles
}
import dspy4s.harness.ScriptLm
import dspy4s.harness.Models.{policy, withModel}
import dspy4s.lm.contracts.LmRequest
import dspy4s.programs.strategies.Predict
import dspy4s.harness.guest.{Access, Mode}
import dspy4s.harness.kernel.*

import java.nio.file.Path

/** The laws of the task of a work session as typed parts (`WorkTask`, docs/signatures/PROMPT_FORMS.md):
  *
  *   - The text is the same as the text of the builders before the parts, for each kind of task. `Old` keeps those
  *     builders as the specification, and the laws compare each combination of the inputs.
  *   - The outline names each part, and the span of each part covers its text.
  */
class WorkTaskLaws extends munit.FunSuite:

  private val limits = HarnessLimits(steps = 3)

  /** The builders of the task before `WorkTask` (2026-11-28), with no change. */
  private object Old:

    def section(parts: Vector[ProjectFiles.Part]): String =
      if parts.isEmpty then ""
      else
        val head =
          "The files of the project, as they were when this session started. read(path) gives a file as it is now."
        (head +: parts.map(block)).mkString("\n\n")

    private def block(part: ProjectFiles.Part): String =
      val about =
        if part.name == ProjectFiles.Agents then
          s"${part.name} holds the instructions of the person for agents in this project. Do what it says when it " +
            "agrees with the rules above."
        else s"${part.name} describes the project."
      val body = if part.text.endsWith("\n") then part.text else part.text + "\n"
      val note =
        if part.text.length == part.size then ""
        else
          s"[The file has ${grouped(part.size)} characters, and this part has the first ${grouped(part.text.length)}. " +
            s"read(\"${part.name}\") gives all of it.]\n"
      s"$about\n\n----- ${part.name} -----\n$body$note----- end of ${part.name} -----"

    private def grouped(n: Int): String = "%,d".formatLocal(java.util.Locale.ROOT, n)

    // The id of the session came later (the live session 3e49e531, 2026-12-03). It is the only change.
    def chatTask(
        session: SessionId,
        scope  : Path,
        shell  : String,
        project: String  = "",
        asks   : Boolean = false,
        manual : Boolean = true
    ): String =
      val files    = if project.isEmpty then "" else s"\n\n$project"
      val approval = if asks then s" ${Controller.approvalRule}" else ""
      val commands = if manual then s"\n\n${Manual.forWork}" else ""
      s"The folder of the session: $scope. The id of the session: ${session.value}.$approval\n\n$shell$files$commands"

    def controllerTask(home: Path): String =
      s"The home of the person: $home. ${Controller.approvalRule}\n\n${Manual.forController}"

    def taskOf(
        session: SessionId,
        config : SessionConfig,
        scope  : Path,
        shell  : String,
        project: String  = "",
        owes   : Boolean = true,
        looping: Boolean = false
    ): String =
      if session == Controller.id then controllerTask(scope)
      else
        val ofPerson = config.owner match
          case Owner.Session(_) => false
          case _                => true
        val chat =
          chatTask(session, scope, shell, project, config.guard.rules.exists(_.verdict == Verdict.Ask), ofPerson)
        (config.owner, config.goal) match
          case (Owner.Session(_), Some(goal)) if looping =>
            val owner =
              "Another session started this session, and it gets a report when the goal loop of this session ends. " +
                s"${WorkRuntime.LoopRule} When you complete the goal, write a cell that calls submit with the result " +
                "as one String, for example submit(\"The file has 42 lines.\")."
            s"$chat\n\nThe goal of the session: $goal\n\n$owner"
          case (Owner.Session(_), Some(goal)) =>
            val owner =
              if owes then
                "Another session started this session, and it gets a report at the end of each turn. When you " +
                  "complete the work, write a cell that calls submit with the result as one String, for example " +
                  "submit(\"The file has 42 lines.\"). A reply with no cell does not give the result to the other " +
                  "session."
              else
                "Another session started this session. It does not wait for a result now, so this turn gives it no " +
                  "report. A step with no code ends the turn, and its text is the reply to the person."
            s"$chat\n\nThe goal of the session: $goal\n\n$owner"
          case (_, Some(goal)) =>
            val loop = if looping then s"\n\n${WorkRuntime.LoopRule}" else ""
            s"$chat\n\nThe goal of the session: $goal$loop"
          case _ => chat

  // ── The inputs ──

  private val scopes = Vector(Path.of("/tmp/fake-scope"), Path.of("/tmp/fake project"))
  private val shells = Vector("FAKE-SHELL", "A command has no network. A command can change files only here.")

  private val projects: Vector[Vector[ProjectFiles.Part]] = Vector(
    Vector.empty,
    Vector(ProjectFiles.Part(ProjectFiles.Agents, "Use Scala 3.\n", 13)),
    Vector(ProjectFiles.Part(ProjectFiles.Agents, "Use Scala 3.", 12), ProjectFiles.Part("README.md", "# x\n", 4)),
    Vector(ProjectFiles.Part("README.md", "The start of a long file.\n", 9_000))
  )

  private def configs(scope: Path): Vector[SessionConfig] =
    val mine  = WorkRuntime.config(scope, "fake-model", limits)
    val asks  = mine.copy(guard = WorkRuntime.defaultGuard(Mode.local.copy(network = Access.Full)))
    val goals = Vector(None, Some("Fix the fake build"))
    for
      base  <- Vector(mine, asks)
      owner <- Vector(base.owner, Owner.Session(Controller.id))
      goal  <- goals
    yield base.copy(owner = owner, goal = goal)

  private val sessions = Vector(SessionId("fake-1"), Controller.id)

  // ── The text ──

  test("WorkTask: the text of each task is the text of the builders before the parts") {
    val checked =
      for
        scope   <- scopes
        shell   <- shells
        project <- projects
        config  <- configs(scope)
        session <- sessions
        owes    <- Vector(true, false)
        looping <- Vector(true, false)
      yield
        val now    = WorkRuntime.taskOf(session, config, scope, shell, project, owes, looping)
        val before = Old.taskOf(session, config, scope, shell, Old.section(project), owes, looping)
        assertEquals(now, before, s"$session $config $owes $looping")
        now
    assertEquals(checked.size, 2 * 2 * 4 * 8 * 2 * 2 * 2)
    assert(checked.exists(_.contains(Controller.approvalRule)) && checked.exists(_.contains(WorkRuntime.LoopRule)))
  }

  test("WorkTask: the section of the files and the task of the controller are the texts of the builders before") {
    projects.foreach(project => assertEquals(ProjectFiles.section(project), Old.section(project)))
    scopes.foreach(home => assertEquals(Controller.task(home), Old.controllerTask(home)))
    scopes.foreach(scope =>
      shells.foreach(shell =>
        projects.foreach(project =>
          Vector(true, false).foreach(asks =>
            assertEquals(
              WorkRuntime.chatTask(SessionId("fake-1"), scope, shell, project, asks),
              Old.chatTask(SessionId("fake-1"), scope, shell, Old.section(project), asks)
            )
          )
        )
      )
    )
  }

  // ── The outline ──

  /** The text of each span of `doc`, by its path. */
  private def parts(doc: Doc): Map[Vector[String], String] =
    doc.outline.map(s => s.path -> doc.layout.substring(s.start, s.end)).toMap

  test("WorkTask: the outline names each part of a chat task, and each span covers the text of its part") {
    val scope  = scopes.head
    val asks   = configs(scope).filter(_.goal.isDefined).find(_.guard.rules.exists(_.verdict == Verdict.Ask))
    val config = asks.map(_.copy(owner = Owner.Session(Controller.id))).getOrElse(fail("no config that asks"))
    val task   = WorkRuntime.taskParts(SessionId("fake-1"), config, scope, shells(1), projects(2), looping = true)
    val doc    = WorkTask.render.render(task)
    val found  = parts(doc)
    assertEquals(
      doc.outline.map(_.path),
      Vector(
        Vector("folder"),
        Vector("id"),
        Vector("approval"),
        Vector("shell"),
        Vector("project"),
        Vector("project", "AGENTS.md"),
        Vector("project", "README.md"),
        Vector("goal"),
        Vector("goal", "text"),
        Vector("goal", "rule")
      )
    )
    assertEquals(found(Vector("folder")), s"The folder of the session: $scope.")
    assertEquals(found(Vector("id")), "The id of the session: fake-1.")
    assertEquals(found(Vector("approval")), Controller.approvalRule)
    assertEquals(found(Vector("shell")), shells(1))
    assertEquals(found(Vector("project")), ProjectFiles.section(projects(2)))
    assert(found(Vector("project", "AGENTS.md")).startsWith("AGENTS.md holds the instructions"), found.toString)
    assertEquals(found(Vector("goal", "text")), "The goal of the session: Fix the fake build")
    assertEquals(found(Vector("goal", "rule")), WorkTask.ruleText(WorkTask.GoalRule.AfterLoop))
    assert(Doc.wellFormed(doc))
  }

  test("WorkTask: a task with no approval, no files and no goal has no span for them") {
    val scope = scopes.head
    val plain = configs(scope).head.copy(guard = Guard.allowAll)
    val task  = WorkRuntime.taskParts(SessionId("fake-1"), plain, scope, shells.head)
    assertEquals(
      WorkTask.render.render(task).outline.map(_.path),
      Vector(Vector("folder"), Vector("id"), Vector("shell"), Vector("commands"))
    )
  }

  // The request of 2026-12-01 (session 824430d9): the model explains the harness to the person. The person talks to
  // the controller and to a work session of the person, and the manual tells the model which kind of session it is. A
  // session of another session gets no manual, so its calls do not pay for it.
  test(
    "WorkTask: a session of the person has the manual of a work session, and a session of another session has none"
  ) {
    for
      scope   <- scopes
      config  <- configs(scope)
      session <- sessions
      looping <- Vector(true, false)
    do
      val text = WorkRuntime.taskOf(session, config, scope, "FAKE-SHELL", looping = looping)
      if session == Controller.id then
        assert(text.contains(Manual.forController) && text.contains("This session is the controller."), text)
      else
        val ofPerson = config.owner match
          case Owner.Session(_) => false
          case _                => true
        assertEquals(text.contains(Manual.forWork), ofPerson, text)
        assert(!text.contains(Manual.forController), text)
    assert(Manual.forWork.contains("This session is a work session"), Manual.forWork)
  }

  // The request of 2026-12-02: the manual in the task is a short core, and the model reads a page of the full manual
  // with manual(topic) when the person asks. So the core names each page.
  test("WorkTask: the manual of each kind of session names each page of the full manual and how to read it") {
    Vector(Manual.forController, Manual.forWork).foreach { text =>
      assert(text.contains("manual()") && text.contains("manual(\"sessions/Scopes\")"), text)
      HarnessManual.pages.foreach(page =>
        assert(text.contains(s"${page.name}: ${page.title}"), s"${page.name}:\n$text")
      )
    }
  }

  // Phase 2 of the manual (the request of 2026-12-02): the manual tells the model which commands of the client a cell
  // runs with command(line), and that a change waits for /allow.
  test("WorkTask: the manual of each kind of session names the commands that a cell can run, and the approval") {
    Vector(Manual.forController, Manual.forWork).foreach { text =>
      Vector(
        "command(line)",
        "/status",
        "/reasoning LEVEL",
        "/reasoning-display",
        "/goal set TEXT",
        "/goal off",
        "/inspect",
        "/allow"
      )
        .foreach(word => assert(text.contains(word), s"$word:\n$text"))
    }
  }

  test("WorkTask: the outline of the task of the controller names the home, the approval rule and the commands") {
    val doc = WorkTask.render.render(WorkTask.Control(scopes.head.toString))
    assertEquals(
      parts(doc),
      Map(
        Vector("home")     -> s"The home of the person: ${scopes.head}.",
        Vector("approval") -> Controller.approvalRule,
        Vector("commands") -> Manual.forController
      )
    )
  }

  // ── Round 5: the work task on the boundary (docs/signatures/PROMPT_FORMS.md, 7.8) ──

  /** Each task of the combinations of the inputs above, with the parts of `taskParts`. */
  private def tasks: Vector[WorkTask] =
    for
      scope   <- scopes
      shell   <- shells
      project <- projects
      config  <- configs(scope)
      session <- sessions
      owes    <- Vector(true, false)
      looping <- Vector(true, false)
    yield WorkRuntime.taskParts(session, config, scope, shell, project, owes, looping)

  private def base: PolicyInput[String] =
    PolicyInput("", ApiText("FAKE-API", Vector.empty), "FAKE-MEMORY", "FAKE-STATUS", "FAKE-OBSERVATION", History.empty)

  /** The request of one call of `leaf` with `input`, through the adapter of a call to the policy. */
  private def requestWith[T](leaf: Predict[PolicyInput[T], PolicyStep], input: PolicyInput[T]): LmRequest =
    val model = ScriptLm(policy("FAKE-DONE", None))
    withModel(model) {
      leaf(input)(using PolicyAdapter.around(summon[RuntimeContext])).fold(e => fail(e.message), identity): Unit
    }
    model.requests.headOption.getOrElse(fail("no request"))

  test("H1 a work task gives the bytes of the request of a String task with its text") {
    val typed = Predict(Harness.policySignature[WorkTask](WorkRuntime.instructions), name = Some("policy"))
    val plain = Predict(Harness.policySignature[String](WorkRuntime.instructions), name = Some("policy"))
    val all   = tasks
    all.foreach { task =>
      val text = WorkTask.render.render(task).layout
      assertEquals(
        requestWith(typed, base.copy(task = task)),
        requestWith(plain, base.copy(task = text)),
        task.toString
      )
    }
    assertEquals(all.size, 2 * 2 * 4 * 8 * 2 * 2 * 2)
  }

  test("H3 the policy input of a work task has a round trip") {
    val signature = Harness.policySignature[WorkTask](WorkRuntime.instructions)
    tasks.foreach { task =>
      val input = base.copy(task = task)
      assertEquals(signature.inputShape.decode(signature.inputShape.encode(input)), Right(input), task.toString)
    }
    // The output `code` has the form of an optional `Code` (docs/signatures/PROMPT_FORMS.md, 7.9).
    assertEquals(signature.view.forms.keySet, Set("task", "apiReference", "code"))
  }
