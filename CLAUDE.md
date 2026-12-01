# MineLedger

MineLedger teaches real introductory accounting inside Minecraft. A computer block opens "MineOS",
whose MineLedger app offers courses, multiple-choice concept mastery, a journal-entry lab, and local
progress. A separate FastAPI service holds the same curriculum in PostgreSQL for online browsing and,
later, authoritative progress and a teacher portal.

`AGENTS.md` is the detailed guide: the per-task file map, exact behavioral rules, and machine-specific
build notes. It is imported below, so it loads with this file. This file is the overview; where the
two disagree, check the code and fix whichever is stale.

@AGENTS.md

## Layout

| Path | Responsibility |
| --- | --- |
| `minecraft-mod/` | Fabric mod (Java 25, Minecraft 26.3). Run Gradle here |
| `minecraft-mod/src/main/java/com/mineledger/` | Domain, free of Minecraft classes: `accounting/` (grading, mastery), `education/` (courses, lessons), `curriculum/` (JSON loader), `progress/` (save files), `backend/` (HTTP client, connection state), `backend/auth/` (sign-in), `backend/online/` (server-graded assignments), `presentation/` |
| `minecraft-mod/src/client/` | Every screen, widget and render call |
| `minecraft-mod/src/main/resources/data/mineledger/curriculum/accounting_101.json` | The single source of curriculum content |
| `backend/` | FastAPI + SQLAlchemy 2 + Alembic + psycopg 3, Python 3.13. PostgreSQL 17 in Docker locally; optionally Supabase as hosted PostgreSQL |
| `backend/src/mineledger_api/` | `curriculum` (Python port of the Java loader), `importer`, `api`, `grading`, `auth`, `users`, `profiles`, `profile_api`, `progress`, `progress_api`, `models`, `schemas`, `cli` |
| `shared/fixtures/` | Cases that the Java and Python suites both run, so the two sides cannot drift |

Topic documents live beside the code (`minecraft-mod/*.md`, `backend/README.md`,
`backend/AUTHENTICATION.md`, `backend/PROFILES.md`, `backend/PROGRESS.md`, `backend/SUPABASE.md`); `AGENTS.md` says which one to open for which task.

## How the pieces fit

**Curriculum.** The JSON file is authored by hand and bundled in the mod. The mod loads and validates
it at startup. The backend validates the same file with the same rules and imports it into PostgreSQL
(`mineledger import-curriculum`); the import is idempotent and refuses destructive changes. The
database is a copy, never the source. Content is never written as Java or Python literals.

**Mod to backend.** The mod talks to the backend over plain `java.net.http`, off the render thread:
`/health`, `/api/v1/meta` (version check), then the curriculum endpoints, all read-only `GET`s. Browsing
and question preview need no account. The API hides answer keys, so backend content is never graded
locally, never earns local XP, and is never turned into local mastery models. The only requests that
change anything are a signed-in student's answer submissions (see Server progress below). The backend
also has a stateless `POST /api/v1/questions/{id}/grade`, which the mod never calls.

**Connection modes.** Settings offers Automatic (default), Online Required and Offline Practice, saved
in `<game dir>/mineledger/config.json`. Automatic falls back to offline practice only when deciding
fresh; a failure while backend content is on screen becomes "Connection lost" and waits for the
student. Online Required shows local content only after an explicit switch. Offline makes no network
calls. Details: `minecraft-mod/BACKEND_MODE.md`.

**Offline practice.** All grading, mastery, XP and Recharge happen locally. A concept is mastered after
two distinct correct questions and awards 20 XP once; the journal lab awards 10 XP per unique correct
question. Missed questions rotate back automatically. Recharge Practice replays a completed
assignment's full bank and writes nothing. Progress is JSON per profile at
`<game dir>/mineledger/progress/<uuid>.json`; it is labeled local XP and never uploaded.

**Authentication.** The API verifies access tokens from an external OpenID Connect provider (Auth0 in
development) and maps them to rows in `users` with a `student` or `teacher` role. Players sign in from
MineLedger Settings: the system browser opens, the mod completes Authorization Code with PKCE as a
public client, and the sign-in counts once `GET /api/v1/users/me` accepts the token. Sign-in needs the
server and changes nothing about offline practice. Details: `backend/AUTHENTICATION.md`.

**Profiles and onboarding.** After sign-in the mod reads `GET /api/v1/users/me/profile`; if onboarding
is incomplete, a setup window asks for a display name and saves it with `PUT`. Students and teachers use
the same window, and it offers no account-type choice. The server gets the suggested name and a verified
email from the provider's OpenID Connect UserInfo endpoint, never from the client. The profile is kept
in memory in the game, is never required offline, and is separate from progress. Details:
`backend/PROFILES.md`.

**Server progress.** Signed-in students submit answers that the server grades, records and rewards,
using the same mastery rules as offline practice, with idempotency keys and a per-student lock
(`backend/PROGRESS.md`). In the game this is the online assignment window, opened from the online
Courses tab: the client sends a question ID, an option ID and a key, and displays the server's verdict,
bars and XP. An answer whose outcome is unknown stays pending on disk and is resent with the same key
until the server settles it. Server progress and local practice are separate and separately labelled.
Details: `minecraft-mod/ONLINE_ASSIGNMENTS.md`.

## Conventions

- Start with `git status --short`. Keep changes focused: no speculative refactors, dependencies or features.
- Accounting logic stays out of Minecraft classes and out of UI callbacks. Grade by stable `Account`
  identifiers and `BigDecimal`, never by display text.
- Accounting content must be real accounting.
- Do not change MineOS appearance, navigation, or the computer block's model, textures or
  registration unless asked.
- No HTTP on the render thread; apply results on the client thread and drop stale ones; no polling.
- Database changes go in a new Alembic revision. Never edit an applied one. A migration that creates a
  table also enables row-level security on it.
- Report compilation and tests separately from interactive GUI checks, and never claim a visual
  check that was not run.
- Update `AGENTS.md` when architecture, entry points, commands or constraints change.

## Commands

Mod, PowerShell from `minecraft-mod/` (needs Java 25; see `AGENTS.md` for this machine's `JAVA_HOME`):

```powershell
./gradlew.bat build test --console=plain   # compiles, validates the curriculum, runs JUnit
./gradlew.bat validateCurriculum
./gradlew.bat runClient                    # interactive testing only
```

Backend, PowerShell from `backend/` (Docker Desktop running):

```powershell
docker compose up -d --wait                # PostgreSQL on 127.0.0.1:5433
.\.venv\Scripts\alembic upgrade head
.\.venv\Scripts\mineledger import-curriculum
.\.venv\Scripts\python -m pytest           # uses the mineledger_test database only
.\.venv\Scripts\uvicorn mineledger_api.main:app --reload   # http://localhost:8000/docs
```

A change to the curriculum JSON or to anything in `shared/fixtures/` affects both suites; run both.

## Compatibility constraints

- Versions are pinned in `minecraft-mod/gradle.properties`. Minecraft 26.3 UI APIs differ from older
  releases, so inspect the installed classes before trusting examples from elsewhere.
- Curriculum IDs are permanent. Save files and database rows refer to them, and the importer refuses
  to drop or retype one.
- The Java loader and the Python port must accept and reject the same files, and both graders must
  agree. The shared fixtures enforce this; change both sides together.
- Changing a backend response shape incompatibly means bumping `API_VERSION` in `backend/.../api.py`,
  teaching the mod's compatibility check about it, and regenerating `shared/fixtures/api_responses/`.
- Save files (`progress/<uuid>.json`, schema 1) are never reset silently; corrupt or unsupported
  files are preserved.
- `runClient` uses a fixed development username and UUID. Do not randomize them, or testing picks a
  different save file.

## Security constraints

- A Minecraft UUID or username never proves identity to the backend.
- Roles live in the database and change only through the operator CLI. Never add an HTTP endpoint that
  writes a role, and never trust a role claim from a token or request.
- Tokens must be asymmetric-signed and are never logged. The backend stores no passwords.
- Nothing shipped in the mod jar may be a secret. `config.json` holds no credentials.
- No password is ever entered in the game. Access tokens stay in memory; only the refresh token is
  stored, in `mineledger/session.json`. Tokens travel only over https or to this computer.
- The sign-in code never reads or writes local progress, and local XP is never merged into server XP.
- The public stateless grader reveals answers. It exists in development mode only, where the server
  answers just its own computer. Anything students can reach runs with `MINELEDGER_ENV=production`.
- Answer keys and explanations stay out of every question-retrieval response; tests check this.
- The server never accepts a user ID, verdict, XP amount or completion flag from a client, and online
  code in the mod never grades or computes progress itself.
- A profile request carries a display name and nothing else. An email is stored only when the identity
  provider's UserInfo answer, for the same subject, says it is verified. Never read profile data from
  access-token claims or from a request, and never let a profile field affect authorization.
- Profile data is not written to any local Minecraft file.
- A submission's idempotency key is created once and reused for every retry. A timeout is "outcome
  unknown", never "not processed". The pending-answer file holds no token.
- Duplicate credit and XP are prevented by database constraints as well as the transaction lock; keep both.
- Secrets, including the database URL for any real deployment, come from the environment. A hosted
  database's URL lives only in the git-ignored `backend/.env.supabase`.
- Supabase is plain PostgreSQL here: no Supabase Auth, no Data API, no Supabase keys in any client.
  Only FastAPI connects to the database, over TLS verified against the provider's CA.
- Never write to a hosted database (migrations, import, tests) unless the user asked for exactly that.
- These need a new, explicit request: syncing or migrating local progress, teacher features (including
  any way to request or self-assign the teacher role), schools, classrooms, LLM grading, AI question
  generation.
