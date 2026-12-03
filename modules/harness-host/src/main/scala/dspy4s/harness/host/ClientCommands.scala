package dspy4s.harness.host

import dspy4s.harness.kernel.SessionId

/** The commands of the terminal client that a cell runs with `command(line)` (phase 2 of the manual, the request of
  * 2026-12-02). The client gives the host this value when it starts (`WorkEnv.client`), so a cell gets the text that
  * the client shows for the same line, from the same parser and views. harness-cli depends on harness-host, so the host
  * holds only this interface.
  *
  * The harness checks the kind of the line first (`ClientCommand.kindOf`), and the guard of a session asks the person
  * before each change (`ClientCommand.AskRule`). So `run` gets only a view or a change that may run.
  */
trait ClientCommands:

  /** The text of the line `line` for the session `session`, or an error in words. */
  def run(session: SessionId, line: String): Either[String, String]

object ClientCommands:

  /** The commands of a host with no terminal client: each one is an error. */
  val none: ClientCommands = (_, line) =>
    Left(s"this host has no terminal client, so a cell cannot run $line.")
