-- Optional hardening: a least-privilege role for the running API (Milestone 13E, see SUPABASE.md).
--
-- Run once as the table owner (on Supabase: the SQL editor, or psql as `postgres`), AFTER
-- `alembic upgrade head`. It is safe to run again. It creates no password: set one afterwards,
-- yourself, with    ALTER ROLE mineledger_app PASSWORD '...';    and never put it in a tracked file.
--
-- The owner keeps running migrations, the curriculum import and the `mineledger` user commands.
-- The API, connecting as mineledger_app, can then do only what serving students needs:
--   read the curriculum; create and lock user rows; save profiles; append attempts, credits and completions.
-- It cannot delete or rewrite progress, change the curriculum, or alter or drop any table.

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'mineledger_app') THEN
        CREATE ROLE mineledger_app LOGIN NOINHERIT;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA public TO mineledger_app;

-- Curriculum: read only.
GRANT SELECT ON curriculum_bundles, courses, units, assignments, concepts, questions, answer_options,
    journal_labs, journal_account_choices, concept_lessons, lesson_worked_examples TO mineledger_app;

-- Users: created on first sign-in, read on every request, and locked (SELECT ... FOR UPDATE needs
-- UPDATE) while a submission is processed. Role changes are made by the owner through the CLI.
GRANT SELECT, INSERT, UPDATE ON users TO mineledger_app;

-- Profiles: a user's own display name and provider-verified email, written at onboarding and on edit.
GRANT SELECT, INSERT, UPDATE ON user_profiles TO mineledger_app;

-- Progress: append only.
GRANT SELECT, INSERT ON question_attempts, question_credits, concept_completions TO mineledger_app;

-- Row-level security is enabled on every table (migration 0004), and a role that does not own a table
-- sees nothing without a policy. These let this one role through; the grants above still limit what it
-- may do. No policy is created for Supabase's anon or authenticated roles.
DO $$
DECLARE
    name text;
BEGIN
    FOREACH name IN ARRAY ARRAY[
        'curriculum_bundles', 'courses', 'units', 'assignments', 'concepts', 'questions', 'answer_options',
        'journal_labs', 'journal_account_choices', 'concept_lessons', 'lesson_worked_examples',
        'users', 'user_profiles', 'question_attempts', 'question_credits', 'concept_completions'
    ]
    LOOP
        EXECUTE format('DROP POLICY IF EXISTS mineledger_app_access ON %I', name);
        EXECUTE format('CREATE POLICY mineledger_app_access ON %I FOR ALL TO mineledger_app USING (true) WITH CHECK (true)', name);
    END LOOP;
END
$$;
