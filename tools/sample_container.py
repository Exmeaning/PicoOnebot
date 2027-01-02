#!/usr/bin/env python3
"""Sample cgroup v2 counters for a running Docker container. No app data required."""
import argparse
import datetime
import json
from pathlib import Path
import subprocess
import time

def docker(*args):
    return subprocess.check_output(['docker', *args], text=True).strip()

def pairs(path):
    return {k:int(v) for k,v in (line.split() for line in path.read_text().splitlines())}

def snap(base):
    mem = pairs(base/'memory.stat')
    cpu = pairs(base/'cpu.stat')
    current = int((base/'memory.current').read_text())
    tick = list(map(int, Path('/proc/stat').read_text().splitlines()[0].split()[1:9]))
    writes = sum(int(x[7:]) for x in (base/'io.stat').read_text().split() if x.startswith('wbytes='))
    return dict(t=time.monotonic(), cpu=cpu['usage_usec'], host=sum(tick), idle=tick[3]+tick[4],
                writes=writes, faults=mem['pgmajfault'], current=current, work=current-mem['inactive_file'],
                anon=mem['anon'], swap=int((base/'memory.swap.current').read_text()))

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--name', default='pico-onebot')
    parser.add_argument('--seconds', type=int, default=86400)
    parser.add_argument('--interval', type=int, default=30)
    args = parser.parse_args()
    if args.interval < 1 or args.seconds < 1:
        parser.error('positive durations required')
    pid = int(docker('inspect','--format','{{.State.Pid}}',args.name))
    base = Path('/sys/fs/cgroup') / Path(f'/proc/{pid}/cgroup').read_text().split('0::')[-1].strip().lstrip('/')
    if base == Path('/sys/fs/cgroup'):
        raise RuntimeError('container cgroup not found')
    old = snap(base)
    end = old['t'] + args.seconds
    while old['t'] < end:
        time.sleep(max(0,min(end, old['t'] + args.interval) - time.monotonic()))
        new = snap(base)
        diff = {k:new[k]-old[k] for k in old}
        row = dict(utc=datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds'),
                   seconds=round(diff['t'],3), cpu=round(diff['cpu']/diff['t']/10000,3),
                   host=round(100*(1-diff['idle']/max(1,diff['host'])),2),
                   writes=diff['writes'], faults=diff['faults'])
        row.update({k:round(new[k]/1048576,2) for k in ('work','current','anon','swap')})
        print(json.dumps(row),flush=True)
        old = new

if __name__ == '__main__':
    main()
