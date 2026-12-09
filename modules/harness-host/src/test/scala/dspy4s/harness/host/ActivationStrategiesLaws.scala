package dspy4s.harness.host

import dspy4s.core.contracts.RuntimeContext
import dspy4s.harness.{BuiltDerivation, Builder, Window}
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.host.HostSupport.eventually
import dspy4s.harness.kernel.{DerivationName, Logged}

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** The laws of the strategies of one activation (CODE_HARNESS_CONTEXT.md, 8.1, rule 9): each strategy starts once, at
  * its first use, the builder of a strategy builds only while the session uses the strategy, and the close ends the
  * builders.
  */
class ActivationStrategiesLaws extends munit.FunSuite:

  /** A derivation that counts its builds. */
  private final class Counting extends BuiltDerivation:
    val builds                                                     = AtomicInteger(0)
    val name: DerivationName                                       = DerivationName.Memory
    def newest: Long                                               = 0L
    def build(journal: Vector[Logged])(using RuntimeContext): Unit = builds.incrementAndGet(): Unit

  test("Strategies: each name starts once, and its builder builds only while the session uses its strategy") {
    val current    = AtomicReference(StrategyName.MemoryTree)
    val made       = AtomicInteger(0)
    val counting   = Counting()
    val strategies = ActivationStrategies(
      name =>
        made.incrementAndGet(): Unit
        Right((Window, Option.when(name == StrategyName.MemoryTree)(counting)))
      ,
      () => current.get,
      derivation => Builder(derivation, () => Vector.empty, RuntimeContext(), () => (), "fake")
    )
    try
      assert(strategies.of(StrategyName.MemoryTree).exists(_ eq Window))
      assert(strategies.of(StrategyName.MemoryTree).isRight)
      assertEquals(made.get, 1)
      assert(eventually()(counting.builds.get == 1), "no build at the start of the builder")
      // The session now uses another strategy, so a wake gives no build.
      current.set(StrategyName.Window)
      strategies.wake()
      Thread.sleep(200)
      assertEquals(counting.builds.get, 1)
      current.set(StrategyName.MemoryTree)
      strategies.wake()
      assert(eventually()(counting.builds.get == 2), s"${counting.builds.get} builds")
      assert(strategies.of(StrategyName.Window).isRight)
      assertEquals(made.get, 2)
    finally strategies.close()
    // After the close, no build runs, and a strategy that did not start gives an error.
    strategies.wake()
    Thread.sleep(200)
    assertEquals(counting.builds.get, 2)
    assertEquals(strategies.of(StrategyName.PrefixSummary), Left(ActivationStrategies.Closed))
    assertEquals(made.get, 2)
  }

  test("Strategies: a strategy that does not start gives its error, and a later use tries again") {
    val tries      = AtomicInteger(0)
    val strategies = ActivationStrategies(
      _ => if tries.incrementAndGet() == 1 then Left("FAKE-NO-STORE") else Right((Window, None)),
      () => StrategyName.MemoryTree,
      derivation => Builder(derivation, () => Vector.empty, RuntimeContext(), () => (), "fake")
    )
    try
      assertEquals(strategies.of(StrategyName.MemoryTree), Left("FAKE-NO-STORE"))
      assert(strategies.of(StrategyName.MemoryTree).isRight)
      assertEquals(tries.get, 2)
    finally strategies.close()
  }
