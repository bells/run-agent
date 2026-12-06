#!/usr/bin/env python3
"""Check the job metrics the monitoring bridge derives from logs and journals, without a host journal."""

import importlib.util
import json
from pathlib import Path
import unittest
from unittest.mock import Mock, patch


BRIDGE = Path(__file__).resolve().parents[1] / "monitoring" / "scrape.py"
UNIT = "marathon-calendar-sync.service"
DESCRIPTION = " - Refresh the RunAgent marathon calendar snapshot."


def load_bridge():
    spec = importlib.util.spec_from_file_location("scrape", BRIDGE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def journal(*messages):
    lines = "".join(json.dumps({"__REALTIME_TIMESTAMP": str(1_700_000_000_000_000 + index), "MESSAGE": message}) + "\n"
                    for index, message in enumerate(messages))
    return Mock(stdout=lines)


class JobMetricsTest(unittest.TestCase):
    def test_every_scheduled_task_reports_its_last_success_and_result(self):
        bridge = load_bridge()
        history = {"marathon_podium": [(100, 1), (300, 0)], "marathon_sub3": [(200, 1), (250, 1)], "marathon_calendar": []}
        units = {bridge.SUB3_UNIT: "marathon_sub3", bridge.CALENDAR_UNIT: "marathon_calendar"}

        def unit_results(unit):
            return iter(history[units[unit]])

        with patch.object(bridge, "podium_results", return_value=iter(history["marathon_podium"])), \
                patch.object(bridge, "unit_results", side_effect=unit_results):
            metrics = bridge.job_metrics().decode()

        self.assertIn('runagent_job_last_success_timestamp_seconds{task="marathon_podium"} 100\n'
                      'runagent_job_last_result{task="marathon_podium"} 0\n', metrics)
        self.assertIn('runagent_job_last_success_timestamp_seconds{task="marathon_sub3"} 250\n'
                      'runagent_job_last_result{task="marathon_sub3"} 1\n', metrics)
        self.assertIn('runagent_job_last_success_timestamp_seconds{task="marathon_calendar"} 0\n'
                      'runagent_job_last_result{task="marathon_calendar"} -1\n', metrics, "a job never seen finishing")

    def test_unit_results_reads_the_lines_systemd_writes_for_a_oneshot_unit(self):
        bridge = load_bridge()
        self.assertEqual(bridge.CALENDAR_UNIT, UNIT)
        # journalctl passes only the two outcome lines through, so a "Starting" line never reaches the parser.
        run = patch("subprocess.run", return_value=journal(
            "Finished " + UNIT + DESCRIPTION, "Failed to start " + UNIT + DESCRIPTION))

        with run as command:
            self.assertEqual(list(bridge.unit_results(UNIT)), [(1_700_000_000.0, 1), (1_700_000_000.000001, 0)])

        arguments = command.call_args.args[0]
        self.assertEqual(arguments[:6], ["journalctl", "--user", "-u", UNIT, "--since", "7 days ago"])
        self.assertEqual(arguments[arguments.index("--grep") + 1],
                         "^(Finished|Failed to start) marathon-calendar-sync\\.service")


if __name__ == "__main__":
    unittest.main()
