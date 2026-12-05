package dspy4s.harness.host

import dspy4s.core.contracts.{ClosableIterator, DspyError, LmInvalidRequestError, Reasoning, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.{HarnessLimits, Journal, Models, Place, Question, Secrets, Support}
import dspy4s.harness.Models.policy
import dspy4s.harness.host.ExchangeFileLaws.{ChatEndpoint, VectorLines, answers, field, promptOf}
import dspy4s.harness.host.HostSupport.{entries, eventually, id, message, opened, outcomes, withHost}
import dspy4s.harness.kernel.{Command, Entry, ReasoningProof, ReasoningSign, Source}
import dspy4s.harness.sandbox.{Backends, HostList}
import dspy4s.lm.contracts.{LmChunk, LmRequest, Message, MessageRole}
import dspy4s.lm.providers.{HttpResponse, HttpStreamResponse, HttpTransport}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import munit.ScalaCheckSuite
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json

import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch}
import scala.jdk.CollectionConverters.*

import NativeReasoningLaws.*

/** The laws of the native reasoning of a model entry (docs/code-harness/PROVIDERS.md, rules 11 to 13 and section 15):
  * the three values of the field, the import, the proof of a reply and the write of the client, the journal and the
  * screen, and the hint of a refused effort.
  */
class NativeReasoningLaws extends ScalaCheckSuite:

  // A work session starts a real REPL.
  override val munitTimeout: scala.concurrent.duration.Duration = scala.concurrent.duration.Duration(3, "min")

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private val url   = "https://fake.test/v1"
  private val codec = Schema[ProviderFile].jsonCodec

  private def withFolder[A](run: Path => A): A =
    val dir = Files.createTempDirectory("native-laws")
    try run(dir)
    finally Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p): Unit)

  /** Runs `body` with a store in a new folder that holds `Catalog`, and a resolver on `endpoint`. */
  private def withStore[A](endpoint: HttpTransport)(body: (ProviderStore, ModelResolver) => A): A =
    withFolder { dir =>
      val store = ProviderStore(dir)
      assertEquals(store.save(ModelCatalog(), Catalog), Right(()))
      body(store, ModelResolver(store, Map.empty, () => endpoint))
    }

  /** The prediction of `Think` with `lm`, through the chat adapter. */
  private def predicted(lm: SessionModel): Thought =
    Models.withModel(lm)(Predict(Think)(Question("FAKE-QUESTION"))).fold(e => fail(e.message), _.output)

  /** The chunks of one stream of `lm`, to the end. */
  private def drained(lm: SessionModel): Vector[LmChunk] =
    given RuntimeContext = RuntimeContext()
    lm.stream(LmRequest("not-the-model", Vector(Message(MessageRole.User, Some("FAKE-QUESTION"))))).toVector

  /** The result of one call of `lm`. */
  private def called(lm: SessionModel): Either[DspyError, String] =
    given RuntimeContext = RuntimeContext()
    lm.call(LmRequest("not-the-model", Vector(Message(MessageRole.User, Some("FAKE-QUESTION")))))
      .map(_.outputs.map(_.text).mkString)

  /** A journal in memory of an activated session. */
  private def activated(): Journal =
    val journal = Support.journal()
    assert(journal.run(Command.Activate(Support.versions, Support.config()), Source.Harness).isRight)
    journal

  /** The proofs of native reasoning in the log of `journal`. */
  private def proofsOf(journal: Journal): Vector[ReasoningProof] =
    journal.log.map(_.entry).collect { case Entry.ReasoningProved(proof) => proof }

  /** The text of a provider file with the one entry `m`, enabled, with `field` after `enabled`. */
  private def fileText(field: String): String = s"""{"url":"$url","models":{"m":{"enabled":true$field}}}"""

  // ── 15.4, step 1: the entry ──

  test("Native: an entry with no field, with false and with true goes through the Schema of the file with no change") {
    Vector("", ""","nativeReasoning":false""", ""","nativeReasoning":true""").foreach { field =>
      val text = fileText(field)
      assertEquals(codec.decode(text).map(codec.encodeToString), Right(text))
    }
    def valueOf(field: String) = codec.decode(fileText(field)).map(_.models("m").nativeReasoning)
    assertEquals(valueOf(""), Right(None))
    assertEquals(valueOf(""","nativeReasoning":false"""), Right(Some(false)))
    assertEquals(valueOf(""","nativeReasoning":true"""), Right(Some(true)))
  }

  test("Native: an entry with no field works as false: no effort at the start, and a summary with no options") {
    // Rule 11: the prompt asks for a section `reasoning`, and the request sends no effort.
    val unknown = ModelEntry(enabled = true)
    assertEquals(ModelCatalog.startOptions(unknown), Map.empty)
    assertEquals(ModelCatalog.summaryOptions(unknown), Map.empty)
    assertEquals(ModelCatalog.startOptions(unknown.copy(nativeReasoning = Some(false))), Map.empty)
    assertEquals(
      ModelCatalog.startOptions(unknown.copy(nativeReasoning = Some(true))),
      Map(ModelCatalog.EffortKey -> zio.blocks.schema.json.Json.String("low"))
    )
    assert(!unknown.native && !unknown.copy(nativeReasoning = Some(false)).native)
    assert(unknown.copy(nativeReasoning = Some(true)).native)
  }

  test("Native: a write of the store keeps a false that a person wrote") {
    withFolder { dir =>
      val store   = ProviderStore(dir)
      val written = codec.decode(fileText(""","nativeReasoning":false""")).fold(e => fail(e.getMessage), identity)
      val catalog = ModelCatalog(Map("lab" -> written))
      assertEquals(store.save(ModelCatalog(), catalog), Right(()))
      val text = Files.readString(store.providerPath("lab"))
      assert(""""nativeReasoning"\s*:\s*false""".r.findFirstIn(text).isDefined, text)
      assertEquals(store.read()._1, catalog)
    }
  }

  test("Native: the import gives true for true, false for false, and no field for no variable") {
    def imported(value: Option[String]): String =
      val vars = Map(EnvImport.Model -> "m") ++ value.map(EnvImport.Native -> _)
      EnvImport.providerOf(vars, url).map(codec.encodeToString).fold(identity, identity)
    assert(imported(Some("true")).contains(""""nativeReasoning":true"""), imported(Some("true")))
    assert(imported(Some("false")).contains(""""nativeReasoning":false"""), imported(Some("false")))
    assert(!imported(None).contains("nativeReasoning"), imported(None))
    def value(text: Option[String]) =
      EnvImport.providerOf(Map(EnvImport.Model -> "m") ++ text.map(EnvImport.Native -> _), url)
        .map(_.models("m").nativeReasoning)
    assertEquals(value(Some("true")), Right(Some(true)))
    assertEquals(value(Some(" false ")), Right(Some(false)))
    assertEquals(value(None), Right(None))
    // Another value is not known, so a reply can fill it.
    assertEquals(value(Some("yes")), Right(None))
  }

  test("Native: /models enable and /models add make an entry with no field, and keep the field of an entry") {
    val listed  = ListedModels(1L, Vector(ListedModel("m"), ListedModel("n")))
    val written = codec.decode(fileText(""","nativeReasoning":false""")).fold(e => fail(e.getMessage), identity)
    val hidden  = written.copy(models = written.models.view.mapValues(_.copy(enabled = false)).toMap)
    val catalog = ModelCatalog(Map("lab" -> hidden), Map("lab" -> listed))
    val enabled = catalog.enable(Vector("lab/m", "lab/n")).fold(fail(_), identity)
    val added   = enabled.add("lab", "x").fold(fail(_), identity)
    val text    = codec.encodeToString(added.providers("lab"))
    assert(text.contains(""""m":{"enabled":true,"nativeReasoning":false}"""), text)
    assert(text.contains(""""n":{"enabled":true}"""), text)
    assert(text.contains(""""x":{"enabled":true}"""), text)
    assertEquals(
      added.providers("lab").models.view.mapValues(_.nativeReasoning).toMap,
      Map("m" -> Some(false), "n" -> None, "x" -> None)
    )
  }

  // ── 15.4, step 2: the proof and the write ──

  test(
    "Native: a reply with reasoning tokens or a reasoning text, in a call and in a stream, writes true for an entry with no field, and the next request has the effort"
  ) {
    for proof <- Vector(Proof.Tokens, Proof.Text); streamed <- Vector(false, true) do
      val endpoint = Thinking(proof)
      withStore(endpoint) { (store, resolver) =>
        val lm    = SessionModel(() => Unknown.choice(Map.empty), resolver)
        val first =
          if streamed then
            assert(drained(lm).exists(_.isFinal), s"$proof, stream")
            None
          else Some(predicted(lm))
        // The parse of the call that gave the proof does not change: the reasoning field of the prompt is in the reply.
        first.foreach { thought =>
          assertEquals(thought.answer, Answer, s"$proof")
          assertEquals(thought.reasoning: String, if proof == Proof.Text then ThoughtText else Field, s"$proof")
        }
        val (catalog, problems) = store.read()
        assertEquals(problems, Vector.empty)
        val written = LabFile.copy(models = LabFile.models.updated(Unknown.model, ModelEntry(true, Some(true))))
        assertEquals(catalog.providers, Catalog.providers.updated(Lab, written), s"$proof, stream $streamed")
        assertEquals(catalog.settings, Catalog.settings)
        val mode = PosixFilePermissions.toString(Files.getPosixFilePermissions(store.providerPath(Lab)))
        assertEquals(mode, "rw-------")
        // The next request sends the effort, and its prompt asks for no section `reasoning`.
        assertEquals(predicted(lm).answer, Answer)
        val bodies = endpoint.bodies
        assert(!first.isDefined || !hasEffort(bodies.head), bodies.head)
        assert(!first.isDefined || promptOf(bodies.head).contains(Marker), bodies.head)
        assertEquals(effortOf(bodies.last), Some("low"), s"$proof, stream $streamed")
        assert(!promptOf(bodies.last).contains(Marker), promptOf(bodies.last))
      }
  }

  test("Native: an entry with false or true does not change, and a reply with no reasoning changes nothing") {
    val cases =
      Vector(SaysFalse -> Proof.Tokens, SaysTrue -> Proof.Text, Unknown -> Proof.Blank, SaysFalse -> Proof.Text)
    for (pair, proof) <- cases do
      withStore(Thinking(proof)) { (store, resolver) =>
        val path   = store.providerPath(Lab)
        val before = Files.readString(path)
        val stamps = store.stamps
        val lm     = SessionModel(() => pair.choice(Map.empty), resolver)
        assertEquals(called(lm).map(_.nonEmpty), Right(true))
        assert(drained(lm).exists(_.isFinal))
        assertEquals(called(lm).map(_.nonEmpty), Right(true))
        assertEquals(Files.readString(path), before, s"${pair.fullName} with $proof")
        assertEquals(store.stamps, stamps, s"${pair.fullName} with $proof")
      }
  }

  test("Native: a reply of a model with no entry, as after a removal, writes nothing and adds no entry") {
    withStore(Thinking(Proof.Tokens)) { (store, resolver) =>
      val lm = SessionModel(() => Unknown.choice(Map.empty), resolver)
      // The entry goes away after the resolve of the call and before its reply.
      val before = store.read()._1
      val gone   = before.copy(providers =
        before.providers.updatedWith(Lab)(_.map(f => f.copy(models = f.models - Unknown.model)))
      )
      assertEquals(resolver.fillNative(Unknown), Right(NativeFill.Filled))
      assertEquals(store.save(store.read()._1, gone), Right(()))
      assertEquals(resolver.fillNative(Unknown), Right(NativeFill.Unchanged))
      assertEquals(store.read()._1, gone)
      assertEquals(resolver.fillNative(ModelPair("gone", "m")), Right(NativeFill.Unchanged))
      assert(called(lm).isLeft)
    }
  }

  // ── 15.4, step 3: the journal and the screen ──

  test(
    "Native: the session whose reply gave the proof records one entry with the pair, the sign and the write, and later replies add none"
  ) {
    for proof <- Vector(Proof.Tokens, Proof.Text); streamed <- Vector(false, true) do
      withStore(Thinking(proof)) { (store, resolver) =>
        val journal = activated()
        val lm      = SessionModel(() => Unknown.choice(Map.empty), resolver, Some(journal))
        if streamed then assert(drained(lm).exists(_.isFinal)) else assert(called(lm).isRight)
        assert(called(lm).isRight)
        assert(drained(lm).exists(_.isFinal))
        val sign = if proof == Proof.Tokens then ReasoningSign.Tokens(TokenCount) else ReasoningSign.Text
        assertEquals(
          proofsOf(journal),
          Vector(ReasoningProof(Lab, Unknown.model, sign, store.shownPath(Lab), wrote = true)),
          s"$proof, stream $streamed"
        )
      }
  }

  test(
    "Native: an entry that says false gives one entry in each session, also after a reopen, and the file does not change"
  ) {
    withStore(Thinking(Proof.Tokens)) { (store, resolver) =>
      val before = Files.readString(store.providerPath(Lab))
      val choice = () => SaysFalse.choice(Map.empty)
      val first  = activated()
      val lm     = SessionModel(choice, resolver, Some(first))
      assert(called(lm).isRight)
      assert(drained(lm).exists(_.isFinal))
      assert(called(lm).isRight)
      // A reopen: a new activation of the same session, with the same journal.
      val reopened = SessionModel(choice, resolver, Some(first))
      assert(called(reopened).isRight)
      assert(drained(reopened).exists(_.isFinal))
      val second = activated()
      val other  = SessionModel(choice, resolver, Some(second))
      assert(drained(other).exists(_.isFinal))
      assert(called(other).isRight)
      val told =
        ReasoningProof(Lab, SaysFalse.model, ReasoningSign.Tokens(TokenCount), store.shownPath(Lab), wrote = false)
      assertEquals(proofsOf(first), Vector(told))
      assertEquals(proofsOf(second), Vector(told))
      assertEquals(Files.readString(store.providerPath(Lab)), before)
    }
  }

  test("Native: a false that a person writes during the call stays, and the session tells it") {
    val endpoint = Thinking(Proof.Tokens)
    withFolder { dir =>
      val store = ProviderStore(dir)
      assertEquals(store.save(ModelCatalog(), Catalog), Right(()))
      // The person writes false after the resolve of the call, and before its reply.
      val changing = new HttpTransport:
        override def sendJson(url: String, headers: Map[String, String], body: String)
            : Either[DspyError, HttpResponse] =
          val now = store.read()._1
          val set = now.providers(Lab).models(Unknown.model).copy(nativeReasoning = Some(false))
          val lab = now.providers(Lab).copy(models = now.providers(Lab).models.updated(Unknown.model, set))
          assertEquals(store.save(now, now.copy(providers = now.providers.updated(Lab, lab))), Right(()))
          endpoint.sendJson(url, headers, body)
        override def streamSse(url: String, headers: Map[String, String], body: String)
            : Either[DspyError, HttpStreamResponse] = endpoint.streamSse(url, headers, body)
      val resolver = ModelResolver(store, Map.empty, () => changing)
      val journal  = activated()
      assert(called(SessionModel(() => Unknown.choice(Map.empty), resolver, Some(journal))).isRight)
      assertEquals(store.read()._1.providers(Lab).models(Unknown.model).nativeReasoning, Some(false))
      val told =
        ReasoningProof(Lab, Unknown.model, ReasoningSign.Tokens(TokenCount), store.shownPath(Lab), wrote = false)
      assertEquals(proofsOf(journal), Vector(told))
    }
  }

  test("Native: an entry that says true, and a reply with no reasoning, record no entry") {
    for (pair, proof) <- Vector(SaysTrue -> Proof.Tokens, Unknown -> Proof.Blank) do
      withStore(Thinking(proof)) { (_, resolver) =>
        val journal = activated()
        val lm      = SessionModel(() => pair.choice(Map.empty), resolver, Some(journal))
        assert(called(lm).isRight)
        assert(drained(lm).exists(_.isFinal))
        assertEquals(proofsOf(journal), Vector.empty, s"${pair.fullName} with $proof")
      }
  }

  test(
    "Native: replies of many sessions at the same time give one write and one entry that says the client wrote the file"
  ) {
    withStore(Thinking(Proof.Tokens)) { (_, resolver) =>
      val journals = Vector.fill(8)(activated())
      val start    = CountDownLatch(1)
      val failed   = AtomicInteger(0)
      val threads  = journals.map { journal =>
        Thread { () =>
          start.await()
          if called(SessionModel(() => Unknown.choice(Map.empty), resolver, Some(journal))).isLeft then
            failed.incrementAndGet(): Unit
        }
      }
      threads.foreach(_.start())
      start.countDown()
      threads.foreach(_.join(30_000L))
      assertEquals(failed.get, 0)
      assertEquals(journals.flatMap(proofsOf).map(_.wrote), Vector(true))
    }
  }

  test(
    "Native: the entry names the provider file with ~ for the home folder, and a store elsewhere with its whole path"
  ) {
    val home = Path.of(System.getProperty("user.home"))
    assertEquals(ProviderStore.of(home).shownPath("openai"), "~/.dspy4s/harness/providers/openai.json")
    withFolder { dir =>
      assume(
        !dir.toAbsolutePath.normalize.startsWith(home.toAbsolutePath.normalize),
        "the temporary folder is in the home folder"
      )
      val store = ProviderStore(dir)
      assertEquals(store.shownPath(Lab), dir.resolve("providers").resolve("lab.json").toAbsolutePath.normalize.toString)
    }
  }

  test(
    "Native: in a work session, the reply of the policy that proves native reasoning gives one entry in the journal of the session"
  ) {
    assume(Backends.detect().nonEmpty, "no OS sandbox works on this host")
    val endpoint = Tokened(ChatEndpoint(answers(policy("FAKE-ONE", None))))
    withStore(endpoint) { (store, resolver) =>
      val place = Place()
      try
        val limits  = HarnessLimits(steps = 3)
        val secrets = Secrets(resolver.secrets.toMap)
        val env     = WorkEnv(place.home, HostList.empty, Backends.detect(), secrets, store.folder, models = Some(resolver))
        val runtime = Models.withModel(ExchangeFileLaws.modelOf(ChatEndpoint(_ => Left("the context model")))) {
          WorkRuntime.forWork(env, limits)
        }
        val base = WorkRuntime.config(place.root, "fake-model", limits).copy(model = Unknown.choice(Map.empty))
        withHost(store.folder, runtime) { host =>
          val handle = opened(host, id(1), Some(base))
          assertEquals(handle.send(message("m1")), Right(()))
          assert(eventually(60)(outcomes(handle).size == 1), entries(handle).toString)
          assert(endpoint.changed.get > 0)
          val proofs = entries(handle).collect { case Entry.ReasoningProved(proof) => proof }
          val sign   = ReasoningSign.Tokens(TokenCount)
          assertEquals(proofs, Vector(ReasoningProof(Lab, Unknown.model, sign, store.shownPath(Lab), wrote = true)))
        }
      finally place.close()
    }
  }

  // ── 15.4, step 4: the refused effort ──

  /** The hint of a refused effort for the entry that says true, in the provider file of `store`. */
  private def hintOf(store: ProviderStore): String =
    s"""The entry lab/fake-true in ${store.shownPath(
        Lab
      )} says "nativeReasoning": true. If the model does not take """ +
      "an effort, set it to false there."

  test(
    "Native: an HTTP 400 that names the effort, for an entry that says true, ends with the hint, in a call and in a stream"
  ) {
    for body <- Vector(EffortRefused, CodeRefused, PlainRefused) do
      withStore(Refusing(400, body)) { (store, resolver) =>
        val lm    = SessionModel(() => SaysTrue.choice(Map.empty), resolver)
        val error = called(lm)
        error match
          case Left(e: LmInvalidRequestError) =>
            assert(e.message.startsWith("OpenAI HTTP 400: "), e.message)
            assert(e.message.endsWith(" " + hintOf(store)), e.message)
            assertEquals(e.details.status, Some(400))
            assert(!e.message.contains(Key), e.message)
          case other => fail(s"not an invalid request: $other")
        val failures = drained(lm).flatMap(_.reportedFailure)
        assertEquals(failures.size, 1, body)
        assert(failures.forall(_.message.endsWith(" " + hintOf(store))), failures.map(_.message).toString)
        assert(failures.forall { case _: LmInvalidRequestError => true; case _ => false }, failures.toString)
      }
  }

  test("Native: another HTTP 400, an HTTP 500, and an entry with no field or with false give no hint") {
    val cases = Vector(
      (SaysTrue, 400, OtherRefused),
      (SaysTrue, 500, EffortRefused),
      (SaysTrue, 422, EffortRefused),
      (Unknown, 400, EffortRefused),
      (SaysFalse, 400, EffortRefused)
    )
    for (pair, status, body) <- cases do
      withStore(Refusing(status, body)) { (_, resolver) =>
        val lm     = SessionModel(() => pair.choice(Map.empty), resolver)
        val errors = called(lm).left.toOption.toVector ++ drained(lm).flatMap(_.reportedFailure)
        assertEquals(errors.size, 2, s"${pair.fullName} $status")
        assert(errors.forall(!_.message.contains("nativeReasoning")), errors.map(_.message).toString)
      }
  }

object NativeReasoningLaws:

  val Lab: String = "lab"

  /** The entry with no field, the entry that says false, and the entry that says true. */
  val Unknown: ModelPair   = ModelPair(Lab, "fake-unknown")
  val SaysFalse: ModelPair = ModelPair(Lab, "fake-false")
  val SaysTrue: ModelPair  = ModelPair(Lab, "fake-true")

  val Key: String = "FAKE-KEY-OF-LAB-1234"

  /** A provider file with an entry of each value and other fields, so a law sees that a write keeps them. */
  val LabFile: ProviderFile = ProviderFile(
    url = "http://lab.invalid/v1",
    key = Some(Key),
    headers = Map("X-Fake" -> "FAKE-HEADER-VALUE-1"),
    models = Map(
      Unknown.model   -> ModelEntry(enabled = true),
      SaysFalse.model -> ModelEntry(true, Some(false), options = Map("temperature" -> Json.Number(0))),
      SaysTrue.model  -> ModelEntry(true, Some(true), window = Some(8000L)),
      "fake-off"      -> ModelEntry(summaryOptions = Some(Map("fake" -> Json.Boolean(true))))
    )
  )

  val Catalog: ModelCatalog = ModelCatalog(
    providers = Map(
      Lab     -> LabFile,
      "other" -> ProviderFile("http://other.invalid/v1", models = Map(Unknown.model -> ModelEntry(enabled = true)))
    ),
    settings = ModelSettings(Some(Unknown))
  )

  final case class Thought(reasoning: Reasoning, answer: String) derives Schema

  val Think: Signature[Question, Thought] = Signature.derived[Question, Thought]("think", "Answer the question.")

  val Marker: String      = "[[ ## reasoning ## ]]"
  val Answer: String      = "FAKE-ANSWER"
  val Field: String       = "FAKE-REASONING-FIELD"
  val ThoughtText: String = "FAKE-THOUGHT"
  val TokenCount: Long    = 335L

  /** The sign of native reasoning in the replies of a fake endpoint. `Blank` gives 0 reasoning tokens and a blank
    * reasoning text, which prove nothing.
    */
  enum Proof derives CanEqual:
    case Tokens, Text, Blank

  /** The effort of a chat body. */
  def effortOf(body: String): Option[String] =
    Json.parse(body).toOption.flatMap(field(_, "reasoning_effort")).collect { case Json.String(level) => level }

  def hasEffort(body: String): Boolean = Json.parse(body).toOption.flatMap(field(_, "reasoning_effort")).isDefined

  /** A chat endpoint whose replies have the sign `proof`. The reply of a prompt that asks for a section `reasoning` has
    * that section. A stream gives the reasoning text first, then the reply, then the usage.
    */
  final class Thinking(proof: Proof) extends HttpTransport:
    private val sent = ConcurrentLinkedQueue[String]()

    def bodies: Vector[String] = sent.asScala.toVector

    private def replyOf(body: String): String =
      val section = if promptOf(body).contains(Marker) then s"$Marker\n$Field\n\n" else ""
      s"$section[[ ## answer ## ]]\n$Answer\n\n[[ ## completed ## ]]"

    private def thought: Option[Json] =
      proof match
        case Proof.Text   => Some(Json.String(ThoughtText))
        case Proof.Blank  => Some(Json.String(" \n"))
        case Proof.Tokens => None

    private def usage: Json =
      val details = proof match
        case Proof.Tokens =>
          Vector("completion_tokens_details" -> Json.Object("reasoning_tokens" -> Json.Number(TokenCount)))
        case Proof.Blank => Vector("completion_tokens_details" -> Json.Object("reasoning_tokens" -> Json.Number(0)))
        case Proof.Text  => Vector.empty
      Json.Object(
        (Vector(
          "prompt_tokens"     -> Json.Number(3),
          "completion_tokens" -> Json.Number(1),
          "total_tokens"      -> Json.Number(4)
        ) ++ details)*
      )

    override def sendJson(url: String, headers: Map[String, String], body: String): Either[DspyError, HttpResponse] =
      sent.add(body): Unit
      val message = Vector("role" -> Json.String("assistant"), "content" -> Json.String(replyOf(body))) ++
        thought.map("reasoning_content" -> _)
      val reply = Json.Object(
        "id"      -> Json.String("c1"),
        "model"   -> Json.String("fake"),
        "choices" -> Json.Array(Json.Object(
          "index"         -> Json.Number(0),
          "message"       -> Json.Object(message*),
          "finish_reason" -> Json.String("stop")
        )),
        "usage" -> usage
      )
      Right(HttpResponse(200, Map("content-type" -> "application/json"), reply.print))

    override def streamSse(url: String, headers: Map[String, String], body: String)
        : Either[DspyError, HttpStreamResponse] =
      sent.add(body): Unit
      def chunk(delta: Json, finish: Json, more: (String, Json)*): String =
        val choice = Json.Object("index" -> Json.Number(0), "delta" -> delta, "finish_reason" -> finish)
        "data: " + Json.Object((Vector("choices" -> Json.Array(choice)) ++ more)*).print
      val lines = thought.toVector.flatMap(t => Vector(chunk(Json.Object("reasoning_content" -> t), Json.Null), "")) ++
        Vector(
          chunk(Json.Object("content" -> Json.String(replyOf(body))), Json.Null),
          "",
          chunk(Json.Object(), Json.String("stop"), "usage" -> usage),
          "",
          "data: [DONE]",
          ""
        )
      Right(HttpStreamResponse(200, Map("content-type" -> "text/event-stream"), VectorLines(lines)))

  /** The endpoint `inner` with `TokenCount` reasoning tokens in the usage of each reply. `changed` counts the replies
    * that got the tokens.
    */
  final class Tokened(inner: HttpTransport) extends HttpTransport:
    val changed: AtomicInteger = AtomicInteger(0)

    private val plain = """"total_tokens":4}"""

    private def withTokens(text: String): String =
      if !text.contains(plain) then text
      else
        changed.incrementAndGet(): Unit
        text.replace(plain, s""""total_tokens":4,"completion_tokens_details":{"reasoning_tokens":$TokenCount}}""")

    override def sendJson(url: String, headers: Map[String, String], body: String): Either[DspyError, HttpResponse] =
      inner.sendJson(url, headers, body).map(r => r.copy(body = withTokens(r.body)))

    override def streamSse(url: String, headers: Map[String, String], body: String)
        : Either[DspyError, HttpStreamResponse] =
      inner.streamSse(url, headers, body).map { response =>
        val lines = response.dataLines
        response.copy(dataLines = new ClosableIterator[String]:
          override def hasNext: Boolean = lines.hasNext
          override def next(): String   = withTokens(lines.next())
          override def close(): Unit    = lines.close())
      }

  /** The body of OpenAI for a model that takes no effort. */
  val EffortRefused: String =
    """{"error":{"message":"Unsupported parameter: 'reasoning_effort' is not supported with this model.",""" +
      """"type":"invalid_request_error","param":"reasoning_effort","code":"unsupported_parameter"}}"""

  /** A body whose code names the reasoning, and whose message does not. */
  val CodeRefused: String =
    """{"error":{"message":"A parameter is not right.","type":"invalid_request_error","code":"reasoning_not_supported"}}"""

  /** A body with no error object, whose text names the reasoning. */
  val PlainRefused: String = """{"detail":"This endpoint takes no Reasoning options."}"""

  /** A body of another refusal. */
  val OtherRefused: String =
    """{"error":{"message":"The temperature must be at most 2.","type":"invalid_request_error","code":"invalid_value"}}"""

  /** An endpoint that refuses each request with `status` and `body`, in a call and in a stream. */
  final class Refusing(status: Int, body: String) extends HttpTransport:
    override def sendJson(url: String, headers: Map[String, String], sent: String): Either[DspyError, HttpResponse] =
      Right(HttpResponse(status, Map("content-type" -> "application/json"), body))

    override def streamSse(url: String, headers: Map[String, String], sent: String)
        : Either[DspyError, HttpStreamResponse] =
      Right(HttpStreamResponse(status, Map("content-type" -> "application/json"), VectorLines(Vector(body))))
