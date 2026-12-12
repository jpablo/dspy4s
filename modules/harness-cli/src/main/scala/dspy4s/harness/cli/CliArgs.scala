package dspy4s.harness.cli

import dspy4s.harness.HarnessLimits
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.host.{Manual, RuntimeLimit, SessionDefaults}
import dspy4s.harness.inspect.Inspector
import dspy4s.harness.kernel.SessionId

import java.nio.file.Path
import scala.annotation.tailrec

/** The arguments of the CLI (CODE_HARNESS_DESIGN.md, 15, phase 7).
  *
  * @param scope
  *   the folder of a new work session
  * @param root
  *   the root of the host, with the folder `sessions` and the catalog (10.2)
  * @param session
  *   the session to open again, or none for a new session: its id, or a part at the start of the id that only one
  *   session of the root has. A session that opens again keeps its own configuration and scope, so the folder does not
  *   apply to it.
  * @param script
  *   the script mode (`Cli.loop`): each line waits for the end of the turn before it, so a script or an agent can drive
  *   the session through the standard input
  * @param list
  *   the list of the sessions of the root, in place of a session
  * @param controller
  *   the client opens the controller of the root (8.7), not a work session. The folder does not apply to it.
  * @param inspect
  *   the inspector of the root (docs/code-harness/OBSERVABILITY.md, 5), in place of a session
  * @param port
  *   the port of the inspector on 127.0.0.1, 0 for a free port: of `--inspect`, and the first port that `/inspect` of a
  *   session tries (5.6)
  * @param memoryCalls
  *   false with `--no-memory-calls`: the memory tree of each session of the host makes no `compress` or `merge` call
  *   (7.1), so a person can compare the cost and the replies of a session with and without them. A message of the
  *   memory then shows its first 512 bytes, and `zoom` still reads its whole text.
  * @param cellWallMinutes
  *   the wall-clock limit of a cell in minutes from `--cell-wall-minutes`, with its guest API calls. None keeps the
  *   default limit of `HarnessLimits`, and 0 gives no wall limit.
  * @param unattendedTurns
  *   the limit of the turns in a row that no message of the person starts (8.7), from `--unattended-turns`. None keeps
  *   the default limit of `HarnessLimits`, and 0 gives no limit.
  * @param all
  *   `--all`: `--list` shows each session of the root in a group of its folder, and the picker of `--resume` starts
  *   with each folder (the request of 2026-12-03)
  * @param resume
  *   `--resume`: the client shows the picker of the sessions of the folder (`Picker`), and opens the session that the
  *   person picks
  * @param model
  *   `--model NAME`: the model of a new session for one run, a full name or a model id of an enabled model
  *   (docs/code-harness/PROVIDERS.md, 6.4). With `--session` or `--resume`, the client sends `/model NAME` to the
  *   session after the open.
  * @param noInspect
  *   `--no-inspect`: turn off automatic inspector startup for this root
  * @param contextTokens
  *   `--context-tokens N`: the most tokens of a policy request of each session of the host (CODE_HARNESS_CONTEXT.md,
  *   8.1), in place of the value of the settings. It gives the limit of the tail, and 0 gives no tail. None keeps the
  *   value of the settings.
  * @param strategy
  *   `--strategy NAME`: the context strategy of a new session for one run (CODE_HARNESS_CONTEXT.md, 8.1, rule 9), in
  *   place of the strategy of the settings. The parse takes the name in any case (`strategyNamed`). With `--session`,
  *   `--resume` or `--controller`, the client sends `/strategy NAME` to the session after the open.
  * @param hostExec
  *   `--host-exec`: let the work session that this launch opens ask the person to approve host commands.
  */
final case class CliArgs(
    scope          : Path,
    root           : Path,
    session        : Option[String],
    script         : Boolean              = false,
    list           : Boolean              = false,
    controller     : Boolean              = false,
    inspect        : Boolean              = false,
    port           : Int                  = Inspector.DefaultPort,
    memoryCalls    : Boolean              = true,
    cellWallMinutes: Option[Int]          = None,
    unattendedTurns: Option[Int]          = None,
    all            : Boolean              = false,
    resume         : Boolean              = false,
    model          : Option[String]       = None,
    noInspect      : Boolean              = false,
    strategy       : Option[StrategyName] = None,
    contextTokens  : Option[Int]          = None,
    hostExec       : Boolean              = false
) derives CanEqual:

  /** The limits of the sessions of the host: the default limits, with no summary call of the memory tree (7.1) when
    * `memoryCalls` is false. A spent summary budget gives each message its first bytes as its line, and the store does
    * not keep that line, so a later run with the memory calls builds the summaries. `cellWallMinutes` sets the wall
    * limit of a cell, and 0 gives none. `unattendedTurns` sets the limit of the turns with no person, and 0 gives none.
    */
  def limits: HarnessLimits = limitsUsing(SessionDefaults())

  /** Explicit command-line options take priority over the saved defaults. */
  def limitsUsing(defaults: SessionDefaults): HarnessLimits =
    defaults.copy(
      memorySummaries = memoryCalls && defaults.memorySummaries,
      cellWallMinutes = cellWallMinutes.orElse(defaults.cellWallMinutes),
      unattendedTurns = unattendedTurns.orElse(defaults.unattendedTurns),
      limitOverrides = defaults.limitOverrides ++ contextTokens.map(RuntimeLimit.ContextTokens.key -> _)
    ).limits

  /** The arguments that give a new client the root and the settings of the host of this client (`Back`, the request of
    * 2026-12-03): `--root` when the root is not the default root of `home`, and `--no-memory-calls`,
    * `--cell-wall-minutes`, `--unattended-turns`, `--context-tokens` and `--port` when this client has them. `parse` of
    * these arguments, with `--session ID` or `--controller`, gives the same root and the same settings. The folder,
    * `--script`, `--list` and `--inspect` do not go in them, because the new client is for the person.
    */
  def again(home: Path): Vector[String] =
    rootArgs(home) ++ Vector(
      Option.when(!memoryCalls)(Vector("--no-memory-calls")),
      cellWallMinutes.map(minutes => Vector("--cell-wall-minutes", minutes.toString)),
      unattendedTurns.map(turns => Vector("--unattended-turns", turns.toString)),
      contextTokens.map(tokens => Vector("--context-tokens", tokens.toString)),
      Option.when(port != Inspector.DefaultPort)(Vector("--port", port.toString))
    ).flatten.flatten

  /** `--root` and the root, when the root is not the default root of `home`, else no argument. */
  def rootArgs(home: Path): Vector[String] =
    if root.equals(CliArgs.defaultRoot(home)) then Vector.empty else Vector("--root", root.toString)

object CliArgs:

  /** The root of the host when the command line gives no `--root`. */
  def defaultRoot(home: Path): Path = home.resolve(".dspy4s/harness").normalize()

  /** The text that an error of the arguments gives, also for `--help`, which is not a flag. The manual of the model
    * holds the same text (`Manual.usage`).
    */
  val usage: String = Manual.usage

  /** The arguments from the command line: `[--root DIR] [--session ID | --controller | --resume [--all]] [--script]
    * [--no-memory-calls] [--cell-wall-minutes N] [--unattended-turns N] [--context-tokens N] [--list [--all]]
    * [FOLDER]`. The folder is `cwd` by default, and the root is `<home>/.dspy4s/harness`. The folder is also the folder
    * of `--list` and of the picker of `--resume`. An unknown flag, a missing value, a value of `--cell-wall-minutes`,
    * `--unattended-turns` or `--context-tokens` that is not a whole number 0 or more (`--context-tokens` at most
    * `RuntimeLimit.MaxContextTokens`), both `--session` and `--controller`, `--all` with no `--list` and no `--resume`,
    * or `--resume` with `--session`, `--controller`, `--list` or `--script` give an error with the usage.
    *
    * The folder and the root are normal paths, with no `.` or `..` part. A live scenario of 2026-11-10 gave the folder
    * `.`, and the scope of the session was `.../ws/.`.
    *
    * A work session starts in the mode saved in `SessionDefaults`.
    */
  def parse(args: Vector[String], home: Path, cwd: Path): Either[String, CliArgs] =
    def at(path: String): Path = cwd.resolve(path).normalize()

    @tailrec
    def walk(rest: List[String], got: CliArgs, folder: Option[Path], port: Boolean = false): Either[String, CliArgs] =
      rest match
        case Nil if got.controller && got.session.nonEmpty                                           => Left(s"Give --session or --controller, not both.\n$usage")
        case Nil if got.hostExec && (got.controller || got.list || got.inspect)                        =>
          Left(s"Give --host-exec with a work session.\n$usage")
        case Nil if port && got.list                                                                 => Left(s"Give --port with --inspect or a session, not with --list.\n$usage")
        case Nil if got.all && !got.list && !got.resume                                              => Left(s"Give --all with --list or --resume.\n$usage")
        case Nil if got.resume && (got.session.nonEmpty || got.controller || got.list || got.script) =>
          Left(s"Give --resume with no --session, --controller, --list or --script.\n$usage")
        case Nil
            if got.inspect &&
              (got.session.nonEmpty || got.controller || got.list || got.script || !got.memoryCalls || got.all ||
                got.resume || got.model.nonEmpty || got.strategy.nonEmpty || got.noInspect ||
                got.cellWallMinutes.nonEmpty || got.unattendedTurns.nonEmpty || got.contextTokens.nonEmpty ||
                folder.nonEmpty) => Left(s"Give --inspect with only --root and --port.\n$usage")
        case Nil if got.list && got.model.nonEmpty    => Left(s"Give --model with a session, not with --list.\n$usage")
        case Nil if got.list && got.noInspect         => Left(s"Give --no-inspect with a session.\n$usage")
        case Nil if got.list && got.strategy.nonEmpty =>
          Left(s"Give --strategy with a session, not with --list.\n$usage")
        case Nil                                                                      => Right(folder.fold(got)(f => got.copy(scope = f)))
        case "--inspect" :: more                                                      => walk(more, got.copy(inspect = true), folder, port)
        case "--no-inspect" :: more                                                   => walk(more, got.copy(noInspect = true), folder, port)
        case "--host-exec" :: more                                                    => walk(more, got.copy(hostExec = true), folder, port)
        case "--port" :: n :: more if n.toIntOption.exists(p => p >= 0 && p <= 65535) =>
          walk(more, got.copy(port = n.toInt), folder, port = true)
        case "--root" :: dir :: more if !dir.startsWith("--")                       => walk(more, got.copy(root = at(dir)), folder, port)
        case "--session" :: id :: _ if !id.startsWith("--") && !SessionId.valid(id) =>
          Left(s"The session id $id is not valid.\n$usage")
        case "--session" :: id :: more if !id.startsWith("--") => walk(more, got.copy(session = Some(id)), folder, port)
        case "--script" :: more                                => walk(more, got.copy(script = true), folder, port)
        case "--no-memory-calls" :: more                       => walk(more, got.copy(memoryCalls = false), folder, port)
        case "--cell-wall-minutes" :: n :: more
            if n.toIntOption.exists(value => value >= 0 && value <= SessionDefaults.MaxWallMinutes) =>
          walk(more, got.copy(cellWallMinutes = n.toIntOption), folder, port)
        case "--unattended-turns" :: n :: more if n.toIntOption.exists(_ >= 0) =>
          walk(more, got.copy(unattendedTurns = n.toIntOption), folder, port)
        case "--context-tokens" :: n :: more if n.toIntOption.exists(RuntimeLimit.ContextTokens.accepts) =>
          walk(more, got.copy(contextTokens = n.toIntOption), folder, port)
        case "--list" :: more                                    => walk(more, got.copy(list = true), folder, port)
        case "--all" :: more                                     => walk(more, got.copy(all = true), folder, port)
        case "--resume" :: more                                  => walk(more, got.copy(resume = true), folder, port)
        case "--controller" :: more                              => walk(more, got.copy(controller = true), folder, port)
        case "--model" :: name :: more if !name.startsWith("--") =>
          walk(more, got.copy(model = Some(name)), folder, port)
        case "--strategy" :: name :: more if !name.startsWith("--") =>
          strategyNamed(name) match
            case Right(strategy) => walk(more, got.copy(strategy = Some(strategy)), folder, port)
            case Left(error)     => Left(s"$error\n$usage")
        case flag :: _ if flag.startsWith("--") => Left(s"The argument $flag is not right.\n$usage")
        case path :: more if folder.isEmpty     => walk(more, got, Some(at(path)), port)
        case path :: _                          => Left(s"Give one folder, not also $path.\n$usage")
    walk(args.toList, CliArgs(cwd.normalize(), defaultRoot(home), None), None)
