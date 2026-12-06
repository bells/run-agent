#!/usr/bin/env python3
"""Serve RunAgent metrics on the monitoring bridge and expose persisted job outcomes."""
import argparse
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import json
from pathlib import Path
import re
import subprocess
from urllib.error import URLError
from urllib.request import Request, urlopen


TEXT = "text/plain; version=0.0.4; charset=utf-8"
LOG = Path("/var/log/run-agent")
PODIUM_RESULT = re.compile(r"marathon_podium_backfill checked=\d+ available=\d+ interrupted=(false|true)(?: failed=(\d+))?")
PODIUM_FAILURE = re.compile(r"marathon_podium_(?:schedule status=FAILED|backfill status=LOOKUP_UNAVAILABLE)")
SUB3_UNIT = "marathon-sub3-refresh.service"
CALENDAR_UNIT = "marathon-calendar-sync.service"


def podium_results(directory):
    for path in (directory / "run-agent.log.2", directory / "run-agent.log.1", directory / "run-agent.log"):
        try:
            with path.open(encoding="utf-8", errors="replace") as log:
                for line in log:
                    outcome = PODIUM_RESULT.search(line)
                    if not outcome and not PODIUM_FAILURE.search(line):
                        continue
                    try:
                        stamp = datetime.fromisoformat(line.split(maxsplit=1)[0])
                    except ValueError:
                        continue
                    if stamp.tzinfo is not None:
                        yield stamp.timestamp(), int(outcome is not None and outcome[1] == "false"
                                                     and int(outcome[2] or 0) == 0)
        except FileNotFoundError:
            continue


def unit_results(unit):
    journal = subprocess.run(
        ["journalctl", "--user", "-u", unit, "--since", "7 days ago", "-n", "24", "-o", "json",
         "--no-pager", "--grep", "^(Finished|Failed to start) " + unit.replace(".", r"\.")],
        capture_output=True, check=True, timeout=3, text=True,
    )
    for line in journal.stdout.splitlines():
        entry = json.loads(line)
        yield int(entry["__REALTIME_TIMESTAMP"]) / 1_000_000, int(entry["MESSAGE"].startswith("Finished "))


def job_metrics():
    lines = [
        "# TYPE runagent_job_last_success_timestamp_seconds gauge",
        "# TYPE runagent_job_last_result gauge",
    ]
    for task, results in (("marathon_podium", podium_results(LOG)), ("marathon_sub3", unit_results(SUB3_UNIT)),
                          ("marathon_calendar", unit_results(CALENDAR_UNIT))):
        last = (0, -1)
        success = 0
        for timestamp, outcome in results:
            if timestamp >= last[0]:
                last = (timestamp, outcome)
            if outcome:
                success = max(success, timestamp)
        lines.append(f'runagent_job_last_success_timestamp_seconds{{task="{task}"}} {success:.0f}')
        lines.append(f'runagent_job_last_result{{task="{task}"}} {last[1]}')
    return ("\n".join(lines) + "\n").encode()


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if ipaddress.ip_address(self.client_address[0]) not in self.server.subnet:
            self.send_error(403)
            return
        try:
            if self.path == "/actuator/prometheus":
                request = Request("http://127.0.0.1:9091/actuator/prometheus", headers={"Accept": TEXT})
                with urlopen(request, timeout=3) as upstream:
                    payload = upstream.read()
            elif self.path == "/jobs/metrics":
                payload = job_metrics()
            else:
                self.send_error(404)
                return
        except (OSError, ValueError, KeyError, URLError, subprocess.SubprocessError):
            self.send_error(503)
            return
        self.send_response(200)
        self.send_header("Content-Type", TEXT)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, format, *args):
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", type=ipaddress.IPv4Address, required=True)
    parser.add_argument("--subnet", type=ipaddress.IPv4Network, required=True)
    parser.add_argument("--port", type=int, default=19091)
    args = parser.parse_args()
    if args.bind not in args.subnet or not args.subnet.is_private:
        parser.error("Bind must be an address on the private monitoring subnet")
    server = ThreadingHTTPServer((str(args.bind), args.port), Handler)
    server.subnet = args.subnet
    server.serve_forever()


if __name__ == "__main__":
    main()
