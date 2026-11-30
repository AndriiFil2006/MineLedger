"""Real submission and progress responses that the Minecraft client's tests deserialize.

`shared/fixtures/api_progress/` holds the bodies this scenario produces, with the values that differ on
every run (attempt IDs and timestamps) replaced by fixed ones. The API must still return exactly those
bodies; the Java side parses the same files (`OnlineProgressJsonTest`). After an intentional change to a
response shape, regenerate with `MINELEDGER_WRITE_FIXTURES=1 python -m pytest tests/test_progress_contract.py
tests/test_api_contract.py` and review the diff.
"""

from __future__ import annotations

import json
import os

from mineledger_api.config import REPOSITORY_ROOT
from tests.test_auth import api, bearer, idp  # noqa: F401 - pytest fixtures
from tests.test_progress import ASSIGNMENT, BOOKS, CORRECT, LANTERNS, PARTIAL, SETTLEMENT, SHOVELS, WRONG

FIXTURES = REPOSITORY_ROOT / "shared" / "fixtures" / "api_progress"
FIXED_ID = "00000000-0000-4000-8000-000000000000"
FIXED_TIME = "2026-01-01T00:00:00Z"
VOLATILE = {"attempt_id": FIXED_ID, "submitted_at": FIXED_TIME, "completed_at": FIXED_TIME}


def normalized(value):
    if isinstance(value, dict):
        return {key: (VOLATILE[key] if key in VOLATILE and child is not None else normalized(child)) for key, child in value.items()}
    if isinstance(value, list):
        return [normalized(child) for child in value]
    return value


def scenario(api, idp) -> dict[str, dict]:
    """One student from nothing to a completed assignment and a Recharge answer, capturing each response."""
    headers = bearer(idp.token("contract-student"))
    keys = iter(f"contract-key-{number:08d}" for number in range(100))

    def submit(question, option, kind="submissions", key=None):
        response = api.post(
            f"/api/v1/questions/{question}/{kind}", json={"selected_option_id": option},
            headers={**headers, "Idempotency-Key": key or next(keys)},
        )
        return response.json()

    bodies = {"progress_new": api.get("/api/v1/progress", headers=headers).json()}
    bodies["submission_incorrect"] = submit(SHOVELS, WRONG[SHOVELS])
    bodies["submission_correct"] = submit(SHOVELS, CORRECT[SHOVELS], key="contract-replay-key-1")
    bodies["submission_replayed"] = submit(SHOVELS, CORRECT[SHOVELS], key="contract-replay-key-1")
    bodies["submission_invalid_option"] = submit(BOOKS, "nope")
    bodies["submission_locked"] = submit(SETTLEMENT, CORRECT[SETTLEMENT])
    bodies["submission_completes_concept"] = submit(BOOKS, CORRECT[BOOKS])
    bodies["assignment_progress_partial"] = api.get(f"/api/v1/progress/assignments/{ASSIGNMENT}", headers=headers).json()
    bodies["recharge_locked"] = submit(SHOVELS, CORRECT[SHOVELS], kind="recharge-submissions")
    submit(SETTLEMENT, CORRECT[SETTLEMENT])
    bodies["submission_completes_assignment"] = submit(PARTIAL, CORRECT[PARTIAL])
    bodies["submission_recharge"] = submit(LANTERNS, CORRECT[LANTERNS], kind="recharge-submissions")
    bodies["progress_completed"] = api.get("/api/v1/progress", headers=headers).json()
    bodies["unauthenticated"] = api.get("/api/v1/progress").json()
    return {name: normalized(body) for name, body in bodies.items()}


def test_submission_and_progress_responses_match_the_shared_fixtures(api, idp):
    bodies = scenario(api, idp)
    if os.environ.get("MINELEDGER_WRITE_FIXTURES"):
        FIXTURES.mkdir(parents=True, exist_ok=True)
        for stale in FIXTURES.glob("*.json"):
            stale.unlink()
        for name, body in bodies.items():
            (FIXTURES / f"{name}.json").write_text(json.dumps(body, indent=2) + "\n", encoding="utf-8")
    assert {path.stem for path in FIXTURES.glob("*.json")} == set(bodies)
    for name, body in bodies.items():
        assert body == json.loads((FIXTURES / f"{name}.json").read_text(encoding="utf-8")), name


def test_the_fixtures_show_the_rewards_they_are_named_for(api, idp):
    bodies = scenario(api, idp)
    assert (bodies["submission_correct"]["credit_earned"], bodies["submission_correct"]["xp_awarded"]) == (True, 0)
    assert bodies["submission_replayed"] == {**bodies["submission_correct"], "replayed": True}
    completes = bodies["submission_completes_concept"]
    assert (completes["concept_completed"], completes["total_xp"]) == (True, 20)
    assert bodies["submission_completes_assignment"]["assignment"]["status"] == "completed"
    recharge = bodies["submission_recharge"]
    assert (recharge["mode"], recharge["xp_awarded"], recharge["total_xp"]) == ("recharge", 0, 40)
    assert bodies["progress_completed"]["total_xp"] == 40
    assert all("detail" in bodies[name] for name in ("submission_locked", "recharge_locked", "unauthenticated"))
