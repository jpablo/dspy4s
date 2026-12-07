package dspy4s.harness.repl

import dspy4s.harness.guest.*
import dspy4s.harness.kernel.CellOutcome

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

/** The laws of `ScalaRepl.stopCell` (CODE_HARNESS_DESIGN.md, 10.3, phase 7): the stop of one cell keeps the REPL. */
class StopCellLaws extends munit.FunSuite:

  override val munitTimeout: Duration = 5.minutes

  private val readFiles =
    Mode(Access.Read, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)

  private def repl(): ScalaRepl = ScalaRepl(readFiles, Bindings(FakeTurn(), files = Some(FakeFiles())), "", 60.seconds)

  test(
    "Stop cell: stopCell ends the running cell with a failure, and the REPL keeps the definitions of earlier cells"
  ) {
    val r = repl()
    try
      assertEquals(r.run("val kept = 7").outcome, CellOutcome.Ok)
      val result = AtomicReference[CellRun]()
      val cell   = Thread.ofPlatform().start(() => result.set(r.run("locally { var n = 0L; while true do n += 1 }")))
      // The cell compiles first. A stop before the cell runs must also end it.
      Thread.sleep(3_000)
      r.stopCell()
      cell.join(20_000)
      assert(!cell.isAlive, "the cell did not end after stopCell")
      result.get.outcome match
        case CellOutcome.Failed(_) => ()
        case other                 => fail(s"not a failure: $other")
      assert(!r.unclean)
      assertEquals(r.run("println(kept)").output, "7")
    finally r.close()
  }

  test("Stop cell: a cell that starts while the turn stops ends with a failure, and the next turn runs cells") {
    // The stop came before the cell, so `stopCell` saw no cell. The REPL reads the stop of the turn itself.
    val stopping = AtomicBoolean(false)
    val r        = ScalaRepl(readFiles, Bindings(FakeTurn(), files = Some(FakeFiles())), "", 60.seconds, stops = stopping.get)
    try
      assertEquals(r.run("val kept = 7").outcome, CellOutcome.Ok)
      stopping.set(true)
      val result = AtomicReference[CellRun]()
      val cell   = Thread.ofPlatform().start(() => result.set(r.run("locally { var n = 0L; while true do n += 1 }")))
      cell.join(20_000)
      assert(!cell.isAlive, "the cell did not end, so the stop of the turn did not reach it")
      result.get.outcome match
        case CellOutcome.Failed(_) => ()
        case other                 => fail(s"not a failure: $other")
      assert(!r.unclean)
      stopping.set(false)
      assertEquals(r.run("println(kept)").output, "7")
    finally r.close()
  }

  test("Stop cell: a guest call that the stop interrupts leaves no stack trace in the output of the cell") {
    // The model reads the output in the next turn, and the trace of the interrupt of the host tells it nothing.
    val entered = CountDownLatch(1)
    val slow    = new Files:
      def read(path: String): String =
        entered.countDown()
        Thread.sleep(60_000)
        ""
      def fileSize(path : String): Long                                                             = 0L
      def readLines(path: String, from   : Long, count    : Int): Vector[String]                    = Vector.empty
      def grep(path     : String, pattern: String, max    : Int, from: Long, to: Long): Vector[Hit] = Vector.empty
      def write(path    : String, content: String): Unit                                            = ()
      def edit(path     : String, oldText: String, newText: String): Unit                           = ()
    val r = ScalaRepl(readFiles, Bindings(FakeTurn(), files = Some(slow)), "", 60.seconds)
    try
      val result = AtomicReference[CellRun]()
      val cell   = Thread.ofPlatform().start(() => result.set(r.run("""println("before"); read("a.txt")""")))
      assert(entered.await(60, TimeUnit.SECONDS), "the cell did not reach the guest call")
      r.stopCell()
      cell.join(20_000)
      assert(!cell.isAlive, "the cell did not end after stopCell")
      val output = result.get.output
      assert(output.contains("before"), output)
      assert(!output.contains("InterruptedException"), output)
      assert(!output.linesIterator.exists(_.trim.startsWith("at ")), output)
    finally r.close()
  }

  test("Stop cell: stopCell with no running cell does nothing, and the next cell runs") {
    val r = repl()
    try
      r.stopCell()
      assertEquals(r.run("println(1 + 1)").output, "2")
    finally r.close()
  }
