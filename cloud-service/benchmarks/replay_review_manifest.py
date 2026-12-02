"""Create a pending-review manifest for recorded matches."""

from __future__ import annotations

import argparse
import json
from os.path import relpath
from pathlib import Path

from app.replay import _recording_entry, _recording_matches, _trace_episodes


def draft_match_manifest(recordings: list[Path], output_dir: Path, server_id: str | None = None,
                         match_id: str | None = None) -> dict:
    if not recordings:
        raise ValueError("at least one recording is required")
    entries = []
    capture_ids = set()
    overrides = {key: value for key, value in (("server_id", server_id), ("match_id", match_id)) if value is not None}
    matches = set()
    servers = set()
    has_detected_matches = False
    for path in recordings:
        trace = json.loads(path.read_bytes())
        capture_id = trace["session_id"]
        if not isinstance(capture_id, str) or not capture_id or capture_id in capture_ids:
            raise ValueError(f"invalid or duplicate recording session in {path}")
        if not isinstance(trace["player_key"], str) or not trace["player_key"].strip():
            raise ValueError(f"recording is missing a stable player key: {path}")
        entry = _recording_entry(trace, {**overrides, "intervals": []})
        primary, match_ids = _recording_matches(trace, entry)
        if match_ids:
            has_detected_matches = True
            entry["match_ids"] = list(match_ids)
        if "match_id" in entry or len(match_ids) == 1:
            entry["match_id"] = primary
        if "server_id" in entry or not match_ids:
            recorded_server = entry.get("server_id")
            if not isinstance(recorded_server, str) or not recorded_server.strip():
                raise ValueError(f"{path} requires server_id in recording metadata or --server-id")
            entry["server_id"] = recorded_server.strip()
            servers.add(entry["server_id"])
        if not match_ids and "match_id" not in entry:
            raise ValueError(f"{path} requires match_id in recording metadata or --match-id")
        matches.add(primary)
        entry.setdefault("source_id", capture_id)
        _trace_episodes(trace, entry)
        capture_ids.add(capture_id)
        absolute = path.resolve()
        try:
            stored_path = Path(relpath(absolute, output_dir.resolve())).as_posix()
        except ValueError:
            # A recording on another Windows drive has no relative path.
            stored_path = absolute.as_posix()
        entries.append({"path": stored_path, **entry})
    if len(servers) > 1 or (not has_detected_matches and len(matches) != 1):
        raise ValueError("recordings must share one server_id and match_id unless match IDs are recorded automatically")
    return {"recordings": entries}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server-id", help="override the server ID in recording metadata")
    parser.add_argument("--match-id", help="override the match ID in recording metadata")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("recordings", type=Path, nargs="+")
    args = parser.parse_args()
    try:
        draft = draft_match_manifest(args.recordings, args.out.parent, args.server_id, args.match_id)
        formatted = json.dumps(draft, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
        with args.out.open("x", encoding="utf-8") as stream:
            stream.write(formatted)
    except (OSError, KeyError, TypeError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
