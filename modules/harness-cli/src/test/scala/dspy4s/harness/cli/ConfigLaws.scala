package dspy4s.harness.cli

import dspy4s.harness.HarnessLimits
import dspy4s.harness.host.{Controller, WorkRuntime}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

import java.nio.file.Path

/** The laws of `/config` and of the grants of `/status`: a person sees each setting that acts on the session and on its
  * turns (CODE_HARNESS_DESIGN.md, 5.5, 10.6).
  */
class ConfigLaws extends munit.FunSuite:

  private val start = GuardRule("start", ArgMatch.Exact(Json.Object(Chunk(("goal", Json.String("Count the lines."))))))

  private val facts = HostFacts(
    Limits(
      cellMillis = 30_000L,
      cellWallMillis = Some(900_000L),
      callsPerCell = 10_000,
      cellsPerRepl = 300,
      commandSeconds = 600,
      observationChars = 4_000,
      memoryChars = 40_000,
      modelCalls = 60,
      summaryCalls = 64,
      batch = 4,
      depth = 2,
      unattendedTurns = Some(TurnLimit.AtMost(8)),
      contextTokens = Some(100_000)
    ),
    SandboxFacts(
      backend = Some("Seatbelt"),
      hosts = Vector.empty,
      secretPaths = Vector("/home/u/.ssh", "/home/u/.aws"),
      secretNames = Vector(".env"),
      env = Vector("HOME", "PATH")
    )
  )

  private val client =
    ClientFacts(Path.of("/home/u/.dspy4s/harness"), _ => "http://endpoint.example/v1/", exchanges = true)

  private def work(host: Option[HostFacts] = Some(facts)): SessionState =
    val config = WorkRuntime
      .config(Path.of("/home/u/shop"), "example-model", HarnessLimits(), Map("reasoning_effort" -> Json.String("low")))
      .copy(host = host)
    SessionState.initial.edit(config = config, closed = false)

  private def lines(text: String): Vector[String] = text.linesIterator.toVector

  // The live session 3e49e531 (2026-12-03): the model ran /status to find the id of the session, and found none.
  test("CLI: /status names the id of the session, for the person and for a cell") {
    val handle = LogHandle(Vector.empty, work(), Map.empty, endAfter = false)
    val idLine = s"The id of the session: ${handle.id.value}."
    val out    = java.io.ByteArrayOutputStream()
    Cli.loop(
      handle,
      java.io.BufferedReader(java.io.StringReader("/status\n")),
      java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8)
    ): Unit
    val shown = out.toString(java.nio.charset.StandardCharsets.UTF_8)
    assert(shown.contains(idLine), shown)
    val cells =
      ModelCommands(_ => Right(handle), _ => ModelFacts.unknown, ClientFacts.unknown, "/tmp/fake-home", (_, _) => "")
    assert(cells.run(handle.id, "/status").exists(_.linesIterator.contains(idLine)), cells.run(handle.id, "/status"))
  }

  test("CLI: /status lists the active grants with their lifetimes, and no grant gives no part") {
    val turn  = GuardRule("exec", ArgMatch.Exact(Json.Object(Chunk(("command", Json.String("git push"))))))
    val state =
      work().edit(grants = Set(ActiveGrant(start, GrantLifetime.Session), ActiveGrant(turn, GrantLifetime.Turn)))
    val text = lines(statusText(SessionId("abc"), state, Map.empty, Vector.empty))
    val from = text.indexOf("Active grants:")
    assert(from >= 0, text.mkString("\n"))
    assertEquals(
      text.slice(from + 1, from + 3),
      Vector("  for this turn: exec \"git push\"", s"  for this session: ${callText(start)}")
    )
    assert(!statusText(SessionId("abc"), work(), Map.empty, Vector.empty).contains("grant"))
  }

  test(
    "CLI: /config gives the session, the model, the mode, the guard, the grants, the limits, the sandbox and the files"
  ) {
    val state = work().edit(grants = Set(ActiveGrant(start, GrantLifetime.Session)))
    val text  = configText(SessionId("abc"), state, client, ModelFacts(Some(128_000L), Vector.empty), "/home/u")
    val all   = lines(text)
    Vector("Session", "Model", "Mode", "Guard", "Grants", "Limits", "Sandbox", "Files")
      .foreach(head => assert(all.contains(head), s"no part $head in\n$text"))
    Vector(
      "  id: abc",
      "  owner: the person",
      "  scope: Directory ~/shop",
      "  strategy: PrefixSummary",
      "  name: example-model",
      "  endpoint: http://endpoint.example/v1/",
      "  option reasoning_effort: \"low\"",
      "  context window: 128,000 tokens",
      "  this session: Files^, Shell^, Llm^ and Store^",
      // A work session of the person asks before a change of the client (phase 2 of the manual, 2026-12-02).
      "  Ask: command with kind starting with \"change\"",
      s"  for this session: ${callText(start)}",
      "  steps of a turn: 10",
      "  turns with no person: 8",
      "  time of the guest code of a cell: 30 s",
      "  wall time of a cell: 15 min",
      "  guest API calls of a cell: 10,000",
      "  summary calls of a turn: 64",
      "  backend: Seatbelt",
      "  closed paths: ~/.ssh, ~/.aws",
      "  closed names: .env, and each .env.NAME",
      "  variables of a command: HOME, PATH",
      "  root: ~/.dspy4s/harness",
      "  journal: ~/.dspy4s/harness/sessions/abc.db",
      "  exchange file: ~/.dspy4s/harness/sessions/abc.http.jsonl"
    ).foreach(line => assert(all.contains(line), s"no line [$line] in\n$text"))
    assertEquals(all.count(_ == "  turns with no person: 8"), 1, text)
    val off = configText(SessionId("abc"), state, client.copy(exchanges = false), ModelFacts.unknown, "/home/u")
    assert(lines(off).contains("  exchange file: off (DSPY_EXCHANGES=off)"), off)
    assert(lines(off).contains("  context window: not known"), off)
  }

  test("CLI: /config gives the rules of the guard with their verdicts, and the ceiling of the controller") {
    val controller = SessionState.initial.edit(config = Controller.config(Path.of("/home/u"), "m", HarnessLimits()))
    val text       = configText(SessionId("c"), controller, client, ModelFacts.unknown, "/home/u")
    val rules      = lines(text).filter(_.startsWith("  Ask: "))
    assert(rules.nonEmpty && rules.forall(_.contains("start")), text)
    assert(lines(text).exists(_.startsWith("  the most for a session that it starts: ")), text)
  }

  test("CLI: /config of an activation with no host facts says so in place of the limits and the sandbox") {
    val text = configText(SessionId("abc"), work(host = None), client, ModelFacts.unknown, "/home/u")
    assert(text.contains("This activation recorded no limits and no sandbox."), text)
    assert(lines(text).contains("  steps of a turn: 10"), text)
  }

  test("CLI: /config gives the limit of the turns with no person of the activation, and none for no limit (8.7)") {
    def shown(host: Option[HostFacts]): Vector[String] =
      lines(configText(SessionId("abc"), work(host), client, ModelFacts.unknown, "/home/u"))
        .filter(_.startsWith("  turns with no person: "))
    def limited(limit: Option[TurnLimit]) = Some(facts.copy(limits = facts.limits.copy(unattendedTurns = limit)))
    assertEquals(shown(limited(Some(TurnLimit.NoLimit))), Vector("  turns with no person: none"))
    assertEquals(shown(limited(Some(TurnLimit.AtMost(20)))), Vector("  turns with no person: 20"))
    assertEquals(shown(limited(None)), Vector("  turns with no person: 8"))
    assertEquals(shown(None), Vector("  turns with no person: 8"))
  }

  test("CLI: /status gives the turns with no person, and the notice of a message that waits for the person (8.7)") {
    assertEquals(heldText(work()), None)
    assert(!statusText(SessionId("abc"), work(), Map.empty, Vector.empty).contains("with no message of yours"))
    val three = lines(statusText(SessionId("abc"), work().edit(unattended = 3), Map.empty, Vector.empty))
    assert(three.contains("Turns in a row with no message of yours: 3 of 8."), three.mkString("\n"))
    val free = work(Some(facts.copy(limits = facts.limits.copy(unattendedTurns = Some(TurnLimit.NoLimit)))))
    val any  = lines(statusText(SessionId("abc"), free.edit(unattended = 3), Map.empty, Vector.empty))
    assert(any.contains("Turns in a row with no message of yours: 3 (no limit)."), any.mkString("\n"))
    val waits  = work().edit(unattended = 8, waiting = 1)
    val notice = heldText(waits).getOrElse(fail("no notice for a message that waits"))
    Vector("A message waits for you", "8 turns in a row", "Type a message", "--unattended-turns")
      .foreach(part => assert(notice.contains(part), s"no [$part] in $notice"))
    val status = statusText(SessionId("abc"), waits, Map.empty, Vector.empty)
    assert(status.contains(notice), status)
    assert(lines(status).contains("Turns in a row with no message of yours: 8 of 8."), status)
    // After a restart with a lower limit, the count is above the limit, and the notice gives both numbers.
    val lower = work(Some(facts.copy(limits = facts.limits.copy(unattendedTurns = Some(TurnLimit.AtMost(2))))))
    val after = heldText(lower.edit(unattended = 9, waiting = 1)).getOrElse(fail("no notice after a lower limit"))
    Vector("ran 9 turns in a row", "the limit is 2").foreach(part =>
      assert(after.contains(part), s"no [$part] in $after")
    )
  }

  // In the live check of 2026-11-17, the notice of the limit 1 said "the session ran 1 turns in a row".
  test("CLI: the notice says 1 turn for one turn, and turns for more") {
    def limit(n: Int) = work(Some(facts.copy(limits = facts.limits.copy(unattendedTurns = Some(TurnLimit.AtMost(n))))))

    val one = heldText(limit(1).edit(unattended = 1, waiting = 1)).getOrElse(fail("no notice for the limit 1"))
    assert(one.contains("the session ran 1 turn in a row"), one)
    assert(!one.contains("1 turns"), one)
    val two = heldText(limit(2).edit(unattended = 2, waiting = 1)).getOrElse(fail("no notice for the limit 2"))
    assert(two.contains("the session ran 2 turns in a row"), two)
  }

  test("CLI: /config parses, and the help lists it") {
    assertEquals(parseLine("/config"), Line.Config)
    assertEquals(parseLine("/config x"), Line.Unknown("/config x"))
    assert(helpText.linesIterator.exists(_.contains("/config")), helpText)
  }
