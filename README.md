# MineLedger

**Learn introductory accounting inside Minecraft.**

MineLedger is a Fabric mod and a companion backend that turn a first accounting course into something
you play. You place a computer in your world, sit down at it, and work through real accounting
questions framed as the business of a Minecraft shop: buying shovels on credit, paying suppliers,
recording journal entries. The accounting is real; only the setting is blocks.

Right-clicking the **MineLedger Computer** block opens **MineOS**, a small in-game desktop. Its
MineLedger app holds the course: units, assignments, lessons, questions, and your progress. You can
practice entirely offline, or sign in and have a server grade your answers and keep your official
progress.

> MineLedger is under active development. One assignment is fully playable today; the rest of the
> course outline is visible in the app as "Coming Soon". See [Current limitations](#current-limitations).

## Screenshots

**The MineLedger Computer.** Place it anywhere and right-click it.

![A MineLedger Computer block placed in a desert, with another held in the player's hand](docs/screenshots/computer-block.png)

**MineOS.** The in-game desktop the computer opens, with the MineLedger app.

![The MineOS desktop showing the MineLedger app icon and a Shutdown button](docs/screenshots/mineos.png)

**Courses.** Accounting 101 and its three units, browsed while online.

![The MineLedger app's Courses tab listing Unit 1 Accounting Fundamentals, Unit 2 Recording Transactions and Unit 3 Adjusting Entries](docs/screenshots/assignments.png)

**A server-graded question.** The answer has just been marked correct, with the explanation below it,
the concept bars above, and the student's server XP in the corner.

![An online multiple-choice question about paying a supplier, answered correctly, showing 1 of 2 concepts completed and 20 server XP](docs/screenshots/concept-mastery.png)

## Features

### Working today

**In the game**

- **MineLedger Computer and MineOS.** A placeable computer block (Creative inventory → Functional
  Blocks) that opens a desktop with the MineLedger app.
- **Course structure.** Accounting 101 is organised into three units and eight assignments, each made
  of concepts. Assignment 2.1, *Journal Entries*, is playable: two concepts, three questions each.
- **Multiple-choice exercises** with a written explanation after every answer.
- **Concept mastery.** A concept is mastered after two *different* questions are answered correctly.
  Missed questions come back later; earned credit is never lost. Concepts unlock in order.
- **XP and completion.** Each mastered concept awards 20 XP once. Completing every concept completes
  the assignment.
- **Concept lessons.** A "Learn / Review Concept" page with worked examples, available mid-question.
- **Recharge Practice.** Replay a completed assignment's full question bank for review. It never
  awards XP or changes mastery.
- **Journal-entry lab.** A separate practice exercise: choose the debit account, the credit account
  and the amount for three scenarios.
- **Offline practice.** Everything above works with no server. Progress is saved per player on your
  own computer and survives restarts.

**With the backend**

- **Automatic connection and fallback.** The app uses the server when it is reachable and falls back
  to offline practice when it is not. You can also require online, or stay offline, in Settings.
- **Sign-in through your browser.** OAuth 2.0 / OpenID Connect (Authorization Code with PKCE) against
  Auth0. No password is ever typed into Minecraft, and the mod contains no secret.
- **Server-graded assignments.** Signed-in students answer online; the server grades each answer and
  owns mastery, completion and XP. The client only sends which option was chosen.
- **Reliable submissions.** Every answer carries an idempotency key. If a reply is lost, the same
  answer is resent with the same key and is recorded and rewarded at most once, even across a game
  restart.
- **Online Recharge**, graded by the server and never rewarded.
- **Student and teacher roles**, stored on the server and changed only by an operator.
- **First-login profile setup.** After signing in, a student or teacher chooses a display name. The
  server stores it with an email address only when the sign-in service reports one as verified. The
  account type is never chosen in the game, and existing progress is untouched.
- **PostgreSQL persistence**, either a local Docker database or a hosted Supabase project, with
  row-level security closing the tables to everything except the backend.

### Not built yet

The remaining seven assignments, classrooms, the teacher portal, analytics and AI-assisted
question generation. See the [Roadmap](#roadmap).

## Architecture

```mermaid
flowchart LR
    subgraph Game["Minecraft (Fabric client)"]
        Block["MineLedger Computer block"] --> MineOS["MineOS / MineLedger app"]
        MineOS --> Offline["Offline practice<br/>local grading, local XP,<br/>JSON save file"]
        MineOS --> Online["Online assignments<br/>sends chosen option + idempotency key"]
    end

    Browser["System browser"]
    Auth0["Auth0<br/>(OpenID Connect provider)"]
    API["FastAPI backend<br/>grading, mastery, XP, roles"]
    DB[("PostgreSQL<br/>Supabase or local Docker")]

    MineOS -. "Sign In opens" .-> Browser
    Browser <--> Auth0
    Auth0 -- "access token" --> MineOS
    Online -- "HTTPS + bearer token" --> API
    API -- "verifies token signature" --> Auth0
    API -- "SQL over verified TLS" --> DB
```

- The **mod** never talks to the database. It only knows the backend's address.
- The **backend** issues no tokens and stores no passwords. It verifies Auth0's signed access tokens
  and maps each one to a row in its own `users` table.
- **Supabase** is used purely as managed PostgreSQL. Supabase Auth and its generated Data API are not
  used.
- The **curriculum** is one JSON file bundled with the mod. The backend imports the same file into
  PostgreSQL, so both sides teach identical content.

### Online and offline progress are separate

| | Offline practice | Online assignments |
| --- | --- | --- |
| Who grades | The mod, on your computer | The server |
| Where progress lives | `mineledger/progress/<player>.json` in the game folder | PostgreSQL |
| XP | "Local XP", for practice | "Server XP", official |
| Needs sign-in | No | Yes, as a student |
| Works without internet | Yes | No |

The two are never merged or synchronised. Local XP is not uploaded, and server progress is not written
to the local save. The app labels each clearly.

## Technology stack

| Layer | Technology | Version |
| --- | --- | --- |
| Game | Minecraft Java Edition | 26.3 |
| Mod loader | Fabric Loader / Fabric API | 0.20.1 / 0.165.2+26.3 |
| Mod build | Gradle with Fabric Loom | Loom 1.19-SNAPSHOT |
| Mod language | Java | 25 |
| Mod tests | JUnit | 4.13.2 |
| Backend language | Python | 3.12 or 3.13 (tested on 3.13.0) |
| API framework | FastAPI, Uvicorn, Pydantic | 0.163.1, 0.54.0, 2.14.3 |
| Database access | SQLAlchemy, psycopg 3 | 2.1.8, 3.3.9 |
| Migrations | Alembic | 1.20.1 |
| Token verification | PyJWT with cryptography | 2.15.1 |
| Backend tests | pytest | 9.2.0 |
| Database | PostgreSQL (Docker image `postgres:17`, or Supabase) | 17 |
| Identity provider | Auth0 (any OpenID Connect provider works) | hosted |

Backend versions are the tested ones recorded in `backend/requirements-lock.txt`.

## Getting started

These instructions are for Windows with PowerShell, which is what the project is developed on.

### Prerequisites

- **Java 25** (a JDK), for the mod.
- **Python 3.12 or 3.13**, for the backend.
- **Docker Desktop**, for the local PostgreSQL database and for running the backend tests.
- **Git.**
- Optional: an **Auth0** account for sign-in, and a **Supabase** project for a hosted database.

You can run the mod alone, with no backend at all, and get full offline practice. Skip to
[step 5](#5-run-minecraft) for that.

### 1. Install the backend

```powershell
cd backend
py -3.13 -m venv .venv
.\.venv\Scripts\Activate.ps1          # if blocked: Set-ExecutionPolicy -Scope CurrentUser RemoteSigned
python -m pip install --upgrade pip
pip install -e ".[dev]"
```

### 2. Choose a database

**Option A: local PostgreSQL (default).** No configuration needed.

```powershell
docker compose up -d --wait           # PostgreSQL 17 on 127.0.0.1:5433
```

**Option B: Supabase.** Create a project, switch its Data API off, download its CA certificate, and put
the connection string in a git-ignored `backend/.env.supabase`. The full walkthrough, including the
security checklist, is in [`backend/SUPABASE.md`](backend/SUPABASE.md). Select it with:

```powershell
$env:MINELEDGER_PROFILE = 'supabase'
```

A database on another machine is refused unless its TLS certificate is verified.

### 3. Configure settings

Settings are `MINELEDGER_*` environment variables, or the same names in a git-ignored `backend/.env`.
Copy the template and edit it:

```powershell
Copy-Item .env.example .env
```

For sign-in you need three values from Auth0, none of them secret:

```
MINELEDGER_AUTH_ISSUER=https://<your-tenant>.auth0.com/
MINELEDGER_AUTH_AUDIENCE=<your API identifier>
MINELEDGER_AUTH_CLIENT_ID=<your Native application's client ID>
```

Setting up the Auth0 tenant, API and Native application (including the exact callback URLs to
register) is described step by step in [`backend/AUTHENTICATION.md`](backend/AUTHENTICATION.md),
section 4. Without these values the backend still serves the curriculum, and the game still works for
browsing and offline practice; only sign-in and online assignments are unavailable.

Never commit `.env`, `.env.supabase` or anything in `backend/certs/`.

### 4. Create the schema, import the curriculum, start the API

```powershell
alembic upgrade head                  # creates the tables
mineledger import-curriculum          # loads Accounting 101 from the mod's bundled JSON
mineledger check-database             # read-only: confirms where you are connected and that it is set up
uvicorn mineledger_api.main:app --port 8000
```

The server's first log line names the database it is using. Interactive API documentation is at
<http://127.0.0.1:8000/docs>.

In its default development mode the backend only answers requests from the computer it runs on.

### 5. Run Minecraft

In a second terminal:

```powershell
cd minecraft-mod
$env:JAVA_HOME = 'C:/Program Files/Java/jdk-25'    # the path to your Java 25 installation
./gradlew.bat runClient
```

The first run downloads Minecraft and its dependencies. Then:

1. Create or open a world in Creative mode.
2. Take the **MineLedger Computer** from the Functional Blocks tab, place it, and right-click it.
3. Open **MineLedger** on the MineOS desktop.
4. For offline practice: **Assignments** → Assignment 2.1.
5. For online work: check the title bar says **Online**, open **Settings** → **Sign In**, then
   **Courses** → Accounting 101 → Unit 2 → Assignment 2.1 → **Start or Continue Assignment**.

The mod looks for the backend at `http://127.0.0.1:8000`. That address and the connection mode live in
`mineledger/config.json` inside the game folder (`minecraft-mod/run/` during development).

## Project structure

```
MineLedger/
├── minecraft-mod/                  Fabric mod (run Gradle here)
│   ├── src/main/java/com/mineledger/
│   │   ├── accounting/             Grading, concept mastery, Recharge (no Minecraft classes)
│   │   ├── education/              Courses, units, assignments, lessons
│   │   ├── curriculum/             Loads and validates the curriculum JSON
│   │   ├── progress/               Local save files
│   │   ├── backend/                HTTP client and connection state
│   │   │   ├── auth/               Browser sign-in (OAuth 2.0 with PKCE)
│   │   │   └── online/             Server-graded assignments, pending answers, profile setup
│   │   └── block/                  The MineLedger Computer block
│   ├── src/client/                 Every screen and widget (MineOS, assignment windows)
│   ├── src/main/resources/data/mineledger/curriculum/accounting_101.json
│   │                               The single source of course content
│   └── src/test/                   JUnit tests
├── backend/                        FastAPI service
│   ├── src/mineledger_api/         API, grading, progress, auth, profiles, importer, CLI
│   ├── migrations/versions/        Alembic migrations 0001 to 0005
│   ├── docker/                     Local database init script; optional Supabase role script
│   ├── tests/                      pytest suite
│   └── docker-compose.yml          Local PostgreSQL
├── shared/fixtures/                Test cases and real API responses that both the Java and
│                                   Python suites check, so the two sides cannot drift apart
├── docs/screenshots/               Images used in this README
├── AGENTS.md, CLAUDE.md            Guides for AI coding assistants working in this repository
├── LICENSE
└── README.md
```

Accounting logic is kept free of Minecraft classes so it can be tested on its own, and all rendering
lives under `src/client`.

### Further documentation

| Topic | Document |
| --- | --- |
| Backend setup, API reference, importer | [`backend/README.md`](backend/README.md) |
| Sign-in, roles, Auth0 setup, deployment modes | [`backend/AUTHENTICATION.md`](backend/AUTHENTICATION.md) |
| Profiles, first-login onboarding, privacy | [`backend/PROFILES.md`](backend/PROFILES.md) |
| Server grading, mastery, XP, idempotency | [`backend/PROGRESS.md`](backend/PROGRESS.md) |
| Supabase setup, TLS, backups, later deployment | [`backend/SUPABASE.md`](backend/SUPABASE.md) |
| Connection modes and offline fallback | [`minecraft-mod/BACKEND_MODE.md`](minecraft-mod/BACKEND_MODE.md) |
| Online assignments in the game, manual test steps | [`minecraft-mod/ONLINE_ASSIGNMENTS.md`](minecraft-mod/ONLINE_ASSIGNMENTS.md) |
| Curriculum file format | [`minecraft-mod/CURRICULUM_ARCHITECTURE.md`](minecraft-mod/CURRICULUM_ARCHITECTURE.md) |
| Concept mastery rules | [`minecraft-mod/CONCEPT_MASTERY.md`](minecraft-mod/CONCEPT_MASTERY.md) |
| Local save format | [`minecraft-mod/LOCAL_PROGRESS.md`](minecraft-mod/LOCAL_PROGRESS.md) |

## Testing

**Backend** (from `backend/`, with Docker Desktop running):

```powershell
docker compose up -d --wait
.\.venv\Scripts\python -m pytest
```

The suite rebuilds and empties its database as it runs, so it only ever uses the local
`mineledger_test` database and refuses any hosted one. It needs no Auth0 account; a stand-in identity
provider is started for the tests.

**Mod** (from `minecraft-mod/`, with `JAVA_HOME` pointing at Java 25):

```powershell
./gradlew.bat build test --console=plain
```

`build` compiles the mod, validates the bundled curriculum and runs the JUnit tests. The mod jar is
written to `minecraft-mod/build/libs/mineledger-1.0.0.jar`, and the test report to
`minecraft-mod/build/reports/tests/test/index.html`. No running backend is needed.

Editing the curriculum JSON or anything in `shared/fixtures/` affects both suites; run both.

## Current limitations

- **One playable assignment.** Assignment 2.1 has content. The other seven are listed as Coming Soon.
- **Multiple choice only online.** The journal-entry lab is offline practice and is not graded by the
  server.
- **Not deployed.** The backend runs on a developer's machine. Hosting it (for example on Railway or
  Render) is described in `backend/SUPABASE.md` but has not been done.
- **Development mode is local-only by design.** It keeps a public, unauthenticated grading endpoint
  that reveals correct answers, so it refuses every request that does not come from the same
  computer. Anything students can reach must run with `MINELEDGER_ENV=production`, which removes that
  endpoint and refuses to start without verified TLS and sign-in configured.
- **No attempt limit.** A student can find a correct answer by trying each option; every attempt is
  recorded, but nothing acts on it yet.
- **No classes or teacher views.** Teacher accounts exist and can set up a profile, but there is
  nothing else for a teacher to do with one yet. Roles are granted from the command line; there is no
  way to request the teacher role from the game.
- **Profile setup can be skipped**, and has not yet been clicked through against a live Auth0 tenant.
  See `backend/PROFILES.md`, sections 7 and 9.
- **Anyone the identity provider admits becomes a student.** Restrict sign-up in Auth0 if that matters.
- **The remembered sign-in is a plain file** (`mineledger/session.json`) on the player's computer. On a
  shared computer, press Sign Out.
- **No rate limiting** in the application; that belongs to the deployment.
- **Local and server progress are separate**, with no way to move one into the other.
- **Windows is the tested platform.** Nothing is known to be Windows-specific, but other systems have
  not been tried.

Each of the detailed documents above has its own, fuller list.

## Roadmap

All of the following are planned and **not yet implemented**:

- [ ] A way to request the teacher role, reviewed by an administrator
- [ ] Schools and classrooms
- [ ] A teacher administration portal on the web
- [ ] Assignment publishing and management
- [ ] Student analytics and grade tracking
- [ ] AI-assisted accounting question generation

## License

MineLedger is source-available under the [PolyForm Noncommercial License 1.0.0](LICENSE).

- **You may** download it, run it, study it, modify it and share it for any noncommercial purpose,
  including personal use, research and use by schools and other educational institutions.
- **You may not** use it commercially, for example by selling it or a product built on it.
- Keep the copyright notice and the license with any copy you pass on.

Copyright (c) 2026 Andrii Fil. For commercial licensing, get in touch through the repository.

Minecraft is a trademark of Mojang Studios. MineLedger is an independent project and is not affiliated
with or endorsed by Mojang or Microsoft.
