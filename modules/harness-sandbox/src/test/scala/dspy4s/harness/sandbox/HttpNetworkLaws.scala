package dspy4s.harness.sandbox

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import munit.FunSuite

import java.net.{Inet4Address, InetAddress, InetSocketAddress, NetworkInterface}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files as JFiles, Path}
import java.util.Comparator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import scala.jdk.CollectionConverters.*

/** The laws of the handler of `httpGet` (CODE_HARNESS_DESIGN.md 5.4, choice 23) and of `httpDownload` (9, choice 25).
  * The handler runs outside the sandbox, so it applies the network of the session itself. A local server stands for a
  * host: a list names it, or a test of the addresses of this computer lets it through.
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

    private def send(exchange: HttpExchange, bytes: Array[Byte], contentType: Option[String]): Unit =
      contentType.foreach(value => exchange.getResponseHeaders.add("Content-Type", value))
      exchange.sendResponseHeaders(200, bytes.length.toLong)
      try exchange.getResponseBody.write(bytes)
      catch case _: java.io.IOException => () // The client can close the body before it reads it.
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
          case "/jpeg" | "/files/photo" => send(exchange, HttpNetworkLaws.Jpeg, Some("image/jpeg"))
          case "/a/report.pdf"          => send(exchange, "%PDF-1.7 FAKE".getBytes(UTF_8), Some("application/pdf"))
          case "/files/"                => send(exchange, "FAKE-INDEX".getBytes(UTF_8), Some("text/plain"))
          case "/redirect-photo"        => reply(exchange, 302, "", "Location" -> "/files/photo")
          case "/chunked"               =>
            // A body with no Content-Length: the length 0 asks for chunks.
            exchange.sendResponseHeaders(200, 0L)
            try exchange.getResponseBody.write(Array.fill(3_000)(0x42.toByte))
            catch case _: java.io.IOException => ()
            exchange.close()
          case other if other.startsWith("/x/")    => send(exchange, "FAKE-X".getBytes(UTF_8), Some("text/plain"))
          case "/pdf"                              => send(exchange, "%PDF-1.7 FAKE".getBytes(UTF_8), Some("Application/PDF; name=a.pdf"))
          case "/nul"                              => send(exchange, "FAKE\u0000BINARY".getBytes(UTF_8), None)
          case "/late"                             => send(exchange, ("x" * 8_000 + "\u0000").getBytes(UTF_8), Some("text/plain"))
          case "/json"                             => send(exchange, """{"a": 1}""".getBytes(UTF_8), Some("application/json"))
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

  /** A new folder for the downloads of one law. */
  private def withFolder(body: Path => Unit): Unit =
    val folder = JFiles.createTempDirectory("dspy4s-download-test-").toRealPath()
    try body(folder)
    finally JFiles.walk(folder).sorted(Comparator.reverseOrder()).forEach(p => JFiles.deleteIfExists(p): Unit)

  /** The names of the files in `folder`, in order. */
  private def names(folder: Path): Vector[String] =
    val stream = JFiles.list(folder)
    try stream.iterator.asScala.map(_.getFileName.toString).toVector.sorted
    finally stream.close()

  /** A folder for the downloads of the laws that download nothing. */
  private lazy val NoDownloads: Path = JFiles.createTempDirectory("dspy4s-no-download-test-").toRealPath()

  override def afterAll(): Unit = JFiles.deleteIfExists(NoDownloads): Unit

  /** The handler of the network `net`, with the test of the addresses `thisComputer`. */
  private def handler(
      net         : Net,
      maxChars    : Int                    = 200_000,
      thisComputer: InetAddress => Boolean = HttpNetwork.isThisComputer,
      folder      : Path                   = NoDownloads,
      maxBytes    : Long                   = HttpNetwork.MaxDownloadBytes
  ) =
    HttpNetwork.of(net, folder, maxChars = maxChars, maxBytes = maxBytes, thisComputer = thisComputer)
      .getOrElse(fail(s"no handler for $net"))

  private def refused(body: => String): String =
    try fail(s"the call gave ${body.take(200)}")
    catch case e: IllegalStateException => e.getMessage

  /** An IPv4 address of an interface of this computer that is not a loopback address, when there is one. */
  private def localAddress: Option[String] =
    NetworkInterface.getNetworkInterfaces.asScala.toVector.filter(_.isUp)
      .flatMap(_.getInetAddresses.asScala.toVector)
      .collectFirst { case a: Inet4Address if !a.isLoopbackAddress && !a.isLinkLocalAddress => a.getHostAddress }

  test("HttpNetwork: a mode with no network gets no handler, and the proxy and the direct network get one") {
    assertEquals(HttpNetwork.of(Net.Closed, NoDownloads), None)
    assert(HttpNetwork.of(Net.Proxy(HostList.empty), NoDownloads).isDefined)
    assert(HttpNetwork.of(Net.Internet, NoDownloads).isDefined)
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

  // ── A binary body (CODE_HARNESS_DESIGN.md 9, choice 24) ──

  test("HttpNetwork: a body with a binary media type fails, and the error gives the type and the size") {
    withServer { server =>
      val net   = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))))
      val image = refused(net.get(s"http://localhost:${server.port}/jpeg"))
      assert(image.contains("image/jpeg") && image.contains("3,011 bytes"), image)
      assert(image.contains("httpGet gives only text") && image.contains("llmQueryImages"), image)
      assert(image.contains("httpDownload"), image)
      val pdf = refused(net.get(s"http://localhost:${server.port}/pdf"))
      assert(pdf.contains("application/pdf"), pdf)
    }
  }

  test("HttpNetwork: a body with a NUL byte in its first 8,000 bytes fails, and a later NUL and JSON stay text") {
    withServer { server =>
      val net = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))))
      val nul = refused(net.get(s"http://localhost:${server.port}/nul"))
      assert(nul.contains("binary bytes") && nul.contains("httpGet gives only text"), nul)
      assertEquals(net.get(s"http://localhost:${server.port}/late"), "x" * 8_000 + "\u0000")
      assertEquals(net.get(s"http://localhost:${server.port}/json"), """{"a": 1}""")
    }
  }

  // ── Downloads (CODE_HARNESS_DESIGN.md 9, choice 25) ──

  test("HttpNetwork: httpDownload saves the exact bytes of the body to a new file in the folder, and gives its path") {
    withServer { server =>
      withFolder { folder =>
        val net  = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))), folder = folder)
        val base = s"http://localhost:${server.port}"
        val path = net.download(s"$base/files/photo")
        assertEquals(path, folder.resolve("photo.jpg").toString)
        assert(JFiles.readAllBytes(Path.of(path)).sameElements(HttpNetworkLaws.Jpeg))
        // A name with a dot keeps it, and a second download of a name gets a new file.
        assertEquals(net.download(s"$base/a/report.pdf"), folder.resolve("report.pdf").toString)
        assertEquals(net.download(s"$base/files/photo"), folder.resolve("photo-2.jpg").toString)
        // The name comes from the URL of the call, not from the target of a redirect.
        assertEquals(net.download(s"$base/redirect-photo"), folder.resolve("redirect-photo.jpg").toString)
        // A path that ends with a slash gives the name `download`, and a text body is a file too.
        assertEquals(net.download(s"$base/files/"), folder.resolve("download.txt").toString)
        assertEquals(JFiles.readString(folder.resolve("download.txt")), "FAKE-INDEX")
        assertEquals(
          names(folder),
          Vector("download.txt", "photo-2.jpg", "photo.jpg", "redirect-photo.jpg", "report.pdf")
        )
      }
    }
  }

  test("HttpNetwork: the name of a download keeps only safe characters, so each file is in the folder") {
    withServer { server =>
      withFolder { parent =>
        val folder = JFiles.createDirectory(parent.resolve("downloads"))
        val net    = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))), folder = folder)
        val base   = s"http://localhost:${server.port}/x"
        val cases  = Vector(
          s"$base/..%2F..%2Fevil"   -> "evil.txt",
          s"$base/.."               -> "download.txt",
          s"$base/.env"             -> "env.txt",
          s"$base/a%20b%3Bc.png"    -> "a_b_c.png",
          s"$base/${"a" * 100}.png" -> s"${"a" * 60}.png",
          s"$base/%E2%9C%93.txt"    -> "_.txt"
        )
        cases.foreach { (url, name) =>
          assertEquals(net.download(url), folder.resolve(name).toString, url)
        }
        assertEquals(names(parent), Vector("downloads"))
        assertEquals(names(folder), cases.map(_._2).sorted)
      }
    }
  }

  test("HttpNetwork: httpDownload never writes through a link, or over a file that is in the folder") {
    withServer { server =>
      withFolder { folder =>
        withFolder { outside =>
          val target = JFiles.writeString(outside.resolve("o.txt"), "FAKE-OUTSIDE")
          JFiles.createSymbolicLink(folder.resolve("photo.jpg"), target): Unit
          JFiles.writeString(folder.resolve("photo-2.jpg"), "FAKE-MINE"): Unit
          val net  = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))), folder = folder)
          val path = net.download(s"http://localhost:${server.port}/files/photo")
          assertEquals(path, folder.resolve("photo-3.jpg").toString)
          assertEquals(JFiles.readString(target), "FAKE-OUTSIDE")
          assertEquals(JFiles.readString(folder.resolve("photo-2.jpg")), "FAKE-MINE")
          assertEquals(names(outside), Vector("o.txt"))
        }
      }
    }
  }

  test("HttpNetwork: a failed httpDownload leaves no file: a status, a size over the limit, and a refused host") {
    withServer { server =>
      withFolder { folder =>
        val net     = handler(Net.Proxy(HostList(Set(s"localhost:${server.port}"))), folder = folder, maxBytes = 100)
        val base    = s"http://localhost:${server.port}"
        val missing = refused(net.download(s"$base/missing"))
        assert(missing.startsWith("httpDownload: GET ") && missing.contains("the status 404"), missing)
        // The JPEG declares 3,011 bytes, and the chunks have 3,000 bytes with no declared length.
        Vector("/files/photo", "/chunked").foreach { path =>
          val error = refused(net.download(s"$base$path"))
          assert(error.contains("more than the limit of 100 bytes"), s"$path: $error")
        }
        val away = refused(net.download(s"http://127.0.0.1:${server.port}/files/photo"))
        assert(away.startsWith("httpDownload: the network of this session does not allow 127.0.0.1"), away)
        val wrong =
          try fail(s"the call gave ${net.download("file:///etc/passwd")}")
          catch case e: IllegalArgumentException => e.getMessage
        assert(wrong.startsWith("httpDownload: "), wrong)
        assertEquals(names(folder), Vector.empty)
      }
    }
  }

object HttpNetworkLaws:

  /** The first bytes of a JFIF file, with a NUL byte, and more bytes after them: 3,011 bytes. */
  val Jpeg: Array[Byte] = Array(0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 'J', 'F', 'I', 'F', 0x00).map(_.toByte) ++
    Array.fill(3_000)(0x41.toByte)
