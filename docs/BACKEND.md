# Backend Handover

Everything you need to take over the Spring Boot API. Assumes you know Java but nothing about this project.

**Looking for the endpoints themselves** — request bodies, responses, error codes? That's
[`API.md`](API.md). This document is about how the backend is built and how to work on it.

---

## 1. What the backend actually is

It is a **REST API in front of Supabase**. The browser calls the CloudFront distribution; its
`/api/*` behavior forwards those requests to this service on EC2. The backend calls Supabase
PostgREST using a server-only API key.

There is **no JPA, no Hibernate, no `@Entity` classes, no repositories, no SQL in Java**. Instead:

```
Browser --HTTPS--> CloudFront --/api/*--> Spring Boot (EC2) --HTTPS--> Supabase PostgREST --> PostgreSQL
                                        :8080 /api/...       /rest/v1/<table>?<filters>
```

Every controller builds a **PostgREST query string** (e.g. `events?id=eq.5&select=*`), hands it to
`SupabaseClient`, and returns the raw JSON string it gets back. Data is passed around as Jackson
`JsonNode`, not as typed model objects.

**Why it matters:** if you want to change what data comes back, you edit a *query string*, not a
SQL file or an entity class. PostgREST syntax is documented at <https://postgrest.org/en/stable/references/api/tables_views.html>.

The backend's real jobs are the things Supabase can't do for us:

1. **Sessions / login** — cookie-based auth (`session_id`).
2. **Authorization** — who may read/write/delete what.
3. **Input whitelisting** — never forward raw client JSON to the database.
4. **Honest error reporting** — especially telling the client when a delete was *refused*.
5. **Email** — confirmation emails when a reservation is booked, changed or cancelled (R7), and
   a reminder before it starts (R8). See [Email notifications](#email-notifications-r7-and-r8).

---

## 2. Running it locally

For a one-command local run of the frontend and backend with the same-origin API proxy, use
[`LOCAL_TESTING.md`](LOCAL_TESTING.md). The manual backend-only steps below are useful for direct API
work, but they do not start the frontend proxy.

```bash
cd backend

export SUPABASE_URL="https://xxxx.supabase.co"
export SUPABASE_API_KEY="<server-only sb_secret key>"
export APP_CORS_ALLOWED_ORIGIN_PATTERNS="http://localhost:5500"
export AUTH_COOKIE_SECURE=false        # required for plain http on localhost

mvn spring-boot:run
```

Check it is alive:

```bash
curl http://localhost:8080/api/health     # → {"status":"ok"}
```

Requirements: Java 17+ and Maven. Run the automated checks with `mvn clean verify`, then build
the jar at `target/*.jar`.
There is also a multi-stage `backend/Dockerfile` (builds with Maven, runs on a JRE image as a
non-root `appuser`).

### Environment variables

Defined in `src/main/resources/application.properties`.

| Variable | Required | Default | Notes |
|---|:--:|---|---|
| `SUPABASE_URL` | ✅ | — | Supabase project URL |
| `SUPABASE_API_KEY` | ✅ | None | The current EC2 configuration uses an `sb_secret` key. It is server-only and bypasses RLS, so every API authorization check must be enforced by the backend. New `sb_*` keys are sent in the `apikey` header only. |
| `APP_CORS_ALLOWED_ORIGIN_PATTERNS` | ✅ | None | Comma-separated frontend origins. **No default on purpose:** the app refuses to start if unset, so a misconfigured deploy can never silently allow all origins with credentials |
| `SERVER_PORT` | | `8080` | |
| `AUTH_COOKIE_SECURE` | | `true` | `false` only for local http |
| `AUTH_COOKIE_SAME_SITE` | | `Lax` | `Lax` works for the current CloudFront same-origin `/api/*` route. `None` requires `AUTH_COOKIE_SECURE=true` for direct cross-site API requests. |
| `AUTH_SESSION_HOURS` | | `8` | Session lifetime |
| `MAIL_ENABLED` | | `false` | Master switch for email. Unless it is `true`, every email is only written to the log. See [Email notifications](#email-notifications-r7-and-r8) |
| `MAIL_FROM` | | empty | Sender, either `addr@example.com` or `BT-216 Events <addr@example.com>`. Nothing is sent while it is empty or not a valid address |
| `MAIL_HOST` | | empty | SMTP server. Nothing is sent while it is empty |
| `MAIL_PORT` | | `587` | STARTTLS is switched on, and required, in `application.properties` itself |
| `MAIL_SMTP_AUTH` | | `true` | SMTP login. Set to `false` only for a local mail catcher that takes no login; that also stops requiring STARTTLS |
| `MAIL_USERNAME` / `MAIL_PASSWORD` | | empty | SMTP login. The password is a secret, treat it like the Supabase key |
| `APP_FRONTEND_BASE_URL` | | empty | Public site address used for email buttons, e.g. `https://<cloudfront-domain>`. Without it the "View reservation" and "View calendar" buttons are left out |
| `MAIL_REMINDER_HOURS_BEFORE` | | `24` | Whole hours before the start that the reminder goes out |
| `MAIL_REMINDER_LOOKBACK_MINUTES` | | `60` | How late a missed reminder may still go out. Keep it above the check interval |
| `MAIL_REMINDER_CHECK_INTERVAL_MINUTES` | | `5` | How often the reminder job looks for reservations that are due |

### EC2 environment file

The production EC2 environment file is `/etc/reservation-backend.env`. Keep it on the server;
do not add it to the repository or container image. To check which environment file the systemd
service loads without printing its values, run:

```bash
sudo systemctl show reservation-backend -p FragmentPath -p DropInPaths -p EnvironmentFiles
```

The service unit must reference the file with `EnvironmentFile=/etc/reservation-backend.env` for
systemd to load it.

Error detail is suppressed globally (`server.error.include-message=never`, no stack traces) so
Supabase URLs and internals never leak to a browser.

---

## 3. File map

```
backend/src/main/java/com/reservation/
├── RoomReservationApplication.java     main() — nothing else in it
├── config/
│   ├── SupabaseClient.java             ★ the only thing that talks to the database
│   ├── AuthInterceptor.java            ★ the entire authorization policy
│   ├── CorsConfig.java                 CORS rules + registers the interceptor
│   ├── PasswordEncoderConfig.java      one shared BCrypt bean
│   ├── AsyncConfig.java                turns on @Async and @Scheduled; the mail thread pool
│   └── GlobalExceptionHandler.java     turns any uncaught exception into a safe JSON error
├── services/
│   ├── AuthService.java                find user by email/id, check password, strip password_hash
│   ├── SessionService.java             create / read / invalidate sessions, build the cookie
│   ├── ReservationEmailNotifier.java   who gets which reservation email, and what it says (R7, R8)
│   ├── ReservationReminderJob.java     scheduled job: reminder emails before reservations (R8)
│   ├── EmailLayout.java                the one email design, rendered as HTML and plain text
│   ├── EmailLinks.java                 links for email buttons (site, calendar, Google Calendar)
│   ├── EmailMessage.java               record: to, subject, text body, HTML body
│   └── EmailService.java               sends over SMTP, or only logs when mail is off
└── controller/
    ├── AuthController.java             /api/login, /api/logout, /api/session
    ├── HealthController.java           /api/health
    ├── ReservationController.java      ★ /api/events — the biggest and most important file
    ├── ReservationDraftController.java /api/reservation-drafts — autosaved form drafts
    ├── AttendeeController.java         /api/attendees — event check-ins
    ├── EventTypeController.java        /api/event-types
    ├── UserController.java             /api/users
    ├── UserRoleController.java         /api/roles
    └── DeleteOutcome.java              shared helper for DELETE responses (not a controller)
```

Start reading in this order: `SupabaseClient` → `AuthInterceptor` → `ReservationController`.
After those three, the rest is repetition of the same patterns.

---

## 4. The pieces, one by one

### `SupabaseClient` — the database layer

Wraps a plain JDK `HttpClient`. Four methods: `get`, `post`, `patch`, `delete`. Each sends the
`apikey` header to `${supabase.url}/rest/v1/<endpoint>`. New `sb_*` keys are not JWTs and are never
sent in `Authorization: Bearer`; legacy JWT keys are still sent in both headers for compatibility.

- 5-second connect timeout, 10-second per-request read timeout, so a hung Supabase call can't pin a
  servlet thread forever.
- `post`/`patch` send `Prefer: return=representation`, which makes PostgREST echo back the row it
  wrote — that's how controllers return the created/updated object.
- Writes come in two flavours: `post()` returns just the body `String`; `postResponse()` returns a
  `SupabaseResponse(statusCode, body)` record so the caller can see the status. Same for `patch`.
- `delete()` **only** returns the record — deletes must always be inspected (see below).

`SupabaseResponse` has three helpers:
- `isSuccessful()` — 2xx.
- `isForeignKeyViolation()` — parses the JSON body looking for Postgres SQLSTATE `23503`, i.e.
  "another table still references this row."
- `isUniqueViolation()` — the same check for SQLSTATE `23505`, i.e. "an insert hit a primary key or
  unique index that already exists" (PostgREST answers `409`). The reminder job reads it as "this
  reminder was already sent".

### `AuthInterceptor`: request authorization

Registered in `CorsConfig` against `/api/**`. It runs before every controller and does three things:

1. **Lets some requests through without a session** (`isPublicEndpoint`):
   - `/api/login`, `/api/logout`, `/api/session`, `/api/health`
   - **any `GET`** on `/api/events`, `/api/event-types`, `/api/roles`
   - `POST /api/attendees` (public check-in — anyone attending an event can sign in without an account)
   - all `OPTIONS` requests (CORS preflight)
2. For event reads, resolves a presented session so the controller can decide whether to show
   private details. Without a `faculty` or `admin` role, private events are masked server-side.
3. Other protected requests resolve the session cookie; **401** if there is no active session. The
   user is stored as request attribute `currentUser` for ownership checks.
4. Applies role rules; **403** if they fail:
   - everything under `/api/users` is admin-only, **including GET**
   - non-GET on `/api/roles` and `/api/event-types` is admin-only
   - attendee reads, updates, and deletes require faculty or admin
   - state-changing requests with an unapproved `Origin` or `Sec-Fetch-Site: cross-site` are rejected

Creating, editing, and deleting reservations requires a valid session and controller-level
ownership checks. Public event reads retain only the event ID, start time, end time, public flag,
and generic title for private events. The schedule interval remains visible so the calendar can
show the room is occupied.

### `AuthService` and `SessionService` — login

`AuthService`:
- `authenticate(email, password)` — looks the user up, verifies with BCrypt, returns a **sanitized**
  copy (`password_hash` removed).
- Disabled accounts cannot log in. Existing sessions stop working on the next authenticated
  request. Email is normalized to lowercase, and passwords over 72 UTF-8 bytes are rejected.
- Password check **fails closed**: if the stored value isn't a `$2a$`/`$2b$`/`$2y$` BCrypt hash it is
  never a match, so a legacy plaintext password can't be used to log in.
- `isFacultyOrAdmin(user)` recognizes the `faculty` and `admin` roles for private event details
  and attendee records. `isAdmin(user)` checks whether the role is `"admin"`, case-insensitive. Role can arrive as `role_name`,
  `role`, or nested `user_roles.name`; `getRoleName` tries all three.

`SessionService`:
- On login, generates 32 random bytes from `SecureRandom`, base64url-encodes them for the cookie,
  stores only their SHA-256 hash in `sessions`, and returns an `HttpOnly` cookie.
- On every authenticated request, `getCurrentUser` reads the cookie, loads the session row, rejects
  it if `invalidated_at` is set or `expires_at` has passed (invalidating it on the way out), then
  updates `last_seen_at` and returns the user.
- Logout sets `invalidated_at` and returns a cookie with `maxAge=0`.

Cookie flags come from config: `HttpOnly` always, `Secure` and `SameSite` from env vars.
The service rejects invalid SameSite values, requires `Secure` for `SameSite=None`, and limits the
configured session duration to 1 through 24 hours.

The database migration deletes existing raw session tokens. Everyone will need to sign in again
after it is applied. Expired sessions still need a scheduled cleanup policy.

### `ReservationController` — `/api/events`

The core file. Two things dominate it: **normalization** and **ownership**.

**Normalization** (`normalizeEventInput`) builds a fresh `ObjectNode` copying only the nine known
columns — nothing a client sends outside that list ever reaches the database. It also accepts
aliases (`user_id` → `host_user_id`, `start` → `start_time`, `end` → `end_time`) and coerces
strings to numbers/booleans. Then `validateEventBody` requires all eight core fields and enforces
the booking window in **`America/Los_Angeles`**:

- end must be after start
- start must be before **5:00 PM**
- end must not be after **5:00 PM**

Timestamps are parsed leniently — ISO instant, then offset date-time, then local date-time.

**Ownership**: For edits and deletes, `canModifyExistingEvent` allows admins to act on any event
and faculty to act only when the event's stored `host_user_id` matches their user ID. Other roles
cannot edit or delete events, even if their ID appears as the host. A faculty owner can update the
event's data, including its `event_type`. The shared event-type catalog remains admin-only.
`canSaveWithRequestedHost` also prevents faculty from assigning an event to another host.

Endpoints:

| Method | Path | Notes |
|---|---|---|
| GET | `/api/events` | Public schedule; private details are masked unless caller is faculty/admin |
| GET | `/api/events/{id}` | Same private-field masking rules |
| GET | `/api/events/by-user/{userId}` | Same private-field masking rules |
| GET | `/api/events/public` | `is_public=true` only |
| POST | `/api/events` | one reservation |
| POST | `/api/events/batch` | array of reservations, one insert |
| POST | `/api/events/recurring` | see below |
| PATCH | `/api/events/{id}` | |
| DELETE | `/api/events/{id}` | see below |

**`POST /api/events/recurring`** is a bandwidth optimisation. Instead of the browser sending 16
nearly identical reservations, it sends one template plus a compact description of the repeats:

```json
{
  "event": { "host_user_id": 3, "title": "Office Hours", "...": "..." },
  "ranges": [
    { "start_time": "...", "end_time": "...", "week_count": 16, "excluded_week_offsets": [5, 11] }
  ]
}
```

The controller expands each range week by week (`baseStart.plusWeeks(n)`), skipping excluded
offsets, validates every occurrence, and inserts them all in a single Supabase POST. Validation
errors name the exact range and week so the user gets a useful message. Excluding *every* week is
rejected.

**Deleting versus cancelling (C1 #71).** `DELETE /api/events/{id}` only removes a reservation that
hasn't started and has no check-ins; anything else returns `409`, for admins too. Check-ins are never
deleted with it. The `attendees.event_id` foreign key has no `ON DELETE` rule, so if someone checks in
between that check and the delete, Postgres refuses the delete and `DeleteOutcome` reports `409`.
`POST /api/events/{id}/cancel` is what the pages call: it deletes a reservation that never happened
(same rules as above) and otherwise sets `cancelled_at`, keeping the reservation and its check-ins on
record while the overlap rule frees its time. A check-in that lands mid-delete makes it cancel
instead. Saving Bookable Dates always cancels, so hosts can see what happened. Once a reservation has
started its times can't be changed, and a cancelled reservation can't be edited at all.

**Emails (R7).** After Supabase confirms a create, batch, recurring, update, delete or cancel, the
controller hands the saved row to `ReservationEmailNotifier`. Every one of those calls goes through
`notifySafely`, which catches any error, so an email problem can never change the response. Batch and
recurring creates share `saveSeries`, which sends one summary per organizer instead of one email per
date. For delete and cancel, the row read before the delete is the only copy left, which is why
`getExistingEvent` also selects `title`, `event_type`, `description`, `department` and `is_public`:
the email needs them to say what was cancelled or what changed. Details in
[Email notifications](#email-notifications-r7-and-r8).

**Check-in (`POST /api/attendees`)** is open from 15 minutes before an event starts until 15 minutes
after it ends, by the server's clock. Each email checks in once per event; a unique index on
`(event_id, lower(email))` catches two submits arriving together.

### `DeleteOutcome` — why deletes are special

Every DELETE endpoint routes through this helper. The reason is a bug class that already bit this
project: PostgREST answers a *refused* delete with a 4xx and a JSON body. If you return `204 No
Content` without looking at that response, you tell the client the row is gone when it is still in
the table — the UI removes it from view and it reappears on the next page load.

```java
if (response.isSuccessful())        return 204 No Content;
if (response.isForeignKeyViolation()) return 409 + a message naming what still references it;
return 502 "The delete could not be completed. Please try again.";
```

Each caller passes its own 409 message ("Reservations are still using this event type…",
"This user still has reservations or sessions on record…"). **If you add a DELETE endpoint, use
this helper.**

### `ReservationDraftController` — `/api/reservation-drafts`

Server-side autosave for half-finished reservation forms, so a user who closes a modal or switches
device doesn't lose their work.

- A draft is `draft_type` (`"create"` or `"edit"`) + an arbitrary JSON `payload`. Edit drafts also
  carry `source_event_id`.
- **Every query is scoped to `user_id = currentUser.id`.** You can never read or write another
  person's draft. Edit drafts additionally check that you own (or are admin of) the source event.
- Saving is an upsert: it looks for an existing non-discarded draft with the same
  (user, type, source event) and PATCHes it, otherwise POSTs a new one. A partial unique index in
  `erd.sql` enforces one active draft per combination.
- Deleting removes the draft row. The endpoint checks the database response and confirms the
  row is absent before returning 204. Existing soft-discarded rows remain until cleaned up.

### `UserController` — `/api/users` (admin only)

- `buildUserPayload` whitelists `email`, `first_name`, `last_name`, `phone`, `role_name`, `enabled`.
- **A client can never set `password_hash` directly.** Only a `password` field is accepted, and it
  is BCrypt-hashed here on the server.
- On create, email and password are required. On update, a blank password means "keep the current
  one" (the frontend simply omits the field).
- New or changed passwords must be 12 to 72 UTF-8 bytes.
- `sanitizeUserResponse` walks the whole response tree and strips `password_hash` before returning,
  belt-and-braces with `AuthService`.
- There is **no hard delete of users from the app** — the UI disables accounts by setting
  `enabled=false`. A `DELETE /api/users/{id}` exists and will return 409 if the account still has
  reservations or sessions.

### `AttendeeController` — `/api/attendees`

Check-ins. `POST` is **public and unauthenticated** because attendees do not have accounts. Reads,
updates, and deletes require a faculty or admin session. Because raw client JSON must never reach
PostgREST on a public endpoint,
`buildAttendeePayload` whitelists `event_id`, `sdccd_id`, `first_name`, `last_name`, `email`, and
lets `check_in_time` fall back to the table default `now()`. `event_id` and `first_name` are
required on create. Text fields are length-limited.

### `EventTypeController` / `UserRoleController`

GET is public and writes are admin-only. Both controllers whitelist request fields before they
reach PostgREST. Role routes use the actual `user_roles.name` primary key.

### `GlobalExceptionHandler`

- `IllegalArgumentException` → **400** with the message (that's how validation failures surface).
- Anything else → **500 `{"error":"Internal server error"}`**, deliberately generic. Never add
  `e.getMessage()` here; it would leak Supabase hosts and transport errors to the browser.

---

## 5. Endpoint map

> Quick orientation only. For request bodies, response shapes, every error message, curl examples
> and per-endpoint caveats, see **[`API.md`](API.md)**.

Auth column: **public** = no login needed; **login** = any authenticated user; **faculty/admin** =
staff role required; **admin** = admin role required. Enforced in `AuthInterceptor`; ownership
checks marked ★ happen inside the controller.

| Method | Path | Auth | Notes |
|---|---|:--:|---|
| GET | `/api/health` | public | liveness probe |
| POST | `/api/login` | public | sets the `session_id` cookie |
| POST | `/api/logout` | public | invalidates the session, clears the cookie |
| GET | `/api/session` | public | 401 when there is no valid session |
| GET | `/api/events` | public | Private details are masked unless caller is faculty/admin |
| GET | `/api/events/{id}` | public | |
| GET | `/api/events/by-user/{userId}` | public | |
| GET | `/api/events/public` | public | `is_public=true` only; currently unused |
| POST | `/api/events` | login ★ | |
| POST | `/api/events/batch` | login ★ | array body |
| POST | `/api/events/recurring` | login ★ | template + week ranges |
| PATCH | `/api/events/{id}` | faculty owner/admin ★ | |
| DELETE | `/api/events/{id}` | faculty owner/admin ★ | deletes the event's attendees first |
| GET | `/api/reservation-drafts` | login | always scoped to the caller |
| POST | `/api/reservation-drafts` | login ★ | upsert |
| DELETE | `/api/reservation-drafts/{id}` | login | permanently deletes the caller's draft |
| GET | `/api/attendees` | faculty/admin | Contains attendee personal information |
| GET | `/api/attendees/{id}` | faculty/admin | Contains attendee personal information |
| GET | `/api/attendees/by-event/{eventId}` | faculty/admin | Contains attendee personal information |
| POST | `/api/attendees` | **public** | the public check-in |
| PATCH | `/api/attendees/{id}` | faculty/admin | |
| DELETE | `/api/attendees/{id}` | faculty/admin | |
| GET | `/api/event-types` | public | |
| GET | `/api/event-types/{eventType}` | public | |
| POST / PATCH / DELETE | `/api/event-types…` | admin | request fields are whitelisted |
| GET | `/api/roles` | public | |
| GET | `/api/roles/{name}` | public | `name` is the primary key |
| PATCH / DELETE | `/api/roles/{name}` | admin | `name` is the primary key |
| POST | `/api/roles` | admin | whitelisted request body |
| GET / POST / PATCH / DELETE | `/api/users…` | admin | GET is admin-only too |

Verified against a running instance: `/api/health` → 200; `GET /api/users`, `/api/attendees`,
`/api/reservation-drafts`, `DELETE /api/events/1` → 401 without a cookie; `POST /api/attendees`
reaches validation without a cookie.

---

## 6. Database

Schema lives in `erd.sql` at the repo root; apply it in the Supabase SQL editor.

| Table | Key columns |
|---|---|
| `users` | `id`, `email` (unique), `password_hash`, `role_name` → `user_roles`, `enabled` |
| `user_roles` | **`name` is the primary key** — there is no `id` column |
| `events` | `id`, `host_user_id` → `users`, `start_time`, `end_time`, `event_type` → `event_types`, `title`, `description`, `department`, `is_public`, `recurrence_group_id`, `is_closure`, `cancelled_at` (null while active) |
| `event_types` | `event_type` is the primary key |
| `attendees` | `id`, `event_id` → `events` (**no ON DELETE rule**), `sdccd_id`, name/email (unique per event, ignoring case), `check_in_time` |
| `sessions` | `session_id` (unique SHA-256 token hash), `user_id`, `expires_at`, `invalidated_at`, `last_seen_at` |
| `reservation_drafts` | `user_id`, `draft_type` (`create`/`edit`), `source_event_id`, `payload` jsonb, `discarded_at` |
| `event_reminders` | `event_id` → `events` (**ON DELETE CASCADE**), `start_time`, `sent_at`; primary key `(event_id, start_time)`. One row per reminder email sent (R8) |

`event_reminders` is new. On an existing database, create it with
[`backend/sql/event_reminders.sql`](../backend/sql/event_reminders.sql) rather than running `erd.sql`
(see [Email notifications](#email-notifications-r7-and-r8)).

`recurrence_group_id` is a free-text UUID generated by the **browser**; every occurrence of a
recurring booking shares one, which is how "delete the whole series" works.

`reservation_drafts` has a partial unique index guaranteeing one active draft per
(user, draft_type, source_event_id).

---

## 7. Common tasks

**Add a field to reservations**
1. `ALTER TABLE` in Supabase.
2. Add a `copyField(...)` line in `ReservationController.normalizeEventInput` — *without this the
   field is silently dropped*.
3. Add it to `validateEventBody` only if it's required.
4. Add it to `toBackendEvent` in `frontend/js/api.js`.

**Add a new endpoint**
1. New method in the relevant controller. Read the caller with
   `request.getAttribute("currentUser")`.
2. Decide its auth: if it should be public, whitelist it in `AuthInterceptor.isPublicEndpoint`;
   if admin-only, add it to `requiresAdmin`. **Doing nothing means "any logged-in user."**
3. For DELETE, return through `DeleteOutcome.toResponse(...)`.

**Change what an email says**
1. All wording lives in `ReservationEmailNotifier`: `sendBooked`, `sendSeries`, `sendChanged`,
   `sendCancelled` and `sendReminder`. Every email uses the one design in `EmailLayout`.
2. Pass **raw** text into `EmailLayout.Content`. The layout escapes everything itself; escaping first
   would show `&amp;` in the email.
3. Look at the result in a local mail catcher: see
   [`LOCAL_TESTING.md`](LOCAL_TESTING.md#try-the-emails-locally).

**Debug a request**
`curl -i -c jar -X POST localhost:8080/api/login -H 'Content-Type: application/json' -d '{"email":"…","password":"…"}'`
then reuse the cookie jar with `-b jar`. Remember that a generic 500 means the detail is in the
**server log**, not the response — that's by design.

---

## 8. Security rollout and remaining work

The operator reported applying the database migration and the follow-up RLS policy script. The
latest Supabase query results shared for this project confirm that all seven application tables
have RLS enabled and each has a restrictive `deny_direct_api_access` policy for `anon` and
`authenticated`. The results do not show the current table grants or prove application behavior.
This checkout cannot inspect or change the live Supabase project or CloudFront distribution.

### Database access controls

The initial database migration revokes direct API grants, enables RLS, removes prior policies, and
deletes existing session rows. The follow-up SQL creates one restrictive deny policy on each
application table. It blocks direct `anon` and `authenticated` access for all commands, even if a
permissive policy is later added. The follow-up script does not change table grants or session rows.

The latest screenshots confirm RLS and policy definitions, but do not confirm current grants or
test requests made through the Data API. Re-run the grant query in [`SECURITY.md`](SECURITY.md) to
verify `anon` and `authenticated` privileges. A database owner query does not test RLS behavior.
The `sb_secret` key used by the backend bypasses RLS, so backend authorization checks remain
required. The browser uses the Java `/api` service and does not connect directly to Supabase.

### Verify AWS and runtime settings

- Confirm the CloudFront `/api/*` behavior uses the EC2 origin, disables caching, forwards viewer
  cookies, and uses HTTPS to the origin. The supplied screenshots confirm the EC2 origin and
  `Managed-AllViewerExceptHostHeader` policy. Confirm the origin protocol and EC2 ingress rules in
  AWS because those settings were not shown.
- Restrict the EC2 backend port so it accepts traffic from CloudFront, not the public internet.
- Add a CloudFront response headers policy for the static frontend and a rate-based WAF rule for
  login and public check-in requests. These AWS resources are outside this repository and have not
  been applied.
- Keep `/etc/reservation-backend.env` readable only by root. Never paste or commit its values. Use
  a separate key for this backend, and rotate it if the full key was exposed.
- After deployment, confirm anonymous table REST requests are denied, public event responses do not
  contain private fields, and faculty/admin sessions can read the intended records.

### Known limitations

- Private event start and end times remain in the public calendar response so the UI can show when
  the room is occupied. Names, titles, descriptions, departments, event types, host IDs, and
  recurrence IDs are removed for viewers without a faculty or admin session.
- Expired and invalidated session rows still need a scheduled cleanup policy.
- Enforcement of the 8 AM opening time remains a server-side gap. Overlap protection requires
  applying the reservation availability migration described below.
- The supplied screenshots confirm RLS settings and policies, but not current grants, direct Data
  API behavior, or AWS behavior. Those require fresh production checks.
- Reservations cancelled by saving Bookable Dates get no email. See
  [Email notifications](#email-notifications-r7-and-r8) for this and the other email gaps.

---

## Reservation availability setup

For local testing, use the test Supabase project configured in `local-testing/start-local.ps1`.
In that project's **SQL Editor**, open a new query, paste all of
[`backend/sql/reservation_availability.sql`](../backend/sql/reservation_availability.sql), and run it.
Do not run the entire `erd.sql` against an existing database.

The script keeps one `reservation_availability` row for `last_bookable_date` and the save version.
Unavailable dates are 8 AM to 5 PM Pacific time rows in the existing `events` table, marked `is_closure = true` and
`event_type = 'Unavailable'`. They have no host, are publicly visible, and cannot accept check-ins.
Normal reservations still require a host. The event feed, calendars, and event cards show closures
as unavailable. A closure's existing `description` field is its public reason, and the frontend shows
"Room closure" when it is empty or the stored default "Room unavailable". Admins set it from
**Bookable Dates** through `PATCH /api/events/{id}`, which accepts only that field for closures.
The database trigger advances the save version on each of those updates, so the editor reloads the
version afterward and no schema change is needed.

If the previous array-based migration was already run, run this updated script once more. It
converts every saved `invalid_dates` entry into a closure event before removing the old column.
The conversion and schema changes run in one transaction. Existing reservations are preserved
during migration; cancellations require the admin's confirmation when saving availability.
The script is rerunnable and does not reset saved dates or duplicate closure events.
Rerunning it also converts existing midnight-to-midnight closures to 8 AM to 5 PM on the same
Pacific date, preserving their IDs and details. The calendar uses the same time-based "All day"
label as regular reservations. The whole unavailable date remains blocked for new reservations.

The same script installs a PostgreSQL exclusion constraint to prevent overlapping ordinary
reservations, including simultaneous requests, batches, recurring bookings, and rescheduling.
Back-to-back reservations remain valid. No extension or extra database fields are needed.
If existing reservations overlap or have a nonpositive duration, the migration stops with their
IDs and rolls back all changes. Resolve those records explicitly before rerunning; the migration
does not choose which existing reservation to delete. This check includes historical reservations.
Creation and update endpoints return a generic `409` conflict without exposing the other booking.

The read and save RPCs are backend-only. Saving uses one transaction to check the version, reconcile
closure events, cancel affected reservations, and update the cutoff. The first save attempt returns
a list of reservations requiring cancellation review without writing any changes. The admin must
confirm those IDs before cancellation is applied. Any newly added booking requires another review.
Confirmed cancellation sets `cancelled_at` on each affected reservation, so it stays on record with
its check-ins while its time is freed. Reopening a date does not restore cancelled reservations.
The cancellations and availability changes are atomic.
Existing closure IDs and descriptions are preserved when a date stays unavailable.
Past closures and closures beyond the cutoff are retained. RLS and function
grants restrict the settings and RPCs to `service_role`; no new keys or environment variables are needed.

Pause reservation traffic while applying this schema update, then restart the backend and update
the frontend together so that the confirmation and deletion behavior match.
For local testing, restart the local server and open **Bookable Dates**. Set **Last bookable
date**, choose available dates, and click **Save changes**. A new setup starts closed until configured.
A second admin saving an older version gets a conflict instead of overwriting newer settings.

To inspect the result in the SQL Editor:

```sql
SELECT id, last_bookable_date, version FROM public.reservation_availability;
SELECT id, start_time, end_time, title, description
FROM public.events WHERE is_closure ORDER BY start_time;
```

Admins maintain the cutoff and blocked dates in the dashboard each school year. The system does
not advance the cutoff automatically. Full request details are in [API.md](API.md#reservation-availability).

## Email notifications (R7 and R8)

The backend sends two kinds of email:

- **Confirmations (R7)**: when a reservation is booked, changed or cancelled.
- **Reminders (R8)**: 24 hours (configurable) before a reservation starts.

Both go to the reservation's **organizer**, meaning the user in its `host_user_id`, not whoever
clicked the button. Mail is **off by default**. Until `MAIL_ENABLED=true` and the SMTP settings are
in place, every would-be confirmation email is only written to the log and reminders are skipped, so
the app runs normally without any mail setup. Production setup is in [`DEPLOYMENT.md`](DEPLOYMENT.md#enabling-email); trying it on your own
machine is in [`LOCAL_TESTING.md`](LOCAL_TESTING.md#try-the-emails-locally). The settings are in
[Environment variables](#environment-variables).

### The classes

| Class | Job |
|---|---|
| `ReservationEmailNotifier` | Decides who gets which email and what it says. Looks up the organizer in `users`. |
| `EmailLayout` | Renders the content in the one shared design, as an HTML body and a plain-text body. Plain string building, no template engine. |
| `EmailMessage` | A record: recipients, subject, text body, HTML body. |
| `EmailLinks` | Builds button links: the event on the site (`index.html?eventID=<id>`), the calendar page, and "Add to Google Calendar". |
| `EmailService` | Sends an `EmailMessage` through Spring's `JavaMailSender` (SMTP), or only logs it when mail is off. |
| `ReservationReminderJob` | Scheduled job that finds reservations due a reminder and sends them (R8). |
| `AsyncConfig` (in `config/`) | Turns on `@Async` and `@Scheduled`, and defines the `mailExecutor` thread pool all mail is sent on. |

### How a confirmation email travels

```
ReservationController                         (request thread)
  │  Supabase confirmed the write (2xx)
  ▼
notifySafely(...) ──► ReservationEmailNotifier.reservationBooked / ...SeriesBooked / ...Changed / ...Cancelled
                        @Async: queued on mailExecutor; the controller returns its response right away
                        (mail thread) look up the organizer:
                          users?id=eq.<host>&select=id,email,first_name,last_name,enabled
                        build the content ──► EmailLayout.toMessage(...) ──► EmailMessage
                        │
                        ▼
                      EmailService.send(message)
                        @Async again: queued on mailExecutor
                        mail on and configured? ──► JavaMailSender ──► SMTP server
                        otherwise               ──► log "Email not sent (enabled=..., configured=...)"
```

Which request sends what:

| Request | Notifier method | Who gets an email |
|---|---|---|
| `POST /api/events` | `reservationBooked` | The organizer, also when an admin booked it for them. |
| `POST /api/events/batch`, `POST /api/events/recurring` | `reservationSeriesBooked` | Each organizer **once**, with all of their dates in one summary. An admin's batch can hold several hosts' reservations, so several organizers may each get one. The summary lists every date. A "series" of one date gets the normal single-booking email. |
| `PATCH /api/events/{id}` | `reservationChanged(before, after)` | The organizer. If the host was changed, **both** the new and the previous host get an email. Nothing is sent when nothing the organizer would notice changed; only title, time, event type, description, department, visibility and host count. |
| `DELETE /api/events/{id}`, `POST /api/events/{id}/cancel` | `reservationCancelled(event, actingUser)` | The organizer. When someone else cancelled it (an admin), the organizer's email names who did, and that person gets their own copy too. A delete that removed no row (another request got there first) answers `404` and sends nothing. |
| `PATCH /api/reservation-availability` (saving Bookable Dates) | `reservationsCancelledByClosure(events, actingUser)` | The organizer of each reservation the save cancelled, one email per reservation. The admin gets no copy: they confirmed the list on screen. |
| Closure description `PATCH` | none | Nobody. |

Closures (unavailable dates) and rows without a host never trigger an email. Accounts that are
disabled or have no email address never receive one (the admin's own cancellation copy doesn't depend
on that, it is their record). Each email has exactly one recipient, so nobody sees anyone else's
address. Times are written in `America/Los_Angeles`, the same zone as the booking rules, and every
time is labelled `PT` ("11:00 AM – 12:00 PM PT").

Saving Bookable Dates cancels reservations inside a database function, so the controller can't see
them in the response. `ReservationAvailabilityService.saveAndReport` reads the confirmed reservations
that are still booked before the save, and afterwards reads which of them are now cancelled. The
emails use the rows from that second read, so a reservation handed to another host in between is
mailed to the host it has now. Both reads are best effort: if one fails, the save still succeeds,
a warning is logged and no email follows.

### Why an email can never break a request

Email is a side effect. The client gets exactly the response it would have got if emails didn't
exist. Several layers make sure of that:

1. The notifier is only called after Supabase **confirmed** the write. A refused or failed write sends
   nothing.
2. `notifySafely` wraps the call in a `try/catch`, including reading the saved rows out of the
   response body.
3. The notifier's R7 methods are `@Async`: they return immediately, so the organizer lookup (a
   Supabase call) adds no time to the request, and any failure in it happens on another thread.
4. Every public method of `ReservationEmailNotifier`, and `EmailService.send`, catches all exceptions
   and logs one warning line.
5. The `mailExecutor` pool (2 threads, a queue of 500) **drops** an email with the warning
   `Mail queue is full; dropping an email` when the queue is full. Spring's default would throw
   into the request thread instead.
6. SMTP connect, read and write timeouts are 10 seconds, so a hung mail server can't hold a mail
   thread forever.

The price is that delivery is best effort. A failed confirmation email is logged and **not
retried**, and the user is not told in the page. (Reminders are retried, see below.)

`@Async` only takes effect when the method is called **from another bean**, through the proxy Spring
puts around it. Calling an `@Async` method from inside its own class runs it synchronously. Keep that
in mind if you move code around.

### Mail off means log only

`EmailService` sends for real only when all of these are true: `MAIL_ENABLED=true`, `MAIL_HOST` is
set, and `MAIL_FROM` is a valid address. Otherwise it logs a line like

```
Email not sent (enabled=false, configured=false): recipients=1
```

and stops there. `configured=false` means `MAIL_HOST` or a valid `MAIL_FROM` is missing. Bodies,
subjects and addresses are never logged, only how many recipients there were: a subject carries the
event title, which can belong to a private event. Spring Boot's
`JavaMailSender` is read through an `ObjectProvider`, so even a missing mail bean can't stop the app
from starting.

### The reminder job (R8)

`ReservationReminderJob.sendDueReminders()` is a `@Scheduled` method. It first runs 1 minute after
the backend starts, then every `MAIL_REMINDER_CHECK_INTERVAL_MINUTES` (5) minutes, counted from the
end of the previous run. Each run:

1. **Stops straight away if mail can't really be sent** (`EmailService.canSend()`). Otherwise it
   would claim and release every due reminder on every run. So while mail is off, the job does
   nothing at all and logs nothing.
2. **Finds the due reservations**: not a closure, not cancelled, and starting inside this window:

   ```
   ( now + hours-before − lookback ,  now + hours-before ]      default: ( now + 23 h , now + 24 h ]
   ```

   The window is much wider than the 5-minute interval on purpose. The **lookback** (60 minutes)
   lets a run after a restart or a short outage catch up on reminders it missed. The window never
   starts before *now*, so nothing that has already started gets a "reminder".
3. **Claims each reminder, then sends it.** For every due reservation it inserts
   `(event_id, start_time)` into `event_reminders` *before* sending anything:
   - the insert succeeds → this run owns that reminder, so it sends it, on the job's own thread
     (`EmailService.sendNow`), so it knows whether the mail server took it;
   - `23505` unique violation (`isUniqueViolation()`) → an earlier run or another backend already
     sent it, skip;
   - `23503` foreign-key violation → the reservation was deleted after it was read, skip;
   - anything else (usually: the table doesn't exist yet) → log one warning,
     `Reservation reminders paused: a reminder could not be recorded (HTTP ...). Has backend/sql/event_reminders.sql been applied?`,
     and end this run. The next run tries again.

The key includes `start_time`, so a reservation moved to a new time gets a fresh reminder for the
new time. The reminder says "today at 11:00 AM PT" or "tomorrow at 11:00 AM PT" by the Pacific
calendar, and shows the full date otherwise.

**Never twice, and retried when it fails.** Because the claim comes first, two backends running the
job, or two runs close together, can never both send the same reminder. When the reminder then does
not go out (the mail server refused it or was down, or the organizer could not be looked up), the job
deletes the claim again, and the next run retries it for as long as the reservation is still inside
the window. If the claim can't be deleted, the job logs
`A reminder that could not be sent will not be retried ...` and that reminder is lost; the usual
cause is an `event_reminders` table created before `DELETE` was granted, so rerun the script. A
backend that stops between the claim and the send also loses that one reminder.

**Who gets no reminder**
- A reservation booked **less than about 23 hours** (hours-before minus lookback) before it starts.
  The window always sits 23 to 24 hours ahead, so a reservation that is already closer than that
  never falls into it. Its organizer has only just had the confirmation email anyway.
- Reservations whose window passed while the backend was down for longer than the lookback.
- Closures, cancelled reservations, and organizers whose account is disabled.

**Why `ON DELETE CASCADE` matters.** `cancel()` deletes a reservation that never happened, and it
reads a foreign-key violation (`23503`) on that delete as "someone checked in, keep it as cancelled
instead". Without the cascade, a reservation that had already been reminded would hit the same
foreign-key error because of its `event_reminders` row: `cancel` would keep it as cancelled instead
of removing it, and `DELETE` would refuse it with the "has check-ins" message. With the cascade,
deleting a reservation simply deletes its reminder rows too.

`event_reminders` is created by [`backend/sql/event_reminders.sql`](../backend/sql/event_reminders.sql),
which can be rerun safely. It also sets up RLS and grants like the other backend-only tables (see
[`SECURITY.md`](SECURITY.md#database-changes)). Nothing else depends on the table, so reservations and
confirmation emails work without it; only reminders wait for it.

### Known gaps in email

- Failed confirmation emails are not retried, and the only record of a failure is a log line.
  Reminders are retried while the reservation is still inside the reminder window.
- When saving Bookable Dates cancels reservations and the lookup of those reservations fails, the
  save still succeeds and no email is sent; only a warning is logged.
- Reservations booked less than about 23 hours ahead get no reminder (see above).
- There is no per-user setting to turn emails off.

## 9. Glossary

- **PostgREST** — the service that turns Supabase tables into a REST API. `?id=eq.5` means
  `WHERE id = 5`; `?select=*,users(first_name)` is a join.
- **`JsonNode` / `ObjectNode`** — Jackson's untyped JSON tree. This codebase uses it instead of DTOs.
- **`@Component` / `@Service` / `@RestController`** — "Spring, create one of these at startup and
  inject it where needed." Constructor injection is used throughout.
- **Interceptor** — Spring MVC's before-the-controller hook. `AuthInterceptor` is the gate.
- **SQLSTATE 23503** — the Postgres error code for a foreign-key violation.
- **SQLSTATE 23505** — the Postgres error code for a unique violation (an insert hit a key that
  already exists).
- **`@Async`** — "run this method on another thread and return straight away." Only works when the
  method is called from a different bean.
- **`@Scheduled`** — "Spring, call this method on a timer." Used by the reminder job.
- **SMTP** — the protocol for handing email to a mail server. `JavaMailSender` is Spring's SMTP client.
