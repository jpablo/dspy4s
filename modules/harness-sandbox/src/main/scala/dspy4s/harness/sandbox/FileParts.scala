package dspy4s.harness.sandbox

import dspy4s.harness.guest.Hit

import java.io.InputStream
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as JFiles, LinkOption, Path}
import java.util.regex.Pattern

/** The bounded reads of a file for `fileSize`, `readLines` and `grep` of the guest API. Each value is small for a file
  * of each size: a call keeps at most one line of `ScanBytes` bytes in memory, and it gives at most `MaxLines` lines
  * and `TotalChars` characters. So the journal, which records each value, stays small too.
  *
  * The caller checks the rules of the path first. Each call opens the file with no link at its last part, as `read`
  * does. `name` is the path as the cell wrote it, for the text of an error. A line ends at `\n`, and a `\r` before the
  * `\n` is not part of the line. The text is UTF-8, and a byte that is not UTF-8 becomes U+FFFD, as for `read`.
  *
  * A long scan stops at an interrupt of its thread, also inside a regular expression, so the stop of a cell ends it.
  */
object FileParts:

  /** The most lines of one call, and the most hits of one `grep`. */
  val MaxLines: Int = 1_000

  /** The most characters of one line in a value. A longer line is cut, and a note tells its size in bytes. */
  val LineChars: Int = 2_000

  /** The most characters of the lines of one value. */
  val TotalChars: Int = 100_000

  /** The most bytes of one line that a call keeps. The pattern of `grep` sees only these bytes. */
  val ScanBytes: Int = 100_000

  private val NewLine: Byte = 10
  private val Return: Byte  = 13

  /** The size of the file `file` in bytes. */
  def size(file: Path, name: String): Long =
    regular(file, name)
    JFiles.size(file)

  /** At most `count` lines of `file` from the line `from` (the first line is 1), with the limits of this object. */
  def lines(file: Path, name: String, from: Long, count: Int): Vector[String] =
    if from < 1 then throw IllegalArgumentException(s"readLines: from is $from, and the first line is 1")
    checkCount("readLines", "count", count)
    regular(file, name)
    val out = Vector.newBuilder[String]
    var n   = 0
    var all = 0
    scan(file, from) { (_, line) =>
      val text = line.shown
      if n > 0 && all + text.length > TotalChars then false
      else
        out.addOne(text): Unit
        n += 1
        all += text.length
        n < count
    }
    out.result()

  /** At most `max` lines of `file` with a match of `pattern`, with the limits of this object. */
  def grep(file: Path, name: String, pattern: String, max: Int): Vector[Hit] =
    checkCount("grep", "max", max)
    val compiled = Pattern.compile(pattern)
    regular(file, name)
    val out = Vector.newBuilder[Hit]
    var n   = 0
    var all = 0
    scan(file, 1L) { (number, line) =>
      if !compiled.matcher(StoppableChars(line.text)).find() then true
      else
        val text = line.shown
        if n > 0 && all + text.length > TotalChars then false
        else
          out.addOne(Hit(number, text)): Unit
          n += 1
          all += text.length
          n < max
    }
    out.result()

  /** One line of a scan: the text of its kept bytes, and its size in bytes. */
  private final class ScannedLine(val text: String, val bytes: Long, cut: Boolean):

    /** The text of the line in a value: at most `LineChars` characters, and a note when the line is cut. */
    def shown: String =
      if !cut && text.length <= LineChars then text
      else s"${prefix(text, LineChars)}… [cut: the line has $bytes bytes]"

  private def checkCount(op: String, field: String, value: Int): Unit =
    if value < 1 || value > MaxLines then
      throw IllegalArgumentException(s"$op: $field is $value, and it must be from 1 to $MaxLines")

  private def regular(file: Path, name: String): Unit =
    if !JFiles.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) then
      throw IllegalArgumentException(s"$name is not a regular file")

  /** Gives each line of `file` from the line `from`, with its number, to `take`, until `take` gives false or the file
    * ends. The lines before `from` keep no bytes.
    */
  private def scan(file: Path, from: Long)(take: (Long, ScannedLine) => Boolean): Unit =
    val stream = JFiles.newInputStream(file, LinkOption.NOFOLLOW_LINKS)
    try
      val scanner = Scanner(stream)
      var go      = true
      while go && scanner.nextLine(keep = scanner.number + 1 >= from) do
        if scanner.number >= from then go = take(scanner.number, scanner.line)
    catch
      // An interrupt during a read closes the channel of the stream.
      case _: ClosedByInterruptException => throw InterruptedException("the read of the file stopped")
    finally stream.close()

  /** The lines of a stream, one at a time. `nextLine` reads the next line, and then `number` and `line` describe it. */
  private final class Scanner(in: InputStream):
    private val buffer = new Array[Byte](64 * 1024)
    private var filled = 0
    private var at     = 0
    private val kept   = new Array[Byte](ScanBytes)
    private var count  = 0
    private var bytes  = 0L
    private var last   = 0.toByte
    private var ended  = false

    /** The number of the last line that `nextLine` read, or 0 before the first one. */
    var number: Long = 0L

    /** Reads the next line, and keeps its first bytes when `keep` is true. False at the end of the stream. */
    def nextLine(keep: Boolean): Boolean =
      count = 0
      bytes = 0L
      var found = false
      var any   = false
      while !found && fill() do
        val start = at
        while at < filled && buffer(at) != NewLine do at += 1
        val n = at - start
        if n > 0 then
          any = true
          if keep && count < ScanBytes then
            val k = n.min(ScanBytes - count)
            System.arraycopy(buffer, start, kept, count, k)
            count += k
          bytes += n
          last = buffer(at - 1)
        if at < filled then
          found = true
          at += 1
      if found || any then
        // A `\r` before the `\n` is not part of the line.
        if found && bytes > 0 && last == Return then
          if count.toLong == bytes then count -= 1
          bytes -= 1
        number += 1
        true
      else false

    /** The text of the last line: its kept bytes, with no part of a character at the end of a cut line. */
    def line: ScannedLine =
      val cut = count < bytes
      val end = if cut then whole(kept, count) else count
      ScannedLine(String(kept, 0, end, UTF_8), bytes, cut)

    /** True when the buffer has a byte at `at`, after a read of the stream if needed. */
    private def fill(): Boolean =
      if at < filled then true
      else if ended then false
      else
        if Thread.interrupted() then throw InterruptedException("the read of the file stopped")
        filled = in.read(buffer)
        at = 0
        if filled <= 0 then
          filled = 0
          ended = true
          false
        else true

  /** The length of the first `n` bytes of `bytes` with no part of a UTF-8 character at its end. */
  private def whole(bytes: Array[Byte], n: Int): Int =
    var lead = n - 1
    while lead >= 0 && lead > n - 4 && (bytes(lead) & 0xc0) == 0x80 do lead -= 1
    if lead < 0 then n
    else
      val b     = bytes(lead) & 0xff
      val width =
        if b < 0x80 then 1
        else if (b & 0xe0) == 0xc0 then 2
        else if (b & 0xf0) == 0xe0 then 3
        else if (b & 0xf8) == 0xf0 then 4
        else 1
      if lead + width > n then lead else n

  /** The first `units` units of `text`, with no surrogate pair cut in two. */
  private def prefix(text: String, units: Int): String =
    if text.length <= units then text
    else if Character.isHighSurrogate(text.charAt(units - 1)) then text.substring(0, units - 1)
    else text.substring(0, units)

  /** A text for a regular expression that stops at an interrupt of its thread. A pattern can take a very long time on a
    * long line, and `java.util.regex` does not look at the interrupt flag.
    */
  private final class StoppableChars(text: CharSequence) extends CharSequence:
    def length: Int = text.length

    def charAt(index: Int): Char =
      if Thread.interrupted() then throw InterruptedException("the search of the file stopped")
      text.charAt(index)

    def subSequence(start: Int, end: Int): CharSequence = StoppableChars(text.subSequence(start, end))

    override def toString: String = text.toString
