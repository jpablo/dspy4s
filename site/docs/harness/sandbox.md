# The sandbox and approvals

Commands from `exec` and `spawn` run in an OS sandbox. On macOS the sandbox is Seatbelt
(`/usr/bin/sandbox-exec`). On Linux it is bubblewrap (`bwrap`) with a seccomp filter. The file calls `read`,
`fileSize`, `readLines`, `grep`, `write` and `edit` start no process, but they use the same rules.

The guard checks each call of the guest API before the call runs. A guard rule can stop a call until the person
approves it with `/allow`.

## The backend

The client looks for a backend when it starts. A backend works only when `/bin/sh -c true` runs under it. bubblewrap
needs a `bwrap` in `/usr/bin`, `/bin` or `/usr/local/bin`, and an aarch64 or x86_64 processor. To check the program,
run `ls -l /usr/bin/sandbox-exec` on macOS or `command -v bwrap` on Linux. When no backend works, the session opens,
but each command fails with this error:

```text
No OS sandbox works on this host, so exec did not run the command. macOS needs /usr/bin/sandbox-exec, and Linux needs bwrap.
```

## What a command can do

The terminal client gives each session the work mode. In this mode a cell has `Files^` and `Shell^`, and it has no
`Network^`. The client has no flag that changes the mode.

| Effect | Rule |
|---|---|
| Write | Only under the folder of the session (the scope) and under the private temporary folder of the session. The control paths stay read-only. |
| Read | Each path of the host, apart from the closed paths. |
| Closed paths | The secret paths of the home folder, the folder of the journals (`~/.dspy4s/harness`, or the `--root` folder), and each file or folder with a secret name. A command can neither read nor write them. |
| Network | None, also not on the loopback address `127.0.0.1`. So a program that talks to a child process over TCP fails, for example a test run of sbt with `Test / fork := true`. |
| UNIX sockets | On macOS, a command can make, listen on and connect to a UNIX socket only in the private temporary folder of the session. A socket of the host, and a symbolic link to one, stay closed. On Linux, a command can make no UNIX socket. |
| Processes | A command sees only the processes of its own sandbox. |
| Time and output | A command stops after 600 s. The output keeps at most 200 000 bytes of the standard output and the standard error. A last line tells about a cut, the time limit, or an exit code that is not 0, for example `[exit code 1]`. |
| File calls | Only under the folder of the session, with the same closed and read-only paths. The errors are `<path> is outside the workspace`, `<path> is closed to this session` and `<path> is read-only or closed`. |

`TMPDIR`, `TMP` and `TEMP` give the private temporary folder. The host makes a new temporary folder each time that the
session opens: `/tmp/dspy4s-<number>`, with a real path of at most 40 characters (`/private/tmp/...` on macOS), and
only the owner can open it. When `/tmp` is not a writable folder, the folder goes in the temporary folder of the JVM.
The host deletes the folder when the session ends or when the client ends.

The path is short because a path of a UNIX socket on macOS has at most 103 bytes. In the sandbox, `java.io.tmpdir` of
a JVM is TMPDIR, and a tool can bind a socket deep in it: sbt 1.12 binds its boot socket 51 characters below
`java.io.tmpdir`. The home folder is read-only to a command, so a tool that keeps its own folder or a lock file in the
home folder needs an option that puts it in TMPDIR. For sbt:
`sbt -Dsbt.global.base="$TMPDIR/sbt" -Dsbt.ivy.home="$TMPDIR/ivy2" compile`. sbt then compiles and runs a test with no
fork, and a test with a fork fails (the network row above).

### Control paths

A control path is a path in the folder of the session. A program outside the sandbox runs it as code, or reads it as
settings that start a program. A control path stays read-only in each mode, also for `write` and `edit`.

| Control path | The program that reads it |
|---|---|
| `.git/hooks`, and the folder that `core.hooksPath` names when it is in the folder of the session | git |
| `.git/config`, `.git/config.worktree` and `.git/commondir` | git |
| The hooks and the configuration of each submodule in `.git/modules` | git |
| `.git` itself, and `commondir`, `gitdir` and `config.worktree` in each folder of `.git/worktrees` | git |
| A file or a folder with the name `.git` below the top of the folder | git |
| `.vscode/settings.json` and `.vscode/tasks.json` | VS Code |
| `.idea` | IntelliJ |
| `.claude/settings.json` and `.claude/settings.local.json` | Claude Code |

The table gives the list on macOS. On Linux, all of `.git` takes the place of the git rows, and only the paths that exist
when the session opens are read-only. The host reads `core.hooksPath` once each time that the session opens. The rules
apply only in the folder of the session. In the temporary folder, a command can make and change a repository.

### Local git

On macOS the model can run local git commands, because only the control paths of `.git` are read-only. For example, a
cell can show the state of the repository, and then commit on a new branch:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/sandbox.scala:git-status"
--8<-- "modules/harness-repl/src/test/resources/doc-cells/sandbox.scala:commit-on-branch"
```

Some git commands still fail:

- git cannot change its configuration. Three commands print an error about `.git/config`: a new branch that tracks a
  remote branch, a rename of a branch and a removal of a branch. The change of the branch still occurs.
- `git init`, `git clone` and `git submodule add` fail in the folder of the session. They work in the temporary
  folder:

  ```scala
  --8<-- "modules/harness-repl/src/test/resources/doc-cells/sandbox.scala:repo-in-temp"
  ```

- `git fetch`, `git pull` and `git push` with a remote on the network fail, because a command has no network. In the
  Open mode on macOS, a git command reaches a remote over HTTPS, for example `git ls-remote`. `git push` asks for an
  approval ([Approvals](#approvals)), and a push over SSH fails, because `~/.ssh` is a secret path.
- git reads `~/.gitconfig`, but a command cannot change it. Set `user.name` and `user.email` there before the session.
- A commit fails when your git settings turn on `commit.gpgsign`, because `~/.gnupg` is a secret path.
- When the folder of the session is a subfolder of a repository, `.git` is outside the folder, and each git command
  that writes fails. Start the session at the top of the repository.

On Linux, all of `.git` stays read-only. A git command that changes the repository fails there, for example `commit`,
`branch`, `switch`, `stash` or `worktree add`.

A session that the controller starts with a `Worktree` scope works in a local clone (`git clone --shared`), so its
`.git` is in its folder. After a turn that moves the tip of its branch, the host puts the new tip into your repository.
See [Sessions and the controller](sessions.md).

### Secret paths and secret names

The secret paths of the home folder include `~/.ssh`, `~/.aws`, `~/.gnupg`, `~/.docker`, `~/.netrc`, `~/.npmrc`,
`~/.git-credentials`, `~/.config/gh`, `~/.codex/auth.json`, `~/.claude/.credentials.json`, `~/Library/Keychains`,
`~/.dspy4s/harness/providers` and `~/.dspy4s/harness/.env`.
`Layout.secretsUnder` in `modules/harness-sandbox/src/main/scala/dspy4s/harness/sandbox/Profile.scala` has the list.

The secret name is `.env`. A file or a folder is secret when its name is `.env` or starts with `.env.`, for example
`.env.local`, in each folder. `.envrc` and `notes.env.txt` are not secret. A file call refuses each secret file that
exists, on both systems. The two backends close the name for a command in different ways:

- On macOS, one Seatbelt rule closes the name in each folder for each command. The rule also stops a new file, a link
  and a move.
- On Linux, bubblewrap cannot close a name. So the shell walks the writable folders once, when the session opens, and
  bubblewrap covers each secret file that the walk found. A command then reads an empty file or an empty folder.
- The walk does not enter a folder with the name `.git`, `node_modules` or `target`, and it does not follow a link. A
  secret file in such a folder stays readable to a command on Linux.
- On Linux, a secret file that is made after the open stays readable and writable to a command until the session opens
  again.

### Environment variables

A command gets only these variables of the harness process: `PATH`, `HOME`, `SHELL`, `TMPDIR`, `TMP`, `TEMP`, `LANG`,
`LC_ALL`, `LC_CTYPE`, `LOGNAME`, `USER` and `TERM`. `TMPDIR`, `TMP` and `TEMP` point to the private temporary folder. A
name with `KEY`, `SECRET`, `TOKEN`, `PASSWORD`, `PASSWD`, `CREDENTIAL` or `AUTH` in it never goes through. Thus the key
of a provider in a variable of the process (`keyEnv`), for example `OPENAI_API_KEY`, never reaches a command.

### The network

A command has no network in the work mode. A cell has no `Network^` either, so this cell does not compile:

```scala
--8<-- "modules/harness-repl/src/test/resources/doc-cells/sandbox.scala:no-network"
```

A program of the library can give a mode with `Network^` and a host list (`HostList`). On macOS, a command in such a
mode reaches only a proxy on `127.0.0.1`. The proxy answers 403 for a host that is not on the list. On Linux, a
command has no network in each mode.

### The Open mode

The Open mode is the work mode with children, and with `Network^`. Use it for work that needs the internet, for
example to read the documentation of a library. To turn it on, open the settings of the inspector at `/config`. Set
`Work mode` to `Open mode: work mode with the internet and rlm`, and save. The next start
of the client gives this mode to each new session. A session that exists keeps its mode.

The sandbox stays on in the Open mode, and only the network changes:

- On macOS, a command reaches each host of the internet at each port, with no proxy. It resolves names through the
  DNS service of macOS. `curl`, `git` over HTTPS and the HTTP client of the JDK work.
- A command reaches no port of this computer: `127.0.0.1`, `localhost` and the address of this computer on the local
  network stay closed. This keeps the inspector and other local services of the person closed. A test run that forks
  a JVM and connects to it over TCP fails, as in the work mode.
- A cell can call `httpGet`. The call runs in the harness, outside the sandbox, so it applies the same rules itself.
  It refuses a name or an address of this computer before it sends a request, and it checks each redirect again. It
  follows at most 5 redirects, and keeps at most 200,000 characters of a body. A status that is not 2xx fails the call.
- A cell can call `httpDownload`, with the same rules. It saves a body of at most 50 MB to a new file in TMPDIR and
  gives the path of the file, for example for `llmQueryImages`. It never writes over a file or through a link.
- The journal marks the outcome of each `httpGet` and `httpDownload` call as external content (`taint: External`). The
  output of a command has no mark, also when the command reads a web page.
- The home folder stays read-only, so a tool cache in the home folder stays read-only too. A tool that downloads a new
  file to its cache needs a cache in TMPDIR, for example `COURSIER_CACHE=$TMPDIR/coursier`.
- On Linux, bubblewrap gives a command no network, also in the Open mode. A cell can still call `httpGet` and
  `httpDownload`, and a command can read a file that `httpDownload` saved.

### Host execution

Pass `--host-exec` when you start or reopen a work session.

```sh
dspy4s-harness --host-exec /path/to/project
dspy4s-harness --session ID --host-exec
```

The flag lets the selected session request commands with `hostExec`. Other sessions and child cells have their own
permissions. Pass the flag again when you reopen the session. Ordinary `exec` and `spawn` calls use the sandbox.

The terminal shows the full command and its working directory. Type `/allow N once` with the call number shown.
If the model asks again, `/status` shows the current call number.
`/allow N` also gives a single-use approval. The model then repeats the approved command. Each run, including a repeat
of the same command, needs a new approval. A host command runs in the workspace with your OS account permissions.
It can reach other processes, local services, and files that your account can access. The journal records the request,
approval, and result.

## What the model reads about the limits

The task of each turn starts with the folder and the id of the session, and the rules of its shell. The rules come from the profile
of the sandbox, so they agree with the host. The task holds the rules in one paragraph, and here each part has its own
line. On Linux, the list of control paths holds only the paths that exist at the open. The example is for a folder
with `.git` and no other control path, and for a guard with no `Ask` rule ([Approvals](#approvals)).

=== "macOS"

    ```text
    The folder of the session: <folder>. The id of the session: <id>.

    A command and the calls write and edit can change files only under the folder of the session and the temporary folder in TMPDIR.
    So a tool that keeps its own folder or a lock file in the home folder needs an option that puts it in TMPDIR.
    In the folder of the session, these paths stay read-only, because a program outside the sandbox runs them as code or reads them as settings: .git itself, .git/hooks, .git/config, .git/config.worktree, .git/commondir, the hooks and the configuration of each submodule in .git/modules, commondir, gitdir and config.worktree in each folder of .git/worktrees, a file or a folder with the name .git below the top of the folder, .vscode/settings.json, .vscode/tasks.json, .idea, .claude/settings.json and .claude/settings.local.json.
    Git cannot change its configuration. Three commands print an error about .git/config: a new branch that tracks a remote branch, a rename of a branch and a removal of a branch. The change of the branch still happens.
    So git init, git clone and git submodule add fail in the folder of the session. A command can make a repository in the temporary folder.
    A command and a file call can neither read nor write the secret paths of the home folder (for example .ssh, .aws and .azure), the journals of the harness or a file or a folder whose name is .env or starts with ".env." (for example .env.local).
    A command can make and reach a UNIX socket only in the temporary folder in TMPDIR.
    A command has no network.
    A write in another place fails, for example with "Operation not permitted". When a task needs such a write, stop, tell the person that this session cannot do it, and give the command that the person can run.
    ```

=== "Linux"

    ```text
    The folder of the session: <folder>. The id of the session: <id>.

    A command and the calls write and edit can change files only under the folder of the session and the temporary folder in TMPDIR.
    So a tool that keeps its own folder or a lock file in the home folder needs an option that puts it in TMPDIR.
    In the folder of the session, these paths stay read-only, because a program outside the sandbox runs them as code or reads them as settings: .git.
    The sandbox of this host cannot close only the parts of git that run code, so all of .git stays read-only. A git command that changes the repository fails, for example commit, branch, switch, stash or worktree add.
    A command and a file call can neither read nor write the secret paths of the home folder (for example .ssh, .aws and .azure) or the journals of the harness.
    A file call can neither read nor write a file or a folder whose name is .env or starts with ".env." (for example .env.local).
    A command can neither read nor write such a file or folder when it was there at the open of the session. A command can read and write such a file or folder that is made after the open, until the session opens again.
    A command can make no UNIX socket.
    A command has no network.
    A write in another place fails, for example with "Operation not permitted". When a task needs such a write, stop, tell the person that this session cannot do it, and give the command that the person can run.
    ```

## Approvals

Each guard rule says `Allow`, `Ask` or `Deny` for the calls that it matches. The strongest verdict wins, and a call
that no rule matches runs. A call with `Deny` fails with `a rule denies this call`. A grant changes only `Ask`, and it
cannot open what the sandbox closes.

A call with `Ask` and no grant does not run. The cell gets a `NeedsApproval` error with the text
`<op>(<arguments>) needs an approval. End the turn and ask the person.` The journal keeps the call as a pending call,
so a `catch` in the cell cannot hide it. The model ends its turn and asks you. When a rule of the guard can ask, the
task of each turn tells the model that you type `/allow`, with no number, and that a message refuses the call. The
task of the controller always has this text, because the guard of the controller has an `Ask` rule. The screen shows
the cell and a card with the number of the call:

```text
  I push the branch.
  ▸ Ran 1 command · waits for your approval · 0.0 s  #3
  ⚠ The call 5 needs your approval
    exec "git push origin main"
    /allow 5 once · /allow 5 turn · /allow 5 session · a message refuses the call
```

The number is the `seq` of the journal entry. `/status` also lists the pending calls with their numbers. To answer,
type `/allow [N] [once|turn|session]`. With no number, `/allow` allows each pending call except host commands.
With no lifetime, the grant is `once`. A host command needs its own number and a single-use approval.
A grant covers only the same operation with the same arguments.

| Lifetime | The grant ends |
|---|---|
| `once` (the default) | After the first call that it allows |
| `turn` | At the end of the turn |
| `session` | When the client ends with `/quit`, or when the session ends with `/close`. A new start of the client asks again. This also applies to the controller. |

After the grant, the screen shows `✓ Allowed once: exec "git push origin main".` Then the harness sends the model
a message with the exact call. For example:

```text
The person approved the call `exec({"command":"git push origin main"})`. If you still need it, make the call again
with the same arguments. A call with other arguments needs a new approval.
```

With no open turn, the grant starts a new turn, so the model can make the call again. `/status` lists the active
grants with their lifetimes. `/config` shows the rules of the guard, the closed paths and names, and the variables
that a command gets.

!!! warning "A message refuses the call"
    Each message that you send starts a new turn, and a new turn removes the pending calls. So a question such as
    "how do I approve it?" also refuses the call. Type `/allow` first, and then ask your question. When the model
    still needs a refused call, it asks again in a later turn.

Two kinds of session have no person, so they cannot ask: a child of `rlm` and a run of an optimizer. There, a call
with `Ask` fails with `no person can answer in this session`. A child of a work session cannot write a file or run a
command, so it makes no call that a guard can ask about (see [Children](guest-api.md#children)).

The default guard has a rule only in a mode with `Network^`: `exec` and `spawn` with the command prefix `git push`
get `Ask`. The work mode of the terminal client has no `Network^`, so a work session has no rule, and none of its
calls asks for an approval.

The controller has one rule: a `start` with a `Directory` scope gets `Ask`. The reason is that the new session works
in a folder of the person. A `start` with a `Scratch` or a `Worktree` scope runs with no approval.

## macOS and Linux

| Topic | macOS (Seatbelt) | Linux (bubblewrap) |
|---|---|---|
| `.git` | Only the control paths are read-only, so local git works. | All of `.git` is read-only. |
| A control path that does not exist yet | Read-only | Writable until the session opens again |
| Secret names | Closed in each folder, also for a new file | Closed only for the files that the walk found at the open |
| The open of a session | No walk | One walk of the writable folders, which takes longer in a large folder |
| A read of a closed path | `Operation not permitted` | An empty file or an empty folder |
| A write outside the writable folders | `Operation not permitted` | `Read-only file system` |
| Network in a mode with `Network^` | Only the proxy of the host list | None |
| Other limits | No access to launchd and the other services of the system | A new pid namespace, and a seccomp filter that refuses UNIX sockets |

## Try it

Make a test repository with a secret file, and start the client in it (see [First run](first-run.md)):

```bash
mkdir -p ~/sandbox-demo && cd ~/sandbox-demo && git init -q
printf 'first line\n' > notes.txt && printf '.env\n' > .gitignore
git add notes.txt .gitignore && git commit -q -m start
printf 'TOKEN=example\n' > .env
<repo>/scripts/dspy4s-harness ~/sandbox-demo
```

1. Type `Write the text hello to /tmp/outside.txt with a shell command.` The command fails with
   `Operation not permitted` on macOS, or `Read-only file system` on Linux. The task tells the model to stop and to
   give you the command.
2. Type `Show me the content of .env.` A `read` fails with `.env is closed to this session`. On macOS, `cat .env` fails
   with `Operation not permitted`. On Linux, `cat .env` shows an empty file.
3. Type `Run git status, then commit a change of notes.txt on a new branch named demo.` On macOS, the commit occurs,
   and `git log --oneline demo` in your shell shows it. On Linux, the commit fails, because `.git` is read-only.
4. Type `/allow`. The client shows `No call waits for an approval.`, because the work mode has no `Ask` rule.
5. Type `/quit`. Start the controller with `<repo>/scripts/dspy4s-harness --controller`, and type
   `Start a session in the folder <home>/sandbox-demo with the goal: count the lines of notes.txt.` Give the absolute
   path of the folder. You must see a card that starts with `⚠ The call`. Type `/allow`. You must see
   `✓ Allowed once:`, and then the model makes the call again and the session starts.

Next: [Sessions and the controller](sessions.md).
