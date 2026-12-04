package dspy4s.harness.host

import dspy4s.harness.kernel.SessionId

import scala.annotation.unused

/** The commands of the terminal client that a cell runs with `command(line)` (phase 2 of the manual, the request of
  * 2026-12-02). The client gives the host this value when it starts (`WorkEnv.client`), so a cell gets the text that
  * the client shows for the same line, from the same parser and views. harness-cli depends on harness-host, so the host
  * holds only this interface.
  *
  * The harness checks the kind of the line first (`ClientCommand.kindOf`). For a change, it then calls `check`, and
  * only after that the guard of a session asks the person (`ClientCommand.AskRule`). So a change that `run` would
  * refuse fails at once, and the person does not approve a call that fails. `run` gets only a view or a change that may
  * run.
  */
trait ClientCommands:

  /** The text of the line `line` for the session `session`, or an error in words. */
  def run(session: SessionId, line: String): Either[String, String]

  /** The error that `run` would give for the line `line` of the session `session`, found with no change: no file write,
    * no fetch, and no command to the session. `Right(())` when the check finds no error. The default finds none.
    */
  def check(@unused session: SessionId, @unused line: String): Either[String, Unit] = Right(())

object ClientCommands:

  /** The commands of a host with no terminal client: each one is an error. */
  val none: ClientCommands = (_, line) =>
    Left(s"this host has no terminal client, so a cell cannot run $line.")
