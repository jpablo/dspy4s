package dspy4s.harness.cli

import dspy4s.harness.host.{ClientCommands, SessionHandle}
import dspy4s.harness.kernel.{Command, ModelChoice, RequestId, SessionId}

import java.util.UUID

/** The commands of the client that a cell runs with `command(line)` (phase 2 of the manual, the request of 2026-12-02):
  * the `ClientCommands` that the client gives the host. A view gives the same text as the line of the person (the views
  * of Views.scala), and a change sends the same kernel commands (`commandsFor`) to the session through `run`, so a
  * refusal of the session comes back as an error.
  *
  * The harness checks the kind of the line first (`ClientCommand.kindOf`), and the guard asks the person before a
  * change. So this class runs only a view or a change, and it refuses each other line.
  *
  * The lines of the models (docs/code-harness/PROVIDERS.md, 7) go through `models`: `/model`, `/models`, `/models
  * --all` and `/providers` are views, and `/model NAME` and `/models` with a word are changes. A `/providers` line with
  * a word is for the person only, so the harness refuses it before it comes here, and this class refuses it too.
  *
  * @param handleOf
  *   the handle of an open session of the host
  * @param facts
  *   the facts of the model of a session
  * @param inspect
  *   the link of `/inspect` to the page of a session, from the loop of the client
  * @param models
  *   the provider files of the client, or none for a client with no such files
  */
final class ModelCommands(
    handleOf: SessionId => Either[String, SessionHandle],
    facts   : ModelChoice => ModelFacts,
    client  : ClientFacts,
    home    : String,
    inspect : SessionId => String,
    models  : Option[ModelDesk] = None
) extends ClientCommands:

  def run(session: SessionId, line: String): Either[String, String] =
    handleOf(session).flatMap(handle => runOn(handle, parseLine(line), line.trim))

  private def runOn(handle: SessionHandle, parsed: Line, line: String): Either[String, String] =
    val state                  = handle.state
    def factsNow(): ModelFacts = facts(state.config.model)
    parsed match
      case Line.Model(None)       => desk.map(_.modelText(state.config.model))
      case Line.Model(Some(name)) => desk.flatMap(_.switch(name, state.config.model)).flatMap {
          case (None, text)         => Right(text)
          case (Some(choice), text) => handle.run(Command.ChangeModel(choice)).map(_ => text).left.map(e =>
              s"the session refused the command: ${e.words}"
            )
        }
      case Line.Models(modelsLine)            => desk.flatMap(_.models(modelsLine))
      case Line.Providers(ProvidersLine.Show) => desk.flatMap(_.providers(ProvidersLine.Show, Answers.none))
      case Line.Providers(_)                  =>
        Left(s"$line: only the person changes a provider. Tell the person to type the /providers line.")
      case Line.Status =>
        val pending = pendingCalls(state, handle.read(state.lastTurn))
        Right(statusText(state, handle.jobStatus, pending, handle.contextUse, factsNow()))
      case Line.Config              => Right(configText(handle.id, state, client, factsNow(), home))
      case Line.Jobs                => Right(jobsText(state, jobStarts(handle.read(-1)), handle.jobStatus))
      case Line.Effort(None)        => Right(effortText(state, factsNow().choices))
      case Line.Goal(GoalLine.Show) => Right(loopText(state))
      case Line.Inspect             => Right(inspect(handle.id))
      // A change that would change nothing reports it, and sends nothing (`noChange`).
      case change @ (Line.Effort(Some(_)) | Line.Goal(GoalLine.Change(_)) | Line.Goal(GoalLine.Off))
          if noChange(change, state).nonEmpty => Right(noChange(change, state).mkString)
      case Line.Effort(Some(_)) | Line.Goal(GoalLine.Change(_)) | Line.Goal(GoalLine.Off) =>
        commandsFor(parsed, state, RequestId(UUID.randomUUID().toString), _ => None, factsNow().choices).flatMap {
          commands =>
            commands
              .foldLeft[Either[String, Unit]](Right(())) { (done, command) =>
                done.flatMap(_ =>
                  handle.run(command).map(_ => ()).left.map(e => s"the session refused the command: ${e.words}")
                )
              }
              .map(_ => doneText(parsed))
        }
      case _ => Left(s"$line is not a command that a cell can run.")

  private def desk: Either[String, ModelDesk] = models.toRight("This client has no provider files.")

  /** The text after a change that the session took. */
  private def doneText(parsed: Line): String =
    parsed match
      case Line.Effort(Some(level))         => s"The reasoning effort of the next steps is now $level."
      case Line.Goal(GoalLine.Change(text)) => s"The goal of the session is now: $text"
      case Line.Goal(GoalLine.Off)          => "The goal loop is off."
      case _                                => "The session took the command."
