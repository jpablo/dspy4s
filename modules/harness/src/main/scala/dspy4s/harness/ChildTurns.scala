package dspy4s.harness

import dspy4s.core.contracts.RuntimeContext
import dspy4s.harness.guest.{Children, Data}

/** The start of a child of a program call (CODE_HARNESS_DESIGN.md, 8.1 and 8.2). The harness gives it to the handler of
  * `Children^`. `child` runs the turn of a child with the task and the inputs, and gives the value of its `submit`
  * through `Data[A]`. A child that gives no value makes it throw an exception with a plain message (5.1: "A child that
  * gives no value").
  */
trait ChildStart:
  def child[A: Data](task: String, inputs: Map[String, String])(using RuntimeContext): A

/** The handler of `Children^` (5.1, 8.2).
  *
  *   - `rlm` runs a child turn inside the cell, on the thread of the cell, with the context of the program call
  *     (`HostThreads.run`). The child gets the inputs as `String` values.
  *   - `rlmBatched` runs at most `width` children at the same time on host threads, each with its task and its inputs
  *     as `rlm` gets them (`eachInBatch`). It gives one result for each task, in the order of the tasks: `Right` with
  *     the value of the child, or `Left` with the plain message of the exception of a child that failed. A failed child
  *     does not stop the other children, so the batch keeps their values, and each child that started ends before the
  *     result. Before 2026-12-08, the first failed child made the batch throw, and the values of the other children
  *     were lost.
  *   - Each child needs at least one model call. So `rlmBatched` with more tasks than the shared calls that are left in
  *     the budget that `budget` gives (`Budget.left`) throws before its first child, and no child starts. A closed
  *     budget also throws before the first child. These errors belong to the call, and not to one child.
  */
final class ChildTurns(start: ChildStart, host: HostThreads, width: Int, budget: () => Budget) extends Children:

  def rlm[A: Data](task: String, inputs: Map[String, String]): A = host.run(start.child[A](task, inputs))

  def rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])]): Vector[Either[String, A]] =
    LeafLlm.fits("rlmBatched", tasks.size, "child", "children", budget())
    eachInBatch(tasks, width)((task, inputs) => rlm[A](task, inputs)).map(_.left.map(plainMessage))
