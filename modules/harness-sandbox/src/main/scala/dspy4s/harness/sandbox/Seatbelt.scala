package dspy4s.harness.sandbox

import java.nio.file.Path

/** The backend for macOS: `/usr/bin/sandbox-exec` with a profile in SBPL (CODE_HARNESS.md, F8).
  *
  * The profile denies by default, as the profile of Codex does. A child can start programs, read files and look only at
  * the processes of its own sandbox. It cannot reach launchd and the other services of the system, so it cannot start a
  * process outside the sandbox. It can make and reach a UNIX socket only in the temporary folder of the session, so it
  * cannot reach a socket of the host. Apple marks `sandbox-exec` as deprecated, but Codex and deepseek-harness use it.
  */
object Seatbelt extends Backend:
  val name    = "seatbelt"
  val program = "/usr/bin/sandbox-exec"

  /** Seatbelt closes a name in each folder with a rule on the path (`nameRule`), so a command needs no walk. */
  override def closesNames: Boolean = true

  /** Seatbelt limits a UNIX socket to a folder with a rule on the path of the socket, so a command can make and reach a
    * socket in the temporary folder of the session (`Profile.sockets`). A probe on macOS (2026-12-01) showed that the
    * rule reads the real path: a symbolic link in the folder to a socket of the host stays closed.
    */
  override def socketsInTemp: Boolean = true

  /** Seatbelt gives the network of a profile: the port of the proxy, or the direct network (`Net.Internet`). */
  override def givesNetwork: Boolean = true

  def works(): Boolean = Host.os.contains("mac") && Host.isExecutable(program) && Host.probe(this)

  def wrap(profile: Profile, cwd: Path, argv: Vector[String], proxyPort: Option[Int]): Vector[String] =
    require(profile.canRun, "the profile allows no child process")
    Vector(program, "-p", policy(profile, proxyPort)) ++ argv

  /** The SBPL text of `profile`. A later rule wins over an earlier one, so the denials come after the permissions. A
    * profile with no child process denies each operation, also the start of the command.
    *
    * Each root of `Profile.sockets` gets two rules: a command can bind and listen on a UNIX socket in it, and connect
    * to one. A probe on macOS (2026-12-01) showed that a socket of the host and a TCP bind stay closed. A bind makes a
    * file, so the denials of the files also stop a bind in a control path or a hidden path. A connection reads and
    * writes no file, so a hidden path or a secret name in a root of the sockets gets its own denial of a connection.
    *
    * `Net.Internet` (choice 23) gets three rules: a connection to each host and port, the UNIX socket of mDNSResponder
    * for DNS, and then a denial of `localhost`. A probe on macOS (2026-12-10) showed that this denial also covers the
    * address of this computer on the local network, so a server that listens on `0.0.0.0` stays closed. The probe also
    * showed that curl, git over HTTPS and the HTTP client of the JDK work with these rules, and that the lookup of
    * `com.apple.dnssd.service` does not give DNS.
    */
  def policy(profile: Profile, proxyPort: Option[Int]): String =
    if !profile.canRun then "(version 1)\n(deny default)\n"
    else
      val network = profile.net match
        case Net.Closed   => Vector.empty
        case Net.Proxy(_) =>
          proxyPort.toVector.map(port => s"""(allow network-outbound (remote ip "localhost:$port"))""")
        case Net.Internet => Vector(
            """(allow network-outbound (remote ip "*:*"))""",
            s"""(allow network-outbound (remote unix-socket (path-literal "$DnsSocket")))""",
            """(deny network-outbound (remote ip "localhost:*"))"""
          )
      val sockets = profile.sockets.flatMap { root =>
        Vector(
          s"(allow network-bind network-inbound (local unix-socket ${subpath(root)}))",
          s"(allow network-outbound (remote unix-socket ${subpath(root)}))"
        )
      }
      val closedSockets =
        if profile.sockets.isEmpty then Vector.empty
        else
          val inRoots = profile.hidden.filter(p => profile.sockets.exists(r => p.startsWith(r) || r.startsWith(p)))
          (inRoots.map(subpath) ++ profile.hiddenNames.toVector.sorted.map(nameRule))
            .map(filter => s"(deny network-outbound $filter)")
      (base ++
        Vector(
          "(allow file-read*)",
          s"(allow file-write* ${(profile.writable.map(subpath) ++ devices).mkString(" ")})"
        ) ++
        sockets ++
        profile.controls.map(part => s"(deny file-write* ${rule(part.shape)})") ++
        profile.hidden.map(p => s"(deny file-read* file-write* ${subpath(p)})") ++
        profile.hiddenNames.toVector.sorted.map(name => s"(deny file-read* file-write* ${nameRule(name)})") ++
        closedSockets ++
        network).mkString("", "\n", "\n")

  /** The UNIX socket of mDNSResponder, which answers the DNS lookups of a program on macOS. */
  val DnsSocket: String = "/private/var/run/mDNSResponder"

  /** The start of each profile: what common programs need. `sh`, `git`, `python3` and `java` run with these rules. */
  private val base = Vector(
    "(version 1)",
    "(deny default)",
    "(allow process-exec)",
    "(allow process-fork)",
    "(allow signal (target same-sandbox))",
    "(allow process-info* (target same-sandbox))",
    "(allow sysctl-read)",
    "(allow user-preference-read)",
    "(allow ipc-posix-sem)",
    "(allow pseudo-tty)",
    "(allow file-ioctl)",
    """(allow mach-lookup (global-name "com.apple.system.opendirectoryd.libinfo"))"""
  )

  /** The devices that a command writes to: the null device, the terminal and the standard streams. */
  private val devices = Vector(
    """(literal "/dev/null")""",
    """(literal "/dev/zero")""",
    """(literal "/dev/tty")""",
    "(regex #\"^/dev/ttys[0-9]+$\")",
    "(regex #\"^/dev/fd/[0-9]+$\")"
  )

  private def subpath(path: Path): String = s"""(subpath "${literal(path.toString)}")"""

  /** The filter of the paths of a control path (5.4, choice 19). A rule on names puts the path in a `subpath` and the
    * names in a regex, so the regex holds no path of the host. A probe on macOS (2026-11-13) showed that `require-all`
    * and `require-not` work, that a `literal` on `.git` stops its removal and its move and not a write in it, and that
    * a rename onto `.git/config` fails.
    */
  private def rule(shape: ControlPath.Shape): String =
    shape match
      case ControlPath.Shape.Under(path)                 => subpath(path)
      case ControlPath.Shape.Exactly(path)               => s"""(literal "${literal(path.toString)}")"""
      case ControlPath.Shape.Named(under, names, except) =>
        val parts = names.toVector.sorted.map(quoted).mkString("|")
        val not   = except.map(path => s" (require-not ${subpath(path)})").getOrElse("")
        s"""(require-all ${subpath(under)}$not (regex #"/($parts)(/|$$)"))"""

  /** The rule of the secret name `name` (5.4): each path with a part that is `name`, or `name` and a dot, at each
    * depth, as `Layout.isSecretName` reads a part. So it closes a file and a folder with that name, and each file in
    * such a folder. A probe on macOS (2026-11-12) showed that it also stops a read through a symbolic link, a hard
    * link, a move and a new file with that name, and that `.envrc` and `notes.env.txt` stay open. A name holds no quote
    * and no control character, because the harness gives the names.
    */
  private def nameRule(name: String): String = s"""(regex #"/${quoted(name)}(\\.[^/]*)?(/|$$)")"""

  /** A name in a regex, with each special character escaped. The harness gives the names, so a name holds no quote, no
    * slash and no control character.
    */
  private def quoted(name: String): String =
    require(name.nonEmpty && !name.exists(c => c == '"' || c == '/' || c.isControl), s"not a name for a rule: $name")
    name.flatMap(c => if "\\^$.|?*+()[]{}".contains(c) then s"\\$c" else c.toString)

  /** The text of an SBPL string, which reads escapes as Scheme does. A command can make a file with a secret name, and
    * the policy of the next command names it, so each path must fit. A probe on macOS showed that the escapes of a
    * quote, a backslash, a newline and a return work, and that the other control characters work as they are.
    */
  private def literal(text: String): String =
    text.flatMap {
      case '"'  => "\\\""
      case '\\' => "\\\\"
      case '\n' => "\\n"
      case '\r' => "\\r"
      case c    => c.toString
    }
