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
