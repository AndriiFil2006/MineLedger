"""Command line: curriculum tools (`validate-curriculum`, `import-curriculum`), operator-only user
administration (`list-users`, `grant-teacher`, `revoke-teacher`, `disable-user`, `enable-user`) and
`check-database`, a read-only report on the database the current settings point at.

Roles can be changed here and nowhere else: whoever can run this against the database is the administrator.

Exit codes: 0 success, 1 database or settings error, 2 invalid curriculum, 3 import conflict, 4 unknown user
(nothing written for 1-4), 5 `check-database` found a problem.
"""

from __future__ import annotations

import argparse
import sys
import uuid
from pathlib import Path

from sqlalchemy import select, text
from sqlalchemy.exc import DBAPIError, SQLAlchemyError
from sqlalchemy.orm import Session

from .config import REPOSITORY_ROOT, Settings, SettingsError, database_is_local, get_settings
from .curriculum import CurriculumValidationError, load_file
from .db import describe_database, make_engine
from .importer import CurriculumImportConflict, import_curriculum
from .models import ROLE_STUDENT, ROLE_TEACHER, User
from .users import UserNotFound, set_active, set_role

USER_COMMANDS = {
    "grant-teacher": "Give a user the teacher role",
    "revoke-teacher": "Return a teacher to the student role",
    "disable-user": "Refuse every authenticated request from a user",
    "enable-user": "Re-enable a disabled user",
}


def _describe(user: User) -> str:
    state = "active" if user.is_active else "disabled"
    return f"{user.id}  {user.role:<7}  {state:<8}  {user.created_at:%Y-%m-%d %H:%M}  {user.issuer}  {user.subject}"


def _run_user_command(args: argparse.Namespace) -> int:
    engine = make_engine(args.database_url, pooled=False)
    try:
        with Session(engine) as session:
            if args.command == "list-users":
                users = session.scalars(select(User).order_by(User.created_at, User.id)).all()
                print("\n".join(_describe(user) for user in users) or "No users have signed in yet.")
                return 0
            if args.command == "grant-teacher":
                user = set_role(session, args.user_id, ROLE_TEACHER)
            elif args.command == "revoke-teacher":
                user = set_role(session, args.user_id, ROLE_STUDENT)
            else:
                user = set_active(session, args.user_id, args.command == "enable-user")
            print(_describe(user))
            return 0
    except UserNotFound as error:
        print(f"{error}. Run `mineledger list-users` to see known users.", file=sys.stderr)
        return 4
    except SQLAlchemyError as error:
        print(f"Database error; nothing was written: {_reason(error)}", file=sys.stderr)
        return 1
    finally:
        engine.dispose()


# What Supabase's generated Data API runs as. They must never be able to read these.
DATA_API_ROLES = ("anon", "authenticated")
PRIVATE_TABLES = (
    "questions", "answer_options", "users", "user_profiles", "question_attempts", "question_credits", "concept_completions",
)


def _check_database(url: str, settings: Settings) -> int:
    """Reads only. Reports where the settings point, and whether that database is set up and private."""
    from alembic.config import Config
    from alembic.script import ScriptDirectory

    problems: list[str] = []
    notes: list[str] = []
    print(f"Database:   {describe_database(url)}")
    engine = make_engine(url, settings, pooled=False)
    try:
        with engine.connect() as connection:
            driver = connection.connection.driver_connection
            version = connection.execute(text("SHOW server_version")).scalar_one()
            role = connection.execute(text("SELECT current_user")).scalar_one()
            print(f"Connected:  PostgreSQL {version} as {role} (pooler mode: {settings.db_pooler})")

            mode = driver.info.get_parameters().get("sslmode", "prefer")
            if driver.info.pgconn.ssl_in_use and mode == "verify-full":
                print("TLS:        encrypted, server certificate and host name verified")
            elif database_is_local(url):
                print("TLS:        not used (the database is on this computer)")
            else:
                problems.append("the connection is not using verified TLS")

            head = ScriptDirectory.from_config(Config(str(REPOSITORY_ROOT / "backend" / "alembic.ini"))).get_current_head()
            if connection.execute(text("SELECT to_regclass('public.alembic_version')")).scalar_one() is None:
                problems.append("no migrations have been applied: run `alembic upgrade head`")
                current = None
            else:
                current = connection.execute(text("SELECT version_num FROM alembic_version")).scalar_one_or_none()
                if current == head:
                    print(f"Migrations: {current} (up to date)")
                else:
                    problems.append(f"migrations are at {current or 'nothing'}, the code expects {head}: run `alembic upgrade head`")

            tables = dict(connection.execute(text(
                "SELECT c.relname, c.relrowsecurity FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                "WHERE n.nspname = 'public' AND c.relkind = 'r' ORDER BY c.relname"
            )).all())
            unprotected = sorted(name for name, protected in tables.items() if not protected)
            if tables and not unprotected:
                print(f"Row-level security: enabled on all {len(tables)} tables")
            elif unprotected:
                problems.append("row-level security is off for: " + ", ".join(unprotected))

            for table, policy, roles in connection.execute(text(
                "SELECT tablename, policyname, roles FROM pg_policies WHERE schemaname = 'public' ORDER BY tablename, policyname"
            )):
                if set(roles) & {*DATA_API_ROLES, "public"}:
                    problems.append(f"policy {policy} on {table} lets {', '.join(roles)} through")
            policies = connection.execute(text("SELECT count(*) FROM pg_policies WHERE schemaname = 'public'")).scalar_one()
            print(f"Policies:   {policies}" + (" (the application role's)" if policies else " (none: only the table owner has access)"))

            present = [name for name in DATA_API_ROLES if connection.execute(
                text("SELECT 1 FROM pg_roles WHERE rolname = :name"), {"name": name}).scalar_one_or_none()]
            if not present:
                print("Data API:   no anon/authenticated roles here (this is not a Supabase database)")
            for name in present:
                readable, untested = [], False
                for table in (candidate for candidate in PRIVATE_TABLES if candidate in tables):
                    # Really try it, as that role, and undo the attempt either way.
                    savepoint = connection.begin_nested()
                    try:
                        try:
                            connection.execute(text(f'SET LOCAL ROLE "{name}"'))
                        except DBAPIError:
                            untested = True  # this login may not act as that role
                            continue
                        if connection.execute(text(f"SELECT count(*) FROM {table}")).scalar_one() > 0:
                            readable.append(table)
                    except DBAPIError:
                        pass  # permission denied: nothing was read
                    finally:
                        savepoint.rollback()
                if readable:
                    problems.append(f"the Data API role {name} can read rows of: " + ", ".join(readable))
                elif untested:
                    notes.append(f"could not act as {name} to test it; row-level security above is what protects the tables")
                else:
                    print(f"Data API:   role {name} can read no rows of the private tables")
            connection.rollback()

            if {"courses", "questions", "users", "question_attempts"} <= set(tables):
                counts = connection.execute(text(
                    "SELECT (SELECT count(*) FROM courses), (SELECT count(*) FROM questions), "
                    "(SELECT count(*) FROM users), (SELECT count(*) FROM question_attempts)"
                )).one()
                print(f"Content:    {counts[0]} courses, {counts[1]} questions; {counts[2]} users, {counts[3]} attempts")
                if counts[0] == 0:
                    notes.append("no curriculum yet: run `mineledger import-curriculum`")
    except SQLAlchemyError as error:
        print(f"Could not check the database: {_reason(error)}", file=sys.stderr)
        return 1
    finally:
        engine.dispose()
    for note in notes:
        print(f"Note:       {note}")
    for problem in problems:
        print(f"PROBLEM:    {problem}", file=sys.stderr)
    if problems:
        return 5
    print("OK: nothing needs attention.")
    return 0


def _reason(error: Exception) -> str:
    """The database's own first line about a failure. Never the URL, the SQL or its parameters."""
    original = getattr(error, "orig", None) or error
    lines = str(original).strip().splitlines()
    return lines[0] if lines else type(original).__name__


def main(argv: list[str] | None = None) -> int:
    try:
        return _main(argv)
    except SettingsError as error:
        print(str(error), file=sys.stderr)
        return 1


def _main(argv: list[str] | None = None) -> int:
    settings = get_settings()
    parser = argparse.ArgumentParser(prog="mineledger", description="MineLedger backend tools")
    commands = parser.add_subparsers(dest="command", required=True)

    validate = commands.add_parser("validate-curriculum", help="Validate a curriculum file without a database")
    validate.add_argument("--file", type=Path, default=settings.curriculum_path)

    importer = commands.add_parser("import-curriculum", help="Validate and import a curriculum file")
    importer.add_argument("--file", type=Path, default=settings.curriculum_path)
    importer.add_argument("--bundle-id", help="Stable bundle ID (default: the file name without .json)")
    importer.add_argument("--database-url", default=settings.database_url)
    importer.add_argument("--dry-run", action="store_true", help="Run every check, then roll back")

    users = commands.add_parser("list-users", help="List users: ID, role, state, created, issuer, subject")
    users.add_argument("--database-url", default=settings.database_url)
    for name, description in USER_COMMANDS.items():
        command = commands.add_parser(name, help=description)
        command.add_argument("user_id", type=uuid.UUID, help="Internal user ID (from list-users or GET /api/v1/users/me)")
        command.add_argument("--database-url", default=settings.database_url)

    check = commands.add_parser("check-database", help="Read-only: where the settings point, and whether it is set up and private")
    check.add_argument("--database-url", default=settings.database_url)

    args = parser.parse_args(argv)
    if args.command == "check-database":
        return _check_database(args.database_url, settings)
    if args.command == "list-users" or args.command in USER_COMMANDS:
        return _run_user_command(args)
    try:
        document = load_file(args.file)
    except (CurriculumValidationError, OSError) as error:
        print(f"Invalid curriculum: {error}", file=sys.stderr)
        return 2
    if args.command == "validate-curriculum":
        print(
            f"Valid curriculum {args.file} (schema {document.schema_version}, sha256 {document.sha256}): "
            f"{len(document.courses)} courses, {len(document.units)} units, {len(document.assignments)} assignments, "
            f"{len(document.concepts)} concepts, {len(document.multiple_choice)} multiple-choice and "
            f"{len(document.journal_entries)} journal-entry questions, {len(document.lessons)} lessons, {len(document.labs)} labs."
        )
        return 0

    bundle_id = args.bundle_id or args.file.stem
    print(f"Database: {describe_database(args.database_url)}")
    engine = make_engine(args.database_url, pooled=False)
    try:
        with Session(engine) as session:
            report = import_curriculum(session, document, bundle_id, str(args.file), dry_run=args.dry_run)
    except CurriculumImportConflict as error:
        print(str(error), file=sys.stderr)
        return 3
    except SQLAlchemyError as error:
        print(f"Database error; nothing was written: {_reason(error)}", file=sys.stderr)
        return 1
    finally:
        engine.dispose()
    mode = "Dry run (rolled back)" if report.dry_run else "Imported"
    state = "changes" if report.changed else "no changes; database already matches the file"
    print(f"{mode} bundle {bundle_id!r} from {args.file} (sha256 {report.content_sha256}): {state}")
    print("\n".join(report.summary_lines()))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
