package dspy4s.harness.host

import zio.blocks.schema.Schema
import zio.blocks.schema.json.{JsonCodec, WriterConfig}

import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.{BasicFileAttributes, PosixFilePermissions}
import java.nio.file.{Files as JFiles, Path, StandardCopyOption, StandardOpenOption}
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** The files of the providers and the models in `folder`, the folder `~/.dspy4s/harness` of the home folder
  * (docs/code-harness/PROVIDERS.md, 4): `providers/NAME.json`, `cache/models/NAME.json` and `settings.json`.
  *
  * A write goes to a temporary file in the same folder first, and then a move replaces the old file, so a reader never
  * sees half a file. A provider file and its folder are for the owner only (`0600` and `0700`), because the file can
  * hold a key.
  */
final class ProviderStore(val folder: Path):
  import ProviderStore.*

  val providersDir: Path = folder.resolve("providers")
  val cacheDir: Path     = folder.resolve("cache").resolve("models")
  val settingsFile: Path = folder.resolve("settings.json")

  /** True when the folder `providers` exists. With no such folder, the client imports the `.env` files once (9). */
  def initialized: Boolean = JFiles.isDirectory(providersDir)

  def providerPath(name: String): Path = providersDir.resolve(s"$name.json")
  def cachePath(name   : String): Path = cacheDir.resolve(s"$name.json")

  /** The path of the provider file of `name` as a person types it: `~` for the home folder of the process, for example
    * `~/.dspy4s/harness/providers/openai.json` (PROVIDERS.md, 15.2). A store outside the home folder gives the whole
    * path.
    */
  def shownPath(name: String): String =
    val path = providerPath(name).toAbsolutePath.normalize
    Option(System.getProperty("user.home")).filter(_.nonEmpty).map(h => Path.of(h).toAbsolutePath.normalize) match
      case Some(home) if path.startsWith(home) && !path.equals(home) => s"~/${home.relativize(path)}"
      case _                                                         => path.toString

  /** Writes `"nativeReasoning": true` in the entry of `pair` after a reply of its model proved native reasoning, when
    * the entry in the provider file of now has no such field (PROVIDERS.md, rule 12). The settings lock covers the read
    * and write, so a change to the configuration or a second announcement cannot overwrite another edit.
    */
  def fillNative(pair: ModelPair): Either[String, NativeFill] =
    withSettingsLock {
      provider(pair.provider).flatMap {
        case None       => Right(NativeFill.Unchanged)
        case Some(file) =>
          val (fill, after) = ModelCatalog.proved(file, pair.model)
          if fill == NativeFill.Filled then writeSecret(providerPath(pair.provider), providerCodec, after)
          Right(fill)
      }
    }

  /** The catalog of the files, and a problem for each file that does not read or that is not right. A provider file
    * with a problem is not in the providers of the catalog: it is in `broken`, with its path as a person types it
    * (`shownPath`) and its problem, so `/providers remove` can delete it. A cache with a problem is not in the catalog,
    * and the next refresh makes it again.
    */
  def read(): (ModelCatalog, Vector[String]) =
    val providers = jsonFiles(providersDir).map((name, path) => (name, path, readProvider(name, path)))
    val listed    = jsonFiles(cacheDir).map { (name, path) =>
      decoded(path, listedCodec).map(name -> _)
    }
    val settings = readSettings()
    val catalog  = ModelCatalog(
      providers.collect { case (name, _, Right(file)) => name -> file }.toMap,
      listed.collect { case Right(l) => l }.toMap,
      settings.getOrElse(ModelSettings()),
      providers.collect { case (name, _, Left(rest)) => name -> s"${shownPath(name)}$rest" }.toMap
    )
    val problems = providers.collect { case (_, path, Left(rest)) => s"${relative(path)}$rest" } ++
      listed.collect { case Left(p) => p } ++ settings.left.toOption
    (catalog, problems)

  /** Updates the defaults from the current files. The settings lock covers the read and the atomic replacement. */
  def updateSettings(change: ModelCatalog => Either[String, ModelSettings]): Either[String, ModelSettings] =
    withSettingsLock {
      readSettings().flatMap { current =>
        change(read()._1.copy(settings = current)).map { changed =>
          if changed != current then write(settingsFile, settingsCodec, changed)
          changed
        }
      }
    }

  /** Updates a single provider from the current files, under the same lock as settings and CLI edits. */
  def updateProvider(name: String)(change: ModelCatalog => Either[String, ProviderFile]): Either[String, Unit] =
    if !ModelCatalog.validName(name) then Left("Enter a valid provider name.")
    else
      withSettingsLock {
        for
          current  <- provider(name)
          settings <- readSettings()
          changed  <- change(read()._1.copy(settings = settings))
          _        <- ModelCatalog.problems(name, changed).headOption.toLeft(())
        yield if !current.contains(changed) then writeSecret(providerPath(name), providerCodec, changed)
      }

  def settingsRevision: String = stampOf(settingsFile)

  def providerRevision(name: String): String =
    if ModelCatalog.validName(name) then stampOf(providerPath(name)) else "gone"

  /** The provider file of `name`, or none when it has no file. */
  def provider(name: String): Either[String, Option[ProviderFile]] =
    val path = providerPath(name)
    if !JFiles.exists(path) then Right(None)
    else readProvider(name, path).map(Some(_)).left.map(rest => s"${relative(path)}$rest")

  /** A stamp of each file of the store, by its kind and name, for example `providers/NAME` (`ModelResolver`). A stamp
    * holds the time of the last change, the file key and the size of the file. A write of the client puts a new file in
    * place of the old one, so the file key changes also when the clock gives the same time. A file that goes away
    * during the read has the stamp `gone`.
    */
  def stamps: Map[String, String] =
    val files = jsonFiles(providersDir).map((name, path) => s"providers/$name" -> path) ++
      jsonFiles(cacheDir).map((name, path) => s"cache/$name" -> path) ++
      Option.when(JFiles.exists(settingsFile))("settings" -> settingsFile)
    files.map((key, path) => key -> stampOf(path)).toMap

  private def stampOf(path: Path): String =
    Try(JFiles.readAttributes(path, classOf[BasicFileAttributes])).fold(
      _ => "gone",
      a => s"${a.lastModifiedTime.to(TimeUnit.NANOSECONDS)}/${a.fileKey}/${a.size}"
    )

  /** Writes each file that differs between `before` and `after`, and deletes the files of a provider that `after` does
    * not hold. A provider file with a problem gives an error, and no write. A file that failed the checks in `before`
    * (`broken`) and that `after` does not hold goes away too, unless a person fixed it after the read of `before`.
    */
  def save(before: ModelCatalog, after: ModelCatalog): Either[String, Unit] =
    val bad = after.providers.toVector.sortBy(_._1).flatMap((name, file) => ModelCatalog.problems(name, file))
    bad.headOption.toLeft(()).flatMap { _ =>
      val settingsChanged = before.settings != after.settings
      val providerChanges = (before.providers.keySet ++ after.providers.keySet)
        .filter(name => before.providers.get(name) != after.providers.get(name))
      val brokenGone = before.broken.keySet -- after.broken.keySet
      if settingsChanged || providerChanges.nonEmpty || brokenGone.nonEmpty then
        withSettingsLock {
          val current         = readSettings().getOrElse(before.settings)
          val hidesNewDefault = current.defaultModel.filterNot(before.settings.defaultModel.contains).exists { pair =>
            providerChanges.contains(pair.provider) && !after.isVisible(pair)
          }
          if settingsChanged && current != before.settings then Left("The defaults changed. Try the command again.")
          else if hidesNewDefault then Left(ModelCatalog.DefaultHint)
          else if providerChanges.exists(name =>
              provider(name).fold(_ => before.providers.contains(name), _ != before.providers.get(name))
            ) || brokenGone.exists(name => provider(name).exists(_.isDefined))
          then Left("A provider changed. Review the current values and try the command again.")
          else saveFiles(before, after)
        }
      else saveFiles(before, after)
    }

  private def saveFiles(before: ModelCatalog, after: ModelCatalog): Either[String, Unit] =
    Try {
      after.providers.foreach { (name, file) =>
        if !before.providers.get(name).contains(file) then writeSecret(providerPath(name), providerCodec, file)
      }
      (before.providers.keySet -- after.providers.keySet ++ (before.broken.keySet -- after.broken.keySet))
        .foreach(name => JFiles.deleteIfExists(providerPath(name)))
      after.listed.foreach { (name, models) =>
        if !before.listed.get(name).contains(models) then write(cachePath(name), listedCodec, models)
      }
      (before.listed.keySet -- after.listed.keySet).foreach(name => JFiles.deleteIfExists(cachePath(name)))
      if before.settings != after.settings then write(settingsFile, settingsCodec, after.settings)
      // The import of the `.env` files makes the folder also when it makes no provider (9).
      makeFolder(providersDir, secret = true)
    }.toEither.left.map(e => s"The client cannot write the files in $folder: ${e.getMessage}")

  private def withSettingsLock[A](change: => Either[String, A]): Either[String, A] =
    ProviderStore.synchronized {
      Try {
        makeFolder(folder, secret = false)
        val lock = folder.resolve("settings.lock")
        Using.resource(FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { channel =>
          Using.resource(channel.lock())(_ => change)
        }
      }.toEither.left.map(e => s"The client cannot update settings in $folder: ${e.getMessage}").flatten
    }

  private def readSettings(): Either[String, ModelSettings] =
    if !JFiles.exists(settingsFile) then Right(ModelSettings())
    else
      decoded(settingsFile, settingsCodec).flatMap { settings =>
        val defaults = settings.session
        val invalid  =
          RuntimeLimit.values.find(limit => defaults.limitOverrides.get(limit.key).exists(!limit.accepts(_)))
        if defaults.cellWallMinutes.exists(n => n < 0 || n > SessionDefaults.MaxWallMinutes) then
          Left("The cell wall time in settings.json is out of range.")
        else if defaults.unattendedTurns.exists(_ < 0) then
          Left("The unattended turn limit in settings.json is negative.")
        else if !SessionDefaults.workStrategies.contains(defaults.workStrategy) then
          Left("The work context strategy in settings.json is not available.")
        else
          invalid.map(limit =>
            s"The ${limit.label.toLowerCase(java.util.Locale.ROOT)} in settings.json is out of range."
          )
            .toLeft(settings)
      }

  /** The provider file of `name` at `path`, or its problem: the words that come after the path of the file, as
    * ` is not right: ...` or `: ...`. So `read` puts the problem after the path that each reader needs.
    */
  private def readProvider(name: String, path: Path): Either[String, ProviderFile] =
    decodedRest(path, providerCodec).flatMap { file =>
      ModelCatalog.problems(name, file).headOption.map(p => s": $p").toLeft(file)
    }

  private def decoded[A](path: Path, codec: JsonCodec[A]): Either[String, A] =
    decodedRest(path, codec).left.map(rest => s"${relative(path)}$rest")

  /** The value of the file `path`, or its problem: the words that come after the path of the file. */
  private def decodedRest[A](path: Path, codec: JsonCodec[A]): Either[String, A] =
    Try(JFiles.readString(path, UTF_8)).toEither.left.map(e => s": ${e.getMessage}").flatMap { text =>
      codec.decode(text).left.map(e => s" is not right: ${placeOf(e.getMessage)}")
    }

  /** The first line of the error `message` of the codec, up to its dump of the text. A dump of a provider file can show
    * its key, so the error keeps only the words and the offset.
    */
  private def placeOf(message: String): String =
    Option(message).getOrElse("").linesIterator.nextOption().getOrElse("").split(", buf", 2).head.take(200)

  private def relative(path: Path): String = folder.relativize(path).toString

  /** The `.json` files of `dir`, by the name of each file with no `.json`, in order. */
  private def jsonFiles(dir: Path): Vector[(String, Path)] =
    if !JFiles.isDirectory(dir) then Vector.empty
    else
      Using.resource(JFiles.list(dir)) { paths =>
        paths.iterator.asScala.toVector.filter(p => p.getFileName.toString.endsWith(".json") && JFiles.isRegularFile(p))
      }.map(p => p.getFileName.toString.stripSuffix(".json") -> p).sortBy(_._1)

  private def write[A](path: Path, codec: JsonCodec[A], value: A): Unit =
    makeFolder(path.getParent, secret = false)
    replace(path, codec, value, secret = false)

  private def writeSecret[A](path: Path, codec: JsonCodec[A], value: A): Unit =
    makeFolder(path.getParent, secret = true)
    replace(path, codec, value, secret = true)

  private def replace[A](path: Path, codec: JsonCodec[A], value: A, secret: Boolean): Unit =
    val temp = JFiles.createTempFile(path.getParent, s".${path.getFileName}", ".tmp")
    try
      // The mode comes before the text, so the key is never in a file that others can read.
      if secret then owned(temp, "rw-------")
      JFiles.write(temp, codec.encode(value, WriterConfig.withIndentionStep(2))): Unit
      JFiles.move(temp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE): Unit
    finally JFiles.deleteIfExists(temp): Unit

  private def makeFolder(dir: Path, secret: Boolean): Unit =
    if !JFiles.isDirectory(dir) then
      JFiles.createDirectories(dir): Unit
      if secret then owned(dir, "rwx------")

  /** Sets the POSIX mode `mode` of `path`. A file system with no POSIX modes keeps its own. */
  private def owned(path: Path, mode: String): Unit =
    Try(JFiles.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode))): Unit

object ProviderStore:

  /** The store of the home folder `home`: `home/.dspy4s/harness`. */
  def of(home: Path): ProviderStore = ProviderStore(home.resolve(".dspy4s").resolve("harness"))

  private val providerCodec: JsonCodec[ProviderFile]  = summon[Schema[ProviderFile]].jsonCodec
  private val listedCodec: JsonCodec[ListedModels]    = summon[Schema[ListedModels]].jsonCodec
  private val settingsCodec: JsonCodec[ModelSettings] = summon[Schema[ModelSettings]].jsonCodec
