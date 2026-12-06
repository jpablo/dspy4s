package dspy4s.harness.host

import dspy4s.harness.HarnessLimits
import dspy4s.harness.guest.SessionSchemas.given
import dspy4s.harness.guest.{Mode, StrategyName}
import dspy4s.harness.kernel.{SessionBase, SessionConfig, SessionId}
import zio.blocks.schema.Schema
import zio.blocks.schema.json.{Json, WriterConfig}

import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import scala.util.{Try, Using}

/** A person's preferences for one session. A missing value inherits the session setting or the runtime default. */
final case class SessionOverrides(
    model          : Option[ModelPair]    = None,
    modelOptions   : Map[String, Json]    = Map.empty,
    access         : Mode                 = Mode.full,
    strategy       : Option[StrategyName] = None,
    instructions   : Option[String]       = None,
    exchangeLog    : Option[Boolean]      = None,
    cellWallMinutes: Option[Int]          = None,
    unattendedTurns: Option[Int]          = None,
    limits         : Map[String, Int]     = Map.empty
) derives Schema, CanEqual:

  private[host] def limitsFrom(base: HarnessLimits): HarnessLimits =
    SessionDefaults(cellWallMinutes = cellWallMinutes, unattendedTurns = unattendedTurns, limitOverrides = limits)
      .limitsFrom(base)

  private[host] def adjusted(base: SessionConfig, catalog: => ModelCatalog, steps: Int): SessionConfig =
    val chosen = model.fold(base.model)(pair =>
      pair.choice(
        catalog.entry(pair).fold(Map.empty[String, Json])(ModelCatalog.startOptions)
      )
    )
    val next = base.copy(
      model = chosen.copy(options = chosen.options ++ modelOptions),
      mode = base.mode.meet(access),
      strategy = strategy.getOrElse(base.strategy),
      steps = steps
    )
    if next == base then base
    else next.copy(inherited = Some(SessionBase(base.steps, base.mode, base.strategy, base.model)))

  private[host] def problem: Option[String] =
    if cellWallMinutes.exists(n => n < 0 || n > SessionDefaults.MaxWallMinutes) then
      Some("Cell wall time is out of range.")
    else if unattendedTurns.exists(_ < 0) then Some("Unattended turn limit is out of range.")
    else if strategy.exists(s => !SessionDefaults.workStrategies.contains(s)) then
      Some("Select an available context strategy.")
    else if instructions.exists(_.length > SessionOverrides.MaxPromptChars) then Some("The instructions are too long.")
    else
      RuntimeLimit.values.find(limit => limits.get(limit.key).exists(n => !limit.accepts(n)))
        .map(limit => s"${limit.label} is out of range.")

object SessionOverrides:
  val MaxPromptChars = 32_000

final case class SavedSessionOverrides(revision: String = "", value: SessionOverrides = SessionOverrides())
    derives Schema, CanEqual

/** The overrides live beside the session journal. An open reads one revision, and a save atomically replaces it without
  * taking the host's session lock or writing the journal.
  */
final class SessionOverrideStore(root: Path):
  import SessionOverrideStore.*

  private def path(session: SessionId): Path = SessionFile.folderOf(root).resolve(s"${session.value}.config.json")

  def read(session: SessionId): Either[String, SavedSessionOverrides] =
    if !SessionId.valid(session.value) then Left("The session ID is invalid.")
    else
      val file = path(session)
      if !Files.exists(file) then Right(SavedSessionOverrides())
      else
        Try(Files.readString(file, UTF_8)).toEither.left.map(_ => "Could not read the session overrides.").flatMap {
          raw =>
            codec.decode(raw).left.map(_ => "The session overrides file is invalid.").flatMap { saved =>
              saved.value.problem.toLeft(saved)
            }
        }

  def save(session: SessionId, revision: String, value: SessionOverrides): Either[String, Unit] =
    if !SessionId.valid(session.value) || !Files.isRegularFile(SessionFile.pathOf(root, session)) then
      Left("The session has no journal.")
    else
      value.problem.toLeft(()).flatMap { _ =>
        SessionOverrideStore.synchronized {
          Try {
            val file = path(session)
            val lock = file.resolveSibling(file.getFileName.toString + ".lock")
            Using.resource(FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) { channel =>
              Using.resource(channel.lock()) { _ =>
                read(session).flatMap { before =>
                  if before.revision != revision then Left("The saved overrides changed. Review them and save again.")
                  else
                    if before.value != value then
                      replace(file, SavedSessionOverrides(UUID.randomUUID().toString, value))
                    Right(())
                }
              }
            }
          }.toEither.left.map(_ => "Could not save the session overrides.").flatten
        }
      }

object SessionOverrideStore:
  private val codec = summon[Schema[SavedSessionOverrides]].jsonCodec

  private def replace(file: Path, value: SavedSessionOverrides): Unit =
    val temporary = Files.createTempFile(file.getParent, ".session-config-", ".tmp")
    try
      if temporary.getFileSystem.supportedFileAttributeViews().contains("posix") then
        Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------")): Unit
      Files.write(temporary, codec.encode(value, WriterConfig.withIndentionStep(2))): Unit
      Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE): Unit
    finally Files.deleteIfExists(temporary): Unit
