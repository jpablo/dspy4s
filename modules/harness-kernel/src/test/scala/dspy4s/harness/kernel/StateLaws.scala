package dspy4s.harness.kernel

import TestStates.*

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import zio.blocks.schema.Schema
import dspy4s.harness.guest.StrategyName
import zio.blocks.schema.json.Json

import Fixtures.*
import Schedules.*

/** The laws Fold, Homomorphism, Store and Inputs of 4.7, and the law of the journal codec (4.1). */
class StateLaws extends ScalaCheckSuite:

  property("Fold: the live state of a run is the state of its journal") {
    forAll(schedules)(run => assertEquals(folded(run.journal), run.live))
  }

  property("Model: a ModelChanged changes only the model of the configuration, at each place of a run") {
    // The effort of the next call to the policy comes from this model (CLI_SCREEN.md, 14.4).
    val model = ModelChoice("other", Map("reasoning_effort" -> Json.String("high")))
    // `ChangeModel` of a session that has ended gets `SessionClosed`.
    forAll(states.suchThat(!_.closed)) { s =>
      val after = evolved(s, Logged(s.nextSeq, meta, Entry.ModelChanged(model)))
      assertEquals(after, s.edit(nextSeq = s.nextSeq + 1, config = s.config.copy(model = model)))
    }
  }

  property("Strategy: a StrategyChanged changes only the strategy of the configuration, at each place of a run") {
    // The next update of the projection uses this strategy (CODE_HARNESS_CONTEXT.md, 8.1, rule 9).
    forAll(states.suchThat(!_.closed), Gen.oneOf(StrategyName.values.toSeq)) { (s, strategy) =>
      val after = evolved(s, Logged(s.nextSeq, meta, Entry.StrategyChanged(strategy)))
      assertEquals(after, s.edit(nextSeq = s.nextSeq + 1, config = s.config.copy(strategy = strategy)))
    }
  }

  test("Strategy: a StrategyChanged also changes the strategy of the base of the overrides, so the baseline keeps it") {
    // A reopen starts from `baseline`, so a session with an override keeps the change, as after a `ModelChanged`.
    val inherited = SessionBase(idle.config.steps, idle.config.mode, StrategyName.Window, idle.config.model)
    val s         = idle.edit(config = idle.config.copy(strategy = StrategyName.Window, inherited = Some(inherited)))
    val after     = evolved(s, Logged(s.nextSeq, meta, Entry.StrategyChanged(StrategyName.MemoryTree)))
    assertEquals(after.config.strategy, StrategyName.MemoryTree)
    assertEquals(after.config.baseline.strategy, StrategyName.MemoryTree)
    assertEquals(after.config.inherited.map(_.copy(strategy = StrategyName.Window)), Some(inherited))
  }

  property("Fold: state is the fold of evolve from the initial state") {
    forAll(schedules)(run => assertEquals(folded(run.journal), run.journal.foldLeft(SessionState.initial)(evolved)))
  }

  property("Homomorphism: folded(a ++ b) is the fold of b from folded(a)") {
    forAll(schedules, Gen.choose(0.0, 1.0)) { (run, at) =>
      val (a, b) = run.journal.splitAt((run.journal.size * at).toInt)
      assertEquals(folded(a ++ b), b.foldLeft(folded(a))(evolved))
    }
  }

  property("Store: the store is the fold of the writes of the Observed entries") {
    forAll(schedules) { run =>
      val writes = run.journal.collect { case Logged(_, _, Entry.Observed(_, _, w)) => w }
      assertEquals(folded(run.journal).store, writes.foldLeft(Map.empty[String, Json])(_ ++ _))
    }
  }

  property("Store: the Observed entry of a repair writes nothing") {
    forAll(states) { s =>
      val writes = repair(s).map(_.entry).collect { case Entry.Observed(_, _, w) => w }
      assert(writes.forall(_.isEmpty), s"a repair wrote $writes")
    }
  }

  property("Inputs: inputs is the fold of the values of the Input entries") {
    forAll(schedules) { run =>
      val values = run.journal.collect { case Logged(_, _, Entry.Input(_, _, v, _)) => v }
      assertEquals(folded(run.journal).inputs, values.foldLeft(Map.empty[String, Json])(_ ++ _))
    }
  }

  property("Inputs: a repeat of a Send adds nothing") {
    forAll(states) { s =>
      val send = Command.Send(RequestId("law-inputs"), "values", Map("x" -> Json.String("1")))
      decide(send, s) match
        case Left(_)        => ()
        case Right(entries) =>
          val once = commit(s, entries)
          assertEquals(decide(send, once), Right(Vector.empty))
    }
  }

  property("Inputs: a fork keeps the inputs") {
    forAll(schedules)(run => assertEquals(forkedOf(run.journal).inputs, folded(run.journal).inputs))
  }

  test("Journal codec: an Activated with no host facts decodes with none, and each fact of the host is in the text") {
    val codec = Schema[Logged].jsonCodec
    // A journal of an older host has no field `host`, so its text is the text of a config with no facts.
    val old = Logged(0L, Fixtures.meta, Fixtures.activated())
    assert(!codec.encodeToString(old).contains("\"host\""), codec.encodeToString(old))
    assertEquals(codec.decode(codec.encode(old)), Right(old))
    val facts = Fixtures.hostFacts
    val now   = Logged(0L, Fixtures.meta, Fixtures.activated(Fixtures.config().copy(host = Some(facts))))
    assertEquals(codec.decode(codec.encode(now)), Right(now))
    // A fact with the same value as a default would go out of the text, and a later default would then change it.
    val text = codec.encodeToString(now)
    Vector(
      "cellMillis",
      "cellWallMillis",
      "callsPerCell",
      "summaryCalls",
      "unattendedTurns",
      "contextTokens",
      "backend",
      "secretNames",
      "env"
    )
      .foreach(field => assert(text.contains(s"\"$field\""), s"$field is not in $text"))
  }

  test("Journal codec: the facts that 2af446a0 wrote, with no wall limit of a cell, decode with none") {
    // The text of the facts of an activation before the wall limit (D1): the user's journals hold such entries.
    val before = """{"limits":{"cellMillis":30000,"callsPerCell":10000,"cellsPerRepl":300,"commandSeconds":600,""" +
      """"observationChars":4000,"memoryChars":40000,"modelCalls":60,"summaryCalls":0,"batch":4,"depth":2},""" +
      """"sandbox":{"backend":"seatbelt","secretPaths":["/home/u/.ssh"],"secretNames":[".env"],"env":["PATH"]}}"""
    val facts = Schema[HostFacts].jsonCodec.decode(before)
    assertEquals(facts.map(_.limits.cellWallMillis), Right(None))
    assertEquals(facts.map(_.sandbox.hosts), Right(Vector.empty[String]))
    assertEquals(facts.map(_.limits.summaryCalls), Right(0))
    // That host held a message after 8 turns, and the configuration says so.
    assertEquals(facts.map(_.limits.unattendedTurns), Right(None))
    val old = Fixtures.config().copy(host = facts.toOption)
    assertEquals(old.unattendedLimit, TurnLimit.AtMost(8))
    // A host before the review of 2026-12-09 (finding 7) recorded no tokens of a request.
    assertEquals(facts.map(_.limits.contextTokens), Right(None))
  }

  test("Journal codec: each value of the tokens of a request comes back from the text of the facts") {
    val codec = Schema[Logged].jsonCodec
    Vector(Some(100_000), Some(0), None).foreach { tokens =>
      val facts = Fixtures.hostFacts.copy(limits = Fixtures.hostFacts.limits.copy(contextTokens = tokens))
      val now   = Logged(0L, Fixtures.meta, Fixtures.activated(Fixtures.config().copy(host = Some(facts))))
      assertEquals(codec.decode(codec.encode(now)), Right(now))
    }
  }

  test("Journal codec: a model choice keeps its provider, and a choice from before the providers decodes with none") {
    // PROVIDERS.md, 10, item 1: a journal from before the providers has no field `provider` in its model choices.
    val codec  = Schema[Logged].jsonCodec
    val effort = Map("reasoning_effort" -> Json.String("low"))
    val old    = Logged(3L, Fixtures.meta, Entry.ModelChanged(ModelChoice("fake-model", effort)))
    val text   = codec.encodeToString(old)
    assert(!text.contains("\"provider\""), text)
    assertEquals(codec.decode(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Right(old))
    assertEquals(old.entry, Entry.ModelChanged(ModelChoice("fake-model", effort, provider = "")))
    val now = Logged(3L, Fixtures.meta, Entry.ModelChanged(ModelChoice("fake-model", effort, provider = "fake-lab")))
    assert(codec.encodeToString(now).contains("\"provider\":\"fake-lab\""), codec.encodeToString(now))
    assertEquals(codec.decode(codec.encode(now)), Right(now))
    val activated = Logged(
      0L,
      Fixtures.meta,
      Fixtures.activated(Fixtures.config().copy(model =
        ModelChoice(
          "fake-model",
          Map.empty,
          provider = "fake-lab"
        )
      ))
    )
    assertEquals(codec.decode(codec.encode(activated)), Right(activated))
  }

  test("Journal codec: each limit of the unattended turns comes back from the text of the facts") {
    val codec = Schema[Logged].jsonCodec
    Vector(Some(TurnLimit.AtMost(8)), Some(TurnLimit.AtMost(20)), Some(TurnLimit.NoLimit), None).foreach { limit =>
      val facts = Fixtures.hostFacts.copy(limits = Fixtures.hostFacts.limits.copy(unattendedTurns = limit))
      val now   = Logged(0L, Fixtures.meta, Fixtures.activated(Fixtures.config().copy(host = Some(facts))))
      assertEquals(codec.decode(codec.encode(now)), Right(now))
    }
  }

  test("Settings: the mode, the limits and the sandbox in words") {
    import dspy4s.harness.guest.{Access, Mode}
    val work = Mode(Access.Full, Access.Full, Access.None, Access.Full, Access.None, Access.None, Access.Full)
    assertEquals(modeWords(work), "Files^, Shell^, Llm^ and Store^")
    assertEquals(modeWords(work.copy(files = Access.Read, shell = Access.None)), "Files, Llm^ and Store^")
    assertEquals(
      modeWords(work.meet(Mode(
        Access.None,
        Access.None,
        Access.None,
        Access.None,
        Access.None,
        Access.None,
        Access.None
      ))),
      "no capability"
    )
    val limits = limitLines(Fixtures.hostFacts.limits).toMap
    assertEquals(limits("time of the guest code of a cell"), "30 s")
    assertEquals(limits("wall time of a cell"), "15 min")
    val wall = (millis: Option[Long]) =>
      limitLines(Fixtures.hostFacts.limits.copy(cellWallMillis = millis)).toMap.apply("wall time of a cell")
    assertEquals(wall(Some(90_000L)), "90 s")
    assertEquals(wall(None), "none")
    assertEquals(limits("guest API calls of a cell"), "10,000")
    val unattended = (limit: Option[TurnLimit]) =>
      limitLines(Fixtures.hostFacts.limits.copy(unattendedTurns = limit)).toMap.apply("turns with no person")
    assertEquals(limits("turns with no person"), "8")
    assertEquals(unattended(Some(TurnLimit.AtMost(20))), "20")
    assertEquals(unattended(Some(TurnLimit.NoLimit)), "none")
    // An older host recorded no limit, and it held a message after 8 turns.
    assertEquals(unattended(None), "8")
    assertEquals(TurnLimit.AtMost(1_000).words, "1,000")
    assertEquals(TurnLimit.NoLimit.words, "none")
    assertEquals(limits("summary calls of a turn"), "64")
    val tokens = (value: Option[Int]) =>
      limitLines(Fixtures.hostFacts.limits.copy(contextTokens = value)).toMap.apply("tokens of a request")
    assertEquals(limits("tokens of a request"), "100,000")
    assertEquals(tokens(Some(0)), "0 (no tail)")
    assertEquals(tokens(None), "not in the facts of this host")
    assertEquals(
      limitLines(Fixtures.hostFacts.limits.copy(summaryCalls = 0)).toMap.apply("summary calls of a turn"),
      "0 (no compress or merge call)"
    )
    val sandbox = sandboxLines(Fixtures.hostFacts.sandbox, "/home/u").toMap
    assertEquals(sandbox("backend"), "Seatbelt")
    assertEquals(sandbox("closed paths"), "~/.ssh, ~/.aws")
    assertEquals(sandbox("closed names"), ".env, and each .env.NAME")
    assertEquals(sandbox("variables of a command"), "HOME, PATH")
    assertEquals(
      sandboxLines(Fixtures.hostFacts.sandbox.copy(backend = None), "/home/u").toMap.apply("backend"),
      "none, so no command runs"
    )
  }

  property("Journal codec: each entry of a run comes back equal through the codec of Logged") {
    val codec = Schema[Logged].jsonCodec
    forAll(schedules) { run =>
      for logged <- run.journal do assertEquals(codec.decode(codec.encode(logged)), Right(logged))
    }
  }
