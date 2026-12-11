package dspy4s.harness.sandbox

import dspy4s.harness.guest.Network

import java.io.{IOException, InputStream, OutputStream}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{InetAddress, NetworkInterface, URI, UnknownHostException}
import java.nio.charset.{Charset, StandardCharsets}
import java.nio.file.{FileAlreadyExistsException, Files as JFiles, Path, StandardOpenOption}
import java.time.Duration
import java.util.Locale
import scala.annotation.tailrec
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.Try

/** The handler of `Network^` (CODE_HARNESS_DESIGN.md 5.3 and 5.4, choice 23): `httpGet` and `httpDownload` (9, choice
  * 25) as GET requests from the harness process.
  *
  * The request runs outside the sandbox, so the handler applies the network of the session itself, the same rule as the
  * profile of a command (`Profiles.network`):
  *   - `Net.Proxy(list)`: only a host and a port of the list (`HostList.allows`).
  *   - `Net.Internet`: each host at each port, apart from this computer. The handler resolves the name, and it refuses
  *     the host when an address is an address of this computer (`thisComputer`): a loopback address, the wildcard
  *     address, or an address of an interface of this computer. So the inspector and the other services of the person
  *     stay closed, as they do for a command.
  *
  * A gap stays: the HTTP client resolves the name again before it connects. The JDK keeps a resolved name for 30
  * seconds, so the two lookups give the same addresses in practice. The inspector also refuses a request whose `Host`
  * header names another host.
  *
  * The two calls share `answer`: at most `MaxRedirects` redirects, and a check of each target as the first URL. A
  * status that is not 2xx fails the call with the status and the start of a text body. A URL that is not `http` or
  * `https` fails the call.
  *   - `httpGet` reads at most `maxChars` characters of a text body, and then a last line tells about the cut.
  *   - `httpDownload` saves at most `maxBytes` bytes of each body to a new file in `downloads`, and gives its path. A
  *     failure deletes the file.
  *
  * @param net
  *   the network of the session, `Net.Proxy` or `Net.Internet` (`HttpNetwork.of`)
  * @param downloads
  *   the folder of the files of `httpDownload`: the TMPDIR of the session
  * @param timeout
  *   the time limit of the connection and of each request
  * @param maxChars
  *   the most characters of a body that `httpGet` gives
  * @param maxBytes
  *   the most bytes of a body that `httpDownload` saves
  * @param thisComputer
  *   true for an address of this computer. The laws give their own test, so a local server can stand for a host.
  */
final class HttpNetwork private (
    net         : Net,
    downloads   : Path,
    timeout     : FiniteDuration,
    maxChars    : Int,
    maxBytes    : Long,
    thisComputer: InetAddress => Boolean
) extends Network:

  private val client: HttpClient = HttpClient.newBuilder()
    .followRedirects(HttpClient.Redirect.NEVER)
    .connectTimeout(Duration.ofMillis(timeout.toMillis))
    .build()

  def get(url: String): String =
    val op       = "httpGet"
    val response = answer(op, url, url, 0)
    if !HttpNetwork.succeeded(response) then throw statusError(op, url, response)
    // A binary media type fails with no read of the body (choice 24). Another body fails when its first bytes have a
    // NUL byte, so the bytes of an image never reach a cell as text.
    val size = HttpNetwork.sizeOf(response)
    HttpNetwork.mediaType(response).filter(HttpNetwork.isBinaryType).foreach { kind =>
      response.body().close()
      throw IllegalStateException(s"$op: GET $url gave the type $kind$size. ${HttpNetwork.TextOnly}")
    }
    val (bytes, longer) = read(response.body())
    if HttpNetwork.hasNul(bytes) then
      throw IllegalStateException(s"$op: GET $url gave a body with binary bytes$size. ${HttpNetwork.TextOnly}")
    val text = String(bytes, charsetOf(response))
    if longer || text.length > maxChars then
      s"${text.take(maxChars)}\n[httpGet kept the first $maxChars characters of the body]"
    else text

  def download(url: String): String =
    val op       = "httpDownload"
    val response = answer(op, url, url, 0)
    if !HttpNetwork.succeeded(response) then throw statusError(op, url, response)
    val declared = response.headers().firstValueAsLong("content-length")
    if declared.isPresent && declared.getAsLong > maxBytes then
      response.body().close()
      throw IllegalStateException(
        s"$op: GET $url gave ${HttpNetwork.count(declared.getAsLong)} bytes, more than the limit of " +
          s"${HttpNetwork.count(maxBytes)} bytes"
      )
    // The name comes from the URL of the call, which the cell chose, and not from the target of a redirect.
    val name         = HttpNetwork.fileName(Try(URI(url).getPath).toOption.orNull, HttpNetwork.mediaType(response))
    val (path, file) = HttpNetwork.newFile(downloads, name)
    try
      try save(op, url, response.body(), file)
      finally file.close()
      path.toString
    catch
      // Each failure of the call deletes the file. A JVM `Error` ends the activation, which removes TMPDIR.
      case e: Exception =>
        Try(JFiles.deleteIfExists(path)): Unit
        throw e

  /** Copies `body` to `file`, and fails when it has more than `maxBytes` bytes. */
  private def save(op: String, url: String, body: InputStream, file: OutputStream): Unit =
    val buffer                           = new Array[Byte](64 * 1024)
    @tailrec def copy(total: Long): Unit =
      val n =
        try body.read(buffer)
        catch case e: IOException => throw IllegalStateException(s"$op: the body of $url failed: ${HttpNetwork.why(e)}")
      if n >= 0 then
        if total + n > maxBytes then
          throw IllegalStateException(s"$op: GET $url gave more than the limit of ${HttpNetwork.count(maxBytes)} bytes")
        try file.write(buffer, 0, n)
        catch
          case e: IOException => throw IllegalStateException(s"$op: the file for $url failed: ${HttpNetwork.why(e)}")
        copy(total + n)
    try copy(0L)
    finally body.close()

  /** The answer to a GET request to `url`, the `hops`-th redirect of the call `op` of `first`. The answer is not a
    * redirect, and its body is open.
    */
  private def answer(op: String, first: String, url: String, hops: Int): HttpResponse[InputStream] =
    val uri     = checked(op, url)
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeout.toMillis))
      .header("User-Agent", HttpNetwork.UserAgent).GET().build()
    val response =
      try client.send(request, HttpResponse.BodyHandlers.ofInputStream())
      catch
        case e: IOException => throw IllegalStateException(s"$op: the request for $url failed: ${HttpNetwork.why(e)}")
    val target = Option.when(HttpNetwork.Redirects.contains(response.statusCode()))(
      response.headers().firstValue("location")
    ).flatMap(found => Option.when(found.isPresent)(found.get))
    target match
      case Some(location) =>
        response.body().close()
        if hops >= HttpNetwork.MaxRedirects then
          throw IllegalStateException(s"$op: $first gave more than ${HttpNetwork.MaxRedirects} redirects")
        val next = Try(uri.resolve(location).toString).getOrElse(location)
        answer(op, first, next, hops + 1)
      case None => response

  /** The error of a status that is not 2xx: the status, and the start of a body that is text. */
  private def statusError(op: String, url: String, response: HttpResponse[InputStream]): IllegalStateException =
    val binary = HttpNetwork.mediaType(response).exists(HttpNetwork.isBinaryType)
    val bytes  =
      try
        if binary then Array.emptyByteArray else Try(response.body().readNBytes(1_200)).getOrElse(Array.emptyByteArray)
      finally response.body().close()
    val start =
      if bytes.isEmpty || HttpNetwork.hasNul(bytes) then "" else s": ${String(bytes, charsetOf(response)).take(300)}"
    IllegalStateException(s"$op: GET $url gave the status ${response.statusCode()}$start")

  /** `url` as a URI, when the network of the session allows it, and else an exception that names the cause. */
  private def checked(op: String, url: String): URI =
    val uri    = Try(URI(url)).toOption
    val scheme = uri.flatMap(u => Option(u.getScheme)).map(_.toLowerCase(Locale.ROOT))
    val host   = uri.flatMap(u => Option(u.getHost))
    (uri, scheme, host) match
      case (Some(u), Some(s), Some(h)) if (s == "http" || s == "https") && h.nonEmpty =>
        val port = if u.getPort > 0 then u.getPort else if s == "https" then 443 else 80
        if !net.allows(h, port) then
          throw IllegalStateException(s"$op: the network of this session does not allow $h at the port $port")
        if net == Net.Internet then
          val addresses =
            try InetAddress.getAllByName(h).toVector
            catch case _: UnknownHostException => throw IllegalStateException(s"$op: $h has no address")
          if addresses.exists(thisComputer) then
            throw IllegalStateException(
              s"$op: $h is an address of this computer, and the network of this session closes this computer"
            )
        u
      case _ => throw IllegalArgumentException(s"$op: $url is not an http or https URL with a host")

  /** The first bytes of `body`, enough for `maxChars` characters, and true when the body has more bytes. */
  private def read(body: InputStream): (Array[Byte], Boolean) =
    try
      // A character of UTF-8 has at most 4 bytes, so these bytes hold at least `maxChars` characters.
      val limit = math.min(maxChars.toLong * 4, Int.MaxValue - 8L).toInt
      val bytes = body.readNBytes(limit)
      (bytes, bytes.length == limit && body.read() >= 0)
    finally body.close()

  private def charsetOf(response: HttpResponse[?]): Charset =
    val declared = response.headers().firstValue("content-type")
    val name     = Option.when(declared.isPresent)(declared.get).flatMap(_.split(';').map(_.trim).collectFirst {
      case part if part.toLowerCase(Locale.ROOT).startsWith("charset=") =>
        part.drop("charset=".length).stripPrefix("\"")
          .stripSuffix("\"")
    })
    name.flatMap(n => Try(Charset.forName(n)).toOption).getOrElse(StandardCharsets.UTF_8)

object HttpNetwork:

  /** The most redirects of one call. */
  val MaxRedirects: Int = 5

  /** The status codes of a redirect with a `Location` header. */
  val Redirects: Set[Int] = Set(301, 302, 303, 307, 308)

  /** The `User-Agent` header: a plain name, with no data of the person. */
  val UserAgent: String = "dspy4s-harness"

  /** The end of the error of a binary body (choices 24 and 25). */
  val TextOnly: String =
    "httpGet gives only text. To look at an image, save it to a file with httpDownload, and call llmQueryImages with its path."

  /** The most bytes of a body that `httpDownload` saves (choice 25). */
  val MaxDownloadBytes: Long = 50_000_000L

  /** The most characters of the name of a file of `httpDownload`. */
  val MaxName: Int = 64

  /** The most names that `httpDownload` tries in a folder: `name`, then `name-2` and so on. */
  val MaxNames: Int = 1_000

  /** The extension of a name with no dot, by the media type of the body. */
  val Extensions: Map[String, String] = Map(
    "image/jpeg"       -> ".jpg",
    "image/png"        -> ".png",
    "image/gif"        -> ".gif",
    "image/webp"       -> ".webp",
    "image/svg+xml"    -> ".svg",
    "application/pdf"  -> ".pdf",
    "application/zip"  -> ".zip",
    "application/gzip" -> ".gz",
    "application/json" -> ".json",
    "application/xml"  -> ".xml",
    "text/xml"         -> ".xml",
    "text/html"        -> ".html",
    "text/csv"         -> ".csv",
    "text/plain"       -> ".txt"
  )

  /** True for a status 2xx. */
  def succeeded(response: HttpResponse[?]): Boolean =
    response.statusCode() >= 200 && response.statusCode() <= 299

  /** The name of the file of a download of the URL path `path` (choice 25): the last part of the path, with only ASCII
    * letters, digits, `.`, `_` and `-`. Each other character becomes `_`, and the dots at the start go, so the name is
    * never `..` or a hidden name. An empty name is `download`. A name with no dot gets the extension of the media type
    * `media`, when the type has one. A long name keeps its extension and at most `MaxName` characters.
    */
  def fileName(path: String, media: Option[String]): String =
    val last = Option(path).fold("")(p => p.substring(p.lastIndexOf('/') + 1))
    val safe = last.map(c => if isSafe(c) then c else '_').dropWhile(_ == '.')
    val base = if safe.isEmpty then "download" else safe
    val full = if base.contains('.') then base else base + media.flatMap(Extensions.get).getOrElse("")
    if full.length <= MaxName then full
    else
      val dot = full.lastIndexOf('.')
      val ext = if dot > 0 && full.length - dot <= 10 then full.substring(dot) else ""
      full.take(MaxName - ext.length) + ext

  private def isSafe(c: Char): Boolean =
    (c >= 'a' && c <= 'z') ||
      (c >= 'A' && c <= 'Z') ||
      (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-'

  /** A new file in `folder` with the name `name`, or with `-2`, `-3` and so on before its extension, and an open stream
    * to it. `CREATE_NEW` fails for each name in use, also for a link, so the call never writes through a link or over a
    * file that a command made.
    */
  def newFile(folder: Path, name: String): (Path, OutputStream) =
    val dot         = name.lastIndexOf('.')
    val (stem, ext) = if dot > 0 then (name.take(dot), name.drop(dot)) else (name, "")
    val opened      = Iterator.from(1).take(MaxNames).map { n =>
      val path = folder.resolve(if n == 1 then name else s"$stem-$n$ext")
      try Some(path -> JFiles.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))
      catch case _: FileAlreadyExistsException => None
    }.collectFirst { case Some(found) => found }
    opened.getOrElse(throw IllegalStateException(s"httpDownload: $MaxNames files in $folder have the name $name"))

  /** For example `1,944,206`. */
  def count(n: Long): String = String.format(Locale.ROOT, "%,d", n)

  /** The message of `e`, or its class. */
  private def why(e: Exception): String = Option(e.getMessage).getOrElse(e.toString)

  /** The first bytes in which a NUL byte makes a body binary, as in the rule of git. */
  val SniffBytes: Int = 8_000

  /** The media types that are not text: their prefixes and their full names. A type that ends in `+xml` or `+json` is
    * text, for example `image/svg+xml`.
    */
  val BinaryPrefixes: Vector[String] = Vector("image/", "audio/", "video/", "font/")
  val BinaryTypes: Set[String]       =
    Set("application/octet-stream", "application/pdf", "application/zip", "application/gzip")

  /** True for a media type in lower case, with no parameters, that is not text. */
  def isBinaryType(media: String): Boolean =
    !media.endsWith("+xml") && !media.endsWith("+json") &&
      (BinaryTypes.contains(media) || BinaryPrefixes.exists(media.startsWith))

  /** True when the first `SniffBytes` bytes have a NUL byte. */
  def hasNul(bytes: Array[Byte]): Boolean = bytes.iterator.take(SniffBytes).contains(0: Byte)

  /** The media type of the `Content-Type` header in lower case, with no parameters, when the answer has one. */
  private def mediaType(response: HttpResponse[?]): Option[String] =
    val declared = response.headers().firstValue("content-type")
    Option.when(declared.isPresent)(declared.get.split(';').head.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty)

  /** For example ` (1,944,206 bytes)`, from the `Content-Length` header, or an empty text with no such header. */
  private def sizeOf(response: HttpResponse[?]): String =
    val length = response.headers().firstValueAsLong("content-length")
    if length.isPresent then s" (${count(length.getAsLong)} bytes)" else ""

  /** The handler for the network `net`, or none for `Net.Closed`: a mode with no `Network^` gets no handler. Each
    * handler has the folder `downloads` for the files of `httpDownload`, so no handler is without one.
    */
  def of(
      net         : Net,
      downloads   : Path,
      timeout     : FiniteDuration         = 60.seconds,
      maxChars    : Int                    = 200_000,
      maxBytes    : Long                   = MaxDownloadBytes,
      thisComputer: InetAddress => Boolean = isThisComputer
  ): Option[Network] =
    require(maxChars > 0, "maxChars must be positive")
    require(maxBytes > 0, "maxBytes must be positive")
    net match
      case Net.Closed                  => None
      case Net.Proxy(_) | Net.Internet => Some(HttpNetwork(net, downloads, timeout, maxChars, maxBytes, thisComputer))

  /** True when `address` is an address of this computer: a loopback address, the wildcard address, or an address of an
    * interface of this computer, for example its address on the local network. Seatbelt closes the same addresses for a
    * command (`Seatbelt.policy`).
    */
  def isThisComputer(address: InetAddress): Boolean =
    address.isLoopbackAddress || address.isAnyLocalAddress ||
      Try(Option(NetworkInterface.getByInetAddress(address)).isDefined).getOrElse(true)
