# MineLedger profiles and onboarding

Milestone 14A adds a profile for each signed-in account and a first-login setup step in the game.
A profile is a display name, plus an email address when the sign-in service vouches for one. There are
still no schools, classrooms, join codes or teacher portal.

## 1. What onboarding is

1. The player signs in from MineLedger Settings, exactly as before (`AUTHENTICATION.md`, section 6).
   The first valid token still creates the `users` row as a `student`.
2. The game asks `GET /api/v1/users/me/profile`. If the answer says `onboarding_completed: false`, the
   **Profile Setup** window opens over MineLedger.
3. The window shows a display-name field, pre-filled with the sign-in service's name for the person
   when there is one, the verified email if there is one (read-only), and the account type (read-only).
4. **Save Profile** sends `PUT /api/v1/users/me/profile` with the display name. The server validates and
   stores it, marks onboarding complete, and the game returns to MineLedger.

**Later** closes the window without saving. Nothing is blocked: assignments, progress and offline
practice work the same with or without a profile. The window is offered again after the next sign-in
or game restart, and **Set Up Profile** / **Edit Profile** in Settings opens it at any time.

**Students and teachers go through the same setup.** The window has no account-type choice. A teacher is
a teacher because an administrator ran `mineledger grant-teacher` (`AUTHENTICATION.md`, section 5);
the window only reports that. A student who wants to become a teacher asks an administrator. There is
no in-game or HTTP request for it, and building one is future work.

**People who signed in before this milestone** have a `users` row and no profile. They see the setup
window the next time they sign in. Their attempts, credits, completions and XP are not touched: the
profile lives in its own table and no existing table changed.

**Without the server there is no onboarding.** The profile is asked for only while the connection
state is Online and someone is signed in. Offline Practice makes no request. If the request fails, the
profile is "could not be loaded", nobody is prompted, and Settings offers **Retry Profile**.

## 2. Identity mapping

```
Auth0 account ──(iss, sub) in a verified access token──> users.id (UUID) ──> user_profiles.user_id
```

- `users` remains the only place identity lives: one row per `(issuer, subject)`, as in
  `AUTHENTICATION.md`, section 2. The profile table does not repeat the subject and is not a second way
  to identify anyone.
- Everything else refers to a person by `users.id`. Future school, classroom and enrollment tables
  should do the same; the profile is where their display name comes from, not what they join on.
- The role stays on `users.role`. No profile field grants or implies anything.

## 3. Schema

Migration `0005` (`migrations/versions/20261130_0005_user_profiles.py`) adds one table. No existing
table or row is altered.

| Column | Type | Notes |
| --- | --- | --- |
| `user_id` | UUID, primary key | References `users.id` (`ON DELETE CASCADE`). The primary key is what limits a user to one profile |
| `display_name` | varchar(40), not null | Trimmed, 1 to 40 characters (`ck_user_profiles_display_name_shape`) |
| `verified_email` | varchar(320), nullable | Only ever written from the identity provider's answer. Indexed (`ix_user_profiles_verified_email`), not unique: two provider accounts can share an address |
| `onboarding_completed_at` | timestamptz, nullable | Set by the first save and never moved. Not null means onboarded |
| `created_at`, `updated_at` | timestamptz | `updated_at` moves on every save |

Row-level security is enabled on the table in the same migration (`SUPABASE.md`), and
`docker/supabase/app_role.sql` grants the optional application role `SELECT, INSERT, UPDATE` on it.
`alembic downgrade 0004` drops this table only, which deletes saved profiles and nothing else.

A user with no row has not onboarded. Nothing is back-filled for existing users.

## 4. API

Both routes need a bearer access token and answer about the caller only, whatever their role.

| Method and path | Body | Returns |
| --- | --- | --- |
| `GET /api/v1/users/me/profile` | none | The profile. Before onboarding: `onboarding_completed: false`, `display_name: null`, and what the provider offers (`suggested_display_name`, `verified_email`). Reading creates nothing |
| `PUT /api/v1/users/me/profile` | `{"display_name": "..."}` | The saved profile, with `onboarding_completed: true` |

Response shape:

```json
{
  "display_name": "Alex Rivera",
  "verified_email": "alex@school.example",
  "onboarding_completed": true,
  "suggested_display_name": null,
  "updated_at": "2026-11-30T15:04:05Z"
}
```

- **No user ID and no role, in either direction.** The request body accepts `display_name` and nothing
  else; any other field (`role`, `id`, `user_id`, `email`, `email_verified`, `onboarding_completed`,
  ...) is a 422, not silently ignored. The response has no ID or role either: `/users/me` reports those.
- **Display names** are normalized to NFC, trimmed, and have runs of whitespace collapsed. They must be
  1 to 40 characters, contain at least one letter or number, and contain no control characters, line
  breaks, or invisible formatting characters such as text-direction overrides. A refused name is a 422
  whose `detail` is one sentence written for the player, which the game shows as is.
- **Saving is an upsert in one statement.** Repeating a request, or two requests racing on first save,
  leaves one profile; the later write wins and none fails. `onboarding_completed_at` keeps its first
  value.
- **Errors:** 401 for a missing or invalid token, 403 for a disabled account, 422 as above, 503 when
  authentication is not configured or the database is unavailable.

The response shapes are pinned by `shared/fixtures/api_profile/`, checked by
`tests/test_profiles.py` and parsed by the mod's `ProfileClientTest`. Regenerate after an intentional
change with `MINELEDGER_WRITE_FIXTURES=1 python -m pytest tests/test_profiles.py`.

Adding these routes changes no existing response, so `API_VERSION` is still 1. A mod talking to an
older server gets 404 and reports "this MineLedger server does not support profiles yet".

## 5. Where the name and email come from

The access token MineLedger verifies carries an identity (`iss`, `sub`) and no profile. The backend
does not read names or emails from token claims, and it believes nothing a client says about them.

Instead it asks the provider, using standard OpenID Connect **UserInfo**:

1. `userinfo_endpoint` is read from the configured issuer's discovery document. An https issuer must
   name an https endpoint.
2. The backend calls it with the caller's own access token. Redirects are not followed, so the token
   cannot be carried elsewhere, and the token is not logged.
3. The answer is used only if its `sub` equals the token's subject (OpenID Connect Core 5.3.2).
4. `email` is kept only when `email_verified` is the JSON value `true`. A missing flag, `"true"` as a
   string, or `1` is not verification.
5. `suggested_display_name` is the first usable one of `name`, `nickname`, `preferred_username`,
   `given_name`. A value containing `@` is skipped, because Auth0 fills `name` with the email address
   for username-and-password accounts.

This needs no client secret, no Management API token and no Auth0-specific code. For it to return an
email, the game now requests the `email` scope when signing in (`openid profile email
offline_access`).

**When it is asked.** On `GET` only while onboarding is incomplete, and on every `PUT`. A completed
profile is served from the database without contacting the provider, which keeps MineLedger well
inside Auth0's UserInfo rate limits.

**When it cannot be asked** (provider down, endpoint missing, answer about another subject): the
request still succeeds. There is simply no suggestion and no email; on a save, the name is stored and
an email verified earlier is kept. Onboarding never depends on the provider answering.

**Keeping the email current.** The stored email is refreshed on each save. If the provider stops
vouching for the address, the next save clears it.

## 6. In the game

Code: `minecraft-mod/src/main/java/com/mineledger/backend/online/` (`ProfileSetup` state machine,
`ProfileApi`, `RemoteProfile`; no Minecraft classes), `BackendClient.profile`/`saveProfile`,
`BackendRuntime.profile()`, and the client's `ProfileSetupScreen` plus the Account section of Settings
in `MineLedgerScreen`.

- The profile is loaded once per sign-in and held in memory. **Nothing about it is written to disk**:
  not to `config.json`, `session.json` or the pending-answer files. After a restart it is fetched again.
- The setup window is shown once per sign-in. Choosing Later does not bring it back until the next
  sign-in or restart.
- All requests are asynchronous and applied on the client thread; an answer for a previous account is
  dropped. A 401 renews the token once and repeats the same request.
- A save whose reply was lost can simply be pressed again: the request is a PUT of the same name.
- Text from the server (names, the email, error sentences) is shown as one plain line with Minecraft
  formatting codes and control characters removed.
- Profile code never touches local practice, local progress or local XP.

## 7. Manual test

Prerequisites: `AUTHENTICATION.md` section 4 done, Docker Desktop running.

1. **Apply the migration**, PowerShell in `backend/`: `.\.venv\Scripts\alembic upgrade head`, then
   `.\.venv\Scripts\mineledger check-database` should report `Migrations: 0005 (up to date)` and
   row-level security on all 17 tables. For a hosted database, do this deliberately with the Supabase
   profile selected (`SUPABASE.md`).
2. Start the backend (`uvicorn mineledger_api.main:app --port 8000`) and the game
   (`./gradlew.bat runClient` in `minecraft-mod/`).
3. **New student.** Computer → MineOS → MineLedger → Settings → **Sign In** with an account that has
   never used MineLedger. After the browser step, the Profile Setup window opens with the account's
   name filled in (empty if Auth0 only knows an email address), the verified email, and "Account type:
   Student". Change the name, press **Save Profile**. MineLedger returns; Settings shows
   "Signed in as <your name>" and "Profile: <your name> · <email> (verified)".
4. **It is in PostgreSQL:** `select * from user_profiles;` shows one row for that user.
5. **Restart.** Quit the game, start it, open MineLedger. You are signed in, no setup window appears,
   and Settings shows the same profile. The Progress tab shows the same server XP as before.
6. **Existing student.** Sign in as an account that already has server progress but no profile. The
   setup window appears once; after saving, the Progress tab is unchanged.
7. **Later.** With a fresh account, press **Later**. Assignments work. Settings shows "Profile: not set
   up yet" and **Set Up Profile**. The window returns after the next sign-in.
8. **Invalid names.** Try a blank name (Save is disabled), then `---`: the server's sentence appears in
   the window and nothing is saved.
9. **Teacher.** `mineledger grant-teacher <id>` for an account, sign in as it: the window says
   "Account type: Teacher (approved by a MineLedger administrator)" and saving keeps the role.
   Type "teacher" as a student's display name: the role stays Student.
10. **Server stopped.** Stop uvicorn, reopen MineLedger: Automatic mode falls back to offline practice,
    no setup window appears, and practice works. With the window already open when the server stops,
    Save is disabled or reports the failure, and Later/Cancel leaves normally.
11. **Old sign-in without the email scope.** A sign-in remembered from before this milestone has no
    `email` scope, so no email is shown until you Sign Out and Sign In again. The name still works.

Without Auth0: `python -m tests.dev_idp alex` now also answers UserInfo (name "Alex",
`alex@example.test`, verified), so the two routes can be tried from Swagger with its token.

Automated: `python -m pytest tests/test_profiles.py` and, in `minecraft-mod/`,
`./gradlew.bat test --tests "*Profile*"`.

## 8. Privacy

- **What is stored:** a display name the person chose, and at most one email address that the sign-in
  service reports as verified. No real-name requirement, no date of birth, no Minecraft username or
  UUID, no avatar, no provider subject copy, no token.
- **Email is optional.** A student whose account has no verified email onboards the same way.
- **The email is collected by signing in, not by typing.** It is stored on the first save. If a
  deployment should not hold student emails at all, do not grant the `email` scope to the game's
  client in the provider, or strip the claim there; the backend then never receives one.
- **Nothing identity-related is added to local files.** (The ID-token name that `session.json` already
  held for the Settings line is unchanged; see `AUTHENTICATION.md`, section 6.)
- **Display names are user-chosen text** and should be treated as such when shown to others: the game
  renders them as plain text, and a future web portal must escape them.
- **No one else can read a profile yet.** There is no endpoint that returns another user's profile.
  The classroom milestone will need one for teachers, and it must filter by enrollment, not by role
  alone.
- **Deleting a user row deletes its profile** (`ON DELETE CASCADE`). There is still no self-service
  account deletion; an operator does it in the database.
- Row-level security keeps the table unreadable through Supabase's Data API (`SUPABASE.md`).

## 9. Limitations

- **Not exercised against live Auth0 or in the running game by the author of this milestone.** The
  UserInfo lookup is covered by tests against a stand-in provider that validates the token and serves
  the standard document; the screen compiles and its state machine is tested, but the window itself
  was not clicked through. Section 7 is the checklist for that.
- **Auth0 must let the access token reach UserInfo.** With an API audience and the `openid` scope it
  does by default. If UserInfo answers 401, the profile works without suggestions or email.
- **Setup can be skipped.** "Later" is allowed so a server problem can never trap a player.
  Requiring a profile before graded work would be a server-side rule to add deliberately.
- **Last write wins** when two devices rename at once. There is no version check.
- **Display names are not unique** and are not checked for impersonation or profanity.
- **A profile shown in the game is as fresh as the last sign-in**; a rename on another computer
  appears after the next sign-in or restart.

## 10. Future classroom integration

The schema is ready for, and deliberately does not yet contain:

- `schools`, `classrooms` and `enrollments`, each referencing `users.id`. A teacher's roster query
  joins `enrollments` to `user_profiles` for names; students without a profile fall back to a
  placeholder.
- A teacher-approval request flow. Today approval is the operator CLI only; a request table reviewed
  by an administrator can be added without changing roles or profiles.
- Per-classroom display rules (for example, a teacher-assigned roster name) as columns on
  `enrollments`, leaving the profile as the person's own choice.
- Looking a student up by verified email, which is why that column is indexed.
