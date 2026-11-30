# Online assignments: server-graded questions and official progress

A signed-in student can work through an assignment online. The MineLedger server grades every answer
and owns mastery, completion and XP; the game sends what was chosen and shows what the server says.
Offline practice is unchanged and completely separate.

## How to reach it in the game

MineLedger → **Courses** (while the title bar says Online) → course → unit → assignment →
**Start or Continue Assignment**. The button needs a signed-in **student** account (Settings → Sign In).
The window is the same compact assignment window as offline practice, labelled Online, with
"server progress" on the concept bars and "server XP" in the footer.

- A completed assignment opens on its summary, which offers **Recharge Practice**.
- The **Progress** tab shows "Server progress (official)" above "Offline practice progress (this
  computer only)". The two are never added together.

## Who decides what

| | Decided by |
| --- | --- |
| Whether an answer is correct, and the explanation | Server |
| Credits, concept completion, XP, total XP | Server |
| Whether a concept is locked, or Recharge is unlocked | Server |
| Which eligible question to show next | Client, from the credited and attempted question IDs the server reports |

The client sends a question ID, an option ID and an idempotency key. It has no answer keys: the server
does not send them, and the client's types have no field for one. The local progression service, local
grader and local save file are never used for online work, and a test fails if the online code so much
as names them.

## Code

| Piece | Where |
| --- | --- |
| State machine: load, select, submit, feedback, next question, retry | `src/main/java/com/mineledger/backend/online/OnlineAssignmentSession.java` |
| Unresolved answer and its file | `online/PendingSubmission.java` |
| Token with one renewal on 401 | `online/Authorized.java`, `online/TokenSource.java` (implemented over `SignInManager` in `BackendRuntime`) |
| Server response types | `online/RemoteProgress.java`; parsing in `BackendJson.progressSummary` / `submissionResult` |
| Authenticated GET and POST | `BackendClient.progress` / `submit` |
| Progress tab's server block | `online/ServerProgressView.java` |
| Window | `src/client/.../screen/OnlineAssignmentScreen.java`, sharing `ConceptProgressStripWidget`, `AssignmentTextPanel` and `AnswerOptionButton` with the offline window |

Nothing in `online/` uses Minecraft classes. Requests never run on the render thread; results are
applied on the client thread, and a result for a closed screen or a superseded request is dropped.

## Submitting an answer

1. **Submit** creates a pending answer with a fresh UUID idempotency key and writes it to
   `<game dir>/mineledger/pending/<account id>.json` before anything is sent. The file holds the
   assignment, question, option, mode, key and curriculum revision. It never holds a token.
2. The answer is locked: it cannot be changed and nothing else can be submitted until the server has
   given a definite answer.
3. The request carries the access token, the key, and the revision the questions were loaded from.

| What comes back | What happens |
| --- | --- |
| A result | The verdict and explanation are shown, the bars and XP are replaced with the server's, the pending file is deleted |
| 401 | The token is renewed once and the same request is sent again with the same key. If that also fails: "Sign-in needed", answer kept |
| 403 | The account is refused (disabled, or not a student). The answer is dropped; the assignment stops |
| 404, 409, 422 | A definite refusal: concept locked, assignment unavailable, Recharge not unlocked, or content changed. The answer is dropped, progress is reloaded, and the server's reason is shown |
| Timeout, no connection, 5xx, unreadable reply | **Outcome unknown.** The answer may or may not have been recorded. It stays pending and locked |

**Outcome unknown is never treated as failure.** Retry sends the identical request with the identical
key, so the server either records it now or returns the result it already recorded. The key is created
once per attempt and is never regenerated for a retry.

The pending answer survives leaving the window, signing out and restarting the game. Whenever any
assignment is opened, a pending answer for that account is settled first. If the connection is lost,
the window offers **Retry Connection**; when the server is back the pending answer is checked
automatically. An official question is never handed to offline grading.

## Recharge online

Offered only when the server reports the assignment completed. Answers go to the
`recharge-submissions` endpoint, are graded and explained, and never earn a credit or XP. Missed
questions come back at the end, as in offline Recharge. Offline Recharge is unchanged.

## Offline behaviour

Unchanged. Automatic fallback, Online Required and Offline Practice behave as documented in
`BACKEND_MODE.md`. Offline answers are graded locally and earn local XP, which is labelled as such and
is never sent to the server or shown as server XP. Nothing is synchronised in either direction.

## Tests

- `OnlineAssignmentSessionTest`: the whole flow against a stand-in that follows the server's rules,
  including lost replies, retries, restarts, refusals, two students and Recharge.
- `OnlineProgressJsonTest`: parses the real server's bodies from `../shared/fixtures/api_progress`,
  which `backend/tests/test_progress_contract.py` keeps true.
- `ProgressClientTest`: the real HTTP client's requests, headers and failure kinds.
- `LiveServerSessionTest`: the real client against a real running server. Skipped unless
  `MINELEDGER_LIVE_URL` and `MINELEDGER_LIVE_TOKEN` are set.

## Manual verification (Windows PowerShell)

The account must be a **student**. If you granted your test account the teacher role earlier, run
`.\.venv\Scripts\mineledger revoke-teacher <account id>` in `backend/` first.

**1. Start PostgreSQL** (Docker Desktop running), in `backend/`:

```powershell
docker compose up -d --wait
.\.venv\Scripts\alembic upgrade head
.\.venv\Scripts\mineledger import-curriculum
```

**2. Start FastAPI**, same folder. The Auth0 values come from `backend/.env`:

```powershell
.\.venv\Scripts\uvicorn mineledger_api.main:app --port 8000
```

Check `http://127.0.0.1:8000/api/v1/auth/config` shows `"enabled": true`.

**3. Identity provider.** Auth0 is hosted; there is nothing to start. A leftover
`python -m tests.dev_idp` terminal is not needed and can be closed.

**4. Run the game**, in `minecraft-mod/`:

```powershell
$env:JAVA_HOME = 'C:/Program Files/Java/jdk-25.0.5.0.3'
./gradlew.bat runClient
```

**5. Sign in.** Right-click a MineLedger Computer → MineLedger → Settings → Sign In, and log in in the
browser. Settings must show "Role: Student".

**6. Submit questions.** Courses → Accounting 101 → Unit 2 → Assignment 2.1 → Start or Continue
Assignment. Correct answers for a full run:

| Question about | Correct answer |
| --- | --- |
| Shovels on credit | Debit Inventory 60; Credit Accounts Payable 60 |
| Books with a trade discount | Debit Inventory 80; Credit Accounts Payable 80 |
| Lanterns with delivery | Debit Inventory 86; Credit Accounts Payable 86 |
| Paying the shovel supplier | Debit Accounts Payable 60; Credit Cash 60 |
| Partial payment for books | Debit Accounts Payable 30; Credit Cash 30 |
| Paying two invoices | Debit Accounts Payable 36; Credit Cash 36 |

Expect: a wrong answer shows the explanation and 0/2; the first correct answer shows 1/2; the second
shows "Concept Completed! +20 server XP" and the footer reads 20 server XP; the second concept then
unlocks; after two more correct answers the summary reads 40 server XP.

**7. Check server progress.** In the game: the Progress tab. In PostgreSQL:

```powershell
docker exec mineledger-postgres psql -U mineledger -d mineledger -c "select u.subject, a.mode, a.question_id, a.status, a.credit_earned, a.xp_awarded from question_attempts a join users u on u.id = a.user_id order by a.created_at desc limit 10;"
docker exec mineledger-postgres psql -U mineledger -d mineledger -c "select u.subject, u.role, coalesce(sum(c.xp_awarded), 0) as server_xp, count(c.concept_id) as concepts_completed from users u left join concept_completions c on c.user_id = u.id group by u.subject, u.role;"
```

**8. Restart Minecraft.** Quit, `./gradlew.bat runClient` again, open the assignment: the same bars
and the same server XP, with no new rows in `question_attempts`.

**9. Backend shutdown and recovery.** Open a question and select an answer. Stop uvicorn (Ctrl+C).
Press Submit Answer: the window shows "Outcome unknown" and Retry Connection, and the answer is
locked. Optionally quit and restart the game here. Start uvicorn again, open the assignment (or press
Retry Connection): the verdict appears. Run the first query from step 7: that question has exactly
one new row.

**10. Recharge.** *Online:* on the completed assignment's summary press Recharge Practice and answer
a few. The first query shows `mode = recharge` rows with `credit_earned = f` and `xp_awarded = 0`, and
the second query's `server_xp` is unchanged. *Offline:* Settings → Offline Practice, complete
Assignment 2.1 locally if you have not, then Recharge Practice: it is graded locally, the footer reads
"Practice · +0 XP", and no new rows appear in PostgreSQL.

## Limitations

- **Not yet clicked through in the running game.** The session logic is covered by tests, and the real
  client has completed Assignment 2.1 against a real FastAPI server and PostgreSQL
  (`LiveServerSessionTest`), but nobody has operated the new window. Section "Manual verification" is
  that check.
- **A pending answer is settled when an assignment is opened**, not in the background. Until then the
  server may hold an attempt the game has not shown yet. The Progress tab always shows the server's truth.
- **If the curriculum is re-imported while a question is on screen**, the answer is refused and the
  student must go back and open the assignment again to load the new content.
- **One device at a time is assumed for display.** Progress made on another computer appears the next
  time the assignment is opened or an answer is submitted; the server stays correct regardless.
- **Lessons shown online come from the server**; the offline lesson is not used.
- **The public stateless grader still reveals answers in development mode** (see
  `../backend/AUTHENTICATION.md`, "Deployment modes"). It is off in production mode.
- Multiple choice only. No teacher view. No migration or sync of local progress.
