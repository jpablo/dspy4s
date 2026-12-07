package dspy4s.harness.sandbox

import dspy4s.harness.guest.Hit
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as JFiles, Path}
import java.util.concurrent.atomic.AtomicReference

/** The laws of the bounded reads of a file (`FileParts`): the lines and the hits of a file, and their limits. */
class FilePartsLaws extends ScalaCheckSuite:

  private val folder = JFiles.createTempDirectory("dspy4s-file-parts-")

  override def afterAll(): Unit =
    JFiles.walk(folder).sorted(java.util.Comparator.reverseOrder[Path]()).forEach(p => JFiles.delete(p))

  private def file(text: String): Path =
    val path = JFiles.createTempFile(folder, "part-", ".txt")
    JFiles.writeString(path, text, UTF_8)

  private def lines(path: Path, from: Long, count: Int): Vector[String] = FileParts.lines(path, "f.txt", from, count)

  private def grep(path: Path, pattern: String, max: Int, from: Long = 1L, to: Long = Long.MaxValue): Vector[Hit] =
    FileParts.grep(path, "f.txt", pattern, max, from, to)

  /** The outcome of `run` on its own thread, or None when it does not end in `millis`. Then an interrupt stops it. */
  private def inTime[A](millis: Long)(run: => A): Option[Either[Throwable, A]] =
    val outcome = AtomicReference[Option[Either[Throwable, A]]](None)
    val thread  = Thread(() =>
      try outcome.set(Some(Right(run)))
      catch case e: Exception => outcome.set(Some(Left(e)))
    )
    thread.start()
    thread.join(millis)
    if thread.isAlive then
      thread.interrupt()
      thread.join(10_000)
      None
    else outcome.get()

  /** A line where the pattern `Slow` takes many seconds. The JDK of 2026 ends `(a+)+b` at once, but not this one. */
  private val SlowLine = ("a" * 60) + "b"
  private val Slow     = "^(.*a){20}$"

  /** A line with no line end, with letters, spaces and characters of more than one byte. */
  private val line: Gen[String] =
    Gen.listOfN(12, Gen.oneOf(Gen.alphaNumChar, Gen.const(' '), Gen.const('é'), Gen.const('漢'))).map(_.mkString)
      .flatMap(full => Gen.choose(0, full.length).map(full.take))

  /** The text of a file: lines, with or without a line end after the last one. */
  private val text: Gen[String] =
    for
      n      <- Gen.choose(0, 40)
      all    <- Gen.listOfN(n, line)
      ending <- Gen.oneOf("\n", "")
    yield if all.isEmpty then "" else all.mkString("\n") + ending

  /** The lines of `body` by a split: a line end at the end of the text starts no line. */
  private def split(body: String): Vector[String] =
    val parts = body.split("\n", -1).toVector
    if body.isEmpty then Vector.empty else if body.endsWith("\n") then parts.init else parts

  /** True when `pattern` takes the fast path of grep: words with `|` between them. */
  private def fast(pattern: String): Boolean =
    FileParts.LineTest.of(pattern) match
      case FileParts.LineTest.Words(_, _) => true
      case FileParts.LineTest.Regex(_)    => false

  /** The characters of the words and of the lines: few letters, so that a word often matches a line. */
  private val wordChar: Gen[Char] = Gen.oneOf('a', 'b', 'A', 'B', '1', ' ', '.', '|', '-', '(', 'é', 'É', '漢')

  private def escaped(word: String): String = word.flatMap(c => if ".|(".contains(c) then s"\\$c" else c.toString)

  /** A pattern of words with `|` between them, with or without `(?i)` and an outer group. */
  private val wordsPattern: Gen[String] =
    for
      n     <- Gen.choose(1, 3)
      words <- Gen.listOfN(n, Gen.choose(1, 3).flatMap(k => Gen.listOfN(k, wordChar).map(_.mkString)))
      ci    <- Gen.oneOf("(?i)", "")
      group <- Gen.oneOf("", "(", "(?:")
    yield ci + group + words.map(escaped).mkString("|") + (if group.isEmpty then "" else ")")

  private val wordLines: Gen[String] = Gen.choose(0, 20).flatMap(n =>
    Gen.listOfN(n, Gen.choose(0, 8).flatMap(k => Gen.listOfN(k, wordChar).map(_.mkString)))
  )
    .map(_.mkString("\n"))

  property("FileParts: readLines gives the lines from `from`, in order, as many as `count`") {
    forAll(text, Gen.choose(1L, 45L), Gen.choose(1, 50)) { (body, from, count) =>
      assertEquals(lines(file(body), from, count), split(body).slice((from - 1).toInt, (from - 1).toInt + count))
    }
  }

  property("FileParts: grep gives the number and the text of each line with a match, at most `max`") {
    forAll(text, Gen.choose(1, 50)) { (body, max) =>
      val expected = split(body).zipWithIndex.collect { case (l, i) if l.contains("é") => Hit(i + 1L, l) }.take(max)
      assertEquals(grep(file(body), "é", max), expected)
    }
  }

  // A child that knows the line of its error searches only the lines near it (the live test of 2026-12-07).
  property("FileParts: grep with a range gives the hits of the lines from `from` to `to` only, at most `max`") {
    forAll(text, Gen.choose(1, 50), Gen.choose(1L, 45L), Gen.choose(0L, 45L)) { (body, max, from, length) =>
      val to       = from + length
      val expected = split(body).zipWithIndex
        .collect { case (l, i) if i + 1L >= from && i + 1L <= to && l.contains("é") => Hit(i + 1L, l) }.take(max)
      assertEquals(grep(file(body), "é", max, from, to), expected)
    }
  }

  test("FileParts: the pattern of a grep with a range sees no line before `from` and no line after `to`") {
    val path = file(s"$SlowLine\nERROR one\nERROR two\n$SlowLine\n")
    assertEquals(
      inTime(5_000)(grep(path, Slow + "|ERROR", 10, from = 2, to = 3)),
      Some(Right(Vector(Hit(2, "ERROR one"), Hit(3, "ERROR two"))))
    )
  }

  test("FileParts: a grep with a range stops its scan at the end of the line `to`") {
    // A sparse file of 32 GB uses no disk. A scan to its end takes many seconds, and the read of its start does not.
    val path = JFiles.createTempFile(folder, "sparse-", ".log")
    val out  = RandomAccessFile(path.toFile, "rw")
    try
      out.write("INFO start\nERROR one\n".getBytes(UTF_8))
      out.setLength(32L << 30)
    finally out.close()
    try
      assertEquals(
        inTime(2_000)(grep(path, "ERROR|INFO", 10, from = 2, to = 2)),
        Some(Right(Vector(Hit(2, "ERROR one"))))
      )
      assertEquals(inTime(2_000)(grep(path, "WARN", 10, from = 1, to = 2)), Some(Right(Vector.empty)))
    finally JFiles.delete(path)
  }

  // All 16 patterns of the children in the live test of 2026-12-07 were words with `|`, and java.util.regex took up
  // to 16 s for each GB for them. String.indexOf takes about 2 s.
  property("FileParts: grep with words and `|` takes the fast path and finds the lines that java.util.regex finds") {
    forAll(wordsPattern, wordLines) { (pattern, body) =>
      assert(fast(pattern), pattern)
      val regex    = java.util.regex.Pattern.compile(pattern)
      val expected = split(body).zipWithIndex.collect { case (l, i) if regex.matcher(l).find() => Hit(i + 1L, l) }
      assertEquals(grep(file(body), pattern, FileParts.MaxLines), expected)
    }
  }

  test("FileParts: grep takes the fast path only for words with `|`, an optional (?i) and one outer group") {
    val words = Vector(
      "ERROR",
      "payments\\.internal",
      "db-3|connection pool",
      "(?i)clock skew|clock|ntp|time",
      "(?i)(null|deploy 4411)",
      "(?:a|b)",
      "a\\|b",
      "2026-12-05T09:"
    )
    words.foreach(p => assert(fast(p), s"$p takes java.util.regex"))
    val others = Vector(
      "",
      "|a",
      "a|",
      "a||b",
      "ERROR.*timeout",
      "^ERROR",
      "a$",
      "[ab]",
      "a{2}",
      "a+",
      "a?",
      "(a)|(b)",
      "\\d",
      "\\bword",
      "(?x)a b",
      "(?i)(?u)é",
      "(?iu)é",
      "\uD83D\uDE00"
    )
    others.foreach(p => assert(!fast(p), s"$p takes the fast path"))
    assertEquals(FileParts.LineTest.of("(?i)Disk|FULL"), FileParts.LineTest.Words(true, Vector("disk", "full")))
  }

  test("FileParts: (?i) of the fast path folds only the ASCII letters, as java.util.regex does") {
    assertEquals(grep(file("É\nerror\nERROR\né\n"), "(?i)é|error", 10).map(_.line), Vector(2L, 3L, 4L))
  }

  test("FileParts: a \\r before the end of a line is not part of the line") {
    assertEquals(lines(file("one\r\ntwo\r\n\r\nthree\r"), 1, 10), Vector("one", "two", "", "three\r"))
  }

  test("FileParts: a line that crosses the buffer of the scan is whole, and its number is right") {
    val all  = Vector.tabulate(200)(i => s"$i:" + ("x" * 997))
    val path = file(all.mkString("\n"))
    assertEquals(lines(path, 150, 3), all.slice(149, 152))
    assertEquals(grep(path, "^199:", 5).map(_.line), Vector(200L))
  }

  test("FileParts: a line longer than LineChars is cut, and the note tells its size in bytes") {
    val long  = "é" * 3_000
    val shown = lines(file(s"$long\nnext\n"), 1, 2)
    assertEquals(shown(0), ("é" * FileParts.LineChars) + "… [cut: the line has 6000 bytes]")
    assertEquals(shown(1), "next")
  }

  test("FileParts: a line longer than ScanBytes keeps no part of a character, and the next line is right") {
    // One byte and then characters of four bytes: the kept bytes end in the middle of a character.
    val long  = "a" + ("😀" * 30_000)
    val shown = lines(file(s"$long\nnext"), 1, 2)
    assert(!shown(0).contains('�'), shown(0).take(40))
    assert(!Character.isHighSurrogate(shown(0).charAt(shown(0).indexOf('…') - 1)))
    assert(shown(0).endsWith(s"… [cut: the line has ${long.getBytes(UTF_8).length} bytes]"), shown(0).takeRight(60))
    assertEquals(shown(1), "next")
  }

  test("FileParts: the pattern of grep sees only the first ScanBytes bytes of a line") {
    val path = file(("x" * (FileParts.ScanBytes + 10)) + "END\nEND here\n")
    assertEquals(grep(path, "END", 10).map(_.line), Vector(2L))
  }

  test("FileParts: the lines of one call have at most TotalChars characters, and the next call goes on") {
    val all   = Vector.tabulate(100)(i => f"$i%04d" + ("y" * 1_496))
    val path  = file(all.mkString("\n"))
    val first = lines(path, 1, 1_000)
    assertEquals(first.size, FileParts.TotalChars / 1_500)
    assertEquals(lines(path, first.size + 1L, 1_000).head, all(first.size))
    assertEquals(grep(path, "y", 1_000).size, first.size)
  }

  test("FileParts: after the end of the file, readLines gives an empty Vector") {
    assertEquals(lines(file("a\nb\n"), 3, 10), Vector.empty)
    assertEquals(lines(file(""), 1, 10), Vector.empty)
  }

  test("FileParts: fileSize gives the size in bytes") {
    assertEquals(FileParts.size(file("é\n"), "f.txt"), 3L)
  }

  test("FileParts: a bad argument, a bad pattern and a folder give an error, and the error names the path") {
    val path = file("a\n")
    intercept[IllegalArgumentException](lines(path, 0, 1)): Unit
    intercept[IllegalArgumentException](lines(path, 1, 0)): Unit
    intercept[IllegalArgumentException](lines(path, 1, FileParts.MaxLines + 1)): Unit
    intercept[IllegalArgumentException](grep(path, "a", 0)): Unit
    intercept[IllegalArgumentException](grep(path, "(", 1)): Unit
    val first = intercept[IllegalArgumentException](grep(path, "a", 1, from = 0))
    assertEquals(first.getMessage, "grep: from is 0, and the first line is 1")
    val last = intercept[IllegalArgumentException](grep(path, "a", 1, from = 5, to = 4))
    assertEquals(last.getMessage, "grep: to is 4, and it must be equal to or more than from (5)")
    val error = intercept[IllegalArgumentException](FileParts.size(folder, "logs"))
    assertEquals(error.getMessage, "logs is not a regular file")
    intercept[IllegalArgumentException](lines(folder, 1, 1)): Unit
  }

  test("FileParts: an interrupt stops a pattern that takes a very long time") {
    val path    = file(s"$SlowLine\n")
    val outcome = AtomicReference[Option[Throwable]](None)
    val thread  = Thread(() =>
      try grep(path, Slow, 1): Unit
      catch case e: Exception => outcome.set(Some(e))
    )
    thread.start()
    Thread.sleep(200)
    thread.interrupt()
    thread.join(10_000)
    assert(!thread.isAlive, "the search did not stop")
    assert(outcome.get().exists(_.isInstanceOf[InterruptedException]), outcome.get().toString)
  }
