"""User profiles and onboarding (Milestone 14A).

The loopback identity provider from `test_auth` also answers OpenID Connect UserInfo, so the backend's
real lookup runs: `idp.people[subject]` is what the provider says about a person.
"""

from __future__ import annotations

import json
import os
import threading
import uuid
from concurrent.futures import ThreadPoolExecutor

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session, sessionmaker

from mineledger_api import auth, profiles
from mineledger_api.auth import AuthUnavailable, UserInfoClient, get_token_verifier, get_userinfo_client
from mineledger_api.config import REPOSITORY_ROOT
from mineledger_api.db import get_session
from mineledger_api.main import create_app
from mineledger_api.models import Profile
from mineledger_api.users import get_or_create_user, set_active, set_role
from tests.test_auth import ME, TEACHER_ONLY, api, bearer, idp  # noqa: F401 - pytest fixtures
from tests.test_progress import BOOKS, CORRECT, PROGRESS, SHOVELS, post

PROFILE = "/api/v1/users/me/profile"
FIXTURES = REPOSITORY_ROOT / "shared" / "fixtures" / "api_profile"
FIXED_TIME = "2026-01-01T00:00:00Z"
ALEX = {"name": "Alex Rivera", "email": "alex@school.example", "email_verified": True}


def read(api, idp, subject: str):
    return api.get(PROFILE, headers=bearer(idp.token(subject)))


def save(api, idp, subject: str, name, /, **extra):
    return api.put(PROFILE, json={"display_name": name, **extra}, headers=bearer(idp.token(subject)))


def rows(session: Session) -> list[tuple]:
    session.rollback()
    return session.execute(text(
        "SELECT u.subject, p.display_name, p.verified_email, p.onboarding_completed_at IS NOT NULL "
        "FROM user_profiles p JOIN users u ON u.id = p.user_id ORDER BY u.subject"
    )).all()


# --- New students -----------------------------------------------------------------------------------


def test_a_new_student_is_offered_the_providers_name_and_verified_email_then_onboards(api, idp, session):
    idp.people["alex"] = ALEX
    before = read(api, idp, "alex")
    assert before.status_code == 200
    assert before.json() == {
        "display_name": None, "verified_email": "alex@school.example", "onboarding_completed": False,
        "suggested_display_name": "Alex Rivera", "updated_at": None,
    }
    assert rows(session) == [], "reading a profile creates nothing"

    saved = save(api, idp, "alex", "  Alex   R. ")
    assert saved.status_code == 200
    body = saved.json()
    assert (body["display_name"], body["verified_email"], body["onboarding_completed"]) == ("Alex R.", "alex@school.example", True)
    assert body["suggested_display_name"] is None and body["updated_at"]
    assert read(api, idp, "alex").json() == body
    assert rows(session) == [("alex", "Alex R.", "alex@school.example", True)]
    assert api.get(ME, headers=bearer(idp.token("alex"))).json()["role"] == "student"


def test_onboarding_needs_no_email_and_no_provider_name(api, idp, session):
    """A student whose provider account has nothing but a subject can still onboard."""
    assert read(api, idp, "anon").json() == {
        "display_name": None, "verified_email": None, "onboarding_completed": False,
        "suggested_display_name": None, "updated_at": None,
    }
    assert save(api, idp, "anon", "Sam").json()["verified_email"] is None
    assert rows(session) == [("anon", "Sam", None, True)]


def test_a_completed_profile_is_served_without_asking_the_provider_again(api, idp):
    idp.people["alex"] = ALEX
    save(api, idp, "alex", "Alex")
    asked = idp.userinfo_requests
    for _ in range(3):
        assert read(api, idp, "alex").json()["onboarding_completed"] is True
    assert idp.userinfo_requests == asked


# --- Existing users and progress --------------------------------------------------------------------


def test_a_student_with_earlier_progress_onboards_and_keeps_all_of_it(api, idp, session):
    for question in (SHOVELS, BOOKS):
        assert post(api, "veteran", question, CORRECT[question], idp=idp).status_code == 200
    headers = bearer(idp.token("veteran"))
    progress_before = api.get(PROGRESS, headers=headers).json()
    account_before = api.get(ME, headers=headers).json()
    stored = "SELECT (SELECT count(*) FROM question_attempts), (SELECT count(*) FROM question_credits), (SELECT count(*) FROM concept_completions)"
    counts_before = session.execute(text(stored)).one()
    assert progress_before["total_xp"] == 20

    assert read(api, idp, "veteran").json()["onboarding_completed"] is False
    assert save(api, idp, "veteran", "Veteran").status_code == 200

    assert api.get(PROGRESS, headers=headers).json() == progress_before
    assert api.get(ME, headers=headers).json() == account_before
    session.rollback()
    assert session.execute(text(stored)).one() == counts_before == (2, 2, 1)
    # ...and graded work carries on exactly as before.
    assert post(api, "veteran", "payables.shovels_settlement", CORRECT["payables.shovels_settlement"], idp=idp).json()["credit_earned"]


def test_a_returning_user_can_rename_themselves_and_stays_onboarded(api, idp, session):
    first = save(api, idp, "alex", "Alex").json()
    session.rollback()
    completed_at = session.scalars(text("SELECT onboarding_completed_at FROM user_profiles")).one()
    second = save(api, idp, "alex", "Alexandra").json()
    assert (second["display_name"], second["onboarding_completed"]) == ("Alexandra", True)
    assert second["updated_at"] > first["updated_at"]
    session.rollback()
    assert session.scalars(text("SELECT onboarding_completed_at FROM user_profiles")).one() == completed_at
    assert rows(session) == [("alex", "Alexandra", None, True)]


def test_a_profile_survives_a_server_restart(api, idp, clean_db):
    idp.people["alex"] = ALEX
    saved = save(api, idp, "alex", "Alex").json()

    factory = sessionmaker(bind=clean_db)

    def override():
        with factory() as request_session:
            yield request_session

    restarted = create_app()
    restarted.dependency_overrides[get_session] = override
    restarted.dependency_overrides[get_token_verifier] = lambda: idp.verifier()
    restarted.dependency_overrides[get_userinfo_client] = lambda: idp.userinfo_client()
    with TestClient(restarted) as again:
        assert again.get(PROFILE, headers=bearer(idp.token("alex"))).json() == saved


# --- Teachers and roles -----------------------------------------------------------------------------


def test_an_approved_teacher_onboards_and_stays_a_teacher(api, idp, session):
    headers = bearer(idp.token("teacher-1"))
    teacher = uuid.UUID(api.get(ME, headers=headers).json()["id"])
    set_role(session, teacher, "teacher")

    assert read(api, idp, "teacher-1").json()["onboarding_completed"] is False
    assert save(api, idp, "teacher-1", "Ms. Okafor").json()["onboarding_completed"] is True
    assert api.get(ME, headers=headers).json()["role"] == "teacher"
    assert api.get(TEACHER_ONLY, headers=headers).status_code == 200


def test_onboarding_never_makes_anyone_a_teacher(api, idp, session):
    assert save(api, idp, "student-1", "Teacher").status_code == 200
    assert save(api, idp, "student-1", "Professor Admin (teacher)").status_code == 200
    headers = bearer(idp.token("student-1"))
    assert api.get(ME, headers=headers).json()["role"] == "student"
    assert api.get(TEACHER_ONLY, headers=headers).status_code == 403
    session.rollback()
    assert session.execute(text("SELECT role, role_changed_at FROM users")).all() == [("student", None)]


@pytest.mark.parametrize("extra", [
    {"role": "teacher"},
    {"account_type": "teacher"},
    {"is_teacher": True},
    {"id": "6f1d2c3b-4a59-4e7f-8a1b-2c3d4e5f6a7b"},
    {"user_id": "6f1d2c3b-4a59-4e7f-8a1b-2c3d4e5f6a7b"},
    {"verified_email": "boss@school.example"},
    {"email": "boss@school.example", "email_verified": True},
    {"onboarding_completed": True},
    {"subject": "auth0|someone-else"},
])
def test_a_request_can_assert_nothing_but_a_display_name(api, idp, session, extra):
    """A role, an ID or an email in the body is refused outright rather than silently dropped."""
    response = save(api, idp, "sneaky", "Sneaky", **extra)
    assert response.status_code == 422
    assert rows(session) == []
    assert api.get(ME, headers=bearer(idp.token("sneaky"))).json()["role"] == "student"


def test_role_claims_headers_and_query_parameters_change_nothing(api, idp, session):
    token = idp.token("sneaky", role="teacher", roles=["teacher"], email="boss@school.example", email_verified=True, name="Head Teacher")
    victim = uuid.UUID(api.get(ME, headers=bearer(idp.token("victim"))).json()["id"])
    response = api.put(
        f"{PROFILE}?role=teacher&user_id={victim}", json={"display_name": "Sneaky"},
        headers={**bearer(token), "X-Role": "teacher", "X-User-Id": str(victim), "X-Verified-Email": "boss@school.example"},
    )
    assert response.status_code == 200
    # Claims inside the access token are not a profile source either: only the provider's UserInfo answer is.
    assert response.json()["verified_email"] is None
    assert rows(session) == [("sneaky", "Sneaky", None, True)]
    assert session.execute(text("SELECT DISTINCT role FROM users")).scalars().all() == ["student"]


# --- Authentication ---------------------------------------------------------------------------------


@pytest.mark.parametrize("method", ["get", "put"])
def test_a_profile_needs_a_valid_token(api, idp, session, method):
    for headers in ({}, bearer("garbage"), bearer(idp.token("alex", exp=1)), bearer(idp.token("alex", key=idp.other_key))):
        response = api.request(method, PROFILE, json={"display_name": "Alex"}, headers=headers)
        assert response.status_code == 401
        assert response.json() == {"detail": "Not authenticated"}
    assert rows(session) == []
    assert session.scalar(text("SELECT count(*) FROM users")) == 0


def test_a_disabled_account_can_neither_read_nor_save_a_profile(api, idp, session):
    user_id = uuid.UUID(api.get(ME, headers=bearer(idp.token("alex"))).json()["id"])
    save(api, idp, "alex", "Alex")
    set_active(session, user_id, False)
    assert read(api, idp, "alex").status_code == 403
    assert save(api, idp, "alex", "Changed").status_code == 403
    assert rows(session) == [("alex", "Alex", None, True)]


def test_profiles_fail_closed_when_authentication_is_not_configured(client, idp):
    client.app.dependency_overrides[get_token_verifier] = lambda: None
    assert client.get(PROFILE, headers=bearer(idp.token("alex"))).status_code == 503
    assert client.put(PROFILE, json={"display_name": "Alex"}, headers=bearer(idp.token("alex"))).status_code == 503


def test_users_are_isolated_from_one_another(api, idp, session):
    idp.people["alex"] = ALEX
    idp.people["sam"] = {"name": "Sam Lee", "email": "sam@school.example", "email_verified": True}
    alex = uuid.UUID(api.get(ME, headers=bearer(idp.token("alex"))).json()["id"])
    save(api, idp, "alex", "Alex")
    assert read(api, idp, "sam").json()["suggested_display_name"] == "Sam Lee"
    assert read(api, idp, "sam").json()["display_name"] is None
    save(api, idp, "sam", "Sam")
    save(api, idp, "sam", "Samantha")

    assert read(api, idp, "alex").json()["display_name"] == "Alex"
    assert read(api, idp, "alex").json()["verified_email"] == "alex@school.example"
    assert rows(session) == [("alex", "Alex", "alex@school.example", True), ("sam", "Samantha", "sam@school.example", True)]
    # There is no way to name another account: every such address simply does not exist.
    for path in (f"/api/v1/users/{alex}/profile", f"/api/v1/users/{alex}", "/api/v1/profiles", f"/api/v1/profiles/{alex}"):
        for method in ("get", "put", "patch", "delete"):
            assert api.request(method, path, json={"display_name": "Hacked"}, headers=bearer(idp.token("sam"))).status_code in (404, 405)
    for method in ("post", "patch", "delete"):
        assert api.request(method, PROFILE, json={"display_name": "x"}, headers=bearer(idp.token("sam"))).status_code == 405
    assert read(api, idp, "alex").json()["display_name"] == "Alex"


# --- Display names ----------------------------------------------------------------------------------


@pytest.mark.parametrize(("name", "reason"), [
    ("", "Enter a display name."),
    ("     ", "Enter a display name."),
    ("  ", "Enter a display name."),
    ("x" * 41, "at most 40 characters"),
    ("Alex\nRivera", "line breaks or control characters"),
    ("Alex\tRivera", "line breaks or control characters"),
    ("Alex\u0000", "line breaks or control characters"),
    ("Alex\u001b[31m", "line breaks or control characters"),
    ("‮Alex", "line breaks or control characters"),  # right-to-left override
    ("Alex Rivera", "line breaks or control characters"),
    ("§kAlex", "line breaks or control characters"),  # private use
    ("---", "at least one letter or number"),
    ("‍", "at least one letter or number"),
    ("\U0001f600", "at least one letter or number"),
])
def test_unacceptable_display_names_are_refused_with_a_sentence_for_the_player(api, idp, session, name, reason):
    response = save(api, idp, "alex", name)
    assert response.status_code == 422
    assert isinstance(response.json()["detail"], str) and reason in response.json()["detail"]
    assert rows(session) == []


@pytest.mark.parametrize("body", [{}, {"display_name": None}, {"display_name": 7}, {"display_name": ["Alex"]}, {"display_name": "x" * 201}, []])
def test_malformed_bodies_are_refused(api, idp, session, body):
    assert api.put(PROFILE, json=body, headers=bearer(idp.token("alex"))).status_code == 422
    assert rows(session) == []


@pytest.mark.parametrize(("typed", "stored"), [
    ("Al", "Al"),
    ("X", "X"),
    ("x" * 40, "x" * 40),
    ("  María   José  ", "María José"),
    ("José", "José"),  # combining accent: stored composed (NFC)
    ("李小龙", "李小龙"),
    ("O'Brien-Smith Jr.", "O'Brien-Smith Jr."),
    ("Player 2 \U0001f600", "Player 2 \U0001f600"),
    ("<b>Robert'); DROP TABLE users;--", "<b>Robert'); DROP TABLE users;--"),
])
def test_acceptable_display_names_are_stored_trimmed_and_normalized(api, idp, session, typed, stored):
    assert save(api, idp, "alex", typed).json()["display_name"] == stored
    assert rows(session) == [("alex", stored, None, True)]
    assert session.scalar(text("SELECT count(*) FROM users")) == 1


def test_an_invalid_rename_leaves_the_saved_profile_alone(api, idp, session):
    save(api, idp, "alex", "Alex")
    assert save(api, idp, "alex", "   ").status_code == 422
    assert rows(session) == [("alex", "Alex", None, True)]


# --- Verified email ---------------------------------------------------------------------------------


@pytest.mark.parametrize("claims", [
    {"email": "a@b.example"},
    {"email": "a@b.example", "email_verified": False},
    {"email": "a@b.example", "email_verified": "true"},
    {"email": "a@b.example", "email_verified": 1},
    {"email": "a@b.example", "email_verified": None},
    {"email_verified": True},
    {"email": None, "email_verified": True},
    {"email": ["a@b.example"], "email_verified": True},
    {"email": "not-an-address", "email_verified": True},
    {"email": "@b.example", "email_verified": True},
    {"email": "a@b.example\nBcc: x@y.example", "email_verified": True},
    {"email": "a" * 320 + "@b.example", "email_verified": True},
    None,
    {},
])
def test_an_email_counts_only_when_the_provider_says_it_is_verified(claims):
    assert profiles.verified_email(claims) is None


def test_a_verified_email_is_kept_as_the_provider_gives_it():
    assert profiles.verified_email({"email": " Alex@School.Example ", "email_verified": True}) == "Alex@School.Example"


def test_an_unverified_email_is_neither_shown_nor_stored(api, idp, session):
    idp.people["alex"] = {"name": "Alex", "email": "alex@school.example", "email_verified": False}
    assert read(api, idp, "alex").json()["verified_email"] is None
    assert save(api, idp, "alex", "Alex").json()["verified_email"] is None
    assert "alex@school.example" not in str(rows(session))


def test_saving_again_follows_the_providers_current_answer(api, idp, session):
    idp.people["alex"] = ALEX
    assert save(api, idp, "alex", "Alex").json()["verified_email"] == "alex@school.example"
    idp.people["alex"] = {**ALEX, "email": "new@school.example"}
    assert read(api, idp, "alex").json()["verified_email"] == "alex@school.example", "refreshed on save, not on every read"
    assert save(api, idp, "alex", "Alex").json()["verified_email"] == "new@school.example"
    idp.people["alex"] = {**ALEX, "email_verified": False}
    assert save(api, idp, "alex", "Alex").json()["verified_email"] is None


@pytest.mark.parametrize("status", [401, 302, 404, 500])
def test_a_provider_that_cannot_be_asked_never_blocks_onboarding_or_erases_an_email(api, idp, session, status):
    idp.people["alex"] = ALEX
    idp.people["sam"] = ALEX
    save(api, idp, "alex", "Alex")
    idp.userinfo_status = status

    fresh = read(api, idp, "sam")
    assert fresh.status_code == 200
    assert (fresh.json()["verified_email"], fresh.json()["suggested_display_name"]) == (None, None)
    assert save(api, idp, "sam", "Sam").json() | {"updated_at": None} == {
        "display_name": "Sam", "verified_email": None, "onboarding_completed": True, "suggested_display_name": None, "updated_at": None,
    }
    renamed = save(api, idp, "alex", "Alexandra")
    assert renamed.status_code == 200
    assert renamed.json()["verified_email"] == "alex@school.example", "an email already verified is kept when the provider is silent"


def test_an_answer_about_a_different_subject_is_not_used(api, idp, session):
    idp.people["alex"] = ALEX
    idp.userinfo_subject = "someone-else"
    assert read(api, idp, "alex").json()["suggested_display_name"] is None
    assert save(api, idp, "alex", "Alex").json()["verified_email"] is None

    client = idp.userinfo_client()
    with pytest.raises(AuthUnavailable, match="different user"):
        client.fetch(idp.token("alex"), "alex")
    idp.userinfo_subject = None
    assert client.fetch(idp.token("alex"), "alex")["email"] == "alex@school.example"


def test_userinfo_must_be_reached_over_https_when_the_issuer_is(monkeypatch):
    document = {"issuer": "https://idp.test/", "userinfo_endpoint": "http://idp.test/userinfo"}
    monkeypatch.setattr(auth, "_discovery_document", lambda issuer, timeout: document)
    with pytest.raises(AuthUnavailable, match="usable userinfo endpoint"):
        UserInfoClient("https://idp.test/").fetch("token", "alex")
    for missing in ({"issuer": "https://idp.test/"}, {"issuer": "https://idp.test/", "userinfo_endpoint": "file:///etc/passwd"}):
        monkeypatch.setattr(auth, "_discovery_document", lambda issuer, timeout, document=missing: document)
        with pytest.raises(AuthUnavailable):
            UserInfoClient("https://idp.test/").fetch("token", "alex")


@pytest.mark.parametrize(("claims", "expected"), [
    ({"name": "Alex Rivera"}, "Alex Rivera"),
    ({"name": "alex@school.example", "nickname": "alex"}, "alex"),  # Auth0 fills `name` with the email for password accounts
    ({"name": "alex@school.example", "nickname": "alex@school.example"}, None),
    ({"name": "x" * 60, "given_name": "Alex"}, "Alex"),
    ({"name": 42, "preferred_username": "  alex  r "}, "alex r"),
    ({"name": "‮evil"}, None),
    ({}, None),
    (None, None),
])
def test_the_suggested_name_is_a_usable_name_and_never_an_email_address(claims, expected):
    assert profiles.suggested_display_name(claims) == expected


# --- Duplicates and concurrency ---------------------------------------------------------------------


def test_repeating_the_same_request_keeps_one_profile(api, idp, session):
    first = save(api, idp, "alex", "Alex")
    session.rollback()
    created = session.execute(text("SELECT created_at, onboarding_completed_at FROM user_profiles")).one()
    for _ in range(3):
        again = save(api, idp, "alex", "Alex")
        assert again.status_code == 200
        assert again.json() | {"updated_at": None} == first.json() | {"updated_at": None}
    session.rollback()
    assert session.execute(text("SELECT created_at, onboarding_completed_at FROM user_profiles")).one() == created
    assert rows(session) == [("alex", "Alex", None, True)]


def test_concurrent_first_saves_create_one_profile_and_none_fails(api, idp, session):
    token = idp.token("racer")
    names = [f"Racer {number}" for number in range(8)]
    barrier = threading.Barrier(len(names))

    def work(name):
        barrier.wait(timeout=10)
        return TestClient(api.app).put(PROFILE, json={"display_name": name}, headers=bearer(token))

    with ThreadPoolExecutor(max_workers=len(names)) as pool:
        responses = list(pool.map(work, names))
    assert [response.status_code for response in responses] == [200] * len(names)
    stored = rows(session)
    assert len(stored) == 1 and stored[0][1] in names and stored[0][3] is True
    assert session.scalar(text("SELECT count(*) FROM users")) == 1
    assert read(api, idp, "racer").json()["display_name"] == stored[0][1]


def test_the_database_itself_keeps_one_sane_profile_per_existing_user(session):
    user = get_or_create_user(session, "https://idp.test", "alex").id
    profiles.save_profile(session, user, "Alex", None)
    statements = {
        "pk_user_profiles": ("INSERT INTO user_profiles (user_id, display_name) VALUES (:id, 'Again')", user),
        "fk_user_profiles_user_id_users": ("INSERT INTO user_profiles (user_id, display_name) VALUES (:id, 'Ghost')", uuid.uuid4()),
        "ck_user_profiles_display_name_shape": ("UPDATE user_profiles SET display_name = '  ' WHERE user_id = :id", user),
        "ck_user_profiles_verified_email_shape": ("UPDATE user_profiles SET verified_email = 'nope' WHERE user_id = :id", user),
    }
    for constraint, (statement, user_id) in statements.items():
        with pytest.raises(IntegrityError, match=constraint):
            session.execute(text(statement), {"id": user_id})
        session.rollback()
    with pytest.raises(profiles.InvalidDisplayName):
        profiles.save_profile(session, user, " ", None)
    assert session.get(Profile, user).display_name == "Alex"


def test_profiles_hold_no_identity_or_credentials(engine):
    from sqlalchemy import inspect

    columns = {column["name"] for column in inspect(engine).get_columns("user_profiles")}
    assert columns == {"user_id", "display_name", "verified_email", "onboarding_completed_at", "created_at", "updated_at"}


# --- Contract with the Minecraft client -------------------------------------------------------------


def scenario(api, idp) -> dict[str, dict]:
    idp.people["contract-student"] = ALEX
    bodies = {
        "profile_new": read(api, idp, "contract-student").json(),
        "profile_invalid_name": save(api, idp, "contract-student", "   ").json(),
        "profile_saved": save(api, idp, "contract-student", "Alex Rivera").json(),
        "profile_no_provider_details": read(api, idp, "contract-nobody").json(),
        "profile_unauthenticated": api.get(PROFILE).json(),
    }
    return {name: {key: FIXED_TIME if key == "updated_at" and value else value for key, value in body.items()} for name, body in bodies.items()}


def test_profile_responses_match_the_shared_fixtures(api, idp):
    """`shared/fixtures/api_profile/` is parsed by the Java client's tests (`ProfileJsonTest`).

    Regenerate after an intentional change with MINELEDGER_WRITE_FIXTURES=1 and review the diff.
    """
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
