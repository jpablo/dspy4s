package dspy4s.harness

/** The search of the memory log of a session (CODE_HARNESS_CONTEXT.md, 8.4, step 4; CODE_HARNESS_MEMORY.md). The
  * journal is the source of truth, and the log has each message of the session (`MemoryLog.messages`). So the model can
  * find a detail by its words, also when no summary and no note gives its reference.
  *
  *   - A message matches when its text holds each word of the query, with no regard to case.
  *   - The hits come newest first, at most `limit`. Each hit is the reference of its message, `0.i`, and an excerpt of
  *     about `ExcerptChars` characters around the first match, on one line. `zoom("0.i")` reads the whole message.
  *   - The first line gives the number of the hits, so the model knows when it sees only the newest of them.
  */
object MemorySearch:

  /** The default most hits of a search. */
  val DefaultLimit = 10

  /** The characters of an excerpt. */
  val ExcerptChars = 200

  /** The hits of `query` in `log`, or an error for a query with no word. */
  def search(log: Vector[MemoryMessage], query: String, limit: Int = DefaultLimit): Either[String, String] =
    val words = query.toLowerCase.split("\\s+").toVector.filter(_.nonEmpty)
    if words.isEmpty then Left("the query has no word. Give one or more words, for example search(\"model list\").")
    else
      val hits = log.indices.reverse.filter(i => matches(log(i).text.toLowerCase, words))
      if hits.isEmpty then
        Right(s"No message of this session holds each of the words ${words.mkString(", ")}. Try fewer words.")
      else
        val shown = hits.take(limit.max(1))
        val head  =
          if shown.size == hits.size then s"${hits.size} messages match, newest first."
          else s"${hits.size} messages match. The ${shown.size} newest come first."
        val lines = shown.map(i => s"[0.$i] ${excerpt(log(i).text, words.head)}")
        Right((head +: lines :+ "zoom(\"0.i\") reads the whole message 0.i.").mkString("\n"))

  private def matches(text: String, words: Vector[String]): Boolean = words.forall(text.contains)

  /** About `ExcerptChars` characters of `text` around the first match of `word`, on one line. */
  private[harness] def excerpt(text: String, word: String): String =
    val at    = text.toLowerCase.indexOf(word).max(0)
    val start = (at - ExcerptChars / 2).max(0)
    val end   = (start + ExcerptChars).min(text.length)
    val body  = text.substring(start, end).replaceAll("\\s+", " ").trim
    (if start > 0 then "…" else "") + body + (if end < text.length then "…" else "")
