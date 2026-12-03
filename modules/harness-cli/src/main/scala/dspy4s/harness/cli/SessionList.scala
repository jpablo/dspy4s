package dspy4s.harness.cli

import dspy4s.harness.host.{CatalogRow, SessionStatus}
import dspy4s.harness.kernel.SessionId

import java.nio.file.Path
import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter
import java.util.Locale
import scala.util.Try

/** A session in the list of `--list` and of the picker (`Picker`), the request of 2026-12-03. Each text goes through
  * `visible`, so no text adds a line or sends a control character.
  *
  * @param id
  *   the id that opens the session
  * @param short
  *   the shortest start of the id that `--session` finds (`SessionList.shortIds`)
  * @param ago
  *   the time since the last entry of the session (`SessionList.ago`)
  * @param status
  *   the status in words, or none for an idle session
  * @param message
  *   the first message, or an empty text
  * @param folder
  *   the folder of the session as the key of its group (`SessionList.folderKey`)
  * @param place
  *   the folder for the person, with `~` for the home folder (`SessionList.place`)
  * @param loop
  *   the goal loop of the session (8.5), for example `on 12/50`, or none when it is off
  * @param made
  *   the number of the files that the session made
  */
final case class Listed(
    id     : SessionId,
    short  : String,
    ago    : String,
    status : Option[String],
    message: String,
    folder : String,
    place  : String,
    loop   : Option[String] = None,
    made   : Int            = 0
) derives CanEqual:

  /** The text that a search of the picker reads, in lower case: the ids, the message and the folder. */
  def searchText: String = s"$short ${id.value} $message $place".toLowerCase(Locale.ROOT)

/** The sessions that a list shows: the sessions of one folder with a message, or each session of the root. */
enum ListScope derives CanEqual:

  /** The sessions of the folder `key` (`SessionList.folderKey`) with a message. `place` is the folder for the person.
    */
  case Folder(key: String, place: String)

  /** Each session of the root, in a group for each folder. */
  case All

/** The list of the sessions of a root for the person (the request of 2026-12-03). As the picker of Claude Code, it
  * shows first the sessions of the folder of the client, with a short id, a relative time and the first message.
  */
object SessionList:

  /** The fewest characters of a short id. */
  val ShortLength: Int = 8

  /** The most characters of an id that stays whole, for example `controller`. */
  private val WholeLength = 12

  /** The sessions of `rows`, the newest first (`CatalogRow.newestFirst`). The short ids are unique among the ids of
    * `rows` and of `journals`, the files of the journals that do not decode.
    */
  def of(rows: Vector[CatalogRow], journals: Vector[SessionId], home: Path, now: Long, zone: ZoneId): Vector[Listed] =
    val shorts = shortIds(rows.map(_.session) ++ journals)
    rows.sorted(using CatalogRow.newestFirst).map { row =>
      val key    = folderKey(row.folder)
      val status = row.status match
        case SessionStatus.Idle => None
        case other              => Some(other.words)
      Listed(
        row.session,
        visible(shorts.getOrElse(row.session, row.session.value)),
        ago(row.lastAt, now, zone),
        status,
        visible(row.firstMessage),
        key,
        visible(place(key, home)),
        Option.when(row.loop != "off")(visible(row.loop)),
        row.ledger.made.size
      )
    }

  /** The short id of each id of `ids`: its shortest start that no other id starts with, with `ShortLength` characters
    * or more. An id with `WholeLength` characters or fewer stays whole, and so does an id that starts another id.
    * `resolveSession` finds each id by its short id.
    */
  def shortIds(ids: Vector[SessionId]): Map[SessionId, String] =
    val sorted = ids.map(_.value).distinct.sorted
    sorted.indices.map { i =>
      val id = sorted(i)
      // In the sorted order, the longest common start with another id is with a neighbor.
      val common = Vector(i - 1, i + 1).filter(sorted.indices.contains).map(j => commonStart(id, sorted(j)))
      val length =
        if id.length <= WholeLength then id.length
        else (common.maxOption.getOrElse(0) + 1).max(ShortLength).min(id.length)
      SessionId(id) -> id.take(length)
    }.toMap

  private def commonStart(a: String, b: String): Int =
    a.iterator.zip(b.iterator).takeWhile(_ == _).size

  /** The time from `at` to `now` in words: `now` under a minute, then minutes, hours and days, and a date after a week.
    * A date of the year of `now` has no year. A time after `now` is `now`.
    */
  def ago(at: Long, now: Long, zone: ZoneId): String =
    val minutes = (now - at).max(0L) / 60_000L
    val hours   = minutes / 60
    val days    = hours / 24
    if minutes < 1 then "now"
    else if hours < 1 then s"$minutes min ago"
    else if days < 1 then s"$hours h ago"
    else if days < 7 then if days == 1 then "1 day ago" else s"$days days ago"
    else
      val date = Instant.ofEpochMilli(at).atZone(zone)
      if date.getYear == Instant.ofEpochMilli(now).atZone(zone).getYear then
        date.format(DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH))
      else date.format(DateTimeFormatter.ISO_LOCAL_DATE)

  /** The key of the group of a folder: its normal form, so `/a/b/.` and `/a/b` are one folder. A folder that is not a
    * path stays as it is.
    */
  def folderKey(folder: String): String = Try(Path.of(folder).normalize().toString).getOrElse(folder)

  /** The folder `key` for the person: `~` for the home folder `home`, and `~/` before a folder in it. A home folder
    * with no name, as in a client with no home folder, gives no `~`.
    */
  def place(key: String, home: Path): String =
    val top = home.toString
    if top.isEmpty then key
    else if key == top then "~"
    else if key.startsWith(s"$top/") then s"~${key.drop(top.length)}"
    else key

  /** The text of the list of `listed` for `scope`. `failed` gives the name and the reason of each journal file that
    * does not decode, and `command` starts the client, for example `dspy4s-harness --root DIR`.
    *
    *   - `ListScope.Folder` shows the sessions of the folder with a message, the newest first, one line for each. The
    *     notes under them count the sessions with no message, the sessions of the other folders and the journals that
    *     do not open, and name `--list --all`.
    *   - `ListScope.All` shows each session in a group of its folder. The folder of the newest session comes first.
    *     Each journal that does not open shows with its reason.
    *
    * A line of a session has the short id, the time, the status when it is not idle, the goal loop when it is on, the
    * message, and the number of the files that the session made when it made a file.
    */
  def text(listed: Vector[Listed], scope: ListScope, failed: Vector[(String, String)], command: String): String =
    val open = s"To open a session: $command --session ID, or pick one with $command --resume"
    if listed.isEmpty && failed.isEmpty then "The root has no session."
    else
      scope match
        case ListScope.All =>
          val top = if listed.isEmpty then Vector("The root has no session that opens.") else grouped(listed)
          val bad = failed.map((file, reason) => s"Not listed: ${visible(file)}: ${visible(reason)}")
          (top ++ ("" +: bad) :+ open).mkString("\n")
        case ListScope.Folder(key, place) =>
          val here   = listed.filter(_.folder == key)
          val shown  = here.filter(_.message.nonEmpty)
          val others = listed.filterNot(_.folder == key)
          val head   =
            if shown.nonEmpty then s"Sessions in ${visible(place)}, the newest first:"
            else if here.nonEmpty then s"No session in ${visible(place)} has a message."
            else s"No session of the root is in ${visible(place)}."
          val hidden = here.size - shown.size
          val notes  = Vector(
            Option.when(hidden > 0)(s"${count(hidden, "session")} with no message ${be(hidden)} not shown."),
            Option.when(others.nonEmpty)(
              s"${count(others.size, "session")} ${be(others.size)} in " +
                s"${count(others.map(_.folder).distinct.size, "other folder")}."
            ),
            Option.when(failed.nonEmpty)(
              s"${count(failed.size, "journal")} ${if failed.size == 1 then "does" else "do"} not open."
            )
          ).flatten
          val all = Option.when(notes.nonEmpty)(s"To see each session: $command --list --all")
          ((head +: lines(shown, shown)) ++ ("" +: Option.when(notes.nonEmpty)(notes.mkString(" ")).toVector) ++
            all.toVector :+ open).mkString("\n")

  /** The text of `/sessions` in a client with a desk (8.7): each session of the host in a group of its folder, as
    * `--list --all` shows it, and the commands that show a session. `/open` finds a session by its short id.
    */
  def deskText(listed: Vector[Listed]): String =
    if listed.isEmpty then "The host has no session."
    else (grouped(listed) ++ Vector("", DeskHint)).mkString("\n")

  /** The last line of `deskText`. */
  val DeskHint: String = "To show a session, type /open ID. A session that ended opens with /reopen ID."

  /** The head and the groups of `listed`, which must not be empty: a group for each folder. The order of the first
    * session of each folder is the order of the newest session of the folder.
    */
  private def grouped(listed: Vector[Listed]): Vector[String] =
    val groups = listed.map(_.folder).distinct.map(key => listed.filter(_.folder == key))
    val head   = s"${count(listed.size, "session")} in ${count(groups.size, "folder")}, the newest first:"
    head +: groups.flatMap(group => Vector("", s"${group.head.place} (${group.size})") ++ lines(group, listed))

  /** The lines of `group`, with the columns as wide as the widest value of `all`. */
  private def lines(group: Vector[Listed], all: Vector[Listed]): Vector[String] =
    val shortWidth = all.map(_.short.length).maxOption.getOrElse(0)
    val agoWidth   = all.map(_.ago.length).maxOption.getOrElse(0)
    group.map { l =>
      val message = if l.message.isEmpty then "(no message)" else l.message
      val before  = (l.status ++ l.loop.map(loop => s"goal loop $loop")).map(part => s"$part · ").mkString
      val made    = if l.made == 0 then "" else s" (${madeText(l.made)})"
      s"  ${l.short.padTo(shortWidth, ' ')}  ${l.ago.padTo(agoWidth, ' ')}  $before$message$made"
    }

  /** The files that a session made in words: `1 file made`, or `N files made` for each other number. */
  def madeText(n: Int): String = s"${count(n, "file")} made"

  /** `n` and `word`, with an `s` after the word for each number but 1. */
  private def count(n: Int, word: String): String = if n == 1 then s"1 $word" else s"$n ${word}s"

  private def be(n: Int): String = if n == 1 then "is" else "are"
