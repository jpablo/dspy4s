package dspy4s.harness.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.util.Try

/** The `.env` files of `~/.dspy4s/harness`, as `NAME=VALUE` lines. Only the import of the providers reads them
  * (docs/code-harness/PROVIDERS.md, 9): the first start with no folder `providers`, and `/providers import`. The client
  * reads no other variable file.
  *
  * The sandbox closes `~/.dspy4s/harness/.env` and each file with the name `.env` and a dot, so a command cannot read
  * them (PROVIDERS.md, 8).
  */
object EnvFile:

  /** The file for the home folder `home`. */
  def pathOf(home: Path): Path = home.resolve(".dspy4s/harness/.env")

  /** The variables of the file at `path`. A missing file gives no variable. A file that the CLI cannot read, or a line
    * that is not right, gives an error with the path.
    */
  def read(path: Path): Either[String, Map[String, String]] =
    if !Files.exists(path) then Right(Map.empty)
    else
      Try(Files.readString(path, UTF_8)).toEither.left
        .map(error => s"The CLI cannot read $path: ${error.getMessage}")
        .flatMap(text => parse(text).left.map(error => s"$path: $error"))

  /** A name of a variable, as a shell takes it. */
  private val Name = "[A-Za-z_][A-Za-z0-9_]*".r

  /** The variables of `text`.
    *
    *   - A line is `NAME=VALUE` or `export NAME=VALUE`, so a shell can also `source` the file.
    *   - A blank line and a line that starts with `#` give no variable.
    *   - The value is the text after the first `=`, with no space at its ends and with no pair of quotes around it.
    *   - The CLI does not expand `$NAME`, and it keeps a `#` in a value.
    *   - For a name that comes two times, the last value wins, as in a shell.
    *   - A line that is not right gives an error with its number. The error does not show the line, because the line
    *     can hold a key.
    */
  def parse(text: String): Either[String, Map[String, String]] =
    text.linesIterator.zipWithIndex.foldLeft[Either[String, Map[String, String]]](Right(Map.empty)) {
      case (Left(error), _)            => Left(error)
      case (Right(vars), (raw, index)) =>
        val line = raw.trim
        if line.isEmpty || line.startsWith("#") then Right(vars)
        else
          line.replaceFirst("^export\\s+", "").split("=", 2) match
            case Array(name, value) if Name.matches(name.trim) => Right(vars + (name.trim -> unquote(value.trim)))
            case _                                             => Left(s"line ${index + 1} is not NAME=VALUE")
    }

  /** `value` with no pair of the same quotes around it. */
  private def unquote(value: String): String =
    val quoted = value.length >= 2 && (value.head == '"' || value.head == '\'') && value.last == value.head
    if quoted then value.substring(1, value.length - 1) else value
