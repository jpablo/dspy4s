package dspy4s.harness.guest

// A cell runs with capture checking, and the modes are capabilities: the bare type reads, and `T^` also writes.
import language.experimental.captureChecking

import caps.assumeSafe

/** A capability with a read-only view. The bare type can only read, and `T^` can also change something. */
@assumeSafe trait Cap extends caps.Stateful, caps.ExclusiveCapability

/** The files of the workspace. The bare `Files` can only read, and `Files^` can also write. */
@assumeSafe trait Files extends Cap:
  def read(path: String): String

  /** The size of the file in bytes. */
  def fileSize(path: String): Long

  /** At most `count` lines of the file from the line `from`, with the limits of `api.readLines`. */
  def readLines(path: String, from: Long, count: Int): Vector[String]

  /** At most `max` lines of the file from the line `from` to the line `to` that match `pattern`, with the limits of
    * `api.grep`.
    */
  def grep(path: String, pattern: String, max: Int, from: Long, to: Long): Vector[Hit]

  update def write(path: String, content: String): Unit

  /** Replaces the one place of `oldText` in the file with `newText`. A file where `oldText` occurs no time, or more
    * than one time, is an error, and the file does not change.
    */
  update def edit(path: String, oldText: String, newText: String): Unit

/** Commands in the workspace. A session has this capability, or it has none. */
@assumeSafe trait Shell extends caps.ExclusiveCapability:
  def exec(command: String)(using Files^): String

  /** The lines of a saved command result in this session. */
  def execOutput(cell: Long, from: Int, count: Int, command: Int): String =
    throw UnsupportedOperationException("execOutput: this shell has no saved command output")

  /** Starts a job. With `report`, the end of the job sends a message to the session. */
  def spawn(command: String, report: Boolean = false)(using Files^): JobId
  def jobOutput(job: JobId): String

  /** Blocks until the job ends or the time is up. */
  def waitJob(job: JobId, maxSeconds: Int): JobStatus
  def stopJob(job: JobId): Unit

/** Runs approved commands in the workspace with the OS permissions of the user. */
@assumeSafe trait HostShell extends caps.ExclusiveCapability:
  def exec(command: String): String

/** An LM call from a cell. A batch is one call, and the host runs its prompts at the same time. */
@assumeSafe trait Llm extends caps.ExclusiveCapability:
  def query(prompt: String): String
  def queryBatched(prompts: Vector[String]): Vector[String]

  /** The answer of the model to `prompt` with the images at `paths` (choice 24). The handler reads the files, so the
    * call takes `Files`. An `Llm` with no image call throws.
    */
  def queryImages(prompt: String, paths: Vector[String])(using Files): String =
    throw UnsupportedOperationException("llmQueryImages: this host has no image call")

/** The network. Only a mode with `Network^` gives it, and the proxy of the sandbox applies the host list. */
@assumeSafe trait Network extends caps.ExclusiveCapability:
  /** The body of the answer to a GET request, as text. */
  def get(url: String): String

  /** Saves the body of the answer to a GET request to a new file in TMPDIR, and gives the path of the file. */
  def download(url: String): String

/** The session state that survives a restart. The bare `Store` can only load, and `Store^` can also store. */
@assumeSafe trait Store extends Cap:
  def keys: Vector[String]
  def load[A: Data](key: String): Option[A]
  update def store[A: Data](key: String, value: A): Unit

/** Other sessions. The bare `Sessions` can only look, and `Sessions^` can also start work and send messages. The
  * folder of the journals is closed to `Files`, so `zoom` and `observe` are the only ways to read another session.
  */
@assumeSafe trait Sessions extends Cap:
  /** The cards of the other sessions of the host, the newest first. */
  def list(): Vector[SessionCard]

  /** Sends `message` to that session. It returns after the session keeps the message, and its value tells whether a
    * turn reads the message or the message waits for the person of that session.
    */
  update def tell(session: SessionRef, message: String): Delivery

  /** Starts a session in the background. Its report comes back as a message that starts a turn. The scope is a
    * `Scratch`, a `Worktree` or a `Directory`, as `api.start` tells. A `Home` or a `Fork` scope gives an error. A
    * `loop` above 0 gives the new session a goal loop of that many turns from the loop of this session.
    */
  update def start(goal: String, scope: Scope, strategy: StrategyName, loop: Int): SessionRef

  /** A read-only `rlm` with the journal of that session as an input. It changes nothing in that session. */
  def observe(session: SessionRef, question: String)(using Llm^): String

  /** A part of the memory of a session, as `zoom(ref)` gives for this session. `ref` is level.index, for example `0.0`
    * for the first message of that session.
    */
  def zoom(session: SessionRef, ref: String): String

  /** The messages of a session that hold each word of `query`, as `search(query)` gives for this session. */
  def search(session: SessionRef, query: String): String

/** A child inside the cell. A closed session has this capability, and it can only look at the other sessions. */
@assumeSafe trait Children extends Cap:
  update def rlm[A: Data](task: String, inputs: Map[String, String]): A

  /** One result for each task, in the order of the tasks: the value of the child, or the error of a child that failed.
    */
  update def rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])]): Vector[Either[String, A]]

/** What a cell gets from the host with no capability: the clock and the input values of the session. The
  * preamble of each mode binds it as a given, so a cell cannot make one. `now` is a guest API call, so the journal
  * records its value. An input is not an effect, because the journal already holds the value.
  */
@assumeSafe trait Turn:
  def now(): Long

  /** The `Json` of the input field `name`, or `None` for an unknown name. */
  def input(name: String): Option[zio.blocks.schema.json.Json]

  /** A part of the memory of this session: the message of a reference of level 0, or
    * the lines of the two halves of a summary line, each with its reference. A session with no memory tree, or an
    * unknown reference, gives an error.
    */
  def zoom(ref: String): String

  /** The messages of this session that hold each word of `query`, newest first, each with its reference and a short
    * excerpt. `zoom` of a reference reads the whole message.
    */
  def search(query: String): String

  /** A page or a part of a page of the manual of the harness. The empty topic gives the list of the topics, and an
    * unknown topic gives an error.
    */
  def manual(topic: String): String

  /** The text of a command of the terminal client that a cell can run for this session, as the client shows it. A line
    * that a cell cannot run gives an error with the reason.
    */
  def command(line: String): String

/** A command that continues after its cell ends. The id is plain data, so it stays valid in a later cell, and the
  * store can hold it.
  */
@assumeSafe final case class JobId(cell: Long, n: Int) derives Data
@assumeSafe object JobId

/** What `waitJob` gives. */
@assumeSafe enum JobStatus derives Data:
  case Running
  case Exited(code: Int)
  case Stopped
  case Lost

@assumeSafe object JobStatus

/** A line of a file that `grep` found: the number of the line, from 1, and its text. */
@assumeSafe final case class Hit(line: Long, text: String) derives Data
@assumeSafe object Hit

/** A guard needs a person for this call. The handler throws it before the call runs. Safe mode rejects its
  * constructor, so a cell cannot make one.
  */
final case class NeedsApproval(op: String, argument: String)
    extends RuntimeException(s"$op($argument) needs an approval. End the turn and ask the person.")

/** The functions that a cell calls. Each one takes its capability as a given, so the mode limits what compiles. */
@assumeSafe object api:
  /** Prints `value` to the output of the cell. The next step sees this output. A long output is cut, so print only
    * what the next step needs.
    */
  def println(value: Any): Unit = scala.Console.println(value)

  /** Milliseconds since the epoch. A guest API call, so the journal records its value. */
  def now()(using t: Turn): Long = t.now()

  /** The value of an input field of this session. It needs no capability, because it reads only what the
    * session got. A value that does not fit the type throws a `DataError` with its path, and the cell fails.
    */
  def input[A](name: String)(using t: Turn, d: Data[A]): A =
    t.input(name) match
      case Some(value) => d.decode(value, name).fold(error => throw error, identity)
      case None        => throw IllegalArgumentException(s"this session has no input with the name $name")

  /** The text of the file at `path`, in UTF-8. A path is relative to the folder of the session, or an absolute path in
    * it. A missing file, a path outside the folder, and a closed file such as `.env` give an error.
    */
  def read(path: String)(using f: Files): String                                  = f.read(path)

  /** The size of the file at `path` in bytes. The call reads no text, so it is fast for a file of each size. The path
    * has the rules of `read`.
    */
  def fileSize(path: String)(using f: Files): Long                                = f.fileSize(path)

  /** At most `count` lines of the file at `path` in UTF-8, from the line `from`. The first line has the number 1. Use
    * it for a part of a large file, because `read` gives the whole file. The path has the rules of `read`. `count` is
    * at most 1000. A line keeps at most 2000 characters, and the end of a cut line tells the size of the line in bytes.
    * The lines of one call have at most 100000 characters, so a call can give fewer lines than `count`. The end of the
    * file also gives fewer lines, and an empty Vector comes after the end. So read the next part from
    * `from + lines.size`.
    */
  def readLines(path: String, from: Long, count: Int)(using f: Files): Vector[String] =
    f.readLines(path, from, count)

  /** The lines of the file at `path` that contain a match of the regular expression `pattern` of java.util.regex, in
    * the order of the file. Each `Hit` has the number of its line and its text, with the limits of `readLines`. The
    * search stops after `max` hits, or when the texts of the hits have 100000 characters. `max` is at most 1000. The
    * pattern sees the first 100000 bytes of each line. Example: `grep("logs/app.log", "ERROR|WARN", 50)`.
    *
    * A pattern of plain words with `|` between them, for example `(?i)disk|space|full`, is the fastest kind: it can be
    * 7 times faster than a pattern with other parts of a regular expression. It can start with `(?i)`, and it can have
    * one group around all the words. A backslash before a character such as `.` makes the character part of a word.
    *
    * `from` and `to` set the first and the last line of the search, and the search includes both. Search a range when
    * you know where to look, because the search of a large file reads the file to the line `to`. Example: the WARN
    * lines in the 200 lines before the line 5000 are `grep("logs/app.log", "WARN", from = 4800, to = 4999)`.
    */
  def grep(path: String, pattern: String, max: Int = 100, from: Long = 1, to: Long = Long.MaxValue)(using
      f: Files
  ): Vector[Hit] = f.grep(path, pattern, max, from, to)

  /** Writes `content` to the file at `path`, in UTF-8. The text replaces the whole file, and the call makes the folders
    * that the path needs. A path outside the folder, or in a read-only part such as `.git`, gives an error.
    */
  def write(path: String, content: String)(using f: Files^): Unit                 = f.write(path, content)

  /** Replaces the one place of `oldText` in the file at `path` with `newText`, for a small change of a large file. No
    * place, or more than one place, of `oldText` gives an error, and the file does not change.
    */
  def edit(path: String, oldText: String, newText: String)(using f: Files^): Unit = f.edit(path, oldText, newText)

  /** The body of the answer to a GET request to `url`, as text. The host list of the session can refuse the host. */
  def httpGet(url: String)(using n: Network^): String                              = n.get(url)

  /** Saves the body of the answer to a GET request to `url` to a new file in TMPDIR, and gives the path of the file.
    * The call takes each kind of body, for example an image for `llmQueryImages` or a PDF for a command. The name of
    * the file comes from the end of the URL. A body of more than 50 MB fails the call. The host list of the session
    * can refuse the host. The file stays until the session ends.
    */
  def httpDownload(url: String)(using n: Network^): String                         = n.download(url)

  /** Runs `command` with `/bin/sh -c` in the folder of the session, waits for its end, and gives its standard output
    * and its standard error as one text. The command gets no standard input. A last line tells when the exit code is
    * not 0, when the output was too long and was cut, or when the command ran too long and stopped. Use `spawn` for a
    * long command.
    */
  def exec(command: String)(using s: Shell^, f: Files^): String                    = s.exec(command)

  /** Runs a command outside the sandbox. End the turn when it asks for approval and tell the person to use
    * `/allow N once` with the call number shown in the terminal. Repeat the same command after approval.
    */
  def hostExec(command: String)(using s: HostShell^): String = s.exec(command)

  /** At most `count` lines of saved `exec` output from line `from`. The cut notice gives the cell number.
    * Line numbers start at 1. If the cell saved more than one command result, `command` selects one in call order,
    * starting at 1. Print the lines you need, or take a smaller part of a long line before printing.
    */
  def execOutput(cell: Long, from: Int, count: Int, command: Int = 1)(using s: Shell): String =
    s.execOutput(cell, from, count, command)

  /** Starts `command` as a job, and gives its id at once. The job continues after the cell ends. With `report`, the end
    * of the job sends a message to the session. Use the id with `jobOutput`, `waitJob` and `stopJob`.
    */
  def spawn(command: String, report: Boolean = false)(using s: Shell^, f: Files^): JobId = s.spawn(command, report)

  /** The output of `job` until now: its standard output and its standard error as one text. A very long output keeps
    * only its last part.
    */
  def jobOutput(job: JobId)(using s: Shell^): String                               = s.jobOutput(job)

  /** Waits until `job` ends or `maxSeconds` pass, and gives its status. The status is `Running` when the time ends
    * first.
    */
  def waitJob(job: JobId, maxSeconds: Int)(using s: Shell^): JobStatus             = s.waitJob(job, maxSeconds)

  /** Stops `job`. A job that this call stops gets the status `Stopped`. */
  def stopJob(job: JobId)(using s: Shell^): Unit                                   = s.stopJob(job)

  /** The answer of a model to `prompt`. The model sees only the prompt and nothing of this session, so put each fact
    * that it needs into the prompt. Each query uses one model call of the budget.
    */
  def llmQuery(prompt: String)(using l: Llm^): String                              = l.query(prompt)

  /** The answers to `prompts`, in the order of the prompts. The host runs some queries at the same time, and each query
    * uses one model call of the budget. When a query fails, the call fails, and the error gives its index.
    */
  def llmQueryBatched(prompts: Vector[String])(using l: Llm^): Vector[String]      = l.queryBatched(prompts)

  /** The answer of the model of this session to `prompt`, with the images at `paths`. Use it to look at an image file,
    * for example to read its text or to describe a chart: the answer is text, and you see only the answer. The model
    * sees only the prompt and the images, so put each fact that it needs into the prompt. A path has the rules of
    * `read`, or it is an absolute path in TMPDIR, where a command can save a download. A call takes at most 8 PNG,
    * JPEG, GIF or WebP files of at most 20 MB each, and a side longer than 2048 pixels goes as a smaller copy. The call
    * uses one model call of the budget. It fails when the model of this session takes no images.
    */
  def llmQueryImages(prompt: String, paths: Vector[String])(using l: Llm^, f: Files): String =
    l.queryImages(prompt, paths)

  /** The keys of the store of this session, in order. */
  def keys()(using s: Store): Vector[String]                                       = s.keys

  /** The value of `key` in the store, or `None` when the store has no such key. A value that does not fit the type `A`
    * gives an error.
    */
  def load[A: Data](key: String)(using s: Store): Option[A]                        = s.load[A](key)

  /** Keeps `value` under `key` in the store of this session, which survives a restart. The value goes into the store
    * only when the cell completes, so a failed cell changes nothing in the store.
    */
  def store[A: Data](key: String, value: A)(using s: Store^): Unit                 = s.store(key, value)

  /** The cards of the other sessions of the host, the newest first. */
  def sessions()(using s: Sessions): Vector[SessionCard]                           = s.list()

  /** Sends `message` to `session`. The call returns after the session keeps the message. Its value tells whether a
    * turn of that session reads the message, or the message waits for the person of that session.
    */
  def tell(session: SessionRef, message: String)(using s: Sessions^): Delivery     = s.tell(session, message)

  /** The answer to `question` about `session`. A read-only child reads the journal of that session, and it changes
    * nothing there.
    */
  def observe(session: SessionRef, question: String)(using s: Sessions, l: Llm^): String = s.observe(session, question)

  /** A part of the memory of `session`. `ref` is a reference of that memory, level.index, as for `zoom(ref)` of this
    * session: for example `0.0` for its first message. A part of level 0 gives its message, and a summary part gives
    * its two halves with their references. An error names the parts that zoom, so zoom one of them.
    */
  def zoom(session: SessionRef, ref: String)(using s: Sessions): String            = s.zoom(session, ref)

  /** The messages of `session` that hold each word of `query`, with no regard to case, newest first: at most 10, each
    * as its reference `0.i` and a short excerpt, as `search(query)` gives for this session. `zoom(session, "0.i")`
    * reads the whole message. Use it to find a detail in the work of a session, for example
    * `println(search(session, "test failed"))`.
    */
  def search(session: SessionRef, query: String)(using s: Sessions): String = s.search(session, query)

  /** A part of the memory of this session. `ref` is a reference of the memory, for example `3.5`: the message of
    * a reference `0.i`, or the two lines under a summary line. It needs no capability, because it reads only this
    * session.
    */
  def zoom(ref: String)(using t: Turn): String = t.zoom(ref)

  /** The messages of this session that hold each word of `query`, with no regard to case, newest first: at most 10,
    * each as its reference `0.i` and a short excerpt. `zoom("0.i")` reads the whole message. Use it to find a detail
    * of an earlier turn that no summary names, for example `println(search("model list gpt-6"))`. It needs no
    * capability, because it reads only this session.
    */
  def search(query: String)(using t: Turn): String = t.search(query)

  /** The manual of the harness, for a question of the person about the harness: its parts, its words, the commands
    * and the keys of the client, the sessions, the sandbox, the limits and the setup. The empty topic gives the list of
    * the pages and their parts. A page, for example `memory`, gives the start of the page and the list of its parts. A
    * page and the title of one of its parts, for example `sessions/Scopes`, gives that part. A long text comes in
    * pieces: its end names the next piece, for example `sessions/Scopes#2`. Print the text to read it. It needs no
    * capability.
    */
  def manual(topic: String = "")(using t: Turn): String = t.manual(topic)

  /** Runs a command of the terminal client for this session, and gives the text that the client shows for it. These
    * show a state at once: `/status`, `/config`, `/jobs`, `/reasoning` and `/goal`. These change something, so the
    * call waits for the approval of the person: `/reasoning LEVEL`, `/goal set TEXT`, `/goal off` and `/inspect`. Only the
    * person types the other commands, for example `/allow`, `/goal on` and `/close`, so a cell gets an error with the
    * reason. A session with no terminal client cannot run a command, and only a session that the person started, or
    * the controller, can run a change.
    */
  def command(line: String)(using t: Turn): String = t.command(line)

  /** Starts a session in the background with `goal` in `scope` and the context strategy `strategy`. The report of the
    * session comes back as a message that starts a turn. `start` takes these scopes:
    *   - `Scope.Scratch("")`: a new empty folder that the host makes.
    *   - `Scope.Worktree("", branch, repo, base)`: a local clone of the repository `repo`, with the new branch
    *     `branch` from `base`. After each turn, the host puts the branch back into `repo`.
    *   - `Scope.Directory(path)`: a folder of the person at the absolute path `path`. The controller asks the person
    *     first.
    *
    * `start` refuses a `Home` and a `Fork` scope.
    *
    * With `loop` above 0, the new session goes on by itself until its goal is met, for at most `loop` turns. The turns
    * come from the goal loop of this session, which the person turned on: `start` refuses more turns than that loop
    * has left.
    */
  def start(goal: String, scope: Scope, strategy: StrategyName, loop: Int = 0)(using s: Sessions^): SessionRef =
    s.start(goal, scope, strategy, loop)

  /** Runs a child with `task`, and gives the value of its `submit`. Each input is a `String` val of the child. The
    * prompt of the child shows only the start of an input, so give a long text as an input, not in the task.
    */
  def rlm[A: Data](task: String, inputs: Map[String, String] = Map.empty)(using c: Children^): A =
    c.rlm[A](task, inputs)

  /** Runs one child for each task and its inputs, some at the same time. It gives one result for each task, in the
    * order of the tasks: `Right` with the value of the child, or `Left` with the error of a child that failed. A
    * failed child does not stop the other children, so use the values of the children that did not fail. The children
    * share the files of this session, so give each child its own file to write. Example:
    * `val counts = rlmBatched[Int](parts.map(part => ("Count the errors in text.", Map("text" -> part))))`, then
    * `counts.collect { case Right(n) => n }.sum`.
    */
  def rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])])(using c: Children^): Vector[Either[String, A]] =
    c.rlmBatched[A](tasks)
