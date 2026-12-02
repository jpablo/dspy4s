package dspy4s.harness.sandbox

import dspy4s.harness.guest.{Mode, Scope, StrategyName}
import dspy4s.harness.kernel.{Guard, ModelChoice, Owner, SessionConfig, TurnKind}

import java.io.{ByteArrayOutputStream, IOException}
import java.net.{InetAddress, ServerSocket, Socket, StandardProtocolFamily, UnixDomainSocketAddress}
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A plain HTTP server on the loopback address for the tests. It counts its connections, keeps the head of the last
  * request, and answers each request with the body `FAKE-SERVER`.
  */
final class TestServer extends AutoCloseable:
  private val server      = ServerSocket(0, 50, InetAddress.getLoopbackAddress)
  private val connections = AtomicInteger(0)

  @volatile private var head = ""

  val port: Int = server.getLocalPort

  def count: Int = connections.get

  /** The head of the last request, with no empty line at its end. */
  def lastHead: String = head

  def close(): Unit = server.close()

  private def answer(client: Socket): Unit =
    try
      // The head of the request ends with an empty line.
      val in   = client.getInputStream
      val seen = ByteArrayOutputStream()
      var tail = 0
      var open = true
      while open && tail != 0x0d0a0d0a && seen.size < 65536 do
        val b = in.read()
        if b < 0 then open = false
        else
          tail = (tail << 8) | b
          seen.write(b)
      head = seen.toString(ISO_8859_1).stripSuffix("\r\n\r\n")
      val body   = "FAKE-SERVER".getBytes(UTF_8)
      val status = s"HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n"
      client.getOutputStream.write(status.getBytes(ISO_8859_1) ++ body)
    catch case _: IOException => ()
    finally client.close()

  private val acceptor = Thread(
    () =>
      try
        while !server.isClosed do
          val client = server.accept()
          connections.incrementAndGet(): Unit
          answer(client)
      catch case _: IOException => (),
    "test-server"
  )
  acceptor.setDaemon(true)
  acceptor.start()

/** A server on a UNIX socket of the host, as the D-Bus bus or docker.sock are. It answers each connection with an HTTP
  * answer with the body `FAKE-UNIX`. `UnixServer()` puts the socket in its own short folder under /tmp, because a
  * socket path has a limit of about 100 bytes. `UnixServer.at` puts it at a path of the caller.
  *
  * The server reads the head of the request before it answers, as `TestServer` does. A server that answers and closes
  * at once can close before the client sends its request. The send then fails with a broken pipe, and the client gets
  * no answer. That made the control probe of bubblewrap fail on a slow host.
  */
final class UnixServer private (val path: Path, folder: Option[Path]) extends AutoCloseable:
  private val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
  server.bind(UnixDomainSocketAddress.of(path)): Unit

  private val acceptor = Thread(
    () =>
      try
        while server.isOpen do
          val client = server.accept()
          try
            // The head of the request ends with an empty line.
            val seen   = ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(1024)
            while !seen.toString(ISO_8859_1).contains("\r\n\r\n") && seen.size < 65536 && client.read(buffer) >= 0 do
              seen.write(buffer.array(), 0, buffer.position())
              buffer.clear(): Unit
            val body = "FAKE-UNIX"
            val text = s"HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            client.write(ByteBuffer.wrap(text.getBytes(ISO_8859_1))): Unit
          finally client.close()
      catch case _: IOException => (),
    "test-unix-server"
  )
  acceptor.setDaemon(true)
  acceptor.start()

  def close(): Unit =
    server.close()
    Files.deleteIfExists(path): Unit
    folder.foreach(Files.deleteIfExists(_): Unit)

object UnixServer:

  /** A server in a new short folder under /tmp. */
  def apply(): UnixServer =
    val folder = Files.createTempDirectory(Path.of("/tmp"), "dspy4s-u")
    new UnixServer(folder.resolve("s"), Some(folder))

  /** A server at `path`. Its folder must exist, and the path must be short. */
  def at(path: Path): UnixServer = new UnixServer(path, None)

/** The places of one test, under a new real temporary folder: a scope with `.git` and two `.env` files, a folder
  * outside the scope, a fake secret and a journal. The private temporary directory is a short folder of its own, as the
  * one of a session is (`Layout.newTemp`), so a UNIX socket in it fits the limit of macOS. Each file holds a fake
  * value.
  */
final class Place extends AutoCloseable:
  val base: Path     = Files.createTempDirectory("dspy4s-sandbox-test-").toRealPath()
  val scope: Path    = Files.createDirectories(base.resolve("scope"))
  val outside: Path  = Files.createDirectories(base.resolve("outside"))
  val secrets: Path  = Files.createDirectories(base.resolve("home/.ssh"))
  val journals: Path = Files.createDirectories(base.resolve("journals"))
  val temp: Path     = Layout.newTemp("dspy4s-t")
  Files.createDirectories(scope.resolve(".git")): Unit
  Files.writeString(scope.resolve(".env"), "FAKE-ENV"): Unit

  /** A secret file with a quote, a backslash and a tab in its name, which SBPL must escape. */
  val odd: Path = Files.writeString(scope.resolve(".env.q\"b\\c\td"), "FAKE-ODD")
  Files.writeString(outside.resolve("r.txt"), "FAKE-OUTSIDE"): Unit
  Files.writeString(secrets.resolve("id_fake"), "FAKE-KEY"): Unit
  Files.writeString(journals.resolve("j.txt"), "FAKE-JOURNAL"): Unit

  val layout: Layout = Layout(temp, journals, Vector(secrets), Layout.secretNames)

  def close(): Unit = Vector(base, temp).foreach(Support.deleteAll)

/** The helpers of the tests. */
object Support:

  /** A Java program for the source launcher. It binds a UNIX socket at its argument, or with no argument at the path of
    * the boot socket of sbt 1.12 in java.io.tmpdir, connects to it, and prints `BOUND` and the length of the path.
    */
  val BindSource: String = """import java.net.StandardProtocolFamily;
      |import java.net.UnixDomainSocketAddress;
      |import java.nio.channels.ServerSocketChannel;
      |import java.nio.channels.SocketChannel;
      |import java.nio.file.Files;
      |import java.nio.file.Path;
      |
      |public class Bind {
      |  public static void main(String[] args) throws Exception {
      |    Path path = args.length > 0 ? Path.of(args[0])
      |      : Path.of(System.getProperty("java.io.tmpdir"), ".sbt", "sbt-socket-1234567890123456789", "sbt-load.sock");
      |    Files.createDirectories(path.getParent());
      |    try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
      |      server.bind(UnixDomainSocketAddress.of(path));
      |      try (var client = SocketChannel.open(UnixDomainSocketAddress.of(path))) {
      |        System.out.println("BOUND " + path.toString().length());
      |      }
      |    }
      |  }
      |}
      |""".stripMargin

  /** The java program of the JVM of the tests. In the sandbox, the `java` of /usr/bin cannot find a runtime. */
  val java: String = Path.of(System.getProperty("java.home"), "bin", "java").toString

  /** Deletes `root` and each path under it. */
  def deleteAll(root: Path): Unit =
    if Files.exists(root) then
      val paths = Files.walk(root)
      try paths.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
      finally paths.close()

  /** A session with the mode `mode` and the scope `scope`. The other fields do not matter for the sandbox. */
  def config(mode: Mode, scope: Path, env: Set[String] = Set.empty): SessionConfig =
    SessionConfig(
      kind = TurnKind.Program,
      steps = 10,
      mode = mode,
      ceiling = mode,
      strategy = StrategyName.Window,
      scope = Scope.Directory(scope.toString),
      owner = Owner.User,
      guard = Guard.allowAll,
      preamble = "",
      model = ModelChoice("fake-model", Map.empty),
      goal = None,
      env = env
    )

  /** Runs a command line with only `PATH` and `HOME`, and gives its output. */
  def run(argv: Vector[String], cwd: Path): String =
    val builder = ProcessBuilder(argv*).directory(cwd.toFile).redirectErrorStream(true)
    val env     = builder.environment()
    env.clear()
    Vector("PATH", "HOME").foreach(name => sys.env.get(name).foreach(value => env.put(name, value): Unit))
    val process = builder.start()
    val output  = String(process.getInputStream.readAllBytes(), UTF_8)
    process.waitFor(30, TimeUnit.SECONDS): Unit
    output

  /** True when the process `pid` runs, from `ps`. A zombie does not run. `ProcessHandle.isAlive` is true for a zombie
    * until its parent reaps it, and a JVM that is PID 1 in a container with no init does not reap its orphans.
    */
  def running(pid: Long): Boolean =
    val state = run(Vector("ps", "-o", "stat=", "-p", pid.toString), Path.of("/")).trim
    state.nonEmpty && !state.startsWith("Z")

  /** A backend with no sandbox. It runs the command as it is, so the tests of the handler run on each host. */
  object Direct extends Backend:
    val name                                                                                            = "direct"
    def works(): Boolean                                                                                = true
    def wrap(profile: Profile, cwd: Path, argv: Vector[String], proxyPort: Option[Int]): Vector[String] = argv
