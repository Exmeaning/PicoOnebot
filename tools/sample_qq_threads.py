#!/usr/bin/env python3
"""Sample Android main-process threads and container CPU in equal windows (cgroup v2)."""
import argparse
import json
import os
import subprocess
import time
from pathlib import Path


def stat(path):
    raw = (path / "stat").read_text(errors="replace")
    fields = raw.rsplit(")", 1)[1].split()
    name = raw.split("(", 1)[1].rsplit(")", 1)[0]
    return name, int(fields[19]), int(fields[11]) + int(fields[12])


def snapshot(proc, group):
    threads = {}
    for path in (proc / "task").iterdir():
        try:
            name, start, ticks = stat(path)
            threads[path.name, start] = (name, ticks)
        except (OSError, ValueError):
            continue
    cpu = dict(row.split() for row in (group / "cpu.stat").read_text().splitlines())
    mem = dict(row.split() for row in (group / "memory.stat").read_text().splitlines())
    current = int((group / "memory.current").read_text())
    swap = int((group / "memory.swap.current").read_text())
    return time.monotonic(), stat(proc), int(cpu["usage_usec"]), threads, (
        current - int(mem["inactive_file"]), int(mem["anon"]), swap
    )


def has_event_thread(path):
    try:
        for task in (path / "task").iterdir():
            try:
                if (task / "comm").read_text(errors="replace").strip() == "pico-event":
                    return True
            except OSError:
                continue
    except OSError:
        return False
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--container", default="pico-onebot")
    parser.add_argument("--interval", default=10, type=int)
    parser.add_argument("--windows", default=4, type=int)
    args = parser.parse_args()
    if min(args.interval, args.windows) < 1:
        parser.error("positive interval and windows required")
    pid = subprocess.check_output(
        ["docker", "inspect", "--format", "{{.State.Pid}}", args.container], text=True
    ).strip()
    cg = next((s for s in Path("/proc", pid, "cgroup").read_text().splitlines() if s.startswith("0::/")), "")
    if not cg.startswith("0::/") or cg == "0::/":
        raise RuntimeError("expected a dedicated cgroup v2 container")
    group = Path("/sys/fs/cgroup") / cg[4:]
    candidates = set()
    for tasks in group.rglob("cgroup.procs"):
        for tid in tasks.read_text().split():
            path = Path("/proc", tid)
            try:
                if (path / "cmdline").read_bytes().split(b"\0", 1)[0] == b"com.tencent.qqlite":
                    candidates.add(path)
            except OSError:
                continue
    candidates = {p for p in candidates if has_event_thread(p)}
    if len(candidates) != 1:
        raise RuntimeError(f"expected one QQ main process, found {len(candidates)}")
    proc = candidates.pop()
    tick = os.sysconf("SC_CLK_TCK")
    old = snapshot(proc, group)
    for _ in range(args.windows):
        time.sleep(args.interval)
        new = snapshot(proc, group)
        if new[1][1] != old[1][1]:
            raise RuntimeError("QQ restarted")
        elapsed = new[0] - old[0]
        scale = 100 / (tick * elapsed)
        by_name = {}
        for key, (name, ticks) in new[3].items():
            if key in old[3]:
                by_name[name] = by_name.get(name, 0) + ticks - old[3][key][1]
        print(json.dumps(dict(
            utc=time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            seconds=round(elapsed, 3), threads=len(new[3]),
            container=round((new[2] - old[2]) / elapsed / 10000, 3),
            main=round((new[1][2] - old[1][2]) * scale, 3),
            work_anon_swap_mib=[round(n / 1048576, 1) for n in new[4]],
            cpu={k: round(v * scale, 3) for k, v in sorted(by_name.items(), key=lambda x: -x[1]) if v}
        )), flush=True)
        old = new


if __name__ == "__main__":
    main()
