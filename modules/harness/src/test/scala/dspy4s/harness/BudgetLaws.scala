package dspy4s.harness

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

/** The laws of the budget of model calls (CODE_HARNESS_DESIGN.md, 8.2): the shared calls of the queries and the
  * children, and the calls that the top session keeps for its next steps (the reserve).
  */
class BudgetLaws extends ScalaCheckSuite:

  private val limits = Gen.choose(0, 40)
  private val keeps  = Gen.choose(0, 50)
  private val tries  = Gen.choose(0, 60)

  /** The count of the spends of `n` tries of `spend` that succeed. */
  private def spends(n: Int)(spend: => Either[String, Unit]): Int = (1 to n).count(_ => spend.isRight)

  property("Spend: the shared spends never take a kept call, and left is the calls that are not spent or kept") {
    forAll(limits, keeps, tries) { (limit, keep, n) =>
      val budget = Budget(limit)
      budget.keep(keep)
      val made = spends(n)(budget.spendShared())
      assertEquals(made, n.min((limit - keep).max(0)))
      assertEquals(budget.spent, made)
      assertEquals(budget.left, (limit - keep - made).max(0))
    }
  }

  property("Spend: after the shared spends, the top session can still spend each kept call") {
    forAll(limits, keeps, tries) { (limit, keep, n) =>
      val budget = Budget(limit)
      budget.keep(keep)
      spends(n)(budget.spendShared()): Unit
      val before = budget.spent
      // The top session spends each call that is left, the kept calls too.
      assertEquals(spends(limit + 1)(budget.spend()), limit - before)
      assertEquals(budget.spent, limit)
      assert(budget.check().isLeft)
      assert(budget.checkShared().isLeft)
    }
  }

  property("Spend: a spend of the top session takes from the same count, so the shared calls left go down") {
    forAll(limits, keeps) { (limit, keep) =>
      val budget = Budget(limit)
      budget.keep(keep)
      val shared = budget.left
      budget.spend(): Unit
      assertEquals(budget.left, (shared - 1).max(0))
    }
  }

  property("Spend: leftAfterStep is the shared calls that are left after one call of the top session and its keep") {
    forAll(limits, keeps, tries, keeps) { (limit, keep, n, next) =>
      val budget = Budget(limit)
      budget.keep(keep)
      spends(n)(budget.spendShared()): Unit
      val before = budget.leftAfterStep(next)
      assertEquals(budget.spent, n.min((limit - keep).max(0)), "leftAfterStep changed the budget")
      budget.spend(): Unit
      budget.keep(next)
      assertEquals(before, budget.left)
    }
  }

  test("Spend: the error of a shared spend names the kept calls, and a spent budget says that it is spent") {
    val budget = Budget(4, "this turn")
    budget.spend(): Unit
    budget.keep(2)
    assertEquals(budget.spendShared(), Right(()))
    val kept = budget.spendShared().left.getOrElse(fail("a kept call was spent"))
    assert(kept.contains("the budget of 4 model calls of this turn has no call left for queries and children"), kept)
    assert(kept.contains("the last 2 stay for the next steps of the session"), kept)
    assertEquals(budget.checkShared(), Left(kept))
    budget.spend(): Unit
    budget.spend(): Unit
    assertEquals(budget.spendShared(), Left("the budget of 4 model calls of this turn is spent"))
    assertEquals(budget.spend(), Left("the budget of 4 model calls of this turn is spent"))
  }

  test("Spend: a closed budget refuses each spend and each check, and the count does not change") {
    val budget = Budget(10)
    budget.spend(): Unit
    budget.close()
    val closed = "this program call ended, so its tree can make no more calls"
    assertEquals(budget.spend(), Left(closed))
    assertEquals(budget.spendShared(), Left(closed))
    assertEquals(budget.check(), Left(closed))
    assertEquals(budget.checkShared(), Left(closed))
    assertEquals(budget.spent, 1)
  }

  test("Spend: shared spends on several threads at the same time never take a kept call") {
    val budget = Budget(100)
    budget.keep(30)
    val pool  = Executors.newFixedThreadPool(8)
    val start = CountDownLatch(1)
    val made  = AtomicInteger(0)
    try
      (1 to 8).foreach { _ =>
        val work: Runnable = () =>
          start.await()
          (1 to 50).foreach(_ => if budget.spendShared().isRight then made.incrementAndGet(): Unit)
        pool.submit(work): Unit
      }
      start.countDown()
      pool.shutdown()
      assert(pool.awaitTermination(30, TimeUnit.SECONDS))
      assertEquals(made.get(), 70)
      assertEquals(budget.spent, 70)
    finally pool.shutdownNow(): Unit
  }

  test("Spend: the steps after the open step are the kept calls: a chat has one more step, which only answers") {
    import dspy4s.harness.kernel.{Position, TurnKind}
    def at(step: Int, kind: TurnKind): Int = HarnessEffects.stepsAfter(kind, 5, Position.InPolicy(step))
    assertEquals((0 to 5).map(at(_, TurnKind.Chat)).toVector, Vector(5, 4, 3, 2, 1, 0))
    assertEquals((0 to 4).map(at(_, TurnKind.Program)).toVector, Vector(4, 3, 2, 1, 0))
    assertEquals(HarnessEffects.stepsAfter(TurnKind.Chat, 5, Position.NoTurn), 0)
  }
