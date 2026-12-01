"""row-level security on every table, so nothing is readable through a hosted Data API (Milestone 13E)

Supabase can publish the `public` schema through a generated REST and GraphQL API for its `anon` and
`authenticated` roles. MineLedger does not use that API: FastAPI is the only door. Enabling row-level
security with no policies means those roles see no rows and can write none, whatever the dashboard's
Data API setting is. Answer keys, users and progress therefore stay private even if the API is left on.

The table owner is not subject to row-level security, so the backend, Alembic and the importer are
unaffected, on Supabase and on local PostgreSQL alike. A dedicated non-owner application role needs
explicit policies; `docker/supabase/app_role.sql` creates them.

No data is changed. Standard PostgreSQL only.

Revision ID: 0004
Revises: 0003
Create Date: 2026-11-30 10:00:00
"""
from __future__ import annotations

from collections.abc import Sequence

from alembic import op

revision: str = '0004'
down_revision: str | None = '0003'
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None

# Every table that exists at this revision, including Alembic's own. Later migrations must enable
# row-level security on the tables they create; a test fails if one is missed.
TABLES = (
    'alembic_version',
    'curriculum_bundles', 'courses', 'units', 'assignments', 'concepts', 'questions', 'answer_options',
    'journal_labs', 'journal_account_choices', 'concept_lessons', 'lesson_worked_examples',
    'users',
    'question_attempts', 'question_credits', 'concept_completions',
)


def upgrade() -> None:
    for table in TABLES:
        op.execute(f'ALTER TABLE {table} ENABLE ROW LEVEL SECURITY')


def downgrade() -> None:
    for table in TABLES:
        op.execute(f'ALTER TABLE {table} DISABLE ROW LEVEL SECURITY')
