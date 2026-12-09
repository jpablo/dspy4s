package dspy4s.harness.cli

import dspy4s.harness.Support
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.host.SessionDefaults
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*

import java.nio.file.Path

/** The laws of the context strategy in the client (CODE_HARNESS_CONTEXT.md, 8.1, rule 9): the flag `--strategy NAME` of
  * a new session, the command `/strategy NAME` of a live session, and the line of a `StrategyChanged`.
  */
class StrategyCliLaws extends munit.FunSuite:

  private val home = Path.of("/tmp/fake-home")
  private val here = Path.of("/tmp")

  private def at(seq: Int, source: Source, entry: Entry): Logged =
    Logged(seq.toLong, Meta(0L, source, Taint.Trusted, true), entry)

  /** A work session of the person with the strategy `strategy`. */
  private def session(strategy: StrategyName): SessionState =
    val config = Support.config(TurnKind.Chat, 3).copy(owner = Owner.User, strategy = strategy)
    folded(Vector(at(0, Source.Harness, Entry.Activated(Support.versions, config))))

  private def parse(args: String*): Either[String, CliArgs] = CliArgs.parse(args.toVector, home, here)

  test("Strategy client: --strategy NAME takes each name of a strategy in any case, and refuses another name") {
    assertEquals(parse("--strategy", "PrefixSummary").map(_.strategy), Right(Some(StrategyName.PrefixSummary)))
    assertEquals(parse("--strategy", "memorytree").map(_.strategy), Right(Some(StrategyName.MemoryTree)))
    assertEquals(parse("--strategy", "WINDOW", "--session", "abc").map(_.strategy), Right(Some(StrategyName.Window)))
    assertEquals(parse().map(_.strategy), Right(None))
    val refused = parse("--strategy", "tree")
    assert(
      refused.left.exists(e =>
        e.contains("tree") && e.contains("Window") && e.contains("PrefixSummary") && e.contains("MemoryTree") &&
          e.contains(CliArgs.usage)
      ),
      refused
    )
    for args <- Vector(Vector("--list", "--strategy", "Window"), Vector("--inspect", "--strategy", "Window")) do
      assert(CliArgs.parse(args, home, here).isLeft, args.toString)
  }

  test("Strategy client: a new session gets the strategy of --strategy, else the strategy of the settings") {
    val settings = SessionDefaults().copy(workStrategy = StrategyName.MemoryTree)
    assertEquals(parse().map(Cli.newStrategy(_, settings)), Right(StrategyName.MemoryTree))
    assertEquals(parse("--strategy", "Window").map(Cli.newStrategy(_, settings)), Right(StrategyName.Window))
  }

  test("Strategy client: /strategy and /strategy NAME parse, and a line with two names does not") {
    assertEquals(parseLine("/strategy"), Line.Strategy(None))
    assertEquals(parseLine("/strategy MemoryTree"), Line.Strategy(Some("MemoryTree")))
    assertEquals(parseLine("/strategy a b"), Line.Unknown("/strategy a b"))
  }

  test("Strategy client: /strategy NAME gives ChangeStrategy, and another name gives an error with the names") {
    val s              = session(StrategyName.Window)
    def of(line: Line) = commandsFor(line, s, RequestId("r"))
    assertEquals(
      of(Line.Strategy(Some("prefixsummary"))),
      Right(Vector(Command.ChangeStrategy(StrategyName.PrefixSummary)))
    )
    assertEquals(of(Line.Strategy(None)), Right(Vector.empty))
    val refused = of(Line.Strategy(Some("tree")))
    assert(refused.left.exists(e => e.contains("tree") && e.contains("MemoryTree")), refused)
  }

  test("Strategy client: /strategy NAME with the strategy of the session says so, and another strategy is a change") {
    val s = session(StrategyName.Window)
    assertEquals(
      noChange(Line.Strategy(Some("window")), s),
      Some("The context strategy of the session is already Window.")
    )
    assertEquals(noChange(Line.Strategy(Some("MemoryTree")), s), None)
    assertEquals(noChange(Line.Strategy(Some("tree")), s), None)
  }

  test("Strategy client: /strategy gives the strategy of the session, and what each strategy keeps") {
    val text = strategyText(session(StrategyName.PrefixSummary))
    assert(text.startsWith("The context strategy of the session is PrefixSummary."), text)
    for name <- StrategyName.values do assert(text.contains(s"  $name: "), text)
    assert(text.contains("/strategy NAME"), text)
  }

  test("Strategy client: the terminal shows a StrategyChanged in one line") {
    val changed = at(1, Source.User, Entry.StrategyChanged(StrategyName.MemoryTree))
    val words   = "The context strategy of the session is now MemoryTree. The next step uses it."
    assertEquals(entryText(changed), Some(words))
    val look = Look(Detail.Compact, ReasoningView.Off, Glyphs.ascii)
    val rows = Screen.after(Screen.empty, changed, look)._2.map(_.plain)
    assert(rows.exists(_.contains(words)), rows.toString)
  }

  test("Strategy client: --help, /help and the manual name the flag and the command") {
    assert(CliArgs.usage.contains("--strategy NAME"), CliArgs.usage)
    assert(commandHelp.exists(_._1 == "/strategy [NAME]"), commandHelp.toString)
  }
