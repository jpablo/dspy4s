package dspy4s.harness.cli

import dspy4s.harness.Support
import dspy4s.harness.guest.Scope
import dspy4s.harness.host.{Behind, CatalogRow, Feed, HostError, SessionHandle, SessionStatus}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*

import java.io.{BufferedReader, ByteArrayOutputStream, PrintStream, StringReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** The laws of the client with a desk (CODE_HARNESS_DESIGN.md, 8.7): the lines of the controller and of the release,
  * and the switch between the sessions of a host.
  */
class DeskLaws extends munit.FunSuite:

  private val home = Path.of("/fake/home")
  private val cwd  = Path.of("/fake/work")

  private val worktree = Scope.Worktree("/fake/wt", "feature", "/fake/repo", "main")
  private val state    =
    ScopeState(worktree, Some("a1b2c3"), Some("a1b2c3"), clean = false, merged = false, owned = true, shared = false)
  private val remove = ReleaseItem.RemoveWorktree("/fake/repo", "/fake/wt")
  private val keep   = ReleaseItem.KeepRef("/fake/repo", "refs/archive/s2", "feature", "a1b2c3")
  private val delete = ReleaseItem.DeleteBranch("/fake/repo", "feature", "a1b2c3")

  /** The row of the session `s<n>`, with a message, a goal, and one file that it made. Its last entry is now, so the
    * loop of a client shows `now` in each zone.
    */
  private def row(n: Int): CatalogRow =
    CatalogRow(
      SessionId(s"s$n"),
      Owner.User,
      None,
      SessionStatus.Idle,
      4L,
      "/fake/wt",
      System.currentTimeMillis(),
      s"message $n",
      Some(s"goal $n"),
      Some(worktree),
      Ledger(Vector.empty, Vector(s"/fake/wt/f$n"), 2, None, None, Vector.empty)
    )

  /** A desk with the rows of `s2`, which the client shows first, `s3` and `s4`, and with the controller. As the desk of
    * a host, it has a row for each session, also for a session that has ended.
    */
  private final class FakeDesk extends Desk:
    val controllerHandle: NamedHandle                                = NamedHandle("controller")
    val other: NamedHandle                                           = NamedHandle("s3")
    val released: ConcurrentLinkedQueue[(SessionId, SessionOutcome)] = ConcurrentLinkedQueue()
    // The session whose feed ends at the end of its release, as the host ends a session after `Close`.
    @volatile var endsAtRelease: Option[NamedHandle]  = None
    val confirmed: ConcurrentLinkedQueue[ReleaseItem] = ConcurrentLinkedQueue()
    def rows: Vector[CatalogRow]                      = Vector(row(2), row(3), row(4))
    // The session s4 has ended: open says so, and reopen opens it.
    val ended: NamedHandle                                    = NamedHandle("s4")
    def open(id: SessionId): Either[HostError, SessionHandle] =
      if id == SessionId("s3") then Right(other)
      else if id == SessionId("s4") then Left(HostError.Ended)
      else Left(HostError.OpenFailed(s"no session ${id.value}"))
    def reopen(id: SessionId): Either[HostError, SessionHandle] =
      if id == SessionId("s4") then Right(ended) else Left(HostError.OpenFailed(s"no session ${id.value}"))
    def controller: Either[HostError, SessionHandle]   = Right(controllerHandle)
    def planOf(id: SessionId, outcome: SessionOutcome) = Right((state, Vector(remove, keep, delete)))
    // The scope has changes, so only the removal of the worktree is irreversible: the ref keeps the branch.
    def release(id: SessionId, outcome: SessionOutcome, reason: String, confirm: ReleaseItem => Boolean) =
      released.add((id, outcome)): Unit
      if id.value == "controller" then Left(HostError.Refused("the controller never ends"))
      else
        Right(Vector(remove, keep, delete).map { item =>
          if item != remove then ReleaseStep(item, ReleaseResult.Done)
          else
            confirmed.add(item): Unit
            ReleaseStep(item, if confirm(item) then ReleaseResult.Done else ReleaseResult.Skipped("no confirmation"))
        }).map { steps =>
          // The printer of the client polls each 50 ms at most, so it sees the end before the release returns.
          endsAtRelease.filter(_.id == id).foreach { handle =>
            handle.end()
            Thread.sleep(300)
          }
          steps
        }

  /** Runs the loop of a client of `NamedHandle("s2")` with `desk` and the lines `lines`, and gives its output. */
  private def run(lines: String, desk: Option[Desk]): String =
    val out = ByteArrayOutputStream()
    Cli.loop(NamedHandle("s2"), BufferedReader(StringReader(lines)), PrintStream(out, true, UTF_8), desk = desk): Unit
    String(out.toByteArray, UTF_8)

  test("Desk: parseLine reads /close with an outcome, /sessions, /open ID and /controller") {
    assertEquals(parseLine("/close merged"), Line.Close(SessionOutcome.Merged, "the person closed the session"))
    assertEquals(parseLine("/close parked"), Line.Close(SessionOutcome.Parked, "the person closed the session"))
    assertEquals(
      parseLine("/close abandoned the plan changed"),
      Line.Close(SessionOutcome.Abandoned("the plan changed"), "the plan changed")
    )
    parseLine("/close replaced s9") match
      case Line.Close(SessionOutcome.Replaced(SessionId("s9")), _) => ()
      case other                                                   => fail(other.toString)
    assertEquals(parseLine("/close abandoned"), Line.Unknown("/close abandoned"))
    assertEquals(parseLine("/sessions"), Line.Sessions)
    assertEquals(parseLine("/open s3"), Line.Open(SessionId("s3")))
    assertEquals(parseLine("/controller"), Line.Controller)
    assert(helpText.contains("/open ID") && helpText.contains("/controller"), helpText)
  }

  test("Desk: --controller gives the controller flag, and --controller with --session gives an error") {
    assertEquals(CliArgs.parse(Vector("--controller"), home, cwd).map(_.controller), Right(true))
    assert(CliArgs.parse(Vector("--controller", "--session", "s1"), home, cwd).isLeft)
    assert(CliArgs.usage.contains("--controller"))
  }

  test("Desk: /sessions gives ~ for a folder under the home folder of the client") {
    val out   = ByteArrayOutputStream()
    val lines = BufferedReader(StringReader("/sessions\n/quit\n"))
    Cli.loop(
      NamedHandle("s2"),
      PlainConsole(lines, PrintStream(out, true, UTF_8)),
      false,
      Some(FakeDesk()),
      "/fake"
    ): Unit
    val output = String(out.toByteArray, UTF_8)
    assert(output.contains("~/wt (3)"), output)
  }

  test("Desk: planText marks each irreversible item") {
    val plan = planText(state, Vector(remove, keep, delete)).linesIterator.toVector
    assertEquals(plan.size, 3)
    assert(plan(0).contains("(irreversible)"), plan(0))
    assert(!plan(1).contains("(irreversible)") && !plan(2).contains("(irreversible)"), plan.toString)
    assert(planText(state, Vector.empty).nonEmpty)
  }

  test("Desk: with no desk, /sessions and /open print that the client shows one session, and send no command") {
    val output = run("/sessions\n/open s3\n/quit\n", None)
    assert(output.contains("one session"), output)
  }

  test(
    "Desk: with a desk, /sessions prints a line for each session, /open shows the other session, and /controller the controller"
  ) {
    val desk   = FakeDesk()
    val output = run("/sessions\n/open s3\nfor s3\n/controller\nfor the controller\n/quit\n", Some(desk))
    assert(output.contains("3 sessions in 1 folder, the newest first:"), output)
    Vector(2, 3, 4).foreach(n => assert(output.contains(s"  s$n  now  message $n (1 file made)"), output))
    assert(output.contains(SessionList.DeskHint), output)
    assert(output.contains("FAKE-s3") && output.contains("FAKE-controller"), output)
    assertEquals(desk.other.texts, Vector("for s3"))
    assertEquals(desk.controllerHandle.texts, Vector("for the controller"))
  }

  test("Desk: with a desk, /close OUTCOME prints the plan, asks for each irreversible item, and runs the release") {
    val desk   = FakeDesk()
    val output = run("/close abandoned not needed\nno\n/quit\n", Some(desk))
    assert(output.contains("(irreversible)"), output)
    assertEquals(desk.released.asScala.toVector, Vector((SessionId("s2"), SessionOutcome.Abandoned("not needed"))))
    assertEquals(desk.confirmed.asScala.toVector, Vector(remove))
    assert(output.contains("no confirmation"), output)
  }

  test("Desk: after /close of the session that the client shows, the client shows the controller and goes on") {
    val desk  = FakeDesk()
    val shown = NamedHandle("s2")
    desk.endsAtRelease = Some(shown)
    val out   = ByteArrayOutputStream()
    val lines = "/close abandoned not needed\nno\nafter the close\n/quit\n"
    val clean = Cli.loop(shown, BufferedReader(StringReader(lines)), PrintStream(out, true, UTF_8), desk = Some(desk))
    val text  = String(out.toByteArray, UTF_8)
    assert(clean, text)
    assert(text.contains("The client shows the session controller."), text)
    assertEquals(desk.controllerHandle.texts, Vector("after the close"), text)
    assertEquals(shown.texts, Vector.empty, text)
  }

  test("Desk: a message of another session names the session, and the end names its outcome and its reason once") {
    // The message holds its sender, and its meta has the same source.
    def from(sender: Source): Logged =
      val row = Support.logOf(1000L, Entry.Input(RequestId("r1"), "FAKE-REPORT", Map.empty, sender)).head
      row.copy(meta = row.meta.copy(source = sender))
    val text = entryText(from(Source.Child(SessionId("s9"))))
    assertEquals(text, Some("[the session s9] FAKE-REPORT"))
    val controller = entryText(from(Source.Controller))
    assertEquals(controller, Some("[the controller] FAKE-REPORT"))
    def ended(outcome: SessionOutcome, reason: String): String =
      entryText(Support.logOf(1000L, Entry.Ended(outcome, reason)).head).getOrElse(fail("no text"))
    assertEquals(
      ended(SessionOutcome.Abandoned("not needed"), "not needed"),
      "The session ended: abandoned, not needed."
    )
    assertEquals(ended(SessionOutcome.Merged, "FAKE"), "The session ended: merged, FAKE.")
    assertEquals(ended(SessionOutcome.Parked, "FAKE"), "The session ended: parked, FAKE.")
    assertEquals(ended(SessionOutcome.Replaced(SessionId("s5")), "FAKE"), "The session ended: replaced by s5, FAKE.")
  }

  test("Desk: a line of /sessions says 1 file made, N files made for each other number, and nothing with no file") {
    def line(made: Vector[String]): String =
      val one = row(2).copy(ledger = row(2).ledger.copy(made = made))
      SessionList.deskText(SessionList.of(Vector(one), Vector.empty, home, 0L, java.time.ZoneOffset.UTC)).linesIterator
        .toVector(3)
    assertEquals(line(Vector("/fake/a")), "  s2  now  message 2 (1 file made)")
    assertEquals(line(Vector("/fake/a", "/fake/b")), "  s2  now  message 2 (2 files made)")
    assertEquals(line(Vector.empty), "  s2  now  message 2")
  }

  test("Desk: /reopen ID reads, and an id of /open, /reopen or /close replaced that is not valid is not a command") {
    assertEquals(parseLine("/reopen s4"), Line.Reopen(SessionId("s4")))
    Vector("/open ../x", "/reopen /tmp/x", "/close replaced -x").foreach { line =>
      parseLine(line) match
        case Line.Unknown(_) => ()
        case other           => fail(s"$line gives $other")
    }
    assert(helpText.contains("/reopen ID"), helpText)
  }

  test("Desk: --session with an id that is not valid gives an error with the usage") {
    Vector("../x", "/tmp/x", "a b").foreach { bad =>
      assert(CliArgs.parse(Vector("--session", bad), home, cwd).isLeft, bad)
    }
  }

  test("Desk: openRefusal refuses --session of a session whose owner is a session, and no other") {
    def row(owner: Owner) =
      dspy4s.harness.host.CatalogRow(
        SessionId("s2"),
        owner,
        None,
        dspy4s.harness.host.SessionStatus.Idle,
        3L,
        "/w/s2",
        0L,
        ""
      )
    assert(openRefusal(Some(row(Owner.Session(SessionId("controller"))))).nonEmpty)
    assertEquals(openRefusal(Some(row(Owner.User))), None)
    assertEquals(openRefusal(None), None)
  }

  test("Desk: /open of a session that has ended says so and names /reopen, and /reopen shows it") {
    val desk   = FakeDesk()
    val output = run("/open s4\n/reopen s4\nfor s4\n/quit\n", Some(desk))
    assert(output.contains("/reopen"), output)
    assert(output.contains("FAKE-s4"), output)
    assertEquals(desk.ended.texts, Vector("for s4"))
  }

  // In the live check of 2026-11-17, /open 11e8a3b5 gave "no session 11e8a3b5", but --session takes the start of an id.
  test("Desk: /open and /reopen take the start of an id that only one card has, as --session does") {
    val long  = NamedHandle("fake-4711-long")
    val ended = NamedHandle("fake-5822-ended")
    val desk  = new Desk:
      def rows: Vector[CatalogRow] =
        Vector("fake-4711-long", "fake-5822-ended", "fake-4799-other").map(id => row(2).copy(session = SessionId(id)))
      def open(id: SessionId): Either[HostError, SessionHandle] =
        if id == long.id then Right(long)
        else if id == ended.id then Left(HostError.Ended)
        else Left(HostError.OpenFailed(s"no session ${id.value}"))
      def reopen(id: SessionId): Either[HostError, SessionHandle] =
        if id == ended.id then Right(ended) else Left(HostError.OpenFailed(s"no session ${id.value}"))
      def controller: Either[HostError, SessionHandle] =
        Right(NamedHandle("controller"))
      def planOf(id: SessionId, outcome: SessionOutcome): Either[HostError, (ScopeState, Vector[ReleaseItem])] =
        Left(HostError.OpenFailed("no plan"))
      def release(id: SessionId, outcome: SessionOutcome, reason: String, confirm: ReleaseItem => Boolean)
          : Either[HostError, Vector[ReleaseStep]] = Left(HostError.OpenFailed("no release"))
    val output = run("/open fake-471\nfor long\n/reopen fake-58\nfor ended\n/open fake-4\n/quit\n", Some(desk))
    assertEquals(long.texts, Vector("for long"))
    assertEquals(ended.texts, Vector("for ended"))
    assert(output.contains("2 sessions have an id that starts with fake-4"), output)
    assert(output.contains("/sessions lists them"), output)
  }

  /** Runs the loop of a client of `shown` with `desk`, the lines `lines` and a way back that names the session, and
    * gives the lines of its output.
    */
  private def withBack(lines: String, desk: Option[Desk], shown: NamedHandle = NamedHandle("s2")): Vector[String] =
    val out = ByteArrayOutputStream()
    val in  = BufferedReader(StringReader(lines))
    Cli.loop(shown, in, PrintStream(out, true, UTF_8), desk = desk, back = h => Some(s"BACK ${h.id.value}")): Unit
    String(out.toByteArray, UTF_8).linesIterator.toVector

  test("Desk: at its end, the client prints the way back to the session that it shows, as its last line") {
    assertEquals(withBack("/quit\n", Some(FakeDesk())).lastOption, Some("BACK s2"))
    // The end of the input also ends the client.
    assertEquals(withBack("", Some(FakeDesk())).lastOption, Some("BACK s2"))
    assertEquals(withBack("/open s3\n/quit\n", Some(FakeDesk())).lastOption, Some("BACK s3"))
    assertEquals(withBack("/controller\n/quit\n", Some(FakeDesk())).lastOption, Some("BACK controller"))
    assertEquals(withBack("/quit\n", None).lastOption, Some("BACK s2"))
    // A client with no way back prints no line for it.
    assert(!run("/quit\n", Some(FakeDesk())).contains("BACK"))
  }

  test("Desk: after /close of the session that the client shows, the client names /reopen for that session") {
    val desk  = FakeDesk()
    val shown = NamedHandle("s2")
    desk.endsAtRelease = Some(shown)
    val lines = withBack("/close abandoned not needed\nno\n/quit\n", Some(desk), shown)
    assert(lines.contains("To go back to the session s2, type /reopen s2."), lines.mkString("\n"))
    assertEquals(lines.lastOption, Some("BACK controller"))
    // A release that does not run ends no session, so the client names no /reopen.
    val kept = withBack("/controller\n/close merged\n/quit\n", Some(FakeDesk()))
    assert(!kept.exists(_.contains("/reopen")), kept.mkString("\n"))
  }

  test("Desk: the way back of a client reads the owner of the session from the catalog, and its end from its state") {
    def row(name: String, owner: Owner): CatalogRow =
      CatalogRow(SessionId(name), owner, None, SessionStatus.Idle, 3L, "/fake/wt", 1000L, "first")
    val rows = Vector(row("s2", Owner.Session(SessionId("controller"))), row("s5", Owner.User))
    val cli  = CliArgs(cwd, home.resolve(".dspy4s/harness"), None)
    val back = Cli.backOf(() => rows, cli, home)
    val s2   = NamedHandle("s2")
    assertEquals(
      back(s2),
      Some("To go back to this session, run \"dspy4s-harness --controller\" and type \"/open s2\".")
    )
    s2.end()
    assertEquals(
      back(s2),
      Some("To go back to this session, run \"dspy4s-harness --controller\" and type \"/reopen s2\".")
    )
    assertEquals(back(NamedHandle("s5")), Some("To go back to this session, run: dspy4s-harness --session s5"))
    assertEquals(back(NamedHandle("s6")), Some("To go back to this session, run: dspy4s-harness --session s6"))
    assertEquals(
      back(NamedHandle("controller")),
      Some("To go back to the controller, run: dspy4s-harness --controller")
    )
  }

  test("Desk: /close while the client shows the controller prints that the controller never ends") {
    val desk   = FakeDesk()
    val output = run("/controller\n/close merged\n/quit\n", Some(desk))
    assert(output.contains("never ends"), output)
  }

/** A session for the laws of the desk: its feed gives one `Acted` with the text `FAKE-<name>`, and `send` and `run`
  * keep the text of each `Send`.
  */
private final class NamedHandle(name: String) extends SessionHandle:
  private val sent  = ConcurrentLinkedQueue[String]()
  private val reply = Support.logOf(1000L, Entry.Acted("", s"FAKE-$name", None)).head

  def texts: Vector[String] = sent.asScala.toVector

  def id: SessionId                                          = SessionId(name)
  def send(command: Command): Either[HostError, Unit]        = run(command).map(_ => ())
  def run(command: Command): Either[HostError, SessionState] =
    command match
      case Command.Send(_, text, _) => sent.add(text): Unit
      case _                        => ()
    Right(state)
  @volatile private var closedFlag = false

  /** The end of the session: its feed ends, and its state is closed. */
  def end(): Unit = closedFlag = true

  def state: SessionState                                                            = SessionState.initial.edit(closed = closedFlag)
  def jobStatus: Map[dspy4s.harness.kernel.EffectId, dspy4s.harness.guest.JobStatus] = Map.empty
  def read(after: Long): Vector[Logged]                                              = Vector(reply).filter(_.seq > after)
  def subscribe(capacity: Int): Feed                                                 =
    new Feed:
      private val queue                                          = ConcurrentLinkedQueue[Either[Behind, Logged]](java.util.List.of(Right(reply)))
      def poll(waitMillis: Long): Option[Either[Behind, Logged]] =
        Option(queue.poll()).orElse { Thread.sleep(waitMillis.min(50)); None }
      def ended: Boolean = closedFlag
      def close(): Unit  = ()
