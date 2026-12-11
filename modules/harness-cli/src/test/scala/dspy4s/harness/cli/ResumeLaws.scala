package dspy4s.harness.cli

import dspy4s.harness.Support
import dspy4s.harness.guest.JobStatus
import dspy4s.harness.host.{Behind, CatalogRow, Feed, HostError, SessionHandle}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*

import java.io.{BufferedReader, ByteArrayOutputStream, PrintStream, StringReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** The laws of a client that opens a session with a past (the report of 2026-12-03): with `--session` or `--resume`,
  * the terminal showed only the line "The session ... is open", so the person did not see what was done before. The
  * client must show the conversation of the session before its start: the messages of the person and the replies.
  */
class ResumeLaws extends munit.FunSuite:

  private def at(seq: Long, source: Source, entry: Entry): Logged =
    Logged(seq, Meta(1000L + seq, source, Taint.Trusted, true), entry)

  private def ask(seq: Long, text: String): Logged =
    at(seq, Source.User, Entry.Input(RequestId(s"r$seq"), text, Map.empty, Source.User))

  /** Two turns of the person and the model, before the start of the client. */
  private def past: Vector[Logged] =
    Vector(
      at(
        0,
        Source.Harness,
        Entry.Activated(Support.versions, Support.config(TurnKind.Chat, 3).copy(owner = Owner.User))
      ),
      ask(1, "FAKE-ASK-1"),
      at(2, Source.Harness, Entry.TurnStarted),
      at(3, Source.Harness, Entry.StepStarted(0)),
      at(4, Source.Harness, Entry.Acted("", "FAKE-REPLY-1", None)),
      at(5, Source.Harness, Entry.TurnEnded(TurnOutcome.Replied("FAKE-REPLY-1"))),
      ask(6, "FAKE-ASK-2"),
      at(7, Source.Harness, Entry.TurnStarted),
      at(8, Source.Harness, Entry.StepStarted(0)),
      at(9, Source.Harness, Entry.Acted("", "FAKE-REPLY-2", None)),
      at(10, Source.Harness, Entry.TurnEnded(TurnOutcome.Replied("FAKE-REPLY-2")))
    )

  /** The state of a host that opened the journal `past`: the next `seq` comes after the last entry, as for each session
    * that opens again.
    */
  private def state: SessionState = SessionState.initial.edit(nextSeq = 11L, lastTurn = 7L, position = Position.NoTurn)

  private val order = Vector("FAKE-ASK-1", "FAKE-REPLY-1", "FAKE-ASK-2", "FAKE-REPLY-2")

  /** True when each text of `order` is in `text`, in that order. */
  private def inOrder(text: String): Boolean =
    val places = order.map(text.indexOf)
    places.forall(_ >= 0) && places == places.sorted

  /** The number of times that `part` is in `text`. */
  private def count(text: String, part: String): Int = text.split(java.util.regex.Pattern.quote(part), -1).length - 1

  test("Resume: a plain client of a session with a past prints its messages and its replies, in order, each once") {
    val out = ByteArrayOutputStream()
    Cli.loop(PastHandle(past, state), BufferedReader(StringReader("/quit\n")), PrintStream(out, true, UTF_8)): Unit
    val text = String(out.toByteArray, UTF_8)
    assert(inOrder(text), text)
    Vector("FAKE-ASK-1", "FAKE-ASK-2").foreach(ask => assertEquals(count(text, ask), 1, text))
  }

  test("Resume: a rich client of a session with a past prints its messages and its replies, in order, each once") {
    val console = PastConsole()
    Cli.loop(PastHandle(past, state), console, script = false, desk = None, home = "/fake/home"): Unit
    val text = console.printed.asScala.mkString("\n")
    assert(inOrder(text), text)
    val lines = text.linesIterator.toVector
    Vector(1, 2).foreach { n =>
      val ask = s"FAKE-ASK-$n"
      assertEquals(count(text, ask), 1, text)
      assert(lines.sliding(4).contains(Vector("", s"› $ask", "", s"● FAKE-REPLY-$n")), text)
    }
  }

  test("Resume: a message that the person types after the start does not print again") {
    // The terminal shows the line that the person typed, so the client prints no copy of a new message.
    val live    = ask(11, "FAKE-NEW-ASK")
    val handle  = PastHandle(past, state, Vector(live))
    val console = PastConsole()
    Cli.loop(handle, console, script = false, desk = None, home = "/fake/home"): Unit
    val text = console.printed.asScala.mkString("\n")
    assertEquals(count(text, "FAKE-NEW-ASK"), 0, text)
  }

  test("Resume: a replay prints a message as the line that the person typed: the prompt mark, then the clean text") {
    val out = ByteArrayOutputStream()
    Cli.loop(PastHandle(past, state), BufferedReader(StringReader("/quit\n")), PrintStream(out, true, UTF_8)): Unit
    val lines = String(out.toByteArray, UTF_8).linesIterator.toVector
    assert(lines.contains("› FAKE-ASK-1") && lines.contains("› FAKE-ASK-2"), lines.mkString("\n"))
    // The prompt mark and both lines use the input background. The second line starts with two spaces.
    assertEquals(
      Screen.typed("FAKE\u001b]0;T\u0007-ASK\r\nFAKE-NEXT", Glyphs.unicode),
      Vector(
        Row(Vector(Span("› ", Tone.InputMark), Span("FAKE]0;T-ASK", Tone.Input))),
        Row.of("  FAKE-NEXT", Tone.Input)
      )
    )
    assertEquals(Screen.typed("FAKE-ASK", Glyphs.ascii).map(_.plain), Vector("> FAKE-ASK"))
  }

  test("Resume: /controller replays the message and the reply of the last turn of the session, and no turn before") {
    val out   = ByteArrayOutputStream()
    val desk  = ControllerDesk(PastHandle(past, state))
    val first = PastHandle(Vector.empty, SessionState.initial)
    val lines = BufferedReader(StringReader("/controller\n/quit\n"))
    Cli.loop(first, lines, PrintStream(out, true, UTF_8), desk = Some(desk)): Unit
    val text = String(out.toByteArray, UTF_8)
    assertEquals(count(text, "FAKE-ASK-2"), 1, text)
    assert(text.indexOf("FAKE-ASK-2") < text.indexOf("FAKE-REPLY-2"), text)
    assert(!text.contains("FAKE-ASK-1") && !text.contains("FAKE-REPLY-1"), text)
  }

/** A session with the journal `past` before the start of the client, as a host gives it: `read` gives the journal, and
  * the feed gives only the entries of `after`, which commit after the subscription. The feed then stays open.
  */
private final class PastHandle(past: Vector[Logged], now: SessionState, after: Vector[Logged] = Vector.empty)
    extends SessionHandle:
  def id: SessionId                                           = SessionId("fake-past")
  def send(command: Command): Either[HostError, Unit]         = Right(())
  def run(command : Command): Either[HostError, SessionState] = Right(now)
  def state: SessionState                                     = now
  def jobStatus: Map[EffectId, JobStatus]                     = Map.empty
  def read(seq    : Long): Vector[Logged]                     = (past ++ after).filter(_.seq > seq)
  def subscribe(capacity: Int): Feed                          =
    new Feed:
      private val queue                                          = ConcurrentLinkedQueue[Either[Behind, Logged]](after.map(Right(_)).asJava)
      def poll(waitMillis: Long): Option[Either[Behind, Logged]] =
        Option(queue.poll()).orElse { Thread.sleep(waitMillis.min(50)); None }
      def ended: Boolean = false
      def close(): Unit  = ()

/** A desk whose controller is `shown`. It has no row, and it opens and releases no session. */
private final class ControllerDesk(shown: SessionHandle) extends Desk:
  def rows: Vector[CatalogRow]                                                                             = Vector.empty
  def open(id  : SessionId): Either[HostError, SessionHandle]                                              = Left(HostError.Ended)
  def reopen(id: SessionId): Either[HostError, SessionHandle]                                              = Left(HostError.Ended)
  def controller: Either[HostError, SessionHandle]                                                         = Right(shown)
  def planOf(id: SessionId, outcome: SessionOutcome): Either[HostError, (ScopeState, Vector[ReleaseItem])] =
    Left(HostError.Ended)
  def release(id: SessionId, outcome: SessionOutcome, reason: String, confirm: ReleaseItem => Boolean)
      : Either[HostError, Vector[ReleaseStep]] = Left(HostError.Ended)

/** A rich console that reads `/quit` after a wait for the feed, and keeps each text and each row that it prints. */
private final class PastConsole extends ClientConsole:
  val printed: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue()
  @volatile private var reads                = 0

  override def rich: Boolean = true

  def read(): Typed =
    reads += 1
    if reads == 1 then
      // The printer gets time for the entries of the feed before the end of the loop.
      Thread.sleep(300)
      Typed.Text("/quit")
    else Typed.End

  def print(text: String): Unit = printed.add(text): Unit
