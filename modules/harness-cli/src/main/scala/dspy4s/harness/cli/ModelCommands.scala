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
  * change. So this class runs only a view or a change, and it refuses each other line. Before the guard asks, the
  * harness calls `check`. It runs only the part of the line that changes nothing (`planned`), so a change that `run`
  * would refuse fails before the approval.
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
  *   the action of `/inspect [on|off]` in the client that shows the session
  * @param models
  *   the provider files of the client, or none for a client with no such files
  */
final class ModelCommands(
    handleOf: SessionId => Either[String, SessionHandle],
    facts   : ModelChoice => ModelFacts,
    client  : ClientFacts,
    home    : String,
    inspect : (SessionId, Boolean) => String,
    models  : Option[ModelDesk] = None
) extends ClientCommands:

  def run(session: SessionId, line: String): Either[String, String] = planned(session, line).flatMap(action => action())

  /** The first part of `planned` only, so the check finds the error of `run` and changes nothing. */
  override def check(session: SessionId, line: String): Either[String, Unit] = planned(session, line).map(_ => ())

  /** The part of a line that runs: it shows a view or makes a change, and gives the text or an error. */
  private type Action = () => Either[String, String]

  /** The line `line` of `session` in two parts. The first part changes nothing: it gives the error of the line, or the
    * action. The action shows a view, writes the provider files, fetches the lists of a provider, or sends the kernel
    * commands to the session. `run` runs the action, and `check` stops before it, so the two find the same error.
    */
  private def planned(session: SessionId, line: String): Either[String, Action] =
    handleOf(session).flatMap(handle => plannedOn(handle, parseLine(line), line.trim))

  private def plannedOn(handle: SessionHandle, parsed: Line, line: String): Either[String, Action] =
    val state                  = handle.state
    def factsNow(): ModelFacts = facts(state.config.model)
    // A view, or a change that would change nothing: the action only makes the text.
    def shown(text: => String): Either[String, Action] = Right(() => Right(text))
    // A change: the action sends `commands` to the session, and gives `text`.
    def sent(commands: Vector[Command], text: String): Either[String, Action] =
      Right(() => send(handle, commands).map(_ => text))
    parsed match
      case Line.Model(None) => desk.flatMap(d => shown(d.modelText(state.config.model)))
      // The check finds the pair with no refresh. The action runs the refresh of a model with no cache entry first.
      case Line.Model(Some(name)) => desk.flatMap(d =>
          d.target(name, state.config.model).map(_ =>
            () =>
              d.switch(name, state.config.model).flatMap {
                case ModelSwitch(None, text, _)            => Right(text)
                case ModelSwitch(Some(choice), text, note) =>
                  send(handle, Vector(Command.ChangeModel(choice))).map(_ => (text +: note.toVector).mkString(" "))
              }
          )
        )
      case Line.Models(modelsLine)            => desk.flatMap(_.planned(modelsLine))
      case Line.Providers(ProvidersLine.Show) => desk.map(d => () => d.providers(ProvidersLine.Show, Answers.none))
      case Line.Providers(_)                  =>
        Left(s"$line: only the person changes a provider. Tell the person to type the /providers line.")
      case Line.Status => shown {
          val pending = pendingCalls(state, handle.read(state.lastTurn))
          statusText(handle.id, state, handle.jobStatus, pending, handle.contextUse, factsNow())
        }
      case Line.Config              => shown(configText(handle.id, state, client, factsNow(), home))
      case Line.Jobs                => shown(jobsText(state, jobStarts(handle.read(-1)), handle.jobStatus))
      case Line.Effort(None)        => shown(effortText(state, factsNow().choices))
      case Line.Goal(GoalLine.Show) => shown(loopText(state))
      case Line.Strategy(None)      => shown(strategyText(state))
      case Line.Inspect(on)         => shown(inspect(handle.id, on))
      // A change that would change nothing reports it, and sends nothing (`noChange`).
      case change @ (Line.Effort(Some(_)) | Line.Goal(GoalLine.Change(_)) | Line.Goal(GoalLine.Off) |
          Line.Strategy(Some(_))) if noChange(change, state).nonEmpty => shown(noChange(change, state).mkString)
      // `commandsFor` finds a level that the model does not have, and a name of no strategy, so the check finds it too.
      case Line.Effort(Some(_)) | Line.Goal(GoalLine.Change(_)) | Line.Goal(GoalLine.Off) | Line.Strategy(Some(_)) =>
        commandsFor(parsed, state, RequestId(UUID.randomUUID().toString), _ => None, factsNow().choices)
          .flatMap(sent(_, doneText(parsed)))
      case _ => Left(s"$line is not a command that a cell can run.")

  /** Sends `commands` to the session of `handle` in their order, and stops at the first refusal. */
  private def send(handle: SessionHandle, commands: Vector[Command]): Either[String, Unit] =
    commands.foldLeft[Either[String, Unit]](Right(())) { (done, command) =>
      done.flatMap(_ => handle.run(command).map(_ => ()).left.map(e => s"the session refused the command: ${e.words}"))
    }

  private def desk: Either[String, ModelDesk] = models.toRight("This client has no provider files.")

  /** The text after a change that the session took. */
  private def doneText(parsed: Line): String =
    parsed match
      case Line.Effort(Some(level))         => s"The reasoning effort of the next steps is now $level."
      case Line.Goal(GoalLine.Change(text)) => s"The goal of the session is now: $text"
      case Line.Goal(GoalLine.Off)          => "The goal loop is off."
      case Line.Strategy(Some(word))        =>
        strategyNamed(word).fold(identity, name => s"The context strategy of the next steps is now $name.")
      case _ => "The session took the command."
