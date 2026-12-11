package dspy4s.harness

import dspy4s.core.contracts.{DspyError, DynamicValues, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.guest.Files
import dspy4s.harness.sandbox.{HostList, Profiles}
import dspy4s.lm.contracts.{LanguageModel, LmMode, LmOutput, LmRequest, LmResponse}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import munit.FunSuite

import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, RandomAccessFile}
import java.nio.file.{Files as JFiles, Path}
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import javax.imageio.ImageIO
import scala.jdk.CollectionConverters.*

/** The laws of `llmQueryImages` (CODE_HARNESS_DESIGN.md 9, choice 24): the kinds and the size of the images, the rules
  * of the paths, and the handler in `LeafLlm`, with a fake model that records each request.
  */
class ImageLaws extends FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  /** An image of `width` x `height` pixels in `format`, with transparency when `alpha`. No graphics device. */
  private def image(width: Int, height: Int, format: String, alpha: Boolean = false): Array[Byte] =
    val picture =
      BufferedImage(width, height, if alpha then BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
    picture.setRGB(0, 0, if alpha then 0x80ff0000 else 0xff0000)
    val out = ByteArrayOutputStream()
    assert(ImageIO.write(picture, format, out), s"no writer for $format")
    out.toByteArray

  private val webp: Array[Byte] = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 FAKE".getBytes("ISO-8859-1")

  private def size(bytes: Array[Byte]): (Int, Int) =
    val decoded = ImageIO.read(ByteArrayInputStream(bytes))
    (decoded.getWidth, decoded.getHeight)

  /** A model that records each request and answers `reply`, with image input when `images`. */
  private final class FakeVision(images: Boolean, reply: String = "FAKE-ANSWER") extends LanguageModel:
    val requests: ConcurrentLinkedQueue[LmRequest]                                    = ConcurrentLinkedQueue()
    def id: String                                                                    = "fake-vision"
    def mode: LmMode                                                                  = LmMode.Chat
    override def supportsImageInput: Boolean                                          = images
    def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
      requests.add(request): Unit
      Right(LmResponse(Vector(LmOutput(text = reply))))

  private val subQuery =
    Predict(Signature.derived[SubQuery, SubAnswer]("subQuery", Harness.subQueryInstructions), name = Some("subQuery"))

  private val Options = DynamicValues.record("reasoning_effort" -> DynamicValues.string("low"))

  private final case class Setup(place: Place, budget: Budget, llm: LeafLlm, files: LocalFiles)

  /** A place with a fake model in the context, a budget of `limit` calls, and a `LeafLlm` with the image files of the
    * root and of the temporary folder of the place, or with none when `withImages` is false.
    */
  private def withSetup(model: FakeVision, limit: Int = 3, withImages: Boolean = true)(body: Setup => Unit): Unit =
    val place = Place()
    try RuntimeEnvironment.withContext(RuntimeContext(lm = Some(model))) {
        val profile = Profiles.forMode(HarnessEnv.taskMode, place.root, place.layout, HostList.empty)
        val scope   = LocalFiles(place.root, profile, place.layout.secretNames)
        val temp    = ImageFiles.Temp(place.temp, place.temp, LocalFiles(place.temp, profile, place.layout.secretNames))
        val images  = Option.when(withImages)(ImageFiles(scope, Some(temp)))
        val budget  = Budget(limit)
        val llm     = LeafLlm(subQuery, () => budget, HostThreads.ofThisThread(), 2, () => Options, images)
        body(Setup(place, budget, llm, scope))
      }
    finally place.close()

  private def failure(body: => Any): String =
    try fail(s"the call gave no error, but ${body}")
    catch case e: RuntimeException => e.getMessage

  // ── The kinds and the size ──

  test("Images: the first bytes give the kind, and a text file is no image") {
    assertEquals(ImageKind.of(image(4, 4, "png")), Some(ImageKind.Png))
    assertEquals(ImageKind.of(image(4, 4, "jpeg")), Some(ImageKind.Jpeg))
    assertEquals(ImageKind.of(image(4, 4, "gif")), Some(ImageKind.Gif))
    assertEquals(ImageKind.of(webp), Some(ImageKind.Webp))
    assertEquals(ImageKind.of("FAKE-NOT-AN-IMAGE".getBytes("UTF-8")), None)
    assertEquals(ImageKind.of(Array.emptyByteArray), None)
    // The bytes of a PNG with a wrong end of its signature are no PNG.
    assertEquals(ImageKind.of(image(4, 4, "png").updated(7, 0.toByte)), None)
  }

  test("Images: a side over 2048 pixels gives a copy with a long side of 2048, and a small image goes as it is") {
    val wide = ImageData.fitted(ImageData(ImageKind.Png, image(3000, 1000, "png")))
    assertEquals(wide.kind, ImageKind.Jpeg)
    assertEquals(size(wide.bytes), (2048, 683))
    val tall = ImageData.fitted(ImageData(ImageKind.Jpeg, image(500, 4096, "jpeg")))
    assertEquals(tall.kind, ImageKind.Jpeg)
    assertEquals(size(tall.bytes), (250, 2048))
    // An image with transparency keeps it, so its copy is a PNG.
    val clear = ImageData.fitted(ImageData(ImageKind.Png, image(4000, 10, "png", alpha = true)))
    assertEquals(clear.kind, ImageKind.Png)
    assertEquals(size(clear.bytes)._1, 2048)
    val small = image(2048, 30, "png")
    assert(ImageData.fitted(ImageData(ImageKind.Png, small)).bytes.sameElements(small))
    // The JDK cannot decode WebP, so it goes as it is.
    assert(ImageData.fitted(ImageData(ImageKind.Webp, webp)).bytes.sameElements(webp))
  }

  test("Images: the part of an image is image_url with a data URI of its kind") {
    val bytes = image(2, 2, "png")
    val part  = ImageData(ImageKind.Png, bytes).part
    assertEquals(part.kind, "image_url")
    assertEquals(part.payload, s"data:image/png;base64,${Base64.getEncoder.encodeToString(bytes)}")
  }

  // ── The paths ──

  test("Images: a path has the rules of read, or it is an absolute path in TMPDIR, and each error names the path") {
    withSetup(FakeVision(images = true)) { setup =>
      val place = setup.place
      JFiles.write(place.root.resolve("a.png"), image(3, 3, "png")): Unit
      JFiles.write(place.temp.resolve("b.gif"), image(3, 3, "gif")): Unit
      JFiles.write(place.outside.resolve("c.png"), image(3, 3, "png")): Unit
      JFiles.write(place.root.resolve(".env.png"), image(3, 3, "png")): Unit
      val files = ImageFiles(
        setup.files,
        Some(ImageFiles.Temp(
          place.temp,
          place.temp,
          LocalFiles(place.temp, profileOf(place), place.layout.secretNames)
        ))
      )
      val loaded =
        files.load(Vector("a.png", place.root.resolve("a.png").toString, place.temp.resolve("b.gif").toString))
      assertEquals(loaded.map(_.kind), Vector(ImageKind.Png, ImageKind.Png, ImageKind.Gif))
      val refused = Vector(
        place.outside.resolve("c.png").toString -> "is outside the workspace",
        ".env.png"                              -> "is closed to this session",
        "a.txt"                                 -> "a.txt is not a PNG, JPEG, GIF or WebP image",
        "missing.png"                           -> "missing.png does not exist",
        "../outside/c.png"                      -> "is outside the workspace"
      )
      refused.foreach { (path, words) =>
        val error = failure(files.load(Vector(path)))
        assert(error.startsWith("llmQueryImages: ") && error.contains(words), s"$path: $error")
      }
      assert(failure(files.load(Vector.empty)).contains("at least one image"))
      assert(failure(files.load(Vector.fill(9)("a.png"))).contains("9 paths are more than the limit of 8 images"))
      // A child gets no TMPDIR.
      val child = ImageFiles(setup.files, None)
      assert(failure(child.load(Vector(place.temp.resolve("b.gif").toString))).contains("is outside the workspace"))
    }
  }

  test("Images: a file of more than 20 MB fails before a full read, also when its first bytes are an image") {
    withSetup(FakeVision(images = true)) { setup =>
      val path = setup.place.root.resolve("big.png")
      JFiles.write(path, image(3, 3, "png")): Unit
      val file = RandomAccessFile(path.toFile, "rw")
      try file.setLength(ImageFiles.MaxBytes.toLong + 1)
      finally file.close()
      val error = failure(ImageFiles(setup.files, None).load(Vector("big.png")))
      assert(error.contains(s"big.png has more than ${ImageFiles.MaxBytes} bytes"), error)
    }
  }

  test("Images: a path in TMPDIR as the session shows it reads the real folder") {
    withSetup(FakeVision(images = true)) { setup =>
      val real = Path.of("/fake/real/tmp")
      val temp = ImageFiles.Temp(Path.of("/fake/tmp"), real, setup.files)
      assertEquals(temp.inside(Path.of("/fake/tmp/a/b.png")), Some(real.resolve("a/b.png")))
      assertEquals(temp.inside(Path.of("/fake/real/tmp/c.png")), Some(real.resolve("c.png")))
      assertEquals(temp.inside(Path.of("/fake/tmp/../x.png")), None)
      assertEquals(temp.inside(Path.of("b.png")), None)
    }
  }

  // ── The handler ──

  test("Images: a call sends one request with the prompt and a data URI for each image, and spends one call") {
    val model = FakeVision(images = true)
    withSetup(model) { setup =>
      val bytes = image(3, 3, "png")
      JFiles.write(setup.place.root.resolve("a.png"), bytes): Unit
      given Files = setup.files
      assertEquals(setup.llm.queryImages("FAKE-WHAT-IS-THIS", Vector("a.png", "a.png")), "FAKE-ANSWER")
      assertEquals(setup.budget.left, 2)
      val sent = model.requests.asScala.toVector match
        case Vector(one) => one
        case other       => fail(s"${other.size} requests")
      assertEquals(sent.model, "fake-vision")
      assertEquals(sent.options, Options)
      val parts = sent.messages.flatMap(_.parts)
      assertEquals(parts.map(_.kind), Vector("text", "image_url", "image_url"))
      assertEquals(parts.head.payload, "FAKE-WHAT-IS-THIS")
      assertEquals(parts(1).payload, s"data:image/png;base64,${Base64.getEncoder.encodeToString(bytes)}")
    }
  }

  test("Images: a model with no image input, a refused path and a spent budget send no request and spend no call") {
    val text = FakeVision(images = false)
    withSetup(text) { setup =>
      JFiles.write(setup.place.root.resolve("a.png"), image(3, 3, "png")): Unit
      given Files = setup.files
      val error   = failure(setup.llm.queryImages("q", Vector("a.png")))
      assertEquals(error, LeafLlm.noImages("fake-vision"))
      assert(error.contains("\"images\": true"), error)
      assertEquals(text.requests.size, 0)
      assertEquals(setup.budget.left, 3)
    }
    val vision = FakeVision(images = true)
    withSetup(vision) { setup =>
      given Files = setup.files
      assert(failure(setup.llm.queryImages("q", Vector("a.txt"))).contains("is not a PNG"))
      assertEquals(vision.requests.size, 0)
      assertEquals(setup.budget.left, 3)
    }
    withSetup(vision, limit = 0) { setup =>
      JFiles.write(setup.place.root.resolve("a.png"), image(3, 3, "png")): Unit
      given Files = setup.files
      assert(failure(setup.llm.queryImages("q", Vector("a.png"))).startsWith("llmQueryImages: "))
      assertEquals(vision.requests.size, 0)
    }
  }

  test("Images: an empty answer fails the call, and a session with no image files gets an error") {
    val blank = FakeVision(images = true, reply = "  ")
    withSetup(blank) { setup =>
      JFiles.write(setup.place.root.resolve("a.png"), image(3, 3, "png")): Unit
      given Files = setup.files
      assertEquals(failure(setup.llm.queryImages("q", Vector("a.png"))), "llmQueryImages: the model gave no text")
      assertEquals(blank.requests.size, 1)
    }
    withSetup(FakeVision(images = true), withImages = false) { setup =>
      given Files = setup.files
      assertEquals(failure(setup.llm.queryImages("q", Vector("a.png"))), "llmQueryImages: this session reads no files")
    }
  }

  private def profileOf(place: Place) = Profiles.forMode(HarnessEnv.taskMode, place.root, place.layout, HostList.empty)
