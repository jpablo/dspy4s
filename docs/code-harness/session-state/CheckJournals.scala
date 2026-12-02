package dspy4s.harness.kernel.typed

// Folds each journal in a folder with the old evolve and with the typed evolve, entry by entry. It reports the first
// entry that the typed evolve refuses, and the first entry after which the two states differ.

import dspy4s.harness.host.SessionFile
import dspy4s.harness.kernel
import dspy4s.harness.kernel.SessionId

import java.nio.file.{Files, Paths}
import scala.jdk.CollectionConverters.*

/** The parts of the old state that the typed state also holds, in one comparable form. */
private def view(s: kernel.SessionState): List[Any] =
  List(s.position, s.closed, s.releasing, s.stopping, s.waiting, s.open, s.grants, s.pending, s.loop, s.jobs, s.store,
    s.inputs, s.requests, s.lastTurn, s.unattended, s.personWaits, s.loopEnd, s.afterLoop, s.config, s.nextSeq)

private def view(s: SessionState): List[Any] =
  val c          = s.common
  val (live, st) = s.life match
    case Life.Closed                  => (Live.empty, false)
    case Life.Idle(l)                 => (l, false)
    case Life.Releasing(l)            => (l, false)
    case Life.InTurn(l, _, stopping)  => (l, stopping)
  val open = s.life match
    case Life.InTurn(_, cell: Phase.InCell, _) => cell.open
    case _                                     => Map.empty
  val releasing = s.life match
    case Life.Releasing(_) => true
    case _                 => false
  List(s.position, s.life == Life.Closed, releasing, st, c.waiting, open, live.grants, live.pending, live.loop, c.jobs,
    c.store, c.inputs, c.requests, c.lastTurn, c.unattended, c.personWaits, c.loopEnd, c.afterLoop, c.config, c.nextSeq)

private val names = List("position", "closed", "releasing", "stopping", "waiting", "open", "grants", "pending", "loop",
  "jobs", "store", "inputs", "requests", "lastTurn", "unattended", "personWaits", "loopEnd", "afterLoop", "config",
  "nextSeq")

@main def checkJournals(folder: String): Unit =
  val files = Files.list(Paths.get(folder)).iterator.asScala.filter(_.toString.endsWith(".db")).toVector.sortBy(_.toString)
  var ok    = 0
  val kinds = scala.collection.mutable.Map.empty[String, Int].withDefaultValue(0)
  files.foreach { path =>
    val id = path.getFileName.toString.stripSuffix(".db")
    SessionFile.readOnly(path, SessionId(id)).flatMap(file => try file.readFrom(0L) finally file.close()) match
      case Left(error)    => println(s"$id  READ  $error")
      case Right(journal) =>
        var old     = kernel.SessionState.initial
        var typed   = SessionState.initial
        var problem = Option.empty[String]
        val it      = journal.iterator
        while problem.isEmpty && it.hasNext do
          val logged = it.next()
          kinds(kindOf(logged.entry)) += 1
          old = kernel.evolve(old, logged)
          evolve(typed, logged) match
            case Left(refused) =>
              problem = Some(s"REFUSED seq ${refused.seq} ${kindOf(refused.entry)} in ${lifeOf(refused.life)}")
            case Right(next) =>
              typed = next
              val diff = names.lazyZip(view(old)).lazyZip(view(typed)).collect { case (n, a, b) if a != b => n }
              if diff.nonEmpty then problem = Some(s"DIFFERS after seq ${logged.seq} ${kindOf(logged.entry)}: ${diff.mkString(", ")}")
        problem match
          case Some(text) => println(s"$id  ${journal.size} entries  $text")
          case None       => ok += 1
  }
  println(kinds.toVector.sortBy(-_._2).map((k, n) => s"$k=$n").mkString(" "))
  println(s"$ok of ${files.size} journals fold to the same state with the typed evolve")

private def kindOf(entry: kernel.Entry): String = entry.productPrefix

private def lifeOf(life: Life): String = life match
  case Life.InTurn(_, phase, stopping) => s"InTurn(${phase.productPrefix}, stopping = $stopping)"
  case other                           => other.productPrefix
