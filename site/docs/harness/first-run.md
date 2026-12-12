# First run

This page tells how to build and start the terminal client, how to connect it to a model, and how to run a first
session. You need a clone of the repository and a model endpoint that serves the OpenAI chat completions API.

In the commands, `<repo>` is the folder of your clone.

## Requirements

- **JDK 21.** The repository pins `openjdk-21.0.1` in `.tool-versions`. The launcher starts the `java` of your `PATH`.
- **sbt.** The launcher builds the client with sbt. The repository sets the sbt version in `project/build.properties`.
- **macOS: Seatbelt.** The sandbox uses `/usr/bin/sandbox-exec`, which is a part of macOS.
- **Linux: bubblewrap.** Install `bwrap` in `/usr/bin`, `/bin` or `/usr/local/bin`. The host must be x86_64 or
  aarch64, because the seccomp filter of the sandbox exists only for these two. `bwrap` must be able to mount `/proc`
  and `/dev`, as on a usual Linux desktop.
- **A model.** An endpoint that serves the OpenAI chat completions API (`/chat/completions`), its base URL, a key and
  the name of the model.

At its start, the client looks for a sandbox that works: it runs `/bin/sh -c true` in it. When no sandbox works, the
session still opens, but each `exec` of a cell fails with this error:

```text
No OS sandbox works on this host, so exec did not run the command. macOS needs /usr/bin/sandbox-exec, and Linux needs bwrap.
```

!!! note "The network"
    A session of the terminal client has no network capability, apart from a session in the Open mode
    ([The Open mode](sandbox.md#the-open-mode)). Under bubblewrap, a command never has a network.

## The launcher

The launcher is the script `scripts/dspy4s-harness`. Run it from the clone, or put a link to it in a folder of your
`PATH`. Run these commands in `<repo>`:

```bash
mkdir -p ~/.local/bin
ln -s "$PWD/scripts/dspy4s-harness" ~/.local/bin/dspy4s-harness
```

The launcher builds the client with sbt when one of these conditions is true:

- The class path file `modules/harness-cli/target/live-classpath.txt` is not there, or it is empty.
- The class path file names a folder of the clone and not a snapshot. A launcher from before 2026-12-03 wrote such a
  file.
- The class path file names a snapshot folder that is not there.
- A `.scala`, `.java` or `.sbt` file of the build is newer than the class path file.

The build runs `sbt -batch "export harnessCli/Runtime/fullClasspath"`. Then the launcher copies the class folders of
the clone to a snapshot folder, and writes the class path of the snapshot to that file. The jars stay where sbt keeps
them. In a terminal, one line shows the build. It changes in place, for example:

```text
⠹ Building the CLI · Screen.scala changed · 14 s · compiling 3 Scala sources to harness-cli
```

At the end, the line becomes `✓ Built the CLI in 31 s`. After a failure, the launcher prints
`✗ The CLI did not build (31 s). The sbt log follows:` and the log of sbt. Then the launcher starts
`java -cp <class path> dspy4s.harness.cli.Cli` with your arguments.

| Variable | Effect on the launcher |
|---|---|
| `HARNESS_CLI_BUILD=1` | Build each time. |
| `HARNESS_CLI_NO_BUILD=1` | Never build: use the class path file as it is. This variable wins over `HARNESS_CLI_BUILD`. If the file names a folder of the clone or a snapshot that is not there, the launcher stops with an error that gives the cause. |
| `NO_COLOR` | Any value that is not empty turns the colors of the build line off. |
| `XDG_CACHE_HOME` | The parent folder of the snapshots. The default is `~/.cache`. |

A locale with no UTF-8 gets ASCII signs in the build line. The launcher reads these variables from your shell only.

### The snapshot of the classes

The client runs from a snapshot, a copy of the class folders of the clone. Thus a compile in the clone, for example
`sbt test` in another terminal, does not change a client that runs. Before 2026-12-03, the client ran from the class
folders of the clone. A compile deleted class files under the client, and its next cell failed with a
`NoClassDefFoundError`.

Each clone has its own snapshots in `~/.cache/dspy4s-harness/<name>-<checksum>/`. The name is the name of the clone
folder, and the checksum comes from its full path. Each build makes a new snapshot. All the clients of one build use
the same snapshot, and a client keeps its snapshot after later builds. On macOS, the copy is a clone of the files, so
it uses little disk space until a compile writes the class files again.

At each build, the launcher deletes the old snapshots of the clone that no process uses. When you move or delete a
clone, its snapshot folder stays. Delete that folder when no client of that clone runs.

## The model

The client keeps the endpoints and the models in provider files, in `~/.dspy4s/harness/providers`. It reads them also
when you give another `--root`. [Providers and models](providers.md) tells more.

To add the first provider, start the client (step 2 of [A first session](#a-first-session)), and type these lines. Put
your values in place of the placeholders:

```text
/providers add lab https://api.example.com/v1
/models enable my-model
/models default my-model
/model my-model
```

1. `/providers add` asks for the key on a masked line. A local server that does not check keys needs no key: press
   Enter.
2. The client reads `GET <url>/models` of the new provider and prints the count of its models. `/models --all` shows
   them. When the endpoint does not list your model, type `/models add lab my-model` in place of `/models enable`.
3. `/models default` sets the model of each new session. `/model` sets the model of the session that is open now.

A `.env` file from before 2026-12-03 needs no work. The first start with no folder `providers` imports
`~/.dspy4s/harness/.env` and each `~/.dspy4s/harness/.env.NAME` once, and prints one line for each provider that it
made. After the import, the client does not read the `.env` files.

The client still reads these variables of its process:

| Variable | Meaning | Default |
|---|---|---|
| `DSPY_EXCHANGES` | `off` turns the exchange file of each session off. | on |
| `NO_COLOR` | Any value that is not empty turns the colors of the client off. | colors on |

A provider file can also name a variable of the process for its key (`keyEnv`) or for a header (`headersEnv`). The
client masks each key and each value of a header in the journal, in the exchange file and on the screen.

## The arguments

```text
dspy4s-harness [--root DIR] [--session ID | --controller | --resume [--all]] [--script] [--model NAME]
               [--strategy NAME] [--no-memory-calls] [--cell-wall-minutes N] [--unattended-turns N]
               [--context-tokens N] [--no-inspect] [--port N] [--host-exec] [FOLDER]
dspy4s-harness [--root DIR] --list [--all] [FOLDER]
dspy4s-harness [--root DIR] --inspect [--port N]
```

| Argument | What it does | Default |
|---|---|---|
| `FOLDER` | The folder of a new session, and the folder of `--list` and `--resume`. The folder must exist. It has no effect with `--session` or `--controller`. | the current folder |
| `--root DIR` | The root of the host: the journals, the catalog and the history. | `~/.dspy4s/harness` |
| `--session ID` | Opens the session `ID` again, with its own configuration and folder. The start of the id is enough when only one session has it. | a new session |
| `--controller` | Opens the controller of the root, which starts and follows the work sessions. | off |
| `--resume` | Shows a list of the sessions of the folder, and opens the session that you pick. Type to search, and Ctrl+A shows each folder. | off |
| `--host-exec` | Lets the selected work session request commands outside the sandbox for this launch. Approve each command with `/allow N once`. See [Host execution](sandbox.md#host-execution). | off |
| `--list` | Prints the sessions of the folder that have a message, the newest first, and ends. | off |
| `--all` | With `--list`, prints each session of the root, in a group for each folder. With `--resume`, the list starts with each folder. | off |
| `--inspect` | Serves the inspector of the root on `127.0.0.1` until Ctrl-C. | off |
| `--no-inspect` | Turns off automatic inspector startup for this root, including future CLI sessions. Use `/inspect on` to enable it again. | the saved setting, initially off |
| `--port N` | The port of the inspector of `--inspect`, and the first port of `/inspect` in a session. `0` takes a free port. | `7411` |
| `--model NAME` | The model of a new session for this run: a full name or an id of an enabled model. With `--session` or `--resume`, the client sends `/model NAME` to the session after the open. A name that finds no enabled model stops the client with the exit code 2. | the default model |
| `--strategy NAME` | The context strategy of a new session for this run: `Window`, `PrefixSummary` or `MemoryTree`, in any case. With `--session` or `--resume`, the client sends `/strategy NAME` to the session after the open. Another name prints the usage, and the client ends with the exit code 2. | the strategy of the settings |
| `--script` | Reads plain lines from the standard input. Each line waits for the end of the turn before it. | off |
| `--no-memory-calls` | The memory makes no summary call (`compress`, `merge`, `shorten` or `summarize`). Each message of the memory tree shows its first 512 bytes, and the prefix summary keeps no summary. | the calls run |
| `--cell-wall-minutes N` | The wall time of one cell in minutes, with its guest API calls. `0` gives no limit. Long work goes in a job (`spawn` and `waitJob`). | `15` |
| `--unattended-turns N` | The turns in a row that a session runs with no message of yours. After them, a message of another session, of the harness or of a job waits for your next message. `0` gives no limit. | `8` |
| `--context-tokens N` | The most tokens of a request to the model. The newest turns that fit in them come in full, and the context strategy keeps the older turns. `0` keeps no turn in full. The context window of the model can give a smaller limit. | `100000`, or the value of the settings |

`--session`, `--controller` and `--resume` do not go together, and `--resume` does not go with `--script`. `--all`
needs `--list` or `--resume`. `--port`, `--model` and `--strategy` do not go with `--list`, and `--inspect` takes only
`--root` and `--port`. An unknown flag, for example `--help`, prints the usage, and the client ends with the exit code 2.
`--list` and `--inspect` do not read the provider files.

## Where the files go

The host makes the root and its folder `sessions` at its first start. The sandbox hides the root from the commands of
the cells. It also hides `~/.dspy4s/harness/providers` and `~/.dspy4s/harness/.env`, with each root.

| Path | What it holds |
|---|---|
| `<root>/sessions/<id>.db` | The journal of the session `<id>`, a SQLite file. SQLite can keep `<id>.db-wal` and `<id>.db-shm` next to it. |
| `<root>/sessions/<id>.lock` | The lock of the session while a host has it open. A second host gets the error `the session is open in another host`. |
| `<root>/sessions/<id>.http.jsonl` | The exchange file: each HTTP request to the model and its reply, as JSON lines, with the secrets masked. |
| `<root>/catalog.db` | The catalog: one row for each session. The host builds it again from the journals at each start. |
| `<root>/history` | The lines that you typed, for the line editor of the client. |

A host can also make the folders `probes` and `archive` in the root, and the folder `work` next to the root.
[Sessions and the controller](sessions.md) tells more.

## A first session

1. Make a small test folder with one file:

    ```bash
    mkdir -p ~/harness-first-run
    cd ~/harness-first-run
    printf 'one\ntwo\nthree\n' > notes.txt
    ```

2. Start the client. The first start builds the client, so it takes longer.

    ```bash
    dspy4s-harness
    ```

    The client prints this line, with the id of the new session in place of `<id>`:

    ```text
    The session <id> is open. Type a message, or /help for the commands.
    ```

    With no default model, the client first prints `No default model is set, so a new session has no model.` Add a
    provider and a model as [The model](#the-model) tells.

3. Type a question:

    ```text
    How many lines does notes.txt have?
    ```

    During the turn, a status line shows the time, the step (for example `step 1 of 10`) and `ctrl-c stops`. The client
    shows the text of each step, the cell and its output. The reply comes last, then an end line such as
    `Done · 2 steps · 1 cell · 3.4 s`.

4. Type `/quit`. The client ends, and the session stays open. The last line gives the command that opens it again,
    for example `To go back to this session, run: dspy4s-harness --session <id>`.

5. List the sessions of the root:

    ```bash
    dspy4s-harness --list
    ```

    The list shows the sessions of the current folder. Each session has one line: the start of its id, the time of
    its last entry, and your first message. A status shows only when it is not `idle`, for example `ended (parked)`.
    `dspy4s-harness --list --all` shows each session of the root, in a group for each folder.

6. Open the session again with the start of its id from the list, for example `--session 3f6c2a91`:

    ```bash
    dspy4s-harness --session <id>
    ```

    You can also pick it: `dspy4s-harness --resume` shows the sessions of the folder. The arrow keys move, a typed
    text searches, Ctrl+A shows each folder, Enter opens the session, and Esc ends with no session.

    Then type `What did I ask you in the last turn?`. The reply must name your question about `notes.txt`.

The session opens in its own folder, also when you start the client in another folder. The new host has a new REPL,
so the values of the earlier cells are not there. The store of the session keeps its values. Only one host at a time
can open a session (see the lock file above).

## Try it

1. In the session, type `List the files of this folder with their sizes.`. You must see a cell that calls `exec`, and
   a reply that names `notes.txt`.
2. Type `Write the file hello.txt with the text Hello.`. Then run `cat ~/harness-first-run/hello.txt` in another
   shell. You must see `Hello`.
3. Run `ls ~/.dspy4s/harness/sessions`. You must see `<id>.db` and `<id>.http.jsonl` for your session.
4. In the test folder, run `printf 'How many lines does notes.txt have?\n' | dspy4s-harness --script`. You must see
   the reply, and the client must end after the turn.

Next: [The terminal client](terminal-client.md).
