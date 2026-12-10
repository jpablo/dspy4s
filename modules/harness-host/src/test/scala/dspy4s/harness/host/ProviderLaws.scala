package dspy4s.harness.host

import dspy4s.harness.kernel.ModelChoice
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.Comparator

/** The laws of the providers and the models (docs/code-harness/PROVIDERS.md, sections 3 to 5 and 9): the name search,
  * the rules of the catalog, the checks of a provider file, the connection, the import of the `.env` files and the
  * files of the store.
  */
class ProviderLaws extends ScalaCheckSuite:

  private val url = "https://fake.test/v1"

  // ── Generators: few names, so one id is often the end of another, and two providers often have one id ──

  private val providerNames = Vector("a", "b", "lab")
  private val modelIds      = Vector("m", "m2", "x/m", "a/m", "Q/Q3", "Q3", "b/m2")

  private val entryGen: Gen[ModelEntry] = Gen.zip(Gen.oneOf(true, false), Gen.oneOf(None, Some(true), Some(false))).map(
    (on, native) => ModelEntry(on, native)
  )

  private val providerGen: Gen[ProviderFile] =
    for
      enabled <- Gen.frequency(3 -> true, 1 -> false)
      ids     <- Gen.someOf(modelIds)
      entries <- Gen.listOfN(ids.size, entryGen)
    yield ProviderFile(url, enabled = enabled, models = ids.toVector.zip(entries).toMap)

  /** A catalog whose default is visible, or none (rule 9). */
  private val catalogGen: Gen[ModelCatalog] =
    for
      names     <- Gen.someOf(providerNames)
      files     <- Gen.listOfN(names.size, providerGen)
      listedIds <- Gen.listOfN(names.size, Gen.someOf(modelIds))
      pick      <- Gen.choose(0, 20)
    yield
      val providers = names.toVector.zip(files).toMap
      val listed    = names.toVector.zip(listedIds).collect {
        case (name, ids) if ids.nonEmpty => name -> ListedModels(1L, ids.toVector.map(ListedModel(_)))
      }.toMap
      val plain   = ModelCatalog(providers, listed)
      val visible = plain.visible
      val default = Option.when(visible.nonEmpty && pick % 3 != 0)(visible(pick % visible.size))
      plain.copy(settings = ModelSettings(default))

  private val nameGen: Gen[String] =
    Gen.oneOf(modelIds ++ Vector("", "zz", "m/", "a/m", "lab/x/m", "b/b/m2", "/m", " m ") ++
      providerNames.flatMap(p => modelIds.map(m => s"$p/$m")))

  private type Edit = ModelCatalog => Either[String, ModelCatalog]

  /** One edit of the commands of `/models` and `/providers`, with its name. */
  private val editGen: Gen[(String, Edit)] =
    def named(name: String, edit: Edit): (String, Edit) = name -> edit
    Gen.oneOf(
      nameGen.map(n => named(s"enable $n", _.enable(Vector(n)))),
      nameGen.map(n => named(s"disable $n", _.disable(Vector(n)))),
      nameGen.map(n => named(s"default $n", _.withDefault(n))),
      Gen.zip(Gen.oneOf(providerNames), Gen.oneOf(modelIds)).map((p, m) => named(s"add $p $m", _.add(p, m))),
      Gen.oneOf(providerNames).map(p => named(s"add provider $p", _.addProvider(p, url, None))),
      Gen.zip(Gen.oneOf(providerNames), Gen.oneOf(true, false)).map((p, on) =>
        named(s"provider $p enabled $on", _.withProviderEnabled(p, on))
      ),
      Gen.oneOf(providerNames).map(p => named(s"remove provider $p", _.removeProvider(p))),
      Gen.zip(Gen.oneOf(providerNames), Gen.someOf(modelIds)).map((p, ids) =>
        named(s"refresh $p", c => Right(c.refreshed(p, ListedModels(2L, ids.toVector.map(ListedModel(_))))))
      )
    )

  // ── The name search (3.1) ──

  property("Providers: a search gives only pairs that the name matches, and each pair that it matches") {
    Prop.forAll(catalogGen, nameGen) { (catalog, name) =>
      val pairs   = catalog.known
      val matched = pairs.filter(p => ModelCatalog.matches(name.trim, p))
      ModelCatalog.find(name, pairs) match
        case ModelSearch.Found(pair)    => assertEquals(matched, Vector(pair))
        case ModelSearch.Missing        => assertEquals(matched, Vector.empty)
        case ModelSearch.Several(found) =>
          assert(found.size >= 2, found.toString)
          assertEquals(found.toSet, matched.toSet)
    }
  }

  property("Providers: the search has no order of preference, so the order of the pairs changes no result") {
    Prop.forAll(catalogGen, nameGen) { (catalog, name) =>
      assertEquals(ModelCatalog.find(name, catalog.known.reverse), ModelCatalog.find(name, catalog.known))
    }
  }

  property("Providers: the full name of a pair finds it, when no other id is that full name or ends with it") {
    Prop.forAll(catalogGen) { catalog =>
      catalog.visible.foreach { pair =>
        val clash = catalog.visible.exists(q => q != pair && ModelCatalog.matches(pair.fullName, q))
        if !clash then assertEquals(catalog.findVisible(pair.fullName), Right(pair))
      }
    }
  }

  test("Providers: a name finds an id, a full name and the end of an id, and the error of a clash names each pair") {
    val pairs = Vector(ModelPair("a", "Qwen/Qwen3-32B"), ModelPair("a", "m"), ModelPair("b", "m"))
    assertEquals(ModelCatalog.find("Qwen3-32B", pairs), ModelSearch.Found(ModelPair("a", "Qwen/Qwen3-32B")))
    assertEquals(ModelCatalog.find("a/Qwen/Qwen3-32B", pairs), ModelSearch.Found(ModelPair("a", "Qwen/Qwen3-32B")))
    assertEquals(ModelCatalog.find("b/m", pairs), ModelSearch.Found(ModelPair("b", "m")))
    assertEquals(ModelCatalog.find("m", pairs), ModelSearch.Several(Vector(ModelPair("a", "m"), ModelPair("b", "m"))))
    assertEquals(ModelCatalog.find("", pairs), ModelSearch.Missing)
    // A part of an id finds nothing: only the whole id, the full name, or the end of the id after a `/` (3.1).
    Vector("32B", "Qwen", "Qwen3", "Qwen/Qwen3", "a/m/").foreach(part =>
      assertEquals(ModelCatalog.find(part, pairs), ModelSearch.Missing, part)
    )
    val catalog = ModelCatalog(Map(
      "a" -> ProviderFile(url, models = Map("m" -> ModelEntry(enabled = true))),
      "b" -> ProviderFile(url, models = Map("m" -> ModelEntry(enabled = true)))
    ))
    assertEquals(catalog.findVisible("m"), Left("m names more than one model: a/m, b/m. Type the full name."))
    assertEquals(catalog.findVisible("zz"), Left("No enabled model is named zz. Type /models --all to see each model."))
  }

  // The live session 3e49e531 (2026-12-03): `/models enable openai/gpt-6.1-luna` said only "No known model", and the
  // model guessed a wrong name. `/model openai/gpt-6.2-sol` said "No enabled model" for a model that the cache lists.
  test("Providers: the error of a search names the close names, the /models add line, and the line that enables") {
    val ids     = Vector("gpt-6.1-sol", "gpt-6.1-terra", "gpt-6.2-sol", "gpt-6-luna", "gpt-5.6-luna", "gpt-4.1")
    val catalog = ModelCatalog(
      Map(
        "openai" -> ProviderFile(url, models = Map("gpt-6.1-terra" -> ModelEntry(enabled = true))),
        "off"    -> ProviderFile(
          url,
          enabled = false,
          models = Map("on-m" -> ModelEntry(enabled = true), "off-m" -> ModelEntry())
        )
      ),
      Map("openai" -> ListedModels(1L, ids.map(ListedModel(_))))
    )
    // At most three close names: the least edits from the name first, and the full name after a tie.
    assertEquals(
      catalog.findKnown("openai/gpt-6.1-luna"),
      Left(
        "No known model is named openai/gpt-6.1-luna. Close names: openai/gpt-5.6-luna, openai/gpt-6-luna, " +
          "openai/gpt-6.1-sol. Type /models --all to see each model, or /models add openai gpt-6.1-luna for a model " +
          "that the endpoint does not list."
      )
    )
    // A name with no provider part gets no /models add line, and a name far from each model gets no close names.
    assertEquals(
      catalog.findKnown("gpt-6.1-luna"),
      Left(
        "No known model is named gpt-6.1-luna. Close names: openai/gpt-5.6-luna, openai/gpt-6-luna, " +
          "openai/gpt-6.1-sol. Type /models --all to see each model."
      )
    )
    assertEquals(catalog.findKnown("zz"), Left("No known model is named zz. Type /models --all to see each model."))
    // The close names of the visible search come from the visible models.
    assertEquals(
      catalog.findVisible("openai/gpt-6.1-luna"),
      Left(
        "No enabled model is named openai/gpt-6.1-luna. Close names: openai/gpt-6.1-terra. Type /models --all to " +
          "see each model."
      )
    )
    // A known model that is not visible: the error gives the lines that make it visible.
    assertEquals(
      catalog.findVisible("openai/gpt-6.2-sol"),
      Left("openai/gpt-6.2-sol is not enabled. Type /models enable openai/gpt-6.2-sol first.")
    )
    assertEquals(
      catalog.findVisible("gpt-6.2-sol"),
      Left("openai/gpt-6.2-sol is not enabled. Type /models enable openai/gpt-6.2-sol first.")
    )
    assertEquals(catalog.findVisible("on-m"), Left("off/on-m is not enabled. Type /providers enable off first."))
    assertEquals(
      catalog.findVisible("off-m"),
      Left("off/off-m is not enabled. Type /providers enable off and /models enable off/off-m first.")
    )
    assertEquals(catalog.findVisible("gpt-6.1-terra"), Right(ModelPair("openai", "gpt-6.1-terra")))
  }

  property("Providers: the error of a search names only models of the search set, and at most three") {
    Prop.forAll(catalogGen, nameGen) { (catalog, name) =>
      def closeOf(error: String): Vector[String] =
        error.split("Close names: ", 2).lift(1).fold(Vector.empty)(_.takeWhile(_ != '.').split(", ").toVector)
      // A model id can hold a `.`, but the ids of the generator have none.
      catalog.findKnown(name).left.foreach { e =>
        val close = closeOf(e)
        assert(close.size <= 3, e)
        assert(close.forall(n => catalog.known.exists(_.fullName == n)), e)
      }
      catalog.findVisible(name).left.foreach { e =>
        val close = closeOf(e)
        assert(close.size <= 3, e)
        assert(close.forall(n => catalog.visible.exists(_.fullName == n)), e)
      }
    }
  }

  // ── The rules of the catalog (5) ──

  property("Providers: rule 1, a refresh changes only the listed models") {
    Prop.forAll(catalogGen, Gen.oneOf(providerNames), Gen.someOf(modelIds)) { (catalog, name, ids) =>
      val after = catalog.refreshed(name, ListedModels(9L, ids.toVector.map(ListedModel(_))))
      assertEquals(after.providers, catalog.providers)
      assertEquals(after.settings, catalog.settings)
      assertEquals(after.visible, catalog.visible)
    }
  }

  property("Providers: rule 2, a disabled model keeps its entry, so a session that uses it still resolves") {
    Prop.forAll(catalogGen, nameGen) { (catalog, name) =>
      catalog.disable(Vector(name)).foreach { after =>
        catalog.providers.foreach { (p, file) =>
          file.models.keys.foreach(m => assertEquals(after.resolve(ModelPair(p, m)).isRight, true, s"$p/$m"))
        }
        catalog.findKnown(name).foreach(pair => assert(!after.isVisible(pair), s"${pair.fullName} is visible"))
      }
    }
  }

  property("Providers: rule 9, each edit keeps the default visible, or there is no default") {
    Prop.forAll(catalogGen, Gen.listOf(editGen)) { (catalog, edits) =>
      edits.foldLeft(catalog) { case (c, (what, edit)) =>
        val after = edit(c).getOrElse(c)
        assert(after.settings.defaultModel.forall(after.isVisible), s"$what gives ${after.settings}")
        after
      }: Unit
    }
  }

  property("Providers: rule 9, the default model and its provider refuse to go") {
    Prop.forAll(catalogGen) { catalog =>
      catalog.settings.defaultModel.foreach { d =>
        assert(catalog.disable(Vector(d.fullName)).isLeft)
        assert(catalog.withProviderEnabled(d.provider, on = false).isLeft)
        assert(catalog.removeProvider(d.provider).isLeft)
      }
    }
  }

  property("Providers: rule 10, a new session gets the default only when it is visible") {
    Prop.forAll(catalogGen, Gen.oneOf(providerNames), Gen.oneOf(modelIds)) { (catalog, p, m) =>
      val edited = catalog.copy(settings = ModelSettings(Some(ModelPair(p, m))))
      assertEquals(edited.startModel, Option.when(edited.isVisible(ModelPair(p, m)))(ModelPair(p, m)))
    }
  }

  property("Providers: enable makes each found model visible when its provider is enabled, and adds no provider") {
    Prop.forAll(catalogGen, nameGen) { (catalog, name) =>
      catalog.enable(Vector(name)) match
        case Left(_)      => assert(catalog.findKnown(name).isLeft)
        case Right(after) =>
          val pair = catalog.findKnown(name).toOption.get
          assertEquals(after.providers.keySet, catalog.providers.keySet)
          assertEquals(after.isVisible(pair), catalog.providers(pair.provider).enabled)
    }
  }

  test("Providers: a choice with no provider finds its pair by its model id, and a provider that is gone is an error") {
    val catalog = ModelCatalog(Map("lab" -> ProviderFile(url, models = Map("x/m" -> ModelEntry(enabled = true)))))
    assertEquals(catalog.pairOf(ModelChoice("m", Map.empty)), Right(ModelPair("lab", "x/m")))
    assertEquals(catalog.pairOf(ModelChoice("", Map.empty)), Left(ModelCatalog.NoModel))
    assert(catalog.pairOf(ModelChoice("zz", Map.empty)).isLeft)
    // The search of an old choice reads only the enabled models (10, item 1).
    val hidden = catalog.copy(providers =
      catalog.providers.updated("old", ProviderFile(url, models = Map("m" -> ModelEntry(), "m2" -> ModelEntry())))
    )
    assertEquals(hidden.pairOf(ModelChoice("m", Map.empty)), Right(ModelPair("lab", "x/m")))
    assert(hidden.pairOf(ModelChoice("m2", Map.empty)).isLeft)
    assertEquals(
      catalog.resolve(ModelPair("lab", "zz")),
      Left("The provider lab has no model zz. Type /model to pick another model.")
    )
    assertEquals(
      catalog.resolve(ModelPair("gone", "m")),
      Left("The provider gone does not exist. Type /model to pick another model.")
    )
  }

  test(
    "Providers: rule 7, a new model gets its start options, and keeps the effort when it has an effort and the level"
  ) {
    val low     = Map(ModelCatalog.EffortKey -> Json.String("low"))
    val current = ModelChoice("old", Map(ModelCatalog.EffortKey -> Json.String("high")), "a")
    val native  = ModelEntry(enabled = true, nativeReasoning = Some(true))
    val pair    = ModelPair("b", "new")
    assertEquals(
      ModelCatalog.switched(current, pair, native, Vector("low", "high")).options.get(ModelCatalog.EffortKey),
      Some(Json.String("high"))
    )
    assertEquals(ModelCatalog.switched(current, pair, native, Vector("low")).options, low)
    assertEquals(ModelCatalog.switched(current, pair, ModelEntry(enabled = true), Vector("high")).options, Map.empty)
    assertEquals(ModelCatalog.switched(current, pair, native, Vector("high")).provider, "b")
    assertEquals(ModelCatalog.summaryOptions(native), Map(ModelCatalog.EffortKey -> Json.String("none")))
    assertEquals(ModelCatalog.summaryOptions(ModelEntry()), Map.empty)
  }

  // ── The checks of a provider file and the connection (4.1) ──

  test("Providers: the checks of a provider file name each wrong part, and a good file has none") {
    def problems(file: ProviderFile, name: String = "lab") = ModelCatalog.problems(name, file)
    assertEquals(
      problems(ProviderFile(url, key = Some("FAKE-KEY"), headers = Map("X-Title" -> "dspy4s"))),
      Vector.empty
    )
    assert(problems(ProviderFile(url), "Lab").nonEmpty)
    assert(problems(ProviderFile(url), "a/b").nonEmpty)
    assert(problems(ProviderFile("ftp://fake.test")).nonEmpty)
    // A URL that the client cannot send a request to: a character that a URI does not take, or no host.
    val urlProblem =
      "The URL of lab is not right: it must start with https:// or http://, have a host, and have no space."
    Vector(
      "https://fake.test\\/v1",
      "https://fake.test/v1 x",
      "https:///v1",
      "http://",
      "https://fake.test/v1|x"
    ).foreach {
      bad => assertEquals(problems(ProviderFile(bad)), Vector(urlProblem), bad)
    }
    Vector("http://127.0.0.1:8000/v1", "https://fake.test", "https://fake.test:8443/openai/v1/").foreach { good =>
      assertEquals(problems(ProviderFile(good)), Vector.empty, good)
    }
    assert(problems(ProviderFile(url, key = Some("FAKE-KEY"), keyEnv = Some("FAKE_VAR"))).nonEmpty)
    assert(problems(ProviderFile(url, headers = Map("X-A" -> "1"), headersEnv = Map("x-a" -> "FAKE_VAR"))).nonEmpty)
    assert(problems(ProviderFile(url, key = Some("FAKE-KEY"), headers = Map("authorization" -> "x"))).nonEmpty)
    assert(problems(ProviderFile(
      url,
      keyEnv = Some("FAKE_VAR"),
      headersEnv = Map("Authorization" -> "FAKE_V")
    )).nonEmpty)
    assertEquals(problems(ProviderFile(url, headers = Map("api-key" -> "FAKE-KEY"))), Vector.empty)
    assert(problems(ProviderFile(url, headers = Map("Content-Type" -> "text/plain"))).nonEmpty)
    assert(problems(ProviderFile(url, headers = Map("X-A" -> "1\r\nX-B: 2"))).nonEmpty)
    assert(problems(ProviderFile(url, headers = Map("X A" -> "1"))).nonEmpty)
    assert(problems(ProviderFile(url, keyEnv = Some("1BAD"))).nonEmpty)
  }

  test("Providers: the connection takes the variables of the process, and its text shows no key and no header value") {
    val file = ProviderFile(
      url,
      keyEnv = Some("FAKE_KEY_VAR"),
      headers = Map("X-Org" -> "FAKE-ORG"),
      headersEnv = Map("CF-Access-Client-Secret" -> "FAKE_SECRET_VAR")
    )
    val env  = Map("FAKE_KEY_VAR" -> "FAKE-KEY-VALUE", "FAKE_SECRET_VAR" -> "FAKE-SECRET-VALUE")
    val conn = ModelCatalog.connection("lab", file, env)
    assertEquals(conn.map(_.key), Right(Some("FAKE-KEY-VALUE")))
    assertEquals(
      conn.map(_.headers),
      Right(Map("X-Org" -> "FAKE-ORG", "CF-Access-Client-Secret" -> "FAKE-SECRET-VALUE"))
    )
    assertEquals(conn.map(_.secrets.toSet), Right(Set("FAKE-KEY-VALUE", "FAKE-ORG", "FAKE-SECRET-VALUE")))
    val text = conn.map(_.toString).getOrElse("")
    Vector("FAKE-KEY-VALUE", "FAKE-SECRET-VALUE", "FAKE-ORG").foreach(v => assert(!text.contains(v), text))
    val shown = ProviderFile(url, key = Some("FAKE-KEY-VALUE"), headers = Map("X-Org" -> "FAKE-ORG")).toString
    assert(!shown.contains("FAKE-KEY-VALUE") && !shown.contains("FAKE-ORG"), shown)
    assert(ModelCatalog.connection("lab", file, env - "FAKE_KEY_VAR").isLeft)
    assert(ModelCatalog.connection("lab", file, env.updated("FAKE_SECRET_VAR", "")).isLeft)
    assertEquals(ModelCatalog.connection("lab", ProviderFile(url), Map.empty).map(_.key), Right(None))
  }

  test("Providers: the edits of the headers and of the key keep one place for each header and for the key") {
    val start = ModelCatalog(Map("lab" -> ProviderFile(url, key = Some("FAKE-KEY"))))
    val env   = start.withKeyEnv("lab", "FAKE_VAR").map(_.providers("lab"))
    assertEquals(env.map(f => (f.key, f.keyEnv)), Right((None, Some("FAKE_VAR"))))
    val header = start.withHeader("lab", "X-Org", "FAKE-ORG").flatMap(_.withHeaderEnv("lab", "x-org", "FAKE_VAR"))
    assertEquals(header.map(_.providers("lab").headers), Right(Map.empty))
    assertEquals(header.map(_.providers("lab").headersEnv), Right(Map("x-org" -> "FAKE_VAR")))
    assertEquals(header.flatMap(_.withoutHeader("lab", "X-ORG")).map(_.providers("lab").headersEnv), Right(Map.empty))
    assert(start.withoutHeader("lab", "X-None").isLeft)
    assert(start.withHeader("lab", "Authorization", "FAKE").isLeft)
    assert(start.addProvider("lab", url, None).isLeft)
    assert(start.addProvider("New", url, None).isLeft)
  }

  // ── The files (4) ──

  test("Providers: each file goes through its Schema, and a provider file has the shape of section 4.1") {
    val file = ProviderFile(
      "https://api.deepseek.com",
      key = Some("FAKE-KEY"),
      models = Map(
        "deepseek-flash" -> ModelEntry(
          enabled = true,
          nativeReasoning = Some(true),
          options = Map(ModelCatalog.EffortKey -> Json.String("low")),
          summaryOptions = Some(Map(ModelCatalog.EffortKey -> Json.String("none"))),
          window = Some(1048576L)
        ),
        "deepseek-chat" -> ModelEntry()
      )
    )
    val codec = Schema[ProviderFile].jsonCodec
    val text  = codec.encodeToString(file)
    assertEquals(codec.decode(text), Right(file))
    // The models are a JSON object by id, and a field with its default value is not in the text.
    assertEquals(
      codec.encodeToString(ProviderFile(url, models = Map("m" -> ModelEntry(enabled = true)))),
      """{"url":"https://fake.test/v1","models":{"m":{"enabled":true}}}"""
    )
    assert(text.contains("\"options\":{\"reasoning_effort\":\"low\"}"), text)
    // A hand-made file of the spec reads, with the defaults for each field that it leaves out.
    val written =
      """{"url": "https://api.deepseek.com", "key": "FAKE-KEY", "models": {"deepseek-flash": {"enabled": true}}}"""
    assertEquals(
      codec.decode(written),
      Right(ProviderFile(
        "https://api.deepseek.com",
        key = Some("FAKE-KEY"),
        models = Map("deepseek-flash" -> ModelEntry(enabled = true))
      ))
    )
    val settings = ModelSettings(Some(ModelPair("deepseek", "deepseek-flash")))
    assertEquals(
      Schema[ModelSettings].jsonCodec.decode(Schema[ModelSettings].jsonCodec.encodeToString(settings)),
      Right(settings)
    )
    val listed = ListedModels(5L, Vector(ListedModel("m", Some(10L), Vector("low"))))
    assertEquals(
      Schema[ListedModels].jsonCodec.decode(Schema[ListedModels].jsonCodec.encodeToString(listed)),
      Right(listed)
    )
  }

  test("Providers: the reply of GET /models gives each model with its window and its levels") {
    val text = """{"data":[{"id":"deepseek-flash","context_window":1048576,""" +
      """"effort":{"supported_levels":["low","high","max"],"default_level":"high"}},""" +
      """{"id":"owner/m","max_model_len":32768,"reasoning_effort_levels":["low","high"]},{"id":""},{"object":"x"}]}"""
    val listed = ListedModels.parse(text, 7L)
    assertEquals(
      listed,
      Right(ListedModels(
        7L,
        Vector(
          ListedModel("deepseek-flash", Some(1048576L), Vector("low", "high", "max")),
          ListedModel("owner/m", Some(32768L), Vector("low", "high"))
        )
      ))
    )
    assertEquals(listed.toOption.flatMap(_.find("m")).map(_.id), Some("owner/m"))
    assert(ListedModels.parse("not json", 1L).isLeft)
    assert(ListedModels.parse("""{"object":"list"}""", 1L).isLeft)
  }

  private def withFolder[A](run: Path => A): A =
    val dir = Files.createTempDirectory("provider-laws")
    try run(dir)
    finally Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p): Unit)

  test("Providers: the store writes each changed file, reads the same catalog, and a provider file is for the owner") {
    withFolder { dir =>
      val store = ProviderStore(dir)
      assert(!store.initialized)
      val catalog = ModelCatalog(
        Map("lab" -> ProviderFile(url, key = Some("FAKE-KEY"), models = Map("m" -> ModelEntry(enabled = true)))),
        Map("lab" -> ListedModels(3L, Vector(ListedModel("m")))),
        ModelSettings(Some(ModelPair("lab", "m")))
      )
      assertEquals(store.save(ModelCatalog(), catalog), Right(()))
      assert(store.initialized)
      assertEquals(store.read(), (catalog, Vector.empty))
      val mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(store.providerPath("lab")))
      assertEquals(mode, "rw-------")
      assertEquals(PosixFilePermissions.toString(Files.getPosixFilePermissions(store.providersDir)), "rwx------")
      // A removed provider loses its file and its cache.
      val none = catalog.copy(providers = Map.empty, listed = Map.empty, settings = ModelSettings())
      assertEquals(store.save(catalog, none), Right(()))
      assertEquals(store.read(), (none, Vector.empty))
      assert(!Files.exists(store.cachePath("lab")))
    }
  }

  test("Providers: a provider file that is not right is a problem with its name, and the problem shows no key") {
    withFolder { dir =>
      val store = ProviderStore(dir)
      Files.createDirectories(store.providersDir)
      Files.writeString(store.providerPath("lab"), """{"url": "https://fake.test", "key": "FAKE-KEY-IN-FILE""""): Unit
      Files.writeString(store.providerPath("Bad"), """{"url": "https://fake.test"}"""): Unit
      Files.writeString(store.providerPath("ok"), """{"url": "https://fake.test"}"""): Unit
      val (catalog, problems) = store.read()
      assertEquals(catalog.names, Vector("ok"))
      assertEquals(problems.size, 2, problems.mkString("\n"))
      assert(problems.exists(_.startsWith("providers/lab.json")), problems.mkString("\n"))
      assert(problems.exists(_.startsWith("providers/Bad.json")), problems.mkString("\n"))
      problems.foreach(p => assert(!p.contains("FAKE-KEY-IN-FILE"), p))
    }
  }

  test("Providers: a provider file that fails the checks is in broken, with its path and its problem, and no key") {
    withFolder { dir =>
      val store = ProviderStore(dir)
      Files.createDirectories(store.providersDir)
      Files.writeString(store.providerPath("lab"), """{"url": "ftp://fake.test", "key": "FAKE-KEY-IN-FILE"}"""): Unit
      Files.writeString(store.providerPath("odd"), """{"url": "https://fake.test", "key": "FAKE-KEY-IN-FILE""""): Unit
      Files.writeString(store.providerPath("ok"), """{"url": "https://fake.test"}"""): Unit
      val (catalog, _) = store.read()
      assertEquals(catalog.names, Vector("ok"))
      assertEquals(catalog.broken.keySet, Set("lab", "odd"))
      assert(
        catalog.broken("lab").startsWith(s"${store.shownPath("lab")}: The URL of lab is not right"),
        catalog.broken
      )
      assert(catalog.broken("odd").startsWith(s"${store.shownPath("odd")} is not right"), catalog.broken)
      catalog.broken.values.foreach(p => assert(!p.contains("FAKE-KEY-IN-FILE"), p))
    }
  }

  test("Providers: removeProvider of a provider whose file fails the checks deletes its file and its cache") {
    withFolder { dir =>
      val store = ProviderStore(dir)
      assertEquals(store.save(ModelCatalog(), ModelCatalog(Map("lab" -> ProviderFile(url)))), Right(()))
      assertEquals(
        store.save(ModelCatalog(), ModelCatalog(listed = Map("lab" -> ListedModels(1L, Vector.empty)))),
        Right(())
      )
      Files.writeString(store.providerPath("lab"), """{"url": "ftp://fake.test"}"""): Unit
      val (before, _) = store.read()
      val after       = before.removeProvider("lab")
      assertEquals(after.map(_.broken), Right(Map.empty[String, String]))
      assertEquals(store.save(before, after.toOption.get), Right(()))
      assert(!Files.exists(store.providerPath("lab")) && !Files.exists(store.cachePath("lab")))
      assertEquals(store.read(), (ModelCatalog(), Vector.empty))
      // A provider that holds the default stays (rule 9), also when its file fails the checks.
      val held = before.copy(settings = ModelSettings(Some(ModelPair("lab", "m"))))
      assert(held.removeProvider("lab").isLeft)
    }
  }

  test("Providers: each other edit of a provider whose file fails the checks names the file and its problem") {
    val problem = "/fake/home/providers/lab.json: The URL of lab is not right."
    val catalog = ModelCatalog(broken = Map("lab" -> problem))
    val edits   = Vector[Edit](
      _.withUrl("lab", url),
      _.withKey("lab", "FAKE-KEY"),
      _.withKeyEnv("lab", "FAKE_VARIABLE"),
      _.withHeader("lab", "X-Fake", "FAKE-VALUE"),
      _.withHeaderEnv("lab", "X-Fake", "FAKE_VARIABLE"),
      _.withoutHeader("lab", "X-Fake"),
      _.withProviderEnabled("lab", true),
      _.add("lab", "m"),
      _.addProvider("lab", url, None)
    )
    val words = "The file of the provider lab fails the checks: /fake/home/providers/lab.json: The URL of lab is not " +
      "right. Fix the file, or type /providers remove lab to delete it."
    edits.foreach(edit => assertEquals(edit(catalog), Left(words)))
    assertEquals(catalog.resolve(ModelPair("lab", "m")), Left(words))
    assertEquals(catalog.provider("lab"), Left(words))
  }

  // ── The import of the `.env` files (9) ──

  private def deepseek: Map[String, String] =
    Map(
      "OPENAI_BASE_URL"       -> "https://api.deepseek.com",
      "OPENAI_API_KEY"        -> "FAKE-DS-KEY",
      "DSPY_MODEL"            -> "deepseek-flash",
      "DSPY_NATIVE_REASONING" -> "true",
      "DSPY_EXCHANGES"        -> "1"
    )

  test("Providers: the import makes a provider of each .env.NAME, and a .env with a twin gives only the default") {
    val lab = Map(
      "OPENAI_BASE_URL"       -> "https://lab.fake.test/v1",
      "OPENAI_API_KEY"        -> "FAKE-LAB-KEY",
      "DSPY_MODEL"            -> "lab-model",
      "DSPY_SUMMARY_OPTIONS"  -> """{"temperature": 0}""",
      "DSPY_CONTEXT_WINDOW"   -> "4096",
      "DSPY_REASONING_EFFORT" -> "high"
    )
    val result = EnvImport.of(Vector("" -> deepseek, "deepseek" -> deepseek, "lab" -> lab), Set.empty, url)
    assertEquals(result.providers.map(_._1), Vector("deepseek", "lab"))
    assertEquals(result.defaultModel, Some(ModelPair("deepseek", "deepseek-flash")))
    val ds = result.providers.toMap.apply("deepseek")
    assertEquals(ds.url, "https://api.deepseek.com")
    assertEquals(ds.key, Some("FAKE-DS-KEY"))
    assertEquals(ds.models, Map("deepseek-flash" -> ModelEntry(enabled = true, nativeReasoning = Some(true))))
    val labEntry = result.providers.toMap.apply("lab").models("lab-model")
    assertEquals(labEntry.summaryOptions, Some(Map("temperature" -> Json.Number(0))))
    assertEquals(labEntry.window, Some(4096L))
    assertEquals(labEntry.options, Map(ModelCatalog.EffortKey -> Json.String("high")))
    val catalog = result.into(ModelCatalog())
    assertEquals(catalog.startModel, Some(ModelPair("deepseek", "deepseek-flash")))
  }

  test("Providers: the import gives a .env with no twin the provider default, and skips a name that has a file") {
    val alone = EnvImport.of(Vector("" -> deepseek), Set.empty, url)
    assertEquals(alone.providers.map(_._1), Vector("default"))
    assertEquals(alone.defaultModel, Some(ModelPair("default", "deepseek-flash")))
    val skipped = EnvImport.of(Vector("deepseek" -> deepseek, "Bad" -> deepseek), Set("deepseek"), url)
    assertEquals(skipped.providers, Vector.empty)
    assertEquals(skipped.notes.size, 2, skipped.notes.mkString("\n"))
    val noUrl = EnvImport.of(Vector("openai" -> Map("OPENAI_API_KEY" -> "FAKE-KEY")), Set.empty, url)
    assertEquals(noUrl.providers.map(_._2.url), Vector(url))
    val badJson = EnvImport.of(Vector("x" -> Map("DSPY_SUMMARY_OPTIONS" -> "[1]")), Set.empty, url)
    assertEquals(badJson.providers, Vector.empty)
    assertEquals(EnvImport.of(Vector.empty, Set.empty, url), EnvImport(Vector.empty, None, Vector.empty))
    // The default of an import does not replace a default of the catalog.
    val before = ModelCatalog(
      Map("lab" -> ProviderFile(url, models = Map("m" -> ModelEntry(enabled = true)))),
      settings = ModelSettings(Some(ModelPair("lab", "m")))
    )
    assertEquals(alone.into(before).settings, before.settings)
  }
