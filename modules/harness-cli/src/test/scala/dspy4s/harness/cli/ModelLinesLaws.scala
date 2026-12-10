package dspy4s.harness.cli

import dspy4s.harness.{Secrets, Support}
import dspy4s.harness.host.{
  ProviderConnection,
  ListedModel,
  ListedModels,
  ModelCatalog,
  ModelEntry,
  ModelPair,
  ModelResolver,
  ModelSettings,
  ProviderFile,
  ProviderStore
}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*
import org.jline.terminal.Terminal
import org.jline.terminal.impl.ExternalTerminal
import zio.blocks.schema.json.Json

import java.io.{BufferedReader, ByteArrayInputStream, ByteArrayOutputStream, PipedReader, PipedWriter, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The laws of the lines `/model`, `/models` and `/providers` of the client (docs/code-harness/PROVIDERS.md, 6 and 10),
  * on the provider files of a temporary folder and a fake `GET /models`.
  */
class ModelLinesLaws extends munit.FunSuite:

  private val keyA    = "sk-fake-key-aaaa1111"
  private val headerA = "hv-fake-header-aaaa1111"
  private val keyB    = "sk-fake-key-bbbb2222"
  private val headerB = "hv-fake-header-bbbb2222"
  private val env     = Map("FAKE_B_KEY" -> keyB, "FAKE_B_HEADER" -> headerB)

  /** 2023-11-14 22:13:20 UTC. */
  private val Clock = 1_700_000_000_000L

  private def effort(level: String): Map[String, Json] = Map(ModelCatalog.EffortKey -> Json.String(level))

  /** Three providers. `a` holds the default `a/m1`, a key and a header in its file, a model that is not enabled (`m2`),
    * and a cache with a model that has no entry (`m3`). `b` takes its key and its header from variables. `c` is not
    * enabled.
    */
  private val start = ModelCatalog(
    providers = Map(
      "a" -> ProviderFile(
        "http://127.0.0.1:9/a",
        key = Some(keyA),
        headers = Map("X-Fake-A" -> headerA),
        models = Map(
          "m1" -> ModelEntry(enabled = true, nativeReasoning = Some(true), window = Some(64_000L)),
          "m2" -> ModelEntry()
        )
      ),
      "b" -> ProviderFile(
        "http://127.0.0.1:9/b",
        keyEnv = Some("FAKE_B_KEY"),
        headersEnv = Map("X-Fake-B" -> "FAKE_B_HEADER"),
        models =
          Map("m4" -> ModelEntry(enabled = true, nativeReasoning = Some(true)), "m5" -> ModelEntry(enabled = true))
      ),
      "c" -> ProviderFile("http://127.0.0.1:9/c", enabled = false, models = Map("m6" -> ModelEntry(enabled = true)))
    ),
    listed = Map(
      "a" -> ListedModels(
        Clock,
        Vector(ListedModel("m1", Some(128_000L), Vector("low", "high")), ListedModel("m3", Some(32_000L)))
      ),
      "b" -> ListedModels(Clock, Vector(ListedModel("m4", None, Vector("high")), ListedModel("m5")))
    ),
    settings = ModelSettings(Some(ModelPair("a", "m1")))
  )

  /** The reply of `GET /models` of `a`. Each other provider fails. */
  private val listedA =
    """{"data":[{"id":"m1","context_window":100000,"reasoning_effort_levels":["low","medium","high"]},{"id":"m7"}]}"""

  private final case class Desked(
      desk   : ModelDesk,
      store  : ProviderStore,
      secrets: Secrets,
      clock  : AtomicLong,
      fetched: ConcurrentLinkedQueue[ProviderConnection]
  ):
    def catalog: ModelCatalog = store.read()._1

  /** A desk on the files of `start` in a temporary folder, with the secrets of the files as the client has them. */
  private def withDesk(check: Desked => Unit): Unit =
    val dir = Files.createTempDirectory("model-lines-laws-")
    try
      val store = ProviderStore(dir)
      assertEquals(store.save(ModelCatalog(), start), Right(()))
      val resolver                                                      = ModelResolver(store, env)
      val secrets                                                       = Secrets(resolver.secrets.toMap)
      val clock                                                         = AtomicLong(Clock)
      val fetched                                                       = ConcurrentLinkedQueue[ProviderConnection]()
      def fetch(connection: ProviderConnection): Either[String, String] =
        fetched.add(connection): Unit
        if connection.url.endsWith("/a") then Right(listedA) else Left("FAKE-STATUS-500")
      val desk = ModelDesk(store, resolver, env, secrets, fetch, () => clock.get, ZoneOffset.UTC)
      check(Desked(desk, store, secrets, clock, fetched))
    finally
      Using.resource(Files.walk(dir))(_.iterator.asScala.toVector).reverse.foreach(p => Files.deleteIfExists(p): Unit)

  private def masked(answer: String): Answers = Answers(masks = true, _ => Some(answer), _ => false)

  // ── The lines (6) ──

  test("Model lines: each form of /model, /models and /providers parses to its line, and each other form is unknown") {
    val forms = Vector(
      "/model"                                     -> Line.Model(None),
      "/model a/m1"                                -> Line.Model(Some("a/m1")),
      "/models"                                    -> Line.Models(ModelsLine.Visible),
      "/models --all"                              -> Line.Models(ModelsLine.All),
      "/models enable m1 b/m4"                     -> Line.Models(ModelsLine.Enable(Vector("m1", "b/m4"))),
      "/models disable m1"                         -> Line.Models(ModelsLine.Disable(Vector("m1"))),
      "/models add a m9"                           -> Line.Models(ModelsLine.Add("a", "m9")),
      "/models refresh"                            -> Line.Models(ModelsLine.Refresh(None)),
      "/models refresh a"                          -> Line.Models(ModelsLine.Refresh(Some("a"))),
      "/models default m1"                         -> Line.Models(ModelsLine.Default("m1")),
      "/providers"                                 -> Line.Providers(ProvidersLine.Show),
      "/providers add d http://fake.invalid/v1"    -> Line.Providers(ProvidersLine.Add("d", "http://fake.invalid/v1")),
      "/providers key a"                           -> Line.Providers(ProvidersLine.Key("a")),
      "/providers key a env FAKE_KEY"              -> Line.Providers(ProvidersLine.KeyEnv("a", "FAKE_KEY")),
      "/providers url a http://fake.invalid/v2"    -> Line.Providers(ProvidersLine.Url("a", "http://fake.invalid/v2")),
      "/providers header a X-Fake"                 -> Line.Providers(ProvidersLine.Header("a", "X-Fake")),
      "/providers header a X-Fake env FAKE_HEADER" ->
        Line.Providers(ProvidersLine.HeaderEnv("a", "X-Fake", "FAKE_HEADER")),
      "/providers header a X-Fake remove" -> Line.Providers(ProvidersLine.HeaderRemove("a", "X-Fake")),
      "/providers enable a"               -> Line.Providers(ProvidersLine.Enable("a", on = true)),
      "/providers disable a"              -> Line.Providers(ProvidersLine.Enable("a", on = false)),
      "/providers remove a"               -> Line.Providers(ProvidersLine.Remove("a")),
      "/providers import"                 -> Line.Providers(ProvidersLine.Import)
    )
    forms.foreach((line, wanted) => assertEquals(parseLine(line), wanted, line))
    Vector(
      "/model a b",
      "/models enable",
      "/models add a",
      "/models refresh a b",
      "/models default",
      "/models list",
      "/providers key",
      "/providers key a env",
      "/providers header a",
      "/providers import now",
      "/providers list a"
    ).foreach { line =>
      parseLine(line) match
        case Line.Unknown(_) => ()
        case other           => fail(s"$line parses to $other")
    }
  }

  test("Model lines: --model NAME goes with a session, and not with --list or --inspect") {
    val home = java.nio.file.Path.of("/tmp/fake-home")
    val here = java.nio.file.Path.of("/tmp")
    assertEquals(CliArgs.parse(Vector("--model", "b/m4"), home, here).map(_.model), Right(Some("b/m4")))
    Vector(Vector("--list", "--model", "m1"), Vector("--inspect", "--model", "m1")).foreach(args =>
      assert(CliArgs.parse(args, home, here).isLeft, args.toString)
    )
  }

  // ── /model (6.1) ──

  test("/model: the text names the model of the session, its options, and the enabled models of each provider") {
    withDesk { d =>
      assertEquals(
        d.desk.modelText(ModelChoice("m1", effort("high"), "a")),
        """The model of the session is a/m1 with reasoning_effort "high".
          |The enabled models:
          |  a: m1 (this session)
          |  b: m4, m5
          |Type /model NAME to change the model of the next steps.""".stripMargin
      )
      assert(d.desk.modelText(ModelChoice(
        "m6",
        Map.empty,
        "c"
      )).startsWith("The model of the session is c/m6 (not enabled)."))
      // A provider that is gone gives the error of its next call (rule 6).
      assert(
        d.desk.modelText(ModelChoice("q", Map.empty, "zz")).startsWith(
          "The model of the session is zz/q. The provider zz does not exist. Type /model to pick another model."
        ),
        d.desk.modelText(ModelChoice("q", Map.empty, "zz"))
      )
    }
  }

  test(
    "/model: NAME with the same pair changes nothing (rule 4), and another pair keeps the effort only for a known level (rule 7)"
  ) {
    withDesk { d =>
      val high = ModelChoice("m1", effort("high"), "a")
      assertEquals(d.desk.switch("m1", high), Right(ModelSwitch(None, "The session already uses a/m1.")))
      assertEquals(d.desk.switch("a/m1", high), Right(ModelSwitch(None, "The session already uses a/m1.")))
      // An old choice with no provider finds its pair by the name.
      assertEquals(d.desk.switch("a/m1", ModelChoice("m1", Map.empty)).map(_.choice), Right(None))
      assertEquals(
        d.desk.switch("m4", high),
        Right(ModelSwitch(
          Some(ModelChoice("m4", effort("high"), "b")),
          "The model is now b/m4. The next step uses it."
        ))
      )
      // The cache of b lists no level medium for m4, so the start effort of its entry applies.
      assertEquals(
        d.desk.switch("b/m4", ModelChoice("m1", effort("medium"), "a")).map(_.choice),
        Right(Some(ModelChoice("m4", effort(ModelCatalog.DefaultEffort), "b")))
      )
      // A model with no effort gets no effort.
      assertEquals(d.desk.switch("m5", high).map(_.choice), Right(Some(ModelChoice("m5", Map.empty, "b"))))
      // The levels of rule 7 are the levels that /reasoning takes: `none` and the levels of the cache, or the common
      // levels when the cache lists none for the model.
      assertEquals(
        d.desk.switch("b/m4", ModelChoice("m1", effort(Effort.Off), "a")).map(_.choice),
        Right(Some(ModelChoice("m4", effort(Effort.Off), "b")))
      )
      val withM8 = d.catalog.copy(providers =
        d.catalog.providers.updated(
          "b",
          d.catalog.providers("b").copy(models =
            d.catalog.providers("b").models.updated("m8", ModelEntry(enabled = true, nativeReasoning = Some(true)))
          )
        )
      )
      assertEquals(d.store.save(d.catalog, withM8), Right(()))
      assertEquals(
        d.desk.switch("m8", ModelChoice("m1", effort("medium"), "a")).map(_.choice),
        Right(Some(ModelChoice("m8", effort("medium"), "b")))
      )
      // A known model that is not visible gives the lines that enable it. An unknown name gives the general error.
      Vector(
        "m6" -> "c/m6 is not enabled. Type /providers enable c first.",
        "m2" -> "a/m2 is not enabled. Type /models enable a/m2 first.",
        "m3" -> "a/m3 is not enabled. Type /models enable a/m3 first.",
        "zz" -> "No enabled model is named zz. Type /models --all to see each model."
      ).foreach((name, error) => assertEquals(d.desk.switch(name, high), Left(error), name))
    }
  }

  test(
    "/model: the facts of a model take the window of its entry first, then of the cache, and the levels of the cache"
  ) {
    withDesk { d =>
      assertEquals(d.desk.facts(ModelChoice("m1", Map.empty, "a")), ModelFacts(Some(64_000L), Vector("low", "high")))
      assertEquals(d.desk.facts(ModelChoice("m3", Map.empty, "a")), ModelFacts(Some(32_000L), Vector.empty))
      assertEquals(d.desk.facts(ModelChoice("m4", Map.empty, "b")), ModelFacts(None, Vector("high")))
      assertEquals(d.desk.facts(ModelChoice("", Map.empty)), ModelFacts.unknown)
      assertEquals(d.desk.names, Vector("a/m1", "b/m4", "b/m5", "m1", "m4", "m5"))
      // The picker gets the same facts, and a mark on the model of the session.
      assertEquals(
        d.desk.pickItems(ModelChoice("m4", Map.empty, "b")),
        Vector(
          ModelItem(ModelPair("a", "m1"), "window 64,000 tokens, levels low high", current = false),
          ModelItem(ModelPair("b", "m4"), "levels high", current = true),
          ModelItem(ModelPair("b", "m5"), "", current = false)
        )
      )
    }
  }

  test("/model: NAME with no cache entry refreshes its provider first, so the levels of the list apply (6.1)") {
    withDesk { d =>
      // The provider a loses its cache, so a/m1 has no cache entry. Its list now gives m1 the level max only.
      assertEquals(d.store.save(d.catalog, d.catalog.copy(listed = d.catalog.listed - "a")), Right(()))
      val asked                                                         = ConcurrentLinkedQueue[String]()
      def fetch(connection: ProviderConnection): Either[String, String] =
        asked.add(connection.url): Unit
        if connection.url.endsWith("/a") then Right("""{"data":[{"id":"m1","reasoning_effort_levels":["max"]}]}""")
        else Left("FAKE-STATUS-500")
      val desk =
        ModelDesk(d.store, ModelResolver(d.store, env), env, d.secrets, fetch, () => d.clock.get, ZoneOffset.UTC)
      val maxB4 = ModelChoice("m4", effort("max"), "b")
      // The check of a cell finds the pair, and fetches nothing (7).
      val handle = LogHandle(
        Vector.empty,
        SessionState.initial.edit(config = Support.config().copy(model = maxB4)),
        Map.empty,
        endAfter = false
      )
      val cells =
        ModelCommands(_ => Right(handle), desk.facts, ClientFacts.unknown, "/tmp/fake-home", (_, _) => "", Some(desk))
      assertEquals(cells.check(handle.id, "/model a/m1"), Right(()))
      assertEquals(asked.asScala.toVector, Vector.empty)
      // The change refreshes a first, so the effort max of the session stays: the list of a gives m1 that level.
      assertEquals(
        desk.switch("a/m1", maxB4),
        Right(ModelSwitch(Some(ModelChoice("m1", effort("max"), "a")), "The model is now a/m1. The next step uses it."))
      )
      assertEquals(asked.asScala.toVector, Vector("http://127.0.0.1:9/a"))
      assertEquals(d.catalog.listedOf(ModelPair("a", "m1")).map(_.levels), Some(Vector("max")))
      assertEquals(desk.facts(ModelChoice("m1", Map.empty, "a")).levels, Vector("max"))
      // A model with a cache entry needs no refresh.
      assert(desk.switch("b/m4", ModelChoice("m1", Map.empty, "a")).isRight)
      assertEquals(asked.size, 1)
      // A refresh that fails keeps no cache entry, and the note tells it: the common levels apply.
      assertEquals(d.store.save(d.catalog, d.catalog.copy(listed = d.catalog.listed - "b")), Right(()))
      assertEquals(
        desk.switch("b/m4", ModelChoice("m1", effort("max"), "a")),
        Right(
          ModelSwitch(
            Some(ModelChoice("m4", effort(ModelCatalog.DefaultEffort), "b")),
            "The model is now b/m4. The next step uses it.",
            Some(
              "The refresh of the provider b failed: FAKE-STATUS-500. The cache has no entry for b/m4, so /reasoning " +
                "takes the common levels."
            )
          )
        )
      )
      assertEquals(asked.size, 2)
      // A cell gets the text and the note, and the session gets the change.
      assertEquals(
        cells.run(handle.id, "/model a/m1"),
        Right("The model is now a/m1. The next step uses it.")
      )
      assertEquals(handle.ran.asScala.toVector, Vector(Command.ChangeModel(ModelChoice("m1", effort("max"), "a"))))
    }
  }

  test("/model: the facts keep a catalog for at most 1 s, and a change of the desk shows at once") {
    withDesk { d =>
      val m1 = ModelChoice("m1", Map.empty, "a")
      assertEquals(d.desk.facts(m1).window, Some(64_000L))
      // Another client writes a new window.
      val other = start.copy(providers =
        start.providers.updated(
          "a",
          start.providers("a").copy(models =
            start.providers("a").models.updated(
              "m1",
              ModelEntry(enabled = true, nativeReasoning = Some(true), window = Some(8_000L))
            )
          )
        )
      )
      assertEquals(d.store.save(d.catalog, other), Right(()))
      d.clock.addAndGet(999L): Unit
      assertEquals(d.desk.facts(m1).window, Some(64_000L))
      d.clock.addAndGet(1L): Unit
      assertEquals(d.desk.facts(m1).window, Some(8_000L))
      assert(!d.desk.names.contains("a/m3"), d.desk.names.toString)
      assert(d.desk.models(ModelsLine.Enable(Vector("m3"))).isRight)
      assert(d.desk.names.contains("a/m3"), d.desk.names.toString)
    }
  }

  // ── /models (6.2) ──

  test(
    "/models: the view shows the enabled models of each enabled provider, and --all each known model with its state"
  ) {
    withDesk { d =>
      assertEquals(
        d.desk.models(ModelsLine.Visible),
        Right(
          """a
            |  m1, window 64,000 tokens, levels low high
            |b
            |  m4, levels high
            |  m5""".stripMargin
        )
      )
      assertEquals(
        d.desk.models(ModelsLine.All),
        Right(
          """a
            |  m1  enabled, window 64,000 tokens, levels low high
            |  m2  not enabled, not listed
            |  m3  not enabled, window 32,000 tokens
            |b
            |  m4  enabled, levels high
            |  m5  enabled
            |c (not enabled)
            |  m6  enabled""".stripMargin
        )
      )
    }
  }

  test("/models: enable, disable, add and default change the files, and the default model stays enabled (rule 9)") {
    withDesk { d =>
      assertEquals(d.desk.models(ModelsLine.Enable(Vector("m3"))), Right("Enabled: a/m3. Type /model NAME to use one."))
      assert(d.catalog.entry(ModelPair("a", "m3")).exists(_.enabled))
      assertEquals(
        d.desk.models(ModelsLine.Disable(Vector("m1"))),
        Left("a/m1 is the default model. Set another default first with /models default NAME.")
      )
      assertEquals(
        d.desk.models(ModelsLine.Disable(Vector("m5"))),
        Right("Not enabled: b/m5. A session that uses one of them keeps it.")
      )
      assert(d.catalog.entry(ModelPair("b", "m5")).exists(!_.enabled))
      assertEquals(d.desk.models(ModelsLine.Add("a", "m9")), Right("The model a/m9 is added and enabled."))
      assert(d.catalog.isVisible(ModelPair("a", "m9")))
      assert(d.desk.models(ModelsLine.Add("zz", "m9")).isLeft)
      assertEquals(d.desk.models(ModelsLine.Default("m4")), Right("The default model of a new session is now b/m4."))
      assertEquals(d.catalog.settings.defaultModel, Some(ModelPair("b", "m4")))
      assertEquals(
        d.desk.models(ModelsLine.Default("m2")),
        Left("a/m2 is not enabled. Type /models enable a/m2 first.")
      )
    }
  }

  test("/models: refresh changes only the cache (rule 1), and a provider that fails keeps its cache") {
    withDesk { d =>
      val before = d.catalog
      assertEquals(
        d.desk.models(ModelsLine.Refresh(None)),
        Right("The provider a lists 2 models.\nThe refresh of the provider b failed: FAKE-STATUS-500")
      )
      val after = d.catalog
      assertEquals(after.providers, before.providers)
      assertEquals(after.settings, before.settings)
      assertEquals(after.listed("a").models.map(_.id), Vector("m1", "m7"))
      assertEquals(after.listed("b"), before.listed("b"))
      // Each provider gets its own key and headers, and the provider that is not enabled gets no call.
      assertEquals(
        d.fetched.asScala.toVector.sortBy(_.url),
        Vector(
          ProviderConnection("http://127.0.0.1:9/a", Some(keyA), Map("X-Fake-A" -> headerA)),
          ProviderConnection("http://127.0.0.1:9/b", Some(keyB), Map("X-Fake-B" -> headerB))
        )
      )
      assertEquals(
        d.desk.models(ModelsLine.Refresh(Some("zz"))),
        Left("The provider zz does not exist. Type /providers to see each one.")
      )
    }
  }

  // ── /providers (6.3) ──

  test("/providers: the view shows each provider with no key and no value of a header") {
    withDesk { d =>
      val text = d.desk.providers(ProvidersLine.Show, Answers.none)
      assertEquals(
        text,
        Right(
          """a  http://127.0.0.1:9/a  enabled, 1 enabled model, refreshed 2023-11-14 22:13, key set, headers X-Fake-A
            |b  http://127.0.0.1:9/b  enabled, 2 enabled models, refreshed 2023-11-14 22:13, key from FAKE_B_KEY, headers X-Fake-B
            |c  http://127.0.0.1:9/c  not enabled, 1 enabled model, not refreshed, no key""".stripMargin
        )
      )
      Vector(keyA, headerA, keyB, headerB).foreach(secret => assert(!text.merge.contains(secret), secret))
    }
  }

  test("/providers: add asks for the key in the line editor, and the plain console makes a provider with no key") {
    withDesk { d =>
      val plain = d.desk.providers(ProvidersLine.Add("d", "http://127.0.0.1:9/d"), Answers.none)
      assertEquals(
        plain,
        Right(
          "The provider d is added. The refresh of the provider d failed: FAKE-STATUS-500. Type /models --all to see " +
            "its models, and /models enable NAME to enable them."
        )
      )
      assertEquals(d.catalog.providers.get("d"), Some(ProviderFile("http://127.0.0.1:9/d")))
      val key   = "sk-fake-key-eeee5555"
      val asked = d.desk.providers(ProvidersLine.Add("e", "http://127.0.0.1:9/e"), masked(s" $key "))
      assert(asked.exists(!_.contains(key)), asked.toString)
      assertEquals(d.catalog.providers.get("e").flatMap(_.key), Some(key))
      assertEquals(d.secrets.values.get("provider e key"), Some(key))
      assert(d.fetched.asScala.exists(_.key.contains(key)))
      // The person ends the read of the key, so no provider comes.
      assertEquals(
        d.desk.providers(ProvidersLine.Add("f", "http://127.0.0.1:9/f"), Answers(true, _ => None, _ => false)),
        Left("The client made no provider.")
      )
      assert(!d.catalog.providers.contains("f"))
      assertEquals(
        d.desk.providers(ProvidersLine.Add("a", "http://127.0.0.1:9/a"), Answers.none),
        Left("The provider a exists already.")
      )
    }
  }

  test("/providers: key is refused in the plain console, and the masked line writes the key and masks it at once") {
    withDesk { d =>
      assertEquals(
        d.desk.providers(ProvidersLine.Key("a"), Answers.none),
        Left("Type the key in the line editor, or use /providers key a env VARIABLE.")
      )
      val key = "sk-fake-key-aaaa9999"
      assertEquals(
        d.desk.providers(ProvidersLine.Key("a"), masked(key)),
        Right("The provider a has a new key. The next call uses it.")
      )
      assertEquals(d.catalog.providers("a").key, Some(key))
      // The old key keeps its mask, so a text with it still gets the mask.
      assertEquals(d.secrets.maskText(s"$keyA $key"), "«secret:provider a key» «secret:provider a key (new)»")
      assertEquals(d.desk.providers(ProvidersLine.Key("a"), masked("  ")), Left("The key did not change."))
      val asked = AtomicInteger(0)
      val count = Answers(
        true,
        _ =>
          asked.incrementAndGet(): Unit; Some(key)
        ,
        _ => false
      )
      assert(d.desk.providers(ProvidersLine.Key("zz"), count).isLeft)
      assertEquals(asked.get, 0)
      assertEquals(
        d.desk.providers(ProvidersLine.KeyEnv("a", "FAKE_B_KEY"), Answers.none),
        Right("The provider a takes its key from the variable FAKE_B_KEY.")
      )
      assertEquals((d.catalog.providers("a").key, d.catalog.providers("a").keyEnv), (None, Some("FAKE_B_KEY")))
      assert(
        d.desk.providers(ProvidersLine.KeyEnv("a", "FAKE_NONE"), Answers.none).exists(
          _.endsWith(
            "The variable FAKE_NONE has no value now, so each call of the provider a fails until the client starts with it."
          )
        )
      )
    }
  }

  test("/providers: header with a masked value, a value from a variable, and a removal in both fields") {
    withDesk { d =>
      assertEquals(
        d.desk.providers(ProvidersLine.Header("a", "X-Fake-N"), Answers.none),
        Left("Type the value in the line editor, or use /providers header a X-Fake-N env VARIABLE.")
      )
      val value = "hv-fake-header-nnnn5555"
      assertEquals(
        d.desk.providers(ProvidersLine.Header("a", "X-Fake-N"), masked(value)),
        Right("The provider a sends the header X-Fake-N. The next call uses it.")
      )
      assertEquals(d.catalog.providers("a").headers.get("X-Fake-N"), Some(value))
      assertEquals(d.secrets.values.get("provider a header X-Fake-N"), Some(value))
      assert(d.desk.providers(ProvidersLine.HeaderEnv("a", "X-Fake-A", "FAKE_B_HEADER"), Answers.none).isRight)
      val moved = d.catalog.providers("a")
      assertEquals((moved.headers.get("X-Fake-A"), moved.headersEnv.get("X-Fake-A")), (None, Some("FAKE_B_HEADER")))
      assertEquals(
        d.desk.providers(ProvidersLine.HeaderRemove("a", "x-fake-a"), Answers.none),
        Right("The provider a sends no header x-fake-a.")
      )
      assert(!d.catalog.providers("a").headersEnv.contains("X-Fake-A"))
      assertEquals(
        d.desk.providers(ProvidersLine.HeaderRemove("a", "x-fake-a"), Answers.none),
        Left("The provider a has no header x-fake-a.")
      )
    }
  }

  test("/providers: enable, disable, url and remove; the provider of the default stays, and a removal asks first") {
    withDesk { d =>
      val hint = "Set another default first with /models default NAME."
      assertEquals(
        d.desk.providers(ProvidersLine.Enable("a", on = false), Answers.none),
        Left(s"The provider a holds the default model a/m1. $hint")
      )
      assertEquals(
        d.desk.providers(ProvidersLine.Enable("b", on = false), Answers.none),
        Right("The provider b is not enabled. A session that uses one of its models keeps it.")
      )
      assert(!d.catalog.providers("b").enabled)
      assertEquals(
        d.desk.providers(ProvidersLine.Enable("b", on = true), Answers.none),
        Right("The provider b is enabled.")
      )
      assertEquals(
        d.desk.providers(ProvidersLine.Url("a", " http://127.0.0.1:9/a2 "), Answers.none),
        Right("The provider a has the URL http://127.0.0.1:9/a2. The next call uses it.")
      )
      val asked                             = AtomicInteger(0)
      def confirm(answer: Boolean): Answers =
        Answers(
          false,
          _ => None,
          _ =>
            asked.incrementAndGet(): Unit; answer
        )
      assertEquals(
        d.desk.providers(ProvidersLine.Remove("a"), confirm(true)),
        Left(s"The provider a holds the default model a/m1. $hint")
      )
      assertEquals(asked.get, 0)
      assertEquals(d.desk.providers(ProvidersLine.Remove("b"), confirm(false)), Left("The provider b stays."))
      assert(Files.exists(d.store.providerPath("b")))
      assert(d.desk.providers(ProvidersLine.Remove("b"), confirm(true)).isRight)
      assert(!Files.exists(d.store.providerPath("b")) && !Files.exists(d.store.cachePath("b")))
      assertEquals(asked.get, 2)
      assertEquals(d.desk.providers(ProvidersLine.Remove("zz"), confirm(true)), Left("The provider zz does not exist."))
    }
  }

  test("/providers: remove deletes a provider file that fails the checks, and another line names the file") {
    withDesk { d =>
      Files.writeString(d.store.providerPath("lab"), """{"url": "ftp://fake.test"}"""): Unit
      val problem = s"${d.store.shownPath("lab")}: The URL of lab is not right"
      val url     = d.desk.providers(ProvidersLine.Url("lab", "http://127.0.0.1:9/lab"), Answers.none)
      assert(url.left.exists(_.startsWith(s"The file of the provider lab fails the checks: $problem")), url)
      assert(url.left.exists(_.endsWith("Fix the file, or type /providers remove lab to delete it.")), url)
      val refresh = d.desk.models(ModelsLine.Refresh(Some("lab")))
      assert(refresh.left.exists(_.contains(problem)), refresh)
      // A line that asks for a key or a header names the file first, and asks for nothing.
      val asked  = AtomicInteger(0)
      val masked = Answers(
        true,
        _ =>
          asked.incrementAndGet(); Some("sk-fake-key-labb0000")
        ,
        _ => true
      )
      val lines = Vector(ProvidersLine.Key("lab"), ProvidersLine.Header("lab", "X-Fake-Lab"))
      lines.foreach { line =>
        val text = d.desk.providers(line, masked)
        assert(text.left.exists(_.startsWith(s"The file of the provider lab fails the checks: $problem")), text)
      }
      assertEquals(asked.get, 0)
      assertEquals(
        d.desk.providers(ProvidersLine.Remove("lab"), Answers(false, _ => None, _ => true)),
        Right(
          "The provider lab is deleted. A session that uses one of its models fails at its next call until it gets " +
            "another model."
        )
      )
      assert(!Files.exists(d.store.providerPath("lab")))
      assertEquals(d.store.read()._2, Vector.empty)
    }
  }

  test("/providers: import makes a provider of each .env file once, and masks each key that it reads") {
    withDesk { d =>
      assertEquals(d.desk.providers(ProvidersLine.Import, Answers.none), Right("The import found no .env file."))
      val key  = "sk-fake-key-ffff6666"
      val vars = s"OPENAI_BASE_URL=http://127.0.0.1:9/fake\nOPENAI_API_KEY=$key\nDSPY_MODEL=fake-model\n"
      Files.writeString(d.store.folder.resolve(".env.fake"), vars): Unit
      Files.writeString(d.store.folder.resolve(".env"), vars): Unit
      val text = d.desk.providers(ProvidersLine.Import, Answers.none)
      assertEquals(
        text,
        Right(
          "The import made the provider fake (http://127.0.0.1:9/fake).\n" +
            ".env gives no provider: it has the URL and the key of .env.fake."
        )
      )
      assert(d.catalog.isVisible(ModelPair("fake", "fake-model")))
      // The default of `start` stays.
      assertEquals(d.catalog.settings.defaultModel, Some(ModelPair("a", "m1")))
      assertEquals(d.secrets.values.get("provider fake key"), Some(key))
      assert(
        d.desk.providers(ProvidersLine.Import, Answers.none)
          .exists(_.contains(".env.fake gives no provider: the provider fake exists already.")),
        d.desk.providers(ProvidersLine.Import, Answers.none).toString
      )
    }
  }

  // ── The loop of the client and the cells (6 and 7) ──

  test("Model loop: /model NAME sends ChangeModel to the session, and /model and /models print the texts of the desk") {
    withDesk { d =>
      val choice  = ModelChoice("m1", effort("high"), "a")
      val state   = SessionState.initial.edit(config = Support.config().copy(model = choice))
      val handle  = LogHandle(Vector.empty, state, Map.empty, endAfter = false)
      val lines   = Vector("/model m4", "/model", "/model m1", "/models refresh zz", "/providers key a")
      val console = FakeConsole(lines.map(Typed.Text(_))*)
      assert(Cli.loop(
        handle,
        console,
        false,
        None,
        "",
        d.desk.facts,
        ClientFacts.unknown,
        _ => (),
        _ => None,
        Some(d.desk)
      ))
      assertEquals(handle.ran.asScala.toVector, Vector(Command.ChangeModel(ModelChoice("m4", effort("high"), "b"))))
      val printed = console.printed.asScala.toVector
      Vector(
        d.desk.modelText(choice),
        "The session already uses a/m1.",
        "The provider zz does not exist. Type /providers to see each one.",
        "Type the key in the line editor, or use /providers key a env VARIABLE."
      ).foreach(text => assert(printed.contains(text), s"$text\n${printed.mkString("\n")}"))
    }
  }

  test("Model loop: /model in a console with a terminal shows the picker, and sends the picked model as ChangeModel") {
    withDesk { d =>
      val state =
        SessionState.initial.edit(config = Support.config().copy(model = ModelChoice("m1", effort("high"), "a")))
      def loop(handle: LogHandle, console: ClientConsole): Boolean =
        Cli.loop(handle, console, false, None, "", d.desk.facts, ClientFacts.unknown, _ => (), _ => None, Some(d.desk))
      val picked = LogHandle(Vector.empty, state, Map.empty, endAfter = false)
      assert(loop(picked, PickingConsole("\u001b[B\r", Vector("/model"))))
      assertEquals(picked.ran.asScala.toVector, Vector(Command.ChangeModel(ModelChoice("m4", effort("high"), "b"))))
      // Ctrl-C ends the picker with no change.
      val kept    = LogHandle(Vector.empty, state, Map.empty, endAfter = false)
      val stopped = PickingConsole("\u0003", Vector("/model"))
      assert(loop(kept, stopped))
      assertEquals(kept.ran.asScala.toVector, Vector.empty)
      assert(stopped.printed.asScala.toVector.contains("The session keeps a/m1."), stopped.printed.toString)
    }
  }

  test(
    "Model loop: a ModelChanged after an Activated prints the new pair, and a change of the options prints the effort"
  ) {
    val log = Support.logOf(
      1000L,
      Entry.Activated(Support.versions, Support.config().copy(model = ModelChoice("m1", Map.empty, "a"))),
      Entry.ModelChanged(ModelChoice("m4", Map.empty, "b")),
      Entry.ModelChanged(ModelChoice("m4", effort("high"), "b"))
    )
    val out = ByteArrayOutputStream()
    Cli.loop(
      LogHandle(log, SessionState.initial, Map.empty),
      BufferedReader(PipedReader(PipedWriter())),
      PrintStream(out, true, UTF_8)
    ): Unit
    val text = out.toString(UTF_8)
    assert(text.contains("The model is now b/m4. The next step uses it."), text)
    assert(text.contains("The reasoning effort is now high. The next step uses it."), text)
  }

  test(
    "Model cells: /model, /models and /providers are views, /model NAME a change, and a /providers line with a word is refused"
  ) {
    withDesk { d =>
      val choice = ModelChoice("m1", Map.empty, "a")
      val handle = LogHandle(
        Vector.empty,
        SessionState.initial.edit(config = Support.config().copy(model = choice)),
        Map.empty,
        endAfter = false
      )
      val cells = ModelCommands(
        _ => Right(handle),
        d.desk.facts,
        ClientFacts.unknown,
        "/tmp/fake-home",
        (id, _) => s"FAKE-LINK ${id.value}",
        Some(d.desk)
      )
      def run(line: String): Either[String, String] = cells.run(handle.id, line)
      assertEquals(run("/model"), Right(d.desk.modelText(choice)))
      assertEquals(run("/models --all"), d.desk.models(ModelsLine.All))
      assertEquals(run("/providers"), d.desk.providers(ProvidersLine.Show, Answers.none))
      assertEquals(run("/model m5"), Right("The model is now b/m5. The next step uses it."))
      assertEquals(handle.ran.asScala.toVector, Vector(Command.ChangeModel(ModelChoice("m5", Map.empty, "b"))))
      assertEquals(
        run("/providers key a"),
        Left("/providers key a: only the person changes a provider. Tell the person to type the /providers line.")
      )
      assert(run("/models enable m3").isRight)
      assert(d.catalog.isVisible(ModelPair("a", "m3")))
    }
  }

  // The live session 3e49e531 (2026-12-03): a change line with an unknown model asked the person first, and failed
  // after /allow. The check runs the line on the files with no write, so the error comes before the approval.
  test("Model cells: the check of a change line finds its error before the approval, and changes nothing") {
    withDesk { d =>
      val choice = ModelChoice("m1", Map.empty, "a")
      val handle = LogHandle(
        Vector.empty,
        SessionState.initial.edit(config = Support.config().copy(model = choice)),
        Map.empty,
        endAfter = false
      )
      val cells = ModelCommands(
        _ => Right(handle),
        d.desk.facts,
        ClientFacts.unknown,
        "/tmp/fake-home",
        (_, _) => "",
        Some(d.desk)
      )
      val before                                    = d.catalog
      def check(line: String): Either[String, Unit] = cells.check(handle.id, line)
      assert(
        check("/models enable m3 a/zz").left.exists(_.startsWith("No known model is named a/zz.")),
        check("/models enable m3 a/zz")
      )
      assertEquals(check("/models enable m3"), Right(()))
      assert(check("/models disable m1").isLeft) // the default model stays enabled (rule 9)
      assert(check("/models add zz m9").isLeft)
      assert(check("/models default m2").isLeft)
      assert(check("/models refresh zz").isLeft)
      assertEquals(check("/models refresh a"), Right(()))
      assert(check("/model zz").isLeft)
      assertEquals(check("/model m4"), Right(()))
      assert(check("/reasoning turbo").isLeft)
      assertEquals(check("/reasoning high"), Right(()))
      assertEquals(check("/status"), Right(()))
      // A check writes no file, runs no refresh and sends no command.
      assertEquals(d.catalog, before)
      assertEquals(d.fetched.asScala.toVector, Vector.empty)
      assertEquals(handle.ran.asScala.toVector, Vector.empty)
    }
  }

  // ── The native reasoning of a model (PROVIDERS.md, 15.2) ──

  test("Native lines: a ReasoningProved gives the line of 15.2 in the plain lines and on the screen") {
    val path    = "~/.dspy4s/harness/providers/openai.json"
    val written = ReasoningProof("openai", "gpt-6-luna", ReasoningSign.Tokens(335L), path, wrote = true)
    val told    = written.copy(wrote = false)
    val text    = written.copy(sign = ReasoningSign.Text)
    val lines   = Vector(
      written ->
        ("openai/gpt-6-luna reasons on its own: a reply had 335 reasoning tokens. The client wrote " +
          """"nativeReasoning": true in ~/.dspy4s/harness/providers/openai.json."""),
      told ->
        ("openai/gpt-6-luna reasons on its own: a reply had 335 reasoning tokens, but " +
          """~/.dspy4s/harness/providers/openai.json says "nativeReasoning": false. Correct that line if the model """ +
          "reasons on its own."),
      text ->
        ("openai/gpt-6-luna reasons on its own: a reply had a reasoning text. The client wrote " +
          """"nativeReasoning": true in ~/.dspy4s/harness/providers/openai.json.""")
    )
    lines.foreach { (proof, words) =>
      val logged = Support.logOf(1000L, Entry.ReasoningProved(proof)).head
      assertEquals(entryText(logged), Some(words))
      val rows = Screen.after(Screen.empty, logged, Look(Detail.Compact, ReasoningView.Line, Glyphs.unicode))._2
      assert(rows.exists(_.plain.contains(words)), rows.map(_.plain).mkString("\n"))
      // A `false` in the file is a warning, because the person must correct it. A write of the client is a note.
      val tones = rows.flatMap(_.spans.map(_.tone)).toSet
      assertEquals(tones, Set(if proof.wrote then Tone.Dim else Tone.Warn), words)
    }
  }

/** A plain console whose `onTerminal` runs a picker on a terminal of streams with the keys `keys`. It reads `lines`,
  * and then the end.
  */
private final class PickingConsole(keys: String, lines: Vector[String]) extends ClientConsole:
  private val queue                          = ConcurrentLinkedQueue[Typed](lines.map(Typed.Text(_)).asJava)
  val printed: ConcurrentLinkedQueue[String] = ConcurrentLinkedQueue()

  def read(): Typed             = Option(queue.poll()).getOrElse(Typed.End)
  def print(text: String): Unit = printed.add(text): Unit

  override def onTerminal[A](run: (Terminal, Boolean) => A): Option[A] =
    val input    = ByteArrayInputStream(keys.getBytes(UTF_8))
    val terminal = ExternalTerminal("fake", "xterm-256color", input, ByteArrayOutputStream(), UTF_8)
    try Some(run(terminal, false))
    finally terminal.close()
