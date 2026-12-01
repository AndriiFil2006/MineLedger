"""Environment-based settings. Defaults match backend/docker-compose.yml."""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from sqlalchemy.engine import make_url
from sqlalchemy.exc import ArgumentError

REPOSITORY_ROOT = Path(__file__).resolve().parents[3]
BUNDLED_CURRICULUM = (
    REPOSITORY_ROOT / "minecraft-mod" / "src" / "main" / "resources" / "data" / "mineledger" / "curriculum" / "accounting_101.json"
)
DEFAULT_DATABASE_URL = "postgresql+psycopg://mineledger:mineledger@127.0.0.1:5433/mineledger"
DEFAULT_TEST_DATABASE_URL = "postgresql+psycopg://mineledger:mineledger@127.0.0.1:5433/mineledger_test"


@dataclass(frozen=True)
class Settings:
    database_url: str
    curriculum_path: Path
    # OpenID Connect resource-server settings (see AUTHENTICATION.md). Authentication is disabled, and every
    # protected endpoint answers 503, until both the issuer and the audience are set.
    auth_issuer: str | None = None
    auth_audience: str | None = None
    auth_jwks_url: str | None = None
    auth_algorithms: tuple[str, ...] = ("RS256",)
    # The public (secret-less) OAuth client that players sign in with. Published to clients, never used here.
    auth_client_id: str | None = None
    # "development" serves this computer only; "production" must pass `production_problems` to start.
    environment: str = "development"
    # Database connection (see SUPABASE.md). A CA certificate turns on full TLS verification.
    db_ssl_root_cert: Path | None = None
    # "session": this process keeps a small connection pool (local PostgreSQL, a direct connection, or a
    # session-mode pooler). "transaction": a transaction-mode pooler such as Supabase's port 6543, which
    # does its own pooling and cannot keep prepared statements.
    db_pooler: str = "session"
    db_connect_timeout: int = 10
    db_pool_size: int = 5


ENVIRONMENTS = ("development", "production")
DB_POOLERS = ("session", "transaction")
LOCAL_DATABASE_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})


DEFAULT_ENV_FILE = REPOSITORY_ROOT / "backend" / ".env"
ENV_PREFIX = "MINELEDGER_"


def read_env_file(path: Path) -> dict[str, str]:
    """`MINELEDGER_*` settings from a `.env` file: `NAME=value` lines, `#` comments, optional quotes.

    A missing file is simply no settings. Other names are ignored, so the file cannot change anything
    else about the process.
    """
    try:
        lines = path.read_text(encoding="utf-8-sig").splitlines()
    except OSError:
        return {}
    values = {}
    for line in lines:
        line = line.strip().removeprefix("export ").lstrip()
        name, separator, value = line.partition("=")
        name, value = name.strip(), value.strip()
        if not separator or line.startswith("#") or not name.startswith(ENV_PREFIX):
            continue
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
            value = value[1:-1]
        else:
            for marker in (" #", "\t#"):  # an unquoted value ends at a trailing comment
                value = value.split(marker, 1)[0].rstrip()
        values[name] = value
    return values


class SettingsError(RuntimeError):
    """A setting that cannot be used. The message never contains a credential."""


def _environment() -> dict[str, str]:
    """The process environment, with `backend/.env` filling in whatever it does not set.

    Real environment variables always win. MINELEDGER_ENV_FILE names another file; set it to an empty
    value to read no file at all, which is what the test suite does.

    MINELEDGER_PROFILE=<name> also reads `backend/.env.<name>` on top of the base file, so one database
    can be swapped for another (`.env.supabase`) without touching anything else. A profile whose file is
    missing is an error: silently falling back to the local database would be worse.
    """
    chosen = os.environ.get("MINELEDGER_ENV_FILE")
    if chosen is not None and not chosen.strip():
        return dict(os.environ)
    base = Path(chosen) if chosen else DEFAULT_ENV_FILE
    values = read_env_file(base)
    # The profile may be chosen once and for all in the base file. A MINELEDGER_PROFILE environment variable
    # overrides that for one terminal, and `local` (or empty) there means "no profile: the local database".
    profile = os.environ.get("MINELEDGER_PROFILE", values.get("MINELEDGER_PROFILE", "")).strip()
    if profile and profile != "local":
        if not profile.replace("-", "").replace("_", "").isalnum():
            raise SettingsError("MINELEDGER_PROFILE must be a simple name such as supabase")
        overlay = base.with_name(f"{base.name}.{profile}")
        if not overlay.is_file():
            raise SettingsError(f"MINELEDGER_PROFILE={profile} needs the file {overlay}, which does not exist")
        values.update(read_env_file(overlay))
    return {**values, **os.environ}


def _database_url(value: str | None) -> str:
    """Hosting dashboards give `postgresql://` or `postgres://`; this project's driver is psycopg 3."""
    url = (value or "").strip() or DEFAULT_DATABASE_URL
    for prefix in ("postgresql://", "postgres://"):
        if url.startswith(prefix):
            return "postgresql+psycopg://" + url[len(prefix):]
    return url


def _backend_path(value: str | None) -> Path | None:
    """A file setting. A relative path is relative to backend/, wherever the command is run from."""
    if not (value or "").strip():
        return None
    path = Path(value.strip())
    return path if path.is_absolute() else REPOSITORY_ROOT / "backend" / path


def _whole_number(env: dict[str, str], name: str, default: int, low: int, high: int) -> int:
    raw = (env.get(name) or "").strip()
    if not raw:
        return default
    if not raw.isdigit() or not low <= int(raw) <= high:
        raise SettingsError(f"{name} must be a whole number from {low} to {high}")
    return int(raw)


def get_settings() -> Settings:
    env = _environment()
    return Settings(
        database_url=_database_url(env.get("MINELEDGER_DATABASE_URL")),
        curriculum_path=Path(env.get("MINELEDGER_CURRICULUM_PATH") or BUNDLED_CURRICULUM),
        auth_issuer=env.get("MINELEDGER_AUTH_ISSUER") or None,
        auth_audience=env.get("MINELEDGER_AUTH_AUDIENCE") or None,
        auth_jwks_url=env.get("MINELEDGER_AUTH_JWKS_URL") or None,
        auth_algorithms=tuple(
            name.strip() for name in (env.get("MINELEDGER_AUTH_ALGORITHMS") or "RS256").split(",") if name.strip()
        ),
        auth_client_id=env.get("MINELEDGER_AUTH_CLIENT_ID") or None,
        environment=(env.get("MINELEDGER_ENV") or "development").strip().lower(),
        db_ssl_root_cert=_backend_path(env.get("MINELEDGER_DATABASE_SSL_ROOT_CERT")),
        db_pooler=(env.get("MINELEDGER_DB_POOLER") or "session").strip().lower(),
        db_connect_timeout=_whole_number(env, "MINELEDGER_DB_CONNECT_TIMEOUT", 10, 1, 120),
        db_pool_size=_whole_number(env, "MINELEDGER_DB_POOL_SIZE", 5, 1, 50),
    )


def database_is_local(url: str) -> bool:
    """True for a database on this computer, where the connection never crosses a network."""
    try:
        host = make_url(url).host
    except ArgumentError:
        return False
    return host is None or host in LOCAL_DATABASE_HOSTS


def database_problems(settings: Settings, url: str | None = None) -> list[str]:
    """What makes the database connection unusable or unsafe, in any environment.

    A database on another machine must be reached over TLS with the server's certificate verified
    against a known CA and its host name checked (`verify-full`). Encryption without verification would
    hand the database password to anyone able to impersonate the server.
    """
    url = url or settings.database_url
    problems = []
    try:
        parsed = make_url(url)
    except ArgumentError:
        return ["MINELEDGER_DATABASE_URL is not a valid database URL"]
    if settings.db_pooler not in DB_POOLERS:
        problems.append(f"MINELEDGER_DB_POOLER must be one of {', '.join(DB_POOLERS)}")
    certificate = settings.db_ssl_root_cert
    if certificate is not None and not certificate.is_file():
        problems.append(f"MINELEDGER_DATABASE_SSL_ROOT_CERT is not a file: {certificate}")
    verified_by_url = parsed.query.get("sslmode") == "verify-full" and bool(parsed.query.get("sslrootcert"))
    if not database_is_local(url) and certificate is None and not verified_by_url:
        problems.append(
            "the database is on another machine, so its TLS certificate must be verified: set "
            "MINELEDGER_DATABASE_SSL_ROOT_CERT to the provider's CA certificate file (see SUPABASE.md)"
        )
    return problems


def production_problems(settings: Settings) -> list[str]:
    """Everything that makes these settings unsafe to serve to real students. Empty means deployable."""
    problems = []
    for name, value in (
        ("MINELEDGER_AUTH_ISSUER", settings.auth_issuer),
        ("MINELEDGER_AUTH_AUDIENCE", settings.auth_audience),
        ("MINELEDGER_AUTH_CLIENT_ID", settings.auth_client_id),
    ):
        if not value:
            problems.append(f"{name} is not set")
    for name, value in (("MINELEDGER_AUTH_ISSUER", settings.auth_issuer), ("MINELEDGER_AUTH_JWKS_URL", settings.auth_jwks_url)):
        if value and not value.startswith("https://"):
            problems.append(f"{name} must be an https:// URL")
    if settings.database_url == DEFAULT_DATABASE_URL:
        problems.append("MINELEDGER_DATABASE_URL is the built-in development database and password")
    else:
        try:
            password = make_url(settings.database_url).password
        except ArgumentError:
            problems.append("MINELEDGER_DATABASE_URL is not a valid database URL")
        else:
            if password == make_url(DEFAULT_DATABASE_URL).password:  # the same well-known password on another host
                problems.append("MINELEDGER_DATABASE_URL uses the built-in development password")
    problems.extend(problem for problem in database_problems(settings) if "not a valid database URL" not in problem)
    return problems
