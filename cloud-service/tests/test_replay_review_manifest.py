import json

import pytest

from app.replay import load_manifest
from benchmarks.replay_review_manifest import draft_match_manifest


def test_draft_preserves_match_identity_and_keeps_recorder_labels_pending(tmp_path):
    inputs = []
    for index, initial_label in enumerate(("legit", "cheat")):
        path = tmp_path / f"rs-{index}.json"
        path.write_text(json.dumps({"session_id": f"rs-{index}", "player_key": f"player-{index}",
                                    "label": initial_label, "duration_nanos": 1_000_000_000,
                                    "dropped_events": 0, "events": []}), encoding="utf-8")
        inputs.append(path)

    draft = draft_match_manifest(inputs, tmp_path, "site-a", "match-0001")
    output = tmp_path / "review.json"
    output.write_text(json.dumps(draft), encoding="utf-8")

    identities = []
    assert load_manifest(output, identities=identities) == []
    assert {capture.match for capture in identities} == {"match-0001"}
    assert {capture.source_id for capture in identities} == {"rs-0", "rs-1"}
    assert all(entry["intervals"] == [] and entry["server_id"] == "site-a" for entry in draft["recordings"])
    with pytest.raises(ValueError, match="duplicate recording session"):
        draft_match_manifest([inputs[0], inputs[0]], tmp_path, "site-a", "match-0001")


def _enriched_recording(path, match_id):
    path.write_text(json.dumps({
        "schema_version": 2,
        "session_id": path.stem,
        "player_key": path.stem,
        "label": "legit",
        "duration_nanos": 1_000_000_000,
        "dropped_events": 0,
        "events": [],
        "metadata": {"server_id": "recorded-site", "match_id": match_id, "source_id": f"source-{path.stem}",
                     "recorded_at": "2026-11-30T00:00:00Z", "plugin_version": "test-plugin",
                     "server_version": "test-server", "client_version": "test-client"},
    }), encoding="utf-8")
    return path


def test_draft_reads_enriched_metadata_and_accepts_command_overrides(tmp_path):
    first = _enriched_recording(tmp_path / "first.json", "recorded-match")
    second = _enriched_recording(tmp_path / "second.json", "recorded-match")

    draft = draft_match_manifest([first, second], tmp_path)

    assert draft["recordings"][0] == {
        "path": first.name,
        "server_id": "recorded-site",
        "match_id": "recorded-match",
        "source_id": "source-first",
        "recorded_at": "2026-11-30T00:00:00Z",
        "plugin_version": "test-plugin",
        "server_version": "test-server",
        "client_version": "test-client",
        "intervals": [],
    }
    overridden = draft_match_manifest([first, second], tmp_path, "review-site", "review-match")
    assert {row["server_id"] for row in overridden["recordings"]} == {"review-site"}
    assert {row["match_id"] for row in overridden["recordings"]} == {"review-match"}
    assert {row["source_id"] for row in overridden["recordings"]} == {"source-first", "source-second"}


def test_draft_rejects_multiple_embedded_matches_and_missing_identifiers(tmp_path):
    first = _enriched_recording(tmp_path / "first.json", "first-match")
    second = _enriched_recording(tmp_path / "second.json", "second-match")
    legacy = tmp_path / "legacy.json"
    recording = json.loads(first.read_bytes())
    del recording["metadata"]
    del recording["schema_version"]
    legacy.write_text(json.dumps(recording), encoding="utf-8")

    with pytest.raises(ValueError, match="must share one server_id and match_id"):
        draft_match_manifest([first, second], tmp_path)
    with pytest.raises(ValueError, match="requires server_id.*--server-id"):
        draft_match_manifest([legacy], tmp_path)


@pytest.mark.parametrize("with_server_id", [False, True])
def test_draft_preserves_all_detected_matches_and_infers_a_sole_primary(tmp_path, with_server_id):
    multi = _enriched_recording(tmp_path / "multi.json", None)
    sole = _enriched_recording(tmp_path / "sole.json", None)
    for path, match_ids in ((multi, ("match-one", "match-two")), (sole, ("match-two",))):
        trace = json.loads(path.read_bytes())
        if not with_server_id:
            del trace["metadata"]["server_id"]
        trace["events"] = [{"kind": "attack", "segment": "connection", "sequence": index,
                            "elapsed_nanos": index, "match_id": match_id}
                           for index, match_id in enumerate(match_ids, start=1)]
        path.write_text(json.dumps(trace), encoding="utf-8")

    draft = draft_match_manifest([multi, sole], tmp_path)

    first, second = draft["recordings"]
    assert "match_id" not in first and first["match_ids"] == ["match-one", "match-two"]
    assert second["match_id"] == "match-two" and second["match_ids"] == ["match-two"]
    assert first["intervals"] == second["intervals"] == []
    assert ("server_id" in first) == ("server_id" in second) == with_server_id
    with pytest.raises(ValueError, match="requires server_id.*--server-id"):
        draft_match_manifest([multi], tmp_path, server_id=" ")
