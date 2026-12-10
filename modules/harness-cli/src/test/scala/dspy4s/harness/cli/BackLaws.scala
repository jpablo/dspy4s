package dspy4s.harness.cli

import dspy4s.harness.host.Controller
import dspy4s.harness.inspect.Inspector
import dspy4s.harness.kernel.{Owner, SessionId}
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

/** The laws of the way back (the request of 2026-12-03): at its end, the client prints the command that opens the same
  * session again, with the same root and the same settings of the host.
  */
class BackLaws extends ScalaCheckSuite:

  private val home = Path.of("/fake/home")
  private val cwd  = Path.of("/fake/work")
  private val id   = SessionId("5e29f6ba-1c2d-4e5f-8a9b-0c1d2e3f4a5b")

  /** The characters of the words of the laws: safe ones, and each character that a POSIX shell reads in a special way.
    */
  private val chars: Gen[Char] = Gen.oneOf("aZ09_-./:@%+=, '\"\\$`*?[]{}~!#;&|()<>\t\né".toVector)

  private val word: Gen[String] = Gen.listOfN(12, chars).flatMap(cs => Gen.choose(0, 12).map(n => cs.take(n).mkString))

  /** A root: the default root of `home`, or an absolute folder with words of `word`. */
  private val root: Gen[Path] = Gen.oneOf(
    Gen.const(home.resolve(".dspy4s/harness")),
    Gen.listOfN(3, word.suchThat(w => w.nonEmpty && !w.contains('/') && w != "." && w != ".."))
      .map(parts => Path.of("/", parts*).normalize())
  )

  private val args: Gen[CliArgs] =
    for
      r      <- root
      calls  <- Gen.oneOf(true, false)
      wall   <- Gen.option(Gen.choose(0, 120))
      turns  <- Gen.option(Gen.choose(0, 50))
      tokens <- Gen.option(Gen.choose(0, 1_000_000))
      port   <- Gen.oneOf(Gen.const(Inspector.DefaultPort), Gen.choose(0, 65535))
      script <- Gen.oneOf(true, false)
    yield CliArgs(
      cwd,
      r,
      None,
      script = script,
      memoryCalls = calls,
      cellWallMinutes = wall,
      unattendedTurns = turns,
      port = port,
      contextTokens = tokens
    )

  /** The settings of the host that a new client must get back. */
  private def settings(cli: CliArgs): (Path, Boolean, Option[Int], Option[Int], Int, Option[Int]) =
    (cli.root, cli.memoryCalls, cli.cellWallMinutes, cli.unattendedTurns, cli.port, cli.contextTokens)

  property("Back: the arguments of again give a new client the same root and the same settings of the host") {
    Prop.forAll(args) { cli =>
      val again   = cli.again(home)
      val session = CliArgs.parse(again ++ Vector("--session", id.value), home, cwd)
      val control = CliArgs.parse(again :+ "--controller", home, cwd)
      assertEquals(session.map(settings), Right(settings(cli)))
      assertEquals(session.map(_.session), Right(Some(id.value)))
      assertEquals(control.map(settings), Right(settings(cli)))
      assertEquals(control.map(_.controller), Right(true))
      // A script runs once, so the way back starts a client for the person.
      assert(!again.contains("--script"), again.toString)
    }
  }

  test("Back: a client with the default root and the default settings gives only the flag of the session") {
    val cli = CliArgs(cwd, home.resolve(".dspy4s/harness"), None)
    assertEquals(cli.again(home), Vector.empty)
    assertEquals(
      Back.text(Back.Direct(id), cli, home),
      s"To go back to this session, run: dspy4s-harness --session ${id.value}"
    )
    assertEquals(
      Back.text(Back.ToController, cli, home),
      "To go back to the controller, run: dspy4s-harness --controller"
    )
  }

  test("Back: another root and the settings of the host go in the command, and a root with a space goes in quotes") {
    val cli = CliArgs(
      cwd,
      Path.of("/tmp/my root"),
      None,
      memoryCalls = false,
      cellWallMinutes = Some(0),
      unattendedTurns = Some(3),
      port = 0
    )
    assertEquals(
      Back.text(Back.Direct(id), cli, home),
      "To go back to this session, run: dspy4s-harness --root '/tmp/my root' --no-memory-calls " +
        s"--cell-wall-minutes 0 --unattended-turns 3 --port 0 --session ${id.value}"
    )
  }

  test("Back: the controller gives --controller, and a session of a session opens in the controller") {
    val s2 = SessionId("s2")
    assertEquals(Back.of(Controller.id, Some(Owner.User), ended = false), Back.ToController)
    assertEquals(Back.of(s2, Some(Owner.User), ended = true), Back.Direct(s2))
    assertEquals(Back.of(s2, None, ended = false), Back.Direct(s2))
    assertEquals(Back.of(s2, Some(Owner.Cell), ended = false), Back.Direct(s2))
    assertEquals(Back.of(s2, Some(Owner.Session(Controller.id)), ended = false), Back.Through(s2, ended = false))
    assertEquals(Back.of(s2, Some(Owner.Session(Controller.id)), ended = true), Back.Through(s2, ended = true))
    val cli = CliArgs(cwd, home.resolve(".dspy4s/harness"), None)
    assertEquals(
      Back.text(Back.Through(s2, ended = false), cli, home),
      "To go back to this session, run \"dspy4s-harness --controller\" and type \"/open s2\"."
    )
    assertEquals(
      Back.text(Back.Through(s2, ended = true), cli, home),
      "To go back to this session, run \"dspy4s-harness --controller\" and type \"/reopen s2\"."
    )
  }

  property("Back: a POSIX shell reads the command as the same words") {
    Prop.forAll(Gen.listOfN(4, word).map(_.toVector)) { words =>
      val line   = Back.shell(words)
      val script = s"for w in $line; do printf '%s\\000' \"$$w\"; done"
      val shell  = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
      val bytes  = shell.getInputStream.readAllBytes()
      assertEquals(shell.waitFor(), 0, String(bytes, UTF_8))
      // Each word ends with a NUL, so the part after the last NUL is empty.
      assertEquals(String(bytes, UTF_8).split("\u0000", -1).toVector.dropRight(1), words, line)
    }
  }
