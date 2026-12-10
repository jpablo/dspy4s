package dspy4s.harness

import dspy4s.core.contracts.{RuntimeContext, RuntimeDelta}
import dspy4s.core.runtime.{ContextPropagation, RuntimeEnvironment}

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import java.util.concurrent.{Callable, ConcurrentLinkedQueue, ExecutionException, Executors, ThreadFactory, TimeUnit}
import scala.concurrent.duration.*

/** The budget of model calls of one program call, or of one turn of a work session (CODE_HARNESS_DESIGN.md, 8.2: "`rlm`
  * shares the budget of the parent"). `forward` makes one budget, and each session of the tree of the call takes from
  * it: each policy call of the call and of each child, and each query. The finisher does not take from it. The calls of
  * a batch run on several threads, so a spend is one atomic step. `of` names the work of the budget in its errors, for
  * example `this program call` or `this turn`.
  *
  * The top session keeps calls for its own steps (8.2, the reserve). A policy call of the top session uses `spend`, and
  * it can spend each call of `limit`. After each such call, the top session gives the steps that it can still make with
  * `keep`. A query, a policy call of a child and a probe use `spendShared`, which cannot spend the kept calls. So the
  * queries and the children of a cell cannot spend the calls of the next steps of the top session, and the top session
  * can always tell the person what the cell found. Before the reserve, a batch of children could spend the whole
  * budget, and the next policy call of the top session ended the turn `Failed`.
  *
  * The budget is also the cancel of the tree (9). The end of the top call closes it. After `close`, each spend and each
  * check fails with a plain error, and the recorder of each session of the tree refuses each guest API call. So a child
  * that outlives its parent cannot make a model call, write or exec.
  *
  * The status of each step of the top session names the calls that are left (`leftAfterStep`, `CallsLeft`), so the
  * model knows them before it sends a batch.
  *
  * A proposal for the review: the design gives no number. `HarnessLimits.modelCalls` is 200 since step 2 of the RLM
  * plan (2026-12-07), in place of 60.
  */
final class Budget(val limit: Int, val of: String = "this program call"):
  private val used  = AtomicInteger(0)
  private val held  = AtomicInteger(0)
  private val ended = AtomicBoolean(false)

  /** Spends one call of the top session. A spent or closed budget gives a plain error, and the count does not change.
    * The memory tree spends its summary calls from a budget of its own with this call (7.1), and that budget keeps no
    * calls.
    */
  def spend(): Either[String, Unit] =
    if closed then Left(closedError)
    else
      val before = used.getAndUpdate(n => if n < limit then n + 1 else n)
      Either.cond(before < limit, (), spentError)

  /** Spends one call of a query, of a child or of a probe: a call that is not a kept call. A closed budget, or a budget
    * with no shared call left (`left`), gives a plain error, and the count does not change.
    */
  def spendShared(): Either[String, Unit] =
    if closed then Left(closedError)
    else
      val before = used.getAndUpdate(n => if n < limit - held.get() then n + 1 else n)
      Either.cond(before < limit - held.get(), (), sharedError)

  /** The error of `spend` when no call is left, with no spend. */
  def check(): Either[String, Unit] =
    if closed then Left(closedError) else Either.cond(used.get() < limit, (), spentError)

  /** The error of `spendShared` when no shared call is left, with no spend. A child checks it before it starts (8.2).
    */
  def checkShared(): Either[String, Unit] =
    if closed then Left(closedError) else Either.cond(left > 0, (), sharedError)

  /** Keeps `calls` calls for the next steps of the top session (the reserve). The last value counts. */
  def keep(calls: Int): Unit = held.set(calls.max(0))

  /** The calls that the top session keeps now. */
  def kept: Int = held.get()

  /** The calls that a query, a child or a probe can still spend: the calls that are not spent and not kept. */
  def left: Int = (limit - held.get() - used.get()).max(0)

  /** The calls that a query, a child or a probe can spend after one more call of the top session that then keeps
    * `calls` calls: `left` after `spend()` and `keep(calls)`, for a budget that is not closed. It changes nothing. The
    * status of a step gives this number before the call of the step (`CallsLeft`), so the cell of the step sees it.
    */
  def leftAfterStep(calls: Int): Int = (limit - calls.max(0) - used.get() - 1).max(0)

  /** The calls that the tree spent. */
  def spent: Int = used.get()

  /** Ends the work of the budget. Each later spend and check fails. */
  def close(): Unit = ended.set(true)

  /** True after `close`. */
  def closed: Boolean = ended.get()

  private def spentError: String = s"the budget of $limit model calls of $of is spent"

  private def sharedError: String =
    if used.get() >= limit then spentError
    else
      s"the budget of $limit model calls of $of has no call left for queries and children: ${used.get()} calls are " +
        s"spent, and the last ${held.get()} stay for the next steps of the session"

  private def closedError: String = s"$of ended, so its tree can make no more calls"

/** The model calls of the budget of a tree after the call of a step of its top session, for the status of the step
  * (CODE_HARNESS_DESIGN.md, 7 and 8.2). The queries and the children of the cells can spend `shared` calls
  * (`Budget.leftAfterStep`), and the top session keeps `kept` calls for its next steps (`Budget.keep`). `of` names the
  * work of the budget, for example `this turn`.
  *
  * Before 2026-12-08, the model saw no count of the calls that were left. Only the error of a batch with too many items
  * told it the count, after a cell that failed.
  */
final case class CallsLeft(shared: Int, kept: Int, of: String) derives CanEqual:

  /** For example `The budget of this turn has 17 model calls left for queries and children. It keeps 2 more calls for
    * the next steps of this session.`
    */
  def render: String =
    s"The budget of $of has ${counted(shared, "model call", "model calls")} left for queries and children. It " +
      s"keeps ${counted(kept, "more call", "more calls")} for the next steps of this session."

/** The work of a program call on a thread that is not the thread of the call (6, 9). A query runs on the thread of its
  * cell, a child runs on the thread of the cell of its parent, and a batch runs on host threads. `run` gives its body
  * the context of the program call: its services, its scope and the carriers of `ContextPropagation`. The trace and the
  * history of the body go into a queue. `join` adds them to the trace of the thread that calls it, so an optimizer sees
  * each call of a leaf, also of the `subQuery` leaf and of the policy of a child.
  *
  * A proposal for the review: the design does not say how the trace of a call on another thread reaches the program
  * call. Only the top session joins the queue, after each cell, as `ContextPropagation.futureExecuted` gives the trace
  * of a worker to its caller. A child does not join, so it does not take the trace of a sibling that ended before it.
  * The queue holds the trace of the whole tree in the order of the ends, and `join` sorts it by the time of each entry.
  */
final class HostThreads(captured: ContextPropagation.Captured):
  private val deltas = ConcurrentLinkedQueue[RuntimeDelta]()

  /** Runs `body` with the context of the program call, and keeps its trace and its history for `join`, also when it
    * throws.
    */
  def run[A](body: RuntimeContext ?=> A): A =
    captured.run {
      RuntimeEnvironment.withContext(RuntimeEnvironment.current.withDelta(RuntimeDelta.empty)) {
        try body(using RuntimeEnvironment.current)
        finally deltas.add(RuntimeEnvironment.current.delta): Unit
      }
    }

  /** Adds the kept trace and history to the context of this thread, in the order of their timestamps. The children of a
    * batch end in another order than they run, so the order of the ends is not the order of the steps.
    */
  def join(): Unit =
    var kept  = RuntimeDelta.empty
    var delta = deltas.poll()
    while delta != null do
      kept = kept.combine(delta)
      delta = deltas.poll()
    RuntimeEnvironment.propagate(RuntimeDelta(kept.trace.sortBy(_.timestamp), kept.history.sortBy(_.timestamp)))

object HostThreads:

  /** The host threads of the program call that runs on this thread. */
  def ofThisThread(): HostThreads = HostThreads(ContextPropagation.captureAll)

/** The longest wait of `inBatch` for its items after an early end. It is shorter than the wait of the REPL for a cell
  * that it stops (5 seconds), so the cell of a batch ends inside that wait.
  */
private[harness] val BatchStop: FiniteDuration = 3.seconds

/** Runs `task` for each item, at most `width` items at the same time, each on a host thread (6: "the host runs its work
  * at the same time, with a limit"). Safe mode rejects a thread in a cell, and the host can start one. The result keeps
  * the order of the items: all the values, or the first failure in that order with the index of its item. After a
  * failure, an item that did not start does not run. Each item that started ends before the result. `llmQueryBatched`
  * and the rounds of the memory tree use it.
  *
  * The batch ends early after an interrupt of its thread, for example when the REPL stops the cell (9), or after an
  * `Error` of an item (`batchOf`).
  *
  * A proposal for the review: a batch does not stop an item that runs after a failure of another item, because a query
  * or a child has its own limits.
  */
def inBatch[A, B](items: Vector[A], width: Int)(task: A => B): Either[(Int, Exception), Vector[B]] =
  val failed  = AtomicBoolean(false)
  val results = batchOf(items, width) { item =>
    if failed.get() then None
    else
      try Some(Right(task(item)))
      catch
        case e: Exception =>
          failed.set(true)
          Some(Left(e))
  }
  results.zipWithIndex.collectFirst { case (Some(Left(error)), i) => (i, error) }
    .toLeft(results.collect { case Some(Right(value)) => value })

/** Runs `task` for each item, at most `width` items at the same time, each on a host thread, as `inBatch` does. Each
  * item runs, also after a failure of another item. The result has one value for each item, in the order of the items:
  * `Right` with the value of the item, or `Left` with the exception of an item that failed. `rlmBatched` uses it (8.2),
  * so a failed child does not lose the values of the other children.
  *
  * An interrupt of the thread of the batch and an `Error` of an item end the batch early, as for `inBatch` (`batchOf`).
  * Each other exception of an item is the `Left` of that item.
  */
def eachInBatch[A, B](items: Vector[A], width: Int)(task: A => B): Vector[Either[Exception, B]] =
  batchOf(items, width) { item =>
    try Right(task(item))
    catch case e: Exception => Left(e)
  }

/** Runs `job` for each item, at most `width` items at the same time, each on a host thread, and gives the results in
  * the order of the items. Each item that started ends before the result.
  *
  * The batch ends early after an interrupt of its thread, for example when the REPL stops the cell (9), or after an
  * `Error` of an item. Then it interrupts its items, waits for them at most `BatchStop`, and the exception goes on. So
  * an item that stops ends before the cell, and an item that does not stop cannot hold the cell with no limit.
  */
private def batchOf[A, R](items: Vector[A], width: Int)(job: A => R): Vector[R] =
  if items.isEmpty then Vector.empty
  else
    val threads: ThreadFactory = body =>
      val thread = Thread(body, "harness-batch")
      thread.setDaemon(true)
      thread
    val pool = Executors.newFixedThreadPool(width.max(1).min(items.size), threads)
    try
      val futures = items.map { item =>
        val run: Callable[R] = () => job(item)
        pool.submit(run)
      }
      try futures.map(_.get())
      catch
        case early @ (_: InterruptedException | _: ExecutionException) =>
          pool.shutdownNow(): Unit
          pool.awaitTermination(BatchStop.toMillis, TimeUnit.MILLISECONDS): Unit
          throw early
    finally pool.shutdownNow(): Unit
