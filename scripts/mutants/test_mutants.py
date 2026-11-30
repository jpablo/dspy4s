"""Tests of the late runs of mutants.py: a run past its limit keeps evidence before the stop.

Run: python3 -m unittest discover -s scripts/mutants
They need a JDK with `java` and `jstack`, and no sbt.
"""

import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import mutants  # noqa: E402

# A JVM whose thread "fake-waiter" waits for ever, as a test that hangs. It prints FAKE-START when the thread waits.
HANG = """
import java.util.concurrent.CountDownLatch;

public class FakeHang {
  public static void main(String[] args) throws Exception {
    CountDownLatch never = new CountDownLatch(1);
    Thread waiter = new Thread(() -> {
      try { never.await(); } catch (InterruptedException e) { }
    }, "fake-waiter");
    waiter.start();
    System.out.println("FAKE-START");
    System.out.flush();
    waiter.join();
  }
}
"""


def running(text: str) -> list[str]:
    """The lines of `ps` whose command holds `text`."""
    table = subprocess.run(["ps", "-A", "-o", "pid=,command="], capture_output=True, text=True).stdout
    return [line for line in table.splitlines() if text in line]


@unittest.skipUnless(shutil.which("java") and shutil.which("jstack"), "no JDK on the PATH")
class LateRunTests(unittest.TestCase):

    def setUp(self) -> None:
        self.folder = Path(tempfile.mkdtemp(prefix="mutants-test-"))
        self.pause = mutants.DUMP_PAUSE
        mutants.DUMP_PAUSE = 0.5

    def tearDown(self) -> None:
        mutants.DUMP_PAUSE = self.pause
        shutil.rmtree(self.folder, ignore_errors=True)

    def test_a_late_run_keeps_its_output_its_processes_and_the_thread_dumps_of_each_jvm(self) -> None:
        source = self.folder / "FakeHang.java"
        source.write_text(HANG)
        evidence = self.folder / "evidence"
        # A child of a shell, as the forked JVM of sbt is a child of the sbt JVM.
        output, late = mutants.run_group(["bash", "-c", f"java {source}"], timeout=15, evidence=evidence)
        self.assertTrue(late)
        self.assertIn("FAKE-START", output)
        self.assertIn("FAKE-START", (evidence / "output.txt").read_text())
        self.assertIn(str(source), (evidence / "processes.txt").read_text())
        dumps = sorted(evidence.glob("dump-*.txt"))
        self.assertEqual(len(dumps), 2, dumps)
        for dump in dumps:
            text = dump.read_text()
            self.assertIn('"fake-waiter"', text)
            self.assertIn("CountDownLatch.await", text)
        # The stop comes after the dumps, and no JVM of the run stays behind.
        deadline = time.monotonic() + 5
        while running(str(source)) and time.monotonic() < deadline:
            time.sleep(0.1)
        self.assertEqual(running(str(source)), [])

    def test_a_run_that_ends_in_time_keeps_nothing(self) -> None:
        evidence = self.folder / "evidence"
        output, late = mutants.run_group(["bash", "-c", "echo FAKE-DONE"], timeout=15, evidence=evidence)
        self.assertFalse(late)
        self.assertEqual(output, "FAKE-DONE\n")
        self.assertFalse(evidence.exists())


if __name__ == "__main__":
    unittest.main()
