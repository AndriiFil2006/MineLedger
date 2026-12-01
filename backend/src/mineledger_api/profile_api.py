"""The caller's own profile: read it, and save it to complete onboarding (Milestone 14A).

Both handlers answer about the authenticated caller only, whatever their role. Neither takes a user
ID, and the only thing a request can assert is a display name: the role is never read from or written
by these routes, and an email is only ever taken from the identity provider.
"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, status
from sqlalchemy.orm import Session

from . import profiles, schemas
from .auth import ROLE_ERRORS, CurrentUser, ProviderClaims
from .db import get_session

SessionDep = Annotated[Session, Depends(get_session)]

router = APIRouter(prefix="/api/v1", tags=["users"], responses=ROLE_ERRORS)


@router.get("/users/me/profile", response_model=schemas.Profile)
def get_my_profile(user: CurrentUser, session: SessionDep, provider: ProviderClaims) -> schemas.Profile:
    """The caller's profile. Before onboarding it carries what the identity provider offers to start from.

    A user who has never saved a profile gets `onboarding_completed: false`, not an error, and reading
    creates nothing. The provider is asked only in that case; afterwards the stored profile is returned.
    """
    profile = profiles.get_profile(session, user.id)
    if profile is not None and profile.onboarding_completed_at is not None:
        return _view(profile)
    claims = provider()
    return schemas.Profile(
        display_name=profile.display_name if profile else None,
        verified_email=profiles.verified_email(claims),
        onboarding_completed=False,
        suggested_display_name=profiles.suggested_display_name(claims),
        updated_at=profile.updated_at if profile else None,
    )


@router.put(
    "/users/me/profile",
    response_model=schemas.Profile,
    responses={422: {"description": "The display name is missing or not acceptable, or the body has any other field"}},
)
def save_my_profile(
    request: schemas.ProfileUpdate, user: CurrentUser, session: SessionDep, provider: ProviderClaims
) -> schemas.Profile:
    """Save the caller's display name and complete onboarding. Safe to repeat: there is one profile per user.

    The verified email is refreshed from the identity provider here, never from the request. If the
    provider cannot be asked, the name is still saved and a previously stored email is kept.
    """
    try:
        name = profiles.normalize_display_name(request.display_name)
    except profiles.InvalidDisplayName as error:
        raise HTTPException(status.HTTP_422_UNPROCESSABLE_CONTENT, str(error)) from None
    return _view(profiles.save_profile(session, user.id, name, provider()))


def _view(profile) -> schemas.Profile:
    return schemas.Profile(
        display_name=profile.display_name,
        verified_email=profile.verified_email,
        onboarding_completed=profile.onboarding_completed_at is not None,
        suggested_display_name=None,
        updated_at=profile.updated_at,
    )
