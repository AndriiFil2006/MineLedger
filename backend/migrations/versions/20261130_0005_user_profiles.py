"""user profiles: display name, provider-verified email and onboarding status (Milestone 14A)

Adds one table that references `users`; no existing table or row is altered, so every user, attempt,
credit, completion and XP total is exactly as it was. A user without a row here simply has not
onboarded yet. Identity stays in `users` (`issuer` + `subject`); the provider's subject is not copied.

Row-level security is enabled on the new table, as migration 0004 requires of every later table.
Standard PostgreSQL only. Downgrading drops the table and therefore deletes saved profiles (and
nothing else).

Revision ID: 0005
Revises: 0004
Create Date: 2026-11-30 15:00:00
"""
from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = '0005'
down_revision: str | None = '0004'
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table('user_profiles',
    sa.Column('user_id', sa.Uuid(), nullable=False),
    sa.Column('display_name', sa.String(length=40), nullable=False),
    sa.Column('verified_email', sa.String(length=320), nullable=True),
    sa.Column('onboarding_completed_at', sa.DateTime(timezone=True), nullable=True),
    sa.Column('created_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.Column('updated_at', sa.DateTime(timezone=True), server_default=sa.text('now()'), nullable=False),
    sa.CheckConstraint('display_name = btrim(display_name) AND char_length(display_name) BETWEEN 1 AND 40', name=op.f('ck_user_profiles_display_name_shape')),
    sa.CheckConstraint("verified_email IS NULL OR position('@' in verified_email) > 1", name=op.f('ck_user_profiles_verified_email_shape')),
    sa.ForeignKeyConstraint(['user_id'], ['users.id'], name=op.f('fk_user_profiles_user_id_users'), ondelete='CASCADE'),
    sa.PrimaryKeyConstraint('user_id', name=op.f('pk_user_profiles'))
    )
    op.create_index(op.f('ix_user_profiles_verified_email'), 'user_profiles', ['verified_email'], unique=False)
    op.execute('ALTER TABLE user_profiles ENABLE ROW LEVEL SECURITY')


def downgrade() -> None:
    op.drop_index(op.f('ix_user_profiles_verified_email'), table_name='user_profiles')
    op.drop_table('user_profiles')
