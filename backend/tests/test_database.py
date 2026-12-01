"""Database connection settings, TLS rules, pooling modes, safe failure and row-level security (Milestone 13E).

Everything here runs against the local test database. Nothing in the suite ever connects to a hosted one.
"""

from __future__ import annotations

import os
from dataclasses import replace
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import event, text
from sqlalchemy.exc import ProgrammingError
from sqlalchemy.orm import Session, sessionmaker
from sqlalchemy.pool import NullPool, QueuePool

from mineledger_api import cli, profiles, progress
from mineledger_api.auth import get_token_verifier
from mineledger_api.config import (
    BUNDLED_CURRICULUM,
    DEFAULT_DATABASE_URL,
    REPOSITORY_ROOT,
    Settings,
    SettingsError,
    database_is_local,
    database_problems,
    get_settings,
    production_problems,
)
from mineledger_api.db import describe_database, engine_options, get_session, make_engine
from mineledger_api.main import create_app
from mineledger_api.users import get_or_create_user
from tests.test_auth import bearer, idp  # noqa: F401 - pytest fixtures
from tests.test_progress import CORRECT, BOOKS, LANTERNS, SHOVELS, XP, all_rows, new_key, run_concurrently

LOCAL = Settings(database_url=DEFAULT_DATABASE_URL, curriculum_path=BUNDLED_CURRICULUM)
HOSTED_URL = "postgresql+psycopg://postgres.abcdefgh:s3cret-Passw0rd@aws-0-eu-west-1.pooler.supabase.com:5432/postgres"
APP_ROLE_SQL = REPOSITORY_ROOT / "backend" / "docker" / "supabase" / "app_role.sql"


@pytest.fixture
def certificate(tmp_path) -> Path:
    path = tmp_path / "ca.crt"
    path.write_text("-----BEGIN CERTIFICATE-----\nnot a real one\n-----END CERTIFICATE-----\n", encoding="utf-8")
    return path


# --- Settings ---------------------------------------------------------------------------------------


@pytest.fixture
def env(tmp_path, monkeypatch):
    """env(base_text, **profile_files) -> settings, with only these files and no stray variables."""
    for name in [name for name in os.environ if name.startswith("MINELEDGER_")]:
        monkeypatch.delenv(name)
    base = tmp_path / ".env"
    monkeypatch.setenv("MINELEDGER_ENV_FILE", str(base))

    def load(base_text: str = "", **profiles: str) -> Settings:
        base.write_text(base_text, encoding="utf-8")
        for name, content in profiles.items():
            (tmp_path / f".env.{name}").write_text(content, encoding="utf-8")
        return get_settings()

    return load


def test_the_default_database_is_local_docker_with_sane_limits(env):
    settings = env()
    assert settings.database_url == DEFAULT_DATABASE_URL
    assert (settings.db_pooler, settings.db_connect_timeout, settings.db_pool_size, settings.db_ssl_root_cert) == ("session", 10, 5, None)
    assert database_problems(settings) == []


@pytest.mark.parametrize("scheme", ["postgresql://", "postgres://", "postgresql+psycopg://"])
def test_a_dashboard_connection_string_is_accepted_as_given(env, scheme):
    settings = env(f"MINELEDGER_DATABASE_URL={scheme}user:pw@db.example.com:5432/postgres\n")
    assert settings.database_url == "postgresql+psycopg://user:pw@db.example.com:5432/postgres"


def test_database_settings_are_read_and_validated(env, monkeypatch):
    settings = env("MINELEDGER_DB_POOLER=Transaction\nMINELEDGER_DB_CONNECT_TIMEOUT=4\nMINELEDGER_DB_POOL_SIZE=2\n"
                   "MINELEDGER_DATABASE_SSL_ROOT_CERT=certs/ca.crt\n")
    assert (settings.db_pooler, settings.db_connect_timeout, settings.db_pool_size) == ("transaction", 4, 2)
    assert settings.db_ssl_root_cert == REPOSITORY_ROOT / "backend" / "certs" / "ca.crt"
    for name, value in (("MINELEDGER_DB_CONNECT_TIMEOUT", "0"), ("MINELEDGER_DB_CONNECT_TIMEOUT", "soon"),
                        ("MINELEDGER_DB_POOL_SIZE", "500"), ("MINELEDGER_DB_POOL_SIZE", "-1")):
        monkeypatch.setenv(name, value)
        with pytest.raises(SettingsError, match=name):
            get_settings()
        monkeypatch.delenv(name)
    assert database_problems(replace(LOCAL, db_pooler="pgbouncer")) == ["MINELEDGER_DB_POOLER must be one of session, transaction"]


def test_a_profile_swaps_the_database_and_keeps_everything_else(env, monkeypatch):
    base = "MINELEDGER_AUTH_ISSUER=https://tenant.example/\nMINELEDGER_AUTH_AUDIENCE=aud\n"
    hosted = "MINELEDGER_DATABASE_URL=postgresql://u:p@db.example.com:5432/postgres\nMINELEDGER_DB_POOLER=transaction\n"
    assert env(base, supabase=hosted).database_url == DEFAULT_DATABASE_URL  # not selected: local stays the default

    monkeypatch.setenv("MINELEDGER_PROFILE", "supabase")
    settings = get_settings()
    assert settings.database_url == "postgresql+psycopg://u:p@db.example.com:5432/postgres"
    assert (settings.db_pooler, settings.auth_issuer, settings.auth_audience) == ("transaction", "https://tenant.example/", "aud")

    monkeypatch.setenv("MINELEDGER_DB_POOLER", "session")
    assert get_settings().db_pooler == "session"  # a real environment variable still wins


def test_a_missing_or_odd_profile_is_an_error_not_a_silent_fallback_to_local(env, monkeypatch):
    env("")
    monkeypatch.setenv("MINELEDGER_PROFILE", "supabase")
    with pytest.raises(SettingsError, match="MINELEDGER_PROFILE=supabase needs the file"):
        get_settings()
    assert cli.main(["check-database"]) == 1
    for name in ("../secrets", "a b", "x;y"):
        monkeypatch.setenv("MINELEDGER_PROFILE", name)
        with pytest.raises(SettingsError, match="simple name"):
            get_settings()


def test_the_test_suite_ignores_profiles_and_never_targets_a_hosted_database(database_url):
    assert os.environ["MINELEDGER_ENV_FILE"] == ""
    assert "MINELEDGER_PROFILE" not in os.environ and "MINELEDGER_DATABASE_URL" not in os.environ
    assert database_is_local(database_url)


# --- TLS rule ---------------------------------------------------------------------------------------


@pytest.mark.parametrize("url", [
    DEFAULT_DATABASE_URL, "postgresql+psycopg://u:p@localhost:5432/x", "postgresql+psycopg://u:p@[::1]:5432/x", "postgresql+psycopg:///x",
])
def test_a_local_database_needs_no_tls(url):
    assert database_is_local(url)
    assert database_problems(replace(LOCAL, database_url=url)) == []


@pytest.mark.parametrize("url", [
    HOSTED_URL,
    HOSTED_URL + "?sslmode=require",
    HOSTED_URL + "?sslmode=verify-ca",
    HOSTED_URL + "?sslmode=verify-full",  # no CA named: nothing to verify against
    "postgresql+psycopg://u:p@192.168.1.20:5432/x",
    "postgresql+psycopg://u:p@localhost.evil.example:5432/x",
])
def test_a_remote_database_without_certificate_verification_is_refused(url):
    settings = replace(LOCAL, database_url=url)
    assert not database_is_local(url)
    problems = database_problems(settings)
    assert len(problems) == 1 and "TLS certificate must be verified" in problems[0]
    with pytest.raises(SettingsError, match="TLS certificate must be verified") as error:
        make_engine(url, settings)
    assert "s3cret" not in str(error.value)
    assert problems[0] in production_problems(replace(settings, environment="production"))


def test_a_remote_database_with_a_ca_certificate_is_verified_in_full(certificate):
    settings = replace(LOCAL, database_url=HOSTED_URL, db_ssl_root_cert=certificate)
    assert database_problems(settings) == []
    connect_args = engine_options(settings)["connect_args"]
    assert (connect_args["sslmode"], connect_args["sslrootcert"]) == ("verify-full", str(certificate))
    engine = make_engine(HOSTED_URL, settings)  # builds without connecting
    assert engine.url.host == "aws-0-eu-west-1.pooler.supabase.com"
    engine.dispose()

    in_url = replace(LOCAL, database_url=HOSTED_URL + "?sslmode=verify-full&sslrootcert=system")
    assert database_problems(in_url) == []


def test_a_named_certificate_must_exist(tmp_path):
    settings = replace(LOCAL, database_url=HOSTED_URL, db_ssl_root_cert=tmp_path / "missing.crt")
    assert database_problems(settings) == [f"MINELEDGER_DATABASE_SSL_ROOT_CERT is not a file: {tmp_path / 'missing.crt'}"]
    with pytest.raises(SettingsError):
        make_engine(HOSTED_URL, settings)


def test_descriptions_and_errors_never_contain_the_password(capsys):
    assert describe_database(HOSTED_URL) == "postgres on aws-0-eu-west-1.pooler.supabase.com:5432 as postgres.abcdefgh"
    assert describe_database("not a url") == "an invalid database URL"
    assert database_problems(replace(LOCAL, database_url="not a url")) == ["MINELEDGER_DATABASE_URL is not a valid database URL"]

    assert cli.main(["check-database", "--database-url", HOSTED_URL]) == 1
    wrong_password = "postgresql+psycopg://mineledger:WRONG-s3cret@127.0.0.1:5433/mineledger_test"
    assert cli.main(["check-database", "--database-url", wrong_password]) == 1
    assert cli.main(["import-curriculum", "--database-url", wrong_password]) == 1
    assert cli.main(["list-users", "--database-url", wrong_password]) == 1
    assert cli.main(["check-database", "--database-url", "postgresql+psycopg://mineledger:x@127.0.0.1:1/none?connect_timeout=1"]) == 1
    output = capsys.readouterr()
    assert "s3cret" not in output.out + output.err
    assert "password authentication failed" in output.err


# --- Pooling ----------------------------------------------------------------------------------------


def test_session_mode_keeps_a_small_pool_with_timeouts():
    options = engine_options(replace(LOCAL, db_pool_size=3, db_connect_timeout=7))
    assert options["connect_args"] == {"connect_timeout": 7}
    assert (options["pool_size"], options["max_overflow"], options["pool_timeout"], options["pool_recycle"]) == (3, 3, 10, 300)
    assert options["pool_pre_ping"] is True and "poolclass" not in options
    engine = make_engine(DEFAULT_DATABASE_URL, LOCAL)
    assert isinstance(engine.pool, QueuePool)
    engine.dispose()


def test_transaction_mode_uses_no_prepared_statements_and_no_local_pool():
    options = engine_options(replace(LOCAL, db_pooler="transaction"))
    assert options["connect_args"]["prepare_threshold"] is None
    assert options["poolclass"] is NullPool and "pool_size" not in options


def test_one_shot_tools_do_not_hold_connections_open():
    engine = make_engine(DEFAULT_DATABASE_URL, LOCAL, pooled=False)
    assert isinstance(engine.pool, NullPool)
    engine.dispose()


def test_submissions_stay_exactly_once_through_a_transaction_mode_connection(database_url, clean_db, imported, session):
    """The settings a transaction-mode pooler needs: the row lock, constraints and idempotency are unchanged."""
    student = get_or_create_user(session, "https://idp.test", "pooled-racer").id
    session.commit()
    engine = make_engine(database_url, replace(LOCAL, db_pooler="transaction"))
    try:
        key = new_key()
        calls = [(student, question, CORRECT[question], new_key()) for question in (SHOVELS, BOOKS, LANTERNS) for _ in range(4)]
        calls += [(student, SHOVELS, CORRECT[SHOVELS], key) for _ in range(4)]
        results = run_concurrently(engine, calls)
    finally:
        engine.dispose()
    assert sum(xp for _, xp, *_ in results) == XP
    assert all_rows(session) == (13, 2, 1)
    assert progress.total_xp(session, student) == XP


# --- Failing safely ---------------------------------------------------------------------------------


@pytest.fixture
def broken_api(idp):
    """The app with its database gone: every session points at a port nothing listens on."""
    engine = make_engine("postgresql+psycopg://mineledger:s3cret-Passw0rd@127.0.0.1:1/none?connect_timeout=1")

    def broken():
        with Session(engine) as lost:
            yield lost

    app = create_app()
    app.dependency_overrides[get_session] = broken
    app.dependency_overrides[get_token_verifier] = lambda: idp.verifier()
    with TestClient(app, raise_server_exceptions=False) as client:
        yield client
    engine.dispose()


def test_a_lost_database_is_a_503_that_reveals_nothing(broken_api, idp):
    headers = {**bearer(idp.token("alex")), "Idempotency-Key": new_key()}
    responses = [
        broken_api.get("/api/v1/courses"),
        broken_api.get("/api/v1/assignments/inventory_fundamentals/questions"),
        broken_api.get("/api/v1/users/me", headers=headers),
        broken_api.get("/api/v1/progress", headers=headers),
        broken_api.post(f"/api/v1/questions/{SHOVELS}/submissions", json={"selected_option_id": CORRECT[SHOVELS]}, headers=headers),
        broken_api.post(f"/api/v1/questions/{SHOVELS}/grade", json={"selected_option_id": CORRECT[SHOVELS]}),
    ]
    for response in responses:
        assert response.status_code == 503, response.request.url
        assert response.json() == {"detail": "The database is unavailable. Try again shortly."}
        assert "s3cret" not in response.text and "127.0.0.1" not in response.text and "psycopg" not in response.text
    assert broken_api.get("/health").json() == {"status": "degraded", "database": "unavailable"}
    assert broken_api.get("/api/v1/auth/config").status_code == 200  # needs no database


def test_a_submission_cut_off_by_the_database_is_safely_retried_with_its_key(clean_db, imported, session, database_url):
    """What the client does after such a 503: the same key again. It is recorded once whichever way it went."""
    student = get_or_create_user(session, "https://idp.test", "cut-off").id
    session.commit()
    key = new_key()
    engine = make_engine(database_url)
    try:
        with Session(engine) as doomed:
            # The connection dies after the work is done but before it is committed: nothing is recorded.
            doomed.execute(text("SELECT 1"))
            event.listen(doomed, "before_commit", lambda active: active.connection().invalidate())
            with pytest.raises(Exception):  # noqa: B017, PT011 - whatever the driver raises for a dead connection
                progress.submit_answer(doomed, student, SHOVELS, CORRECT[SHOVELS], key)
        assert all_rows(session) == (0, 0, 0)

        with Session(engine, expire_on_commit=False) as retry:
            first = progress.submit_answer(retry, student, SHOVELS, CORRECT[SHOVELS], key)
        with Session(engine, expire_on_commit=False) as again:
            second = progress.submit_answer(again, student, SHOVELS, CORRECT[SHOVELS], key)
    finally:
        engine.dispose()
    assert (first.replayed, second.replayed, first.attempt.id) == (False, True, second.attempt.id)
    assert all_rows(session) == (1, 1, 0)


# --- Row-level security -----------------------------------------------------------------------------


def as_role(connection, role: str, statement: str):
    """Run one statement as another role inside a savepoint, and leave the connection as it was."""
    savepoint = connection.begin_nested()
    try:
        connection.execute(text(f'SET LOCAL ROLE "{role}"'))
        return connection.execute(text(statement))
    finally:
        savepoint.rollback()


@pytest.fixture
def data_api_roles(engine, imported, session):
    """Supabase's `anon` and `authenticated`, with the table privileges Supabase grants them by default."""
    with engine.begin() as connection:
        for role in ("anon", "authenticated"):
            connection.execute(text(f"DROP ROLE IF EXISTS {role}"))
            connection.execute(text(f"CREATE ROLE {role} NOLOGIN"))
            connection.execute(text(f"GRANT USAGE ON SCHEMA public TO {role}"))
            connection.execute(text(f"GRANT ALL ON ALL TABLES IN SCHEMA public TO {role}"))
    yield
    session.rollback()  # the test's own open transaction would otherwise block the clean-up below
    with engine.begin() as connection:
        for role in ("anon", "authenticated"):
            connection.execute(text(f"DROP OWNED BY {role}"))
            connection.execute(text(f"DROP ROLE {role}"))


def test_every_table_has_row_level_security_and_no_policy_for_the_data_api(engine):
    with engine.connect() as connection:
        tables = dict(connection.execute(text(
            "SELECT c.relname, c.relrowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
            "WHERE n.nspname = 'public' AND c.relkind = 'r'"
        )).all())
        policies = connection.execute(text("SELECT count(*) FROM pg_policies WHERE schemaname = 'public'")).scalar_one()
    assert len(tables) == 17
    assert [name for name, protected in tables.items() if not protected] == [], "a new table needs ENABLE ROW LEVEL SECURITY in its migration"
    assert policies == 0


@pytest.mark.parametrize("role", ["anon", "authenticated"])
def test_the_data_api_roles_can_read_and_write_nothing_even_with_full_table_privileges(engine, data_api_roles, session, role):
    progress.submit_answer(session, get_or_create_user(session, "https://idp.test", "alex").id, SHOVELS, CORRECT[SHOVELS], new_key())
    with engine.connect() as connection:
        assert connection.execute(text("SELECT count(*) FROM questions")).scalar_one() == 9  # the owner sees everything
        for table in ("questions", "answer_options", "users", "user_profiles", "question_attempts", "question_credits", "concept_completions",
                      "curriculum_bundles", "courses", "alembic_version"):
            assert as_role(connection, role, f"SELECT count(*) FROM {table}").scalar_one() == 0, table
        assert as_role(connection, role, "SELECT correct_option_id, explanation FROM questions").all() == []
        assert as_role(connection, role, "UPDATE users SET role = 'teacher'").rowcount == 0
        assert as_role(connection, role, "DELETE FROM question_attempts").rowcount == 0
        with pytest.raises(ProgrammingError, match="row-level security"):
            as_role(connection, role, "INSERT INTO users (id, issuer, subject, role) VALUES (gen_random_uuid(), 'x', 'y', 'teacher')")
        connection.rollback()
        assert connection.execute(text("SELECT count(*) FROM question_attempts")).scalar_one() == 1
        assert connection.execute(text("SELECT role FROM users")).scalar_one() == "student"


def test_check_database_reports_a_healthy_private_database(engine, data_api_roles, database_url, capsys):
    assert cli.main(["check-database", "--database-url", database_url]) == 0
    output = capsys.readouterr().out
    assert "mineledger_test on 127.0.0.1:5433 as mineledger" in output
    assert "Migrations: 0005 (up to date)" in output
    assert "Row-level security: enabled on all 17 tables" in output
    assert "role anon can read no rows of the private tables" in output
    assert "role authenticated can read no rows of the private tables" in output
    assert "1 courses, 9 questions" in output
    assert "OK: nothing needs attention." in output
    assert "mineledger:mineledger" not in output


def test_check_database_catches_an_exposed_table_and_an_open_policy(engine, data_api_roles, database_url, capsys):
    with engine.begin() as connection:
        connection.execute(text("ALTER TABLE questions DISABLE ROW LEVEL SECURITY"))
        connection.execute(text("CREATE POLICY everyone ON users FOR SELECT TO anon USING (true)"))
    try:
        assert cli.main(["check-database", "--database-url", database_url]) == 5
        errors = capsys.readouterr().err
        assert "row-level security is off for: questions" in errors
        assert "the Data API role anon can read rows of: questions" in errors
        assert "policy everyone on users lets anon through" in errors
    finally:
        with engine.begin() as connection:
            connection.execute(text("DROP POLICY everyone ON users"))
            connection.execute(text("ALTER TABLE questions ENABLE ROW LEVEL SECURITY"))
    assert cli.main(["check-database", "--database-url", database_url]) == 0


def test_check_database_says_what_is_missing_on_an_empty_database(engine, clean_db, database_url, capsys):
    from alembic import command

    from tests.conftest import alembic_config

    config = alembic_config(database_url)
    try:
        command.downgrade(config, "base")
        assert cli.main(["check-database", "--database-url", database_url]) == 5
        assert "migrations are at nothing, the code expects 0005" in capsys.readouterr().err
        command.upgrade(config, "0003")
        assert cli.main(["check-database", "--database-url", database_url]) == 5
        errors = capsys.readouterr().err
        assert "migrations are at 0003, the code expects 0005" in errors and "row-level security is off for" in errors
    finally:
        command.upgrade(config, "head")
    assert cli.main(["check-database", "--database-url", database_url]) == 0
    assert "no curriculum yet: run `mineledger import-curriculum`" in capsys.readouterr().out


# --- The optional least-privilege application role ----------------------------------------------------


@pytest.fixture
def app_role(engine, imported, session):
    """`docker/supabase/app_role.sql` applied, and a session factory whose connections act as that role."""
    with engine.begin() as connection:
        script = APP_ROLE_SQL.read_text(encoding="utf-8")
        connection.connection.driver_connection.execute(script)  # as psql or the Supabase SQL editor would run it
        connection.connection.driver_connection.execute(script)  # safe to run again
    restricted = make_engine(str(engine.url.render_as_string(hide_password=False)))

    @event.listens_for(restricted, "connect")
    def become_the_app_role(dbapi_connection, record):
        dbapi_connection.execute("SET ROLE mineledger_app")
        dbapi_connection.commit()

    yield sessionmaker(bind=restricted, expire_on_commit=False)
    restricted.dispose()
    session.rollback()  # dropping the policies needs every table free of the test's own open transaction
    with engine.begin() as connection:
        connection.execute(text("SET LOCAL lock_timeout = '10s'"))  # fail, never hang, if something still holds one
        connection.execute(text("DROP OWNED BY mineledger_app"))
        connection.execute(text("DROP ROLE mineledger_app"))


def test_the_application_role_can_serve_students(app_role, session):
    with app_role() as restricted:
        assert restricted.execute(text("SELECT current_user")).scalar_one() == "mineledger_app"
        student = get_or_create_user(restricted, "https://idp.test", "least-privilege").id
        first = progress.submit_answer(restricted, student, SHOVELS, CORRECT[SHOVELS], new_key())
        second = progress.submit_answer(restricted, student, BOOKS, CORRECT[BOOKS], new_key())
        assert (first.attempt.credit_earned, second.attempt.concept_completed, second.total_xp) == (True, True, XP)
        assert len(progress.playable_assignments(restricted)) == 1
        assert profiles.save_profile(restricted, student, "Least Privilege", {"email": "lp@school.example", "email_verified": True})
        assert profiles.save_profile(restricted, student, "Renamed", None).verified_email == "lp@school.example"
        with pytest.raises(ProgrammingError, match="permission denied"):
            restricted.execute(text("DELETE FROM user_profiles"))
        restricted.rollback()
    assert all_rows(session) == (2, 2, 1)
    assert session.execute(text("SELECT display_name FROM user_profiles")).scalars().all() == ["Renamed"]


@pytest.mark.parametrize("statement", [
    "DELETE FROM question_attempts",
    "UPDATE question_attempts SET xp_awarded = 9999",
    "UPDATE concept_completions SET xp_awarded = 9999",
    "DELETE FROM question_credits",
    "UPDATE questions SET correct_option_id = 'shovels.cash' WHERE id = 'inventory.shovels'",
    "DELETE FROM users",
    "INSERT INTO courses (id, bundle_id, sort_order, title, description) VALUES ('x', 'accounting_101', 9, 't', 'd')",
    "DROP TABLE question_attempts",
    "ALTER TABLE users DISABLE ROW LEVEL SECURITY",
    "TRUNCATE concept_completions",
    "SELECT * FROM alembic_version",
    "CREATE POLICY wide_open ON questions TO PUBLIC USING (true)",
])
def test_the_application_role_cannot_rewrite_history_or_the_schema(app_role, session, statement):
    with app_role() as restricted:
        student = get_or_create_user(restricted, "https://idp.test", "least-privilege").id
        progress.submit_answer(restricted, student, SHOVELS, CORRECT[SHOVELS], new_key())
        with pytest.raises(ProgrammingError, match="permission denied|must be owner"):
            restricted.execute(text(statement))
        restricted.rollback()
    assert all_rows(session) == (1, 1, 0)


def test_a_profile_can_be_chosen_permanently_in_the_base_file_and_overridden_per_terminal(env, monkeypatch):
    hosted = "MINELEDGER_DATABASE_URL=postgresql://u:p@db.example.com:5432/postgres\n"
    assert env("MINELEDGER_PROFILE=supabase\n", supabase=hosted).database_url == "postgresql+psycopg://u:p@db.example.com:5432/postgres"
    for back_to_local in ("local", ""):
        monkeypatch.setenv("MINELEDGER_PROFILE", back_to_local)
        assert get_settings().database_url == DEFAULT_DATABASE_URL
    monkeypatch.delenv("MINELEDGER_PROFILE")
    with pytest.raises(SettingsError, match="needs the file"):
        env("MINELEDGER_PROFILE=staging\n")
