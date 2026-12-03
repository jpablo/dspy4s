"""Tests of the launcher scripts/dspy4s-harness: a compile in the checkout does not change a client that runs.

Run: python3 -m unittest discover -s scripts -p 'test_dspy4s_harness.py'
They need a JDK with `java` and `javac`, and no sbt.

The bug of 2026-12-03: the client ran from the class folders of the checkout. A compile in the checkout deleted
`NeedsApproval$.class` under a running client, and the next cell failed with a NoClassDefFoundError.

Each test makes a small checkout with a copy of the launcher and a fake `sbt`. The fake `sbt` compiles two Java
classes with `javac`, and it prints the class path as the last line, as `sbt export` does. The fake client prints
READY, and it loads the class `Late` only after it reads a line. So a test can change the class folder between the
start of the client and the first use of `Late`.

The fix: the launcher runs the client from a snapshot, a copy of the class folders of the checkout in
$XDG_CACHE_HOME/dspy4s-harness/<checkout key>/<build id>/. Later tests check the snapshot, its cleanup, and the
class path files that must build again.
"""

import os
import shutil
import subprocess
import tempfile
import time
import unittest
import zipfile
from pathlib import Path

LAUNCHER = Path(__file__).resolve().parent / "dspy4s-harness"

# The class path file of the launcher, relative to the checkout.
CLASSPATH_FILE = Path("modules") / "harness-cli" / "target" / "live-classpath.txt"

# A fake sbt that fails. A test puts it in place to show that a launch does not build.
NO_SBT = "#!/usr/bin/env bash\necho 'sbt ran again' >&2\nexit 1\n"

# The fake client. It loads `Late` only in `late()`, after it reads a line.
CLI = """
package dspy4s.harness.cli;

import java.io.BufferedReader;
import java.io.InputStreamReader;

public class Cli {
  public static void main(String[] args) throws Exception {
    System.out.println("READY");
    System.out.flush();
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
    while (in.readLine() != null) {
      System.out.println(late());
      System.out.flush();
    }
  }

  private static String late() {
    try {
      return "LATE " + Late.text();
    } catch (Throwable t) {
      return "FAILED " + t;
    }
  }
}
"""


def late(version: str) -> str:
    """The source of the class `Late` that gives `version`."""
    return f"""
package dspy4s.harness.cli;

public class Late {{
  public static String text() {{ return "{version}"; }}
}}
"""


# The fake sbt. The launcher runs it in the checkout as `sbt -batch "export harnessCli/Runtime/fullClasspath"`.
SBT = """#!/usr/bin/env bash
set -euo pipefail
echo "[info] compiling 2 Java sources to fake"
mkdir -p modules/fake/target/classes
javac -d modules/fake/target/classes modules/fake/src/*.java
echo "$PWD/modules/fake/target/classes"
"""


class Client:
    """A client that the launcher started, with its standard input and output."""

    def __init__(self, checkout: Path, env: dict[str, str]):
        self.process = subprocess.Popen(
            [str(checkout / "scripts" / "dspy4s-harness")],
            cwd=checkout,
            env=env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )

    def line(self) -> str:
        """The next line of the client. A client that ends first gives its standard error."""
        assert self.process.stdout is not None
        text = self.process.stdout.readline()
        if not text:
            assert self.process.stderr is not None
            raise AssertionError(f"the client ended with {self.process.wait()}: {self.process.stderr.read()}")
        return text.strip()

    def ask(self) -> str:
        """The answer of the client to one line: `LATE <version>`, or `FAILED <error>`."""
        assert self.process.stdin is not None
        self.process.stdin.write("go\n")
        self.process.stdin.flush()
        return self.line()

    def stop(self) -> None:
        if self.process.poll() is None:
            self.process.kill()
        self.process.wait()
        for stream in (self.process.stdin, self.process.stdout, self.process.stderr):
            if stream is not None:
                stream.close()


class LauncherTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dir = Path(tempfile.mkdtemp(prefix="launcher-test-")).resolve()
        self.checkout = self.dir / "checkout"
        (self.checkout / "scripts").mkdir(parents=True)
        shutil.copy2(LAUNCHER, self.checkout / "scripts" / "dspy4s-harness")
        (self.checkout / "build.sbt").write_text("")
        (self.checkout / "project").mkdir()
        self.src = self.checkout / "modules" / "fake" / "src"
        self.src.mkdir(parents=True)
        (self.src / "Cli.java").write_text(CLI)
        (self.src / "Late.java").write_text(late("v1"))
        self.classes = self.checkout / "modules" / "fake" / "target" / "classes"
        bin_dir = self.dir / "bin"
        bin_dir.mkdir()
        (bin_dir / "sbt").write_text(SBT)
        (bin_dir / "sbt").chmod(0o755)
        home = self.dir / "home"
        home.mkdir()
        self.env = {
            **os.environ,
            "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
            "HOME": str(home),
            "XDG_CACHE_HOME": str(home / ".cache"),
            "TMPDIR": str(self.dir / "tmp"),
        }
        (self.dir / "tmp").mkdir()
        for name in ("HARNESS_CLI_BUILD", "HARNESS_CLI_NO_BUILD"):
            self.env.pop(name, None)
        self.clients: list[Client] = []
        self.cache = home / ".cache" / "dspy4s-harness"
        self.classpath_file = self.checkout / CLASSPATH_FILE

    def tearDown(self) -> None:
        for client in self.clients:
            client.stop()
        shutil.rmtree(self.dir, ignore_errors=True)

    def start(self, checkout: Path | None = None, **env: str) -> Client:
        """A new client of the checkout, after it printed READY. `env` adds variables to the environment."""
        client = Client(checkout or self.checkout, {**self.env, **env})
        self.clients.append(client)
        self.assertEqual(client.line(), "READY")
        return client

    def launch(self, **env: str) -> subprocess.CompletedProcess[str]:
        """One run of the launcher to its end, with no input. `env` adds variables to the environment."""
        return subprocess.run(
            [str(self.checkout / "scripts" / "dspy4s-harness")],
            cwd=self.checkout,
            env={**self.env, **env},
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=120,
        )

    def no_sbt(self) -> None:
        """Puts a fake sbt in place that fails, so that a build fails."""
        (self.dir / "bin" / "sbt").write_text(NO_SBT)

    def snapshots(self) -> list[Path]:
        """The folders in the snapshot folders of all checkouts."""
        return sorted(self.cache.glob("*/*"))

    def snapshot(self, checkout: Path | None = None) -> Path:
        """The one snapshot folder that the class path file of the checkout names."""
        text = ((checkout or self.checkout) / CLASSPATH_FILE).read_text().strip()
        folders = {
            Path(entry).relative_to(self.cache).parts[:2]
            for entry in text.split(os.pathsep)
            if Path(entry).is_relative_to(self.cache)
        }
        self.assertEqual(len(folders), 1, text)
        return self.cache.joinpath(*folders.pop())

    @staticmethod
    def age(path: Path) -> None:
        """Gives the folder the time of one hour ago, so that the cleanup does not see it as a new launch."""
        old = time.time() - 3600
        os.utime(path, (old, old))

    def compile_late(self, version: str) -> None:
        """A compile in the checkout, as zinc does it: it deletes the old class first, then it writes the new class."""
        (self.classes / "dspy4s" / "harness" / "cli" / "Late.class").unlink()
        source = self.src / "Late.java"
        source.write_text(late(version))
        # The source is newer than the class path file of the launcher, so the next launch builds again.
        later = time.time() + 5
        os.utime(source, (later, later))
        subprocess.run(["javac", "-d", str(self.classes), str(source)], check=True)

    def test_a_deleted_class_does_not_break_a_running_client(self) -> None:
        client = self.start()
        (self.classes / "dspy4s" / "harness" / "cli" / "Late.class").unlink()
        self.assertEqual(client.ask(), "LATE v1")

    def test_a_running_client_keeps_the_classes_of_its_start(self) -> None:
        client = self.start()
        self.compile_late("v2")
        self.assertEqual(client.ask(), "LATE v1")

    def test_a_new_launch_after_a_change_gets_the_new_classes_and_the_old_client_keeps_its_own(self) -> None:
        old = self.start()
        self.compile_late("v2")
        new = self.start()
        self.assertEqual(new.ask(), "LATE v2")
        self.assertEqual(old.ask(), "LATE v1")
        # A third build, with both clients still open, keeps the classes of each one.
        self.compile_late("v3")
        newest = self.start()
        self.assertEqual(newest.ask(), "LATE v3")
        self.assertEqual(new.ask(), "LATE v2")
        self.assertEqual(old.ask(), "LATE v1")

    def test_a_launch_with_no_change_does_not_build_again(self) -> None:
        self.start().stop()
        (self.dir / "bin" / "sbt").write_text("#!/usr/bin/env bash\necho 'sbt ran again' >&2\nexit 1\n")
        client = self.start()
        self.assertEqual(client.ask(), "LATE v1")

    def test_sbt_clean_does_not_break_a_running_client(self) -> None:
        client = self.start()
        # sbt clean deletes the contents of each target folder, the class path file of the launcher too.
        for target in (self.checkout / "modules").glob("*/target"):
            shutil.rmtree(target)
        self.assertEqual(client.ask(), "LATE v1")
        self.assertEqual(self.start().ask(), "LATE v1")

    def test_the_snapshot_is_outside_the_checkout_and_two_clients_of_one_build_share_it(self) -> None:
        first = self.start()
        second = self.start()
        snapshot = self.snapshot()
        self.assertEqual(self.snapshots(), [snapshot])
        self.assertTrue(snapshot.is_relative_to(self.cache))
        self.assertFalse(snapshot.is_relative_to(self.checkout))
        self.assertTrue((snapshot / "modules" / "fake" / "target" / "classes" / "dspy4s" / "harness" / "cli").is_dir())
        self.assertEqual(first.ask(), "LATE v1")
        self.assertEqual(second.ask(), "LATE v1")

    def test_the_class_path_file_keeps_the_jars_and_leaves_out_a_folder_that_sbt_did_not_make(self) -> None:
        jar = self.dir / "coursier" / "lib.jar"
        jar.parent.mkdir()
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("lib.txt", "a jar of the coursier cache")
        missing = self.checkout / "modules" / "none" / "target" / "classes"
        sbt = (self.dir / "bin" / "sbt").read_text()
        classes = "$PWD/modules/fake/target/classes"
        sbt = sbt.replace(f'echo "{classes}"', f'echo "{classes}:{missing}:{jar}"')
        (self.dir / "bin" / "sbt").write_text(sbt)
        self.assertEqual(self.start().ask(), "LATE v1")
        snapshot = self.snapshot()
        expected = f"{snapshot / 'modules' / 'fake' / 'target' / 'classes'}{os.pathsep}{jar}\n"
        self.assertEqual(self.classpath_file.read_text(), expected)
        # The class path file is complete, so the next launch does not build again.
        self.no_sbt()
        self.assertEqual(self.start().ask(), "LATE v1")

    def test_a_class_path_file_from_before_the_snapshots_builds_again(self) -> None:
        # The launcher of the bug wrote the class folders of the checkout to the class path file. No source is newer
        # than the file, so the check of the sources alone keeps the file.
        sbt = subprocess.run(["sbt"], cwd=self.checkout, env=self.env, check=True, capture_output=True, text=True)
        self.classpath_file.parent.mkdir(parents=True)
        self.classpath_file.write_text(sbt.stdout.splitlines()[-1] + "\n")
        self.assertEqual(self.classpath_file.read_text(), f"{self.classes}\n")
        client = self.start()
        (self.classes / "dspy4s" / "harness" / "cli" / "Late.class").unlink()
        self.assertEqual(client.ask(), "LATE v1")
        self.assertNotIn(str(self.checkout), self.classpath_file.read_text())

    def test_a_missing_snapshot_builds_again(self) -> None:
        self.start().stop()
        shutil.rmtree(self.cache)
        self.assertEqual(self.start().ask(), "LATE v1")
        self.assertEqual(self.snapshots(), [self.snapshot()])

    def test_no_build_runs_the_snapshot_of_the_last_build(self) -> None:
        self.start().stop()
        self.compile_late("v2")
        self.no_sbt()
        client = self.start(HARNESS_CLI_NO_BUILD="1")
        self.assertEqual(client.ask(), "LATE v1")

    def test_no_build_stops_with_an_error_when_the_class_path_file_cannot_start_the_client(self) -> None:
        def no_build(cause: str) -> None:
            result = self.launch(HARNESS_CLI_NO_BUILD="1")
            self.assertEqual(result.returncode, 1, result.stderr)
            self.assertIn("HARNESS_CLI_NO_BUILD=1", result.stderr)
            self.assertIn(cause, result.stderr)
            self.assertNotIn("sbt ran again", result.stderr)
            self.assertNotIn("Building the CLI", result.stderr)

        sbt = (self.dir / "bin" / "sbt").read_text()
        self.no_sbt()
        no_build("is missing or empty")
        # A class path file that names a snapshot that is missing.
        (self.dir / "bin" / "sbt").write_text(sbt)
        self.start().stop()
        snapshot = self.snapshot()
        shutil.rmtree(self.cache)
        self.no_sbt()
        no_build(f"the snapshot folder {snapshot}")
        # The class path file of a launcher from before the snapshots.
        self.classpath_file.write_text(f"{self.classes}\n")
        no_build("a folder of the checkout")

    def test_a_build_deletes_the_old_snapshots_that_no_process_uses(self) -> None:
        self.start().stop()
        unused = self.snapshot()
        self.compile_late("v2")
        client = self.start()
        used = self.snapshot()
        # A launch used `unused` less than two minutes ago, so the build of `used` keeps it.
        self.assertTrue(unused.is_dir())
        checkout_folder = used.parent
        partial_of_a_stopped_launcher = checkout_folder / f"20260101-000000-{self.stopped_pid()}.partial"
        partial_of_a_running_launcher = checkout_folder / f"20260101-000000-{os.getpid()}.partial"
        other = checkout_folder / "notes"
        for folder in (partial_of_a_stopped_launcher, partial_of_a_running_launcher, other):
            folder.mkdir()
        for folder in (unused, used, partial_of_a_stopped_launcher, partial_of_a_running_launcher, other):
            self.age(folder)
        self.compile_late("v3")
        newest = self.start()
        self.assertEqual(
            self.snapshots(),
            sorted([used, self.snapshot(), partial_of_a_running_launcher, other]),
        )
        self.assertEqual(client.ask(), "LATE v2")
        self.assertEqual(newest.ask(), "LATE v3")

    def test_a_launch_with_no_build_keeps_its_snapshot_from_the_cleanup_for_a_short_time(self) -> None:
        # Between the read of the class path file and the start of the JVM, no command line holds the snapshot. So a
        # launch gives the snapshot a new time, and the cleanup of a parallel build keeps it for a short time.
        self.start().stop()
        snapshot = self.snapshot()
        self.age(snapshot)
        self.start().stop()
        self.compile_late("v2")
        self.assertEqual(self.start().ask(), "LATE v2")
        self.assertTrue(snapshot.is_dir())

    def test_each_checkout_has_its_own_snapshots(self) -> None:
        # A second checkout with the same folder name, as a clone in another folder.
        other = self.dir / "other" / self.checkout.name
        shutil.copytree(self.checkout, other, symlinks=True)
        self.start().stop()
        first = self.snapshot()
        self.age(first)
        (other / "modules" / "fake" / "src" / "Late.java").write_text(late("w1"))
        self.assertEqual(self.start(other).ask(), "LATE w1")
        second = self.snapshot(other)
        self.assertNotEqual(first.parent, second.parent)
        self.assertEqual(self.snapshots(), sorted([first, second]))
        self.assertEqual(self.start().ask(), "LATE v1")

    @unittest.skipIf(os.geteuid() == 0, "root reads a file with no read permission")
    def test_a_failed_copy_writes_no_class_path_file_and_leaves_no_partial_snapshot(self) -> None:
        # A file that the copy cannot read.
        self.classes.mkdir(parents=True)
        secret = self.classes / "secret"
        secret.write_text("")
        secret.chmod(0)
        result = self.launch()
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("The copy of the classes failed", result.stderr)
        self.assertFalse(self.classpath_file.exists())
        self.assertEqual(self.snapshots(), [])
        # After a good build, a failed build keeps the class path file and the snapshot of the good build.
        secret.chmod(0o644)
        self.start().stop()
        good = self.classpath_file.read_text()
        snapshot = self.snapshot()
        secret.chmod(0)
        result = self.launch(HARNESS_CLI_BUILD="1")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("The copy of the classes failed", result.stderr)
        self.assertEqual(self.classpath_file.read_text(), good)
        self.assertEqual(self.snapshots(), [snapshot])

    @staticmethod
    def stopped_pid() -> int:
        """The process ID of a process that ended."""
        process = subprocess.Popen(["true"])
        process.wait()
        return process.pid


if __name__ == "__main__":
    unittest.main()
