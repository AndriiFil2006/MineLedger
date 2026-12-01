"""User profiles and onboarding (Milestone 14A). See backend/PROFILES.md.

A profile is what a signed-in person chose to be called, plus an email address when the identity
provider vouches for one. It grants nothing: roles stay in `users` and change only through the
operator CLI. Nothing here takes a user ID, a role or a "verified" flag from a request.
"""

from __future__ import annotations

import re
import unicodedata
import uuid
from collections.abc import Mapping

from sqlalchemy import func, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from .models import DISPLAY_NAME_MAX_LENGTH, EMAIL_MAX_LENGTH, Profile

# Zero-width joiner and non-joiner are part of ordinary spelling in several scripts; every other
# control, format (including text-direction overrides), surrogate, private-use or unassigned
# character is refused.
_ALLOWED_FORMAT_CHARACTERS = frozenset({"‌", "‍"})
_EMAIL = re.compile(r"[^@\s]+@[^@\s]+")
# Standard OpenID Connect claims that can name a person, most specific first.
_NAME_CLAIMS = ("name", "nickname", "preferred_username", "given_name")


class InvalidDisplayName(ValueError):
    """The message is written for the person typing the name."""


def normalize_display_name(raw: str) -> str:
    """The name as it will be stored: NFC, trimmed, with single spaces. Raises `InvalidDisplayName`."""
    name = unicodedata.normalize("NFC", raw)
    for character in name:
        category = unicodedata.category(character)
        if category in ("Zl", "Zp") or (category.startswith("C") and character not in _ALLOWED_FORMAT_CHARACTERS):
            raise InvalidDisplayName("A display name cannot contain line breaks or control characters.")
    name = " ".join(name.split())
    if not name:
        raise InvalidDisplayName("Enter a display name.")
    if len(name) > DISPLAY_NAME_MAX_LENGTH:
        raise InvalidDisplayName(f"A display name can be at most {DISPLAY_NAME_MAX_LENGTH} characters long.")
    if not any(unicodedata.category(character)[0] in "LN" for character in name):
        raise InvalidDisplayName("A display name needs at least one letter or number.")
    return name


def verified_email(claims: Mapping[str, object] | None) -> str | None:
    """The provider's email for this account, only if the provider itself says it is verified.

    `email_verified` must be the JSON value `true`: a missing claim, the string "true" or any other
    truthy value is not verification.
    """
    if not claims or claims.get("email_verified") is not True:
        return None
    email = claims.get("email")
    if not isinstance(email, str):
        return None
    email = email.strip()
    if len(email) > EMAIL_MAX_LENGTH or not _EMAIL.fullmatch(email) or not email.isprintable():
        return None
    return email


def suggested_display_name(claims: Mapping[str, object] | None) -> str | None:
    """A name to pre-fill at onboarding, from the provider. Never an email address, never stored by itself."""
    for claim in _NAME_CLAIMS:
        value = (claims or {}).get(claim)
        if not isinstance(value, str) or "@" in value:
            continue  # providers commonly fill `name` with the email address when they know nothing better
        try:
            return normalize_display_name(value)
        except InvalidDisplayName:
            continue
    return None


def get_profile(session: Session, user_id: uuid.UUID) -> Profile | None:
    return session.get(Profile, user_id)


def save_profile(
    session: Session, user_id: uuid.UUID, display_name: str, claims: Mapping[str, object] | None
) -> Profile:
    """Create or update the caller's profile and mark onboarding complete.

    One statement, so a repeated or concurrent request cannot create a second row or fail on the first
    one's: the primary key keeps one profile per user and the later write wins. `claims` is the identity
    provider's answer about this user, or None when it could not be asked; then a stored email is kept.
    """
    values = {"user_id": user_id, "display_name": normalize_display_name(display_name), "onboarding_completed_at": func.now()}
    if claims is not None:
        values["verified_email"] = verified_email(claims)
    statement = insert(Profile).values(**values)
    changes = {
        "display_name": statement.excluded.display_name,
        "onboarding_completed_at": func.coalesce(Profile.onboarding_completed_at, func.now()),
        "updated_at": func.now(),
    }
    if claims is not None:
        changes["verified_email"] = statement.excluded.verified_email
    session.execute(statement.on_conflict_do_update(index_elements=[Profile.user_id], set_=changes))
    session.commit()
    return session.scalars(select(Profile).where(Profile.user_id == user_id).execution_options(populate_existing=True)).one()
