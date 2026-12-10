package dspy4s.harness.inspect

import dspy4s.harness.{Memory, MemoryLine, MemoryLog, MemoryMessage, MessageKind, NodeId}
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.host.FileLines
import dspy4s.harness.kernel.{Entry, Logged, SessionId, grouped}

import scala.util.Using

import Html.escape

/** One level of a session's memory tree. Each link opens a node with its two children or its original message. */
private[inspect] object MemoryPage:
  private val messageEntries = Vector("Input", "Acted", "Observed", "TurnEnded")

  def path(session: SessionId): String = s"/s/${session.value}/memory"

  def path(session: SessionId, node: NodeId): String = s"${path(session)}/${node.ref}"

  def coverage(id: NodeId): String =
    val (from, until) = id.span
    if until == from + 1 then s"Message ${grouped(until)}"
    else s"Messages ${grouped(from + 1)}–${grouped(until)}"

  def html(store: Store, session: SessionId, focus: Option[NodeId], nonce: String): Either[String, Option[String]] =
    def page(content: String): String =
      val row   = store.row(session)
      val title = row.map(_.firstMessage).filter(_.nonEmpty).getOrElse(session.value)
      val facts = Vector(session.value) ++ row.map(_.folder).filter(_.nonEmpty)
      Html.page(
        s"Memory tree · ${session.value.take(8)}",
        nonce,
        Pages.header(title, facts.map(escape).mkString(" · "), Pages.views(session, None)) +
          s"""<main class="memory-main">$content</main>"""
      )

    store.journal(session).flatMap { journal =>
      Using.resource(journal) { file =>
        file.lastOfKind("Activated", Long.MaxValue).flatMap { activation =>
          val strategy = activation.flatMap(_.logged.toOption).collect {
            case Logged(_, _, Entry.Activated(_, c)) => c.strategy
          }
          val alternate  = strategy.filter(_ != StrategyName.MemoryTree)
          var hadTree    = alternate.isEmpty
          val historical =
            if hadTree then Right(())
            else
              file.eachOfKinds(Vector("Activated")) { row =>
                if row.logged.exists {
                    case Logged(_, _, Entry.Activated(_, c)) => c.strategy == StrategyName.MemoryTree
                    case _                                   => false
                  }
                then hadTree = true
              }
          historical.flatMap { _ =>
            if !hadTree then
              Right(Option.when(focus.isEmpty)(page(
                s"<h2>Memory tree</h2><p>This session uses the ${escape(alternate.mkString)} context strategy.</p>"
              )))
            else
              val messages = Vector.newBuilder[MemoryMessage]
              val sources  = Vector.newBuilder[Long]
              val reader   = MemoryLog.Reader { (seq, message) =>
                sources += seq
                messages += message: Unit
              }
              file.eachOfKinds(messageEntries)(row => row.logged.foreach(reader.add)).flatMap { _ =>
                val memory = Memory.empty.copy(log = messages.result())
                if focus.exists(_.span._2 > memory.log.size) then Right(None)
                else if memory.log.isEmpty then
                  Right(Some(page("<h2>Memory tree</h2><p>This session has no memory messages yet.</p>")))
                else
                  FileLines.readOnly(file.path, session).map { lines =>
                    val content = Using.resource(lines) { data =>
                      Tree(path(session), memory, sources.result(), data).render(focus)
                    }
                    val note = alternate.fold("")(name =>
                      s"""<p class="facts">This session now uses the ${escape(name.toString)} context strategy.</p>"""
                    )
                    Some(page(note + content))
                  }
              }
          }
        }
      }
    }

  private final class Tree(base: String, memory: Memory, sources: Vector[Long], lines: FileLines):
    private val total = memory.log.size.toLong
    private val build = lines.newest

    def render(focus: Option[NodeId]): String =
      focus match
        case None =>
          val roots = Memory.roots(total).map(card).mkString
          s"""<h2>Memory tree</h2><p class="facts">${grouped(total)} ${plural(total)} · Saved build ${grouped(
              build
            )}</p>""" +
            s"""<ol class="memory-nodes">$roots</ol>"""
        case Some(id) =>
          val parent = Option.when(id.parent.valid && id.parent.span._2 <= total)(
            s"""<a href="$base/${id.parent.ref}">Parent <code>${id.parent.ref}</code></a>"""
          ).getOrElse("")
          val intro =
            s"""<nav class="memory-path" aria-label="Memory path"><a href="$base">Memory tree</a>$parent</nav>""" +
              s"""<h2>Node <code>${id.ref}</code></h2><p class="facts">${coverage(id)} · ${entries(id)}</p>"""
          val summary = saved(id).fold("")(line => s"<h3>Saved summary</h3><pre>${escape(line.text)}</pre>")
          intro +
            (id.halves match
              case Some((earlier, later)) =>
                val shown = if summary.nonEmpty then summary else "<p>No saved summary for this node.</p>"
                s"""$shown<h3>Child nodes</h3><ol class="memory-nodes">${card(earlier)}${card(later)}</ol>"""
              case None =>
                val msg = memory.log(id.index.toInt)
                s"""$summary<h3>${messageKind(msg.kind)}</h3><p class="facts">${Html.date(msg.at)}</p>""" +
                  s"<pre>${escape(msg.text)}</pre>")

    private def card(id: NodeId): String =
      val line    = saved(id)
      val message = Option.when(id.level == 0)(memory.log(id.index.toInt))
      val label   = if line.isDefined then "Saved summary" else message.fold("No saved summary")(m => messageKind(m.kind))
      val excerpt = line.orElse(message.map(m => MemoryLine.of(m.text))).fold("")(text =>
        s"""<span class="memory-excerpt">${escape(text.text)}</span>"""
      )
      s"""<li><a class="memory-node" href="$base/${id.ref}"><span class="memory-node-label">""" +
        s"""<code>${id.ref}</code><strong>${coverage(
            id
          )}</strong><span class="facts">$label</span></span>$excerpt</a></li>"""

    private def saved(id: NodeId): Option[MemoryLine] = Memory.key(memory, id).flatMap(lines.get(_, build))

    private def entries(id: NodeId): String =
      val (from, until) = id.span
      val first         = sources(from.toInt)
      val last          = sources(until.toInt - 1)
      if first == last then s"Journal entry #$first" else s"Journal entries #$first–#$last"

    private def plural(n: Long): String = if n == 1 then "message" else "messages"

    private def messageKind(kind: MessageKind): String =
      kind match
        case MessageKind.Heard(_) => "Input message"
        case MessageKind.Cell     => "Cell and its output"
        case MessageKind.Unparsed => "Reply that did not parse"
        case MessageKind.Reply    => "Turn reply"
