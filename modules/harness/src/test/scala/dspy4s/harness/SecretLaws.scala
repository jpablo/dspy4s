package dspy4s.harness

import dspy4s.harness.kernel.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

/** The law Secret of 4.7, and the mask of 5.6. Each value is fake. */
class SecretLaws extends ScalaCheckSuite:

  private val names = Vector("FAKE_API_KEY", "FAKE_TOKEN", "FAKE_DB_PASSWORD", "FAKE_SECRET")

  private val values: Gen[String] =
    Gen.choose(Secrets.minLength, 24).flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))

  /** The known values of a process with some secret variables, as `Secrets.known` finds them. */
  private val secrets: Gen[Secrets] =
    Gen.listOfN(names.size, values).map(vs => Secrets.known(names.zip(vs).toMap, Map.empty))

  /** A text with some known values in it, and other text around them. */
  private def texts(known: Secrets): Gen[String] =
    val piece = Gen.frequency(
      3 -> Gen.alphaNumStr,
      1 -> Gen.const(" "),
      2 -> (if known.values.isEmpty then Gen.alphaNumStr else Gen.oneOf(known.values.values.toSeq))
    )
    Gen.listOf(piece).map(_.mkString)

  private val maskedTexts: Gen[(Secrets, String)] = secrets.flatMap(s => texts(s).map((s, _)))

  property("Secret: no known value stays in a masked text") {
    forAllNoShrink(maskedTexts) { (known, text) =>
      val masked = known.maskText(text)
      known.values.values.foreach(value => assert(!masked.contains(value), s"$value stays in $masked"))
    }
  }

  property("Secret: a second mask changes nothing") {
    forAllNoShrink(maskedTexts) { (known, text) =>
      val once = known.maskText(text)
      assertEquals(known.maskText(once), once)
    }
  }

  test("Secret: a longer value goes first, so a value inside it does not cut it") {
    val known = Secrets(Map("SHORT" -> "abcdefgh", "LONG" -> "abcdefghijkl"))
    assertEquals(known.maskText("x abcdefghijkl y abcdefgh"), "x «secret:LONG» y «secret:SHORT»")
  }

  test("Secret: the mask reaches each string of an entry, also each key, and each string in a Json") {
    val v     = "fake-secret-value-2"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val m     = "«secret:FAKE_KEY»"
    val json  = Json.Object(Chunk((v, Json.Array(Chunk(Json.String(s"a $v"), Json.Boolean(true))))))
    val clean = Json.Object(Chunk((m, Json.Array(Chunk(Json.String(s"a $m"), Json.Boolean(true))))))
    assertEquals(
      known.mask(Entry.Input(RequestId("r"), s"say $v", Map(v -> json), Source.User)),
      Entry.Input(RequestId("r"), s"say $m", Map(m -> clean), Source.User)
    )
    assertEquals(known.mask(Entry.Acted(v, v, Some(v))), Entry.Acted(m, m, Some(m)))
    assertEquals(
      known.mask(Entry.EffectStarted(EffectId(1, 0), "exec", Json.String(v))),
      Entry.EffectStarted(EffectId(1, 0), "exec", Json.String(m))
    )
    assertEquals(
      known.mask(Entry.EffectDone(EffectId(1, 0), EffectResult.Value(json, v))),
      Entry.EffectDone(EffectId(1, 0), EffectResult.Value(clean, m))
    )
    assertEquals(
      known.mask(Entry.Observed(v, CellOutcome.Failed(v), Map(v -> json))),
      Entry.Observed(m, CellOutcome.Failed(m), Map(m -> clean))
    )
    assertEquals(known.mask(Entry.TurnEnded(TurnOutcome.Replied(v))), Entry.TurnEnded(TurnOutcome.Replied(m)))
  }

  test("Secret: the mask reaches the goal, the check and the end of a goal loop (8.5)") {
    val v     = "fake-secret-value-4"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val m     = "«secret:FAKE_KEY»"
    assertEquals(known.mask(Entry.GoalChanged(s"use $v")), Entry.GoalChanged(s"use $m"))
    assertEquals(
      known.mask(Entry.GoalChecked(GoalCheck(met = false, s"saw $v", s"no $v", same = true))),
      Entry.GoalChecked(GoalCheck(met = false, s"saw $m", s"no $m", same = true))
    )
    assertEquals(known.mask(Entry.GoalLoopEnded(LoopEnd.Met(v))), Entry.GoalLoopEnded(LoopEnd.Met(m)))
    assertEquals(known.mask(Entry.GoalLoopEnded(LoopEnd.Blocked(v))), Entry.GoalLoopEnded(LoopEnd.Blocked(m)))
    assertEquals(known.mask(Entry.GoalLoopStarted(5)), Entry.GoalLoopStarted(5))
  }

  test("Secret: the mask reaches the names and the file of a proof of native reasoning (PROVIDERS.md, 15.2)") {
    val v     = "fake-secret-value-5"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val m     = "«secret:FAKE_KEY»"
    val proof = ReasoningProof(s"p-$v", s"m-$v", ReasoningSign.Tokens(3L), s"~/$v/lab.json", wrote = true)
    assertEquals(
      known.mask(Entry.ReasoningProved(proof)),
      Entry.ReasoningProved(proof.copy(provider = s"p-$m", model = s"m-$m", file = s"~/$m/lab.json"))
    )
  }

  test(
    "Secret: the mask reaches the model and the error text of an overflow and the model of a count, and keeps numbers"
  ) {
    // The live check of 2026-12-09 (gap B, CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
    val v     = "fake-secret-value-7"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val m     = Secrets.mark("FAKE_KEY")
    val facts = OverflowFacts(
      s"p/m-$v",
      OverflowLesson.WindowAndRatio(OverflowCounts(1_000L, 2_000L), 4_000L, 1_000L, 2.0),
      OverflowResult.NotSmaller,
      s"error $v"
    )
    assertEquals(
      known.mask(Entry.Overflowed(facts)),
      Entry.Overflowed(facts.copy(model = s"p/m-$m", error = s"error $m"))
    )
    // The record of a count holds the name of a model and numbers (CODE_HARNESS_CONTEXT.md, 8.5).
    val count = CountFacts(s"p/m-$v", 1_000L, 900L, 600L)
    assertEquals(known.mask(Entry.Counted(count)), Entry.Counted(count.copy(model = s"p/m-$m")))
  }

  test("Secret: the mask reaches the parse error and the start of a reply that did not parse (9)") {
    val v     = "fake-secret-value-6"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val m     = Secrets.mark("FAKE_KEY")
    assertEquals(known.mask(Entry.Unparsed(s"error $v", s"start $v.")), Entry.Unparsed(s"error $m", s"start $m."))
  }

  property("Secret: the mask of a recorded field masks its text, and each part covers the masked text of the part") {
    // A mask changes the length of the text, so the parts move (docs/code-harness/PROMPT_PARTS.md, 4.3, P9).
    import dspy4s.core.prompt.Doc
    val genField =
      for
        known <- secrets
        texts <- Gen.choose(1, 3).flatMap(n => Gen.listOfN(n, texts(known)))
      yield
        val doc = Doc.join(Doc.Blank)(texts.zipWithIndex.map((t, i) => Doc.text(t).label(s"p$i"))*)
        (known, HarnessEffects.field("task", doc.label("all")))
    forAllNoShrink(genField) { (known, field) =>
      known.mask(Entry.PromptRecorded(Vector(field))) match
        case Entry.PromptRecorded(Vector(masked)) => masked.text == known.maskText(field.text) &&
          masked.parts.size == field.parts.size &&
          masked.texts == field.texts.map((path, text) => path -> known.maskText(text))
        case other => fail(s"not a record: $other")
    }
  }

  test("Secret: a secret that crosses the edge of a part gives the mask of the whole text and no part") {
    val v     = "fake-secret-value-5"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val text  = s"start $v end"
    val field =
      PromptField("task", text, Vector(PromptPart(0, 10, Vector("a")), PromptPart(10, text.length, Vector("b"))))
    val masked = known.mask(Entry.PromptRecorded(Vector(field)))
    assertEquals(masked, Entry.PromptRecorded(Vector(PromptField("task", "start «secret:FAKE_KEY» end", Vector.empty))))
    // A field with no secret stays as it is.
    assertEquals(
      Secrets(Map("FAKE_KEY" -> "other-fake-value")).mask(Entry.PromptRecorded(Vector(field))).toString,
      Entry.PromptRecorded(Vector(field)).toString
    )
  }

  test("Secret: the mask reaches the options of the model of a ModelChanged, as of an Activated") {
    // A person changes the options of the model during a session (CLI_SCREEN.md, 14.4).
    val v     = "fake-secret-value-3"
    val known = Secrets(Map("FAKE_KEY" -> v))
    val m     = "«secret:FAKE_KEY»"
    assertEquals(
      known.mask(Entry.ModelChanged(ModelChoice("fake-model", Map("fake_note" -> Json.String(s"a $v"))))),
      Entry.ModelChanged(ModelChoice("fake-model", Map("fake_note" -> Json.String(s"a $m"))))
    )
  }

  test("Secret: the mask reaches each text of a Released step: the paths, the names, the commit and the error (8.7)") {
    val v                  = "fake-secret-value-3"
    val known              = Secrets(Map("FAKE_KEY" -> v))
    val m                  = "«secret:FAKE_KEY»"
    def step(text: String) =
      Vector(
        ReleaseStep(ReleaseItem.RemoveWorktree(s"/r/$text", s"/w/$text"), ReleaseResult.Failed(text)),
        ReleaseStep(ReleaseItem.DeleteBranch(s"/r/$text", text, text), ReleaseResult.Skipped(text)),
        ReleaseStep(ReleaseItem.KeepRef(s"/r/$text", text, text, text), ReleaseResult.Done),
        ReleaseStep(ReleaseItem.ArchiveDirectory(s"/w/$text", s"/a/$text"), ReleaseResult.Done),
        ReleaseStep(ReleaseItem.Keep(text, text), ReleaseResult.Done)
      )
    assertEquals(step(v).map(s => known.mask(Entry.Released(s))), step(m).map(Entry.Released(_)))
    assertEquals(known.mask(Entry.Releasing(step(v).map(_.item))), Entry.Releasing(step(m).map(_.item)))
  }

  test("Secret: known takes the secret-like variables and the headers, and not the others or the short values") {
    val env = Map(
      "FAKE_API_KEY" -> "fake-key-12345678",
      "PATH"         -> "/usr/bin:/bin:/usr/local/bin",
      "FAKE_TOKEN"   -> "abc",
      "EDITOR"       -> "fake-editor-name"
    )
    val known = Secrets.known(env, Map("Authorization" -> "Bearer fake-header-value-1"))
    assertEquals(
      known.values,
      Map("FAKE_API_KEY" -> "fake-key-12345678", "Authorization" -> "Bearer fake-header-value-1")
    )
  }

  // A key that the person types in the client gets the mask at once (docs/code-harness/PROVIDERS.md, 8).
  test("Secret: add masks a new value at once, keeps the mask of the old value of a name, and skips a short value") {
    val known = Secrets(Map("provider fake key" -> "FAKE-KEY-OLD-1111"))
    known.add(Map("provider fake key" -> "FAKE-KEY-NEW-2222", "provider other key" -> "FAKE-KEY-OTHER-3333"))
    known.add(Map("provider short key" -> "short"))
    assertEquals(
      known.values,
      Map(
        "provider fake key"       -> "FAKE-KEY-OLD-1111",
        "provider fake key (new)" -> "FAKE-KEY-NEW-2222",
        "provider other key"      -> "FAKE-KEY-OTHER-3333"
      )
    )
    assertEquals(
      known.maskText("FAKE-KEY-OLD-1111 FAKE-KEY-NEW-2222 short"),
      "«secret:provider fake key» «secret:provider fake key (new)» short"
    )
  }

  test("Secret: a value that is a part of a mask is not a known value") {
    // A second mask would change the first one, which names FAKE_VERY_LONG_TOKEN.
    val known = Secrets.known(Map("FAKE_VERY_LONG_TOKEN" -> "VERY_LONG_TOKEN"), Map.empty)
    assertEquals(known.values, Map.empty)
  }
