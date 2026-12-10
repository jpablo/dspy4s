"""Runs the named mutants of a module: each one breaks one rule, and at least one law must fail.

Usage:
    python3 scripts/mutants/mutants.py modules/harness-kernel/src/test/mutants.toml [--only TEXT ...] [--timeout SECONDS]

The file lists the mutants (see modules/harness-kernel/src/test/mutants.toml). For each mutant, the script applies its
edits, runs `sbt <project>/test`, and restores the code, also after an error or an interrupt. With the key `tests`
(names of suites, with spaces between them), it runs `sbt "<project>/testOnly <tests>"` instead, for a project whose
whole suite takes minutes. A mutant is killed
when a law fails, and it survives when all laws pass. A mutant that does not compile is an error in the list. The
tests of one mutant have a time limit (300 s by default): past it, the script stops the whole sbt run, also the JVM of
the tests, and the mutant is killed. A mutant whose laws fail slowly can have the key `timeout` with a longer limit in
seconds, so a failed law, and not the limit, kills it; the longer of the key and `--timeout` applies. Before that stop, the script keeps the processes of the run, two thread dumps of
each JVM and the output of the run in modules/<module>/target/mutants-late/<time>-<name>, so a run that hangs shows the
thread that waits. After a SIGKILL of the script itself, a mutant can stay in the code, and `--check` shows it, because
the old text of that mutant is gone.

The script writes the results as a JUnit report, modules/<module>/target/test-reports/TEST-mutants.xml, with one test
case for each mutant. With `--only`, the report keeps the earlier results of the other mutants, so a long list can run
in parts. The blueprint reads that report like the other test reports. The exit code is 1 when a mutant survives or
does not compile. It needs Python 3.12 and sbt.
"""

import argparse
import re
import os
import shutil
import signal
import subprocess
import time
import tomllib
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


@dataclass
class Result:
    name: str
    status: str  # "killed", "survived" or "error"
    detail: str
    seconds: float


def apply(sources: Path, mutant: dict) -> tuple[dict[Path, str], str | None]:
    """Applies the edits of a mutant. It gives the original texts, and a problem when an old text does not occur
    exactly once. After a problem, the files are as before."""
    originals: dict[Path, str] = {}
    for edit in mutant["edit"]:
        path = sources / edit["file"]
        current = path.read_text()
        originals.setdefault(path, current)
        if (count := current.count(edit["old"])) != 1:
            restore(originals)
            return {}, f"{edit['file']}: the old text occurs {count} times, not once: {edit['old']!r}"
        path.write_text(current.replace(edit["old"], edit["new"]))
    return originals, None


def restore(originals: dict[Path, str]) -> None:
    for path, text in originals.items():
        path.write_text(text)


def run_tests(project: str, timeout: float | None = None, tests: str | None = None,
              evidence: Path | None = None) -> tuple[str, bool]:
    """The output of the tests of `project` (only the suites `tests`, when given), and true when they ran past `timeout`
    seconds. A late run keeps its evidence in the folder `evidence` (see `run_group`)."""
    task = f"{project}/testOnly {tests}" if tests else f"{project}/test"
    return run_group(["sbt", "-batch", task], timeout, evidence)


def run_group(command: list[str], timeout: float | None, evidence: Path | None = None) -> tuple[str, bool]:
    """The output of `command`, and true when it ran past `timeout` seconds. The command runs in a process group of its
    own. Past the time, and after an interrupt of this script, the whole group stops, also the JVM that sbt forks for
    the tests, so no sbt run stays behind. Before the stop of a late run, `keep_evidence` writes the processes of the
    run and two thread dumps of each JVM to the folder `evidence`. After the stop, the output of the run goes there
    too. So the next run that hangs shows the thread that waits."""
    process = subprocess.Popen(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                               start_new_session=True)
    try:
        output, _ = process.communicate(timeout=timeout)
        return output, False
    except subprocess.TimeoutExpired:
        if evidence is not None:
            keep_evidence(process.pid, evidence)
        os.killpg(process.pid, signal.SIGKILL)
        output, _ = process.communicate()
        if evidence is not None:
            (evidence / "output.txt").write_text(output)
        return output, True
    except BaseException:
        os.killpg(process.pid, signal.SIGKILL)
        raise


# The wait between the two thread dumps of a late run. The same stack in both dumps shows a thread that does not move.
DUMP_PAUSE = 5.0


def keep_evidence(root: int, folder: Path) -> None:
    """Writes the processes under `root` to `folder`/processes.txt, and two thread dumps of each JVM among them,
    DUMP_PAUSE seconds apart, to `folder`/dump-<pid>-<n>.txt. When jstack gets no dump of a JVM, a SIGQUIT makes the
    JVM print the dump to its standard output, which is in the output of the run. A failure here does not stop the
    stop of the run: the error goes to `folder`/error.txt."""
    try:
        folder.mkdir(parents=True, exist_ok=True)
        processes = descendants(root)
        (folder / "processes.txt").write_text("\n".join(line for _, line in processes) + "\n")
        jvms = [(pid, program) for pid, program in ((pid, program_of(pid)) for pid, _ in processes)
                if program.name == "java"]
        for n in (1, 2):
            if n > 1:
                time.sleep(DUMP_PAUSE)
            for pid, program in jvms:
                jstack = program.with_name("jstack")
                tool = str(jstack) if jstack.is_file() else shutil.which("jstack") or "jstack"
                try:
                    dump = subprocess.run([tool, "-l", str(pid)], capture_output=True, text=True, timeout=30)
                    text = dump.stdout if dump.returncode == 0 and dump.stdout.strip() else ""
                except (OSError, subprocess.TimeoutExpired):
                    text = ""
                if not text:
                    os.kill(pid, signal.SIGQUIT)
                    text = "jstack gave no dump, so the JVM got a SIGQUIT: its dump is in output.txt\n"
                (folder / f"dump-{pid}-{n}.txt").write_text(text)
    except Exception as error:  # the run must stop also when the evidence fails
        (folder / "error.txt").write_text(f"{type(error).__name__}: {error}\n")


def descendants(root: int) -> list[tuple[int, str]]:
    """The process `root` and each process under it, with its line of `ps`: pid, parent, group, time and command. A
    process under `root` can have a group of its own, so the walk follows the parents and not the group."""
    table = subprocess.run(["ps", "-A", "-o", "pid=,ppid=,pgid=,etime=,command="], capture_output=True, text=True,
                           timeout=30).stdout
    lines: dict[int, str] = {}
    children: dict[int, list[int]] = {}
    for line in table.splitlines():
        parts = line.split(None, 4)
        if len(parts) == 5 and parts[0].isdigit() and parts[1].isdigit():
            lines[int(parts[0])] = line.strip()
            children.setdefault(int(parts[1]), []).append(int(parts[0]))
    found: list[tuple[int, str]] = []
    todo = [root]
    while todo:
        pid = todo.pop()
        if pid in lines:
            found.append((pid, lines[pid]))
        todo.extend(children.get(pid, []))
    return found


def program_of(pid: int) -> Path:
    """The path of the program of the process `pid`, or an empty path when the process is gone."""
    name = subprocess.run(["ps", "-o", "comm=", "-p", str(pid)], capture_output=True, text=True, timeout=30).stdout
    return Path(name.strip())


def evidence_folder(module: str, label: str) -> Path:
    """The folder for the evidence of a late run of `label`: modules/<module>/target/mutants-late/<time>-<label>."""
    slug = re.sub(r"[^A-Za-z0-9]+", "-", label).strip("-")[:60]
    return ROOT / "modules" / module / "target/mutants-late" / f"{time.strftime('%Y%m%d-%H%M%S')}-{slug}"


def run_one(project: str, sources: Path, mutant: dict, timeout: float, tests: str | None = None,
            evidence: Path | None = None) -> Result:
    originals, problem = apply(sources, mutant)
    if problem:
        return Result(mutant["name"], "error", problem, 0.0)
    start = time.monotonic()
    try:
        output, late = run_tests(project, timeout, tests, evidence)
    finally:
        restore(originals)
    seconds = time.monotonic() - start
    # A law that never ends does not pass, so a mutant past the time is killed, as in other mutation tools.
    if late:
        where = f"; the thread dumps are in {evidence.relative_to(ROOT)}" if evidence else ""
        return Result(mutant["name"], "killed", f"the tests ran past the limit of {timeout:.0f} s{where}", seconds)
    total = re.search(r"(Passed|Failed): Total (\d+), Failed (\d+), Errors (\d+)", output)
    if "Compilation failed" in output or total is None:
        errors = [line for line in output.splitlines() if "[error]" in line][:5]
        return Result(mutant["name"], "error", "the mutant does not compile: " + " | ".join(errors), seconds)
    failed = int(total.group(3)) + int(total.group(4))
    if failed == 0:
        return Result(mutant["name"], "survived", f"all {total.group(2)} tests pass", seconds)
    laws = sorted(set(re.findall(r"==> X \S+?\.(\w+)\.(.+?)\s+\d", re.sub(r"\x1b\[[0-9;]*m", "", output))))
    return Result(mutant["name"], "killed", f"{failed} tests fail: " + "; ".join(t for _, t in laws[:3]), seconds)


def write_report(module: str, results: list[Result], names: list[str], merge: bool) -> Path:
    """Writes the report of `results`. With `merge`, the report also keeps each earlier result of a mutant that did
    not run now, so runs with `--only` give one report of the whole list. `names` is the whole list, in its order, and
    a result of a name that is not in it is gone."""
    path = ROOT / "modules" / module / "target/test-reports/TEST-mutants.xml"
    cases: dict[str, ET.Element] = {}
    if merge and path.exists():
        cases = {c.get("name", ""): c for c in ET.parse(path).getroot().iter("testcase") if c.get("name") in names}
    for r in results:
        case = ET.Element("testcase", classname=f"{module}.mutants", name=r.name, time=f"{r.seconds:.1f}")
        if r.status == "survived":
            ET.SubElement(case, "failure", message=r.detail)
        elif r.status == "error":
            ET.SubElement(case, "error", message=r.detail)
        cases[r.name] = case
    ordered = [cases[n] for n in names if n in cases]
    suite = ET.Element("testsuite", name=f"{module}.mutants", tests=str(len(ordered)),
                       failures=str(sum(c.find("failure") is not None for c in ordered)),
                       errors=str(sum(c.find("error") is not None for c in ordered)))
    suite.extend(ordered)
    path.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)
    return path


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("mutants", type=Path, help="the TOML file with the mutants")
    parser.add_argument("--only", action="append",
                        help="run only the mutants whose name holds this text; give it more than once for more texts")
    parser.add_argument("--check", action="store_true", help="only check that each edit applies, with no sbt run")
    parser.add_argument("--timeout", type=float, default=300.0, help="the seconds of the tests of one mutant")
    args = parser.parse_args()
    data = tomllib.loads((ROOT / args.mutants).read_text())
    module, project, sources = data["module"], data["project"], ROOT / data["sources"]
    tests = data.get("tests")
    mutants = [m for m in data["mutant"] if not args.only or any(t in m["name"] for t in args.only)]
    if args.check:
        problems = []
        for m in mutants:
            originals, problem = apply(sources, m)
            restore(originals)
            if problem:
                problems.append(f"{m['name']}: {problem}")
        print(f"{len(mutants) - len(problems)} of {len(mutants)} mutants apply.", *problems, sep="\n- ")
        raise SystemExit(1 if problems else 0)
    # A kill means something only when the laws pass on the code with no mutant.
    evidence = evidence_folder(module, "baseline")
    baseline, late = run_tests(project, args.timeout, tests, evidence)
    if late or not re.search(r"Passed: Total \d+, Failed 0, Errors 0", baseline):
        tail = "\n".join(baseline.splitlines()[-15:])
        where = f" The thread dumps are in {evidence.relative_to(ROOT)}." if late else ""
        raise SystemExit(
            f"the laws of {module} do not pass with no mutant, so no mutant can run.{where} sbt said:\n{tail}")
    results = []
    for m in mutants:
        limit = max(args.timeout, float(m.get("timeout", 0)))
        result = run_one(project, sources, m, limit, tests, evidence_folder(module, m["name"]))
        results.append(result)
        print(f"{result.status:8} {result.name} ({result.seconds:.0f} s): {result.detail}", flush=True)
    # The last run had a mutant, so its test reports are not the reports of the code. A run on the restored code
    # gives them again, and it shows that the restore worked.
    evidence = evidence_folder(module, "after")
    after, late = run_tests(project, args.timeout, tests, evidence)
    if late or not re.search(r"Passed: Total \d+, Failed 0, Errors 0", after):
        where = f" The thread dumps are in {evidence.relative_to(ROOT)}." if late else ""
        raise SystemExit(
            f"the laws of {module} fail after the restore of the code: look at the files of {sources}.{where}")
    path = write_report(module, results, [m["name"] for m in data["mutant"]], merge=args.only is not None)
    killed = sum(r.status == "killed" for r in results)
    print(f"{killed} of {len(results)} mutants killed. The report is {path.relative_to(ROOT)}.")
    if killed != len(results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
