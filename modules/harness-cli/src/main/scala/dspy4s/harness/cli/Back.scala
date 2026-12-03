package dspy4s.harness.cli

import dspy4s.harness.host.Controller
import dspy4s.harness.kernel.{Owner, SessionId}

import java.nio.file.Path

/** The way back to the session that a client shows at its end (the request of 2026-12-03). The client prints it as its
  * last line, so the person can open the same session again.
  */
enum Back derives CanEqual:

  /** `--session ID` opens the session again, also after its end. */
  case Direct(id: SessionId)

  /** `--controller` opens the controller. */
  case ToController

  /** A session whose owner is a session opens only in the controller (`openRefusal`): with `/open ID`, or with
    * `/reopen ID` after its end.
    */
  case Through(id: SessionId, ended: Boolean)

object Back:

  /** The name of the launcher, as the usage gives it (`Manual.usage`). */
  val Launcher: String = "dspy4s-harness"

  /** The way back to the session `id`. `owner` is the owner of its row in the catalog, or none for a session with no
    * row, and `ended` is true after the end of the session.
    */
  def of(id: SessionId, owner: Option[Owner], ended: Boolean): Back =
    if id == Controller.id then ToController
    else
      owner match
        case Some(Owner.Session(_)) => Through(id, ended)
        case _                      => Direct(id)

  /** The line of `back` for a client with the arguments `cli` and the home folder `home`. The command starts a client
    * with the same root and the same settings of the host (`CliArgs.again`).
    */
  def text(back: Back, cli: CliArgs, home: Path): String =
    def command(last: String*): String = shell(Launcher +: (cli.again(home) ++ last))
    back match
      case Direct(id)         => s"To go back to this session, run: ${command("--session", id.value)}"
      case ToController       => s"To go back to the controller, run: ${command("--controller")}"
      case Through(id, ended) =>
        val word = if ended then "/reopen" else "/open"
        s"To go back to this session, run \"${command("--controller")}\" and type \"$word ${id.value}\"."

  /** The words `words` as one line of a POSIX shell. A word with only safe characters stays as it is. Each other word
    * goes in single quotes, with `'\''` for each single quote in it, so the shell reads the same words.
    */
  def shell(words: Seq[String]): String = words.map(quoted).mkString(" ")

  private val Safe = "[A-Za-z0-9_@%+=:,./-]+".r

  private def quoted(word: String): String =
    if Safe.matches(word) then word else "'" + word.replace("'", "'\\''") + "'"
