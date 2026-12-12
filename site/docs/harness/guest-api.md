# The guest API

A cell is the Scala 3 code of one step of the model. The cell acts only through the functions of the guest API. With
them, it reads and writes files, runs commands, asks a model, and keeps values in the store. The harness compiles each cell in a
REPL with capture checking and safe mode.

Each function takes its capability as a `using` parameter. The REPL binds a given only for each capability that the
mode of the session gives. Thus a call that the mode does not give does not compile.

## The capabilities and the calls

There are seven capabilities: `Files`, `Shell`, `Network`, `Llm`, `Store`, `Sessions` and `Children`. The bare type of
a capability can only read. The type `T^` can also change something. For example, the bare `Files` gives `read`,
`fileSize`, `readLines` and `grep`, and `Files^` also gives `write` and `edit`. Seven calls need no capability, and each cell can use them.

| Call | Needs | What it does |
|---|---|---|
| `println(value: Any): Unit` | nothing | Prints to the output of the cell. The next step sees this output. |
| `now(): Long` | nothing | Gives the milliseconds since the epoch. The journal records the value. |
| `input[A: Data](name: String): A` | nothing | Gives the value of an input field of the session. The sessions of the terminal client have no input field. |
| `submit(value: String): Nothing` | nothing | Ends the cell and the turn with the value. See [submit](#submit). |
| `zoom(ref: String): String` | nothing | Gives a part of the memory of this session. See [Memory](memory.md). |
| `command(line: String): String` | nothing | Runs a command of the terminal client for this session, and gives the text that the client shows for it. `/status`, `/config`, `/jobs`, `/reasoning` and `/goal` show a state at once. `/reasoning LEVEL`, `/goal set TEXT`, `/goal off` and `/inspect` change something, so the call waits for your approval (`/allow`). Each other command gives an error with the reason. See [The commands that the model runs](terminal-client.md#the-commands-that-the-model-runs). |
| `manual(topic: String = ""): String` | nothing | Gives a part of this manual, for a question of the person about the harness. The empty topic gives the list of the pages and their parts. A page, for example `memory`, gives the start of the page and the list of its parts. A page and the title of one of its parts, for example `sessions/Scopes`, gives that part. A text that is longer than the output of a cell comes in pieces, and the end of each piece names the next one, for example `sessions/Scopes#2`. An unknown topic gives an error. |
| `read(path: String): String` | `Files` | Gives the text of a file in UTF-8. A path is relative to the folder of the session. A file that does not exist, a path outside the folder, or a closed file such as `.env` gives an error. |
| `fileSize(path: String): Long` | `Files` | Gives the size of a file in bytes. It reads no text. The path has the rules of `read`. |
| `readLines(path: String, from: Long, count: Int): Vector[String]` | `Files` | Gives at most `count` lines of a file from the line `from`. The first line is 1. See [Large files](#large-files). |
| `grep(path: String, pattern: String, max: Int = 100, from: Long = 1, to: Long = Long.MaxValue): Vector[Hit]` | `Files` | Gives at most `max` lines of a file that match the regular expression `pattern`, from the line `from` to the line `to`. A `Hit` has the number of its line and its text. See [Large files](#large-files). |
| `write(path: String, content: String): Unit` | `Files^` | Replaces the whole file, and makes the folders of the path. A read-only part such as `.git` gives an error. |
| `edit(path: String, oldText: String, newText: String): Unit` | `Files^` | Replaces the one place of `oldText`. No place, or more than one place, gives an error, and the file does not change. |
| `exec(command: String): String` | `Shell^`, `Files^` | Runs the command with `/bin/sh -c` in the folder of the session, waits for its end, and gives stdout and stderr as one text. |
| `execOutput(cell: Long, from: Int, count: Int, command: Int = 1): String` | `Shell` | Reads saved output from an `exec` call in this session. Line numbers and command numbers start at 1. |
| `spawn(command: String, report: Boolean = false): JobId` | `Shell^`, `Files^` | Starts a job, and gives its id at once. With `report = true`, the end of the job sends a message to the session. |
| `jobOutput(job: JobId): String` | `Shell^` | Gives the output of the job until now. A very long output keeps only its last part. |
| `waitJob(job: JobId, maxSeconds: Int): JobStatus` | `Shell^` | Waits until the job ends or `maxSeconds` pass. The status is `Running`, `Exited(code)`, `Stopped` or `Lost`. |
| `stopJob(job: JobId): Unit` | `Shell^` | Stops the job. Its status is then `Stopped`. |
| `httpGet(url: String): String` | `Network^` | Gives the body of the answer to a GET request, as text. The host list of the session can refuse the host. A body that is not text, for example an image, gives an error. |
| `httpDownload(url: String): String` | `Network^` | Saves the body of the answer to a GET request to a new file in TMPDIR, and gives the path of the file. Each kind of body is allowed, up to 50 MB. The file stays until the session ends. |
| `llmQuery(prompt: String): String` | `Llm^` | Gives the answer of a model. The model sees only the prompt, so put each fact that it needs into the prompt. |
| `llmQueryBatched(prompts: Vector[String]): Vector[String]` | `Llm^` | Gives the answers in the order of the prompts. The host runs some prompts at the same time. |
| `llmQueryImages(prompt: String, paths: Vector[String]): String` | `Llm^`, `Files` | Gives the answer of the model of the session to the prompt with the images. A path has the rules of `read`, or it is an absolute path in TMPDIR. At most 8 PNG, JPEG, GIF or WebP files of at most 20 MB each. The model must take images (see [Providers](providers.md)). |
| `keys(): Vector[String]` | `Store` | Gives the keys of the store of this session, in order. |
| `load[A: Data](key: String): Option[A]` | `Store` | Gives the value of the key, or `None`. A value that does not fit the type `A` gives an error. |
| `store[A: Data](key: String, value: A): Unit` | `Store^` | Keeps the value under the key. The store survives a restart. |
| `sessions(): Vector[SessionCard]` | `Sessions` | See [Sessions and the controller](sessions.md). |
| `observe(session: SessionRef, question: String): String` | `Sessions`, `Llm^` | See [Sessions and the controller](sessions.md). |
| `zoom(session: SessionRef, ref: String): String` | `Sessions` | See [Sessions and the controller](sessions.md). |
| `search(session: SessionRef, query: String): String` | `Sessions` | See [Sessions and the controller](sessions.md). |
| `tell(session: SessionRef, message: String): Delivery` | `Sessions^` | See [Sessions and the controller](sessions.md). |
| `start(goal: String, scope: Scope, strategy: StrategyName, loop: Int = 0): SessionRef` | `Sessions^` | See [Sessions and the controller](sessions.md). |
| `rlm[A: Data](task: String, inputs: Map[String, String] = Map.empty): A` | `Children^` | Runs a child with the task, and gives the value of its `submit`. |
| `rlmBatched[A: Data](tasks: Vector[(String, Map[String, String])]): Vector[Either[String, A]]` | `Children^` | Runs one child for each task, some at the same time. Gives one result for each task, in the order of the tasks: `Right` with the value of the child, or `Left` with the error of a child that failed. |

A cell of a work session reads a file and counts its lines:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:read-and-count"
```

A later cell can use the names of an earlier cell, for example `lines`. This cell writes a file and changes one
place:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:write-and-edit"
```

Use `exec` for a short command. Use `spawn` for a long command, because a job continues after its cell ends:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:run-a-job"
```

For the limits of the commands and the files, see [The sandbox and approvals](sandbox.md).

A batch of queries is one call. Give the text that the model needs inside each prompt:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:ask-a-model"
```

## Large files

`read` gives the whole file, and the journal records the whole text. For a large file, use the three calls that read
a part. Each call keeps at most one line in memory, so the size of the file has no limit. The journal records only
the small value of each call:

- `fileSize` gives the size in bytes, and it reads no text.
- `grep` finds the lines that match a regular expression, with their numbers. With `from` and `to`, it searches only
  the lines of that range.
- `readLines` reads the lines near a line number.

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:read-a-large-file"
```

A search reads the file from its start to the line `to`. The lines before `from` cost only the search of their line
ends, and the search reads no line after `to`. So when you know where to look, search a range, for example the lines
before an error:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:search-a-range"
```

The pattern also decides the time of a search. A pattern of plain words with `|` between them is the fastest kind,
for example `(?i)disk|space|full` or `payments\.internal`. It can start with `(?i)`, and it can have one group around
all the words. A backslash before a character such as `.` makes the character part of a word. On a log of 1 GB, a
search for such a pattern took 0.9 to 2.2 s. A pattern with other parts of a regular expression, for example
`ERROR.*timeout`, goes to java.util.regex. When such a pattern also has `|` or `(?i)`, a search of 1 GB can take 3 to
16 s.

To work on all of a large file, read it in parts, and give each part to a model:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:read-in-parts"
```

Each query uses one model call of the budget of the turn, and a turn has 200 calls by default. The status of each
step tells the model the calls that are left. A batch with more prompts than the calls that are left fails before its
first call. So give the model only the parts that it needs, for example the parts that `grep` found.

| Limit | Value | What happens |
|---|---|---|
| The lines of one `readLines` call, and the hits of one `grep` call | 1,000 | A higher `count` or `max` gives an error. |
| The range of one `grep` call | `from` is 1 or more, and `to` is `from` or more | A different range gives an error. |
| The characters of one line | 2,000 | The line is cut, and its end tells the size of the line in bytes, for example `… [cut: the line has 52000 bytes]`. |
| The characters of the lines of one call | 100,000 | The call gives fewer lines. Read the next part from `from + lines.size`. |
| The bytes of one line that `grep` sees | 100,000 | The pattern does not see the rest of a longer line. |

A line ends at `\n`. A `\r` before the `\n` is not part of the line. A line after the end of the file gives an
empty `Vector`.

## Children

A child is a second session that a cell starts with `rlm` or `rlmBatched`. It gets a task and some text inputs, it
works with its own cells, and it gives one value with `submit`. Use children when a part of the work needs its own
steps, for example the cause of each error in a large log.

By default, the sessions of the terminal client have no children. To turn them on, open the settings of the
inspector at `/config`, set `Work mode` to `Work mode with read-only children (rlm)`, and save. The next start of the
client gives this mode to each new session. A session that exists keeps its mode.

This cell finds the errors of a log with `grep`, and starts one child for each error. Each child gets the lines near
its error as the input `near`, and the path of the log as the input `log`:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/children.scala:a-child-for-each-error"
```

A child of a work session:

- reads the files of the folder of its session with `read`, `fileSize`, `readLines` and `grep`. It cannot write a
  file, run a command, or use the network.
- asks a model with `llmQuery` and `llmQueryBatched`, and keeps values in its own store.
- cannot start its own children. The depth limit is 1 by default, so a child has no `Children` and cannot call
  `rlm`. The setting `Child depth` of the inspector changes the limit.
- has the steps of a turn (10 by default) and the model of its session. It must call `submit`. A child that ends with
  no `submit` makes the call of `rlm` fail, and the error gives the last text of the child.
- has its own journal, in the file `children/<session>.<child>.db` under the root of the host. The child writes
  each entry to the file when the entry commits, so a stop of the client keeps the entries of a child that runs. The
  exchange file of the session holds its model calls, with the key `child`.

Each step of a child and each query uses one model call of the budget of the turn: 200 calls by default. The session
keeps the calls of its own next steps, so the queries and the children cannot spend them. Thus after a failed batch,
the session can still tell you what it found. The status of each step of the session gives the model the two counts.
For example, at the first step of a turn with 10 steps and one step that only answers:

```text
The budget of this turn has 189 model calls left for queries and children. It keeps 10 more calls for the next steps of this session.
```

A batch with more prompts or tasks than the calls that are left fails before its first call, and the error gives the
number of calls that are left:

```text
rlmBatched: 40 children need at least 40 model calls, and the budget has only 25 calls left for queries and children. No call ran. Send at most 25, for example only the parts that grep found.
```

`rlmBatched` runs at most 4 children at the same time. A child that fails does not stop the other children: its
result is `Left` with its error, for example the last text of a child that gave no value with `submit`. The cell above
prints each error. A cell that waits for its children longer than the wall time of a cell (15 minutes) stops.

## Modes

A mode gives each capability one of three levels: `None`, `Read` or `Full`. `Full` gives `T^`. `Read` gives the bare
type, but only for `Files`, `Store` and `Sessions`. For `Shell`, `Network`, `Llm` and `Children`, `Read` gives
nothing.

The `HostShell` capability comes from an explicit `--host-exec` launch for the selected session. It gives
`hostExec(command)`, which runs a host command after a single-use approval from the person.
See [Host execution](sandbox.md#host-execution).

| Capability | Work session | Work session with children | Open mode | Child of a work session | Controller | `Mode.full` | `Mode.readOnly` |
|---|---|---|---|---|---|---|---|
| `Files` | `Full` | `Full` | `Full` | `Read` | `Read` | `Full` | `Read` |
| `Shell` | `Full` | `Full` | `Full` | `None` | `None` | `Full` | `None` |
| `Network` | `None` | `None` | `Full` | `None` | `None` | `Full` | `None` |
| `Llm` | `Full` | `Full` | `Full` | `Full` | `Full` | `Full` | `Full` |
| `Store` | `Full` | `Full` | `Full` | `Full` | `Full` | `Full` | `Full` |
| `Sessions` | `None` | `None` | `None` | `None` | `Full` | `Full` | `Read` |
| `Children` | `None` | `Full` | `Full` | `None` | `None` | `Full` | `None` |

The terminal client starts its sessions with the modes of the first five columns. A child at the depth limit has no
`Children`, and the default limit is 1, so the column of a child shows `None`. Thus only a session in the Open mode
can call `httpGet`. Only a session in the mode with children or in the Open mode can call `rlm` or `rlmBatched` (see
[Children](#children)). A child of a session in the Open mode has no network. In the Open mode, `httpGet` refuses each
name and address of this computer, for example `localhost`. It refuses before it sends a request
([The Open mode](sandbox.md#the-open-mode)). In a work session, `httpGet` gives this error:

```text
No given instance of type dspy4s.harness.guest.Network^ was found for parameter n of method httpGet in object api
```

The model gets an API reference: the parts of the source of the guest API that compile in its mode. The reference
starts with these two lines:

```text
// The guest API. A cell is Scala 3 with capture checking and safe mode.
// The reference shows only the calls that the mode of this session gives.
```

## Safe mode and capture checking

Safe mode limits the code that a cell can call. A cell can call the guest API and the parts of the Scala library that
safe mode allows. Examples are `Vector`, `Map`, `Option`, `scala.util.Try` and `java.time.Instant`. A cell cannot
make a thread or an executor, or stop the JVM. It reads the files and the environment only through the guest API.
These calls do not compile:

- `new Thread(...)` and `scala.concurrent.ExecutionContext.global`
- `System.exit`, `System.getenv` and `java.nio.file.Files`
- `System.currentTimeMillis` (use `now()`)
- `asInstanceOf` and `sys.error`

The error names the definition, for example
`Cannot refer to class Thread in package java.lang from safe code since it is neither compiled in safe mode nor tagged with @assumedSafe`.
For some errors, the harness adds a hint line. This cell gets the hint of `sys.error`:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:refused-by-safe-mode"
```

```text
-- Error: ----------------------------------------------------------------------
1 |sys.error("the build failed")
  |^^^^^^^^^
  |Cannot refer to method error in package object sys from safe code since it is neither compiled in safe mode nor tagged with @assumedSafe
1 error found
Hint: Safe mode refuses sys.error. To fail the cell with a message, use throw IllegalStateException("the reason").
```

Capture checking gives the two levels of a capability: the bare type and `T^`. It also refuses a top-level `var`,
and a capability in a place that must be pure. Each of these errors has a hint. In safe mode, a top-level `val` of a new `Array` needs an
explicit type. After that error, the harness starts a new REPL for the next cell.

## The store and Data

A value in the store needs a `Data[A]`. `Data` exists for the numbers, `String`, `Char`, `Boolean`, `Unit`, `Instant`,
`Duration`, `Vector`, `List`, `Seq`, `IndexedSeq`, `Set`, `Map`, the tuples, `Option` and `Either`. A case class or an
enum gets a `Data` with no `derives` clause. For an `Array` or a `Range`, use `.toVector`. A `JobId` and a
`SessionRef` are plain data, so the store can hold them.

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:store-a-value"
```

The value goes into the store only when the cell completes. A failed cell changes nothing in the store. The JSON of a
value holds no type name, so a new type with the same fields reads the value in a later turn:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:load-a-value"
```

## submit

`submit` comes from the preamble of the session. In a session of the terminal client, it is
`submit(value: String): Nothing`. In a program call, `submit` takes the fields of the output type. A cell that calls
`submit` ends at once, and the turn ends with the value. After `submit`, each later guest API call of the cell fails. A
cell that ends by `submit` defines no name.

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/guest-api.scala:submit-a-result"
```

## The limits of a cell

| Limit | Value | What happens |
|---|---|---|
| The time of the guest code of a cell | 30 s | The clock counts the compile and the guest code. It stops during each guest API call. At the limit, the cell stops with `The cell stopped after 30000 ms.` |
| The wall time of a cell | 15 min | The clock counts all the time of the cell, also each guest API call. At the limit, the cell stops, and a command that runs stops too. The output tells the model to start long work as a job with `spawn`, and to wait for it with `waitJob` in later cells. `--cell-wall-minutes N` sets the limit, and `0` turns it off. |
| The cells of one REPL | 300 | The harness starts a new REPL with the preamble, the store and the note of lost names. |
| The guest API calls of one cell | 10,000 | Each later call of the cell fails at once, and the error tells the model to do more work in each call. A refused call does not stop the clock of the cell, so the timeout still applies. |
| The echo of a `val` | 400 characters | The echo gets the note `[The echo of this value has N more characters. Print the value, or a part of it, to see them.]`. The text of `println` stays whole. |
| The output of a cell | 4 MiB | The REPL keeps the first 4 MiB of the output. |
| The output preview that the model sees of a cell | 16,000 characters | A long preview keeps the start and end. The cut notice gives an `execOutput` call when the cell has saved command output. |

A new REPL does not have the names of the earlier cells. A new REPL starts, for example, after the cell limit, after a
compile error that stops the compiler, and when a session opens again. The model then sees a note like this one:

```text
The harness started a new REPL, because the REPL ran its limit of cells. These names of earlier cells are gone: readme, lines. Define them again if you need them.
```

## Try it

1. Start `dspy4s-harness` in a folder with a `README.md`. Type
   `How many lines does README.md have? Use read.` You must see a cell with the call line `read README.md`, and a
   reply with a number. Compare the number with the output of `wc -l README.md`.

2. Type `Store the number of lines of README.md under the key readme-lines.` You must see the call line
   `store readme-lines`. In the next turn, type `Use load to read the key readme-lines, and show the value.` You must
   see the call line `load readme-lines` and the same number.

3. Type `Start the command "sleep 5 && echo done" as a job with spawn, wait for it with waitJob, and show its output.`
   You must see a call line that starts with `$ sleep 5 && echo done`, and a reply with `done`.

4. Make a large log file in the folder:
   `seq -f %.0f 1 3000000 | awk '{ if ($1 % 500000 == 0) print "ERROR request " $1; else print "INFO request " $1 }' > big.log`.
   Type `Use grep to find the ERROR lines of big.log, and show the 2 lines before the first one with readLines.` You
   must see the call lines `grep ERROR in big.log` and `read big.log lines 499998-500000`, or near lines. The reply
   names the requests 500000, 1000000, 1500000, 2000000, 2500000 and 3000000. Then type
   `Use grep with from and to to find the ERROR line between the lines 900000 and 1100000 of big.log.` You must see
   the call line `grep ERROR in big.log lines 900000-1100000`, and a reply that names the request 1000000.

Next: [The sandbox and approvals](sandbox.md).
