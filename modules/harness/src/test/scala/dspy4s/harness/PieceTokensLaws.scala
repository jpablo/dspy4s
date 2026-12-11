package dspy4s.harness

import dspy4s.core.contracts.{ContextWindowExceededError, DynamicValues, LmUsage}
import dspy4s.lm.contracts.{LmRequest, Message, MessageRole}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import zio.blocks.chunk.Chunk
import zio.blocks.schema.{DynamicValue, PrimitiveValue}

/** The laws of the counts of the pieces of a request (CODE_HARNESS_CONTEXT.md, 8.5): the keys (I1, I4), the counts that
  * never change (I2), the counts that a request teaches (I3), the measure of the tail, the limit of the tail with the
  * count of the system message, and the estimate that learns and applies the counts.
  */
class PieceTokensLaws extends ScalaCheckSuite:
  import PieceTokensLaws.*

  // ── The keys (invariants I1 and I4) ──

  test("Pieces: a key holds the model, the characters and the SHA-256 digest of its text") {
    val text = "x" * 300
    val a    = key("fake-a", text)
    assertEquals(a.chars, 300)
    assert(a.digest.matches("[0-9a-f]{64}"), a.digest)
    assertEquals(key("fake-a", text), a)
    // I1: the key of one text for another model is another key, and so is the key of another text of one length.
    assertNotEquals(key("fake-b", text), a)
    assertNotEquals(key("fake-a", "y" * 300), a)
    assertEquals(key("fake-b", text).digest, a.digest)
  }

  test("Pieces: stored gives a key only for a text of at least 200 characters and a digest of 64 hexadecimal digits") {
    val a = key("fake-a", "x" * 300)
    assertEquals(PieceKey.stored("fake-a", 300, a.digest), Right(a))
    assertEquals(PieceKey.stored("fake-a", PieceKey.MinChars, a.digest).map(_.chars), Right(PieceKey.MinChars))
    Vector(
      PieceKey.stored("fake-a", PieceKey.MinChars - 1, a.digest),
      PieceKey.stored("fake-a", 300, a.digest.take(63)),
      PieceKey.stored("fake-a", 300, a.digest.toUpperCase),
      PieceKey.stored("fake-a", 300, "z" * 64)
    ).foreach(result => assert(result.isLeft, result.toString))
    // A count is at least 1.
    assertEquals(PieceTokens.stored(Vector(a -> 1L)).map(_.get(a)), Right(Some(1L)))
    assert(PieceTokens.stored(Vector(a -> 0L)).isLeft)
    assert(PieceTokens.stored(Vector(a -> -5L)).isLeft)
  }

  test("Pieces: keys keep the texts of at least 200 characters, in order, and a text that comes two times twice") {
    val texts = Vector("a" * 199, "b" * 200, "c", "d" * 500, "b" * 200)
    assertEquals(
      Piece.keys("fake-a", texts),
      Vector(key("fake-a", "b" * 200), key("fake-a", "d" * 500), key("fake-a", "b" * 200))
    )
  }

  test("Pieces: a request has the system message as its system piece, and its rest is the text out of the pieces") {
    val system  = "S" * 4_000
    val field   = "F" * 900
    val request = LmRequest(
      "fake-a",
      Vector(
        Message(MessageRole.System, text = Some(system)),
        Message(MessageRole.User, text = Some(s"[[ ## observation ## ]]\n$field\n\nshort"))
      )
    )
    val sent = SentRequest.of("fake-a", Vector(field, "short"), request)
    assertEquals(sent.system, Some(key("fake-a", system)))
    assertEquals(sent.pieces, Vector(key("fake-a", system), key("fake-a", field)))
    assertEquals(sent.chars, RequestSize.chars(request))
    assertEquals(sent.rest, RequestSize.chars(request) - 4_900L)
    // A short system message is no piece.
    val short = request.copy(messages = Vector(Message(MessageRole.System, text = Some("short system"))))
    assertEquals(SentRequest.of("fake-a", Vector.empty, short).system, None)
    // The rest is never below 0.
    assertEquals(SentRequest(Vector(key("fake-a", system)), None, 10L).rest, 0L)
  }

  // ── The counts never change (invariant I2) ──

  property("Pieces: (I2) withNew keeps each count that a value has, and adds only the counts of at least 1") {
    forAll(countMaps, countMaps) { (a, b) =>
      val before = PieceTokens.empty.withNew(a)
      val after  = before.withNew(b)
      pool.foreach { k =>
        before.get(k) match
          case Some(count) => assertEquals(after.get(k), Some(count), k.toString)
          case None        => assertEquals(after.get(k), b.get(k).filter(_ >= 1), k.toString)
      }
      assertEquals(after.newerThan(before), b.filter((k, t) => t >= 1 && before.get(k).isEmpty))
      assertEquals(after.lengths, pool.filter(after.get(_).nonEmpty).map(_.chars).toSet)
    }
  }

  // ── The counts that a request teaches (invariant I3) ──

  property(
    "Pieces: (I3) a request teaches a count only to its pieces with no count, and the counts share its new tokens"
  ) {
    forAll(requests) { (known, request) =>
      val learned  = known.learned(request)
      val pieces   = request.sent.pieces
      val unknown  = pieces.filter(known.get(_).isEmpty)
      val left     = request.tokens - pieces.flatMap(known.get).sum
      val newChars = unknown.map(_.chars.toLong).sum + request.sent.rest
      // A request with no new piece or no new tokens teaches nothing.
      assertEquals(learned.isEmpty, unknown.isEmpty || left <= 0)
      if learned.nonEmpty then assertEquals(learned.keySet, unknown.toSet)
      // Each count is at least the characters of its piece divided by Max, so at least 50.
      learned.foreach((k, tokens) => assert(tokens >= (k.chars / TokenEstimate.Max).toLong && tokens >= 50, k.toString))
      if learned.nonEmpty then
        if newChars <= TokenEstimate.Max * left then
          // I3: the new pieces, as often as they come, get at most the new tokens.
          assert(unknown.map(learned).sum <= left, s"${unknown.map(learned).sum} of $left")
        else learned.foreach((k, tokens) => assertEquals(tokens, (k.chars / TokenEstimate.Max).toLong))
    }
  }

  test("Pieces: the counts of a request share its tokens by the characters, and a ratio above Max is at Max") {
    val (s, p1, p2) = (key("fake-a", "S" * 4_000), key("fake-a", "A" * 2_000), key("fake-a", "B" * 1_000))
    // 7,000 characters, 1,000 of them out of the pieces, and 2,000 tokens.
    val first = PieceTokens.empty.learned(counted(Vector(s, p1), Some(s), 7_000L, 2_000L))
    assertEquals(first, Map(s -> 1_142L, p1 -> 571L))
    val known = PieceTokens.empty.withNew(first)
    // The known pieces take 1,713 of the tokens. 2,300 tokens leave 587 for 2,500 new characters, above 4 for each token.
    assertEquals(known.learned(counted(Vector(s, p1, p2), Some(s), 8_500L, 2_300L)), Map(p2 -> 250L))
    // 2,500 tokens leave 787 for the 2,500 new characters, and the new piece has 1,000 of them.
    assertEquals(known.learned(counted(Vector(s, p1, p2), Some(s), 8_500L, 2_500L)), Map(p2 -> 314L))
    // The known counts take each token: assumption A1 is false for this request, so it teaches nothing.
    assertEquals(known.learned(counted(Vector(s, p1, p2), Some(s), 8_500L, 1_713L)), Map.empty)
    // A request with each piece known teaches nothing.
    assertEquals(known.learned(counted(Vector(s, p1), Some(s), 7_000L, 9_000L)), Map.empty)
  }

  // ── The measure of the tail ──

  property(
    "Pieces: with no counts, the measure counts the characters of a message at the ratio, as the tail did before"
  ) {
    forAll(Gen.listOf(Gen.choose(0, 600).map("x" * _)), Gen.choose(1.0, 4.0)) { (texts, ratio) =>
      val value = message(texts*)
      assert(math.abs(TokenMeasure.ratio(ratio).tokens(value) - Projection.text(value) / ratio) < 1e-6)
    }
  }

  test("Pieces: in the measure, a text with a count counts as its count times the scale, only for its model") {
    val big     = "B" * 300
    val pieces  = PieceTokens.empty.withNew(Map(key("fake-a", big) -> 100L))
    val measure = TokenMeasure.of("fake-a", pieces, 3.0, 2.0)
    assertEquals(measure.tokens(message(big, "abc")), 100 * 2.0 + 1.0)
    // Another text of the same length has no count, and the count of fake-a does not apply to fake-b (I1).
    assertEquals(measure.tokens(message("C" * 300)), 100.0)
    assertEquals(TokenMeasure.of("fake-b", pieces, 3.0, 2.0).tokens(message(big)), 100.0)
    // A text in a list of a message counts too.
    assertEquals(
      measure.tokens(DynamicValues.record("list" -> DynamicValue.Sequence(Chunk.single(string(big))))),
      200.0
    )
  }

  property(
    "Pieces: in a budget, a text takes the larger of its characters and its count at the ratio, and other text its characters"
  ) {
    val ratios = Gen.oneOf(1.0, 2.5, 3.7, 4.0)
    forAll(Gen.choose(PieceKey.MinChars, 6_000), Gen.choose(1L, 30_000L), ratios, Gen.oneOf(1.0, 2.0)) {
      (chars, count, ratio, scale) =>
        val text    = "D" * chars
        val pieces  = PieceTokens.empty.withNew(Map(key("fake-a", text) -> count))
        val measure = TokenMeasure.of("fake-a", pieces, ratio, scale)
        val tokens  = math.ceil(count * scale * ratio).toInt
        assertEquals(measure.budgetChars(text), chars.max(tokens))
        // A text with no count takes its characters, and so does the text of another model (I1).
        assertEquals(measure.budgetChars(text + "E"), chars + 1)
        assertEquals(TokenMeasure.of("fake-b", pieces, ratio, scale).budgetChars(text), chars)
        assertEquals(TokenMeasure.ratio(ratio).budgetChars(text), chars)
        // A message takes the sum of its texts.
        assertEquals(measure.messageChars(message(text, "abc", "")), chars.max(tokens) + 3)
    }
  }

  test("Pieces: a measure with no counts has no model, so a model change alone gives the same limit of the tail") {
    assertEquals(TokenMeasure.of("fake-a", PieceTokens.empty, 3.0, 2.0), TokenMeasure.ratio(3.0))
    assertEquals(TokenMeasure.of("fake-b", PieceTokens.empty, 3.0, 1.0), TokenMeasure.ratio(3.0))
    val limits = HarnessLimits()
    assertEquals(
      TokenEstimate.start.tail("fake-a", limits, None, 0),
      TokenEstimate.start.tail("fake-b", limits, None, 0)
    )
  }

  // ── The limit of the tail with the count of the system message ──

  test("Pieces: the count of the system message takes the place of its characters in the fixed parts of the tail") {
    val limits = HarnessLimits()
    val fixed  = HarnessLimits.FixedChars
    val ratio  = TokenMeasure.ratio(4.0)
    // A count of 7,000 tokens for 30,000 characters: the other 24,000 characters of the fixed parts stay at the ratio.
    assertEquals(
      limits.tail(None, 0, ratio, Some(SystemCount(30_000, 7_000L))).tokens,
      math.floor((100_000 * 4.0 - limits.budget - (fixed - 30_000)) / 4.0 - 7_000).toInt
    )
    // A count at the ratio gives the limit of no count.
    assertEquals(limits.tail(None, 0, ratio, Some(SystemCount(30_000, 7_500L))), limits.tail(None, 0, ratio, None))
    // A system message of more characters than the fixed parts leaves no other fixed characters.
    assertEquals(
      limits.tail(None, 0, ratio, Some(SystemCount(60_000, 15_000L))).tokens,
      math.floor((100_000 * 4.0 - limits.budget) / 4.0 - 15_000).toInt
    )
    // The scale of the part applies to the count.
    val pieces = PieceTokens.empty.withNew(Map(key("fake-a", "S" * 300) -> 1L))
    assertEquals(
      limits.tail(None, 0, TokenMeasure.of("fake-a", pieces, 2.0, 2.0), Some(SystemCount(30_000, 7_000L))).tokens,
      math.floor((100_000 * 2.0 - limits.budget - (fixed - 30_000)) / 2.0 - 14_000).toInt
    )
  }

  // ── The estimate learns the counts, and applies them ──

  test("Pieces: a record of the estimate teaches the counts and the system piece, and they apply only at the pin") {
    val limits   = HarnessLimits()
    val recorded = TokenEstimate.start.observed(first)
    assertEquals(recorded.pieces.size, 0)
    assertEquals(recorded.systemCount, None)
    assertEquals(recorded.tail("fake-a", limits, None, 0), TokenEstimate.start.tail("fake-a", limits, None, 0))
    val pinned = recorded.pinned
    assertEquals(pinned.ratio, TokenRatio.Measured(3.5))
    assertEquals((pinned.pieces.get(system), pinned.pieces.get(p1)), (Some(1_142L), Some(571L)))
    assertEquals(pinned.systemCount, Some(SystemCount(4_000, 1_142L)))
    assertEquals(
      pinned.tail("fake-a", limits, None, 0),
      limits.tail(None, 0, TokenMeasure.of("fake-a", pinned.pieces, 3.5, 1.0), Some(SystemCount(4_000, 1_142L)))
    )
    // The estimate of the request: the counts of its pieces, and its rest of 1,000 characters at the ratio.
    assertEquals(pinned.estimateOf(first.sent), RequestEstimate(math.ceil(1_713 + 1_000 / 3.5).toLong, 1_713L))
    // With no counts, the estimate is the characters at the ratio.
    assertEquals(TokenEstimate.start.estimateOf(first.sent), RequestEstimate(1_750L, 0L))
  }

  test("Pieces: a later record with other tokens keeps each count, and teaches the counts of its new pieces") {
    val pinned = TokenEstimate.start.observed(first).pinned
    val again  = pinned.observed(counted(Vector(system, p1, p2), Some(system), 8_500L, 2_500L)).pinned
    assertEquals(
      (again.pieces.get(system), again.pieces.get(p1), again.pieces.get(p2)),
      (Some(1_142L), Some(571L), Some(314L))
    )
    // Two records before one pin: the second learns from the counts of the first.
    val both =
      TokenEstimate.start.observed(first).observed(counted(Vector(system, p1, p2), Some(system), 8_500L, 2_500L))
    assertEquals(both.pinned.pieces, again.pieces)
  }

  test("Pieces: an overflow with counts of a measured request teaches the counts of the refused request at once") {
    val big     = key("fake-a", "C" * 200_000)
    val text    = "This model's maximum context length is 65536 tokens. However, you requested 70000 tokens."
    val refused = SentRequest(Vector(system, big), Some(system), 210_000L)
    val sized   = Overflow.of(ContextWindowExceededError(text), Some(refused)).getOrElse(fail("no overflow"))
    val learned = TokenEstimate.start.overflowed(sized)
    assertEquals((learned.pieces.get(system), learned.pieces.get(big)), (Some(1_333L), Some(66_666L)))
    assertEquals(learned.systemCount, Some(SystemCount(4_000, 1_333L)))
    assertEquals(learned.ratio, TokenRatio.Measured(3.0))
    // An overflow that the measure did not see teaches no counts.
    val unseen = Overflow.of(ContextWindowExceededError(text), None).getOrElse(fail("no overflow"))
    assertEquals(TokenEstimate.start.overflowed(unseen).pieces.size, 0)
  }

  test("Pieces: an overflow applies the counts of the earlier calls of the turn at once, so the call again uses them") {
    val big     = key("fake-a", "C" * 200_000)
    val newer   = key("fake-a", "N" * 4_000)
    val text    = "This model's maximum context length is 65536 tokens. However, you requested 70000 tokens."
    val refused = SentRequest(Vector(newer, p1, big), Some(newer), 210_000L)
    val sized   = Overflow.of(ContextWindowExceededError(text), Some(refused)).getOrElse(fail("no overflow"))
    // A call of the turn records the counts of `system` and `p1`. They do not apply before the pin.
    val recorded = TokenEstimate.start.observed(first)
    assertEquals(recorded.pieces.size, 0)
    val learned = recorded.overflowed(sized)
    // The overflow applies them at once: the measure of the call again counts `p1` as its count.
    assertEquals((learned.pieces.get(system), learned.pieces.get(p1)), (Some(1_142L), Some(571L)))
    assertEquals(learned.measure("fake-a").tokens(message("A" * 2_000)), 571.0)
    // The refused request teaches its new pieces with the count of `p1` known.
    assertEquals(learned.pieces.get(newer), Some(4_000L * (70_000L - 571L) / 208_000L))
    assertEquals(learned.pieces.get(big), Some(200_000L * (70_000L - 571L) / 208_000L))
    // The pin keeps each count, and the system piece of the refused request, which is newer than the record.
    assertEquals(learned.pinned.pieces, learned.pieces)
    assertEquals(learned.pinned.systemCount, learned.systemCount)
    assertEquals(learned.pinned.systemCount.map(_.chars), Some(4_000))
    assertEquals(learned.pinned.system, Some(newer))
    // A refused request with no system piece takes the system piece of the record.
    val plain = Overflow.of(ContextWindowExceededError(text), Some(SentRequest(Vector(big), None, 210_000L)))
      .getOrElse(fail("no overflow"))
    assertEquals(recorded.overflowed(plain).system, Some(system))
  }

  test("Pieces: the owner stores each new count of a model once, and a count of one model is not a count of another") {
    val written = scala.collection.mutable.ArrayBuffer.empty[(String, Map[PieceKey, Long])]
    val store   = new EstimateStore:
      def get(model      : String): Option[TokenEstimate]             = None
      def put(model      : String, value : TokenEstimate): Unit       = ()
      def putPieces(model: String, counts: Map[PieceKey, Long]): Unit = written += (model -> counts)
    val estimates = SessionEstimate(store)
    estimates.observed("fake-a", first): Unit
    assertEquals(written.toVector, Vector.empty, "a record stores nothing before the pin")
    estimates.pin()
    assertEquals(written.toVector, Vector("fake-a" -> Map(system -> 1_142L, p1 -> 571L)))
    // The same request again teaches nothing new, so the pin stores no count.
    estimates.observed("fake-a", first): Unit
    estimates.pin()
    assertEquals(written.size, 1)
    // The estimate of the second request comes from the counts.
    assertEquals(estimates.observed("fake-a", first), RequestEstimate(math.ceil(1_713 + 1_000 / 3.5).toLong, 1_713L))
    assertEquals(estimates.of("fake-b").pieces.size, 0)
  }

object PieceTokensLaws:

  def key(model: String, text: String): PieceKey = PieceKey.of(model, text)

  /** A request with the pieces `pieces`, the system piece `system` and `chars` characters, with `tokens` tokens. */
  def counted(pieces: Vector[PieceKey], system: Option[PieceKey], chars: Long, tokens: Long): CountedRequest =
    CountedRequest.of(SentRequest(pieces, system, chars), LmUsage(promptTokens = tokens, completionTokens = 1L))

  def string(text: String): DynamicValue = DynamicValue.Primitive(PrimitiveValue.String(text))

  /** A message of the history with one field for each text of `texts`. */
  def message(texts: String*): DynamicValue =
    DynamicValues.record(texts.zipWithIndex.map((text, i) => s"f$i" -> string(text))*)

  val pool: Vector[PieceKey] = (0 until 6).toVector.map(i => key("fake-a", s"$i:" + "x" * (200 + 50 * i)))

  val countMaps: Gen[Map[PieceKey, Long]] = Gen.listOf(Gen.zip(Gen.oneOf(pool), Gen.choose(-2L, 50L))).map(_.toMap)

  /** Known counts and a counted request: up to 8 keys, a part of them with a count, and pieces that can come twice. */
  val requests: Gen[(PieceTokens, CountedRequest)] =
    for
      n      <- Gen.choose(0, 8)
      sizes  <- Gen.listOfN(n, Gen.choose(200, 5_000))
      picks  <- Gen.listOf(Gen.choose(0, (n - 1).max(0)))
      knownN <- Gen.choose(0, n)
      counts <- Gen.listOfN(knownN, Gen.choose(1L, 2_000L))
      rest   <- Gen.choose(0L, 10_000L)
      tokens <- Gen.choose(0L, 60_000L)
    yield
      val keys   = sizes.toVector.zipWithIndex.map((c, i) => key("fake-a", s"$i:" + "x" * c))
      val pieces = if n == 0 then Vector.empty else picks.toVector.map(keys)
      val known  = PieceTokens.empty.withNew(keys.take(knownN).zip(counts).toMap)
      (known, counted(pieces, pieces.headOption, pieces.map(_.chars.toLong).sum + rest, tokens))

  val (system, p1, p2) = (key("fake-a", "S" * 4_000), key("fake-a", "A" * 2_000), key("fake-a", "B" * 1_000))
  val first            = counted(Vector(system, p1), Some(system), 7_000L, 2_000L)
