package dspy4s.harness

import dspy4s.harness.guest.{Children, Data, Delivery, Files, Hit, JobId, JobStatus, Llm, Network, Scope, SessionCard}
import dspy4s.harness.guest.{HostShell, SessionRef, Sessions, Shell, StrategyName, Store, Turn}
import dspy4s.harness.kernel.{EffectId, EffectResult, Entry, GuardRule, Logged, Owner, Running}
import dspy4s.harness.kernel.Moves.*
import dspy4s.harness.repl.Bindings
import dspy4s.harness.sandbox.{FileParts, Layout, Profile}
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as JFiles, LinkOption, Path, StandardOpenOption}
import java.security.MessageDigest
import java.util.HexFormat
import scala.collection.mutable

/** The gate of the guest API calls of a cell: `recorded(h)` of CODE_HARNESS_DESIGN.md, 5.3. It commits `EffectStarted`
  * before each call and `EffectDone` after it, with the value as `Json` for a replay and as text for a reader (4.1). A
  * call that the journal refuses does not run, for example after a stop (4.7, Stop), and the cell gets an exception.
  * After `close`, no call runs (9). When `ended` is true, no call runs either: the program call of the session ended,
  * so a child that outlives its parent cannot write or exec (9).
  */
final class Recorder(journal: Journal, ended: () => Boolean = () => false, mask: Json => Json = identity):
  private var cell   = -1L
  private var closed = false

  /** Starts the calls of the cell whose `Acted` has the `seq` `cell`. The kernel gives its calls the ids
    * `EffectId(cell, 0)`, `EffectId(cell, 1)` and so on (`Moves.startCall`).
    */
  def startCell(cell: Long): Unit = synchronized { this.cell = cell }

  /** Refuses each later call, also of a later cell. The harness closes the recorder when the REPL cannot run a next
    * cell safely, for example when the thread of a cell still runs. Then that thread cannot reach a handler (9).
    */
  def close(): Unit = synchronized { closed = true }

  /** The saved values of `exec` calls of this cell, in the order of their intents. The journal has already masked them.
    */
  private[harness] def savedCommands(cell: Long): Vector[String] =
    val saved  = mutable.Map.empty[EffectId, String]
    val output = Vector.newBuilder[String]
    journal.log.reverseIterator.takeWhile(_.seq > cell).foreach {
      case Logged(_, _, Entry.EffectDone(id, EffectResult.Value(Json.String(text), _))) if id.cell == cell =>
        saved.update(id, text)
      case Logged(_, _, Entry.EffectStarted(id, "exec", _)) if id.cell == cell => saved.get(id).foreach(output += _)
      case _                                                                   =>
    }
    output.result().reverse

  /** Mask the whole cell output before a preview can split a secret across its cut. */
  private[harness] def maskOutput(text: String): String =
    mask(Json.String(text)) match
      case Json.String(value) => value
      case value              => value.print

  /** One call: the intent, the check of `guarded` (5.5), the call, and the outcome. A call that throws gets
    * `EffectResult.Error`, and the exception goes on to the cell. A call that `guarded` stops does not run: its
    * `EffectDone` holds the result of the guard, and the cell gets the error of the guard. A call whose intent the
    * journal refuses does not run, and the cell gets an exception with the refusal in words (`Rejection.words`).
    *
    * The intent comes from the open cell of this recorder, when the turn has no stop request (`Running`), and the
    * kernel gives its id. The lock of the recorder holds the read of the state and the commit of the intent, so the
    * journal gets the intents of a cell in the order of their ids (4.5). The call itself and its outcome are outside
    * the lock. The lock order is the recorder, then the journal. The journal never calls the recorder.
    */
  def call[A](op: String, args: Json)(run: => A)(using data: Data[A]): A =
    val host   = op == GuardRule.HostExecOp
    val hidden = "A host command must be visible in full for approval."
    if host && !args.equals(mask(args)) then throw IllegalArgumentException(hidden)
    val (id, intent) = synchronized {
      if closed then
        throw IllegalStateException(s"$op: the session refused the call, because the harness closed the calls")
      if ended() then
        throw IllegalStateException(s"$op: the session refused the call, because its program call ended")
      val intent =
        journal.state.asCell.filter(_.life.phase.cell == cell).flatMap(t => Running.of(t)).map(_.startCall(op, args))
      intent match
        case Some(move) => (move.callId, journal.commit(move))
        case None       =>
          throw IllegalStateException(s"$op: the session refused the call, because it stops or the cell ended")
    }
    val after = intent.fold(
      rejection =>
        throw IllegalStateException(
          s"$op: the session refused the call, because it stops or the cell ended (${rejection.words})"
        ),
      identity
    )
    if host && !after.open.get(id).exists(call => args.equals(call.args)) then
      done(id, EffectResult.Error(hidden))
      throw IllegalArgumentException(hidden)
    // `guarded` reads the state after the intent, so a `Once` grant stays until the outcome of its call (5.5). It
    // compares masked arguments for ordinary calls. A host approval must match the original command in full.
    guarded(after, op, if host then args else mask(args)).left.foreach { stop =>
      done(id, stop.result)
      throw stop.error
    }
    val value =
      try run
      catch
        case e: Exception =>
          done(id, EffectResult.Error(Recorder.message(e)))
          throw e
    val json = data.encode(value)
    done(id, EffectResult.Value(json, Recorder.rendered(json)))
    value

  /** The outcome `result` of the call `id`. A call that a stop closed takes no outcome: a late outcome adds nothing. */
  private def done(id: EffectId, result: EffectResult): Unit =
    journal.state.asCell.flatMap(_.endCall(id, result)).foreach(move => journal.commit(move): Unit)

object Recorder:

  /** The longest text of a value for a reader. The `Json` holds the whole value. */
  private val RenderedLimit = 2_000

  /** The text of the `Error` of a call that threw `e`. The host stops a cell with an interrupt, for example at its wall
    * limit, so an `InterruptedException` gives that reason in words. An exception with no text gives its name only, for
    * example `IllegalStateException`. Each other exception gives its name and its text.
    */
  private def message(e: Exception): String =
    e match
      case _: InterruptedException => "the call stopped, because the host stopped the cell"
      case _                       =>
        val name = e.getClass.getSimpleName
        Option(e.getMessage).filter(_.nonEmpty).fold(name)(text => s"$name: $text")

  /** The text of a value for a reader, at most `RenderedLimit` units and a note of the rest. It goes into the journal,
    * so the cut keeps each character whole.
    */
  private[harness] def rendered(json: Json): String =
    val text = json match
      case Json.String(value) => value
      case other              => other.print
    if text.length <= RenderedLimit then text
    else
      val kept = textPrefix(text, RenderedLimit)
      kept + s"… [${text.length - kept.length} more]"

/** `Files.local(root)` of 5.3: the real files under `root`, with the rules of `profile` (5.4). A write is only under a
  * writable root and not in a read-only part, such as `.git`. A hidden path cannot be read or written, and nor can a
  * file with a secret name of `names` that exists, as for a command. A new file with a secret name can be written, and
  * after that it is hidden. A path outside `root` is an error, also through a symbolic link.
  *
  * A command in the sandbox can make links, and the JVM is not in the sandbox (9). So a path with a part that is a
  * symbolic link to a place that does not exist is an error, and so is a file with more than one hard link. A write and
  * a read open the file with no link at the last part.
  */
final class LocalFiles(root: Path, profile: Profile, names: Set[String]) extends Files:
  private val base = Layout.real(root)

  def read(path: String): String =
    val stream = JFiles.newInputStream(readable(path), LinkOption.NOFOLLOW_LINKS)
    try String(stream.readAllBytes(), UTF_8)
    finally stream.close()

  /** The bytes of the file at `path`, with the rules of `read`. A file with more than `max` bytes is an error, also
    * when it grows during the read (choice 24). This is no call of the guest API: the handler of `llmQueryImages` uses
    * it.
    */
  def bytes(path: String, max: Int): Array[Byte] =
    val stream = JFiles.newInputStream(readable(path), LinkOption.NOFOLLOW_LINKS)
    val read   =
      try stream.readNBytes(max + 1)
      finally stream.close()
    if read.length > max then throw IllegalArgumentException(s"$path has more than $max bytes")
    read

  def fileSize(path: String): Long = FileParts.size(readable(path), path)

  def readLines(path: String, from: Long, count: Int): Vector[String] =
    FileParts.lines(readable(path), path, from, count)

  def grep(path: String, pattern: String, max: Int, from: Long, to: Long): Vector[Hit] =
    FileParts.grep(readable(path), path, pattern, max, from, to)

  def write(path: String, content: String): Unit =
    val target = writable(path)
    JFiles.createDirectories(target.getParent): Unit
    LocalFiles.put(target, content)

  def edit(path: String, oldText: String, newText: String): Unit =
    val target = writable(path)
    val text   = read(path)
    val at     = text.indexOf(oldText)
    if oldText.isEmpty || at < 0 then throw IllegalArgumentException(s"$path holds no place of the old text")
    if text.indexOf(oldText, at + 1) >= 0 then
      throw IllegalArgumentException(s"$path holds the old text more than one time, so edit does not know the place")
    LocalFiles.put(target, text.substring(0, at) + newText + text.substring(at + oldText.length))

  private def readable(path: String): Path =
    val target = inside(path)
    if !profile.canRead(target) || secret(path) then throw IllegalArgumentException(s"$path is closed to this session")
    target

  private def writable(path: String): Path =
    val target = inside(path)
    if !profile.canWrite(target) || secret(path) then throw IllegalArgumentException(s"$path is read-only or closed")
    target

  /** The real path of `path` under the root. A part that does not exist yet keeps its name after the real path of the
    * part before it, so a new file in a linked folder is checked at its real place.
    */
  private def inside(path: String): Path =
    val lexical = base.resolve(path).normalize
    if !lexical.startsWith(base) then throw IllegalArgumentException(s"$path is outside the workspace")
    val target = LocalFiles.realPart(lexical).getOrElse(
      throw IllegalArgumentException(s"$path has a link to a place that does not exist")
    )
    if !target.startsWith(base) then throw IllegalArgumentException(s"$path is outside the workspace")
    if LocalFiles.links(target) > 1 then throw IllegalArgumentException(s"$path has more than one hard link")
    target

  /** True when a part of `path` under the root, as written and as a real path, has a secret name and exists (5.4). */
  private def secret(path: String): Boolean =
    val lexical = base.resolve(path).normalize
    (lexical +: LocalFiles.realPart(lexical).toVector).exists { full =>
      full.startsWith(base) && (1 to base.relativize(full).getNameCount).exists { n =>
        val part = base.resolve(base.relativize(full).subpath(0, n))
        Layout.isSecretName(part.getFileName.toString, names) && JFiles.exists(part, LinkOption.NOFOLLOW_LINKS)
      }
    }

object LocalFiles:

  /** The real path of the deepest part that exists, with the rest of `path` after it. `None` when a part that does not
    * exist is a symbolic link, because a write follows the link to its place.
    */
  private def realPart(path: Path): Option[Path] =
    if JFiles.exists(path) then Some(path.toRealPath())
    else if JFiles.exists(path, LinkOption.NOFOLLOW_LINKS) then None
    else Option(path.getParent).fold(Some(path))(parent => realPart(parent).map(_.resolve(path.getFileName)))

  /** The number of hard links of a regular file, or 1 for another file and for a file that does not exist. */
  private def links(path: Path): Int =
    if !JFiles.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) then 1
    else
      JFiles.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) match
        case n: Integer => n.intValue
        case _          => 1

  /** Writes `text` to `path`. The open does not follow a link at the last part, so a link that a job makes after the
    * checks gives an error and not a write outside the root.
    */
  private def put(path: Path, text: String): Unit =
    JFiles.writeString(
      path,
      text,
      UTF_8,
      StandardOpenOption.CREATE,
      StandardOpenOption.TRUNCATE_EXISTING,
      StandardOpenOption.WRITE,
      LinkOption.NOFOLLOW_LINKS
    ): Unit

/** `Store.snapshot(state)` of 5.3: the store of the session at the start of a cell, and a buffer of its writes.
  * `CellResult.writes` holds the buffer, so the store changes only when the cell completes (4.7, Store). The REPL binds
  * one handler for its life, so `begin` takes the snapshot of each cell.
  */
final class SnapshotStore extends Store:
  private var base   = Map.empty[String, Json]
  private var buffer = Map.empty[String, Json]

  def begin(snapshot: Map[String, Json]): Unit =
    synchronized {
      base = snapshot
      buffer = Map.empty
    }

  def writes: Map[String, Json] = synchronized(buffer)

  def keys: Vector[String] = synchronized((base ++ buffer).keys.toVector.sorted)

  def load[A: Data](key: String): Option[A] =
    synchronized((base ++ buffer).get(key)).map(json =>
      summon[Data[A]].decode(json, key).fold(error => throw error, a => a)
    )

  def store[A: Data](key: String, value: A): Unit =
    synchronized { buffer = buffer.updated(key, summon[Data[A]].encode(value)) }

/** The `Turn` of a session (5.1): the time of `clock`, the values of the input fields from `SessionState.inputs`, and
  * `zoom`, which reads `zooms`. The effects of the session set the reader of `zooms` after each update (7.1).
  * `recorded` records each `now`, so a replay gets the same time. `commands` runs a line of the terminal client for
  * this session (`ClientCommand`); a session with no client has none, and `command` fails. `pieceChars` is the size of
  * a piece of `manual` for the limit of a cell output of the session (`HarnessManual.pieceChars`).
  */
final class JournalTurn(
    journal   : Journal,
    clock     : () => Long,
    pieceChars: Int,
    zooms     : ZoomSource       = ZoomSource(),
    commands  : String => String = JournalTurn.NoClient
) extends Turn:
  def now(): Long                       = clock()
  def input(name: String): Option[Json] = journal.state.inputs.get(name)

  /** The part `ref` of the memory. An error is an exception with a plain message, so the cell fails with it. */
  def zoom(ref: String): String =
    zooms.zoom(ref).fold(error => throw IllegalArgumentException(s"zoom: $error"), identity)

  /** The messages of this session that hold each word of `query` (`MemorySearch`). An error fails the cell. */
  def search(query: String): String =
    zooms.search(query).fold(error => throw IllegalArgumentException(s"search: $error"), identity)

  /** The topic `topic` of the manual of the harness (`HarnessManual`), in pieces of `pieceChars` characters, so the
    * model sees each piece whole. An unknown topic fails the cell with an error that names the topics.
    */
  def manual(topic: String): String =
    HarnessManual.read(topic, pieceChars).fold(error => throw IllegalArgumentException(s"manual: $error"), identity)

  /** The text of the line `line` of the client. A line that a cell cannot run fails the cell with the reason. Only a
    * session that the person owns (a work session of the person, or the controller) can run a change: its guard asks
    * the person first (`ClientCommand.AskRule`). A session that another session started has no such rule, so it runs
    * only a view.
    */
  def command(line: String): String =
    ClientCommand.refusal(line) match
      case Some(reason) => throw IllegalArgumentException(s"command: $reason")
      case None         =>
        if ClientCommand.kindOf(line) == ClientCommand.Kind.Change && journal.state.config.owner != Owner.User then
          throw IllegalArgumentException(
            s"command: ${line.trim} changes the session, and only a session that the person owns can run a change."
          )
        else commands(line.trim)

object JournalTurn:

  /** The commands of a session with no terminal client: each one fails. */
  val NoClient: String => String = line =>
    throw IllegalArgumentException(s"command: this session has no terminal client, so it cannot run ${line.trim}.")

/** `recorded(h)` of 5.3 for each handler of `bindings`: each call of the guest API goes through `recorder`. `input`
  * reads the journal, so it is not an effect. With `root`, the path of a file call is absolute and normal in the
  * arguments, as a path rule of a guard needs (5.5).
  *
  * The handlers of the task mode have a record: files, shell, store, the turn, and since phase 5 the LM (`llmQuery`,
  * `llmQueryBatched`) and the children (`rlm`, `rlmBatched`). The value of each call goes into the journal through its
  * `Data`. A child has its own journal, so the journal of the parent has one effect for each `rlm`. Since phase 9 the
  * calls of `Sessions` have a record too (`recordedSessions`). Since choice 23 (5.4), `httpGet` has a record too: the
  * URL in the arguments and the body as the value. The writer marks its `EffectDone` with `Taint.External` (`taintOf`).
  *
  * `check` gives the error of a change line of `command` that the client would refuse (`ClientCommands.check` of
  * harness-host), or `Right(())`. Such a line fails before the record, so the guard does not ask the person for it. The
  * default finds no error.
  */
def recorded(
    bindings: Bindings,
    recorder: Recorder,
    root    : Option[Path]                   = None,
    check   : String => Either[String, Unit] = _ => Right(())
): Bindings =
  val base                               = root.map(Layout.real)
  def path(text : String): String        = base.fold(text)(_.resolve(text).normalize.toString)
  def args(pairs: (String, Json)*): Json = Json.Object(Chunk.from(pairs))
  def text(value: String): Json          = Json.String(value)
  val turn                               = bindings.turn
  Bindings(
    turn = new Turn:
      def now(): Long                         = recorder.call("now", Json.Null)(turn.now())
      def input(name  : String): Option[Json] = turn.input(name)
      def zoom(ref    : String): String       = recorder.call("zoom", args("ref" -> text(ref)))(turn.zoom(ref))
      def search(query: String): String       = recorder.call("search", args("query" -> text(query)))(turn.search(query))
      def manual(topic: String): String       = recorder.call("manual", args("topic" -> text(topic)))(turn.manual(topic))
      // A line that a cell cannot run fails before the record. The kind tells the guard a view from a change. A change
      // that the client would refuse also fails before the record, so the person does not approve a call that fails.
      def command(line: String): String =
        val kind = ClientCommand.kindOf(line)
        ClientCommand.word(kind).fold(turn.command(line)) { word =>
          if kind == ClientCommand.Kind.Change then
            check(line.trim).left.foreach(error => throw IllegalArgumentException(s"command: $error"))
          recorder.call("command", args("line" -> text(line.trim), "kind" -> text(word)))(turn.command(line))
        }
    ,
    files = bindings.files.map { inner =>
      new Files:
        def read(p: String): String   = recorder.call("read", args("path" -> text(path(p))))(inner.read(p))
        def fileSize(p: String): Long =
          recorder.call("fileSize", args("path" -> text(path(p))))(inner.fileSize(p))
        def readLines(p: String, from: Long, count: Int): Vector[String] =
          recorder.call(
            "readLines",
            args("path" -> text(path(p)), "from" -> Json.Number(from), "count" -> Json.Number(count))
          )(inner.readLines(p, from, count))
        def grep(p: String, pattern: String, max: Int, from: Long, to: Long): Vector[Hit] =
          recorder.call(
            "grep",
            args(
              "path"    -> text(path(p)),
              "pattern" -> text(pattern),
              "max"     -> Json.Number(max),
              "from"    -> Json.Number(from),
              "to"      -> Json.Number(to)
            )
          )(inner.grep(p, pattern, max, from, to))
        def write(p: String, content: String): Unit =
          recorder.call("write", args("path" -> text(path(p)), "content" -> text(content)))(inner.write(p, content))
        def edit(p: String, oldText: String, newText: String): Unit =
          recorder.call("edit", args("path" -> text(path(p)), "old" -> text(oldText), "new" -> text(newText)))(
            inner.edit(p, oldText, newText)
          )
    },
    shell = bindings.shell.map { inner =>
      new Shell:
        def exec(command: String)(using files: Files): String =
          recorder.call("exec", args("command" -> text(command)))(inner.exec(command))
        override def execOutput(cell: Long, from: Int, count: Int, command: Int): String =
          recorder.call(
            "execOutput",
            args(
              "cell"    -> Json.Number(cell),
              "from"    -> Json.Number(from),
              "count"   -> Json.Number(count),
              "command" -> Json.Number(command)
            )
          ) {
            require(from >= 1 && count >= 1 && command >= 1, "execOutput: from, count and command must be positive")
            recorder.savedCommands(cell).lift(command - 1) match
              case Some(output) => output.linesIterator.drop(from - 1).take(count).mkString("\n")
              case None         =>
                throw IllegalArgumentException(s"execOutput: cell #$cell has no saved command result $command")
          }
        def spawn(command: String, report: Boolean)(using files: Files): JobId =
          recorder.call("spawn", args("command" -> text(command), "report" -> Json.Boolean(report)))(
            inner.spawn(command, report)
          )
        def jobOutput(job: JobId): String =
          recorder.call("jobOutput", summon[Data[JobId]].encode(job))(inner.jobOutput(job))
        def waitJob(job: JobId, maxSeconds: Int): JobStatus =
          recorder.call(
            "waitJob",
            args("job" -> summon[Data[JobId]].encode(job), "maxSeconds" -> Json.Number(BigDecimal(maxSeconds)))
          )(
            inner.waitJob(job, maxSeconds)
          )
        def stopJob(job: JobId): Unit = recorder.call("stopJob", summon[Data[JobId]].encode(job))(inner.stopJob(job))
    },
    store = bindings.store.map { inner =>
      new Store:
        def keys: Vector[String]                        = recorder.call("keys", Json.Null)(inner.keys)
        def load[A: Data](key: String): Option[A]       = recorder.call("load", args("key" -> text(key)))(inner.load[A](key))
        def store[A: Data](key: String, value: A): Unit =
          recorder.call(
            "store",
            args("key" -> text(key), "value" -> summon[Data[A]].encode(value))
          )(inner.store(key, value))
    },
    network = bindings.network.map { inner =>
      new Network:
        def get(url: String): String = recorder.call("httpGet", args("url" -> text(url)))(inner.get(url))
        // The journal gets the URL and the path of the file, and no bytes of the body (choice 25).
        def download(url: String): String =
          recorder.call("httpDownload", args("url" -> text(url)))(inner.download(url))
    },
    llm = bindings.llm.map { inner =>
      new Llm:
        def query(prompt: String): String =
          recorder.call("llmQuery", args("prompt" -> text(prompt)))(inner.query(prompt))
        def queryBatched(prompts: Vector[String]): Vector[String] =
          recorder.call("llmQueryBatched", args("prompts" -> summon[Data[Vector[String]]].encode(prompts)))(
            inner.queryBatched(prompts)
          )
        // The journal gets the paths and not the bytes of the images (choice 24).
        override def queryImages(prompt: String, paths: Vector[String])(using files: Files): String =
          recorder.call(
            "llmQueryImages",
            args("prompt" -> text(prompt), "paths" -> summon[Data[Vector[String]]].encode(paths))
          )(inner.queryImages(prompt, paths)(using files))
    },
    children = bindings.children.map { inner =>
      new Children:
        def rlm[A: Data](task: String, inputs: Map[String, String]): A =
          recorder.call(
            "rlm",
            args("task" -> text(task), "inputs" -> summon[Data[Map[String, String]]].encode(inputs))
          )(inner.rlm[A](task, inputs))
        def rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])]): Vector[Either[String, A]] =
          recorder.call(
            "rlmBatched",
            args("tasks" -> summon[Data[Vector[(String, Map[String, String])]]].encode(tasks))
          )(
            inner.rlmBatched[A](tasks)
          )
    },
    sessions = bindings.sessions.map(recordedSessions(_, recorder)),
    hostShell = bindings.hostShell.map { inner =>
      val directory =
        base.getOrElse(throw IllegalArgumentException("Host execution needs a working directory.")).toString
      new HostShell:
        def exec(command: String): String =
          synchronized {
            val fields = Vector("command" -> text(command), "directory" -> text(directory))
            // Bind the grant to the original arguments even if the journal learns a new secret before it records them.
            val digest     = MessageDigest.getInstance("SHA-256").digest(args(fields*).print.getBytes(UTF_8))
            val invocation = args((fields :+ ("digest" -> text(HexFormat.of().formatHex(digest))))*)
            recorder.call(GuardRule.HostExecOp, invocation)(inner.exec(command))
          }
    }
  )

/** `recorded(h)` of 5.3 for the handler of `Sessions` (8.7): the operations `sessions`, `tell`, `start`, `observe`,
  * `zoom` and `search`, each with its arguments, and the value of each call through its `Data`. The arguments of
  * `start` hold `kind`, the name of the case of its scope, so a guard rule can ask for a `Directory` scope. `zoom` of
  * another session has the arguments `session` and `ref`, so a guard rule can tell it from `zoom(ref)` of the turn.
  * `search` of another session has the arguments `session` and `query`, for the same reason. `tell` and `start` are not
  * read-only, so their intents reach the disk before they run (4.1).
  */
private def recordedSessions(inner: Sessions, recorder: Recorder): Sessions =
  def args(pairs : (String, Json)*): Json      = Json.Object(Chunk.from(pairs))
  def text(value : String): Json               = Json.String(value)
  def session(ref: SessionRef): (String, Json) = "session" -> text(ref.id)
  new Sessions:
    def list(): Vector[SessionCard]                      = recorder.call("sessions", Json.Null)(inner.list())
    def tell(ref: SessionRef, message: String): Delivery =
      recorder.call("tell", args(session(ref), "message" -> text(message)))(inner.tell(ref, message))
    def start(goal: String, scope: Scope, strategy: StrategyName, loop: Int): SessionRef =
      // The turns of the loop go into the intent, so the fold of this session counts them (8.5).
      val called = args(
        "goal"     -> text(goal),
        "kind"     -> text(scope.productPrefix),
        "scope"    -> summon[Data[Scope]].encode(scope),
        "strategy" -> text(strategy.toString),
        "loop"     -> Json.Number(loop)
      )
      recorder.call("start", called)(inner.start(goal, scope, strategy, loop))
    def observe(ref: SessionRef, question: String)(using Llm): String =
      recorder.call("observe", args(session(ref), "question" -> text(question)))(inner.observe(ref, question))
    def zoom(ref: SessionRef, part: String): String =
      recorder.call("zoom", args(session(ref), "ref" -> text(part)))(inner.zoom(ref, part))
    def search(ref: SessionRef, query: String): String =
      recorder.call("search", args(session(ref), "query" -> text(query)))(inner.search(ref, query))
