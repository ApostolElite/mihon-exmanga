"""Coordinate only child runs created by this invocation. No checkout of upstream code here."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time

env = os.environ
worker = 'workflows/kuchie-mac.yml'
ledger = Path('mac-runs.json')


def api(path, body=None):
    cmd = ['gh', 'api', '-H', 'X-GitHub-Api-Version: 2026-03-10',
           f"repos/{env['GITHUB_REPOSITORY']}/actions/{path}"]
    if body is not None:
        cmd.extend(['--method', 'POST', '--input', '-'])
    for attempt in range(3):
        try:
            raw = subprocess.check_output(cmd, input=json.dumps(body).encode() if body is not None else None,
                                          timeout=20)
            return json.loads(raw or b'{}')
        except (subprocess.SubprocessError, ValueError):
            if body is not None or attempt == 2:
                raise
            time.sleep(2)


def cancel(run):
    try:
        api(f'runs/{run}/cancel', {})
    except subprocess.SubprocessError:
        print(f'::warning::Check child {run}: cancellation not confirmed', flush=True)


def hosts():
    if env['HOST'] != 'auto':
        return [(0, env['HOST'])]
    plan = [(0, 'macos-26'), (30, 'macos-15')]
    # Enable Xcode 27 only after a successful manual build for this upstream and SDK.
    prefix = f"xcode-27 / {env['UPSTREAM']} / {env['SDK']} / "
    try:
        recent = api(worker + '/runs?branch=main&status=success&per_page=50')
        if any(r['display_title'].startswith(prefix) for r in recent['workflow_runs']):
            plan.append((60, 'xcode-27'))
        else:
            print('Xcode 27 has no verified build for this revision and SDK')
    except (subprocess.SubprocessError, KeyError):
        print('::warning::Could not verify Xcode 27 history')
    return plan + [(90, 'macos-15-intel')]


def select():
    pending = hosts()
    active = {}
    start = time.monotonic()
    while time.monotonic() - start < 1100:
        candidates = []
        for run, label in list(active.items()):
            status = api(f'runs/{run}/jobs')
            for job in status['jobs']:
                if job['status'] == 'in_progress' and job.get('runner_id') and job.get('started_at'):
                    candidates.append((job['started_at'], run, label))
                elif job['status'] == 'completed':
                    active.pop(run, None)
        if candidates:
            _, winner, label = min(candidates)
            print(f'Chosen {label} after {time.monotonic()-start:.1f}s: {winner}', flush=True)
            for run in active:
                if run != winner:
                    cancel(run)
            Path('winner.txt').write_text(str(winner))
            with open(env['GITHUB_OUTPUT'], 'a') as out:
                print(f'winner={winner}', file=out)
            return
        if pending and (not active or time.monotonic() - start >= pending[0][0]):
            _, label = pending.pop(0)
            inputs = dict(host=label, parent=env['GITHUB_RUN_ID'], upstream=env['UPSTREAM'],
                          sdk=env['SDK'], version=env['VERSION'], number=env['NUMBER'],
                          revision=env['GITHUB_SHA'])
            run = int(api(worker + '/dispatches', dict(ref='main', inputs=inputs))['workflow_run_id'])
            active[run] = label
            ledger.write_text(json.dumps(list(active)))
            print(f'Requested {label}: {run}', flush=True)
        if not active and not pending:
            raise RuntimeError('No worker acquired')
        if pending:
            time.sleep(max(0, min(5, start + pending[0][0] - time.monotonic())))
        else:
            time.sleep(10)
    raise TimeoutError('No available macOS runner')


def monitor():
    run = int(env['WINNER'])
    for _ in range(280):
        child = api(f'runs/{run}')
        if child['status'] == 'completed':
            if child['conclusion'] != 'success':
                raise RuntimeError(f"Child {run}: {child['conclusion']}")
            return
        jobs = api(f"runs/{env['GITHUB_RUN_ID']}/jobs")['jobs']
        if any(j['name'] == 'test' and j['conclusion'] in ('failure','cancelled','timed_out') for j in jobs):
            raise RuntimeError('Linux tests failed')
        time.sleep(15)
    raise TimeoutError('Worker timed out')


def cleanup():
    if ledger.exists():
        for run in json.loads(ledger.read_text()):
            cancel(int(run))


if __name__ == '__main__':
    {'select': select, 'monitor': monitor, 'cleanup': cleanup}[sys.argv[1]]()
