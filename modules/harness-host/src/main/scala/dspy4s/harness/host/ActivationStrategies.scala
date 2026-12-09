package dspy4s.harness.host

import dspy4s.core.contracts.RuntimeContext
import dspy4s.harness.{BuiltDerivation, Builder, ContextStrategy, Strategies}
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.{DerivationName, Logged}

import java.util.concurrent.locks.ReentrantLock
import scala.util.Try

/** The context strategies of one activation of a work session (CODE_HARNESS_CONTEXT.md, 8.1, rule 9). A person can
  * change the strategy of a live session, so a strategy starts at its first use: `make` gives it, with the derivation
  * that a builder makes in the background (7.2, choice 5). `start` starts that builder. The builder of a strategy
  * builds only while the configuration of the session names the strategy (`current`), so a session that changed to
  * another strategy makes no summary calls for the old one. The commit of a change back wakes the builder (`wake`).
  *
  * The activation owns this value: `close` ends each builder, and after it a strategy that did not start gives an
  * error.
  */
private[host] final class ActivationStrategies(
    make   : StrategyName => Either[String, (ContextStrategy, Option[BuiltDerivation])],
    current: () => StrategyName,
    start  : BuiltDerivation => Builder
) extends Strategies
    with AutoCloseable:
  private val lock     = ReentrantLock()
  private var made     = Map.empty[StrategyName, ContextStrategy]
  private var builders = Vector.empty[Builder]
  private var closed   = false

  def of(name: StrategyName): Either[String, ContextStrategy] =
    locked {
      made.get(name) match
        case Some(strategy) => Right(strategy)
        case None if closed => Left(ActivationStrategies.Closed)
        case None           => make(name).map { (strategy, derivation) =>
            made = made.updated(name, strategy)
            builders = builders ++
              derivation.map(d => start(ActivationStrategies.WhileUsed(d, () => current() == name)))
            strategy
          }
    }

  /** Asks each builder for one more build, after a commit. */
  def wake(): Unit = locked(builders).foreach(_.wake())

  /** Ends each builder. No new strategy starts after it. */
  def close(): Unit =
    val ended = locked {
      closed = true
      builders
    }
    ended.foreach(b => Try(b.close()): Unit)

  private def locked[A](body: => A): A =
    lock.lock()
    try body
    finally lock.unlock()

private[host] object ActivationStrategies:

  /** The error of a strategy that did not start before the close of its activation. */
  val Closed = "the activation of the session has ended, so no new context strategy starts"

  /** `inner`, whose build runs only while `used` gives true. A build at another time does nothing, so the store keeps
    * its lines and its build number.
    */
  private[host] final class WhileUsed(inner: BuiltDerivation, used: () => Boolean) extends BuiltDerivation:
    def name: DerivationName                                       = inner.name
    def newest: Long                                               = inner.newest
    def build(journal: Vector[Logged])(using RuntimeContext): Unit =
      if used() then inner.build(journal)
