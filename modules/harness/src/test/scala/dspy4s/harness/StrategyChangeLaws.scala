package dspy4s.harness

import dspy4s.core.contracts.{DspyError, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.guest.{Access, Mode, StrategyName}
import dspy4s.harness.kernel.{Command, Entry, Logged, Source}
import dspy4s.harness.repl.{Bindings, ScalaRepl}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature

import scala.jdk.CollectionConverters.*

import Models.*

/** The laws of a change of the context strategy in a live session (CODE_HARNESS_CONTEXT.md, 8.1, rule 9): the next call
  * to the policy projects with the strategy of the configuration of the session, also in the same turn. A strategy that
  * the session cannot use fails the call with its reason, and the call makes no model call.
  */
class StrategyChangeLaws extends munit.FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private val none = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
  private val leaf = Signature.derived[PolicyInput[String], PolicyStep]("policy", Harness.policyInstructions)

  /** A strategy with the name `name`: the projection of the window, with `FAKE-MEMORY-<name>-<n>` in the field memory
    * after its update number `n`.
    */
  private final class Marked(val name: StrategyName) extends ContextStrategy:
    type D = Int
    def empty: Int                                                                            = 0
    def update(journal: Vector[Logged], d: Int)(using RuntimeContext): Either[DspyError, Int] = Right(d + 1)
    def project(journal: Vector[Logged], d: Int, budget: Int): Projection                     =
      Window.project(journal, (), budget).copy(memory = s"FAKE-MEMORY-$name-$d")

  /** The strategies `marked`, by name. Another name gives the error `FAKE-NO-STRATEGY`. */
  private def strategies(marked: Marked*): Strategies =
    name => marked.find(_.name == name).toRight(s"FAKE-NO-STRATEGY $name")

  /** `body` with new effects with `model` and `of`, on a journal of a session with the strategy `Window`, after one
    * `StepStarted`.
    */
  private def withEffects[A](model: RequestLm, of: Strategies)(body: (MemoryJournal, HarnessEffects[String]) => A): A =
    val journal = Support.journal()
    Support.open(journal)
    journal.commitEntries(Entry.StepStarted(0)): Unit
    val zooms = ZoomSource()
    withModel(model) {
      val effects = HarnessEffects(
        _ => "FAKE-TASK",
        ApiText.of(none),
        Predict(leaf, name = Some("policy")),
        of,
        journal,
        () =>
          ScalaRepl(
            none,
            Bindings(JournalTurn(journal, () => 0L, HarnessManual.pieceChars(HarnessLimits().maxObservation), zooms))
          ),
        Recorder(journal),
        SnapshotStore(),
        HarnessLimits(),
        () => Budget(10),
        None,
        OverflowRule.NoRetry,
        PolicyRunner.Direct,
        zooms
      )
      try body(journal, effects)
      finally effects.close()
    }

  private def change(journal: MemoryJournal, name: StrategyName): Unit =
    val changed = journal.run(Command.ChangeStrategy(name), Source.User)
    assert(changed.isRight, changed)

  /** The marks of the field memory of the requests of `model`, in order. */
  private def marks(model: RequestLm): Vector[String] =
    model.requests.asScala.toVector.map { request =>
      "FAKE-MEMORY-[A-Za-z]+-[0-9]+".r.findFirstIn(StreamLm.textOf(request)).getOrElse("no mark")
    }

  test(
    "Strategy: after a StrategyChanged, the next call to the policy of the same turn projects with the new strategy"
  ) {
    val model = RequestLm(_ => Right(policy("FAKE-DONE", None)))
    withEffects(model, strategies(Marked(StrategyName.Window), Marked(StrategyName.PrefixSummary))) {
      (journal, effects) =>
        assert(effects.callPolicy(mustAnswer = false).isRight)
        // With no change, the turn keeps the derived data of its first update (7.2, choice 2).
        assert(effects.callPolicy(mustAnswer = false).isRight)
        change(journal, StrategyName.PrefixSummary)
        assert(effects.callPolicy(mustAnswer = false).isRight)
        assert(effects.callPolicy(mustAnswer = false).isRight)
        // A change back starts the strategy again from its empty data, and the update derives it from the journal.
        change(journal, StrategyName.Window)
        assert(effects.callPolicy(mustAnswer = false).isRight)
        assertEquals(
          marks(model),
          Vector(
            "FAKE-MEMORY-Window-1",
            "FAKE-MEMORY-Window-1",
            "FAKE-MEMORY-PrefixSummary-1",
            "FAKE-MEMORY-PrefixSummary-1",
            "FAKE-MEMORY-Window-1"
          )
        )
    }
  }

  test("Strategy: a strategy that the session cannot use fails the call with its reason and makes no model call") {
    val model = RequestLm(_ => Right(policy("FAKE-DONE", None)))
    withEffects(model, strategies(Marked(StrategyName.Window))) { (journal, effects) =>
      assert(effects.callPolicy(mustAnswer = false).isRight)
      change(journal, StrategyName.MemoryTree)
      assertEquals(effects.callPolicy(mustAnswer = false), Left("FAKE-NO-STRATEGY MemoryTree"))
      assertEquals(model.requests.size, 1)
    }
  }

  test("Strategy: Strategies.only gives its strategy for its name, and an error with both names for another name") {
    val only = Strategies.only(Window)
    assert(only.of(StrategyName.Window).exists(_ eq Window))
    for name <- Vector(StrategyName.MemoryTree, StrategyName.PrefixSummary) do
      val refused = only.of(name)
      assert(refused.left.exists(e => e.contains("Window") && e.contains(name.toString)), refused)
  }
