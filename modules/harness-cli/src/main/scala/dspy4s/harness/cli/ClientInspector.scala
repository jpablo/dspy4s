package dspy4s.harness.cli

import dspy4s.harness.inspect.{Inspector, Served}
import dspy4s.harness.kernel.SessionId

import java.io.IOException
import java.nio.file.{Files, Path, StandardOpenOption}

/** The root keeps the startup preference. The client owns the lifetime of the server it starts. */
private[cli] final class ClientInspector(root: Path, port: Int) extends AutoCloseable:
  private val enabledFile = root.resolve("inspect.enabled")
  private var served      = Option.empty[Served]
  private var closed      = false

  def atStartup(session: SessionId, noInspect: Boolean): Option[String] =
    if noInspect then Some(setEnabled(session, false))
    else Option.when(root.toString.nonEmpty && Files.isRegularFile(enabledFile))(start(session))

  // The terminal and an approved command from a cell can change the setting at the same time.
  def setEnabled(session: SessionId, on: Boolean): String =
    synchronized {
      if closed then "The inspector client has closed."
      else if root.toString.isEmpty then "This client knows no root, so it has no inspector."
      else
        try
          if on then
            Files.newOutputStream(enabledFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).close()
            s"${start(session)} Automatic inspector startup is on for this root."
          else
            stop()
            Files.deleteIfExists(enabledFile): Unit
            "Automatic inspector startup is off for this root."
        catch case e: IOException => s"Could not save the inspector setting for $root. ${e.getMessage}"
    }

  private def start(session: SessionId): String =
    val next = served.filter(_.owned) match
      case Some(own) => Right(own)
      case None      => Inspector.serve(root, port)
    next match
      case Left(error) => s"The inspector did not start: $error"
      case Right(now)  =>
        served = Some(now)
        Cli.inspectText(now, session, port)

  private def stop(): Unit =
    served.foreach(_.close())
    served = None

  def close(): Unit =
    synchronized {
      closed = true
      stop()
    }
