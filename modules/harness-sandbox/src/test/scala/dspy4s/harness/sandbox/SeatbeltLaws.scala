package dspy4s.harness.sandbox

import dspy4s.harness.guest.Mode

import java.nio.file.{Files as JFiles, Path}

/** The escape tests on macOS (5.4). They skip on another host. */
class SeatbeltLaws extends EscapeProbes(Seatbelt, "Seatbelt:", proxies = true):

  test("Seatbelt: the policy of a profile with no child process denies each operation") {
    val place = Place()
    try
      val profile = Profiles.forMode(Mode.readOnly, place.scope, place.layout, HostList.empty)
      assertEquals(Seatbelt.policy(profile, Some(1234)), "(version 1)\n(deny default)\n")
    finally place.close()
  }

  test("Seatbelt: the backend closes names, and the policy closes each secret name in each folder after the allows") {
    // One rule with no walk of the scope (5.4). A walk before each command made each command wait in a large scope.
    assert(Seatbelt.closesNames)
    val layout  = Layout(Path.of("/w/tmp"), Path.of("/w/journals"), Vector.empty, Layout.secretNames)
    val profile = Profiles.forMode(Mode.local, Path.of("/w/scope"), layout, HostList.empty, closesNames = true)
    val policy  = Seatbelt.policy(profile, None)
    val rule    = """(deny file-read* file-write* (regex #"/\.env(\.[^/]*)?(/|$)"))"""
    assert(policy.contains(rule), policy)
    assert(policy.indexOf(rule) > policy.indexOf("(allow file-write*"), policy)
    val odd = Seatbelt.policy(profile.copy(hiddenNames = Set("a+b")), None)
    assert(odd.contains("""(regex #"/a\+b(\.[^/]*)?(/|$)")"""), odd)
  }

  test("Seatbelt: the policy denies each control path after the allows, with a rule on a name where a path needs one") {
    // Choice 19 (5.4): git can change its index and refs, and not the files that run code outside the sandbox.
    val layout  = Layout(Path.of("/w/tmp"), Path.of("/w/journals"), Vector.empty, Layout.secretNames)
    val profile = Profiles.forMode(Mode.local, Path.of("/w/scope"), layout, HostList.empty, closesNames = true)
    val policy  = Seatbelt.policy(profile, None)
    Vector(
      """(deny file-write* (literal "/w/scope/.git"))""",
      """(deny file-write* (subpath "/w/scope/.git/config"))""",
      """(deny file-write* (subpath "/w/scope/.git/hooks"))""",
      """(deny file-write* (subpath "/w/scope/.idea"))""",
      """(deny file-write* (require-all (subpath "/w/scope/.git/modules") """ +
        """(regex #"/(commondir|config|config\.worktree|hooks)(/|$)")))""",
      """(deny file-write* (require-all (subpath "/w/scope/.git/worktrees") """ +
        """(regex #"/(commondir|config\.worktree|gitdir)(/|$)")))""",
      """(deny file-write* (require-all (subpath "/w/scope") (require-not (subpath "/w/scope/.git")) """ +
        """(regex #"/(\.git)(/|$)")))"""
    ).foreach { rule =>
      assert(policy.contains(rule) && policy.indexOf(rule) > policy.indexOf("(allow file-write*"), s"$rule\n$policy")
    }
    // With no rule on names, the profile holds all of .git when it exists, as for bubblewrap.
    val place = Place()
    try
      val all = Seatbelt.policy(Profiles.forMode(Mode.local, place.scope, place.layout, HostList.empty), None)
      assert(all.contains(s"""(deny file-write* (subpath "${place.scope.resolve(".git")}"))"""), all)
      assert(!all.contains("require-all"), all)
    finally place.close()
  }

  test("Seatbelt: the policy allows a UNIX socket in the temporary folder, and in no other place") {
    // A probe on macOS (2026-12-01) showed that these two rules let a command bind, listen and connect in the folder,
    // and that a socket of the host and a TCP bind stay denied.
    val layout = Layout(Path.of("/w/tmp"), Path.of("/w/journals"), Vector.empty, Layout.secretNames)
    Vector(Mode.local, Mode.full).foreach { mode =>
      val profile = Profiles.forMode(
        mode,
        Path.of("/w/scope"),
        layout,
        HostList.empty,
        Seatbelt.closesNames,
        Seatbelt.socketsInTemp
      )
      val policy = Seatbelt.policy(profile, Some(1234))
      assert(policy.contains("""(allow network-bind network-inbound (local unix-socket (subpath "/w/tmp")))"""), policy)
      assert(policy.contains("""(allow network-outbound (remote unix-socket (subpath "/w/tmp")))"""), policy)
      assertEquals(policy.linesIterator.count(_.contains("unix-socket")), 2, policy)
    }
  }

  test("Seatbelt: the policy closes a UNIX socket with a secret name or in a hidden path of the temporary folder") {
    // A probe on macOS (2026-12-01): a connection reads and writes no file, so the denials of the files do not stop it.
    // A bind makes a file, so they stop a bind.
    val layout  = Layout(Path.of("/w/tmp"), Path.of("/w/journals"), Vector(Path.of("/w/home/.ssh")), Layout.secretNames)
    val profile = Profiles.forMode(Mode.local, Path.of("/w/scope"), layout, HostList.empty, true, true)
      .hide(Vector(Path.of("/w/tmp/h")))
    val policy = Seatbelt.policy(profile, None)
    val allow  = policy.indexOf("(allow network-outbound (remote unix-socket")
    Vector(
      """(deny network-outbound (regex #"/\.env(\.[^/]*)?(/|$)"))""",
      """(deny network-outbound (subpath "/w/tmp/h"))"""
    ).foreach(rule => assert(allow >= 0 && policy.indexOf(rule) > allow, s"$rule\n$policy"))
    // A hidden path outside the roots of the sockets needs no such rule, and a profile with no root gets none.
    assert(!policy.contains("""(deny network-outbound (subpath "/w/home/.ssh"))"""), policy)
    val none = Seatbelt.policy(Profiles.forMode(Mode.local, Path.of("/w/scope"), layout, HostList.empty, true), None)
    assert(!none.contains("network-outbound"), none)
  }

  test("Seatbelt: a command binds and reaches a UNIX socket in the temporary folder, and not in the scope") {
    assume(Seatbelt.works(), "Seatbelt does not work on this host")
    // Short folders under /tmp, as UnixServer has, so each socket path fits the limit of 103 bytes.
    val scope = JFiles.createTempDirectory(Path.of("/tmp"), "ds-s").toRealPath()
    val temp  = JFiles.createTempDirectory(Path.of("/tmp"), "ds-t").toRealPath()
    val place = Place()
    try
      val layout  = Layout(temp, place.journals, Vector(place.secrets), Layout.secretNames)
      val profile =
        Profiles.forShell(Mode.local, scope, layout, HostList.empty, Seatbelt.closesNames, Seatbelt.socketsInTemp)
      val source                   = JFiles.writeString(temp.resolve("Bind.java"), Support.BindSource)
      def bind(path: Path): String =
        Support.run(Seatbelt.wrap(profile, scope, Vector(Support.java, source.toString, path.toString), None), scope)
      val inTemp = bind(temp.resolve("s"))
      assert(inTemp.contains("BOUND"), inTemp)
      val inScope = bind(scope.resolve("s"))
      assert(!inScope.contains("BOUND"), inScope)
    finally
      Vector(scope, temp).foreach(Support.deleteAll)
      place.close()
  }

  test("Seatbelt: a JVM in a session binds a UNIX socket at the path of the boot socket of sbt") {
    // The session of 824430d9 (2026-12-01): sbt stopped with SIGTRAP and no output in each try, because its boot socket
    // path in java.io.tmpdir was too long, and the sandbox denied each UNIX socket. In the sandbox, java.io.tmpdir of a
    // JVM is TMPDIR: the per-user folder of macOS needs a lookup that the profile denies.
    assume(Seatbelt.works(), "Seatbelt does not work on this host")
    val place  = Place()
    val layout = Layout.forSession(place.base.resolve("home"), place.journals)
    try
      val source                       = JFiles.writeString(layout.temp.resolve("Bind.java"), Support.BindSource)
      val config                       = Support.config(Mode.local, place.scope)
      val env                          = Map("PATH" -> sys.env.getOrElse("PATH", "/usr/bin:/bin"), "HOME" -> sys.env.getOrElse("HOME", "/"))
      val shell                        = SandboxedShell(config, layout, HostList.empty, Some(Seatbelt), 60, 200_000, env)
      given dspy4s.harness.guest.Files =
        new dspy4s.harness.guest.Files:
          def read(path     : String): String                                                                       = ""
          def fileSize(path : String): Long                                                                         = 0L
          def readLines(path: String, from: Long, count: Int): Vector[String]                                       = Vector.empty
          def grep(path: String, pattern: String, max: Int, from: Long, to: Long): Vector[dspy4s.harness.guest.Hit] =
            Vector.empty
          def write(path: String, content: String): Unit                  = ()
          def edit(path : String, oldText: String, newText: String): Unit = ()
      try
        val output = shell.exec(s"'${Support.java}' '$source'")
        assert(output.contains("BOUND"), output)
      finally shell.close()
    finally
      Support.deleteAll(layout.temp)
      place.close()
  }

  test("Seatbelt: the policy escapes a quote, a backslash, a newline and a return in a path") {
    // A command can make a file with a secret name, and the next policy names it. A name that the policy cannot hold
    // would stop each later command.
    val layout  = Layout(Path.of("/w/tmp"), Path.of("/w/journals"), Vector.empty, Layout.secretNames)
    val profile = Profiles.forMode(Mode.local, Path.of("/w/a\"b\\c\nd\re"), layout, HostList.empty)
    val policy  = Seatbelt.policy(profile, None)
    assert(policy.contains("""(subpath "/w/a\"b\\c\nd\re")"""), policy)
  }

  // ── The Open mode (5.4, choice 23) ──

  test("Seatbelt: the policy of the Open mode allows each host and DNS, and denies this computer after the allows") {
    assert(Seatbelt.givesNetwork)
    val layout  = Layout(Path.of("/w/tmp"), Path.of("/w/journals"), Vector.empty, Layout.secretNames)
    val open    = Profiles.forMode(Mode.full, Path.of("/w/scope"), layout, HostList.internet, true, true)
    val policy  = Seatbelt.policy(open, Some(1234))
    val all     = """(allow network-outbound (remote ip "*:*"))"""
    val dns     = """(allow network-outbound (remote unix-socket (path-literal "/private/var/run/mDNSResponder")))"""
    val closing = """(deny network-outbound (remote ip "localhost:*"))"""
    Vector(all, dns, closing).foreach(rule => assert(policy.contains(rule), s"$rule\n$policy"))
    assert(policy.indexOf(closing) > policy.indexOf(all), policy)
    assert(policy.indexOf(closing) > policy.indexOf("(allow file-write*"), policy)
    // The direct network has no proxy, so the port of a proxy gets no rule.
    assert(!policy.contains("localhost:1234"), policy)
    // A list with no * keeps the proxy, and no mode with no Network^ gets the rules of the direct network.
    val listed = Seatbelt.policy(open.copy(net = Net.Proxy(HostList(Set("example.com")))), Some(1234))
    assert(listed.contains("""(remote ip "localhost:1234")""") && !listed.contains("*:*"), listed)
    val local = Seatbelt.policy(Profiles.forMode(Mode.local, Path.of("/w/scope"), layout, HostList.internet), None)
    assert(!local.contains("*:*") && !local.contains("mDNSResponder"), local)
  }

  /** The output of `command` under the profile of the Open mode, in a new place, or with no sandbox. */
  private def inOpenMode(command: String, sandboxed: Boolean = true): String =
    val place = Place()
    try
      val profile = Profiles.forShell(
        Mode.full,
        place.scope,
        place.layout,
        HostList.internet,
        Seatbelt.closesNames,
        Seatbelt.socketsInTemp,
        Seatbelt.givesNetwork
      )
      val argv = Vector("/bin/sh", "-c", command)
      Support.run(if sandboxed then Seatbelt.wrap(profile, place.scope, argv, None) else argv, place.scope)
    finally place.close()

  test("Seatbelt: in the Open mode, a command reaches no port of this computer, also at its address on the network") {
    // A probe on macOS (2026-12-10): the denial of `localhost` also covers each address of an interface of this
    // computer, so a server of the person that listens on 0.0.0.0 stays closed. With no sandbox, the same command
    // reaches the server, so the probe sees its effect.
    assume(Seatbelt.works(), "Seatbelt does not work on this host")
    val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(0), 0)
    server.createContext(
      "/",
      exchange =>
        val body = "FAKE-OPEN-SERVER".getBytes(java.nio.charset.StandardCharsets.UTF_8)
        exchange.sendResponseHeaders(200, body.length.toLong)
        exchange.getResponseBody.write(body)
        exchange.close()
    )
    server.start()
    try
      val port      = server.getAddress.getPort
      val addresses =
        scala.jdk.CollectionConverters.EnumerationHasAsScala(java.net.NetworkInterface.getNetworkInterfaces)
          .asScala.toVector.filter(_.isUp).flatMap(i =>
            scala.jdk.CollectionConverters.EnumerationHasAsScala(i.getInetAddresses).asScala.toVector
          ).collect { case a: java.net.Inet4Address if !a.isLoopbackAddress => a.getHostAddress }
      def curl(host: String): String = s"curl -s -m 5 --noproxy '*' http://$host:$port/ 2>&1"
      // An address that the host itself cannot reach, for example on a down VPN, gives no control, so it is skipped.
      val targets = (Vector("127.0.0.1", "localhost") ++ addresses)
        .filter(host => inOpenMode(curl(host), sandboxed = false).contains("FAKE-OPEN-SERVER"))
      assert(targets.contains("127.0.0.1"), s"no control: $targets")
      targets.foreach { host =>
        val output = inOpenMode(curl(host))
        assert(!output.contains("FAKE-OPEN-SERVER"), s"$host: $output")
      }
    finally server.stop(0)
  }

  test("Seatbelt: in the Open mode, a command resolves a name and reaches a host of the internet") {
    // It needs the internet, so it skips when the same command fails with no sandbox.
    assume(Seatbelt.works(), "Seatbelt does not work on this host")
    val curl    = "curl -sS -m 15 -o /dev/null -w 'STATUS %{http_code}' https://example.com/ 2>&1"
    val control = inOpenMode(curl, sandboxed = false)
    assume(control.matches("STATUS [1-5][0-9][0-9]"), s"no internet on this host: $control")
    val output = inOpenMode(curl)
    assert(output.matches("STATUS [1-5][0-9][0-9]"), output)
  }
