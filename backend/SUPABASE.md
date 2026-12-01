# Supabase as hosted PostgreSQL (Milestone 13E)

MineLedger can keep its data in a Supabase project instead of the local Docker database. Supabase is
used **strictly as managed PostgreSQL**:

- Sign-in stays with Auth0. Supabase Auth is not used and there is no second login.
- All logic and authorization stay in FastAPI. Nothing talks to the database except the backend.
- Supabase's generated REST and GraphQL "Data API" is not used, and the tables are closed to it.
- The Minecraft mod never receives a database address or credential. It only knows the API's URL.

Local Docker PostgreSQL remains the default and is unaffected.

## 1. What is the same and what changed

Grading, credits, XP and idempotency behave identically on Supabase, because they rest only on
standard PostgreSQL: one transaction per submission, `SELECT ... FOR UPDATE` on the student's row,
primary keys, unique and check constraints, and the default READ COMMITTED isolation. There are no
extensions and no Docker-specific settings. IDs are generated in Python. The local server is
PostgreSQL 17; Supabase projects run 15 or 17, and nothing here needs more than 15.

What this milestone added:

| Change | Why |
| --- | --- |
| Migration `0004`: row-level security on every table, no policies | The Data API's roles can read and write nothing, whatever the dashboard setting |
| TLS rule: a database on another machine must be verified with a CA certificate | A password is never sent to an unverified server |
| Connection timeout, small pool, recycling, transaction-pooler mode | Hosted connections are slower, limited and dropped when idle |
| `MINELEDGER_PROFILE` and `backend/.env.<profile>` | Switch databases without editing the local setup |
| `mineledger check-database` | A read-only report on whichever database the settings point at |
| Database failures answer 503 with no details | A lost connection reveals nothing and tells the client to retry |
| `docker/supabase/app_role.sql` | An optional least-privilege role for the running API |

## 2. Settings

| Variable | Default | Meaning |
| --- | --- | --- |
| `MINELEDGER_DATABASE_URL` | local Docker | The connection string. `postgresql://` and `postgres://` are accepted as the dashboard gives them |
| `MINELEDGER_DATABASE_SSL_ROOT_CERT` | none | The provider's CA certificate file. Turns on `verify-full`. **Required for any database not on this computer.** A relative path is relative to `backend/` |
| `MINELEDGER_DB_POOLER` | `session` | `session` for local, a direct connection or a session-mode pooler. `transaction` for a transaction-mode pooler (Supabase port 6543) |
| `MINELEDGER_DB_CONNECT_TIMEOUT` | `10` | Seconds to wait for a connection |
| `MINELEDGER_DB_POOL_SIZE` | `5` | Connections kept open per process; up to twice this under load |
| `MINELEDGER_PROFILE` | none | `supabase` also loads `backend/.env.supabase` on top of `backend/.env`. Put it in `backend/.env` to make it permanent; `local` (as an environment variable) switches one terminal back to local Docker |

Real environment variables override both files. A profile whose file is missing is an error, never a
silent fall back to the local database. Every command prints which database it is using (host, name
and user, never the password).

The test suite ignores all of this: it removes these variables, reads no `.env` file, and refuses to
run against a database that is not local or whose name does not end in `_test`.

### Which Supabase connection to use

| Connection | Address | Use it when | `MINELEDGER_DB_POOLER` |
| --- | --- | --- | --- |
| Session pooler | `...pooler.supabase.com:5432` | **Default choice.** Works over IPv4, so it works from a home network and from Railway or Render | `session` |
| Direct | `db.<project>.supabase.co:5432` | Your network has IPv6, or you bought the IPv4 add-on | `session` |
| Transaction pooler | `...pooler.supabase.com:6543` | Many short-lived processes (serverless). Not needed for one FastAPI server | `transaction` |

All three work for the API, Alembic and the importer. The row lock and the importer's advisory lock
are both scoped to a transaction, so they are correct in every mode.

## 3. Set up a Supabase project

Dashboard labels move; the settings are what matter. **Never paste the database password into a chat,
a commit, or any tracked file.** It goes into `backend/.env.supabase` only, which Git ignores.

**1. Create the project** at supabase.com: New project, choose a region near your students, and let
the dashboard generate a strong database password. Store it in a password manager.

**2. Turn the Data API off.** Project Settings → **Data API** (older dashboards: API). Switch off
**Enable Data API**. If your dashboard has no such switch, remove `public` from **Exposed schemas**
so the list is empty. Migration `0004` protects the tables either way; this removes the door as well.

**3. Enforce TLS.** Project Settings → Database → **SSL Configuration**: turn on
**Enforce SSL on incoming connections**, and **download the certificate**. Save it as
`backend\certs\supabase-ca.crt` (the `certs` folder is git-ignored).

**4. Copy the connection string.** Press **Connect** at the top of the dashboard and copy the
**Session pooler** string. It looks like
`postgresql://postgres.<project>:[YOUR-PASSWORD]@aws-0-<region>.pooler.supabase.com:5432/postgres`.

**5. Create `backend\.env.supabase`** in an editor (`notepad .env.supabase` from `backend\`):

```
MINELEDGER_DATABASE_URL=postgresql://postgres.<project>:<password>@aws-0-<region>.pooler.supabase.com:5432/postgres
MINELEDGER_DATABASE_SSL_ROOT_CERT=certs/supabase-ca.crt
```

If the password contains characters such as `@ : / ? # %`, URL-encode them (`@` becomes `%40`), or
generate a password without them.

**6. Check the connection.** PowerShell, in `backend\`:

```powershell
$env:MINELEDGER_PROFILE = 'supabase'
.\.venv\Scripts\mineledger check-database
```

On a new project this must print your Supabase host, "TLS: encrypted, server certificate and host
name verified", and one problem: no migrations have been applied. Nothing has been changed yet.

**7. Create the schema and import the curriculum.** These two commands write to the hosted database:

```powershell
.\.venv\Scripts\alembic upgrade head
.\.venv\Scripts\mineledger import-curriculum --dry-run
.\.venv\Scripts\mineledger import-curriculum
```

**8. Verify.**

```powershell
.\.venv\Scripts\mineledger check-database
```

Expect migrations `0005 (up to date)`, row-level security on all 17 tables, "role anon can read no
rows of the private tables" (and the same for `authenticated`), 1 course and 9 questions, and
`OK: nothing needs attention.` The command acts as each Data API role and really tries to read the
answer keys, users, attempts, credits and completions; exit code 5 means something is exposed.

**9. Run FastAPI against Supabase** in the same terminal, then use the game as usual:

```powershell
.\.venv\Scripts\uvicorn mineledger_api.main:app --port 8000
```

Sign in from the game, answer a question, and run `check-database` again from a second terminal with
the profile set: the user and attempt counts go up. A restart of uvicorn or of the game shows the same
progress.

**10. Choosing a default.** The profile lasts for that terminal only. To make Supabase the default for
every command, add this line to `backend\.env`:

```
MINELEDGER_PROFILE=supabase
```

Then `uvicorn`, `alembic` and `mineledger` all use Supabase without any `$env:` line, and the server's
first log line says so. For one terminal on local Docker instead:

```powershell
$env:MINELEDGER_PROFILE = 'local'
```

Accounts are per database. The same Auth0 login is a new MineLedger user (a new internal ID, starting
from zero) in Supabase unless you transfer your local rows (section 6).

## 4. Security checklist

- [ ] Data API switched off (or no exposed schemas).
- [ ] `check-database` reports row-level security on every table and that `anon` and `authenticated`
      read no rows.
- [ ] "Enforce SSL on incoming connections" is on, and `MINELEDGER_DATABASE_SSL_ROOT_CERT` is set.
- [ ] The database password exists only in `backend/.env.supabase` and your password manager.
      `git status` never lists `.env.supabase` or `certs/`.
- [ ] Supabase's `anon` and `service_role` API keys are not used anywhere in this project. Do not put
      them in the mod, the backend or a future web app.
- [ ] Network restrictions (Project Settings → Database) limit who can connect, once the API has a
      fixed address.
- [ ] No policies exist except, optionally, the application role's (section 5).
- [ ] Supabase Auth is left unused. Auth0 remains the only login.

What row-level security does here: with it enabled and no policies, a role that does not own a table
sees zero rows and can insert none. The backend connects as the owner, which is exempt, so it is
unaffected. A new table must enable it in its own migration; a test fails if one does not.

Authorization is unchanged and stays in FastAPI: who a request belongs to comes from the verified
Auth0 token, roles come from the `users` table, and no endpoint takes a user ID.

## 5. Optional: a least-privilege role for the API

By default the API connects as the table owner. To limit what a compromised API could do, run
`docker/supabase/app_role.sql` once in the Supabase SQL editor, after `alembic upgrade head`. It
creates `mineledger_app`, which can read the curriculum, create and lock user rows, and append
attempts, credits and completions. It cannot delete or rewrite progress, change the curriculum, or
alter any table. Then set its password yourself in the SQL editor:

```sql
ALTER ROLE mineledger_app PASSWORD '<a new strong password>';
```

Use that role's connection string for the running API only. Keep running `alembic`,
`import-curriculum` and the user commands (`grant-teacher` and so on) as the owner. The script and
these limits are tested locally; they have not been run on a Supabase project yet.

## 6. Optional: copy existing local users and progress

Nothing is copied automatically. This procedure only reads from the local database and only inserts
rows that the target does not already have; it never updates or deletes. Do it after section 3,
because progress rows refer to curriculum rows.

```powershell
# 1. Export users and progress from the local database as INSERTs that skip existing rows.
docker exec mineledger-postgres pg_dump -U mineledger -d mineledger --data-only --column-inserts --on-conflict-do-nothing --table=users --table=question_attempts --table=question_credits --table=concept_completions --file=/tmp/mineledger_progress.sql

# 2. Give the container the CA certificate, and read the target address without printing it.
docker cp .\certs\supabase-ca.crt mineledger-postgres:/tmp/supabase-ca.crt
$target = (Select-String -Path .env.supabase -Pattern '^MINELEDGER_DATABASE_URL=(.*)$').Matches[0].Groups[1].Value

# 3. Load it in one transaction: all of it or none of it.
docker exec -e "TARGET_URL=$target" -e PGSSLMODE=verify-full -e PGSSLROOTCERT=/tmp/supabase-ca.crt mineledger-postgres sh -c 'psql "$TARGET_URL" --single-transaction -v ON_ERROR_STOP=1 -q -f /tmp/mineledger_progress.sql'

# 4. Clean up, then compare.
docker exec mineledger-postgres rm /tmp/mineledger_progress.sql /tmp/supabase-ca.crt
Remove-Variable target
.\.venv\Scripts\mineledger check-database                                     # local counts
$env:MINELEDGER_PROFILE = 'supabase'; .\.venv\Scripts\mineledger check-database   # the same counts
```

Steps 1 and 3 were rehearsed between two local databases: 5 users, 16 attempts, 4 credits and 2
completions arrived intact, and running step 3 a second time added nothing. The Supabase leg has not
been run. Internal user IDs are preserved, so a student keeps the same account ID and progress.

The local database is left exactly as it was. If someone has already signed in to the Supabase
database with the same Auth0 account, that account already exists there under a different internal
ID; the copied row is then skipped, and so is its progress. Do the transfer before anyone signs in.

## 7. Backups and recovery

- **What is irreplaceable:** `users`, `question_attempts`, `question_credits` and
  `concept_completions`. The curriculum can always be re-imported from the JSON file.
- **Supabase's own backups depend on the plan.** Check what your plan includes before relying on it;
  free projects are also paused after a period of inactivity. Point-in-time recovery is a paid add-on.
- **Your own backup**, whatever the plan, is the export in section 6 pointed the other way: `pg_dump`
  with `--data-only` of those four tables from Supabase. Keep the file somewhere private; it contains
  identity-provider subject IDs and every student's answers.
- **Recovery** into a new database: `alembic upgrade head`, `mineledger import-curriculum`, then load
  the dump as in section 6, step 3.
- **Migrations are not reversible for data.** `alembic downgrade` past `0003` drops the progress
  tables. Never run a downgrade against a hosted database without a fresh backup.
- **A re-import of changed curriculum** is refused if it would remove content that progress refers to.

## 8. Deploying FastAPI later (Railway or Render)

Not done in this milestone. When it is:

- Set these as the platform's secret environment variables, not in the repository:
  `MINELEDGER_ENV=production`, `MINELEDGER_DATABASE_URL` (the session pooler string),
  `MINELEDGER_DATABASE_SSL_ROOT_CERT`, and the three `MINELEDGER_AUTH_*` values.
- The CA certificate must exist as a file in the deployed service: a secret file on Render, or a file
  added at build time. It is not a secret, but it must be the right one.
- Production mode refuses to start without verified TLS to the database, a non-default database
  password, and Auth0 configured over https. It also turns the public stateless grader off.
- Run `alembic upgrade head` as a release step before the new version starts, as the owner role.
- Use the session pooler: both platforms connect over IPv4. Keep `MINELEDGER_DB_POOL_SIZE` times the
  number of server processes well under the project's connection limit.
- Put the service behind the platform's HTTPS, and restrict the database's allowed networks to it if
  the platform gives you fixed outbound addresses.
- The mod's `backend_url` then becomes the service's `https://` address. Sign-in already requires that.

## 9. Limitations

- **Nothing here has connected to Supabase yet.** Everything was built and tested against local
  PostgreSQL, including the settings a pooler needs and stand-ins for the Data API roles. Section 3,
  steps 6 to 9, are the real verification.
- **The CA certificate and the pooler host name are assumed to verify with `verify-full`.** If
  `check-database` reports a certificate error with the pooler address, try the direct connection
  string; the error is a refusal to connect, never a silent downgrade.
- **The API connects as the table owner unless section 5 is applied.**
- **Row-level security does not protect against the owner's own credentials.** Whoever has the
  database password has everything.
- **There is no statement or lock timeout** beyond PostgreSQL's defaults.
- **Latency:** each submission is several round trips to the database. With the database in another
  region than the API, responses are slower; the game already waits quietly for up to a second.
