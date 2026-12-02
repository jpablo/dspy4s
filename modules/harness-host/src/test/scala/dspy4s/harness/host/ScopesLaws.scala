package dspy4s.harness.host

import dspy4s.harness.{PolicyReply, Secrets, Support}
import dspy4s.harness.Support.answer
import dspy4s.harness.guest.Scope
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*
import dspy4s.harness.host.HostSupport.*

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.attribute.{FileTime, PosixFilePermissions}
import java.time.Instant
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Try

/** The laws of the handler of the scopes and of the release of a session (CODE_HARNESS.md, 7.9; CODE_HARNESS_DESIGN.md,
  * 8.7). They run the git of this machine in a new folder.
  */
class ScopesLaws extends munit.FunSuite:

  private val scopes = GitScopes()

  /** The output of `git args` in `dir`, or an error with the output. */
  private def git(dir: Path, args: String*): Either[String, String] =
    val process = ProcessBuilder(("git" +: "-C" +: dir.toString +: args)*).redirectErrorStream(true).start()
    val output  = String(process.getInputStream.readAllBytes(), UTF_8).trim
    if process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0 then Right(output) else Left(output)

  private def gitOk(dir: Path, args: String*): String =
    git(dir, args*).fold(e => fail(s"git ${args.mkString(" ")}: $e"), identity)

  private def gitWorks: Boolean = Try(ProcessBuilder("git", "--version").start().waitFor() == 0).getOrElse(false)

  /** A new repository at `root/repo` with one commit on `main`. */
  private def repo(root: Path): Path =
    assume(gitWorks, "git does not run on this host")
    val dir = Files.createDirectories(root.resolve("repo"))
    gitOk(dir, "init", "-q", "-b", "main"): Unit
    gitOk(dir, "config", "user.email", "fake@example.test"): Unit
    gitOk(dir, "config", "user.name", "Fake Person"): Unit
    Files.writeString(dir.resolve("a.txt"), "a\n")
    gitOk(dir, "add", "a.txt"): Unit
    gitOk(dir, "commit", "-q", "-m", "first"): Unit
    dir

  private def worktree(root: Path, repo: Path, branch: String = "feature"): Scope.Worktree =
    Scope.Worktree(root.resolve("wt").toString, branch, repo.toString, "main")

  /** A commit of the file `name` in the folder `dir`. */
  private def commitIn(dir: Path, name: String): String =
    Files.writeString(dir.resolve(name), s"$name\n")
    gitOk(dir, "add", name): Unit
    gitOk(dir, "-c", "user.email=fake@example.test", "-c", "user.name=Fake", "commit", "-q", "-m", name): Unit
    gitOk(dir, "rev-parse", "HEAD")

  /** A repository at `root/repo` whose `git status` is slow, and the file `root/filter.pid`. The status runs the clean
    * filter of `a.txt`, because the file has a new time and the same size. The filter writes its process id to the file
    * and then sleeps for 337 seconds.
    */
  private def slowRepo(root: Path): (Path, Path) =
    val r      = repo(root)
    val marker = root.resolve("filter.pid")
    Files.writeString(r.resolve(".gitattributes"), "a.txt filter=slow\n")
    gitOk(r, "add", ".gitattributes"): Unit
    gitOk(r, "commit", "-q", "-m", "attributes"): Unit
    val script = Files.writeString(
      root.resolve("slow.sh"),
      s"#!/bin/sh\necho $$$$ > '$marker.part'\nmv '$marker.part' '$marker'\nexec sleep 337\n"
    )
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x")): Unit
    gitOk(r, "config", "filter.slow.clean", script.toString): Unit
    Files.setLastModifiedTime(r.resolve("a.txt"), FileTime.from(Instant.now().plusSeconds(3600))): Unit
    (r, marker)

  /** The filter of `slowRepo` that runs, and its parents up to the process of the laws: the git command and the filter.
    * Empty when the filter does not start in 20 seconds, or when the chain does not reach the process of the laws.
    */
  private def filterChain(marker: Path): Vector[ProcessHandle] =
    if !eventually(20)(Files.exists(marker)) then Vector.empty
    else
      val self  = ProcessHandle.current().pid()
      val start = ProcessHandle.of(Files.readString(marker).trim.toLong).toScala
      val chain =
        Iterator.iterate(start)(_.flatMap(_.parent().toScala)).takeWhile(_.isDefined).flatten.take(10).toVector
      val mine = chain.takeWhile(_.pid() != self)
      if mine.size < chain.size then mine else Vector.empty

  // ── The handler of the scopes ──

  test("Scopes: make of a Worktree adds it with a new branch from the base, and a folder that exists gives an error") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      assertEquals(scopes.make(scope), Right(()))
      assertEquals(gitOk(Path.of(scope.path), "branch", "--show-current"), "feature")
      assertEquals(gitOk(Path.of(scope.path), "rev-parse", "HEAD"), gitOk(r, "rev-parse", "main"))
      assert(scopes.make(scope).isLeft)
    }
  }

  // ── The clone of a Worktree scope (5.4, choice 19) ──

  test("Scopes: make of a Worktree clones the repository with shared objects, and the repository gets the branch") {
    // A linked worktree keeps its index, its objects and its branch outside the scope, so a session cannot commit.
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      val wt = Path.of(scope.path)
      assert(Files.isDirectory(wt.resolve(".git")), "the clone has its own .git in the scope")
      assert(!gitOk(r, "worktree", "list", "--porcelain").contains(wt.toString), "the scope is a linked worktree")
      val alternates = Files.readString(wt.resolve(".git/objects/info/alternates")).trim
      assertEquals(Path.of(alternates).toRealPath(), r.resolve(".git/objects").toRealPath())
      assertEquals(gitOk(r, "rev-parse", "refs/heads/feature"), gitOk(r, "rev-parse", "main"))
    }
  }

  test("Scopes: publish moves the branch of the repository to the tip of the clone, also after a rewrite") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      val wt = Path.of(scope.path)
      assertEquals(scopes.publish(scope), Right(false), "nothing moved")
      val first = commitIn(wt, "b.txt")
      assertEquals(scopes.publish(scope), Right(true))
      assertEquals(gitOk(r, "rev-parse", "refs/heads/feature"), first)
      // A rewrite is not a fast-forward, and the compare-and-swap still takes it.
      gitOk(
        wt,
        "-c",
        "user.email=fake@example.test",
        "-c",
        "user.name=Fake",
        "commit",
        "-q",
        "--amend",
        "-m",
        "new"
      ): Unit
      val rewritten = gitOk(wt, "rev-parse", "HEAD")
      assertEquals(scopes.publish(scope), Right(true))
      assertEquals(gitOk(r, "rev-parse", "refs/heads/feature"), rewritten)
      assertEquals(scopes.publish(Scope.Directory(r.toString)), Right(false), "only a Worktree publishes")
    }
  }

  test("Scopes: publish leaves a branch that the person moved or checked out, and gives the reason") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      val theirs = commitIn(r, "theirs.txt")
      gitOk(r, "update-ref", "refs/heads/feature", theirs): Unit
      commitIn(Path.of(scope.path), "b.txt"): Unit
      assert(scopes.publish(scope).left.exists(_.contains("feature")), "a moved branch")
      assertEquals(gitOk(r, "rev-parse", "refs/heads/feature"), theirs)
      // A move of a branch that is checked out would change the files of the person.
      val other: Scope.Worktree = Scope.Worktree(root.resolve("wt2").toString, "f2", r.toString, "main")
      scopes.make(other).left.foreach(fail(_))
      gitOk(r, "switch", "-q", "f2"): Unit
      val before = gitOk(r, "rev-parse", "refs/heads/f2")
      commitIn(Path.of(other.path), "c.txt"): Unit
      assert(scopes.publish(other).isLeft, "a branch that is checked out")
      assertEquals(gitOk(r, "rev-parse", "refs/heads/f2"), before)
      assertEquals(gitOk(r, "status", "--porcelain"), "")
    }
  }

  test("Scopes: a hook of the repository runs neither on make nor on publish") {
    withRoot { root =>
      val r      = repo(root)
      val marker = root.resolve("pwned")
      val script = Files.writeString(root.resolve("hook.sh"), s"#!/bin/sh\ntouch $marker\n")
      Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x")): Unit
      Vector("pre-receive", "update", "post-receive", "post-update", "reference-transaction", "post-checkout")
        .foreach(hook => Files.copy(script, r.resolve(s".git/hooks/$hook")))
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      commitIn(Path.of(scope.path), "b.txt"): Unit
      assertEquals(scopes.publish(scope), Right(true))
      assert(!Files.exists(marker), "a hook ran")
    }
  }

  test("Scopes: release of RemoveWorktree keeps a clone whose commits are not in the repository, also when confirmed") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      val theirs = commitIn(r, "theirs.txt")
      gitOk(r, "update-ref", "refs/heads/feature", theirs): Unit
      val wt   = Path.of(scope.path)
      val mine = commitIn(wt, "b.txt")
      scopes.release(ReleaseItem.RemoveWorktree(r.toString, scope.path), confirmed = true) match
        case ReleaseResult.Failed(_) => ()
        case other                   => fail(other.toString)
      assertEquals(gitOk(wt, "rev-parse", "HEAD"), mine)
      // Another branch of the clone counts too, also when the publish of the scope branch works.
      gitOk(r, "update-ref", "refs/heads/feature", gitOk(wt, "rev-parse", "HEAD~1")): Unit
      gitOk(wt, "branch", "-q", "side", "HEAD"): Unit
      gitOk(wt, "reset", "-q", "--hard", "HEAD~1"): Unit
      scopes.release(ReleaseItem.RemoveWorktree(r.toString, scope.path), confirmed = true) match
        case ReleaseResult.Failed(error) => assert(error.contains(mine), error)
        case other                       => fail(other.toString)
    }
  }

  test("Scopes: release of RemoveWorktree removes a clone whose branch the person merged and then removed") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      commitIn(Path.of(scope.path), "b.txt"): Unit
      assertEquals(scopes.publish(scope), Right(true))
      gitOk(r, "merge", "-q", "--ff-only", "feature"): Unit
      gitOk(r, "branch", "-q", "-d", "feature"): Unit
      assertEquals(
        scopes.release(ReleaseItem.RemoveWorktree(r.toString, scope.path), confirmed = false),
        ReleaseResult.Done
      )
      assert(!Files.exists(Path.of(scope.path)))
    }
  }

  test("Scopes: make of a Scratch makes a new folder, and each other scope or a folder that exists gives an error") {
    withRoot { root =>
      assertEquals(scopes.make(Scope.Scratch(root.resolve("scratch/s1").toString)), Right(()))
      assert(Files.isDirectory(root.resolve("scratch/s1")))
      assert(scopes.make(Scope.Scratch(root.resolve("scratch/s1").toString)).isLeft)
      assert(scopes.make(Scope.Directory(root.toString)).isLeft)
      assert(scopes.make(Scope.Home(root.toString)).isLeft)
      assert(scopes.make(Scope.Fork(root.resolve("fork").toString, root.toString)).isLeft)
    }
  }

  test("Scopes: a branch or a base that starts with - or is not a ref of git gives an error, and runs nothing") {
    withRoot { root =>
      val r = repo(root)
      Vector(
        worktree(root, r, branch = "-x"),
        worktree(root, r, branch = "a..b"),
        Scope.Worktree(root.resolve("wt").toString, "feature", r.toString, "--upload-pack=touch /tmp/fake-pwned")
      ).foreach(scope => assert(scopes.make(scope).isLeft, scope.toString))
      assert(!Files.exists(root.resolve("wt")))
    }
  }

  test("Scopes: a hook or an fsmonitor that a session planted in a repository runs neither on make nor on snapshot") {
    withRoot { root =>
      val r      = repo(root)
      val marker = root.resolve("pwned")
      val script = Files.writeString(root.resolve("hook.sh"), s"#!/bin/sh\ntouch $marker\n")
      Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x")): Unit
      Files.copy(script, r.resolve(".git/hooks/post-checkout")): Unit
      gitOk(r, "config", "core.fsmonitor", script.toString): Unit
      scopes.make(worktree(root, r)).left.foreach(fail(_))
      scopes.snapshot(Scope.Directory(r.toString)): Unit
      scopes.stateOf(worktree(root, r)): Unit
      assert(!Files.exists(marker), "a planted script ran")
    }
  }

  test(
    "Scopes: snapshot gives the head and the clean flag, an ignored file counts as a change, and no git gives none"
  ) {
    withRoot { root =>
      val r = repo(root)
      assertEquals(
        scopes.snapshot(Scope.Directory(r.toString)),
        Some(ScopeSnapshot(gitOk(r, "rev-parse", "HEAD"), true))
      )
      Files.writeString(r.resolve(".gitignore"), "*.env\n")
      gitOk(r, "add", ".gitignore"): Unit
      gitOk(r, "commit", "-q", "-m", "ignore"): Unit
      assertEquals(scopes.snapshot(Scope.Directory(r.toString)).map(_.clean), Some(true))
      Files.writeString(r.resolve("secret.env"), "FAKE=1\n")
      assertEquals(scopes.snapshot(Scope.Directory(r.toString)).map(_.clean), Some(false))
      val plain = Files.createDirectories(root.resolve("plain"))
      assertEquals(scopes.snapshot(Scope.Directory(plain.toString)), None)
    }
  }

  test("Scopes: an interrupt during a slow git command stops git and its filter, gives none, and keeps the interrupt") {
    withRoot { root =>
      val (r, marker) = slowRepo(root)
      // The time limit is longer than the law, so only the interrupt can stop the command.
      val patient        = GitScopes(timeout = 2.minutes)
      val (thread, done) = onThread("scopes-law-snapshot") {
        (patient.snapshot(Scope.Directory(r.toString)), Thread.currentThread().isInterrupted)
      }
      val chain = filterChain(marker)
      try
        assert(chain.nonEmpty, "the filter of git did not start")
        thread.interrupt()
        assertEquals(done.get(20, TimeUnit.SECONDS), Right((None, true)))
        assert(eventually()(chain.forall(!_.isAlive)), s"these processes still run: ${chain.filter(_.isAlive)}")
      finally chain.foreach(_.destroyForcibly(): Unit)
    }
  }

  test("Scopes: a thread with an interrupt gets no snapshot, and it keeps the interrupt") {
    withRoot { root =>
      val (r, _)    = slowRepo(root)
      val (_, done) = onThread("scopes-law-interrupted") {
        Thread.currentThread().interrupt()
        (scopes.snapshot(Scope.Directory(r.toString)), Thread.currentThread().isInterrupted)
      }
      assertEquals(done.get(20, TimeUnit.SECONDS), Right((None, true)))
    }
  }

  test("Scopes: a slow git command stops with its filter at the time limit, and the snapshot gives none") {
    withRoot { root =>
      val (r, marker) = slowRepo(root)
      val limited     = GitScopes(timeout = 5.seconds)
      val (_, done)   = onThread("scopes-law-limit")(limited.snapshot(Scope.Directory(r.toString)))
      val chain       = filterChain(marker)
      try
        assert(chain.nonEmpty, "the filter of git did not start")
        assertEquals(done.get(20, TimeUnit.SECONDS), Right(None))
        assert(eventually()(chain.forall(!_.isAlive)), s"these processes still run: ${chain.filter(_.isAlive)}")
      finally chain.foreach(_.destroyForcibly(): Unit)
    }
  }

  test("Scopes: stateOf of a Worktree gives the head, the tip of its branch, and whether the tip is in the base") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      assertEquals(scopes.stateOf(scope).merged, true)
      val wt   = Path.of(scope.path)
      val head = commitIn(wt, "b.txt")
      val s    = scopes.stateOf(scope)
      assertEquals((s.merged, s.clean, s.head, s.tip), (false, true, Some(head), Some(head)))
      assertEquals((s.owned, s.shared), (false, false))
      gitOk(wt, "checkout", "-q", "--detach", "HEAD~1"): Unit
      assertEquals(scopes.stateOf(scope).tip, Some(head))
    }
  }

  test(
    "Scopes: release of RemoveWorktree, KeepRef and DeleteBranch changes the repository, and the ref keeps the tip"
  ) {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      val tip = commitIn(Path.of(scope.path), "b.txt")
      assertEquals(
        scopes.release(ReleaseItem.RemoveWorktree(r.toString, scope.path), confirmed = false),
        ReleaseResult.Done
      )
      assert(!Files.exists(Path.of(scope.path)))
      assertEquals(
        scopes.release(ReleaseItem.KeepRef(r.toString, "refs/archive/s1", "feature", tip), confirmed = false),
        ReleaseResult.Done
      )
      assertEquals(
        scopes.release(ReleaseItem.DeleteBranch(r.toString, "feature", tip), confirmed = false),
        ReleaseResult.Done
      )
      assert(git(r, "rev-parse", "--verify", "refs/heads/feature").isLeft)
      assertEquals(gitOk(r, "rev-parse", "refs/archive/s1"), tip)
    }
  }

  test("Scopes: only a confirmed step removes a worktree with changes, and a branch that moved stays") {
    withRoot { root =>
      val r     = repo(root)
      val scope = worktree(root, r)
      scopes.make(scope).left.foreach(fail(_))
      val wt  = Path.of(scope.path)
      val old = gitOk(wt, "rev-parse", "HEAD")
      Files.writeString(wt.resolve("draft.txt"), "a change\n")
      val remove = ReleaseItem.RemoveWorktree(r.toString, scope.path)
      scopes.release(remove, confirmed = false) match
        case ReleaseResult.Failed(_) => ()
        case other                   => fail(other.toString)
      assert(Files.exists(wt.resolve("draft.txt")))
      // The branch moves after the plan: a delete with the old commit leaves it.
      val moved = commitIn(wt, "c.txt")
      assertEquals(scopes.release(remove, confirmed = true), ReleaseResult.Done)
      scopes.release(ReleaseItem.DeleteBranch(r.toString, "feature", old), confirmed = true) match
        case ReleaseResult.Failed(_) => ()
        case other                   => fail(other.toString)
      assertEquals(gitOk(r, "rev-parse", "refs/heads/feature"), moved)
    }
  }

  test("Scopes: release of ArchiveDirectory moves the folder, and a step that fails gives Failed and does not throw") {
    withRoot { root =>
      val from = Files.createDirectories(root.resolve("scratch/s1"))
      Files.writeString(from.resolve("note.txt"), "kept")
      val to = root.resolve("archive/s1")
      assertEquals(
        scopes.release(ReleaseItem.ArchiveDirectory(from.toString, to.toString), confirmed = false),
        ReleaseResult.Done
      )
      assert(!Files.exists(from) && Files.readString(to.resolve("note.txt")) == "kept")
      scopes.release(
        ReleaseItem.DeleteBranch(root.resolve("no-repo").toString, "feature", "a1"),
        confirmed = true
      ) match
        case ReleaseResult.Failed(_) => ()
        case other                   => fail(other.toString)
      assertEquals(scopes.release(ReleaseItem.Keep("x", "a reason"), confirmed = false), ReleaseResult.Done)
    }
  }

  // ── The scopes of a host ──

  /** A host at `root/host` whose folder for work is `root/work`, with sessions that reply `done`. */
  private def withScriptHost[A](root: Path)(body: (LocalHost, Path) => A): A =
    val work    = root.resolve("work")
    val runtime = ScriptRuntime(_ => Support.Script(Vector.fill(4)(answer("done"))))
    val host    = LocalHost.startWith(root.resolve("host"), _ => runtime, Secrets.none, work = Some(work))
      .fold(e => fail(e.toString), identity)
    try body(host, work)
    finally host.close()

  test("Host scopes: make of an empty Scratch or Worktree makes <work>/<id>, and the rules of start refuse the rest") {
    withRoot { root =>
      val r = repo(root)
      withScriptHost(root) { (host, work) =>
        assertEquals(host.make(Scope.Scratch(""), id(5)), Right(Scope.Scratch(work.resolve(id(5).value).toString)))
        assert(Files.isDirectory(work.resolve(id(5).value)))
        val made = host.make(Scope.Worktree("", "feature", r.toString, "main"), id(6))
        assertEquals(made, Right(Scope.Worktree(work.resolve(id(6).value).toString, "feature", r.toString, "main")))
        assertEquals(gitOk(work.resolve(id(6).value), "branch", "--show-current"), "feature")
        assertEquals(host.make(Scope.Directory(root.toString), id(7)), Right(Scope.Directory(root.toString)))
        Vector(
          Scope.Scratch(root.resolve("mine").toString),
          Scope.Worktree(root.resolve("mine").toString, "f2", r.toString, "main"),
          Scope.Worktree("", "main", r.toString, "main"),
          Scope.Home(root.toString),
          Scope.Fork(root.resolve("fork").toString, root.toString),
          Scope.Directory("relative/folder"),
          Scope.Directory(root.resolve("missing").toString)
        ).foreach(scope => assert(host.make(scope, id(8)).isLeft, scope.toString))
      }
    }
  }

  test("Host scopes: make refuses a worktree of a repository inside the scope of a session that has not ended") {
    withRoot { root =>
      val r = repo(root)
      withScriptHost(root) { (host, _) =>
        opened(host, id(1), Some(config().copy(scope = Scope.Directory(root.toString)))): Unit
        assert(host.make(Scope.Worktree("", "feature", r.toString, "main"), id(2)).isLeft)
      }
    }
  }

  // In a live run of 2026-11-16, three idle work sessions of the person from earlier runs of the client blocked a
  // worktree of their repository, and one of them could not even open to be closed. The clone copies no configuration
  // of the repository (choice 19), so only a session that is open in this host now still blocks a worktree.
  test("Host scopes: a session of the repository that is not open in this host does not block a worktree") {
    withRoot { root =>
      val r = repo(root)
      withScriptHost(root) { (host, _) =>
        opened(host, id(1), Some(config().copy(scope = Scope.Directory(root.toString)))): Unit
      }
      withScriptHost(root) { (host, work) =>
        assert(host.list.exists(_.session == id(1)), host.list.toString)
        val made = host.make(Scope.Worktree("", "feature", r.toString, "main"), id(2))
        assertEquals(made, Right(Scope.Worktree(work.resolve(id(2).value).toString, "feature", r.toString, "main")))
      }
    }
  }

  test("Host scopes: after a turn in a git folder, the journal has ScopeRecorded and the row of list has the head") {
    withRoot { root =>
      val r = repo(root)
      withScriptHost(root) { (host, _) =>
        val handle = opened(host, id(1), Some(config().copy(scope = Scope.Directory(r.toString))))
        handle.send(message("m1")).left.foreach(e => fail(e.toString))
        val head = gitOk(r, "rev-parse", "HEAD")
        assert(eventually()(entries(handle).contains(Entry.ScopeRecorded(head, true))), entries(handle).toString)
        assert(
          eventually()(host.list.find(_.session == id(1)).exists(_.ledger.head.contains(head))),
          host.list.toString
        )
      }
    }
  }

  test("Host scopes: after a turn in a worktree, the branch of the repository has the commits of the clone") {
    withWorktreeSession { (_, handle, scope, r) =>
      val tip = commitIn(Path.of(scope.path), "b.txt")
      handle.send(message("m1")).left.foreach(e => fail(e.toString))
      assert(eventually()(git(r, "rev-parse", "refs/heads/feature").contains(tip)), git(r, "rev-parse", "feature"))
    }
  }

  test("Host scopes: a branch that the person moved gives one message to the model, not one after each turn") {
    withWorktreeSession { (_, handle, scope, r) =>
      val theirs = commitIn(r, "theirs.txt")
      gitOk(r, "update-ref", "refs/heads/feature", theirs): Unit
      commitIn(Path.of(scope.path), "b.txt"): Unit
      def notes = entries(handle).collect { case Entry.Input(_, text, _, _) if text.contains("did not update") => text }
      handle.send(message("m1")).left.foreach(e => fail(e.toString))
      // The message starts a turn, and the end of that turn finds the same branch.
      assert(eventually(30)(notes.size == 1 && outcomes(handle).size >= 2), entries(handle).toString)
      assert(notes.head.contains(scope.path) && notes.head.contains("feature"), notes.head)
      Thread.sleep(1000)
      assertEquals(notes.size, 1, entries(handle).toString)
      assertEquals(gitOk(r, "rev-parse", "refs/heads/feature"), theirs)
    }
  }

  test(
    "Host scopes: the close of a host during a slow snapshot stops git, and the thread of the snapshots throws nothing"
  ) {
    withRoot { root =>
      val (r, marker) = slowRepo(root)
      val thrown      = ConcurrentLinkedQueue[String]()
      val before      = Thread.getDefaultUncaughtExceptionHandler
      // The thread of the snapshots has no handler of its own, so a throw there comes to this handler and not to the
      // standard error. The laws of the host run one at a time, so no other law sees this handler.
      Thread.setDefaultUncaughtExceptionHandler { (t, e) =>
        if t.getName.startsWith("harness-scope-") then thrown.add(s"${t.getName}: $e"): Unit
        else Option(before).fold(e.printStackTrace())(_.uncaughtException(t, e))
      }
      try withScriptHost(root) { (host, _) =>
          val handle = opened(host, id(1), Some(config().copy(scope = Scope.Directory(r.toString))))
          handle.send(message("m1")).left.foreach(e => fail(e.toString))
          val chain = filterChain(marker)
          try
            assert(chain.nonEmpty, "the filter of git did not start")
            host.close()
            val stopped = eventually()(chain.forall(!_.isAlive))
            assertEquals((stopped, thrown.asScala.toVector), (true, Vector.empty[String]))
          finally chain.foreach(_.destroyForcibly(): Unit)
        }
      finally Thread.setDefaultUncaughtExceptionHandler(before)
    }
  }

  // ── The release of a session in a host ──

  /** A host with a session in a worktree that the host made, the scope, and the repository. */
  private def withWorktreeSession(check: (LocalHost, SessionHandle, Scope.Worktree, Path) => Unit): Unit =
    withRoot { root =>
      val r = repo(root)
      withScriptHost(root) { (host, _) =>
        val scope = host.make(Scope.Worktree("", "feature", r.toString, "main"), id(1)) match
          case Right(made: Scope.Worktree) => made
          case other                       => fail(other.toString)
        check(host, opened(host, id(1), Some(config().copy(scope = scope))), scope, r)
      }
    }

  private def isReleasing(entry: Entry): Boolean =
    entry match
      case Entry.Releasing(_) => true
      case _                  => false

  test("Host release: Releasing first, then one Released for each step and Ended, and the row holds the steps") {
    withWorktreeSession { (host, handle, scope, _) =>
      val (state, plan) = host.planOf(id(1), SessionOutcome.Merged).fold(e => fail(e.toString), identity)
      assertEquals((state.merged, state.owned, state.shared), (true, true, false))
      assertEquals(
        plan,
        Vector(
          ReleaseItem.RemoveWorktree(scope.repo, scope.path),
          ReleaseItem.DeleteBranch(scope.repo, scope.branch, state.tip.getOrElse(fail("no tip")))
        )
      )
      val steps =
        host.release(id(1), SessionOutcome.Merged, "fake merge", _ => false).fold(e => fail(e.toString), identity)
      assertEquals(steps.map(_.item), plan)
      assert(steps.forall(_.result == ReleaseResult.Done), steps.toString)
      val tail = entries(handle).dropWhile(e => !isReleasing(e))
      assertEquals(tail.headOption, Some(Entry.Releasing(plan)))
      assertEquals(tail.collect { case Entry.Released(step) => step }, steps)
      assertEquals(tail.lastOption, Some(Entry.Ended(SessionOutcome.Merged, "fake merge")))
      assert(!Files.exists(Path.of(scope.path)))
      assert(eventually()(host.list.find(_.session == id(1)).exists(_.ledger.released == steps)), host.list.toString)
    }
  }

  // In a live run of 2026-11-16, /reopen of an abandoned Scratch session opened it on its old folder, which the release
  // had moved to the archive. The first command failed, a write made a new empty folder, and the archived files stayed
  // apart.
  test("Host release: a reopen of a Scratch session whose release archived its folder brings the folder back") {
    withRoot { root =>
      withScriptHost(root) { (host, _) =>
        val scope = host.make(Scope.Scratch(""), id(1)) match
          case Right(made: Scope.Scratch) => made
          case other                      => fail(other.toString)
        Files.writeString(Path.of(scope.path).resolve("note.txt"), "kept")
        opened(host, id(1), Some(config().copy(scope = scope))): Unit
        host.release(id(1), SessionOutcome.Abandoned("fake"), "fake", _ => true).fold(
          e => fail(e.toString),
          identity
        ): Unit
        assert(!Files.exists(Path.of(scope.path)), "the release did not move the folder to the archive")
        opened(host, id(1), None): Unit
        assertEquals(Files.readString(Path.of(scope.path).resolve("note.txt")), "kept")
      }
    }
  }

  test("Host release: a folder that another open session uses is shared, so it stays") {
    withWorktreeSession { (host, _, scope, _) =>
      opened(host, id(2), Some(config().copy(scope = scope))): Unit
      val (state, plan) = host.planOf(id(1), SessionOutcome.Merged).fold(e => fail(e.toString), identity)
      assert(state.shared)
      assert(
        plan.forall {
          case ReleaseItem.Keep(_, _) => true
          case _                      => false
        },
        plan.toString
      )
    }
  }

  test("Host release: an irreversible item runs only when confirm gives true, else it gets Skipped") {
    withWorktreeSession { (host, _, scope, _) =>
      val delete              = ReleaseItem.DeleteBranch(scope.repo, scope.branch, "0000000")
      val remove              = ReleaseItem.RemoveWorktree(scope.repo, scope.path)
      val plans: ReleasePlans = (_, _, _, _) => Vector(remove, delete)
      Files.writeString(Path.of(scope.path).resolve("c.txt"), "a change\n")
      val asked = scala.collection.mutable.ArrayBuffer.empty[ReleaseItem]
      val steps = host
        .release(
          id(1),
          SessionOutcome.Abandoned("fake"),
          "fake",
          item =>
            asked += item; false
          ,
          plans
        )
        .fold(e => fail(e.toString), identity)
      // The worktree has a change, so its removal is irreversible. The branch is merged, so its delete is not.
      assertEquals(asked.toVector, Vector(remove))
      assert(
        steps.headOption.exists(_.result match
          case ReleaseResult.Skipped(_) => true;
          case _                        => false),
        steps.toString
      )
      assert(Files.exists(Path.of(scope.path).resolve("c.txt")))
    }
  }

  test("Host release: after a KeepRef that failed, the DeleteBranch of its branch is Skipped with no confirmation") {
    withWorktreeSession { (host, _, scope, _) =>
      val tip                 = commitIn(Path.of(scope.path), "b.txt")
      val remove              = ReleaseItem.RemoveWorktree(scope.repo, scope.path)
      val keep                = ReleaseItem.KeepRef(scope.repo, "refs/archive/not a ref", scope.branch, tip)
      val delete              = ReleaseItem.DeleteBranch(scope.repo, scope.branch, tip)
      val plans: ReleasePlans = (_, _, _, _) => Vector(remove, keep, delete)
      val steps               = host.release(id(1), SessionOutcome.Abandoned("fake"), "fake", _ => false, plans)
        .fold(e => fail(e.toString), identity)
      steps.map(_.result) match
        case Vector(ReleaseResult.Done, ReleaseResult.Failed(_), ReleaseResult.Skipped(_)) => ()
        case other                                                                         => fail(other.toString)
      assertEquals(gitOk(Path.of(scope.repo), "rev-parse", s"refs/heads/${scope.branch}"), tip)
    }
  }

  test("Host release: a release that a crash cut goes on with the rest of the plan of its Releasing") {
    withWorktreeSession { (host, handle, _, _) =>
      val (_, plan) = host.planOf(id(1), SessionOutcome.Merged).fold(e => fail(e.toString), identity)
      val first     = ReleaseStep(ReleaseItem.Keep("fake", "done before the crash"), ReleaseResult.Done)
      val cut       = ReleaseItem.Keep("fake", "done before the crash") +: plan
      val open      = folded(host.journalOf(id(1)).fold(e => fail(e), identity))
      host.runAs(id(1), commitOf(open, Entry.Releasing(cut), Entry.Released(first)), Source.Harness)
        .left.foreach(e => fail(e.toString))
      val steps = host.release(id(1), SessionOutcome.Merged, "after the crash", _ => false)
        .fold(e => fail(e.toString), identity)
      assertEquals(steps.map(_.item), plan)
      assertEquals(entries(handle).count(isReleasing), 1)
    }
  }

  test("Host release: the controller gives Refused, and a release during a turn gives TurnOpen and runs no step") {
    withRoot { root =>
      val r = repo(root)
      withScriptHost(root) { (host, _) =>
        opened(host, Controller.id, Some(config().copy(scope = Scope.Home(root.toString)))): Unit
        host.release(Controller.id, SessionOutcome.Parked, "fake", _ => true) match
          case Left(HostError.Refused(_)) => ()
          case other                      => fail(other.toString)
      }
      val hold    = CountDownLatch(1)
      val runtime = ScriptRuntime(_ =>
        Support.Script(
          Vector(Right(PolicyReply("", "", Some("work()"))), answer("done")),
          during = (_, _) => hold.await(30, TimeUnit.SECONDS): Unit
        )
      )
      withHost(root.resolve("host2"), runtime) { host =>
        val scope = worktree(root, r)
        scopes.make(scope).left.foreach(fail(_))
        val handle = opened(host, id(1), Some(config().copy(scope = scope)))
        handle.send(message("m1")).left.foreach(e => fail(e.toString))
        assert(eventually()(inCell(handle)))
        assertEquals(
          host.release(id(1), SessionOutcome.Merged, "fake", _ => true),
          Left(HostError.Rejected(Rejection.TurnOpen))
        )
        hold.countDown()
        assert(Files.exists(Path.of(scope.path)))
        assert(!entries(handle).exists(isReleasing))
      }
    }
  }
