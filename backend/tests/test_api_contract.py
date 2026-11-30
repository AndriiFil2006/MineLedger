"""The Minecraft client's HTTP tests deserialize shared/fixtures/api_responses; the API must return exactly those bodies."""

from __future__ import annotations

import json
import os

import pytest

from mineledger_api.config import REPOSITORY_ROOT

FIXTURES = REPOSITORY_ROOT / "shared" / "fixtures" / "api_responses"
MANIFEST = json.loads((FIXTURES / "manifest.json").read_text(encoding="utf-8"))


def test_manifest_lists_every_fixture_file():
    assert MANIFEST["fixture_version"] == 1
    listed = {entry["file"] for entry in MANIFEST["responses"]}
    assert listed == {path.name for path in FIXTURES.glob("*.json")} - {"manifest.json"}


@pytest.mark.parametrize("entry", MANIFEST["responses"], ids=lambda entry: entry["path"])
def test_api_returns_the_shared_fixture(client, entry):
    response = client.get(entry["path"])
    assert response.status_code == 200
    if os.environ.get("MINELEDGER_WRITE_FIXTURES"):  # regenerate after an intentional change, then review the diff
        compact = json.dumps(response.json(), separators=(",", ":"), ensure_ascii=False)  # the form the files are kept in
        (FIXTURES / entry["file"]).write_text(compact, encoding="utf-8")
    assert response.json() == json.loads((FIXTURES / entry["file"]).read_text(encoding="utf-8"))
