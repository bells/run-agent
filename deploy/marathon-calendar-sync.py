#!/usr/bin/env python3
"""Refresh and publish the public marathon calendar snapshot RunAgent serves."""

import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import stat
import sys


SCRIPTS = Path(__file__).resolve().parents[1] / "scripts"
sys.path.insert(0, str(SCRIPTS))

from sync_marathon_events import (CONFIG_PATH, MAX_BYTES, SHANGHAI, CalendarAccessDenied, atomic_publish,
                                  build_snapshot, fetch_html, reject_duplicate_properties, require,
                                  validate_snapshot, write_lock)


SNAPSHOT_NAME = "marathon_events.json"
PREVIOUS_NAME = ".marathon_events.previous.json"


def output_directory():
    release = Path(os.environ.get("RUN_AGENT_DEPLOY_DIR") or Path.home() / ".local/share/run-agent")
    require(release.is_absolute(), "RUN_AGENT_DEPLOY_DIR must be an absolute path")
    directory = release.resolve(strict=True) / "marathon-data"
    info = directory.lstat()
    require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid(),
            "marathon-data must be a directory owned by the deployment user")
    return directory


def require_regular_path(path):
    try:
        mode = path.lstat().st_mode
    except FileNotFoundError:
        return
    require(stat.S_ISREG(mode), f"{path.name} must be a regular file")


def validate(data):
    require(0 < len(data) <= MAX_BYTES, "Calendar snapshot exceeds size limit or is empty")
    validate_snapshot(json.loads(data.decode("utf-8"), object_pairs_hook=reject_duplicate_properties))
    return data


def read_snapshot(path):
    with path.open("rb") as file:
        return validate(file.read(MAX_BYTES + 1))


def publish(path, data):
    atomic_publish(path, data)
    # Persist the directory entry so a crash cannot bring the replaced snapshot back.
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def refresh(dry_run=False, rollback=False, fetch=fetch_html):
    directory = output_directory()
    output = directory / SNAPSHOT_NAME
    previous = directory / PREVIOUS_NAME
    require_regular_path(directory / f".{output.name}.lock")

    # Share the live output lock with direct invocations of the sync script.
    with write_lock(output):
        require_regular_path(output)
        require_regular_path(previous)
        if rollback:
            require(previous.is_file(), "No previous calendar snapshot to restore")
            publish(output, read_snapshot(previous))
            print("Restored the previous calendar snapshot.")
            return None

        old = read_snapshot(output) if output.is_file() else None
        now = datetime.now(timezone.utc)
        try:
            candidate = build_snapshot(CONFIG_PATH, output, now.astimezone(SHANGHAI).date(), now, fetch)
        except CalendarAccessDenied as error:
            if dry_run or old is None:
                raise
            print(f"SKIPPED: {error}; keeping the validated calendar snapshot unchanged.")
            return None
        data = validate((json.dumps(candidate, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))
        if dry_run:
            print(f"Validated {len(candidate['events'])} editions through {candidate['coverage_through']}.")
            return data
        # The previous copy is saved before the live one is replaced, so a bad edition can be undone.
        if old is not None:
            publish(previous, old)
        publish(output, data)
        print(f"Published {len(candidate['events'])} editions through {candidate['coverage_through']}.")
        return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--dry-run", action="store_true", help="Validate the candidate without publishing")
    action.add_argument("--rollback", action="store_true", help="Restore the previous snapshot")
    args = parser.parse_args()
    try:
        data = refresh(args.dry_run, args.rollback)
    except BlockingIOError:
        parser.exit(1, "Another calendar snapshot operation is running.\n")
    except (OSError, ValueError, LookupError, TypeError) as error:
        parser.exit(1, f"Calendar snapshot operation failed: {error}\n")


if __name__ == "__main__":
    main()
