package dspy4s.harness.sandbox

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.FunSuite

import java.net.{Inet4Address, InetAddress, InetSocketAddress, NetworkInterface}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/** The laws of the handler of `httpGet` (CODE_HARNESS_DESIGN.md 5.4, choice 23). The handler runs outside the sandbox,
  * so it applies the network of the session itself. A local server stands for a host: a list names it, or a test of the
  * addresses of this computer lets it through.
  */
class HttpNetworkLaws extends FunSuite:

  /** A server on each address of this computer, with the paths of the laws. It counts the requests of each path. */
  private final class Server extends AutoCloseable:
    private val server = HttpServer.create(InetSocketAddress(0), 0)
    private val counts = ConcurrentHashMap[String, AtomicInteger]()
    val port: Int      = server.getAddress.getPort

    def count(path: String): Int = Option(counts.get(path)).map(_.get).getOrElse(0)
    def total: Int               = counts.values.asScala.map(_.get).sum

    private def reply(exchange: HttpExchange, status: Int, body: String, headers: (String, String)*): Unit =
      headers.foreach((name, value) => exchange.getResponseHeaders.add(name, value))
      val bytes = body.getBytes(UTF_8)
      exchange.sendResponseHeaders(status, if bytes.isEmpty then -1L else bytes.length.toLong)
      if bytes.nonEmpty then exchange.getResponseBody.write(bytes)
      exchange.close()

    server.createContext(
      "/",
      exchange =>
        val path = exchange.getRequestURI.getPath
        counts.computeIfAbsent(path, _ => AtomicInteger()).incrementAndGet(): Unit
        path match
          case "/ok"    => reply(exchange, 200, "FAKE-BODY")
          case "/agent" => reply(exchange, 200, exchange.getRequestHeaders.getFirst("User-Agent"))
          case "/latin" =>
            val bytes = "café".getBytes("ISO-8859-1")
            exchange.getResponseHeaders.add("Content-Type", "text/plain; charset=ISO-8859-1")
            exchange.sendResponseHeaders(200, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
          case "/big"                              => reply(exchange, 200, "x" * 5_000)
          case "/missing"                          => reply(exchange, 404, "FAKE-NOT-HERE")
          case "/redirect"                         => reply(exchange, 302, "", "Location" -> "/ok")
          case "/loop"                             => reply(exchange, 302, "", "Location" -> "/loop")
          case other if other.startsWith("/away/") =>
            reply(exchange, 302, "", "Location" -> s"http://localhost:${other.stripPrefix("/away/")}/ok")
          case _ => reply(exchange, 500, "FAKE-UNKNOWN")
    )
    server.start()

    def close(): Unit = server.stop(0)

  private def withServer(body: Server => Unit): Unit =
    val server = Server()
    try body(server)
    finally server.close()

  /** The handler of the network `net`, with the test of the addresses `thisComputer`. */
  private def handler(
      net         : Net,
      maxChars    : Int                    = 200_000,
      thisComputer: InetAddress => Boolean = HttpNetwork.isThisComputer
  ) =
    HttpNetwork.of(net, maxChars = maxChars, thisComputer = thisComputer).getOrElse(fail(s"no handler for $net"))

  private def refused(body: => String): String =
    try fail(s"the call gave ${body.take(200)}")
    catch case e: IllegalStateException => e.getMessage

  /** An IPv4 address of an interface of this computer that is not a loopback address, when there is one. */
  private def localAddress: Option[String] =
    NetworkInterface.getNetworkInterfaces.asScala.toVector.filter(_.isUp)
      .flatMap(_.getInetAddresses.asScala.toVector)
      .collectFirst { case a: Inet4Address if !a.isLoopbackAddress && !a.isLinkLocalAddress => a.getHostAddress }

  test("HttpNetwork: a mode with no network gets no handler, and the proxy and the direct network get one") {
    assertEquals(HttpNetwork.of(Net.Closed), None)
    assert(HttpNetwork.of(Net.Proxy(HostList.empty)).isDefined)
    assert(HttpNetwork.of(Net.Internet).isDefined)
  }

  test("HttpNetwork: a list lets through only its hosts and ports, and the server sees no other request") {
    withServer { server =>
      val net = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))))
      assertEquals(net.get(s"http://localhost:${server.port}/ok"), "FAKE-BODY")
      assert(refused(net.get(s"http://127.0.0.1:${server.port}/ok")).contains("does not allow 127.0.0.1"))
      assert(refused(net.get(s"http://localhost:1/ok")).contains("does not allow localhost at the port 1"))
      assertEquals(server.total, 1)
    }
  }

  test("HttpNetwork: the direct network refuses each name and address of this computer, before a request") {
    withServer { server =>
      val net   = handler(Net.Internet)
      val hosts = Vector("127.0.0.1", "localhost", "[::1]") ++ localAddress
      hosts.foreach { host =>
        val error = refused(net.get(s"http://$host:${server.port}/ok"))
        assert(error.contains("does not allow") || error.contains("an address of this computer"), s"$host: $error")
      }
      assertEquals(server.total, 0)
    }
  }

  test("HttpNetwork: the direct network reaches a host that is not this computer") {
    // The address of this computer on its network stands for another host: the test of the addresses lets it through.
    val address = localAddress
    assume(address.isDefined, "this computer has no address apart from the loopback address")
    withServer { server =>
      val net = handler(Net.Internet, thisComputer = a => a.isLoopbackAddress || a.isAnyLocalAddress)
      assertEquals(net.get(s"http://${address.get}:${server.port}/ok"), "FAKE-BODY")
      assertEquals(server.count("/ok"), 1)
    }
  }

  test("HttpNetwork: the address test closes the loopback, the wildcard and each address of an interface") {
    assert(HttpNetwork.isThisComputer(InetAddress.getByName("127.0.0.1")))
    assert(HttpNetwork.isThisComputer(InetAddress.getByName("::1")))
    assert(HttpNetwork.isThisComputer(InetAddress.getByName("0.0.0.0")))
    localAddress.foreach(a => assert(HttpNetwork.isThisComputer(InetAddress.getByName(a)), a))
    // 192.0.2.1 is in TEST-NET-1 (RFC 5737), so no computer has it.
    assert(!HttpNetwork.isThisComputer(InetAddress.getByName("192.0.2.1")))
  }

  test("HttpNetwork: a redirect goes through the same check, and the handler follows at most 5 of them") {
    withServer { server =>
      withServer { other =>
        val net = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))))
        assertEquals(net.get(s"http://localhost:${server.port}/redirect"), "FAKE-BODY")
        val away = refused(net.get(s"http://localhost:${server.port}/away/${other.port}"))
        assert(away.contains(s"does not allow localhost at the port ${other.port}"), away)
        assertEquals(other.total, 0)
        val loop = refused(net.get(s"http://localhost:${server.port}/loop"))
        assert(loop.contains(s"gave more than ${HttpNetwork.MaxRedirects} redirects"), loop)
        assertEquals(server.count("/loop"), HttpNetwork.MaxRedirects + 1)
      }
    }
  }

  test("HttpNetwork: a status that is not 2xx fails the call with the status and the start of the body") {
    withServer { server =>
      val net   = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))))
      val error = refused(net.get(s"http://localhost:${server.port}/missing"))
      assert(error.contains("the status 404") && error.contains("FAKE-NOT-HERE"), error)
    }
  }

  test("HttpNetwork: a body longer than the limit is cut, and a last line tells about the cut") {
    withServer { server =>
      val net  = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))), maxChars = 10)
      val body = net.get(s"http://localhost:${server.port}/big")
      assertEquals(body, "x" * 10 + "\n[httpGet kept the first 10 characters of the body]")
      val whole = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))), maxChars = 5_000)
      assertEquals(whole.get(s"http://localhost:${server.port}/big"), "x" * 5_000)
    }
  }

  test("HttpNetwork: the body uses the charset of its Content-Type, and the request has a plain User-Agent") {
    withServer { server =>
      val net = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))))
      assertEquals(net.get(s"http://localhost:${server.port}/latin"), "café")
      assertEquals(net.get(s"http://localhost:${server.port}/agent"), HttpNetwork.UserAgent)
    }
  }

  test("HttpNetwork: a URL that is not http or https with a host fails, and no request goes out") {
    withServer { server =>
      val net = handler(Net.Proxy(HostList(Set("localhost:*"))))
      Vector(
        "file:///etc/passwd",
        s"ftp://localhost:${server.port}/ok",
        s"localhost:${server.port}/ok",
        "http:///ok",
        "not a url"
      ).foreach { url =>
        val error =
          try fail(s"$url gave ${net.get(url)}")
          catch case e: IllegalArgumentException => e.getMessage
        assert(error.contains("is not an http or https URL with a host"), s"$url: $error")
      }
      assertEquals(server.total, 0)
    }
  }
