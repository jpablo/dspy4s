package dspy4s.harness.host

import dspy4s.core.contracts.{ConfigurationError, DspyError, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.{HarnessLimits, MemoryTree, Models, Place, Secrets, TokenEstimate}
import dspy4s.harness.Models.policy
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.*
import dspy4s.harness.host.ExchangeFileLaws.{ChatEndpoint, answers, linesOf, promptOf, text}
import dspy4s.harness.host.HostSupport.*
import dspy4s.harness.sandbox.{Backends, HostList}
import dspy4s.lm.contracts.{LmRequest, Message, MessageRole}
import dspy4s.lm.providers.{HttpResponse, HttpStreamResponse, HttpTransport}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.schema.json.Json

import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

import ModelResolverLaws.*

/** The laws of the resolver of the model of a session and of `SessionModel` (docs/code-harness/PROVIDERS.md, 5 and 10):
  * each call goes to the provider of the choice of the session at the time of the call, with the URL, the key and the
  * headers of the provider file of that time.
  */
class ModelResolverLaws extends ScalaCheckSuite:

  // A work session starts a real REPL, and a turn compiles cells.
  override val munitTimeout: scala.concurrent.duration.Duration = scala.concurrent.duration.Duration(3, "min")

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  /** Runs `body` with a store in a new folder that holds the providers `a` and `b` of `catalog`, and a resolver on
    * `endpoint`.
    */
  private def withStore[A](
      endpoint: Recorded,
      env     : Map[String, String] = Env,
      catalog : ModelCatalog        = Catalog
  )(body: (ProviderStore, ModelResolver) => A)
      : A =
    withRoot { root =>
      val store = ProviderStore(root.resolve("store"))
      assertEquals(store.save(ModelCatalog(), catalog), Right(()))
      body(store, ModelResolver(store, env, () => endpoint))
    }

  /** `Catalog` with the window `window` in the entry of the model of `a`, and the listed models `listed`. */
  private def withWindow(window: Option[Long], listed: Map[String, ListedModels] = Map.empty): ModelCatalog =
    Catalog.copy(
      providers = Catalog.providers.updatedWith(A.provider)(_.map { file =>
        file.copy(models = file.models.updatedWith(A.model)(_.map(_.copy(window = window))))
      }),
      listed = listed
    )

  private def call(lm: SessionModel): Either[DspyError, String] =
    given RuntimeContext = RuntimeContext()
    lm.call(LmRequest("not-the-model", Vector(Message(MessageRole.User, Some("FAKE-QUESTION")))))
      .map(_.outputs.map(_.text).mkString)

  // ── The choice of each call ──

  property("Resolver: each call goes to the URL, the key and the headers of the provider of the choice of that time") {
    forAllNoShrink(Gen.listOfN(6, Gen.oneOf(A, B))) { pairs =>
      val endpoint = Recorded()
      withStore(endpoint) { (_, resolver) =>
        val choice = AtomicReference(pairs.head.choice(Map.empty))
        val lm     = SessionModel(() => choice.get, resolver)
        pairs.foreach { pair =>
          choice.set(pair.choice(Map.empty))
          assertEquals(call(lm), Right("FAKE-REPLY"))
        }
        val sent = endpoint.sent.asScala.toVector
        assertEquals(sent.map(_.url), pairs.toVector.map(urlOf))
        assertEquals(sent.map(_.model), pairs.toVector.map(p => Some(p.model)))
        assertEquals(sent.map(_.headers.get("Authorization")), pairs.toVector.map(p => Some(s"Bearer ${keyOf(p)}")))
        assertEquals(sent.map(_.headers.get(HeaderA)), pairs.toVector.map(p => Option.when(p == A)(ValueA)))
        assertEquals(sent.map(_.headers.get(HeaderB)), pairs.toVector.map(p => Option.when(p == B)(ValueB)))
      }
    }
  }

  test("Resolver: a choice with no provider, from a journal before the providers, finds its provider by its name") {
    val endpoint = Recorded()
    withStore(endpoint) { (_, resolver) =>
      val lm = SessionModel(() => ModelChoice(B.model, Map.empty), resolver)
      assertEquals(call(lm), Right("FAKE-REPLY"))
      assertEquals(endpoint.sent.asScala.toVector.map(_.url), Vector(urlOf(B)))
    }
  }

  test("Resolver: a new key in the provider file applies to the next call") {
    val endpoint = Recorded()
    withStore(endpoint) { (store, resolver) =>
      val lm = SessionModel(() => A.choice(Map.empty), resolver)
      assertEquals(call(lm), Right("FAKE-REPLY"))
      val before = store.read()._1
      val after  = before.withKey(A.provider, "FAKE-NEW-KEY-A")
      assertEquals(after.flatMap(store.save(before, _)), Right(()))
      assertEquals(call(lm), Right("FAKE-REPLY"))
      // A second key of the same length, with the time of the file set back, as in the same tick of the clock. The
      // write puts a new file in place, so its file key still shows the change.
      val path  = store.providerPath(A.provider)
      val time  = java.nio.file.Files.getLastModifiedTime(path)
      val again = store.read()._1
      assertEquals(again.withKey(A.provider, "FAKE-NEW-KEY-B").flatMap(store.save(again, _)), Right(()))
      java.nio.file.Files.setLastModifiedTime(path, time): Unit
      assertEquals(call(lm), Right("FAKE-REPLY"))
      assertEquals(
        endpoint.sent.asScala.toVector.map(_.headers.get("Authorization")),
        Vector(Some(s"Bearer $KeyA"), Some("Bearer FAKE-NEW-KEY-A"), Some("Bearer FAKE-NEW-KEY-B"))
      )
    }
  }

  test("Resolver: a provider that is gone fails the next call with the error of rule 6, and sends nothing") {
    val endpoint = Recorded()
    withStore(endpoint) { (store, resolver) =>
      val lm     = SessionModel(() => A.choice(Map.empty), resolver)
      val before = store.read()._1
      assertEquals(
        before.withDefault(B.fullName).flatMap(_.removeProvider(A.provider)).flatMap(store.save(before, _)),
        Right(())
      )
      call(lm) match
        case Left(ConfigurationError(message)) =>
          assert(message.contains(s"The provider ${A.provider} does not exist"), message)
        case other => fail(s"the call gave $other")
      assertEquals(endpoint.sent.size, 0)
    }
  }

  test("Resolver: a provider with no key sends no Authorization header, and a key variable with no value is an error") {
    val endpoint = Recorded()
    withStore(endpoint, env = Env - KeyVariable) { (store, resolver) =>
      val lm = SessionModel(() => B.choice(Map.empty), resolver)
      call(lm) match
        case Left(ConfigurationError(message)) => assert(message.contains(KeyVariable), message)
        case other                             => fail(s"the call gave $other")
      val before = store.read()._1
      val after  = before.copy(providers = before.providers.updatedWith(B.provider)(_.map(_.copy(keyEnv = None))))
      assertEquals(store.save(before, after), Right(()))
      assertEquals(call(lm), Right("FAKE-REPLY"))
      assertEquals(endpoint.sent.asScala.toVector.map(_.headers.contains("Authorization")), Vector(false))
    }
  }

  test("Resolver: the secrets hold the key and the value of each header of each provider, from a file or a variable") {
    withStore(Recorded()) { (_, resolver) =>
      assertEquals(
        resolver.secrets.toMap,
        Map(
          s"provider ${A.provider} key"             -> KeyA,
          s"provider ${A.provider} header $HeaderA" -> ValueA,
          s"provider ${B.provider} key"             -> KeyB,
          s"provider ${B.provider} header $HeaderB" -> ValueB
        )
      )
    }
  }

  // ── The capabilities of a model ──

  test(
    "Resolver: a model has the capabilities of the URL of its provider, and nativeReasoning adds reasoning to them"
  ) {
    for
      url    <- Vector(OpenAiUrl, s"http://${A.provider}.invalid/v1")
      native <- Vector(None, Some(false), Some(true))
    do
      withRoot { root =>
        val store   = ProviderStore(root.resolve("store"))
        val entry   = ModelEntry(enabled = true, nativeReasoning = native)
        val catalog = Catalog.copy(providers =
          Catalog.providers.updatedWith(A.provider)(_.map(_.copy(url = url, models = Map(A.model -> entry))))
        )
        assertEquals(store.save(ModelCatalog(), catalog), Right(()))
        val resolver = ModelResolver(store, Env, () => Recorded())
        val official = url == OpenAiUrl
        val expected = (official, official, native.contains(true))
        val model    = resolver.of(A.choice(Map.empty)).map(_.model)
        assertEquals(
          model.map(m => (m.supportsFunctionCalling, m.supportsResponseSchema, m.supportsReasoning)),
          Right(expected),
          s"$url, nativeReasoning $native"
        )
        val lm = SessionModel(() => A.choice(Map.empty), resolver)
        assertEquals(
          (lm.supportsFunctionCalling, lm.supportsResponseSchema, lm.supportsReasoning),
          expected,
          s"$url, nativeReasoning $native"
        )
      }
  }

  // ── A work session ──

  test(
    "Resolver: in a work session, after ChangeModel the next calls go to the other provider, with the summary options of its model"
  ) {
    assume(Backends.detect().nonEmpty, "no OS sandbox works on this host")
    val endpoint = Recorded(answers(policy("FAKE-ONE", None), policy("FAKE-TWO", None)))
    withStore(endpoint) { (store, resolver) =>
      val place = Place()
      try
        // The limits have no tail (7.3, choice 22), so each long message gets its summary call after its turn.
        val limits  = HarnessLimits(steps = 3, contextTokens = 0)
        val secrets = Secrets(resolver.secrets.toMap)
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), secrets, store.folder, models = Some(resolver))
        val runtime = Models.withModel(ExchangeFileLaws.modelOf(ChatEndpoint(_ => Left("the context model")))) {
          WorkRuntime.forWork(env, limits)
        }
        val base = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.MemoryTree).copy(model =
          A.choice(Map.empty)
        )
        withHost(store.folder, runtime) { host =>
          val handle = opened(host, id(1), Some(base))
          assertEquals(handle.send(message("m1", "a first fake message " + "x" * 700)), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          val first = endpoint.sent.size
          assertEquals(handle.send(Command.ChangeModel(B.choice(Map.empty))), Right(()))
          assertEquals(handle.send(message("m2", "a second fake message " + "y" * 700)), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          val sent             = endpoint.sent.asScala.toVector
          val (before, after)  = sent.splitAt(first)
          def summary(s: Sent) = isSummary(promptOf(s.body))
          assert(before.exists(summary) && after.exists(summary), sent.map(_.url).toString)
          assertEquals(before.map(_.url).distinct, Vector(urlOf(A)))
          assertEquals(after.map(_.url).distinct, Vector(urlOf(B)))
          assert(before.filter(summary).forall(_.body.contains(SummaryA)), before.map(_.body).toString)
          assert(after.filter(summary).forall(_.body.contains(SummaryB)), after.map(_.body).toString)
          // The exchange file shows the URL of each call, and no key or value of a header.
          val lines = linesOf(ExchangeFile.pathOf(store.folder, id(1)))
          val urls  = lines.filter(text(_, "kind").contains("request")).flatMap(text(_, "url"))
          assertEquals(urls, sent.map(_.url))
          val file = Files.readString(ExchangeFile.pathOf(store.folder, id(1)))
          Vector(KeyA, KeyB, ValueA, ValueB).foreach(secret => assert(!file.contains(secret), secret))
        }
      finally place.close()
    }
  }

  // ── The context window of a model (CODE_HARNESS_DESIGN.md, 7.3, choice 22) ──

  test("Resolver: the window of a choice is the window of its entry, else the window of its listed model") {
    val listed = Map(
      A.provider -> ListedModels(0L, Vector(ListedModel(A.model, Some(200_000L)))),
      B.provider -> ListedModels(0L, Vector(ListedModel(B.model, Some(64_000L))))
    )
    withStore(Recorded(), catalog = withWindow(Some(32_768L), listed)) { (_, resolver) =>
      assertEquals(resolver.window(A.choice(Map.empty)), Some(32_768L))
      assertEquals(resolver.window(B.choice(Map.empty)), Some(64_000L))
      assertEquals(resolver.window(ModelChoice("fake-unknown-model", Map.empty)), None)
    }
    withStore(Recorded(), catalog = withWindow(None, listed)) { (_, resolver) =>
      assertEquals(resolver.window(A.choice(Map.empty)), Some(200_000L))
    }
    withStore(Recorded()) { (_, resolver) =>
      assertEquals(resolver.window(A.choice(Map.empty)), None)
    }
  }

  test("Resolver: a work session gets the tail of the window of its model, also after ChangeModel") {
    assume(Backends.detect().nonEmpty, "no OS sandbox works on this host")
    val endpoint = Recorded(answers(policy("FAKE-ONE", None), policy("FAKE-TWO", None)))
    // The window of the model of `a` has no room for a tail, and the window of the model of `b` is not known.
    withStore(endpoint, catalog = withWindow(Some(32_768L))) { (store, resolver) =>
      val place = Place()
      try
        val limits  = HarnessLimits(steps = 3)
        val secrets = Secrets(resolver.secrets.toMap)
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), secrets, store.folder, models = Some(resolver))
        val runtime = Models.withModel(ExchangeFileLaws.modelOf(ChatEndpoint(_ => Left("the context model")))) {
          WorkRuntime.forWork(env, limits)
        }
        val base = WorkRuntime.config(place.root, "fake-model", limits, strategy = StrategyName.MemoryTree).copy(model =
          A.choice(Map.empty)
        )
        withHost(store.folder, runtime) { host =>
          val handle = opened(host, id(1), Some(base))
          val room   = limits.budget + MemoryTree.room(limits.viewChars)
          assertEquals(limits.tail(Some(32_768L), charsPerToken = TokenEstimate.Start).chars, 0)
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assertEquals(handle.memoryUse.map(_.budget), Some(room))
          assertEquals(handle.send(Command.ChangeModel(B.choice(Map.empty))), Right(()))
          assertEquals(handle.send(message("m2")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 2), entries(handle).toString)
          // The fake endpoint reports 3 prompt tokens for a request of thousands of characters, so the estimate of
          // the model of `a` is at its upper bound after the first turn (CODE_HARNESS_CONTEXT.md, 8.1, rule 1). The
          // estimate of a model does not apply to another model, so the model of `b` starts at its start value (the
          // review of 2026-12-09).
          val tail = limits.tail(None, charsPerToken = TokenEstimate.Start).chars
          assertEquals(handle.memoryUse.map(_.budget), Some(room + tail))
        }
      finally place.close()
    }
  }

  test("Resolver: the images field of an entry wins, and with no field the address gives the image input (choice 24)") {
    def catalog(url: String, images: Option[Boolean]): ModelCatalog =
      Catalog.copy(providers = Catalog.providers.updatedWith(A.provider)(_.map { file =>
        file.copy(url = url, models = file.models.updatedWith(A.model)(_.map(_.copy(images = images))))
      }))
    val cases = Vector(
      (s"http://${A.provider}.invalid/v1", None, false),
      (s"http://${A.provider}.invalid/v1", Some(true), true),
      (OpenAiUrl, None, true),
      (OpenAiUrl, Some(false), false)
    )
    cases.foreach { (url, images, expected) =>
      withStore(Recorded(), catalog = catalog(url, images)) { (_, resolver) =>
        val lm = SessionModel(() => A.choice(Map.empty), resolver)
        assertEquals(lm.supportsImageInput, expected, s"$url $images")
      }
    }
    // A choice that does not resolve takes no images.
    withStore(Recorded()) { (_, resolver) =>
      assert(!SessionModel(() => ModelChoice("fake-missing-model", Map.empty), resolver).supportsImageInput)
    }
  }

object ModelResolverLaws:

  val A: ModelPair = ModelPair("fake-a", "fake-model-1")
  val B: ModelPair = ModelPair("fake-b", "fake-model-2")

  val KeyA        = "FAKE-KEY-OF-A-1234"
  val KeyB        = "FAKE-KEY-OF-B-5678"
  val KeyVariable = "FAKE_B_KEY"
  val HeaderA     = "X-Fake-A"
  val ValueA      = "FAKE-HEADER-VALUE-A-42"
  val HeaderB     = "X-Fake-B"
  val ValueB      = "FAKE-HEADER-VALUE-B-43"
  val ValueVar    = "FAKE_B_HEADER"
  val SummaryA    = "fake_summary_a"
  val SummaryB    = "fake_summary_b"
  val Env         = Map(KeyVariable -> KeyB, ValueVar -> ValueB)

  /** The base URL of the official OpenAI API. The port declares function calling and a response schema for it. */
  val OpenAiUrl = "https://api.openai.com/v1"

  def urlOf(pair: ModelPair): String = s"http://${pair.provider}.invalid/v1/chat/completions"
  def keyOf(pair: ModelPair): String = if pair == A then KeyA else KeyB

  /** The provider `a` with its key and header in the file, and the provider `b` with its key and header in variables.
    * Each model has its own summary options.
    */
  val Catalog: ModelCatalog = ModelCatalog(
    providers = Map(
      A.provider -> ProviderFile(
        url = s"http://${A.provider}.invalid/v1",
        key = Some(KeyA),
        headers = Map(HeaderA -> ValueA),
        models = Map(A.model -> ModelEntry(enabled = true, summaryOptions = Some(Map(SummaryA -> Json.Boolean(true)))))
      ),
      B.provider -> ProviderFile(
        url = s"http://${B.provider}.invalid/v1",
        keyEnv = Some(KeyVariable),
        headersEnv = Map(HeaderB -> ValueVar),
        models = Map(B.model -> ModelEntry(enabled = true, summaryOptions = Some(Map(SummaryB -> Json.Boolean(true)))))
      )
    ),
    settings = ModelSettings(Some(A))
  )

  /** One request that the endpoint got: its URL, its headers, its body and the field `model` of the body. */
  final case class Sent(url: String, headers: Map[String, String], body: String):
    def model: Option[String] =
      Json.parse(body).toOption.flatMap(ExchangeFileLaws.field(_, "model")).collect { case Json.String(m) => m }

  /** A chat endpoint that keeps each request. The reply is `answer` of the texts of the messages. */
  final class Recorded(answer: String => Either[String, String] = _ => Right("FAKE-REPLY")) extends HttpTransport:
    val sent: ConcurrentLinkedQueue[Sent] = ConcurrentLinkedQueue()
    private val inner                     = ChatEndpoint(answer)

    override def sendJson(url: String, headers: Map[String, String], body: String): Either[DspyError, HttpResponse] =
      sent.add(Sent(url, headers, body)): Unit
      inner.sendJson(url, headers, body)

    override def streamSse(url: String, headers: Map[String, String], body: String)
        : Either[DspyError, HttpStreamResponse] =
      sent.add(Sent(url, headers, body)): Unit
      inner.streamSse(url, headers, body)
