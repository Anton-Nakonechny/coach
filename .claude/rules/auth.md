---
paths:
  - "coach-web/src/main/resources/static/*.{js,html}"
  - "coach-web/src/main/java/com/coach/{web,store,noam}/**"
  - "coach-web/src/test/**"
  - "coach-web/src/main/resources/application.yml*"
  - "e2e/**"
---

# Auth (Google sign-in)

Google sign-in lives in a separate repo, `~/agentic/auth` (read its `CLAUDE.md`):
**auth-service** (port 9997, the only thing touching Postgres; Google OAuth *device
flow*, because the LAN origin `http://anakon.local` is plain http) and **auth-client**,
the library `coach-web` alone depends on. Tokens: 1 h access + 7 d refresh, the refresh
token rotated on every use — reusing a rotated one revokes the whole session.

- **Config** (`application.yml.example`): `auth.client.base-url` switches the auth-client
  auto-config on (Bearer filter, `Optional<AuthenticatedUser>` resolver, 60 s token cache);
  `auth.client.proxy.enabled` serves `/api/auth/{device/start,device/poll,refresh,me,logout}`
  on coach's own origin, so the browser never talks to 9997 and needs no CORS.
- **Scopes** — no `Authorization` header = the legacy folder `conversations/` (today's
  behaviour); a valid Bearer = `conversations/users/<uuid>/`, where an id the user doesn't
  own is a 404 (`/api/chat` continue, GET, DELETE). A rejected token is a 401
  `Session expired` on *any* route; auth-service down is a 503 (never a logout).
- **Admin** — `/api/admin/**` (users, all/one-user/legacy conversation lists, read and
  archive one user's chat) is open while `coach.admin.anonymous-access=true` (default);
  `false` → 401 without a token, 403 without the ADMIN role. There is no admin route for
  legacy chats: those stay on the old `/api/conversations*` routes, sent anonymously.
- **Two pages.** `chat.html` sets `window.COACH_AUTH_REQUIRED = true` before `auth.js`:
  no session → an opaque login screen and *no* API calls until signed in (device code,
  copy button, `verificationUrl` link, polled at the server's `interval`; 410 or the
  code's `expiresAt` → "Code expired, try again"). `index.html` is the open admin panel:
  legacy chats anonymously as before, an optional "Admin sign-in", and a sidebar
  **All / Legacy / <user>** filter; another user's chat opens read-only (composer hidden).
  **On `index.html` the token goes only to `/api/admin/*`** — sent to `/api/chat` or
  `/api/conversations*` it would switch them to the admin's own folder and the legacy
  chats would vanish (`sendsToken` in `script.js`).
- **`window.coachAuth`** (`auth.js`): `required`, `getAccessToken()`, `refreshOnce(failedToken)`,
  `clear()`, `showLogin()`, `logout()`, `user()`, `on('signin'|'signout', fn)`, `ready()`.
  Tokens sit in `localStorage` (`coach.auth.tokens`, every access try/catch'd, an
  in-memory copy when storage refuses). **`apiFetch(path, init)`** in `script.js` is the
  only way `script.js` reaches `/api`: it adds the Bearer, and on a 401 runs **one shared
  refresh** (concurrent 401s await the same promise) then retries once. No
  `navigator.locks` on an insecure origin, so cross-tab safety is: re-read storage before
  refreshing — a different stored access token means another tab already rotated, use
  it — plus the `storage` event. Only `/refresh` ends a session: a retry that still draws
  a 401 went out with a just-issued pair, so it is the target's own rejection (noam's, or a
  noam 401 relayed by `NoamUnauthorizedException`) and comes back as a plain 401 response,
  tokens kept; a 503 from `/refresh` mid-session keeps the user on the page too (only the
  pre-login gate falls back to `index.html`). A failed refresh clears the tokens and shows the login
  screen; on `chat.html` it throws `SignInRequiredError`, which the outbox treats as
  "keep the turn queued" (replayed from the `signin` handler), not as offline or rejected.
  `chat.html` keeps its own draft/outbox keys (`coach.chat.*`) so neither page replays the
  other's turns into the wrong scope. A 404 continuing a chat on `chat.html` drops the id
  and starts a new chat. On `chat.html`, `noam.js` sends the Bearer on the `/me/*` reads (via `coachAuth.fetch`); `index.html` and the documents routes stay anonymous.
  The es profile comes from noam's `GET /me` (`profiles[].profileId`) and is re-resolved on
  every later `signin` (dropped on `signout`), so an account switch never reuses the
  previous user's profile.

## e2e

`e2e/auth.spec.js` covers sign-in: the login gate, the device-code poll (pending,
slow_down, 410, expiry), the Bearer on `/api/chat`, one shared refresh + retry, a failed
refresh (incl. an outbox replay that waits for sign-in), logout, and the `index.html`
admin filter / read-only view / token-only-to-`/api/admin` rule. **Gotcha:** the
webServer runs with your local `application.yml`, so `auth.client.base-url` is set and
any request that reaches the real server *with* a Bearer header goes through the real
filter to an auth-service that isn't running → 503. Stub (`page.route`) every call a
test makes with a token; the spec's catch-all route records any that slip through.
`reuseExistingServer` also means a dev server already on 9999 is reused, serving *its*
static files — run with `TEST_PORT=9989 npx playwright test` when one is up.
