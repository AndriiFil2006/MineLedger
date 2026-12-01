"""Engine/session lifecycle. Endpoints receive a request-scoped session through `get_session`.

Every engine in the project is built here, so the same timeout, TLS and pooling rules apply to the API,
the command line and Alembic. See SUPABASE.md for what each setting is for.
"""

from __future__ import annotations

from collections.abc import Iterator
from functools import lru_cache

from sqlalchemy import Engine, create_engine, make_url
from sqlalchemy.exc import ArgumentError
from sqlalchemy.orm import Session, sessionmaker
from sqlalchemy.pool import NullPool

from .config import Settings, SettingsError, database_problems, get_settings

POOL_TIMEOUT_SECONDS = 10
# Hosted poolers and firewalls drop idle connections; ours are replaced before that can surprise a request.
POOL_RECYCLE_SECONDS = 300


def describe_database(url: str) -> str:
    """Which database a URL points at, for people: host, port, name and user. Never the password."""
    try:
        parsed = make_url(url)
    except ArgumentError:
        return "an invalid database URL"
    return f"{parsed.database or '(default)'} on {parsed.host or 'this computer'}:{parsed.port or 5432} as {parsed.username or '(default user)'}"


def engine_options(settings: Settings) -> dict:
    """`create_engine` keyword arguments for these settings."""
    connect_args: dict = {"connect_timeout": settings.db_connect_timeout}
    if settings.db_ssl_root_cert is not None:
        # verify-full: the certificate must chain to this CA and name the host we connected to.
        connect_args.update(sslmode="verify-full", sslrootcert=str(settings.db_ssl_root_cert))
    options: dict = {"pool_pre_ping": True, "connect_args": connect_args}
    if settings.db_pooler == "transaction":
        # A transaction-mode pooler hands each transaction to any server connection, so a statement
        # prepared on one is unknown on the next, and pooling here on top of it only holds slots open.
        connect_args["prepare_threshold"] = None
        options["poolclass"] = NullPool
    else:
        options.update(
            pool_size=settings.db_pool_size,
            max_overflow=settings.db_pool_size,
            pool_timeout=POOL_TIMEOUT_SECONDS,
            pool_recycle=POOL_RECYCLE_SECONDS,
        )
    return options


def make_engine(url: str, settings: Settings | None = None, *, pooled: bool = True) -> Engine:
    """An engine for `url`. Refuses a remote database whose TLS certificate would not be verified.

    @param pooled False for one-shot tools (Alembic, the command line): connect, work, disconnect.
    """
    settings = settings or get_settings()
    problems = database_problems(settings, url)
    if problems:
        raise SettingsError("Cannot connect to the database: " + "; ".join(problems))
    options = engine_options(settings)
    if "connect_timeout" in make_url(url).query:
        del options["connect_args"]["connect_timeout"]  # a timeout written into the URL itself is the more specific one
    if not pooled:
        for name in ("pool_size", "max_overflow", "pool_timeout", "pool_recycle"):
            options.pop(name, None)
        options["poolclass"] = NullPool
    return create_engine(url, **options)


@lru_cache(maxsize=1)
def _default_sessionmaker() -> sessionmaker[Session]:
    settings = get_settings()
    return sessionmaker(bind=make_engine(settings.database_url, settings), expire_on_commit=False)


def get_session() -> Iterator[Session]:
    with _default_sessionmaker()() as session:
        yield session
