import io
import json
import os
import tempfile
import unittest
from datetime import date, datetime, timezone
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError

from sync_marathon_events import sync, validate_snapshot


FIXTURE = Path(__file__).resolve().parents[1] / "src/test/resources/marathon/synthetic_calendar.json"
TODAY = date(2026, 11, 21)
NOW = datetime(2026, 11, 21, 5, 30, tzinfo=timezone.utc)
LIST_URL = "https://calendar.example/"
EVENT_URL = "https://calendar.example/events/123"
AIMS_INDEX = "https://aims-worldrunning.org/countries/22.html"
AIMS_RACE = "https://aims-worldrunning.org/races/123.html"
AIMS_LIST = f"""<h3><a href="{AIMS_RACE}">Example Marathon</a></h3>
    <p><em>Next confirmed event: Sun 6 December 2026 <i><a href="/events/1.ics">icon</a></i></em></p>"""
AIMS_DETAIL = f"""<h1>Example Marathon</h1><h2><a href="{AIMS_INDEX}">China</a> | M | Full member</h2>
    <h3>Forthcoming events</h3><time datetime="2026-12-06">Sun 6 December 2026</time>
    <h3>Past events</h3><time datetime="2025-12-07">Sun 7 December 2025</time>"""


def listing(day=6):
    return f"""<main><a href="/events/123"><h3>2026示例半程马拉松</h3>
                <span>2026年12月{day:02}日</span><span>示例省・示例市</span></a></main>"""


def details(day=6, country="中国大陆"):
    return f"""<main><h1><a href="/organizer">2026示例半程马拉松</a></h1>
                <p>比赛日期</p><p>2026年12月{day:02}日</p>
                <p>比赛地点</p><p>示例省・示例市</p>
                <p>国家/地区</p><p>{country}</p></main>"""


class SyncMarathonEventsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        base = Path(self.directory.name)
        self.seed = base / "seed.json"
        seed = json.loads(FIXTURE.read_text(encoding="utf-8"))
        seed["events"][0]["status"] = "PLANNED"
        seed["events"][0]["source"]["url"] = EVENT_URL
        self.seed.write_text(json.dumps(seed), encoding="utf-8")
        self.output = base / "snapshot.json"
        self.config = base / "source.json"
        self.config.write_text(json.dumps({
            "seed": self.seed.name,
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

    def sync(self, cards, page, dry_run=False):
        def fetch(url):
            if url == LIST_URL:
                return cards
            if url == EVENT_URL and page is not None:
                return page
            raise OSError("Synthetic source unavailable")

        return sync(self.config, self.output, TODAY, NOW, dry_run, fetch)

    def test_shared_fixture_and_atomic_idempotent_publish(self):
        self.assertEqual(validate_snapshot(json.loads(FIXTURE.read_text(encoding="utf-8")))["schema_version"], 1)
        self.sync(listing(), details(), dry_run=True)
        self.assertFalse(self.output.exists())
        self.sync(listing(), details())
        before = self.output.read_bytes()
        self.assertEqual(self.output.stat().st_mode & 0o777, 0o644)
        self.sync(listing(), details())
        self.assertEqual(self.output.read_bytes(), before)

        self.sync(listing(9), details(9))
        events = json.loads(self.output.read_text(encoding="utf-8"))["events"]
        self.assertEqual([(event["event_id"], event["race_date"]) for event in events],
                         [("fixture_half_2026", "2026-12-09")])
        self.assertEqual(events[0]["source"]["verified_at"], "2026-11-21T05:30:00Z")

    def test_failures_leave_previous_bytes_and_source_timestamp(self):
        self.sync(listing(), details())
        before = self.output.read_bytes()
        for cards, page in [("<main></main>", details()), (listing(), None), (listing(8), details(9)),
                            (listing(), details(country="示例外国")),
                            (listing(), details().replace("示例省・示例市", "其他省・其他市"))]:
            with self.assertRaises(ValueError):
                self.sync(cards, page)
            self.assertEqual(self.output.read_bytes(), before)

    def test_forbidden_page_keeps_verified_editions_without_extending_coverage(self):
        config = json.loads(self.config.read_text())
        config["max_pages"] = 2
        self.config.write_text(json.dumps(config))
        seed = json.loads(self.seed.read_text())
        seed["coverage_through"] = "2026-12-06"
        self.seed.write_text(json.dumps(seed))
        for blocked in (LIST_URL, LIST_URL + "?page=2"):
            def fetch(url):
                if url == blocked:
                    raise HTTPError(url, 403, "Forbidden", {}, None)
                return details(9) if url == EVENT_URL else listing(9)

            result = sync(self.config, self.output, TODAY, NOW, True, fetch)
            self.assertEqual(result["events"][0]["race_date"], "2026-12-09")
            self.assertEqual(result["coverage_through"], "2026-12-06")

    def test_cloudflare_ip_denial_stops_before_fanout_and_does_not_echo_body(self):
        config = json.loads(self.config.read_text())
        config["max_pages"] = 7
        self.config.write_text(json.dumps(config))
        calls = []

        def deny(request, timeout):
            calls.append(request.full_url)
            body = b'<span class="cf-error-code">1008</span> The owner has banned your IP address (private-marker)'
            raise HTTPError(request.full_url, 403, "Forbidden", {"Server": "cloudflare"}, io.BytesIO(body))

        with patch("urllib.request.OpenerDirector.open", side_effect=deny):
            with self.assertRaisesRegex(ValueError, "1008") as error:
                sync(self.config, self.output, TODAY, NOW, False)
        self.assertEqual(calls, [LIST_URL])
        self.assertNotIn("private-marker", str(error.exception))
        self.assertFalse(self.output.exists())

    def test_one_denied_detail_keeps_other_verified_results_and_cannot_mask_bad_data(self):
        def fetch(url):
            if url == LIST_URL:
                return listing(9) + listing(9).replace("/123", "/456")
            if url == LIST_URL + "events/456":
                raise HTTPError(url, 403, "Forbidden", {"Server": "cloudflare"},
                                io.BytesIO(b"Reference 1008"))
            return other_detail

        other_detail = details(9)
        result = sync(self.config, self.output, TODAY, NOW, True, fetch)
        self.assertEqual(result["events"][0]["race_date"], "2026-12-09")
        other_detail = details(8)
        with self.assertRaisesRegex(ValueError, "No selected calendar details"):
            sync(self.config, self.output, TODAY, NOW, True, fetch)

    def test_calendar_conflict_retains_verified_official_date(self):
        self.output.write_bytes(FIXTURE.read_bytes())
        before = self.output.read_bytes()
        self.sync(listing(9), details(9))
        self.assertEqual(json.loads(self.output.read_text(encoding="utf-8"))["events"],
                         json.loads(before)["events"])

    def test_new_official_schedule_takes_priority_over_later_verified_calendar(self):
        self.sync(listing(), details())
        updated = json.loads(FIXTURE.read_text(encoding="utf-8"))
        updated["events"][0]["race_date"] = "2026-12-12"
        self.seed.write_text(json.dumps(updated), encoding="utf-8")

        self.sync(listing(), details())
        event = json.loads(self.output.read_text(encoding="utf-8"))["events"][0]
        self.assertEqual(event["status"], "CONFIRMED")
        self.assertEqual(event["race_date"], "2026-12-12")

    def test_invalid_candidate_never_replaces_existing_snapshot(self):
        self.sync(listing(), details())
        before = self.output.read_bytes()
        config = json.loads(self.config.read_text())
        config["matches"][0]["distances"] = ["MARATHON", "MARATHON"]
        self.config.write_text(json.dumps(config), encoding="utf-8")
        with self.assertRaises(ValueError):
            self.sync(listing(), details())
        self.assertEqual(self.output.read_bytes(), before)

    def configure_aims(self, mode="aims_only"):
        config = json.loads(self.config.read_text())
        config["source_mode"] = mode
        config["matches"][0].update(aims_id=123, aims_name="Example Marathon", distances=["MARATHON"])
        self.config.write_text(json.dumps(config))

    def test_aims_only_uses_both_public_pages_and_attributes_new_edition(self):
        self.configure_aims()
        seed = json.loads(self.seed.read_text())
        seed["events"][0].update(year=2025, event_id="fixture_half_2025", race_date="2025-12-07",
                                 reg_deadline=None)
        self.seed.write_text(json.dumps(seed))
        pages = {AIMS_INDEX: AIMS_LIST, AIMS_RACE: AIMS_DETAIL}
        result = sync(self.config, self.output, TODAY, NOW, True, pages.__getitem__)
        self.assertEqual(len(result["events"]), 2)
        event = result["events"][1]
        self.assertEqual(event["race_date"], "2026-12-06")
        self.assertEqual(event["status"], "PLANNED")
        self.assertEqual(event["source"], {"organization": "AIMS", "url": AIMS_RACE,
                                           "verified_at": "2026-11-21T05:30:00Z"})

    def test_fallback_after_denial_or_timeout_but_not_after_primary_success(self):
        self.configure_aims("primary_with_aims")
        self.sync(listing(), details())
        before = self.output.read_bytes()
        for failure in [HTTPError(LIST_URL, 403, "Forbidden", {}, None), TimeoutError()]:
            def fetch(url):
                if url == LIST_URL:
                    raise failure
                return {AIMS_INDEX: AIMS_LIST, AIMS_RACE: AIMS_DETAIL}[url]

            result = sync(self.config, self.output, TODAY, NOW, True, fetch)
            self.assertEqual(result["events"], json.loads(before)["events"])

    def test_aims_cannot_refresh_snapshot_from_conflict_past_event_or_wrong_identity(self):
        self.configure_aims()
        self.output.write_bytes(FIXTURE.read_bytes())
        for index, detail in [
            (AIMS_LIST.replace("6 December", "13 December"), AIMS_DETAIL.replace("12-06", "12-13")
             .replace("6 December", "13 December")),
            (AIMS_LIST.replace("/123.html", "/999.html"), AIMS_DETAIL),
            (AIMS_LIST.replace("confirmed", "provisional"), AIMS_DETAIL),
            (AIMS_LIST, AIMS_DETAIL.replace("Forthcoming events", "Past events")),
            (AIMS_LIST, AIMS_DETAIL.replace("Example", "Other")),
            (AIMS_LIST, AIMS_DETAIL.replace("China", "Elsewhere")),
            (AIMS_LIST, AIMS_DETAIL.replace("| M |", "| H |")),
            (AIMS_LIST, AIMS_DETAIL.replace("2026-12-06", "2026-12-13")),
        ]:
            with self.subTest(index=index, detail=detail):
                with self.assertRaises(ValueError):
                    sync(self.config, self.output, TODAY, NOW, False,
                         {AIMS_INDEX: index, AIMS_RACE: detail}.__getitem__)
                self.assertEqual(self.output.read_bytes(), FIXTURE.read_bytes())

    def test_aims_invalid_config_or_unavailable_detail_never_publishes(self):
        self.configure_aims()
        config = json.loads(self.config.read_text())
        for invalid in ["https://other.example/", True, -1]:
            config["matches"][0]["aims_id"] = invalid
            self.config.write_text(json.dumps(config))
            with self.assertRaises(ValueError):
                sync(self.config, self.output, TODAY, NOW, False, lambda _: self.fail("unexpected fetch"))
        self.configure_aims()

        def unavailable(url):
            if url == AIMS_INDEX:
                return AIMS_LIST
            raise TimeoutError()

        with self.assertRaises(ValueError):
            sync(self.config, self.output, TODAY, NOW, False, unavailable)
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
