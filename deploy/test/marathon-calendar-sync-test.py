#!/usr/bin/env python3
"""Exercise scheduled publication and rollback of the marathon calendar without network sources."""

from contextlib import ExitStack, redirect_stdout
from datetime import date, datetime, timezone
import fcntl
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError


REPOSITORY = Path(__file__).resolve().parents[2]
JOB = REPOSITORY / "deploy" / "marathon-calendar-sync.py"
FIXTURE = REPOSITORY / "src/test/resources/marathon/synthetic_calendar.json"
LIST_URL = "https://calendar.example/"
EVENT_URL = "https://calendar.example/events/123"


class CalendarSyncTest(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location("marathon_calendar_sync", JOB)
        self.job = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.job)
        temporary = tempfile.TemporaryDirectory(prefix="calendar sync ")
        self.addCleanup(temporary.cleanup)
        workspace = Path(temporary.name).resolve()
        self.data = workspace / "release root" / "marathon-data"
        self.data.mkdir(parents=True)
        self.active = self.data / "marathon_events.json"
        self.previous = self.data / ".marathon_events.previous.json"
        # Keep both editions inside the job's three-month window regardless of when CI runs.
        clock = patch.object(self.job, "datetime")
        clock.start().now.return_value = datetime(2026, 12, 21, tzinfo=timezone.utc)
        self.addCleanup(clock.stop)
        self.race_day = date(2026, 12, 31)
        seed = json.loads(FIXTURE.read_text(encoding="utf-8"))
        edition = seed["events"][0]
        edition.update(event_id=f"fixture_half_{self.race_day.year}", year=self.race_day.year,
                       race_date=self.race_day.isoformat(), status="PLANNED")
        edition["source"]["url"] = EVENT_URL
        seed_path = workspace / "seed.json"
        seed_path.write_text(json.dumps(seed), encoding="utf-8")
        self.config = workspace / "source.json"
        self.config.write_text(json.dumps({
            "seed": str(seed_path),
            "calendar_url": LIST_URL,
            "organization": "示例公开赛历",
            "max_pages": 1,
            "matches": [{
                "series_id": "fixture_half",
                "name_pattern": r"(?P<year>\d{4})示例半程马拉松",
                "city": "示例市",
                "province": "示例省",
                "distances": ["HALF_MARATHON"],
            }],
        }), encoding="utf-8")
        self.job.CONFIG_PATH = self.config
        self.cards = self.listing()
        self.details_page = self.details()
        environment = patch.dict(os.environ, {"RUN_AGENT_DEPLOY_DIR": str(self.data.parent)})
        environment.start()
        self.addCleanup(environment.stop)
        # The job reports into the journal. Keep that out of the test output, and keep it for the assertions.
        output = ExitStack()
        self.addCleanup(output.close)
        self.console = output.enter_context(redirect_stdout(io.StringIO()))

    def listing(self):
        day = self.race_day
        return f"""<main><a href="/events/123"><h3>{day.year}示例半程马拉松</h3>
                    <span>{day.year}年{day.month}月{day.day}日</span><span>示例省・示例市</span></a></main>"""

    def details(self):
        day = self.race_day
        return f"""<main><h1><a href="/organizer">{day.year}示例半程马拉松</a></h1>
                    <p>比赛日期</p><p>{day.year}年{day.month}月{day.day}日</p>
                    <p>比赛地点</p><p>示例省・示例市</p>
                    <p>国家/地区</p><p>中国大陆</p></main>"""

    def fetch(self, url):
        if url == LIST_URL:
            return self.cards
        if url == EVENT_URL:
            return self.details_page
        raise OSError("Synthetic source unavailable")

    def execute(self, *args, **environment):
        return subprocess.run(
            [sys.executable, str(JOB), *args], env={**os.environ, "RUN_AGENT_DEPLOY_DIR": str(self.data.parent),
                                                     **environment},
            capture_output=True, check=False, timeout=10,
        )

    def test_publish_keeps_the_previous_snapshot_and_rollback_restores_it(self):
        candidate = self.job.refresh(dry_run=True, fetch=self.fetch)
        self.assertFalse(self.active.exists())
        self.assertFalse(self.previous.exists())
        self.assertEqual(self.console.getvalue(),
                         f"Validated {len(json.loads(candidate)['events'])} editions through "
                         f"{json.loads(candidate)['coverage_through']}.\n", "a dry run reports one line, not the snapshot")

        published = self.job.refresh(fetch=self.fetch)
        self.assertEqual(json.loads(candidate)["events"], json.loads(published)["events"])
        first = self.active.read_bytes()
        self.assertEqual(first, published)
        self.assertIn("\nPublished 1 editions through ", self.console.getvalue())
        self.assertEqual(0o644, stat.S_IMODE(self.active.stat().st_mode), "the container reads the snapshot as another user")
        self.assertFalse(self.previous.exists())

        self.race_day = date(2026, 12, 30)
        self.cards, self.details_page = self.listing(), self.details()
        self.job.refresh(fetch=self.fetch)
        events = json.loads(self.active.read_bytes())["events"]
        self.assertEqual([(event["event_id"], event["race_date"]) for event in events],
                         [("fixture_half_2026", "2026-12-30")])
        self.assertEqual(first, self.previous.read_bytes())

        self.assertIsNone(self.job.refresh(rollback=True))
        self.assertEqual(first, self.active.read_bytes())
        self.assertEqual(first, self.previous.read_bytes())

    def test_new_year_adds_an_edition_without_overwriting_the_previous_one(self):
        first = self.job.refresh(fetch=self.fetch)
        self.race_day = date(2027, 1, 1)
        self.cards, self.details_page = self.listing(), self.details()
        self.job.refresh(fetch=self.fetch)
        events = json.loads(self.active.read_bytes())["events"]
        self.assertEqual([(event["event_id"], event["race_date"]) for event in events],
                         [("fixture_half_2026", "2026-12-31"), ("fixture_half_2027", "2027-01-01")])
        self.assertEqual(first, self.previous.read_bytes())

    def test_failed_or_unverifiable_source_keeps_active_snapshot(self):
        self.job.refresh(fetch=self.fetch)
        before = self.active.read_bytes()

        def failing(url):
            raise OSError("Synthetic source unavailable")

        def no_cards(url):
            return "<main></main>" if url == LIST_URL else self.details_page

        def no_details(url):
            return self.cards if url == LIST_URL else failing(url)

        for fetch in (failing, no_cards, no_details):
            with self.assertRaises((OSError, ValueError)):
                self.job.refresh(fetch=fetch)
            self.assertEqual(before, self.active.read_bytes())
            self.assertFalse(self.previous.exists())

        config = json.loads(self.config.read_text(encoding="utf-8"))
        config["matches"][0]["distances"] = ["MARATHON", "MARATHON"]
        self.config.write_text(json.dumps(config), encoding="utf-8")
        with self.assertRaises(ValueError):
            self.job.refresh(fetch=self.fetch)
        self.assertEqual(before, self.active.read_bytes())

    def test_sync_lock_prevents_concurrent_publication(self):
        self.job.refresh(fetch=self.fetch)
        before = self.active.read_bytes()
        with (self.data / ".marathon_events.json.lock").open("ab") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaises(BlockingIOError):
                self.job.refresh(fetch=self.fetch)
        self.assertEqual(before, self.active.read_bytes())
        self.assertFalse(self.previous.exists())

    def test_forbidden_list_or_all_details_skip_without_rotating_prior_snapshots(self):
        self.job.refresh(fetch=self.fetch)
        self.job.refresh(fetch=self.fetch)
        before = [(path.read_bytes(), path.stat().st_ino) for path in (self.active, self.previous)]
        for blocked in (LIST_URL, EVENT_URL):
            def forbidden(url):
                if url == blocked:
                    raise HTTPError(url, 403, "Forbidden", {}, None)
                return self.fetch(url)

            self.assertIsNone(self.job.refresh(fetch=forbidden))
            self.assertIn("SKIPPED", self.console.getvalue())
            self.assertIn("403", self.console.getvalue())
            self.assertEqual(before, [(path.read_bytes(), path.stat().st_ino)
                                      for path in (self.active, self.previous)])
            with self.assertRaisesRegex(ValueError, "403"):
                self.job.refresh(dry_run=True, fetch=forbidden)

    def test_access_denial_needs_a_valid_live_file_and_other_http_errors_still_fail(self):
        def fail(url):
            raise HTTPError(url, status, "Unavailable", {}, None)

        status = 403
        with self.assertRaisesRegex(ValueError, "403"):
            self.job.refresh(fetch=fail)
        self.assertFalse(self.active.exists())
        self.job.refresh(fetch=self.fetch)
        for status in (401, 429, 503):
            with self.assertRaises(HTTPError):
                self.job.refresh(fetch=fail)
        self.active.write_bytes(b"invalid")
        status = 403
        with self.assertRaises(ValueError):
            self.job.refresh(fetch=fail)

    def test_rejects_symlink_snapshot_and_relative_release_root(self):
        unrelated = self.data.parent / "unrelated.json"
        unrelated.write_bytes(b"{}")
        self.active.symlink_to(unrelated)
        with self.assertRaises(ValueError):
            self.job.refresh(fetch=self.fetch)
        self.assertTrue(self.active.is_symlink())
        with patch.dict(os.environ, {"RUN_AGENT_DEPLOY_DIR": "release root"}):
            with self.assertRaises(ValueError):
                self.job.refresh(fetch=self.fetch)
        self.assertFalse(self.previous.exists())

    def test_cli_reports_a_missing_backup_and_a_bad_release_root(self):
        result = self.execute("--rollback")
        self.assertEqual(1, result.returncode)
        self.assertIn(b"No previous calendar snapshot to restore", result.stderr)
        result = self.execute("--dry-run", RUN_AGENT_DEPLOY_DIR="release root")
        self.assertEqual(1, result.returncode)
        self.assertIn(b"must be an absolute path", result.stderr)


if __name__ == "__main__":
    unittest.main()
