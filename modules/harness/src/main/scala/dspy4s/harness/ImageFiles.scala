package dspy4s.harness

import dspy4s.lm.contracts.ContentPart

import java.awt.geom.AffineTransform
import java.awt.image.{AffineTransformOp, BufferedImage, ColorConvertOp}
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, IOException}
import java.nio.file.{NoSuchFileException, Path}
import java.util.Base64
import javax.imageio.ImageIO
import scala.util.Try

/** The kinds of image that `llmQueryImages` sends (CODE_HARNESS_DESIGN.md 9, choice 24). The first bytes of a file give
  * its kind. `decodes` is true when the JDK can decode the kind, so a large image can go as a smaller copy.
  */
enum ImageKind(val media: String, val decodes: Boolean) derives CanEqual:
  case Png  extends ImageKind("image/png", true)
  case Jpeg extends ImageKind("image/jpeg", true)
  case Gif  extends ImageKind("image/gif", true)
  case Webp extends ImageKind("image/webp", false)

object ImageKind:

  /** The kind of `bytes` from their first bytes, or none for a file that is not a PNG, JPEG, GIF or WebP image. */
  def of(bytes: Array[Byte]): Option[ImageKind] =
    def starts(at: Int, values: Int*): Boolean =
      bytes.length >= at + values.size && values.indices.forall(i => (bytes(at + i) & 0xff) == values(i))
    if starts(0, 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a) then Some(Png)
    else if starts(0, 0xff, 0xd8, 0xff) then Some(Jpeg)
    else if starts(0, 'G', 'I', 'F', '8') then Some(Gif)
    else if starts(0, 'R', 'I', 'F', 'F') && starts(8, 'W', 'E', 'B', 'P') then Some(Webp)
    else None

/** An image to send: its kind and its bytes. */
final case class ImageData(kind: ImageKind, bytes: Array[Byte]):

  /** The part of a message with this image: the kind `image_url` with a `data:` URI. */
  def part: ContentPart =
    ContentPart(kind = "image_url", payload = s"data:${kind.media};base64,${Base64.getEncoder.encodeToString(bytes)}")

object ImageData:

  /** The longest side of an image that the call sends. The provider scales a larger image down to this side anyway. */
  val MaxSide: Int = 2048

  /** `image`, or a smaller copy with a long side of `MaxSide` pixels when the JDK decodes it and a side is longer. The
    * copy is a JPEG, or a PNG when the image has transparency. An image that does not decode goes as it is, and the
    * provider gives its error. The copy uses no graphics device, so it works in a JVM with no display.
    */
  def fitted(image: ImageData): ImageData =
    val decoded =
      if image.kind.decodes then Try(ImageIO.read(ByteArrayInputStream(image.bytes))).toOption.flatMap(Option(_))
      else None
    decoded.filter(i => math.max(i.getWidth, i.getHeight) > MaxSide).flatMap(smaller).getOrElse(image)

  /** The copy of `source` with a long side of `MaxSide`. The type of the copy comes from the source, because the scale
    * of the JDK gives an alpha channel to a copy with no given type.
    */
  private def smaller(source: BufferedImage): Option[ImageData] =
    val alpha  = source.getColorModel.hasAlpha
    val kind   = if alpha then BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
    val scale  = MaxSide.toDouble / math.max(source.getWidth, source.getHeight)
    val width  = math.max(1, math.round(source.getWidth * scale).toInt)
    val height = math.max(1, math.round(source.getHeight * scale).toInt)
    val op     = AffineTransformOp(AffineTransform.getScaleInstance(scale, scale), AffineTransformOp.TYPE_BILINEAR)
    Try(op.filter(converted(source, kind), BufferedImage(width, height, kind))).toOption.flatMap { scaled =>
      val (format, written) = if alpha then ("png", ImageKind.Png) else ("jpeg", ImageKind.Jpeg)
      val out               = ByteArrayOutputStream()
      Option.when(Try(ImageIO.write(scaled, format, out)).getOrElse(false))(ImageData(written, out.toByteArray))
    }

  /** `image` in the type `kind`. The copy uses `ColorConvertOp`, which needs no graphics device. */
  private def converted(image: BufferedImage, kind: Int): BufferedImage =
    if image.getType == kind then image
    else ColorConvertOp(null).filter(image, BufferedImage(image.getWidth, image.getHeight, kind))

/** The files of `llmQueryImages` (choice 24): a path with the rules of `read` in the folder of the session (`scope`),
  * or an absolute path in the temporary folder of the session (`temp`), where a command saves a download. A child has
  * no shell, so it gets no `temp`.
  *
  * `load` checks each path and file before the model call, so a refused call spends no call of the budget: at least one
  * path and at most `MaxImages`, at most `MaxBytes` for each file, and a kind of `ImageKind`.
  */
final class ImageFiles(scope: LocalFiles, temp: Option[ImageFiles.Temp]):
  import ImageFiles.*

  /** The images at `paths`, in their order, each one fitted (`ImageData.fitted`). An error names the path. */
  def load(paths: Vector[String]): Vector[ImageData] =
    if paths.isEmpty then throw IllegalArgumentException("llmQueryImages: give the path of at least one image")
    if paths.size > MaxImages then
      throw IllegalArgumentException(
        s"llmQueryImages: ${paths.size} paths are more than the limit of $MaxImages images of one call"
      )
    paths.map { path =>
      val bytes =
        try reader(path)
        catch
          case e: IllegalArgumentException => throw IllegalArgumentException(s"llmQueryImages: ${e.getMessage}")
          case _: NoSuchFileException      => throw IllegalArgumentException(s"llmQueryImages: $path does not exist")
          case e: IOException              =>
            throw IllegalArgumentException(s"llmQueryImages: $path cannot be read: ${e.getClass.getSimpleName}")
      val kind = ImageKind.of(bytes).getOrElse(
        throw IllegalArgumentException(s"llmQueryImages: $path is not a PNG, JPEG, GIF or WebP image")
      )
      ImageData.fitted(ImageData(kind, bytes))
    }

  private def reader(path: String): Array[Byte] =
    val inTemp =
      for
        t    <- temp
        p    <- Try(Path.of(path)).toOption
        real <- t.inside(p)
      yield t.files.bytes(real.toString, MaxBytes)
    inTemp.getOrElse(scope.bytes(path, MaxBytes))

object ImageFiles:

  /** The most images of one call. */
  val MaxImages: Int = 8

  /** The most bytes of one file: 20 MB. */
  val MaxBytes: Int = 20 * 1024 * 1024

  /** The temporary folder of a session: its path as the session gives it in TMPDIR (`shown`), its real path, and its
    * files with the rules of the session.
    */
  final case class Temp(shown: Path, real: Path, files: LocalFiles):

    /** The real path of `path` when it is an absolute path in this folder, as given or as a real path. */
    def inside(path: Path): Option[Path] =
      val normal = path.normalize
      if !normal.isAbsolute then None
      else if normal.startsWith(real) then Some(normal)
      else if normal.startsWith(shown) then Some(real.resolve(shown.relativize(normal)))
      else None
