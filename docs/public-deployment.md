# Before a public deployment

Gaps that are acceptable while coach, noam and auth-service run on a trusted LAN, and
must be closed before any of them is exposed to the public internet. Nothing here
affects day-to-day work; read it only when preparing the apps for public access.

## 1. Lexeme creation is anonymous (`NoamGateway.createLexemes`)

`createLexemes` posts to noam's `POST /lexemes` (`addLexemes`) **without** an
`Authorization` header for every caller, signed-in or not, while reviews and lexeme
states for a signed-in user go to the token-scoped `/me/*` routes. That's deliberate
today: the lexicon is shared (no user owns a lexeme), and noam's route requires neither
authorisation nor a user.

Why it matters publicly:

- Anyone who can reach noam can write into the shared lexicon. Each item also costs noam
  an LLM sidecar call (the gloss auto-fill), so an open route is a cost-abuse vector.
- If noam later requires a token on `/lexemes`, or removes the anonymous route the way it
  is deprecating `/users/{id}`, signed-in 語/字 sessions silently get `null` lexeme ids and
  every review for them is skipped. The only sign is a warning log, because
  `ChatApiTest` fakes the gateway.

To do:

- Decide on noam's side who may create lexemes: any signed-in user (relay the caller's
  Bearer, as `setLexemeStates`/`recordReview` do) or a coach service credential.
- Make `createLexemes` take a `NoamCaller` and route through `request(caller, …)` or the
  service credential, with `NoamGatewayTest` cases for the header.
- Rate-limit or cap batch sizes on noam's side regardless.

## 2. The chat.html login gate falls back to the open admin page (`auth.js`)

On `chat.html`, every `showLogin()` first blanks the gate and sends a token-less
`GET /api/auth/me` (`checkThenRenderStart`). A 503 means auth-service is down, and the
page is replaced with `index.html`, the open admin panel. Any other answer renders the
device-code card.

This is fine on the LAN, where `index.html` is meant to be reachable by anyone. It relies
on `coach.admin.anonymous-access=true` (the default) and on the anonymous legacy routes
(`/api/chat`, `/api/conversations*` without a token).

Why it matters publicly:

- An auth-service outage sends every visitor to a page that lists and continues the
  legacy chats anonymously, and with anonymous admin access on, to every user's
  conversations.
- The probe fetch has no timeout: a slow auth-service leaves a blank, opaque overlay
  instead of the card.
- The redirect trusts that the proxy answers 503 only for an outage.

To do:

- Set `coach.admin.anonymous-access=false` and decide whether the anonymous legacy routes
  survive at all.
- Replace the redirect with a "sign-in is unavailable, retry" state on the gate itself.
- Give the probe a timeout (`AbortSignal.timeout(…)`) that falls through to the card.

(A refresh that answers 503 in the middle of a session already keeps the user on
`chat.html` with their tokens. Only the pre-login gate redirects.)
