# The inspector and the exchange files: a proposal

Status: the review took the proposal on 2026-11-12 (9.2), and O1 to O5 are built. It covers two needs. A person
must see the journal of a session. A person must also see each HTTP request that the harness sends to the model
endpoint, with its reply. Each of the two must have raw views and a formatted view.

Section 2 gives what the harness has now. Section 4 adds a record of each HTTP exchange, and section 5 adds a local
web server that shows the journals and the exchanges. Section 8 gives the order of the work, and section 9 gives the
choices.

## 1. Goals

- A person selects a session and sees its journal as a tree of turns, steps and effects.
- Each entry has three views: the Scala value, the JSON row, and a formatted card.
- A person sees each HTTP request to the model endpoint and its reply as they went. The only change is the mask of
  the secrets (4.4).
- Each exchange shows in the tree after the entry before it, so a person sees which step sent it.
- An exchange of the policy shows its differences from the exchange of the step before it.
- Session views open the records for reading. A person can inspect a session while it runs.
- The Harness configuration view shows the CLI defaults and lets a person save changes for the next CLI launch.

The proposal leaves out a view of the sandbox, metrics across many sessions, and a shared server for a team. Section
7 keeps an OpenTelemetry export for later.

## 2. What the harness has now

- **The journal.** Each session has `<root>/sessions/<id>.db`, with one SQLite row for each `Logged` entry
  (CODE_HARNESS_DESIGN.md, 10.2). The `entry` column holds the JSON of the `Schema` of `Logged`.
  `SessionFile.readOnly` opens a journal with `mode=ro`, and `readFrom(seq)` reads the rows from a `seq`.
- **The catalog.** `<root>/catalog.db` has one `CatalogRow` for each session, and `dspy4s-harness --list` shows them.
- **The probes.** A probe keeps its journal at `<root>/probes/<caller>.<cell>.<n>.db`.
- **The terminal text.** `EntryText` gives the text of an entry for the terminal. It leaves out the entries that a
  person does not need during a session.
- **`DSPY_TRACE`, before O5.** `TracedModel` and `TracedStreams` wrote one JSON line for each model call. O5 removed
  them (section 8). The line has these gaps:
  - It holds the `LmRequest`: the roles and the texts of the messages. It does not hold the HTTP body, so the tools,
    the options, the response format and the usage are not in it.
  - It has no session, no step and no predictor. One file takes the calls of all the sessions of the process.
  - It holds the joined reply, not the lines of the stream.
- **`HttpTransport`.** It is the only code that sees the exact body: `sendJson(url, headers, body)` and
  `streamSse(url, headers, body)`. `JdkHttpTransport.streamSse` gives each raw line of the reply body
  (`BodyHandlers.ofLines`), and `OpenAiClient` reads the `data:` lines from them.
- **`RuntimeServices.streamSink`.** It is a service of the context that each model call reads (`StreamSinkRef` in
  core, `StreamSink` in lm). Section 4.1 uses the same pattern.

## 3. The words of this proposal

- **Exchange:** one HTTP request to the model endpoint, and its reply. A retry is a second exchange.
- **Model call:** one call of a `LanguageModel`. It makes one exchange, or more than one if a retry occurs. The
  fallback adapter of a leaf makes a second model call. The policy has no fallback adapter since 2026-12-03
  (CODE_HARNESS_DESIGN.md, 9).
- **Exchange file:** the file of the exchanges of one session, `<root>/sessions/<id>.http.jsonl`.
- **Inspector:** the local web server of section 5.
- **View:** one form of an item on a page: Scala, JSON, card, chat, request, reply or diff.

## 4. The exchange file

### 4.1 Where the record comes from

The record comes from the transport, through a service of the context:

- **core.** A marker trait `ExchangeSinkRef`, as `StreamSinkRef` is. `RuntimeServices` gets
  `exchangeSink: Option[ExchangeSinkRef] = None`, and `fillFrom` and `keptBy` include it. The flat `apply` and `copy`
  of `RuntimeContext` build the services again from their arguments, so they have an `exchangeSink` argument too.
  Else a flat `copy(adapter = ...)`, as the examples use, loses the sink.
- **lm.** The sink and the record of one exchange (`LmExchange.scala`):

  ```scala
  trait ExchangeSink extends ExchangeSinkRef:
    /** The record of a new exchange of `request`. */
    def start(request: ExchangeRequest)(using RuntimeContext): ExchangeRecord

  final case class ExchangeRequest(url: String, headers: Map[String, String], body: String, stream: Boolean)

  trait ExchangeRecord:
    def replied(status: Int, headers: Map[String, String]): Unit // the status and the headers of the reply
    def body(text: String): Unit                                 // the body of a plain reply
    def line(text: String): Unit                                 // one raw line of a stream
    def end(how: ExchangeEnd): Unit                              // once: after it, the record gets no call

  enum ExchangeEnd:
    case Done                    // the reply came: the body, or each line to the end of the lines
    case Closed                  // the consumer closed the lines first
    case Failed(message: String) // the code and the message of the error, or the class of an exception
  ```

  The transport calls `start` on the thread of the model call, before the request goes. So a sink can read the scope
  of that thread (4.2). The calls of one record come one at a time, but a close can come from another thread than the
  reads.
- **`RecordedTransport(inner, sink)`.** An `HttpTransport` that gives each request and each reply of `inner` to the
  record of the sink:
  - `sendJson` starts a record, calls `inner`, and gives the status, the headers and the body, then `Done`. A `Left`
    or an exception gives `Failed`.
  - `streamSse` starts a record and calls `inner`. On a `Right`, it gives the status and the headers, and its
    `dataLines` give each line to the record as the consumer reads it. The end of the lines gives `Done`, or `Failed`
    with the `failure` of the reply. A close before the end gives `Closed`. The record ends before the inner lines
    close: after that close their `hasNext` is false, and a read on another thread must not give `Done`.
  - `OpenAiClient` closes the lines after the line `data: [DONE]`, and it does not read them to their end. So a
    complete stream of the client ends `Closed`, with `data: [DONE]` as its last line.
  - A `GuardedRecord` holds each record: it drops an exception of the sink, it takes only the first end, and it gives
    the record no call after its end. An `Error` of `inner`, for example `OutOfMemoryError`, goes on with no end.
  - `close()` does nothing, because the inner transport belongs to the client.
- **`OpenAiLanguageModel`.** When the context has an `ExchangeSink`, `call` and `stream` use
  `client.copy(transport = RecordedTransport(client.transport, sink))` for that call. With no sink, nothing changes.

So the record is in the lm module, and each program of dspy4s can use it. The harness only gives the sink.

### 4.2 The labels

The host gives each activation its own sink, an `ExchangeFile`. At its start, `WorkRuntime.activate` puts the sink in
a copy of the context of the runtime. It then uses that copy in each place that uses `context` now:

- the `withContext` around the start, because `HostThreads.ofThisThread()` captures the context there, and
  `llmQuery` runs on those threads;
- `StoppablePolicy`, which runs the policy and the memory leaves;
- `HarnessEffects` and `WorkActivation`.

So the sink reaches each model call of the activation: the policy, the memory leaves, `llmQuery` and the probes. The
name of a predictor is the `name` of its `Predict`. Each record gets these labels:

- `session`: the id of the session.
- `after`: the last `seq` of the journal when the exchange starts. The inspector shows the exchange after that entry.
  For a policy call, it is the `StepStarted` of the step.
- `predictor`: the name of the predictor that runs on the thread of the call (`RuntimeEnvironment.activePredictor`):
  `policy`, `compress`, `merge`, `shorten`, `subQuery` or `finisher`. It is empty outside a predictor. `Module` sets the
  predictor only in the scope of the thread, not in the context of the call, so the sink reads it in `start`.
- `probe`: the link of a probe (`<caller>.<cell>.<n>`) for each exchange of that probe. The probe adds it to the
  labels.
- `id`: a text that no other exchange of the file has. The two lines of an exchange share it.

A child session has its own activation, so it has its own exchange file.

### 4.3 The lines of the file

Each exchange has two lines:

- A `request` line when the exchange starts. So the file holds the request of a call that stops, or of a process that
  stops during the call.
- A `reply` line when the exchange ends.

An example, with parts cut:

```json
{"kind":"request","id":"e3b0c442","session":"9c1f5d2a","after":41,"predictor":"policy","at":1762950000123,
 "url":"<base>/chat/completions","headers":{"Authorization":"«secret:Authorization»"},"stream":true,
 "body":"{\"model\":\"…\",\"messages\":[…],\"stream\":true}"}
{"kind":"reply","id":"e3b0c442","at":1762950003456,"first":1762950000610,"status":200,
 "headers":{"content-type":"text/event-stream"},"lines":["data: {…}","","data: [DONE]"],"end":"closed"}
```

- `body` is a JSON string with the exact text of the body. `jq '.body | fromjson'` gives the object.
- A plain reply has `body`. A stream has `lines`: each raw line of the reply body in its order, with the `data:`
  prefix and the empty lines.
- `first` is the time of the first line of a stream, so a person sees the wait for the first token.
- `end` is `done`, `closed` or `failed` (4.1), and a failed exchange also has `error`. A complete stream of the
  OpenAI client ends `closed`, and its last line is `data: [DONE]`. The views show such a stream as complete.
- Each line goes to the file in one write, under one lock of the process for all the exchange files. Two activations
  of one session write to one file (a late thread of the first one, and the second one), so a lock of each file
  object is not enough. So the lines of two threads do not mix.
- Each write opens the file, appends the line and closes it, through a `FileOutputStream`. A thread that ends after
  its activation still writes its line. A channel of NIO stops on the interrupt flag, and a stop sets the flag on the
  thread of a policy call, so a channel would lose the reply line of a cut exchange (law L9 and its mutant).

### 4.4 The mask

- Each text of a line goes through the mask of the host (`Secrets.maskText`, 5.6) before the write, also the names of
  the headers.
- The value of a header with a secret name, by the rule of the variables of 5.6 (`Environment.isSecret`), is the mark
  of its name, for example `«secret:Authorization»`. This is true also when the mask does not know the value.
- So the record is exact apart from the masked values.

### 4.5 The cases

| Case                                                     | The reply line                                     |
|----------------------------------------------------------|----------------------------------------------------|
| A plain reply with a success status                      | The status, the headers and the body, `done`       |
| A plain reply with an error status                       | The status, the headers and the error body, `done` |
| A failure before the headers (no connection, time limit) | `failed` with the error, and no status             |
| A stream that the client reads to `data: [DONE]`         | The status, the headers, each line, `closed`       |
| A stream that the consumer reads to the end of its lines | The status, the headers, each line, `done`         |
| A stream that ends early (read limit, lost connection)   | The lines that came, `failed` with the error       |
| A consumer that closes the stream (a stop)               | The lines that came, `closed`                      |
| An interrupt of the thread of the call                   | `failed` with the error                            |
| An exception of the transport                            | `failed` with its class and its message            |
| An `Error` of the transport, for example out of memory   | No reply line; the inspector shows it as open      |
| The process stops during the exchange                    | No reply line; the inspector shows it as open      |
| A consumer that neither ends nor closes a stream         | No reply line; the inspector shows it as open      |
| A failed write of the file                               | One line on the standard error, once; the call goes on |
| A cache answers the model call                           | No exchange, so no lines. The harness sets no cache now |

### 4.6 The size

A live run of 2026-11-12 measured the sizes. It used the CLI in script mode, a private OpenAI-compatible endpoint and
an open model. It had three turns: a cell that counts the lines of a file, an `llmQuery` for a haiku, and a story of
about 300 words.

- The file had 11 exchanges and 235 KB: 5 of the policy, 1 `compress`, 4 `merge` and 1 `subQuery`.
- A policy request was 12 to 13.5 KB, because each step sends the whole prompt again.
- A stream line was about 190 bytes. The reply of a short step was 6 to 11 KB in 31 to 59 lines. The story was 88 KB
  in 461 lines.
- A request of a memory leaf or of `subQuery` was 0.7 to 1.3 KB, and its reply 1.5 to 2.9 KB.
- The first line of a stream came 0.3 to 0.6 s after the request, and a whole exchange took 0.5 to 3 s.

So a turn adds about 80 KB, and a session of 50 model calls has about 1 to 5 MB. This size is small, so the file keeps
plain JSON lines (9.2, choice 2). The estimate before the run was 10 to 50 MB, because it took 250 bytes for each
token and a prompt of 20 to 80 KB.

## 5. The inspector

### 5.1 The server

- `dspy4s-harness --inspect [--root DIR] [--port N]` starts the server and prints its URL. The default port is 7411,
  and `--port 0` takes a free port. `--inspect` takes no session, no list, no script mode and no folder. A session can
  also start the server with `/inspect` (5.6).
- It uses the JDK `com.sun.net.httpserver.HttpServer` on virtual threads, so it adds no dependency.
- It listens on 127.0.0.1 only. It answers only a request whose `Host` header is `127.0.0.1:PORT` or
  `localhost:PORT`, so a web page that uses DNS rebinding gets 403 and no data. It sends no CORS headers, so a page of
  another origin cannot read a reply.
- The server accepts `GET` and accepts `POST` at the configuration form paths. Saves need a token from the server.
  A save to a provider, CLI settings, or session override file also checks the file revision. Other methods get 405.
- A page has a policy of its scripts (`Content-Security-Policy`): only the script with the nonce of that reply runs.
  So a script that a text could make does not run, also if an escape fails. A reply also has `no-store`, `nosniff`,
  `no-referrer`, and a page `X-Frame-Options: DENY`.
- `Store` reads the files of the root. It opens each journal with `SessionFile.readOnly` and the catalog with
  `Catalog.readOnly` for one call, so the inspector holds no connection while it waits. An exchange file is a plain
  read.
- **A fact that O3 found.** A read-only connection to a SQLite file with WAL and no `-wal` file makes a `-wal` and a
  `-shm` file, and they stay after its close. `SessionFile.readOnly` said that nothing changes on the disk, and this
  was not true for the reads of the host either. Now `SessionFile.readUrl` opens a file with no `-wal` file with
  `immutable=1`: it has no open writer, and nothing comes on the disk. A file with a `-wal` file has an open writer,
  and its read uses that file, so it sees each commit. So the inspector also reads a root that it cannot write, for
  example an archive.
- It is a new module, `harness-inspect`, on `harness-host`. The CLI uses it for `--inspect`.

### 5.2 The pages

- **`/`: the sessions,** the newest first: the rows of the catalog, and the fold of each journal that the catalog does
  not have (10.2). A row has the time of the last entry, the status, the number of turns started, the first message,
  the folder, the id and a link to the parent. The probes of a session show under it, with a link to `/p/{name}`.
- **`/config` and its tabs** edit the same provider files and CLI settings that the CLI reads from the home folder.
  Providers and models have forms for connection settings, model capabilities, and options. The system prompt tab
  edits base instructions for work sessions and the controller. Tools sets work session access within the work mode.
  Modes and limits sets the context strategy, runtime limits, HTTP exchange logging, and inspector startup.
  New CLI launches read the saved preferences. CLI options take priority. Inspector startup applies to its session root.
- **`/s/{id}`: one session as a tree.** An `Input` comes first, then its turn, then the steps of the turn. Each step
  holds its `Acted`, its effects and its `Observed`, and the turn ends with its `TurnEnded`.
  - Each exchange shows after the last entry whose `seq` is not more than its `after`. Its line has the time of the
    request and the kind `HTTP`. As the `HTTP` row of the trajectory (5.7), it then has the link `#N` to the page of
    the exchange (5.4), its words, its time and its tokens (2026-11-28). The other facts of the exchange are on its
    page. A first version linked `request` and `reply` to the raw paths, so a browser showed the exact text with no
    layout (a bug of 2026-11-12). No line links to a raw path now.
  - The bar has the facts (the id, the folder, the status and the counts), a switch for the view of all the entries
    (card, Scala or JSON), the follow, the filters, and the raw paths. The filters of the kinds of entries and of the
    predictors are folded, so the bar stays short in a small window. An open line also has its own switch.
  - The rows are flat (2026-11-23). The user found the indent of the tree hard to read: a step and its parts moved
    to the right, and a deep row lost its width. The `Indent` switch of the bar gives the indent again, one step for
    a step and two for the parts of a step, and the browser keeps the choice. Since the lines of 2026-11-28, the
    indent is in the column of the kind, so the other columns stay in place. A row of a turn, of a message, of a
    stop or of an exchange has a small dot of its color before its kind, in place of a thick bar on its left.
  - **One line for each row (2026-11-28).** The page showed a card for each entry, so the 88 entries of a test
    session made a page of 18,203 pixels, and the cards repeated the work of the trajectory. The chat shows what the
    person and the model said, and the trajectory shows what the agent did and its cost. The Entries view shows the
    record that the two other views come from: each row, in the order of its `seq`, with all its fields. Now each
    row is one line in fixed columns: the `seq`, the time, the gap from the row before, the source, the kind, a
    summary, and the marks (`external`, `not required`, and the session of a child or of a parent). A head names the
    columns. The same 88 entries make a page of 3,184 pixels.
  - The summary is the main fact of the entry on one line, cut at 200 characters, with the count of the lines of a
    longer text, for example `call 45.0 · exec {"command":"ls"}`. The text of the person and of the model has its
    inline Markdown. `EntryViews.summary` is a `match` on `Entry`, so a new case of `Entry` must get a summary.
  - The gap is the time from the row before. A gap of one second or more has the color of a warning, so a slow model
    call or a wait for the person is easy to see. The first line of the page has no gap. The follow reads the row of
    its `seq` again, so its first new line gets its gap, and it does not add that row again.
  - A click on a line opens its three views (5.3), with the switch of the line. The `Expand all` button (5.7) opens
    or closes each line.
  - The `seq` of a line links to `/s/{id}/entries#e{seq}`, and that address opens the line. A person can send the
    address of one entry.
  - **The turns (2026-11-28).** The user wants to find each turn fast. The line of a `TurnStarted` is now the band
    of its turn, with a thick top border and a tint in the color of the accent. Its summary has `Turn` and the number
    of the turn, the mark of the end (`✓`, `✗`, or `…` for a turn that runs), and the numbers of the trajectory
    (5.7), for example `Turn 2 · ✓ Worked 5.7 s · 1 step · 0 cells · 0 calls · 5.3k → 339 tokens`. A counter of the
    style gives the number, so it counts the bands on the page. A page that does not show the first entries counts
    from its first band.
  - The `Turns:` group of the bar has `‹`, `›`, a `List` menu and the `Fold` switch. The `‹` and `›` buttons and the
    keys `[` and `]` go to the band of the previous or the next turn, and the address gets the `#e{seq}` of that band.
    The current turn is the band of the address when the screen shows it, and else the last band above the line under
    the bar. Inside a turn, `‹` goes to the band of that turn first. The `List` menu shows each turn with its number,
    its mark, its time and its message, and a click goes to its band.
  - `Fold` shows only the band of each turn. The parts of a turn are the parts of the trajectory: the `Input` before
    the band with its exchanges, and each row after the band up to its `TurnEnded`. The rows between the turns stay.
    In this view the band also shows the first line of its message, because the line of the `Input` is hidden. A
    click on a band opens or closes its turn, and a second click on `Fold` shows each row again. A link to a row in
    a folded turn opens that turn. In the test session, the fold shows 11 lines in place of 119.
  - The page shows only the last 2,000 entries of a session (`Pages.LastEntries`), with their exchanges. In a live
    run of 2026-11-16, the page of a session with 502,350 entries filled a heap of 12 GB, and the server closed the
    connection with no reply. The store finds the last `seq` with one query, so it reads no earlier row. When the
    page does not show all the entries, the bar has a note, for example `the last 2000 of 2500 entries`, with a link
    to `journal.jsonl`, which has all the rows. The counts of the bar are of the whole session.
- **`/s/{id}/trajectory` and `/s/{id}/entries`: the same page** on the trajectory view and on the Entries view
  (5.7). `/s/{id}` opens on the chat view.
- **`/s/{id}/config`: session configuration.** The tab shows the last activation's settings and later model and goal
  changes. It saves model, option, context, prompt, tool access, and runtime overrides in `sessions/{id}.config.json`.
  These changes apply when the session opens again. Clear one field to use its session setting or launch default.
  The journal records the settings used and the revision of the overrides at each activation.
- **`/s/{id}/memory`: the memory tree for the session.** The page lists its root nodes. A node URL ends with
  `/memory/{level.index}` and shows the saved summary, its message range, and its child nodes or source message.
  In Chat and Trajectory, the Memory in context panel links the nodes selected for each turn. It shows the summary
  text from the recorded policy request when available. A journal can also record the selected node IDs in
  `DerivedRead`. The panel has no node for a turn of the tail of the memory tree
  ([CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md#73-the-tail-choice-22), 7.3): the history of the request holds
  the messages of that turn in full.
- **`/p/{name}`: the journal of a probe,** as a tree with no exchanges. Its exchanges are in the file of its caller.
- **`/s/{id}/x/{xid}`: one exchange** with the four views of 5.4.
- **A session that runs.** Each second, the page asks for `/s/{id}/after/{seq}?size=N`. The fragment has each entry
  with a greater `seq` and the status of the session. When the exchange file does not have the size `N`, it also has
  each exchange row again. The page adds the entries, places the exchanges after their entries again, updates the
  status and the counts, and goes to the end when it was at the end. The journal uses WAL, so a reader sees each commit
  whole. An exchange with a `request` line and no `reply` line shows as open.
  - When the page has the band of a turn that runs (the class `running`), the request also has `&turn={seq}` of that
    band (L35). When new rows or exchanges come, the fragment then has that band again, with the numbers of its turn
    up to now. The read starts at the row before the band, so the band keeps its message and its gap. The page puts
    the new band in place of the old one, and the band keeps its state.

### 5.3 The views of an entry

- **Scala.** The `Entry` of the decoded row as Scala text with indents (`ScalaText`). The printer reads each value
  through `Product` (`productPrefix`, `productElementNames` and `productIterator`). So it gives the names of the cases
  and of the fields as the code has them.
  - The first version showed the whole `Logged`, so each view began with `Logged(seq = ..., meta = ...)`. The bar of
    the row shows the `seq` and each field of the meta: the time, the source, a mark for `Taint.External`, and a note
    for a row that is not required. So the view shows only the entry (2026-11-12).
  - The bar first showed only the name of the case of the source. Now it also shows the session of
    `Source.Child`, and the session and the call of `Source.Parent`, with a link to the page of the session.
  - A string is a Scala literal, and a string with a line end is a `"""` block. A `Long` has the suffix `L`, and a
    `Json` value prints as `Json(<its text>)`.
  - A value goes on one line when it fits in 100 characters and holds no block. A card uses the form on one line
    (`ScalaText.line`) for a short part, for example the scope.
  - A row that does not decode shows its error in this view.
- **JSON.** The `entry` field of the row as it is in the file, with an indent of 2 (`JsonText.pretty`). The value
  comes from the text of the file, not from a new encode of the decoded row. As for the Scala view, the bar shows the
  `seq` and the meta, so the view leaves them out (2026-11-12). A row that does not decode shows its whole text, so
  its meta stays in view, and a text that is not JSON stays as it is. The first version used
  the printer of zio-blocks, which writes an empty object on three lines, with a blank line inside. `JsonText` puts
  each field and each item on a line of its own, and writes `{}` and `[]`. Each key and each leaf keeps the text of the
  printer of zio-blocks, so no string changes, and law L19 shows that the value stays the same.
- **Colors.** The Scala view and the JSON view have colors (2026-11-12). The server cuts the text of each view into
  pieces (`Highlight`), and it puts each piece with a color in a span with a class: `t-key` for a field or a key,
  `t-str` for a string, `t-num` for a number, `t-lit` for `true`, `false` and `null`, and `t-type` for the name of a
  case or of a collection. The marks and the plain text have no span, so a page stays small.
  - The colors come from the tokens of the theme, so a dark screen gets its own colors.
  - The pieces, joined, give the text again, for any text, and each piece goes through the HTML escape. So a text
    that is not JSON or not Scala keeps each character, and a text of an entry cannot add markup.
  - A row that does not decode shows its error with no colors.
  - The code view of the Request and Reply views of an exchange (5.4) has the colors of JSON too.
  - Scala source code has its own lexer, `Highlight.source` (2026-11-22). The API reference of a prompt (5.8), the
    code of a cell in the trajectory and in the card of `Acted`, the preamble in the card of `Activated`, and a Scala
    fence of a reply (5.7) use it.
  - This lexer adds four classes: `t-keyword` for a keyword, `t-def` for the name after `def`, `val` or `var`,
    `t-annotation` for an annotation, and `t-comment` for a comment.
  - A comment is one piece, and a block comment can hold another one, as in Scala. A string with one quote ends at
    its line end, and the `${...}` of an interpolation is a part of its string.
  - A soft keyword is a keyword only in its place: `end` at the start of a line, `as` and `derives` between spaces,
    `extension` before `(` or `[`, and a soft modifier such as `inline` or `update` before a keyword. So the
    `update` of `m.update(k)` stays a name.
- **Card.** A formatted card for each case of `Entry`. It shows the reasoning folded, the text, the code of a cell,
  the output and the outcome. It also shows the time, the source, and a mark for `Taint.External`. The card of a
  `StepStarted` counts the steps from 1, as the trajectory does (2026-11-28). The Scala and JSON views keep the value
  of the file, which counts from 0.
  - The server makes the HTML of the card with a `match` on `Entry`. With `-Werror`, a `match` that does not cover each
    case does not compile. So a new case of `Entry` must get a card.
  - Each text goes through an HTML escape. A long block of a card has a scroll.

### 5.4 The views of an exchange

The page `/s/{id}/x/{xid}` has a bar with the facts of the exchange and links to the exchange before and after it.
Four buttons select its view. A row of the tree links to the page.

- `?tab=chat`, `request`, `reply` or `diff` opens the page on that view. With no tab, or with another name, the
  page opens on the diff when `?against=` is given, else on the chat.
- A button of a view puts its `tab` in the address, so a reload keeps the view. The links to the exchange before
  and after it keep the view too, so a person can read each request in turn.

- **Chat.** The options of the request (`model`, `temperature`, `max_tokens`, `stream_options` and the others), the
  tools (folded), and the messages with their roles. A system message is folded, because the instructions of the policy
  are long. Then the reply: the text, the reasoning (folded), the tool calls, the finish reason and the usage.
  - A system message of a chat adapter opens on its parts (2026-11-23), as the `Instructions` tab of a prompt shows
    them (5.8). After the parts come the fixed fields, each behind a click: the task as Markdown, the API reference
    with the colors of Scala, and each other field as its text. Since 2026-12-09 the memory is a field of the first
    user message, and not of the system message. The `Raw` button shows the exact text. A system
    message with no parts shows its text only.
  - A user message, a step of the history and the reply show their fields too (2026-11-23), when their text has a
    marker and the message has no tool call. `Framed.parse` reads the text as `FramedTurns` of the adapters writes
    it: a lead, each field with its value, the marker `completed`, and the reminder of the output fields at the end
    of a user message. Each field shows its name and its value: the `text` of the policy as Markdown, the `code` with
    the colors of Scala, and each other field as its text. A field value can start on the marker line.
    For example, `[[ ## completed ## ]] Halt.` shows `Halt.` under `completed`. When one fence encloses the code,
    the Fields view shows only the source inside it. An empty value shows the word `empty`. The reminder is a
    gray note, and the `Raw` button shows the exact text.
  - `Chat.read` sends the request again through `OpenAiLanguageModel` on a transport that gives the recorded status,
    headers, and body or lines. So the view and the model read a reply on one path: the same parser of the stream, the
    same assembly of the chunks and of the tool calls, and the same usage. The view copies no parser.
- **Request.** The URL, the masked headers, the size, and the code view of the body with indents.
- **Reply.** The status, the end, the error and the headers, then the code view of the body of a plain reply with
  indents. A stream has a toggle of two views (2026-11-12):
  - **Response**, which shows first: the reply put together from the chunks (`StreamJson.merge`), in the form that
    the endpoint gives with no stream. The top fields come from the first chunk, `object` is `chat.completion`,
    and `usage` comes from the last chunk that has it. The deltas of each choice become its `message`: the parts of
    `content`, `reasoning`, `reasoning_content` and `refusal` join, `role` comes from the first delta, and the parts
    of the tool calls join by their `index`, with the parts of `function.arguments` joined. `finish_reason` comes
    from the last chunk that has it, and the items of `logprobs` join.
  - **Stream**: each raw line of the stream, as before.
  - The merge reads the JSON of the chunks and not the reading of the model (`Chat.read`), so it keeps each field
    that the endpoint sent, also a field that the model does not read. Law L21 checks that the two agree. The Copy
    button copies the view that shows, and the Download link saves the exact stream.
- **The code view** of the Request and Reply views is as an editor shows a JSON file (2026-11-12). Each line has its
  number and the colors of JSON. The rest of a line after its first spaces goes in a block with that indent, so a
  long line, for example the system message, wraps under its own indent. Clear `Wrap lines` to scroll horizontally
  in Request, Response, or Stream. In a JSON body, select the arrow beside an object or array to fold or expand it.
  The line numbers refer to the expanded JSON.
  - Each of the two views has a `Copy` button, which copies the exact text from a hidden copy, and a `Download` link
    (5.5). So the bar has no raw links. A first version had them, and a raw path in a browser shows the exact text
    with no layout.
  - A JSON string has no line end, so each line gets its colors alone, also a `data:` line of a stream.
- **Diff.** The text of this request against the text of the last earlier exchange of the same predictor in the same
  session, or of the exchange that `?against={xid}` names. A list selects another exchange. The text of a request has
  a line with the role of each message, then the lines of its content and of its tool calls.
  - The view gives the count of the added and the removed lines, and each changed part with three lines around it.
  - Each step sends the whole prompt again, so this view shows what the step added.
  - `LineDiff` keeps the common start and the common end of the two texts, and it takes the middle from the table of
    the longest common subsequence. A middle whose table has more than 4,000,000 cells is one removal and one addition,
    so a diff never needs much memory.

### 5.5 The raw paths

- `/raw/{id}/journal.jsonl`: each row of the journal as one JSON line, with `seq`, `required` and `entry`.
- `/raw/{id}/http.jsonl`: the exchange file as it is.
- `/raw/{id}/x/{xid}/request` and `/raw/{id}/x/{xid}/reply`: the exact body of the request, and the exact body or the
  lines of the reply.

So `curl` and `jq` can read each item, and so can an agent.

The server sends `journal.jsonl` and `http.jsonl` as a chunked reply: it writes each row or each part of the file as
it reads it, so it never holds a whole file. The first version put all the rows in one text before the first byte,
and the raw journal of a session with 502,180 entries (158 MB) took an RSS of 2.5 GB (found on 2026-11-19). A journal
that does not open gets 500 with the error, before any byte of the rows. A read that fails after the headers ends the
connection with no last chunk, so a client does not take a part of the file for the whole file: `curl` gives the exit
code 18, and the `HttpClient` of Java gives an `IOException`.

A browser shows each raw path, because the server sends it as text: `text/plain`, or `application/json` for the body
of a request, each with `charset=utf-8`. The first version sent the two files as `application/x-ndjson`. A browser does
not show that type, so it saved the file in Downloads with the name `http.jsonl.ndjson` (found on 2026-11-12).

With `?download=1`, a raw path gives the same bytes with `Content-Disposition: attachment`, so a browser saves them as
a file. The name is `{id}.journal.jsonl`, `{id}.http.jsonl`, `{xid}.request.json` or `{xid}.reply.txt`. An exchange id
comes from a file, so the name keeps only ASCII letters, digits, `-`, `_` and `.`, and each other character becomes
`_`. The bar of a session has a `Raw` group of links and a `Download` group of links, and the Request and Reply
views of an exchange each have a `Download` link (5.4).

### 5.6 The inspector of a client (`/inspect`)

A new root starts with the inspector off. In a session, `/inspect` or `/inspect on` starts the inspector and creates
the file `inspect.enabled` in the root. Each subsequent CLI session for that root starts the inspector and prints its
own session link, for example `http://127.0.0.1:7411/s/<id>`.

`/inspect off` stops the server if this client started it and turns off automatic startup. Starting a session
with `--no-inspect` also saves the off setting. The Modes and limits tab sets the same startup preference.
The standalone `--inspect` command serves the root independently.

Both automatic startup and the slash command use `Inspector.serve`. The preferred port comes from `--port` and
defaults to 7411.

1. It starts the inspector on that port.
2. When the port is taken, it asks that port for `/root`. When the answer is the real path of the same root, the
   inspector of another client serves this root, and the client uses it. It starts no second server.
3. Else, it starts the inspector on a free port, and the text names the port that was taken.

`/root` gives the real path of the root of the inspector as text, with the same checks of `Host` and of `GET` as each
other path. The question waits at most 1 s, so a program that never answers does not hold the client.

A later `/inspect` prints the link again, with the same inspector. When the client uses the inspector of another
client, a later `/inspect` asks again, because that client can end first. The end of the client stops the inspector
that it started, and never the inspector of another client. `--port` of a session sets the first port, and `--port 0`
always starts a new inspector on a free port.

### 5.7 The chat and the trajectory of a session

The user asked for this on 2026-11-22. The page of a session showed each entry as a card, but a person thinks in
turns: the message, the work, and the reply. The trajectory view of Genesis gave the model: the items that a person
knows from the chat, with the details that a chat hides, such as the times and the tokens. The user chose:

- Two new views on the page of a session: **Chat**, the default, and **Trajectory**, with a toggle. The old view is
  **Entries**, with its Card, Scala and JSON views.
- The list first. A strip on top, with the context of each model call and a timeline, comes in a later step. The
  totals came on 2026-12-02 (below).
- The summary calls of the memory are small gray rows.

**The items.** `Story.of(rows, exchanges)` makes the items of the page from the rows of the journal and the exchanges:

- **A turn** goes from the `Input` right before its `TurnStarted` to its `TurnEnded`. It has the message, its steps,
  and its end.
- **A step** goes from its `StepStarted` to the next `StepStarted` or to the `TurnEnded`. It has its policy calls
  (the exchanges with the predictor `policy` whose `after` is in the step), its `Acted` (the reasoning, the text and
  the code), each API call (an `EffectStarted` with its `EffectDone`), its `Observed`, and each other entry in it.
- **A memory row** holds the summary calls (`compress`, `merge` and `shorten`) that come one after another, at their
  place.
- **A message** is an `Input` that starts no turn, for example a message of another session.
- **A note** is each other entry outside a turn, for example `Activated`, `JobEnded`, `ModelChanged` or `Ended`.

Each entry and each exchange is in exactly one item. A `DerivedRead` is in its step, with no row of its own.

**The chat view.** For each turn, the page shows the message of the person, one line of the work, and the reply. The
line of the work gives the time, the steps, the cells, the API calls, the tokens of its requests, and the errors.
A turn that runs shows `Working` and the time so far. An end that is not a reply is in words: stopped, crashed, failed
with its error, no steps left, or submitted with its value.

**The chat view, design A (2026-11-22).** The user found the first chat view messy. A live session (`6921bb78`) showed
the causes:

- Each entry outside a turn was a `NOTE` row with Scala text, for example `Activated( versions = …`, and each turn
  ended with a `ScopeRecorded` row.
- The summary calls of the memory were rows between the turns.
- The rows of the trajectory, with a column for the kind and four columns of numbers, came between the bubbles.
- A reply showed its Markdown as raw text, for example the fences and `**`.
- The line of the work was between the message and the reply, with no owner.
- The column was on the left of a wide window, and each time had milliseconds.

The user chose design A of two mockups: one column of text, as a chat client shows it. Design B added a side panel
with the selected turn. The changes:

- The chat view has a column of 780 pixels in the center. The two views show the same items, and the classes `c-only`
  and `t-only` pick the parts of each view.
- An entry outside a turn is one line of words between two rules (`Story.event`), for example
  `Session started 17:26 · gpt-6.1-terra · effort low · work mode · 10 steps a turn` or `Model 17:26 · … · effort
  high`. The trajectory view keeps its `NOTE` row. `ScopeRecorded`, `DerivedRead`, the memory summaries and the other
  model calls outside a turn are `quiet`: only the trajectory view shows them. `modeName` gives the name of the mode,
  as the footer of the CLI does.
- A message and a reply show their Markdown (`Markdown.html`). A reply has no bubble, and a line under it gives its
  minute and the time of the turn. A message gives its minute, and the time to the millisecond on a hover.
- The line of the work has a mark: ✓ for a reply or a submitted value, ✗ for each other end, and `…` for a turn that
  runs. The counts of tokens are short, for example `43.7k → 947`. In the chat view, a click on the line opens a short
  list of the steps (`Story.brief`). Each step shows the policy request before its parsed reply, then the code and
  its output on separate lines. Expand **Code** to see the full Scala source of that cell. Expand **Output** to
  read the observation from the next step's recorded policy request. The panel fits its content up to 16rem and then scrolls.
  The link opens that exchange. A cut note is highlighted at its place in the text. If the request or its
  observation is unavailable, the panel identifies the journal as the source and shows the recorded cell output.
  The output has ✓ or ✗. Requests for memory summaries and other model calls appear
  where they started in the journal. Each numbered link opens its exchange in a new tab. The time is beside the
  step. The list ends with the memory summaries of the turn and a button that opens the turn in the trajectory view.
- The prompt of 5.8 is a small pill in the center.
- The bar has the totals of the page: the count of the turns, the time of their work, and the tokens of the requests.
  The script adds them from `data-ms` of each turn and `data-t` of each item, also after the follow. The raw paths
  are in a `Files` menu.

**The Markdown (2026-12-02).** `Markdown.html` reads the text with commonmark-java 0.33.0 and the extensions of GFM
tables and strikethrough. This is the parser of the client (CLI_SCREEN.md, 15), so the client and the inspector read a
reply in the same way. `Markdown.html` makes the HTML from the tree of the parser. Until 2026-12-02, a hand-written
parser read a subset of Markdown. A probe found these faults in it: `src/**/*.scala` lost a star, `# Using C#` lost its
`#`, and a table right after a line of text, `&amp;`, `<https://example.com>`, `***x***` and an image showed their
marks. A mark of the direction of the text also went to the page.

- The blocks: a code fence with its language and a `Copy` button, an indented code block, a heading, a rule, a quote, a
  list with a nested list, a table and a paragraph. A fence with no end is a code block to the end of the text. A line
  end in a paragraph stays a line end, as in a chat. A fence of `scala`, `scala3` or `sc` has the colors of Scala
  source (5.3).
- The inline parts: a code span, strong, em, del, a link, an autolink, a reference link and a bare URL. Only `~~`
  strikes a text, because a model writes `~10` for "about 10". A `_` inside a word, as in `max_steps_per_turn`, and a
  `*` between spaces, as in `2 * 3`, stay text. An image is a link to the image with its text, so the page loads nothing
  from a URL of the model. A link holds no other link.
- Raw HTML shows as text. Each text goes through `Html.escape`, and the renderer makes only the tags of
  `Markdown.Tags`, each one closed. A text whose document gives no HTML, for example a text of only link definitions,
  shows its source.
- The parser decodes a character reference, so `&#27;` gives an ESC. Each text loses its control characters apart from
  a line end and a tab. A mark of the direction of the text shows as an escape such as `\u202e`, as in the client. So
  a text cannot show in an order that is not the order of its source.
- Only a link to `https:`, `http:` or `mailto:` gets an `href`, and only when its target has no white space, no control
  character and no format character. Another link, for example a relative path of the repository, shows its text with
  the target in its title.

**The trajectory view.** Each turn is open, with one row for each part of each step. The trajectory view and the
Entries view use the whole width of the window (2026-11-28), and the chat view keeps its column of 780 pixels:

- `HTTP`: an exchange, that is an HTTP request to the model and its reply. It links to the page of the exchange.
- `MODEL`: the `Acted` of the policy calls of the step, with its text, and the reasoning behind a click.
- `CELL`: the code and its outcome. `CALL`: an API call, with its operation, its arguments and its result in short.
  `OUTPUT`: the output of the cell, with its first lines and the rest behind a click.
- `MEMORY`: a memory row. `NOTE`: each other entry, for example `Activated`, `StopRequested` or `Granted`.

**A reply that does not parse (2026-12-03).** An `Unparsed` ends its step in the place of an `Acted`
([CODE_HARNESS_DESIGN.md](CODE_HARNESS_DESIGN.md), 9). The views show it as a failed cell:

- The `MODEL` row of the step is a bad row with `The reply did not follow the field format` and the first line of the
  parse error. A click shows the whole error and the start of the reply. The step has no `CELL` row.
- The turn counts the reply as one error, and the short list of the steps shows the same words, a ✗ and the first line
  of the parse error.
- In the Entries view, the line of an `Unparsed` gives the words and the parse error, and its card gives the words, the
  parse error and the start of the reply. Its depth is the depth of a part of a step.
- An `Unparsed` outside a turn is a `NOTE` row with the title `Reply not parsed`, and the chat view leaves it out, as
  it leaves out the other entries of a turn.

**An overflow of a policy call (the live check of 2026-12-09).** A work session records each overflow error of a
policy call in its step (`Overflowed`, CODE_HARNESS_CONTEXT.md, 8.1, rule 8). The views show it as a part of the step:

- The trajectory shows a `NOTE` row with the title `Overflow` and the words of the entry (`OverflowFacts.words`): the
  refusal with the counts of the error, what the tail of the model uses now, and what the step did. Since 2026-12-10
  the words also give the ratio that the refused request taught (`OverflowLesson.WindowAndRatio`). The row is a part
  of the step of the refused call.
- In the Entries view, the line of an `Overflowed` gives its words. Its card gives the words, the model, the counts
  and what the estimate learned. It also gives the size of the refused request, the result of the step and the start
  of the text of the error. The size is the characters of the refused request for its requested tokens. A lesson with no
  ratio says why: the measure of the call did not see the request, or the error has no counts. Its depth is the depth
  of a part of a step.
- The chat view leaves it out, as it leaves out the other entries of a turn.

An `HTTP` row has the time, the tokens in and out, the cached part of the prompt, and the tokens per second of the
reply:

- The time of a model call goes from its request to the end of its reply. The tokens per second are the completion
  tokens over the time from the first line to the end of a stream, or over the whole time of a plain reply.
- The cached part is `prompt_tokens_details.cached_tokens` over `prompt_tokens`.
- The time of a cell goes from its `Acted` to its `Observed`, and of an API call from `EffectStarted` to `EffectDone`.
- An error is a cell whose outcome is not `Ok` or `Submitted`, an API call whose result is `Error`, or an exchange
  with an error or with a status that is not 200.

**The requests in the trajectory (2026-11-23).** The user kept the table of the trajectory, with its Kind column and
its columns of numbers. But the link of a `MODEL` row had problems:

- The link came after the text of the model, so its place changed from row to row.
- Its scope was not clear. The numbers were on the `MODEL` row, but they are the numbers of the request.
- Its name was `policy`, the name of the predictor. Each `MODEL` row is a policy call, so the name told nothing.
- The `SYSTEM` row of a prompt linked to the same exchange as the `MODEL` row of the first step.

The user chose a request row of three mockups. The other two kept the `MODEL` row with a pill at the start of the
text, or with a column of links on the right. The changes:

- Each exchange is an `HTTP` row: `#N`, its number in the exchange file as the title of its page gives it, with a
  link to its page and the title `Exchange N: the HTTP request and its reply`. Then the predictor when it is not
  `policy`, `POST` and the path of the URL, the status or `no reply yet`, `stream` for a stream, and the error. The
  four numbers are on this row, and a failed request is a bad row. A retry is a second `HTTP` row.
- The `MODEL` row comes after the `HTTP` rows of its step. It has the text and the reasoning of the `Acted`, with no
  link and no numbers.
- A model call of `llmQuery` or of another predictor is an `HTTP` row, in place of the `LLM` row. The `MEMORY` row
  links each of its calls by `#N`.
- The `SYSTEM` row has no link. Its `Changes` tab names a call as `exchange N`.
- The steps have their numbers from 1, as the status in the prompt: `StepStarted(0)` is `Step 1`.

**The notes in the trajectory (2026-11-23).** A `NOTE` row showed the Scala text of its entry on one line, for
example `Activated( versions = Versions(compiler = …`. The user asked for readable rows. The changes:

- A `NOTE` row gives its entry in words (`Story.words`): a title in bold, then the minute and the facts. An entry
  that the chat shows has the words of the chat, for example `Session started 17:26 · gpt-6.1-terra · effort low ·
  work mode · 10 steps a turn`.
- An entry that the chat leaves out has words too. A `ScopeRecorded` is `Scope 17:30 · git head 6e4d30c4f9cc · with
  changes`. An entry of a turn out of its place, for example on a page that starts in the middle of a turn, has its
  words: `Step N`, `Model text`, `API call`, `API result`, `Cell output` or `Turn ended`. A `DerivedRead` still has no
  row.
- The `entry` click under the line shows the card of the entry, as the Entries view shows it, in place of the Scala
  text.
- A row that does not decode is a bad row with the words `A row that does not decode` and its `seq`.

**The paths of the views (2026-11-28).** A click on a view changed only the class of the page, so a reload gave the
chat view again. Now each view has its own path (`SessionView`): `/s/{id}` for the chat, `/s/{id}/trajectory` and
`/s/{id}/entries`. The server sends the page on the view of its path, with the button of that view on, and the
trajectory has the work of each turn open. Each view button holds the path of its view. A click puts that path in
the address bar with `history.pushState`, so a reload keeps the view, and the back button gives the view of the
path before. `Open in the trajectory` also changes the path.

**The folds of the trajectory (2026-11-28).** The bar of the trajectory has a button, `Expand all`. When a fold
of the rows is closed, a click opens each fold: the work of each turn, the box of each prompt, and each `entry`,
`all`, `code` and `Reasoning` click. When each fold is open, the button is `Collapse all`, and a click closes each
fold. The folds in the box of a prompt keep their state, because the box has a fold for each call of the API
reference. The label follows each change of a fold. The Entries view also shows the button, and there it opens or
closes each line (5.2, L34). With `Fold` on, it also opens or closes each turn (L35). The chat does not show it.

Each fold of the inspector also has one chevron now. Before, most folds had the marker of the browser, whose size
follows the font, and the row of a prompt and the line of the work in the chat had the small characters `▸` and
`▾`. Now each fold has a thin chevron of 5 pixels in the muted color, which turns down when the fold opens. The
`Files` menu keeps its `▾`, because it opens a menu and not a fold.

**The text of the model (2026-11-23).** The `MODEL` row and the list of the steps in the chat showed the text of the
model as escaped text, so the marks of its Markdown showed, for example `**assistant model for this session**`. Now:

- `Markdown.inline` gives the HTML of one line: the inline parts of a paragraph (strong, em, del, a code span, a link
  and a bare URL) and no block. A heading mark at the start of the line goes away, and a line end is a space.
- The `MODEL` row shows the first line of the text, cut at 160 characters, with `Markdown.inline`. Its `all` click
  shows the whole text with `Markdown.html`. The reasoning stays plain text.
- The list of the steps in the chat view shows the first line of the text with `Markdown.inline`.

**The totals (2026-12-02).** The branch `harness-inspect-web` of 2026-11-14 had a trajectory with totals. The work of
2026-11-22 and after replaced the rest of that branch, and its totals came to this view:

- `Totals` holds the sums of the facts of some requests to the model: the count of the requests, the count of the
  requests with a usage, their time, the tokens in and out, the cached tokens with the tokens in of the requests that
  give them, and the tokens out with the time after the first line of the requests that have a speed. `Totals.empty`
  and `++` make a monoid, and `Totals.of(x)` gives the facts of the exchange `x`.
- The cached part is the cached tokens over their tokens in. The speed is the tokens out over their time. So a request
  with no cached tokens, or with no speed, does not change the cached part or the speed of the other requests.
- The numbers of an `HTTP` row come from `Totals.of`. The numbers of a `MEMORY` row are the totals of its requests, so
  that row also has the cached part and the speed now.
- The totals of a step, of a turn and of an item are the sums of the totals of their requests: the policy calls, the
  memory summaries and the other model calls. In the row of a total, the time is the time of the requests.
  - The head of each step gives its number, its minute, its time and the count of its requests, and its number
    columns give its totals.
  - A `TURN` row at the top of the work of each turn gives the totals of the turn.
  - A `TOTAL` row under the head of the columns gives the totals of the page: the turns, the steps, the requests, and
    the four numbers.
- The line of the work of a turn gives the tokens of each request of the turn, and the bar gives the tokens of each
  request of the page. Before, they gave only the tokens of the policy calls.
- Each item holds its totals in `data-t`, and each turn holds the count of its steps in `data-steps`. The script adds
  them up again after each follow, for the `TOTAL` row and the bar.

**The follow.** When the follow of 5.2 brings new entries, the page asks for `/s/{id}/story?from={seq}`, with the first
`seq` of its last item. It puts the items of the reply in place of its items from that `seq`. The views show the same
last 2000 entries as the Entries view.

### 5.8 The prompt of a session

The user asked for this on 2026-11-22, as the first step of work on the prompt of the harness. The page of each
exchange showed the prompt, but only one request at a time. The trajectory view of Genesis has an entry at the top of a
session with the system prompt, the tools and the settings. The user asked for the same thing in the chat and the
trajectory views.

**What the prompt is.** `Prompt.of` reads the prompt from the exact body of a policy request, so the view shows what the
model got. The prompt has the parts that stay the same in the steps of a turn:

- **The instructions:** the system message up to its first fixed field. It has the fields of the signature, their
  format, the objective, and the line `PolicyAdapter.FixedHeader`. The format part also names each field with a
  marker, so only a marker after the marker `[[ ## completed ## ]]` starts a fixed field.
- **The fixed fields of the session:** `task` and `apiReference` (`Prompt.SessionFields`). The memory is a fixed field
  of the policy too, but it changes at each turn, so it is not a part. Since 2026-12-09 the memory is at the start of
  the first user message, and the settings of the prompt say so (`Prompt.memoryFirst`). A journal from before has the
  memory at the end of the system message, and `Prompt.memoryField` reads it from the two places.
- **The URL and the options:** each member of the body but `messages`, for example `model` and `reasoning_effort`.

When the system message has no fixed field after `completed`, the fixed fields come from the last user message. Then
the endpoint cannot reuse the start of the request from its cache, and the settings of the prompt say so. This view
found 17 such requests in the live sessions of 2026-11-15 and 2026-11-16 (`8b418720` and the controller). Each one had
a memory with white space at its end, which `PolicyAdapter.moved` did not accept (CODE_HARNESS_DESIGN.md, 10.6). The
fix came on 2026-11-22. Since 2026-11-29 the adapter puts the fixed fields in the system message with no match on the
text (PROMPT_PARTS.md, 4.4), so a new request always has them there.

**When a prompt is new.** The first policy call of the page has a new prompt. After it, a policy call has a new prompt
when a part differs from the part of the policy call before it (`Prompt.starts`). A call of a probe does not count. In
the sessions of 2026-11-22, the task changed between turns: for example, a child session got another rule for its
report.

**The item.** Each new prompt is an item of its own (`Item.NewPrompt`) right before the item that holds its call, with
the key of that item. So the first prompt comes after the note of `Activated` and before the first turn. A `SYSTEM` row
shows the model, the effort, the size of the parts in characters, and the count of the API calls, with a link to the
exchange. A click on the row opens a box with these tabs:

- `Instructions`: the parts of the instructions (2026-11-23), because the text of the chat adapter is long and hard
  to read. `Instructions.parse` reads the text as `PromptText.systemMessage` writes it: the input fields, the output
  fields, the markers of the structure, the objective after its indent, and the rest, for example
  `PolicyAdapter.FixedHeader`. Each line of the text is in one part, and a line that fits no part gives no parts.
  The view shows the objective as Markdown first, then a table of the input fields and of the output fields with
  their types and descriptions, the note of an output field, the order of the markers, and the rest. The `Raw`
  button shows the text, with each marker line in color. Instructions with no parts show their text only.
- `Task`: the task as Markdown (2026-11-22), so its headings, lists and code blocks show as in a reply, and a Scala
  fence has the colors of Scala. A `Raw` button shows the exact text, and the `Markdown` button shows the Markdown
  again.
  With a record of its parts (2026-11-29, docs/code-harness/PROMPT_PARTS.md, 4.5), the tab opens on a third view,
  `Parts`: one row for each labeled part of the task, in the order of the text, with its labels, its size and its text
  behind a click. A part in another part, for example a file of the project, has one more step of indent. The page finds
  the last `PromptRecorded` of the journal at or before the call (`Store.record`, through `SessionFile.lastOfKind`). A
  note compares the recorded text with the task of the request: it names the record when they are equal, and it is a
  warning when they differ. A journal from before the record has a note that it has no record.
- `API (N)`: the calls of `object api` in the API reference. Each call has its first sentence, and a click shows its
  signature up to the `=` of its body and its whole comment. The Scala source is behind a click. The signatures and
  the source have the colors of Scala source (5.3). With a `PromptRecorded` of the reference, the calls come from its
  labeled parts, and a note compares the recorded text with the request, as for the task (PROMPT_FORMS.md, 7.8,
  step 3). A journal with no record of the reference keeps the parse of the text.
- `Settings`: the reason, the time, the URL, each option, the place of the fixed fields, and the size of
  each part. Then the card of the last `Activated` at or before the call, as the Entries view shows it.
  `SessionFile.lastOfKind` finds that row: the read goes back from the call, and it decodes only the rows whose text
  has the key `Activated`.
- `Changes`, only for a prompt that changed: a line diff of each part that changed, and a link to the diff of the two
  requests. The box of a changed prompt opens on this tab.

**The follow.** The page sends `skipped`, the first entry that it shows, with `from`. So the server compares a call with
the policy call before it on the page, as on the first load. The prompt of a call never changes, so the follow keeps an
item of a prompt that the page already shows, and its box stays as the person left it.

## 6. The laws

As in the other parts of the harness, each law is a property or a test, and each law must fail first.

The exchange sink, in lm:

- **L1. No sink, no change.** With no `ExchangeSink` in the context, a model call uses the transport of its client,
  and nothing else.
- **L2. The same result.** A scripted transport can give a success, an error status, a failure, or a stream that ends,
  ends early or gets a close. For each of them, a model call gives the same result and the same lines in the same order
  with a sink and with no sink.
- **L3. An exact record.** The `body` of the request is the body that the transport got. The lines of the reply are
  the lines that the consumer read, in their order.
- **L4. One end.** Each exchange that started has one request line. After its end or its close, it has one reply line.
  A second close adds nothing.
- **L5. No effect of a failed write.** With a sink whose writes fail, each model call gives the same result as with no
  sink.

The exchange file, in the host:

- **L6. The mask.** No line of the file holds a known secret value or the value of `Authorization`.
- **L7. The labels.** Each exchange of an activation has its session. A policy exchange has `predictor = policy`, and
  its `after` is the `seq` of its `StepStarted`, or of the `DerivedRead` after it at the first step of a turn
  (CODE_HARNESS_DESIGN.md, 7.2, choice 3). A memory leaf has `compress`, `merge` or `shorten`, and an `llmQuery` has
  `subQuery`.
- **L8. Two threads.** The lines of exchanges on many threads do not mix, and each line is valid JSON.
- **L9. A late thread.** An exchange that ends after the end of its activation still writes its reply line, with no
  error.

The inspector:

- **L10. Reads.** After any sequence of read requests, the files of the root have the same bytes and no new file appears.
  The inspector also reads a root that it cannot write, and the rows of its catalog. Two laws of the host show the
  reads of `readOnly`: a closed journal and a closed catalog get no new file, and a journal with an open writer gives
  each commit.
- **L11. The host check.** A request with another `Host` header gets the status 403 and no data. The routes accept
  the methods in 5.1 and return 405 for other methods. A page has the policy of its scripts with the nonce of its
  script, and no reply has a CORS header.
- **L12. The JSON view.** Its text is the `entry` field of the text of the row, and it decodes to the same `Entry` as
  the row. A row that does not decode shows its whole text.
- **L13. The Scala view.** A generator covers each case of `Entry`. For each value, the text has the name of the case
  and the name of each field. The Scala view of a row is the text of its entry, and the bar of the row shows its
  `seq`, its time, its source with the fields of the source, the mark of `Taint.External` only for that taint, and
  the note only for a row that is not required.
- **L14. The escape.** For any text in an entry, the card and the row hold no markup from that text. The escape gives
  an entity for each of the five marks of HTML.
- **L15. Follow.** `after/{seq}` gives the rows with a greater `seq`, all of them, in their order, and the status of
  the session. A reader that follows a journal while a writer appends gets each row once, in order.
- **The pages.** Each exchange shows after its entry, and an exchange with no reply shows as open. The list of the
  sessions comes from the catalog, and from the journals with no catalog. The raw paths give the rows, the exchange
  file and the bodies of an exchange, and a path that leaves the root gets 404. The rows and the exchange file go as
  a chunked reply with no `Content-Length`, with the same bytes. A read of the rows that fails after the headers
  gives a reply with no last chunk.
- **L16. The diff.** The diff of `a` and `b`, applied to `a`, gives `b`. The diff of `a` with `a` has no change. The
  kept lines occur in `a` and in `b` in the same order, and they are as many as the longest common subsequence. Each
  change is in one part, with at most three kept lines around it, and the line numbers of a part point at its lines.
  Two texts past the limit of the table still give a diff that gives `b`.
- **The views of an exchange.** The chat view reads a stream as the model does (the text, the reasoning, the tool
  calls, the finish reason and the usage), and a plain reply too. The page has its four views, the exact body and the
  numbered lines of the reply. The diff is against the last earlier exchange of the predictor, or the one of
  `against`.
- **L17. The raw paths in a browser.** Each raw path has a text type with `charset=utf-8` and no
  `Content-Disposition`. With `download=1`, it gives the same body and the same type, with
  `attachment; filename="..."` and the name of 5.5. An exchange id with other characters gives a name with `_` in
  their place. The bar of a session links to each of its downloads, and the Request and Reply views of an exchange
  each link to their download.
- **L18. The colors.** For any text, the pieces of each lexer, joined, give the text, and no piece is empty. The HTML
  of the pieces shows the same text and holds no markup from it. The JSON pieces of a value are its keys, its strings,
  its numbers and its literals, in their order. In the Scala view of an entry, the name of the case is a type, each
  field is a key, and each string, number and `Boolean` of a field is one piece. A row has the colors in its Scala
  view and its JSON view, and an exchange in its Request view and in the lines of its reply.
- **L19. The layout of the JSON view.** The layout gives the same value, and no line of it is blank. An empty object
  is `{}` and an empty array is `[]`, also inside a value.
- **L20. The code view.** Read back, the code view of the lines of any text gives the lines again, each with its
  first spaces, and the lines of the layout of a value give the layout. The numbers go from 1 in order, and the view
  holds no markup from the text. Each line has the colors of JSON, under its indent. The Request and Reply views each
  have a code view, a `Copy` button with a hidden copy of the exact text, and a `Download` link, and the bar of the
  exchange has no raw link.
- **L21. The merged reply of a stream.** A completion cut into the chunks of a stream at random places and merged
  gives the completion again: the joined text, reasoning, tool calls and `logprobs`, the last finish reason, and the
  final usage, also when each chunk has a usage. Lines that are not data chunks change nothing, and a stream with no
  chunk gives no reply. A role that each delta repeats comes once. For the same streams, the merged reply agrees
  with the reading of the model: the text, the reasoning, the ids and names of the tool calls, the finish reason and
  the usage. The Reply view of a stream opens on the merged reply, with its toggle, and a plain reply has no toggle.
- **L22. The inspector of a client.** `/root` gives the real path of the root. `serve` on a free port starts the
  inspector on that port, its link opens the page of a session, and its close frees the port. `serve` on the port of
  an inspector of the same root starts no server, and its close leaves that inspector. `serve` on a port of another
  program, or of the inspector of another root, starts the inspector on a free port. In the client, `/inspect` prints
  the link to the page of the session, a second `/inspect` prints the same link, the text names a port that was
  taken, and the end of the client frees the port of its inspector. A new client of the same root starts the inspector
  automatically. Both `/inspect off` and `--no-inspect` disable startup for subsequent clients of that root.
- **L23. The chat and the trajectory.** For any journal and any exchanges, each entry and each exchange is in exactly
  one item, and the items keep the order of the journal. A turn holds its message, and a step holds its policy calls,
  its `Acted`, its API calls with their ends, and its `Observed`. The numbers of a turn are the counts and the sums of
  its parts. An end that is not a reply has its words, and each text of the views is escaped. The page of a session
  opens on the chat view, and it still holds the entries. The trajectory view and the Entries view use the whole
  width of the window, and the chat view keeps its column. The Entries view is flat, its `Indent` switch is off at
  the start, and a row has a dot of its kind and no thick bar. `/story?from=` gives the items from that `seq`. A
  reply that did not parse is a bad `MODEL` row with no cell, an error of its turn, and a step with ✗ in the short
  list. Its card, its line and its words give the parse error, and the chat leaves it out outside a turn.
- **L25. The chat view and its Markdown.** For any text, `Markdown.html` gives only the tags of `Markdown.Tags`, each one
  closed, no markup from the text, and an `href` only for a safe target. No control character and no mark of the
  direction of the text reaches the page. A code fence keeps each line, escaped, with its language, and a fence with no
  end holds the rest of the text. Each inline part has its tag, and a mark in a word or with no end stays text, also in
  a path such as `src/**/*.scala`. Each character of a text with no marks of Markdown shows. The chat gives an entry
  outside a turn in words, and a record of the harness is `quiet`. The line of the work opens a short list of the
  steps, with ✓ or ✗ for each cell, and the turn holds its numbers for the totals. A reply shows its Markdown, a
  submitted value is a good end, and a failure is a bad end. The bar has the totals and the `Files` menu.
- **L24. The prompt of a session.** A real policy request of the harness, as the OpenAI client sends it, gives the
  instructions, `task` and `apiReference`, and no memory. Another memory, status or observation makes no change, and
  another task or option does. Fixed fields in the last user message come from it. The calls of the API reference of
  a mode each have a signature that ends at the `=` of its body, and a comment. A call has a new prompt when it is the
  first, or when its prompt differs from the prompt of the call before it. For any journal and any exchanges, a new
  prompt comes right before the item that holds its call, with its key, and L23 still holds. The box opens on the
  instructions, or on the changes of a changed prompt, and it escapes each text. The Task tab shows the Markdown of
  the task, and its `Raw` button shows the escaped text. The page puts the first prompt after
  the note of `Activated` and before the first turn, with that `Activated` in its settings, and the follow with
  `skipped` gives the same items as a page that starts at `skipped`. `lastOfKind` gives the last row of a case up to a
  `seq`, and a text with the key of the case is no match.
- **L26. The colors of Scala source.** For any text, the pieces of `Highlight.source`, joined, give the text, no
  piece is empty, and the HTML shows the text with no markup from it. A line comment and a string with one quote end
  at their line end. The keywords, the names after `def`, `val` and `var`, the types, the annotations, the numbers,
  the comments and the strings each have their color. A block comment can hold another one, and the `${...}` of an
  interpolation stays in its string. A soft keyword is a keyword only in its place. The API tab shows the source and
  each signature with these colors, and each call of the API reference is a definition. The code of a cell in the
  trajectory, the code of an `Acted` card, the preamble of an `Activated` card and a Scala fence of a reply have the
  colors. A fence of another language has none.
- **L27. The parts of the instructions.** For a system message of the chat adapter with any fields, notes, objective
  and rest, `Instructions.parse` gives back the input fields, the output fields with their types and descriptions,
  the markers in their order with their placeholders, the objective with no indent, and the rest. A text with no
  head line of the four, or with a line before the first field, has no parts. Any text gives parts or none with no
  error. The HTML of the parts has each field, each note, the objective and the rest, and it escapes each text. A
  system message splits into the instructions and the fixed fields after the marker `completed`. The Instructions tab
  of a real policy request opens on its parts, and its `Raw` button shows the text. The system message on the page
  of an exchange opens on its parts and its fixed fields, and its `Raw` button shows the exact text.
- **L28. The fields of a message.** For a message with any lead, fields and end, `Framed.parse` gives back the lead,
  each field with its value, the marker `completed`, and the reminder. A text with no marker has no fields. The
  text after the marker `completed` is a part of the rest, and a reminder line right after a line of a value stays
  in the value. The HTML of the fields has each name and each value, and it escapes each text. On the page of an
  exchange, the user message of a real policy request and its reply open on their fields, with the text as
  Markdown and the code in color, and the `Raw` button of each shows the exact text.
- **L29. The requests in the trajectory.** For any journal and any exchanges, the rows of the trajectory link each
  exchange exactly once, in an `HTTP` row or a `MEMORY` row, by `#N`, where N is its place in the exchange file from
  1. The row of a prompt links to no exchange. An `HTTP` row gives the path of the URL, the status or `no reply yet`,
  `stream`, the error and the four numbers, and it comes before the `MODEL` row of its reply. A request of another
  predictor names it, and a failed request is a bad row. The `MODEL` row has no link and no numbers. The steps have
  their numbers from 1, and the `Changes` tab names the earlier call as `exchange N`.
- **L30. The notes of the trajectory.** For any entry with a `NOTE` row, the row gives the title and the facts of
  `Story.words`, escaped, and the card of the entry behind the `entry` click, and it has no Scala text of the entry.
  A `DerivedRead` has no row. The records of the harness and the entries of a turn out of their place have their
  words, the chat still leaves them out, and a row that does not decode is a bad row.
- **L31. The text of the model.** For any text, `Markdown.inline` gives only the tags of `Markdown.Tags`, each one
  closed, no markup from the text, and no block: no paragraph, heading, list, quote, table, fence or line break. A
  heading mark at the start goes away, and a line that starts another block, such as `- item` or `> quote`, shows its
  mark as text. The `MODEL` row shows the first line of the text with its inline parts and
  the whole text as Markdown behind its `all` click, and the list of the steps shows the first line with its inline
  parts.
- **L32. The paths of the views.** `/s/{id}`, `/s/{id}/trajectory` and `/s/{id}/entries` each give the page on
  its view: the class of the body, the button of the view on and the other buttons off, and the work of each turn
  open only in the trajectory. The button of each view holds the path that gives that view. A click puts the path in
  the history, and the back button gives the view of the path. Another name after `/s/{id}/` and an unknown session
  give 404.
- **L33. The folds of the trajectory.** The page of the trajectory has the button `Expand all`, which the
  trajectory and the Entries view show, and the chat does not. It opens or closes the folds of the rows and not the
  folds in the box of a prompt. No fold has the marker of the browser or a chevron of text, and each fold, the row of
  a prompt too, has the same chevron.
- **L34. The lines of the Entries view.** For any rows, each row is one line: its `seq` with a link to `#e{seq}`,
  its time, the gap from the row before (none for the first row, and marked from one second), its source, its kind,
  its summary, and then its three views. The summary is on one line, cut and escaped, and a step counts from 1. The
  line of an exchange has the link and the words of the `HTTP` row of the trajectory, and no raw path. The page has
  the head of the columns. The follow gives the gap of its first line from the row before. The address `#e{seq}`
  opens its line, and `Expand all` opens each line.
- **L36. The record of the parts of the task.** The `Task` tab of a prompt with a record of its parts opens on the
  `Parts` view, with one row for each part and its labels, and the indent of a part in another part. Its note names
  the record when the recorded text is the task of the request, and it is a warning when they differ. With no record,
  or with a record that has no parts, the tab opens on the Markdown, as before. The `Changes` tab names the labeled
  parts that changed when the two calls have a record. The store finds the last `PromptRecorded` at or before a call.
  The Entries view has a line for each record with the name, the count of the parts and the size of each field, and
  the chat and the trajectory have no row for it.
- **L35. The turns of the Entries view.** The line of a `TurnStarted` with its turn has the mark of the end, the first
  line of the message, and the numbers of the trajectory. A turn with no `TurnEnded` has the class `running` and the
  mark `…`, and a turn that failed has `✗`. With no turn, the line has no summary. The page has the controls of the
  turns. The style numbers the bands, and the fold hides the parts of a closed turn. `after/{seq}` with `turn` gives
  that band again only when new rows or exchanges come, and only for a band at or before `seq`. That band has its
  message and the gap from its `Input`.
- **L37. The totals of the trajectory.** `Totals` is a monoid. For any exchange, `Totals.of` gives one request, its
  time, its tokens, its cached tokens over its tokens in, and its tokens out over the time after its first line. An
  exchange with no reply has no other fact. For any journal and any exchanges, the totals of the items are the totals
  of the exchanges, and the totals of a turn are the sums of the totals of its parts. The `data-t` of the items, added
  up, give the totals of the exchanges. The head of a step, the `TURN` row and the `TOTAL` row give their totals.
- **The links to the views.** No line of an exchange links to a raw path. `?tab=` opens the page of an exchange on
  that view, an unknown tab opens the chat, and `?against=` with no tab opens the diff. The links to the exchange
  before and after keep the view.

## 7. The tools outside dspy4s

- **MLflow.** MLflow 3.6 or later takes OTLP/HTTP spans at `/v1/traces`
  ([MLflow docs](https://www.mlflow.org/docs/latest/genai/tracing/opentelemetry/ingest/)), so a JVM process can send
  traces. It shows the attributes of the spans, and it does not know the entries of the journal.
- **Arize Phoenix.** It also takes OTLP, and it shows a span with `llm.input_messages` as a chat
  ([Phoenix docs](https://www.arize.com/docs/phoenix/tracing/concepts-tracing/otel-openinference/semantic-conventions.md)).
- **mitmproxy.** In its reverse proxy mode, it shows each exact request and reply with no code. It does not know the
  session or the step.

All three need data with labels to link an exchange to its step, and none of them shows the cases of `Entry`. So this
proposal builds the exchange file and the inspector first. A later exporter can read the exchange files and the
journals, and send OTLP spans with the GenAI attributes. Then MLflow or Phoenix can show the same data, and the files
do not change.

## 8. The order of the work

- **O1. The sink, in core and lm.** `ExchangeSinkRef`, `ExchangeSink`, `RecordedTransport`, and their use in
  `OpenAiLanguageModel`. Laws L1 to L5.
- **O2. The exchange file, in the host.** `ExchangeFile`, the labels, the mask, the context of the activation, and the
  link of a probe. Laws L6 to L9. A live run measures the sizes of 4.6.
- **O3. The inspector.** The module, the server, the list of the sessions, the tree, the views of an entry, and the
  follow of a session that runs. Laws L10 to L15.
- **O4. The views of an exchange.** Chat, request, reply and diff. Law L16.
- **O5. The end of `DSPY_TRACE`.** The live drivers read the exchange files, and `TracedModel` and `TracedStreams` go
  (9.2, choice 4). As built:
  - The CLI reads no `DSPY_TRACE`, and `TracedModel`, `TracedStreams` and their laws are gone.
  - `scripts/live/chat.sh` sets no trace file. Its notes give the exchange file and the command of the inspector.
  - `scripts/live/scenario.sh` prints the exchanges of the session after its journal, with
    `scripts/live/exchanges.py`, and then the command of the inspector for the root of the scenario.
  - `exchanges.py` prints one line for each exchange: the `seq` before it, the time, the predictor or the probe, the
    status, the end, the time of the reply, the size of the request, the tokens and the start of the reply text.
- **O6. Later, if necessary.** The OTLP exporter of section 7.

## 9. The choices

### 9.1 Decided

- **Our own inspector,** with raw views and a formatted view of each item (the choice of 2026-11-12).
- **The record at the HTTP level,** through a service of the context, as the stream sink does.
- **A file next to the journal,** not a table in the journal file:
  - The writer of the journal is one thread with a bounded mailbox, and a model call must never wait for it.
  - The rules of the journal (one writer, the flush, the replay) do not change.
  - The name ends with `.jsonl`, and `Catalog.journalFiles` takes only the `.db` files, so the host does not see the
    file as a journal.
  - The cost: a session has two files, so a removal must remove both.
- **The card in Scala,** with a `match` on `Entry`, so the compiler checks that each case has a card.

### 9.2 Decided after the review

On 2026-11-12 the review took each proposal of this list:

1. **On by default.** The exchange file is on, and `DSPY_EXCHANGES=off` turns it off.
2. **Plain lines first** (4.6). After the measure of O2, a choice can add compression. The options are a gzip member
   for each line (`gzip -dc` reads the file), or the lines of a stream only when the stream fails.
3. **A fixed port.** The default port is 7411, so that a bookmark stays valid. `--port 0` takes a free port.
4. **No `DSPY_TRACE`.** O5 removed it, `TracedModel` and `TracedStreams`.
5. **The exchanges of a probe** go in the file of its caller, with the link of the probe.
