package dspy4s.harness.inspect

import dspy4s.harness.{MemoryTree, NodeId}
import dspy4s.harness.kernel.{DerivationName, Entry, Logged, SessionId}

import Html.escape

/** The memory nodes in one turn's policy context, from a saved request or the journal. */
private[inspect] object TurnMemory:
  private val Line = """(?s)\[([0-9]+\.[0-9]+)\](?: (.*))?""".r

  /** The headers of the field memory: the header of the memory tree now, and its text before the tail
    * (CODE_HARNESS_DESIGN.md, 7.3), so a recorded request of an older session also gives its nodes.
    */
  private val Headers = Set(
    MemoryTree.Header,
    "The memory of this session before this turn, oldest first. Each line is [ref] summary. Read a part with zoom(ref)."
  )

  private final case class Node(id: NodeId, summary: Option[String])

  def html(session: SessionId, turn: Turn): String =
    // The view stays fixed within a turn. Only a policy request of this session can give its memory field.
    val request = turn.exchanges.iterator.filter(x => x.after >= turn.start.seq && Prompt.policy(x)).flatMap { x =>
      Prompt.memoryField(x).flatMap(parse).map(nodes => nodes -> s"Policy request ${Story.xref(session, x)}")
    }.nextOption()
    val context = request.orElse {
      turn.parts.iterator.collect {
        case Part.Note(row) => row.logged.toOption
      }.flatten.collect {
        case Logged(seq, _, Entry.DerivedRead(DerivationName.Memory, _, Some(refs))) =>
          val nodes = refs.flatMap(ref => NodeId.parse(ref).map(id => Node(id, None)))
          Option.when(nodes.size == refs.size)(nodes -> s"Journal entry #$seq")
      }.flatten.nextOption()
    }
    context match
      case Some((nodes, source)) =>
        val list =
          // With a tail, the history of the request holds the newest earlier turns in full, and no node covers them.
          if nodes.isEmpty then
            "<p>The policy context has no memory nodes. The history of the request holds each earlier turn of " +
              "the tail in full.</p>"
          else nodes.map(node => item(session, node)).mkString("""<ol class="context-nodes">""", "", "</ol>")
        s"""<details class="turn-memory" id="memory-turn-${turn.start.seq}">""" +
          s"""<summary>Memory in context · ${Story.plural(nodes.size.toLong, "node")}</summary>""" +
          s"""<div class="facts">$source</div>$list</details>"""
      case None if turn.end.isDefined =>
        """<div class="turn-memory facts">Memory in context · No record available</div>"""
      case None => ""

  private def item(session: SessionId, node: Node): String =
    val link = s"""<a href="${MemoryPage.path(session, node.id)}"><code>${node.id.ref}</code></a>"""
    val text = node.summary.filter(_.nonEmpty).fold("")(s => s"""<div class="context-summary">${escape(s)}</div>""")
    s"""<li>$link <span class="facts">${MemoryPage.coverage(node.id)}</span>$text</li>"""

  private def parse(text: String): Option[Vector[Node]] =
    if text.isEmpty then Some(Vector.empty)
    else
      val lines = text.linesIterator
      if !lines.nextOption().exists(Headers) then None
      else
        val parts = lines.map {
          case Line(ref, summary) => NodeId.parse(ref).map(id => Node(id, Option(summary)))
          case _                  => None
        }.toVector
        val nodes = parts.flatten
        Option.when(nodes.nonEmpty && nodes.size == parts.size)(nodes)
