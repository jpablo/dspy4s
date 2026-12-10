package dspy4s.harness

import dspy4s.harness.guest.SessionRef

import java.util.Locale

/** The search of the memory log of a session (CODE_HARNESS_CONTEXT.md, 8.4, step 4; CODE_HARNESS_MEMORY.md). The
  * journal is the source of truth, and the log has each message of the session (`MemoryLog.messages`). So the model can
  * find a detail by its words, also when no summary and no note gives its reference.
  *
  *   - A message matches when its text holds each word of the query, with no regard to case. The lower case of the
  *     query and of each text uses `Locale.ROOT`. So the match does not change with the default locale. Before, in
  *     tr-TR, the I of "INPUT" became a dotless ı (the review of 2026-12-09, finding 8).
  *   - The hits come newest first, at most `limit`. Each hit is the reference of its message, `0.i`, and an excerpt of
  *     about `ExcerptChars` characters around the first match, on one line.
  *   - The first line gives the number of the hits, so the model knows when it sees only the newest of them.
  *   - Each text names the calls of the reader of the hits (`SearchOf`). The hits name the zoom call that reads the
  *     whole message. The hint for a query with no word names the search call. A search with no hit names the session.
  */
object MemorySearch:

  /** The default most hits of a search. */
  val DefaultLimit = 10

  /** The characters of an excerpt. */
  val ExcerptChars = 200

  /** The query of the hint for a query with no word. */
  val ExampleQuery = "model list"

  /** The hits of `query` in `log`, for the reader `of`, or an error for a query with no word. Each caller gives `of`,
    * so each text names the calls of that reader.
    */
  def search(log: Vector[MemoryMessage], query: String, of: SearchOf, limit: Int = DefaultLimit)
      : Either[String, String] =
    val words = query.toLowerCase(Locale.ROOT).split("\\s+").toVector.filter(_.nonEmpty)
    if words.isEmpty then
      Left(s"the query has no word. Give one or more words, for example ${of.searchCall(ExampleQuery)}.")
    else
      val hits = log.indices.reverse.filter(i => matches(log(i).text.toLowerCase(Locale.ROOT), words))
      if hits.isEmpty then
        Right(s"No message of ${of.sessionWords} holds each of the words ${words.mkString(", ")}. Try fewer words.")
      else
        val shown = hits.take(limit.max(1))
        val head  =
          if shown.size == hits.size then s"${hits.size} messages match, newest first."
          else s"${hits.size} messages match. The ${shown.size} newest come first."
        val lines = shown.map(i => s"[0.$i] ${excerpt(log(i).text, words.head)}")
        Right((head +: lines :+ s"${of.zoomCall("0.i")} reads the whole message 0.i.").mkString("\n"))

  private def matches(text: String, words: Vector[String]): Boolean = words.forall(text.contains)

  /** About `ExcerptChars` characters of `text` around the first match of `word`, on one line. The match is a region of
    * `text` itself that equals `word` with no regard to case (`String.regionMatches`, with no locale). The lower case
    * of a text can be longer than the text: İ (U+0130) gives two characters. So an index in the lower case can be past
    * the end of the text. With no such region, the excerpt starts at the start of the text. So the cut is always a part
    * of `text`.
    */
  private[harness] def excerpt(text: String, word: String): String =
    val at    = text.indices.find(i => text.regionMatches(true, i, word, 0, word.length)).getOrElse(0)
    val start = (at - ExcerptChars / 2).max(0)
    val end   = (start + ExcerptChars).min(text.length)
    val body  = text.substring(start, end).replaceAll("\\s+", " ").trim
    (if start > 0 then "…" else "") + body + (if end < text.length then "…" else "")

/** The reader of the hits of a search, and so the calls that the texts of the search name (the review of 2026-12-09,
  * finding 8). A cell reads its own journal with `search(query)` and `zoom(ref)` of the turn. It reads the journal of
  * another session with `search(session, query)` and `zoom(session, ref)` of `Sessions`. In a cell of the controller,
  * `zoom(ref)` reads the memory of the controller. So a hint of the search of another session must give the form with
  * the session. Each caller gives its case: `ZoomSource.search` gives `Own`, and the handler of `Sessions` gives
  * `Peer`.
  */
enum SearchOf derives CanEqual:

  /** The journal of the session of the cell (`Turn.search`). */
  case Own

  /** The journal of `session`, from another session, for example the controller (`Sessions.search`). */
  case Peer(session: SessionRef)

  /** The code of the call that reads the message `ref` of the journal, as a cell writes it. */
  def zoomCall(ref: String): String =
    this match
      case Own           => s"zoom(${SearchOf.literal(ref)})"
      case Peer(session) => s"zoom(${SearchOf.refCode(session)}, ${SearchOf.literal(ref)})"

  /** The code of the call that searches the journal for `query`, as a cell writes it. */
  def searchCall(query: String): String =
    this match
      case Own           => s"search(${SearchOf.literal(query)})"
      case Peer(session) => s"search(${SearchOf.refCode(session)}, ${SearchOf.literal(query)})"

  /** The words for the session of the journal. */
  def sessionWords: String =
    this match
      case Own           => "this session"
      case Peer(session) => s"the session ${session.id}"

object SearchOf:

  /** The code of `session` in a cell: `SessionRef("<id>")`, the type of the first parameter of `Sessions.zoom` and of
    * `Sessions.search`.
    */
  def refCode(session: SessionRef): String = s"SessionRef(${literal(session.id)})"

  /** `text` as a Scala string literal: a backslash and a double quote get a backslash before them. The texts here have
    * no control character: an id of a session (`SessionId.valid`), a reference and the example query. So the two
    * escapes are enough.
    */
  def literal(text: String): String = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
