package dspy4s.harness.cli

import dspy4s.adapters.ChatAdapter
import dspy4s.core.contracts.{DspyError, RuntimeContext, RuntimeError}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.Secrets
import dspy4s.harness.guest.{JobStatus, StrategyName}
import dspy4s.harness.inspect.{Inspector, Served}
import dspy4s.harness.host.{
  Behind,
  CatalogRow,
  ClientCommands,
  Controller,
  ExchangeFile,
  Feed,
  HostError,
  LocalHost,
  ModelCatalog,
  ModelResolver,
  ProviderStore,
  SessionDefaults,
  SessionHandle,
  WorkEnv,
  WorkRuntime
}
import dspy4s.harness.kernel.{Command, EffectResult, Entry, GrantLifetime, GuardRule, Logged, ModelChoice, Position}
import dspy4s.harness.kernel.{ReleaseItem, RequestId, SessionId, SessionOutcome, SessionState, Source, TurnOutcome}
import dspy4s.harness.sandbox.{Backends, HostList}
import dspy4s.lm.contracts.{LanguageModel, LmMode, LmRequest, LmResponse}
import zio.blocks.schema.DynamicValue
import zio.blocks.schema.json.Json

import java.io.{BufferedReader, InputStreamReader, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.util.Try
import scala.util.control.NonFatal

/** The terminal client of a work session (CODE_HARNESS_DESIGN.md, 15, phase 7).
  *
  * `main` reads the arguments and the provider files of `~/.dspy4s/harness` (docs/code-harness/PROVIDERS.md), starts a
  * `LocalHost` with a `WorkRuntime`, and opens the session: a new one in the folder, or the session of `--session` with
  * its own configuration. It prints the id of the session, then runs `loop`. Each model call of a session goes to the
  * provider of the model of the session, with the URL, the key and the headers of its file at the time of the call
  * (`ModelResolver`). A key goes only to the URL of its provider, and the mask of the host hides each key and each
  * value of a header in each entry (5.6, PROVIDERS.md 8). A session with no model still opens, and each call fails with
  * the hint of `/model`. A session that another host has open gives an error and the exit code 1.
  *
  * The model of a new session is the default model of the settings, or the model of `--model NAME` (PROVIDERS.md, 6.4).
  * With no visible default, the session starts with no model, and the client says so (rule 10). The first start with no
  * folder `providers` imports the `.env` files of `~/.dspy4s/harness` once (section 9). The client reads no other
  * variable file. `DSPY_EXCHANGES` and `NO_COLOR` stay variables of the process, and a `keyEnv` or a `headersEnv` of a
  * provider names a variable of the process.
  *
  * The effort and the context of the model (CLI_SCREEN.md, 14.4): a new session gets the options of the entry of its
  * model (`ModelCatalog.startOptions`). The window and the levels of the model come from the cache of its provider, and
  * a daemon thread refreshes that cache when it has no entry for the model (`ModelDesk`). Each HTTP exchange with an
  * endpoint goes to the exchange file of the session (`ExchangeFile`), with the mask of the client, and
  * `DSPY_EXCHANGES=off` turns the file off. `--no-memory-calls` gives the host the limits `cli.limits`, with no summary
  * call of the memory tree, so a person can compare the cost of a session with and without the memory calls.
  * `--cell-wall-minutes` sets the wall limit of a cell in the same limits, and `--unattended-turns` the limit of the
  * turns with no person. `--script` runs the loop in the script mode, so a script or an agent can drive the session.
  * `--list` prints `listText` and starts no session. `--session` takes an id or the start of an id (`resolveSession`).
  *
  * A proposal for the review: the CLI runs on JDK 21. Its start time is a check of this phase, and an AOT cache on JDK
  * 25 comes later only if the start is too slow (choice 8).
  */
object Cli:

  def main(args: Array[String]): Unit =
    val home = Path.of(sys.props.getOrElse("user.home", "."))
    val cwd  = Path.of("").toAbsolutePath
    val code = CliArgs.parse(args.toVector, home, cwd) match
      case Left(usage) =>
        System.err.println(usage)
        2
      case Right(cli) if cli.inspect => inspect(cli.root, cli.port)
      case Right(cli) if cli.list    =>
        listText(cli, home, System.currentTimeMillis(), ZoneId.systemDefault()) match
          case Left(error) =>
            System.err.println(error)
            1
          case Right(text) =>
            println(text)
            0
      case Right(cli) if cli.resume =>
        pick(cli, home) match
          case Left(error) =>
            System.err.println(error)
            1
          case Right(None)     => 0
          case Right(Some(id)) => start(cli.copy(session = Some(id.value), resume = false, all = false), home)
      case Right(cli) => start(cli, home)
    System.out.flush()
    sys.exit(code)

  /** Reads the provider files of `home`, opens the session of `cli` and runs the loop, and gives the exit code. The
    * first start with no folder `providers` imports the `.env` files once (PROVIDERS.md, 9). A provider file that does
    * not read prints its problem, and the other files apply. A `--model` that names no enabled model gives the exit
    * code 2.
    */
  private def start(cli: CliArgs, home: Path): Int =
    val env      = sys.env
    val store    = ProviderStore.of(home)
    val secrets  = secretsOf(env)
    val resolver = ModelResolver(store, env)
    val models   = ModelDesk(store, resolver, env, secrets, ModelDesk.fetchModels(FactsTimeout))
    if !store.initialized then
      models.importEnv().fold(e => System.err.println(printable(e)), text => println(printable(text)))
    val (catalog, problems) = store.read()
    problems.foreach(problem => System.err.println(printable(problem)))
    secrets.add(resolver.secrets.toMap)
    startChoice(catalog, cli.model) match
      case Left(error) =>
        System.err.println(printable(error))
        2
      case Right(choice) =>
        if choice.model.isEmpty && cli.session.isEmpty then System.err.println(NoDefault)
        session(cli, home, env, secrets, models, resolver, choice, catalog.settings.session)

  /** The text of a start with no visible default model and no `--model` (rule 10). */
  private[cli] val NoDefault: String =
    "No default model is set, so a new session has no model. Type /model NAME to pick one, /models to see them, " +
      "and /models default NAME to set the default."

  /** The model of a new session (PROVIDERS.md, 6.4): the enabled model of `wanted` (`--model`), else the default model
    * of `catalog` when it is visible, else no model (rule 10). The options are the start options of its entry.
    */
  private[cli] def startChoice(catalog: ModelCatalog, wanted: Option[String]): Either[String, ModelChoice] =
    val pair = wanted.fold(Right(catalog.startModel))(name => catalog.findVisible(name).map(Some(_)))
    pair.map(_.fold(ModelChoice("", Map.empty)) { p =>
      p.choice(catalog.entry(p).fold(Map.empty[String, Json])(ModelCatalog.startOptions))
    })

  /** The picker of `--resume` (`Picker`) on the sessions of the root of `cli`, from the folder of `cli`, or from each
    * folder with `--all`. It gives the session that the person picked, or none.
    */
  private def pick(cli: CliArgs, home: Path): Either[String, Option[SessionId]] =
    listedOf(cli.root, home, System.currentTimeMillis(), ZoneId.systemDefault()).flatMap { (listed, _) =>
      if listed.isEmpty then Left("The root has no session. Type dspy4s-harness FOLDER to start a new session.")
      else
        val key = SessionList.folderKey(cli.scope.toString)
        // NO_COLOR with any value turns the colors off (no-color.org).
        Picker.run(listed, key, SessionList.place(key, home), cli.all, !sys.env.get("NO_COLOR").exists(_.nonEmpty))
    }

  /** The longest wait for a list of models (`ModelDesk.fetchModels`). */
  private val FactsTimeout = java.time.Duration.ofSeconds(5)

  /** Opens the session of `cli` with the variables `env`, the mask `secrets`, the provider files `models` and the model
    * `start` of a new session, runs the loop, and gives the exit code. A host that does not start and a session that
    * does not open print the error of the host in words (`HostError.words`), and give the exit code 1. With `--model`
    * and a session that opens again (`--session`, `--resume` or `--controller`), the client sends `/model NAME` to it.
    *
    * The console comes before the host. JLine reads the input while it makes the terminal (`EditorConsole.system`), so
    * a line that the person types after the start of the host stays. Also, the loop replays the journal from its first
    * entry, so it shows each entry that commits after the open, and each entry before it.
    */
  private def session(
      cli     : CliArgs,
      home    : Path,
      env     : Map[String, String],
      secrets : Secrets,
      models  : ModelDesk,
      resolver: ModelResolver,
      start   : ModelChoice,
      defaults: SessionDefaults
  ): Int =
    val limits    = cli.limitsUsing(defaults)
    val exchanges = defaults.exchangesEnabled(env)
    // The window and the levels of the model of the session come from the cache. With no cache entry, a daemon thread
    // reads the list of its provider, and the start does not wait for it (PROVIDERS.md, 6.4).
    models.refreshInBackground(start)
    // The model of the session that the client shows, for Tab after /reasoning.
    val shown   = AtomicReference[() => ModelChoice](() => start)
    val console = consoleOf(cli, secrets, env, () => models.facts(shown.get()()).choices, () => models.names)
    // A SIGTERM runs the shutdown hooks, so this hook gives the terminal its modes back. `close` runs only once.
    val hook = Thread(() => console.close())
    Try(Runtime.getRuntime.addShutdownHook(hook)): Unit
    try
      // Each activation puts the model of its session in its context (`SessionModel`), so this model only answers a
      // call outside a session.
      val outside = NoModel("a model call outside a session has no model")
      RuntimeEnvironment.withSettings(RuntimeContext(lm = Some(outside), adapter = Some(ChatAdapter()))) {
        given RuntimeContext = RuntimeEnvironment.current
        // The commands of the client that a cell runs with `command(line)` (`ModelCommands`). The loop gives the link
        // of `/inspect`, so the client sets them when its loop starts.
        val forCells = AtomicReference[ClientCommands](ClientCommands.none)
        // The opt-in is tied to the selected id, even if the client later opens more work sessions.
        lazy val workId = cli.session match
          case None         => Right(SessionId(UUID.randomUUID().toString))
          case Some(wanted) => LocalHost.journals(cli.root).left.map(_.words).flatMap(resolveSession(_, wanted))
        val work = WorkEnv(
          home,
          // Only a mode with `Network^`, the Open mode, reads the list: it gets the direct network (choice 23).
          HostList.internet,
          Backends.detect(),
          secrets,
          cli.root,
          DynamicValue.Record.empty,
          exchanges,
          // Each call goes to the commands that `forCells` holds at the time of the call. A lambda would give only
          // `run` to them, and the host would get the default `check`.
          client = new ClientCommands:
            def run(session: SessionId, line: String): Either[String, String]          = forCells.get.run(session, line)
            override def check(session: SessionId, line: String): Either[String, Unit] =
              forCells.get.check(session, line)
          ,
          models = Some(resolver),
          workInstructions = defaults.workPrompt,
          controllerInstructions = defaults.controllerPrompt,
          allowExchangeLog = ExchangeFile.enabled(env),
          hostExecSession = if cli.hostExec then workId.toOption else None
        )
        LocalHost.startWith(cli.root, peers => WorkRuntime.forHost(work, limits)(peers), secrets) match
          case Left(error) =>
            System.err.println(printable(s"The host did not start: ${error.words}"))
            1
          case Right(host) =>
            try
              val controller = Controller.config(home, start.model, limits, start.options).copy(model = start)
              val desk       = HostDesk(host, controller)
              val opened     =
                if cli.controller then desk.controller.left.map(e => s"The controller did not open: ${e.words}")
                else
                  val config = Option.when(cli.session.isEmpty)(WorkRuntime.config(
                    cli.scope,
                    start.model,
                    limits,
                    start.options,
                    defaults.mode,
                    defaults.workAccess,
                    newStrategy(cli, defaults)
                  ).copy(model = start))
                  // The journal files give the selected id, so a session with no catalog row still opens.
                  // A session whose owner is a session opens only with its owner (`openRefusal`).
                  for
                    id     <- workId
                    _      <- openRefusal(host.list.find(_.session == id)).toLeft(())
                    handle <- host.open(id, config).left.map(e => s"The session ${id.value} did not open: ${e.words}")
                  yield handle
              opened match
                case Left(error) =>
                  System.err.println(printable(error))
                  1
                case Right(handle) =>
                  // The id can come from the name of a file, so it goes through `printable` as each other text.
                  console.print(
                    s"The session ${visible(handle.id.value)} is open. Type a message, or /help for the commands."
                  )
                  if handle.state.config.hostExec then
                    console.print("Host execution is on for this session. Use /allow to approve a single host command.")
                  // `--model` with a session that opens again: the same change as `/model NAME`.
                  if cli.session.nonEmpty || cli.controller then
                    cli.model.foreach(name =>
                      console.print(wrapText(printable(switchTo(models, handle, name)), console.width))
                    )
                    // `--strategy` with a session that opens again: the same change as `/strategy NAME`.
                    cli.strategy.foreach(name =>
                      strategyTo(handle, name).foreach(text => console.print(wrapText(printable(text), console.width)))
                    )
                  val client                                 = ClientFacts(cli.root, endpointOf(resolver), exchanges, cli.port, cli.noInspect)
                  def register(registered: Registered): Unit =
                    shown.set(() => registered.shown().state.config.model)
                    val open = (id: SessionId) => host.open(id, None).left.map(_.words)
                    forCells.set(ModelCommands(
                      open,
                      models.facts,
                      client,
                      home.toString,
                      registered.inspect,
                      Some(models)
                    ))
                  val back = backOf(() => host.list, cli, home)
                  if loop(
                      handle,
                      console,
                      cli.script,
                      Some(desk),
                      home.toString,
                      models.facts,
                      client,
                      register,
                      back,
                      Some(models)
                    )
                  then 0
                  else 1
            finally
              // The person gets the terminal back first, because the close of the host can wait for the stop of jobs.
              console.close()
              host.close()
      }
    finally
      console.close()
      Try(Runtime.getRuntime.removeShutdownHook(hook)): Unit

  /** The URL of the provider of a model, or nothing when the files have no such provider. */
  private def endpointOf(resolver: ModelResolver)(choice: ModelChoice): String =
    val catalog = resolver.catalog
    catalog.pairOf(choice).toOption.flatMap(pair => catalog.providers.get(pair.provider)).fold("")(_.url)

  /** Runs `/model NAME` on `handle` with the provider files `models`, and gives the text for the person. */
  /** `/model` and `/model NAME` in the loop (docs/code-harness/PROVIDERS.md, 6.1). `/model` in the rich console shows
    * the picker of the enabled models (`ModelPicker`), and the plain console prints the text of `/model`. A new model
    * shows as the entry `ModelChanged` of the session, so a change prints only a refusal or a text of no change.
    */
  private def modelLine(
      models : ModelDesk,
      handle : SessionHandle,
      name   : Option[String],
      console: ClientConsole,
      print  : String => Unit
  ): Unit =
    val now                      = handle.state.config.model
    def change(to: String): Unit =
      models.switch(to, now) match
        case Left(error)                               => print(error)
        case Right(ModelSwitch(None, text, _))         => print(text)
        case Right(ModelSwitch(Some(choice), _, note)) => handle.run(Command.ChangeModel(choice)).fold(
            e => print(s"The session refused the command: ${e.words}"),
            _ => note.foreach(print)
          )
    name match
      case Some(to) => change(to)
      case None     =>
        val items  = models.pickItems(now)
        val picked =
          if items.isEmpty then None
          else console.onTerminal((terminal, color) => ModelPicker.run(terminal, color, items))
        picked match
          case None       => print(models.modelText(now))
          case Some(None) => print(if now.model.isEmpty then "The session still has no model."
            else s"The session keeps ${now.fullName}.")
          case Some(Some(chosen)) => change(chosen.fullName)

  /** The context strategy of a new session (CODE_HARNESS_CONTEXT.md, 8.1, rule 9): the strategy of `--strategy`, else
    * the strategy of the settings.
    */
  private[cli] def newStrategy(cli: CliArgs, defaults: SessionDefaults): StrategyName =
    cli.strategy.getOrElse(defaults.workStrategy)

  /** `--strategy NAME` with a session that opens again (rule 9): the same change as `/strategy NAME`. The entry
    * `StrategyChanged` shows the change, so this gives a text only for the strategy of the session or a refusal.
    */
  private[cli] def strategyTo(handle: SessionHandle, name: StrategyName): Option[String] =
    noChange(Line.Strategy(Some(name.toString)), handle.state).orElse(
      handle.run(Command.ChangeStrategy(name)).left.toOption.map(e => s"The session refused the command: ${e.words}")
    )

  private[cli] def switchTo(models: ModelDesk, handle: SessionHandle, name: String): String =
    models.switch(name, handle.state.config.model) match
      case Left(error)                                  => error
      case Right(ModelSwitch(None, text, _))            => text
      case Right(ModelSwitch(Some(choice), text, note)) => handle.run(Command.ChangeModel(choice)).fold(
          e => s"The session refused the command: ${e.words}",
          _ => (text +: note.toVector).mkString(" ")
        )

  /** Saves the model's default after the session accepts the effort. A repeat can save the default after a write
    * failure, even when the session already uses the level.
    */
  private def reasoningTo(
      handle: SessionHandle,
      level : String,
      facts : ModelChoice => ModelFacts,
      models: Option[ModelDesk]
  ): Option[String] =
    val state   = handle.state
    val model   = state.config.model
    val applied = effortChoice(model, level, facts(model).choices).flatMap { choice =>
      if choice == model && !state.closed then Right(())
      else
        handle.run(Command.ChangeModel(choice)).map(_ => ()).left.map(e =>
          s"The session refused the command: ${e.words}"
        )
    }
    applied match
      case Left(error) => Some(error)
      case Right(_)    => models match
          case None       => noChange(Line.Effort(Some(level)), state)
          case Some(desk) => Some(desk.saveDefaultEffort(model, level).fold(
              error => s"Could not save the default reasoning effort. $error",
              pair => s"The default reasoning effort for ${pair.fullName} is $level."
            ))

  /** The console of the client: the line editor at a terminal, with its history at `<root>/history`. Plain streams in
    * the script mode, and for a pipe.
    */
  private def consoleOf(
      cli    : CliArgs,
      secrets: Secrets,
      env    : Map[String, String],
      levels : () => Vector[String],
      names  : () => Vector[String]
  ): ClientConsole =
    // NO_COLOR with any value turns the colors off (no-color.org).
    val color  = !env.get("NO_COLOR").exists(_.nonEmpty)
    val editor =
      if cli.script then None
      else EditorConsole.system(cli.root.resolve("history"), secrets.maskText, color, levels, names)
    editor.getOrElse(PlainConsole(BufferedReader(InputStreamReader(System.in, UTF_8)), System.out))

  /** The way back to the session `shown` at the end of a client with the arguments `cli` and the home folder `home`
    * (`Back`). `rows` gives the rows of the catalog of the host at that time, with the owner of the session.
    */
  private[cli] def backOf(rows: () => Vector[CatalogRow], cli: CliArgs, home: Path)(shown: SessionHandle)
      : Option[String] =
    val owner = rows().find(_.session == shown.id).map(_.owner)
    Some(Back.text(Back.of(shown.id, owner, shown.state.closed), cli, home))

  /** The sessions of the host at `root` for a list (`SessionList.of`) at the time `now`, with the name and the reason
    * of each file of the folder of the journals that is not a journal. `LocalHost.sessions` rebuilds the catalog as the
    * start of a host does, so a journal with no row is in the list too. It starts no session, and a root with no folder
    * of journals gets no file. An error of the host gives its words (`HostError.words`).
    */
  def listedOf(root: Path, home: Path, now: Long, zone: ZoneId)
      : Either[String, (Vector[Listed], Vector[(String, String)])] =
    LocalHost.sessions(root).left.map(_.words).map { rebuilt =>
      val failed = rebuilt.failed.map((file, reason) => (file.getFileName.toString, reason))
      // A file that does not decode still has an id, so a short id stays unique among the files too.
      val broken = failed.map(_._1.stripSuffix(".db")).filter(SessionId.valid).map(SessionId(_))
      (SessionList.of(rebuilt.rows, broken, home, now, zone), failed)
    }

  /** The text of `--list` for `cli` at the time `now` (10.2, the request of 2026-12-03): the sessions of the folder of
    * `cli`, or each session with `--all` (`SessionList.text`). The hints name `--root` when the root is not the default
    * root.
    */
  def listText(cli: CliArgs, home: Path, now: Long, zone: ZoneId): Either[String, String] =
    listedOf(cli.root, home, now, zone).map { (listed, failed) =>
      val scope =
        if cli.all then ListScope.All
        else
          val key = SessionList.folderKey(cli.scope.toString)
          ListScope.Folder(key, SessionList.place(key, home))
      SessionList.text(listed, scope, failed, Back.shell(Back.Launcher +: cli.rootArgs(home)))
    }

  /** The mask of the client: each secret-like variable of the process (5.6), with the rules of `Secrets.known`. A short
    * value, as the placeholder key `unused`, is not a known value, so the mask never changes a word of a cell. The
    * client adds the key and the value of each header of each provider (`ModelResolver.secrets`).
    */
  private[cli] def secretsOf(process: Map[String, String]): Secrets = Secrets.known(process, Map.empty)

  /** Serves the inspector of `root` on `port` until the process ends (docs/code-harness/OBSERVABILITY.md, 5.1). The
    * server runs on its own threads, so this thread only waits, and Ctrl-C ends the process.
    */
  private def inspect(root: Path, port: Int): Int =
    Inspector.start(root, port) match
      case Left(error) =>
        System.err.println(error)
        1
      case Right(inspector) =>
        Try(Runtime.getRuntime.addShutdownHook(Thread(() => inspector.close()))): Unit
        println(s"The inspector of $root runs at ${inspector.url} . Ctrl-C ends it.")
        Try(Thread.currentThread().join()): Unit
        0

  /** The loop of the client on plain streams: `loop` with a `PlainConsole` of `in` and `out`, and the way back `back`.
    */
  def loop(
      handle: SessionHandle,
      in    : BufferedReader,
      out   : PrintStream,
      script: Boolean                         = false,
      desk  : Option[Desk]                    = None,
      back  : SessionHandle => Option[String] = _ => None
  ): Boolean =
    loop(
      handle,
      PlainConsole(in, out),
      script,
      desk,
      "",
      _ => ModelFacts.unknown,
      ClientFacts.unknown,
      _ => (),
      back,
      None
    )

  /** The loop of the client with no desk: one session, as in phase 7. */
  def loop(handle: SessionHandle, console: ClientConsole, script: Boolean): Boolean =
    loop(handle, console, script, None, "")

  /** The loop of the client with `desk`, and with no home folder for the footer of a rich console. */
  def loop(handle: SessionHandle, console: ClientConsole, script: Boolean, desk: Option[Desk]): Boolean =
    loop(handle, console, script, desk, "")

  /** The loop of the client with `desk` and the home folder `home`, and with no facts of the model and no way back. */
  def loop(handle: SessionHandle, console: ClientConsole, script: Boolean, desk: Option[Desk], home: String): Boolean =
    loop(handle, console, script, desk, home, _ => ModelFacts.unknown, ClientFacts.unknown, _ => (), _ => None, None)

  /** The loop of the client: a thread prints `entryText` of each entry of the feed of `handle`, and another thread
    * reads the lines of `console` and runs the commands of `commandsFor`.
    *
    *   - At its start, the client replays the journal of `handle` from its first entry, so the person sees the earlier
    *     conversation of the session (the report of 2026-12-03). In a replay, a message of the person prints as the
    *     line that the person typed: the prompt mark, then the text (`Screen.typed`). In the live feed, the terminal
    *     already shows that line, so the client prints no copy of it.
    *   - Ctrl-C on an empty line during a turn is `/stop`. With no open turn, it prints a hint and sends nothing. A
    *     Ctrl-C while no read waits does the same (`ClientConsole.onInterrupt`).
    *   - Each text goes through `printable` before it reaches the console, so no text sends a control character.
    *   - `/help` prints `helpText`.
    *   - `/inspect` and `/inspect on` start the inspector and save the choice for the next client of this root. The
    *     client prints the link to its session. `/inspect off` and `--no-inspect` clear the saved choice. The end of
    *     the loop stops the inspector that this client started.
    *   - A message, `/stop` and `/stopall` go through `send`. `/close`, `/allow` and `/stopjob` go through `run`, so
    *     the person sees a refusal, for example `Close` during a turn.
    *   - `/jobs`, `/status` and `/config` print `jobsText`, `statusText` and `configText`, with the facts `client` of
    *     the client, and `/reasoning-display` sets the view of the reasoning of the next steps. They change nothing in
    *     the session. `/allow N` grants the call that the entry N asked for.
    *   - `/reasoning` prints `effortText`, and `/reasoning LEVEL` goes through `run` with the levels of `facts`, the
    *     facts of the model. After the change, it saves the level as the model's default for new sessions. The footer
    *     and `/status` show the effort, and the context with the window of `facts`.
    *   - After a turn that ends `Aborted`, the client prints `stopNotice`: each job of that turn that still runs, and
    *     how to stop it (10.3).
    *   - After a message whose sender is not the person, the client prints `heldText` when the message waits for the
    *     person (8.7): the session ran its limit of turns in a row with no message of the person. The notice comes from
    *     the state of now, so it shows only after a message that came after the last turn: no turn read that message.
    *     It shows once for each wait, in a replay and in the live feed, also when more messages come. `/status` shows
    *     it each time.
    *   - A console with the screen of CLI_SCREEN.md (`ClientConsole.rich`) gets the rows of `Screen.after` for each
    *     entry, in place of `entryText`, and it reads the live block (`Screen.live`) and the footer (`Screen.footer`)
    *     of the session that the client shows. Ctrl-O switches the detail of a cell, and `/show ID` prints a cell or a
    *     call of that session in full. `home` is the home folder, which the footer shows as `~`. A plain console keeps
    *     the lines of `entryText`.
    *   - An error of `commandsFor` and a refused command print one line, and the loop goes on. A refused command prints
    *     the error of the host in words (`HostError.words`), for example `The session refused the command: a turn is
    *     open`.
    *   - After `Behind`, the client reads the journal after its last `seq`, so it shows each entry once.
    *   - With no desk, it ends at `/quit`, at the end of the input, or when the feed ends, for example after `Close` or
    *     a failed write. It gives false only when the feed ended and the session did not close, as after a failed
    *     write.
    *   - With a desk, only `/quit` and the end of the input end it. The end of the feed of the session that the client
    *     shows does not end it. When that session ends in another way than a `/close` of this client, for example after
    *     a failed write, the client prints one line that names `/controller` and `/open ID`. Then it waits for the next
    *     line.
    *   - In the script mode (`script`), each line waits until the session has no open turn, and each command goes
    *     through `run`, so the commands commit in the order of the lines. The end of the input also waits for the open
    *     turn. So `printf 'm1\nm2\n' | cli --script` gives two turns, and the second message starts the second turn. A
    *     line waits also for a turn that started before it, for example after a reopen or a job message. `/quit` and
    *     `/stop` wait too, so a person stops a script with the end of the process.
    *   - With a desk (8.7), `/sessions` prints each session of the host in a group of its folder, one line for each
    *     session (`SessionList.deskText`), `/open ID` shows the session `ID`, `/reopen ID` opens an ended session again
    *     and shows it, and `/controller` shows the controller: the client then subscribes to the feed of that session,
    *     replays the entries of its last turn, prints its new entries, and sends the commands to it. As with
    *     `--session`, `ID` can be the start of an id that only one session of the host has (`resolveSession`).
    *     `/close OUTCOME` prints the release plan, asks the person to confirm each irreversible item with a line `yes`,
    *     and runs the release through the desk. After a release that ran, the client shows the controller. With no
    *     desk, these lines print that the client has one session, and `/close OUTCOME` sends `Close` with no release.
    *     After a release that ran, the client prints the `/reopen` line of the session that ended.
    *   - At its end, the client prints `back` of the session that it shows as its last line: the way back to that
    *     session (`Back`, the request of 2026-12-03).
    */
  def loop(
      handle  : SessionHandle,
      console : ClientConsole,
      script  : Boolean,
      desk    : Option[Desk],
      home    : String,
      facts   : ModelChoice => ModelFacts,
      client  : ClientFacts,
      register: Registered => Unit,
      back    : SessionHandle => Option[String],
      models  : Option[ModelDesk]
  ): Boolean =
    val done  = CountDownLatch(1)
    val rich  = console.rich
    val start = if rich then ReasoningView.Line else ReasoningView.Short
    val look  = AtomicReference(Look(Detail.Compact, start, console.glyphs))
    // The look with the width of the console now, so the rows of the Markdown of the model wrap at the width of the
    // terminal at the time of their print (CLI_SCREEN.md, 15).
    def lookNow(): Look = look.get.copy(width = console.width)
    // A text breaks at spaces at the width of the console, so the terminal does not break it inside a word.
    def print(text: String): Unit = console.print(wrapText(printable(text), console.width))
    // True while the reader runs a desk line. A release ends the session that the client shows, and then the client
    // shows the controller, so the printer prints no end notice for that session.
    val atDesk = AtomicBoolean(false)
    // The first view replays the journal from its first entry, so the person sees the conversation of a session with a
    // past (the report of 2026-12-03). An entry that commits during the replay is in the feed or in the read of the
    // replay, and `Shown` shows it once (10.2: a client misses nothing).
    val view = View(handle, -1L, () => lookNow(), print, Option.when(rich)(console.printRows))
    if rich then
      console.watch(
        () =>
          Screen.live(
            view.screen,
            view.handle.state,
            System.currentTimeMillis(),
            lookNow(),
            view.handle.activity,
            view.handle.draft
          ),
        width =>
          val h = view.handle
          val f = facts(h.state.config.model)
          Some(Screen.footer(h.state, h.memoryUse, runningJobs(h), home, console.glyphs, h.contextUse, f, width))
      )
      console.onDetail(() =>
        look.updateAndGet(l => l.copy(detail = if l.detail == Detail.Full then Detail.Compact else Detail.Full)): Unit
      )
    // With a desk, the end of the feed does not end the loop. The printer prints the end notice once, and it waits
    // until the reader shows another session or the loop ends.
    val printer = Thread.ofPlatform().daemon(true).name("harness-cli-printer").start { () =>
      while done.getCount > 0 && (desk.nonEmpty || !view.ended) do
        if !view.ended then view.poll(200)
        else
          if desk.nonEmpty && !atDesk.get then view.endOnce().foreach(id => print(endedText(id)))
          done.await(200, TimeUnit.MILLISECONDS): Unit
      done.countDown()
    }
    val inspector = ClientInspector(client.root, client.inspectPort)
    // The script mode: the reader waits until the session has no open turn, until its feed ends, or until the loop
    // ends.
    def idle(): Unit =
      while !view.ended && view.handle.state.position != Position.NoTurn && !done.await(50, TimeUnit.MILLISECONDS) do ()
    // The rule of the entry `seq` of the session that the client shows, when that entry asked for an approval (5.5).
    def asked(seq: Long): Option[GuardRule] =
      view.handle.read(seq - 1).headOption.filter(_.seq == seq).collect {
        case Logged(_, _, Entry.EffectDone(_, EffectResult.NeedsApproval(rule))) => rule
      }
    // One line of the person, or the `Stop` of a Ctrl-C, for the session that the client shows. `Quit` ends the loop.
    def act(parsed: Line): Unit =
      val current                                      = view.handle
      def factsNow(): ModelFacts                       = facts(current.state.config.model)
      def runLine(line: Line, now: SessionState): Unit =
        // Wait for the commit of these commands so the person sees any refusal.
        val waits = script ||
          (line match
            case Line.Close(_, _) | Line.Allow(_, _) | Line.StopJob(_) | Line.Goal(_) | Line.Strategy(_) => true
            case _                                                                                       => false)
        noChange(line, now) match
          case Some(text) => print(text)
          case None       => commandsFor(line, now, RequestId(UUID.randomUUID().toString), asked, factsNow().choices) match
              case Left(error)     => print(error)
              case Right(commands) => commands.foreach { command =>
                  val result = if waits then current.run(command).map(_ => ()) else current.send(command)
                  result.left.foreach(error => print(s"The session refused the command: ${error.words}"))
                }
      parsed match
        case Line.Quit          => done.countDown()
        case Line.Wait(seconds) => done.await(seconds.toLong, TimeUnit.SECONDS): Unit
        case Line.Jobs          => print(jobsText(current.state, jobStarts(current.read(-1)), current.jobStatus))
        case Line.Status        =>
          val now = current.state
          print(statusText(
            current.id,
            now,
            current.jobStatus,
            pendingCalls(now, current.read(now.lastTurn)),
            current.contextUse,
            factsNow()
          ))
        case Line.Config              => print(configText(current.id, current.state, client, factsNow(), home))
        case Line.Help                => print(helpText)
        case Line.Inspect(on)         => print(inspector.setEnabled(current.id, on))
        case Line.Effort(None)        => print(effortText(current.state, factsNow().choices))
        case Line.Effort(Some(level)) => reasoningTo(current, level, facts, models).foreach(print)
        case Line.Goal(GoalLine.Show) => print(loopText(current.state))
        case Line.Strategy(None)      => print(strategyText(current.state))
        // The model and the provider files (docs/code-harness/PROVIDERS.md, 6).
        case Line.Model(name)     => models.fold(print(NoFiles))(modelLine(_, current, name, console, print))
        case Line.Models(line)    => print(models.toRight(NoFiles).flatMap(_.models(line)).merge)
        case Line.Providers(line) =>
          print(models.toRight(NoFiles).flatMap(_.providers(line, Answers.of(console, print))).merge)
        case _ if deskLine(parsed, desk.nonEmpty) =>
          atDesk.set(true)
          try
            val next = deskStep(desk, parsed, current, console, home, print)
            if next ne current then view.show(next)
          finally atDesk.set(false)
        case Line.Reasoning(Some(next)) =>
          look.updateAndGet(_.copy(reasoning = next)): Unit
          print(s"The client now shows ${reasoningWords(next)} of each step.")
        case Line.Reasoning(None) => print(
            s"The client shows ${reasoningWords(look.get.reasoning)} of each step. " +
              "/reasoning-display off|line|short|full changes it."
          )
        case Line.Show(id) => Screen.show(Screen.of(current.read(-1)), id, lookNow()) match
            case Left(error) => print(error)
            case Right(rows) => console.printRows(rows)
        case Line.Allow(GrantLifetime.Once, None) if !script =>
          val now = current.state
          if needsApprovalChoice(now) then
            val calls = now.pendingNumbers.iterator.map((rule, number) => number -> rule).toVector.sortBy(_._1)
            // The picker fits each row to the terminal. Keep the full command and directory in the transcript.
            print(calls.map((number, rule) => s"$number. ${callText(rule)}").mkString("\n"))
            console.onTerminal((terminal, color) => ApprovalPicker.run(terminal, color, calls)) match
              case Some(Some((number, rule))) =>
                val latest = current.state
                if latest.pendingNumbers.get(rule).contains(number) then
                  runLine(Line.Allow(GrantLifetime.Once, Some(number)), latest)
                else print(s"The call $number does not wait any more. /status lists the pending calls.")
              case Some(None) => ()
              case None       => runLine(parsed, now)
          else runLine(parsed, now)
        case _ => runLine(parsed, current.state)
    def line(text: String): Unit =
      if script then idle()
      act(parseLine(text))
    // Ctrl-C: `/stop` during a turn or a goal loop (8.5), and a hint with no open turn and no loop.
    def interrupt(): Unit =
      val now = view.handle.state
      if now.position == Position.NoTurn && now.loop.isEmpty then
        print("No turn is open. /quit ends the client, and the session stays open.")
      else act(Line.Stop)
    console.onInterrupt(() => interrupt())
    try
      inspector.atStartup(view.handle.id, client.noInspect).foreach(print)
      register(Registered(inspector.setEnabled, () => view.handle))
      // The reader can wait for a line with no end, so it is a daemon thread, and the loop does not wait for it.
      Thread.ofPlatform().daemon(true).name("harness-cli-reader").start { () =>
        try
          var typed = console.read()
          while typed != Typed.End && done.getCount > 0 do
            typed match
              case Typed.Text(text) => line(text)
              case _                => interrupt()
            if done.getCount > 0 then typed = console.read()
          // The turn of the last line of a script ends before the loop.
          if script then idle()
        catch case NonFatal(e) => Try(print(s"The input of the client failed: $e")): Unit
        finally done.countDown()
      }: Unit
      done.await()
      printer.join(1_000)
    finally inspector.close()
    view.drain()
    val failed = view.ended && !view.handle.state.closed
    view.close()
    if failed then print("The session stopped: its host can write no more. The journal keeps each committed entry.")
    back(view.handle).foreach(print)
    !failed

  /** The text of `/inspect` for the inspector `served` and the page of `session`. `wanted` is the port that the client
    * tried first, and the text says when that port was taken (docs/code-harness/OBSERVABILITY.md, 5.6).
    */
  private[cli] def inspectText(served: Served, session: SessionId, wanted: Int): String =
    val link = served.link(session)
    if !served.owned then
      s"The inspector of another client of this root runs at $link . It stops when that client ends."
    else if wanted != 0 && served.port != wanted then
      s"The port $wanted is taken, so the inspector runs at $link . It stops when this client ends."
    else s"The inspector runs at $link . It stops when this client ends."

  /** True for a line that goes through the desk (8.7): `/sessions`, `/open`, `/reopen` and `/controller`, and `/close`
    * when the client has a desk.
    */
  private def deskLine(line: Line, desk: Boolean): Boolean =
    line match
      case Line.Sessions | Line.Open(_) | Line.Reopen(_) | Line.Controller => true
      case Line.Close(_, _)                                                => desk
      case _                                                               => false

  /** Runs a desk line of the loop (8.7), and gives the session that the client shows after it. The confirmation of an
    * irreversible item of a release is the next line of `console`. A release ends the session, so after a release that
    * ran, it gives the controller. A `/close` of the controller prints that the controller never ends. A session that
    * does not open prints the error of the host in words (`HostError.words`). `/sessions` prints `SessionList.deskText`
    * of the rows of the desk, with `~` for the home folder `home`. `/open` and `/reopen` find the id among the rows of
    * the desk, as `--session` finds it among the journal files (`resolveSession`). An id that no row has, and a start
    * of more than one id, print the error, and no session opens.
    */
  private def deskStep(
      desk   : Option[Desk],
      line   : Line,
      handle : SessionHandle,
      console: ClientConsole,
      home   : String,
      print  : String => Unit
  ): SessionHandle =
    def shown(opened: Either[HostError, SessionHandle], id: SessionId): SessionHandle =
      opened match
        case Right(next) =>
          print(s"The client shows the session ${next.id.value}.")
          next
        case Left(HostError.Ended) =>
          print(s"The session ${id.value} has ended. Type /reopen ${id.value} to open it again.")
          handle
        case Left(error) =>
          print(s"The session ${id.value} did not open: ${error.words}")
          handle
    // The full id of `/open` or `/reopen` among the rows, and then `open` of that id.
    def resolved(rows: Vector[CatalogRow], wanted: SessionId)(open: SessionId => Either[HostError, SessionHandle])
        : SessionHandle =
      resolveSession(rows.map(_.session), wanted.value, "/sessions lists them.") match
        case Right(id)   => shown(open(id), id)
        case Left(error) =>
          print(error)
          handle
    desk match
      case None =>
        print("This client shows one session. Start the client with --controller to reach the other sessions.")
        handle
      case Some(d) => line match
          case Line.Sessions =>
            val listed =
              SessionList.of(d.rows, Vector.empty, Path.of(home), System.currentTimeMillis(), ZoneId.systemDefault())
            print(SessionList.deskText(listed))
            handle
          case Line.Open(id)               => resolved(d.rows, id)(d.open)
          case Line.Reopen(id)             => resolved(d.rows, id)(d.reopen)
          case Line.Controller             => shown(d.controller, Controller.id)
          case Line.Close(outcome, reason) =>
            if release(d, handle, outcome, reason, console, print) then
              print(s"To go back to the session ${handle.id.value}, type /reopen ${handle.id.value}.")
              shown(d.controller, Controller.id)
            else handle
          case _ => handle

  /** `/close OUTCOME` with a desk (8.7): the plan, a question for each irreversible item, the release, and its steps.
    * It gives true when the release ran, so the session ended. A plan or a release that fails prints the error of the
    * host in words (`HostError.words`).
    */
  private def release(
      desk   : Desk,
      handle : SessionHandle,
      outcome: SessionOutcome,
      reason : String,
      console: ClientConsole,
      print  : String => Unit
  ): Boolean =
    if handle.id == Controller.id then
      print("The controller never ends. Type /open ID to close a work session.")
      false
    else
      desk.planOf(handle.id, outcome) match
        case Left(error) =>
          print(s"The session has no release plan: ${error.words}")
          false
        case Right((state, plan)) =>
          print(s"The release plan of the session ${handle.id.value}:")
          print(planText(state, plan))
          val confirm = (item: ReleaseItem) =>
            print(s"The step \"${itemText(item)}\" cannot be undone. Type yes to run it.")
            console.read() match
              case Typed.Text(text) => text.trim == "yes"
              case _                => false
          desk.release(handle.id, outcome, reason, confirm) match
            case Left(error) =>
              print(s"The release did not run: ${error.words}")
              false
            case Right(steps) =>
              steps.foreach(step => print(stepText(step)))
              true

  /** The end notice of the session `id` with a desk: the session ended, and the commands that show another session. */
  private def endedText(id: SessionId): String =
    s"The session ${id.value} ended. Type /controller or /open ID to show another session."

/** The session that a client shows (8.7): its handle, its feed, the last `seq` that the client showed, and the
  * `TurnStarted` of the last turn that the client saw, for the stop notice. The first session replays the entries of
  * its journal after the `seq` `start`. `show` changes the session, and it replays the entries of the last turn of the
  * new one. `look` gives the view of the reasoning of each step, and the detail and the glyphs of a rich console. With
  * `rows`, the console is rich: each session keeps its `Screen`, and the rows of `Screen.after` go to `rows` in place
  * of `entryText`.
  *
  * The entries that are in the journal before the start of a view are its replay, and the later entries are its live
  * feed. A replay and the live feed print each entry in the same way, apart from a message of the person. In a replay,
  * that message prints as the line that the person typed (`Screen.typed`). In the live feed, the terminal already shows
  * that line, so the view prints no copy of it (the report of 2026-12-03).
  */
private final class View(
    first: SessionHandle,
    start: Long,
    look : () => Look,
    print: String => Unit,
    rows : Option[Vector[Row] => Unit]
):
  private var current: Watched = opened(first, start)
  // True after `endOnce` gave the id of `current`.
  private var told = false

  def handle: SessionHandle = synchronized(current.handle)

  def ended: Boolean = synchronized(current.feed.ended)

  /** The screen of the session that the client shows. */
  def screen: Screen = synchronized(current.screen.get)

  /** The id of the session that the client shows, after the end of its feed. It gives the id once for each session. */
  def endOnce(): Option[SessionId] =
    synchronized {
      val untold = current.feed.ended && !told
      if untold then told = true
      Option.when(untold)(current.handle.id)
    }

  /** One poll of the feed of the session that the client shows. */
  def poll(waitMillis: Long): Unit =
    val now = synchronized(current)
    now.feed.poll(waitMillis).foreach(take(now, _))

  /** The entries that are in the feed now. */
  def drain(): Unit =
    val now = synchronized(current)
    Iterator.continually(now.feed.poll()).takeWhile(_.isDefined).flatten.foreach(take(now, _))

  /** The client shows `next` from now on. It replays the entries of the last turn of `next`. */
  def show(next: SessionHandle): Unit =
    synchronized {
      current.feed.close()
      // The entries of the last turn: its message comes just before its `TurnStarted`.
      current = opened(next, next.state.lastTurn - 2)
      told = false
    }

  def close(): Unit = synchronized(current.feed.close())

  /** The view of `h` after the `seq` `from`. The state before the feed gives the turn of the stop notice, and the end
    * of the replay: its last `seq` is the last entry of the journal before the start of the view.
    */
  private def opened(h: SessionHandle, from: Long): Watched =
    val before = h.state
    val turn   = AtomicLong(before.lastTurn)
    // A rich console starts the screen from the journal up to `from`, so the next entries continue the turn. A replay
    // from the first entry starts from the empty screen, with no read of the journal.
    val screen = AtomicReference(
      if rows.isDefined && from >= 0 then Screen.of(h.read(-1).filter(_.seq <= from)) else Screen.empty
    )
    // No `lastTurn` is below -1, so `Long.MinValue` marks a view with no notice of a message that waits.
    // A replay from the first entry gets the model of the first `Activated`. A view of the last turn starts from the
    // model of now, so a change in that turn shows the words of the options.
    val model = AtomicReference(Option.when(from >= 0)(before.config.model))
    val now   =
      Watched(h, h.subscribe(1024), Shown(from), turn, screen, AtomicLong(Long.MinValue), before.nextSeq - 1, model)
    h.read(from).foreach(logged => take(now, Right(logged)))
    now

  // An entry of the feed, or the entries of the journal after the last one shown after `Behind`.
  private def take(now: Watched, item: Either[Behind, Logged]): Unit =
    item match
      case Right(logged) => printEntry(now, logged)
      case Left(_)       => now.handle.read(now.shown.last).foreach(printEntry(now, _))

  // An entry that the client did not show yet, the stop notice after a turn that a stop ended, and the notice of a
  // message of another sender that waits for the person (8.7). The notice comes from the state of now, and not from
  // the state at the entry. So it shows only for a message after the last turn of now, which no turn read. A wait
  // ends at the next turn, so the `lastTurn` of a notice marks its wait, and each wait gets one notice. A replay of
  // `opened` and the live feed share this mark.
  private def printEntry(now: Watched, logged: Logged): Unit =
    now.shown.next(logged).foreach { fresh =>
      val shown = look()
      // A message of the person in the replay prints as the line that the person typed. In the live feed, the terminal
      // already shows that line.
      val typed = fresh.entry match
        case Entry.Input(_, text, _, Source.User) if fresh.seq <= now.replayed => Screen.typed(text, shown.glyphs)
        case _                                                                 => Vector.empty
      // A new model of the session names the new pair, so the view keeps the model of the session (PROVIDERS.md, 10,
      // item 8). An entry of a model change gives no other row.
      val changed = fresh.entry match
        case Entry.Activated(_, config) =>
          now.model.set(Some(config.model))
          None
        case Entry.ModelChanged(model) => Some(changedText(now.model.getAndSet(Some(model)), model))
        case _                         => None
      rows match
        case Some(printRows) =>
          val (next, out) = Screen.after(now.screen.get, fresh, shown)
          now.screen.set(next)
          val output = changed.fold(out)(text =>
            out.dropRight(1) :+
              Row.of(s"  ${shown.glyphs.arrow} ${printable(text)}", Tone.Dim)
          )
          val inputRows = if typed.isEmpty then typed else Row.of("") +: typed
          printRows(inputRows ++ output)
        case None =>
          if typed.nonEmpty then print(typed.map(_.plain).mkString("\n"))
          changed.fold(entryText(fresh, shown.reasoning))(Some(_)).foreach(print)
      fresh.entry match
        case Entry.TurnStarted                    => now.turn.set(fresh.seq)
        case Entry.TurnEnded(TurnOutcome.Aborted) =>
          val h      = now.handle
          val status = h.jobStatus
          // The notice names only a job that runs. So a replay of many stopped turns reads the journal for a notice
          // only when a job runs.
          if status.valuesIterator.contains(JobStatus.Running) then
            stopNotice(h.state, now.turn.get, jobStarts(h.read(now.turn.get)), status).foreach(print)
        case Entry.Input(_, _, _, from) if from != Source.User =>
          val state = now.handle.state
          heldText(state)
            .filter(_ => fresh.seq > state.lastTurn && now.noticed.getAndSet(state.lastTurn) != state.lastTurn)
            .foreach(print)
        case _ => ()
    }

/** One session of a `View`: its handle, its feed, what the client showed, the turn of a stop notice, its screen, the
  * `lastTurn` of the last notice of a message that waits (`noticed`), so each wait gets one notice, the last `seq` of
  * the replay (`replayed`), and the model of the session after the last entry that the view showed (`model`). An entry
  * up to `replayed` was in the journal before the start of the view.
  */
private final case class Watched(
    handle  : SessionHandle,
    feed    : Feed,
    shown   : Shown,
    turn    : AtomicLong,
    screen  : AtomicReference[Screen],
    noticed : AtomicLong,
    replayed: Long,
    model   : AtomicReference[Option[ModelChoice]]
)

/** The jobs of `handle` that run now, for the footer. */
private def runningJobs(handle: SessionHandle): Int =
  handle.jobStatus.values.count {
    case JobStatus.Running => true
    case _                 => false
  }

/** The words of a view of the reasoning, for the answer to `/reasoning-display`. */
private def reasoningWords(view: ReasoningView): String =
  view match
    case ReasoningView.Off   => "no reasoning"
    case ReasoningView.Line  => "one line with the size of the reasoning"
    case ReasoningView.Short => "the start of the reasoning"
    case ReasoningView.Full  => "all the reasoning"

/** The last `seq` that a client showed, so it shows each entry once. */
private final class Shown(start: Long):
  @volatile private var seen = start

  def last: Long = seen

  /** The entry when it is newer than the last one, and it becomes the last one. */
  def next(logged: Logged): Option[Logged] =
    synchronized {
      if logged.seq > seen then
        seen = logged.seq
        Some(logged)
      else None
    }

/** The inspector action for a session and the session that the client currently shows. */
final case class Registered(inspect: (SessionId, Boolean) => String, shown: () => SessionHandle)

/** The text of a line of the models in a client with no provider files, as in the laws. */
private val NoFiles: String = "This client has no provider files."

/** A model for a call outside a session: each call fails with `reason`. */
private final class NoModel(reason: String) extends LanguageModel:
  override val id: String                                                                    = "none"
  override val mode: LmMode                                                                  = LmMode.Chat
  override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
    Left(RuntimeError("cli", reason))
