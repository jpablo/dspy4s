package dspy4s.harness.sandbox

import dspy4s.harness.guest.Network

import java.io.{IOException, InputStream}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{InetAddress, NetworkInterface, URI, UnknownHostException}
import java.nio.charset.{Charset, StandardCharsets}
import java.time.Duration
import java.util.Locale
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.Try

/** The handler of `Network^` (CODE_HARNESS_DESIGN.md 5.3 and 5.4, choice 23): `httpGet` as a GET request from the
  * harness process.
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
  * The handler follows at most `MaxRedirects` redirects, and it checks each target as the first URL. It reads at most
  * `maxChars` characters of a body, and then a last line tells about the cut. A status that is not 2xx fails the call
  * with the status and the start of the body. A URL that is not `http` or `https` fails the call.
  *
  * @param net
  *   the network of the session, `Net.Proxy` or `Net.Internet` (`HttpNetwork.of`)
  * @param timeout
  *   the time limit of the connection and of each request
  * @param maxChars
  *   the most characters of a body that the call gives
  * @param thisComputer
  *   true for an address of this computer. The laws give their own test, so a local server can stand for a host.
  */
final class HttpNetwork private (
    net         : Net,
    timeout     : FiniteDuration,
    maxChars    : Int,
    thisComputer: InetAddress => Boolean
) extends Network:

  private val client: HttpClient = HttpClient.newBuilder()
    .followRedirects(HttpClient.Redirect.NEVER)
    .connectTimeout(Duration.ofMillis(timeout.toMillis))
    .build()

  def get(url: String): String = fetch(url, url, 0)

  /** The body of `url`, the `hops`-th redirect of the request of `first`. */
  private def fetch(first: String, url: String, hops: Int): String =
    val uri     = checked(url)
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(timeout.toMillis))
      .header("User-Agent", HttpNetwork.UserAgent).GET().build()
    val response =
      try client.send(request, HttpResponse.BodyHandlers.ofInputStream())
      catch
        case e: IOException => throw IllegalStateException(
            s"httpGet: the request for $url failed: ${Option(e.getMessage).getOrElse(e.toString)}"
          )
    val status = response.statusCode()
    val target = Option.when(HttpNetwork.Redirects.contains(status))(response.headers().firstValue("location"))
      .flatMap(found => Option.when(found.isPresent)(found.get))
    target match
      case Some(location) =>
        response.body().close()
        if hops >= HttpNetwork.MaxRedirects then
          throw IllegalStateException(s"httpGet: $first gave more than ${HttpNetwork.MaxRedirects} redirects")
        val next = Try(uri.resolve(location).toString).getOrElse(location)
        fetch(first, next, hops + 1)
      case None =>
        // A binary media type fails with no read of the body (choice 24). Another body fails when its first bytes
        // have a NUL byte, so the bytes of an image never reach a cell as text.
        val binary          = HttpNetwork.mediaType(response).filter(HttpNetwork.isBinaryType)
        val (bytes, longer) =
          if binary.nonEmpty then
            response.body().close(); (Array.emptyByteArray, false)
          else read(response.body())
        val charset = charsetOf(response)
        if status < 200 || status > 299 then
          val start =
            if binary.nonEmpty || HttpNetwork.hasNul(bytes) then "" else s": ${String(bytes, charset).take(300)}"
          throw IllegalStateException(s"httpGet: GET $url gave the status $status$start")
        val size = HttpNetwork.sizeOf(response)
        binary.foreach(kind =>
          throw IllegalStateException(s"httpGet: GET $url gave the type $kind$size. ${HttpNetwork.TextOnly}")
        )
        if HttpNetwork.hasNul(bytes) then
          throw IllegalStateException(s"httpGet: GET $url gave a body with binary bytes$size. ${HttpNetwork.TextOnly}")
        val text = String(bytes, charset)
        if longer || text.length > maxChars then
          s"${text.take(maxChars)}\n[httpGet kept the first $maxChars characters of the body]"
        else text

  /** `url` as a URI, when the network of the session allows it, and else an exception that names the cause. */
  private def checked(url: String): URI =
    val uri    = Try(URI(url)).toOption
    val scheme = uri.flatMap(u => Option(u.getScheme)).map(_.toLowerCase(Locale.ROOT))
    val host   = uri.flatMap(u => Option(u.getHost))
    (uri, scheme, host) match
      case (Some(u), Some(s), Some(h)) if (s == "http" || s == "https") && h.nonEmpty =>
        val port = if u.getPort > 0 then u.getPort else if s == "https" then 443 else 80
        if !net.allows(h, port) then
          throw IllegalStateException(s"httpGet: the network of this session does not allow $h at the port $port")
        if net == Net.Internet then
          val addresses =
            try InetAddress.getAllByName(h).toVector
            catch case _: UnknownHostException => throw IllegalStateException(s"httpGet: $h has no address")
          if addresses.exists(thisComputer) then
            throw IllegalStateException(
              s"httpGet: $h is an address of this computer, and the network of this session closes this computer"
            )
        u
      case _ => throw IllegalArgumentException(s"httpGet: $url is not an http or https URL with a host")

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

  /** The end of the error of a binary body (choice 24). */
  val TextOnly: String =
    "httpGet gives only text. To look at an image, save it to a file with a command and call llmQueryImages with its path."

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
    if length.isPresent then String.format(Locale.ROOT, " (%,d bytes)", length.getAsLong) else ""

  /** The handler for the network `net`, or none for `Net.Closed`: a mode with no `Network^` gets no handler. */
  def of(
      net         : Net,
      timeout     : FiniteDuration         = 60.seconds,
      maxChars    : Int                    = 200_000,
      thisComputer: InetAddress => Boolean = isThisComputer
  ): Option[Network] =
    require(maxChars > 0, "maxChars must be positive")
    net match
      case Net.Closed                  => None
      case Net.Proxy(_) | Net.Internet => Some(HttpNetwork(net, timeout, maxChars, thisComputer))

  /** True when `address` is an address of this computer: a loopback address, the wildcard address, or an address of an
    * interface of this computer, for example its address on the local network. Seatbelt closes the same addresses for a
    * command (`Seatbelt.policy`).
    */
  def isThisComputer(address: InetAddress): Boolean =
    address.isLoopbackAddress || address.isAnyLocalAddress ||
      Try(Option(NetworkInterface.getByInetAddress(address)).isDefined).getOrElse(true)
