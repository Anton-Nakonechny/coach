# CLAUDE.md

Guidance for Claude Code when working in this repository.

## What this is

A thin Claude chat client built with Spring Boot 3.5 / Java 21 and the official
Anthropic Java SDK. Wraps the Anthropic Messages API, persists conversations as
JSON Lines, and serves a static vanilla-JS UI.

It is a **multi-module Maven build** (parent `coach-parent`): a shared library
`coach-core` and two independently runnable Spring Boot apps — `coach-web` (REST
API + UI, port 9999) and `coach-mcp` (MCP server, port 9998) — each depending on
`coach-core`. Both apps keep the base package `com.coach`, so each one's
`@SpringBootApplication` component-scan picks up the `com.coach.*` beans from
`coach-core` on the classpath while never seeing the other app (it isn't a
dependency). That boundary is what keeps the Anthropic SDK out of `coach-mcp` and
the MCP stack out of `coach-web`.

## Commands

Maven (3.8.4) + Java 21. Dependencies resolve against Maven Central. Run these
from the repo root; the app modules configure `spring-boot:run` to work from the
root dir so relative `coaches/` / `conversations/` / `.env.key` resolve.

```bash
mvn test                           # run the whole reactor's JUnit 5 suites
npx playwright test                # run the static-UI e2e suite (separate from mvn test)
./run.sh                           # coach-web (9999); Spring loads the key from .env.key
./run-mcp.sh                       # coach-mcp (9998); no API key needed
mvn -pl coach-web test -Dtest=ChatApiTest#chatMintsConversationAndReturnsAnswer  # single test
```

`run.sh` / `run-mcp.sh` build the reactor once (`mvn -pl coach-X -am -DskipTests
install`) and then run only the leaf module (`mvn -pl coach-X spring-boot:run`, no
`-am`). Don't collapse that into `mvn -pl coach-X -am spring-boot:run`: `spring-boot:run`
is a direct CLI goal, so `-am` runs it on `coach-parent` / `coach-core` too — they have
no main class and the build fails before the app boots.

`coach-web` reads `ANTHROPIC_API_KEY` from the environment; `coach-mcp` never
makes an LLM call so needs no key; the test suites don't need one (the SDK gateway
is faked).

## Security

Never commit `.env` or `.env.key` — both are gitignored and hold secrets. Use
`.env.key.example` as the committed template. Spring loads the key from `.env.key`
(then `.env`, then the same two in the parent dir) via `spring.config.import` in
`application.yml` — plain unquoted `KEY=value`, parsed as a `.properties` file. Real
environment variables and system properties still take precedence over the file.
`ApiKeyStartupCheck` logs a startup warning when no key is present (the UI and
`/api/models` still work; only `/api/chat` needs one).

Never commit `coach-web/src/main/resources/application.yml` either — it's
gitignored so a developer's real `coach.noam.base-url` (e.g. a LAN address/hostname
when noam runs on another machine) never reaches the public repo. Use
`application.yml.example` (same directory) as the committed template: copy it to
`application.yml` before running coach-web, then edit `coach.noam.base-url`
locally. `coach.noam.profile-id`/`user-id` can stay as the example's placeholder
UUIDs unless your local noam instance requires real ones.

Known gaps that are fine on the LAN but block a public deployment (anonymous lexeme
creation, the login gate's fallback to the open admin page) are listed in
`docs/public-deployment.md`. Read it only when asked to prepare the apps for public
access. It isn't needed for day-to-day work.

## Architecture

The **Español** coach (語 / 字 / 文) and the **noam** integration are documented in
`.claude/rules/espanol-noam.md`, a path-scoped rule that loads on its own whenever you
touch `coach/`, `word/`, `noam/`, `web/`, the static JS, or `e2e/`. Nothing below
depends on it — the other coaches never touch noam.

### Modules

- **`coach-core`** — shared library (plain jar, no `spring-boot-maven-plugin`
  repackage, no Anthropic SDK, no web controllers). Holds `coach/` (incl.
  `InvalidRequestException`), `docs/`, `model/`, `word/`, `config/AppConfig`, and
  the shared parsed-content records in `dto/` (`SentenceItem`, `TopicSection`,
  `QuizQuestion`, `QuizOption`). Needs `jackson-annotations` for the `@JsonValue`
  enums (`CoachType`, `ModelKey`); full Jackson comes from the app modules.
- **`coach-web`** — REST API + static UI (port 9999). `anthropic/`, `attach/`,
  `noam/` (`NoamGateway`, the only class here that talks to noam), `store/`,
  `web/` (controllers + request/response DTOs), `config/`
  (`AnthropicClientConfig`, `ApiKeyStartupCheck`), main `CoachWebApplication`. Also the
  only module depending on `com.auth:auth-client` (Google sign-in, from `~/agentic/auth`
  via `mvn install`): its Bearer filter + `Optional<AuthenticatedUser>` resolver turn on
  when `auth.client.base-url` is set.
- **`coach-mcp`** — MCP server (port 9998). Just `mcp/` + main
  `CoachMcpApplication`; reuses `coach-core` and never touches the Anthropic
  gateways or persistence.

Paths below name packages under `com.coach.*`; find them in the module that owns
the package per the list above.

Request flow (`coach-web`): `static/script.js` → `POST /api/chat` →
`ChatController` persists the user turn, calls `ClaudeClient.generate()`, persists
the assistant turn, returns the answer. The Anthropic API is stateless, so **every
turn resends the full history** rebuilt from disk.

Whenever a static JS file changes (`script.js`, `noam.js`, `auth.js`, `voice.js`), bump its own
cache-bust query string in `static/index.html` (`<script src="script.js?v=N">`,
increment `N`). Each file has its own independent `v`; only bump the one(s) you
touched — in **both** `index.html` and `chat.html`, which load the same files. Without
it, returning users keep the browser-cached old file and never see the fix.

**Voice (`voice.js`)** — `window.coachVoice`, a generic, dependency-free wrapper over the
browser's Web Speech API, used today only by the Español 谈 mode (see
`.claude/rules/espanol-noam.md`). The coach server never receives audio, only the text the
user presses Send on. Speech → text is `SpeechRecognition`/`webkitSpeechRecognition`: Chrome/Edge
stream the mic audio to Google's speech service, Safari uses Apple's (on-device for some
languages), and Firefox has none, so the mic button stays hidden. Text → speech is
`speechSynthesis` with on-device OS voices (`es-ES`). The mic needs a **secure context**
(HTTPS or `localhost`), so on the LAN `http://anakon.local:9999` it's hidden. HTTPS is
`https://anakon.local:9443`, served by Caddy on the server Mac (`brew services start caddy`,
config `/opt/homebrew/etc/Caddyfile`: `anakon.local:9443 { tls <cert> <key>; handle_path /noam/*
{ reverse_proxy localhost:8080 }; reverse_proxy localhost:9999 }`). Spring stays plain HTTP on
9999, so both URLs work side by side — one port can't carry both protocols, hence 9443. The cert
is minted by **mkcert** (`mkcert -cert-file ~/.caddy-certs/anakon.pem -key-file
~/.caddy-certs/anakon-key.pem anakon.local localhost 127.0.0.1 ::1`), the same CA `~/agentic/mumu`
uses, so devices already trusted for mumu need nothing; otherwise install
`"$(mkcert -CAROOT)/rootCA.pem"` once per device. Proxying noam under the same origin avoids
mixed content; point the local `coach.noam.base-url` at `https://anakon.local:9443/noam/api/v1`
(the http page can fetch it too). The JVM doesn't trust the mkcert CA, so if `NoamGateway` writes
fail with `PKIX path building failed`, import it (`keytool -importcert -cacerts -alias mkcert
-file "$(mkcert -CAROOT)/rootCA.pem"`). The http and https URLs are different origins: sign-in,
drafts and the outbox (all `localStorage`) are separate per URL. It loads before `script.js`; bump `voice.js?v=N` in both pages on every change.

- **`model/ModelsConfig`** — source of truth. The ordered `MODELS` list drives both
  the `/api/models` UI payload and per-model request shaping; `supportsEffort` /
  `adaptiveThinking` flags encode the "ignored if not applicable" rule. Adding,
  removing, or reordering a model is a single-file change here.
- **`anthropic/ClaudeClient`** — request shaping. Adds `thinking:{type:adaptive}`
  and `output_config:{effort}` only for models whose flags allow them, then
  delegates to **`SdkAnthropicGateway`**. Returns only concatenated `text` blocks.
- **`anthropic/SdkAnthropicGateway`** — sends one Messages request per turn.
  `thinking`/`output_config` go in via `putAdditionalBodyProperty` (raw JSON),
  the Java analog of Python's `extra_body`. The system prompt is sent as a
  `cache_control: ephemeral` block so a conversation's follow-up turns hit the
  prompt cache. Tests replace it with a `@MockitoBean`; the params factory
  (`buildParams`) is package-private for the unit test beyond that boundary.
- **`docs/DocsService` + `docs/DocFetchGateway`** — official-doc grounding for
  CLAUDE_ARCHITECT. A topic file may start with `<!-- sources: -->` front-matter
  listing official doc URLs (platform.claude.com / code.claude.com serve pages as
  markdown; llms.txt is the index). Each turn the front-matter is stripped and the
  pages are appended to the system prompt as `=== OFFICIAL DOCUMENTATION … ===`
  sections (plus a source-of-truth grounding preamble), capped at
  `coach.docs.max-chars`. Pages are snapshotted under `coach.docs.cache-dir`
  (`coaches/Claude/docs/`, gitignored — Anthropic content, never commit) with
  `coach.docs.ttl` freshness; resolution order is fresh snapshot → fetch &
  snapshot → stale snapshot → skip, so the quiz degrades to blueprint-only
  instead of failing. `DocFetchGateway` is the third `@MockitoBean` boundary.
- **`mcp/McpServerConfig` + `mcp/ClaudeQuizPrompt` + `mcp/CoachTopicsPrompt`** (the whole `coach-mcp` app) —
  a standalone MCP server (Streamable HTTP, MCP Java SDK `mcp-core` +
  `mcp-json-jackson2`) at `POST /mcp` on **port 9998**, its own
  `CoachMcpApplication` + minimal `application.yml`. The transport is a plain
  servlet registered at the exact mapping. Exposes two MCP prompts — prompts only
  by design: no MCP tools, and no MCP resources so the gitignored exam PDF and doc
  snapshots stay unreachable:
  - `claude-architect-quiz(topic)` (topic argument completable from `claudeTopics()`):
    `prompts/get` returns the same `CLAUDE_PERSONA` + topic file + official-docs text
    `CoachService.systemPrompt()` builds for the web chat, followed by the same
    random-bullet opening instruction, as a single user-role message — the MCP host
    (e.g. Claude Code after
    `claude mcp add --transport http coach http://localhost:9998/mcp`) owns the
    conversation and the LLM call. This app depends only on `coach-core`: the
    Anthropic SDK and persistence aren't on its classpath at all, and `coach-web` no
    longer serves `/mcp`. The topic value is quote-stripped and resolved by unique
    case-insensitive fragment (Claude Code splits slash-command args on whitespace
    and passes only the first token); unknown/missing/ambiguous topic → JSON-RPC `-32602`.
  - `topics` (no arguments — appears as `/coach:topics`): lists the sorted Claude
    Architect blueprint stems via `CoachService.claudeTopics()` as a single user-role
    message, so users can discover available topics without starting a quiz.
  `McpApiTest` (in `coach-mcp`) covers both prompts black-box (initialize handshake
  mints an `mcp-session-id` header; later JSON-RPC responses arrive as SSE `data:`
  lines); it fakes only the `DocFetchGateway` boundary — there are no Anthropic
  gateways in this module to mock.
- **`store/ConversationStore`** — JSON-Lines persistence: one
  `<id>.jsonl` per conversation inside a `ConversationScope` folder — `Legacy` =
  `<conversations-dir>/` (anonymous requests), `User(uuid)` = `<conversations-dir>/users/<uuid>/`
  (Bearer-signed-in requests, plus a display-only `user.json`); `in(scope)` returns that
  `ConversationFolder`, and in a user scope an unknown id is a 404 even on `/api/chat`.
  `/api/admin/**` (`web/AdminConversationController`, gated by `coach.admin.anonymous-access`)
  is the only cross-user view. Soft-delete archives one file
  to gzip or all of them to a single timestamped zip under `archive/`. A coach
  conversation also has a `<id>.meta.json` sidecar (coachType + promptFile),
  removed on archive/delete; the sidebar listing derives coach conversations'
  `preview` ("COO · kpi okr") and `coachType` from it instead of the first message.
  A summarized 谈 chat also has a `<id>.summary.jsonl` sidecar (never part of the history
  resent to the tutor); archiving such a chat writes one `archive/<id>.zip` holding both files
  instead of a `.jsonl.gz`.
- **`coach/CoachService`** — coach personas. A new chat with `coachType` picks a
  random scenario `.md` under `<coaches-dir>/<coach folder>` (READMEs/dotfiles
  excluded), persists the pick via the sidecar, and every turn resends
  persona + whole scenario file as the `system` prompt. The first user turn is the
  synthetic `OPENING_INSTRUCTION`, stored and displayed like any message. The SPANISH
  coach and its noam integration are documented separately — see
  `.claude/rules/espanol-noam.md`. CLAUDE_ARCHITECT uses a topic-grid
  flow: `GET /api/coaches/claude-architect/topics` returns sorted `.md` stems from
  `coaches/Claude/`; clicking a topic POSTs with `coachType=claude-architect` and
  `topic=<stem>` (blank message), storing `CoachMeta(CLAUDE_ARCHITECT, stem+".md",
  null)`; every turn resends `CLAUDE_PERSONA + topic file` as the system prompt.
  The opening user turn is `claudeOpeningInstruction()`: the plain "Ask me the
  first exam question." plus one randomly chosen `- ` bullet from the topic file
  (plain instruction when the file has no bullets), so first questions spread
  across the blueprint instead of converging on the model's modal pick.
  `QuestionParser.parse()` (D4: ≥5 non-blank lines, last 4 are A–D options in order,
  no other option lines, ≥1 stem line, at least one stem line containing `?` so an A–D
  feedback recap isn't misread as a new question) populates the `question` field of
  `ChatResponse` and `MessageItem` (derived at read time, never persisted). The PDF
  exam guide is gitignored (`coaches/Claude/*.pdf`) and must never be committed.
- **System Design coach** (`SYSTEM_DESIGN`, in `CoachService`) — a topic-grid coach like Java:
  `GET /api/coaches/system-design/topics` returns the `coaches/System Design/NN *.md` case
  names (prefix stripped, **`00 *` files excluded**); the UI adds 🎲 Random (cases only) and a
  **Fundamentals drill** button. An interview chat stores `CoachMeta(SYSTEM_DESIGN, "NN Name.md",
  null)` and its system prompt is `SYSTEM_DESIGN_PERSONA` + case file + the two shared
  references `00 Concepts.md` / `00 Numbers cheat sheet.md`. The drill is **not a file**: the
  reserved topic `"Fundamentals drill"` is stored as `CoachMeta(SYSTEM_DESIGN, null, "Fundamentals
  drill")` (null `promptFile`), with `SYSTEM_DESIGN_DRILL_PERSONA` + the two references. Both need
  the shared files, so `startSystemDesign` checks they exist *before* the sidecar is saved. The
  interviewer decides when to give the verdict and the chat stays open afterwards; sketch images
  ride on later turns through the normal attachment path. Client-side the drill reuses the Java
  hint / reveal / next row, gated on `systemDesignDrills` (derived from the sidebar preview, since
  interview and drill share the `system-design` slug) — interview chats never get the row.
  The interviewer persona is hardcoded in Java; the case files contain no book/page references.
- **`web/ChatController`** + `ApiExceptionHandler` — the REST route handlers (`/api/chat`
  has JSON + multipart overloads; the three 字/文 word routes — `translate`, `seed`,
  `check` — live on `SpanishWordController`, and the two noam routes —
  `GET /api/noam/config`, `POST /api/noam/lexeme-states` — live on `web/NoamController`,
  which delegates writes to `noam/NoamGateway`); the handler maps
  errors to `{"message": ...}` (FastAPI used `{"detail": ...}`) with idiomatic Spring
  codes (400 / 404 / 500 — Bean Validation failures return 400, where FastAPI returned 422).
- **`web/TurnReplayGuard`** — both `/api/chat` overloads run through it. The browser's
  offline outbox replays turns whose answer was lost in transit (`fetch()` rejects with
  the same TypeError whether the request never left or the response did), so a turn may
  arrive twice; the optional `clientTurnId` on `ChatRequest` identifies it, and a repeat
  is served the first run's `ChatResponse` instead of appending the turn (or minting a
  conversation) again. The key is the caller's scope (`legacy` / `user:<uuid>`, so two
  users' identical ids never collide) plus `clientTurnId` **plus `conversationId`**, not the id
  alone: the client rewrites a queued turn's `conversationId` when its chat is minted
  elsewhere (`adoptMintedConversation`), and that rewrite means "this turn belongs
  there now" — replaying the first run's answer would repoint the open chat at the
  conversation that run minted and split one chat in two. In-memory
  `ConcurrentHashMap` of `CompletableFuture`s, TTL 60 min,
  max 500 — same ephemeral shape as `WordSetStore`: a replay arriving while the first is
  still generating waits on it, a failed turn forgets its id so the retry goes through,
  and a restart forgets everything. A blank/absent id opts out.
- **`config/AppConfig`** — `@ConfigurationProperties(coach.*)`: api key, `maxTokens`
  (16000), `conversationsDir`.

### Design decisions

- **JSON is camelCase** (`conversationId`, `supportsEffort`, `effortLevels`…), not
  snake_case. The copied `script.js` was updated to match.
- **Effort is not defaulted server-side** — a missing `effort` is simply not sent;
  the frontend seeds its own default from `/api/models` (`defaultEffort`).
- **noam reads are browser-direct, writes go through `coach-web`** — a GET needs no
  server involvement, but every write that could leak noam's `userId`
  (lexeme-states, reviews) routes through `noam/NoamGateway` so the id never reaches
  the browser; `GET /api/noam/config` hands the client only `{baseUrl, profileId}`.
  Writes relay the caller's token: a `NoamCaller` (resolved per request by
  `web/NoamCallerResolver`) is `Token` for a signed-in Bearer request (→ noam's
  `/me/*` routes) or `Legacy` for anonymous ones (→ the deprecated `/users/{uid}`
  routes with the yml ids).
  `NoamGateway.isAvailable(NoamCaller)` is the one documented exception and the single gate for
  every noam side-effect — see `.claude/rules/espanol-noam.md`.

## Auth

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

## Testing approach (TDD)

`coach-web/src/test/java/com/coach/ChatApiTest.java` is a black-box E2E suite
(`@SpringBootTest(RANDOM_PORT)` + `TestRestTemplate`) running the whole owned stack
for real, with JSONL persistence redirected to a JUnit temp dir. Five boundaries
are faked via `@MockitoBean` (`SdkAnthropicGateway`, `SdkFileUploadGateway`,
`DocFetchGateway`, `NoamGateway`, auth-client's `AuthClient`), driven with
`doAnswer`/`doThrow`/`when` inline; the suite sets `auth.client.base-url` (never called)
so the auth auto-config is on. `AdminLockedApiTest` repeats that setup in its own context
with `coach.admin.anonymous-access=false`. Follow
Red → Green → Refactor: write the failing test first, get sign-off, then implement.
Most coverage lives in this E2E suite; prefer extending it over unit tests with
heavy mocking. Exceptions are self-contained logic and boundary classes tested in
isolation — `coach-web` `attach/MediaTypesTest` (pure function),
`config/ApiKeyStartupCheckTest` (`ApplicationContextRunner`), `noam/NoamGatewayTest`
(Mockito-free, an in-process `com.sun.net.httpserver.HttpServer`, mirroring
`DocFetchGatewayTest`'s pattern), and the `coach-core`
`docs/` trio — `DocsServiceTest`, `DocsCacheTest`, `DocFetchGatewayTest` (Mockito,
`@TempDir`, in-process `com.sun.net.httpserver.HttpServer`). `coach-mcp`'s
`McpApiTest` is the MCP-app E2E suite. `mvn test` at the root runs every module's
suite; scope to one with `-pl coach-web` / `-pl coach-mcp` / `-pl coach-core`.

**`mvn test` does not cover the static UI's client-side JS** (`script.js`,
`noam.js`) — `e2e/*.spec.js` (Playwright, config at `playwright.config.js`) is a
second, separate suite for that, run with `npx playwright test`. It boots the
real `coach-web` app (`webServer` in the config) and drives the browser DOM
directly — dispatch logic that lives only in the client (mode toggles, setup-screen
state, the offline outbox) is exercised here, not in the Java suite. A change to
either JS file is not verified until this suite has been run, even if `mvn test` and
`node --check` both pass.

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

## Pull requests

Use the original commit message(s) verbatim as the PR title and body. Do not
paraphrase or rewrite them. If the PR covers multiple commits, use the first
commit's subject as the title and concatenate all commit messages (subject +
body) in the PR description.
