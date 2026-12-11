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
        val (text, more) = read(response.body(), charsetOf(response))
        if status < 200 || status > 299 then
          throw IllegalStateException(s"httpGet: GET $url gave the status $status: ${text.take(300)}")
        if more then s"$text\n[httpGet kept the first $maxChars characters of the body]" else text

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

  /** The text of at most `maxChars` characters of `body`, and true when the body has more. */
  private def read(body: InputStream, charset: Charset): (String, Boolean) =
    try
      // A character of UTF-8 has at most 4 bytes, so these bytes hold at least `maxChars` characters.
      val limit = maxChars.toLong * 4
      val bytes = body.readNBytes(math.min(limit, Int.MaxValue - 8).toInt)
      val text  = String(bytes, charset)
      val more  = text.length > maxChars || (bytes.length.toLong == limit && body.read() >= 0)
      (text.take(maxChars), more)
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
