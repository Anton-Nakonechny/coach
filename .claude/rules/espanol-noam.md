---
paths:
  - "coach-core/src/main/java/com/coach/{coach,word,language}/**"
  - "coach-web/src/main/java/com/coach/{noam,web}/**"
  - "coach-web/src/main/resources/static/*.js"
  - "coach-web/src/test/java/com/coach/noam/**"
  - "coach-web/src/test/java/com/coach/ChatApiTest.java"
  - "e2e/**"
---

# Language coaches (Español, English) and the noam integration

Everything specific to the language coaches and to **noam**, the sibling
vocabulary-platform repo (REST API at `http://localhost:8080/api/v1` in dev, checked
out at `../noam` with the authoritative wire contract in `contracts/openapi.yaml`).
The rest of the coach flows — personas, CLAUDE_ARCHITECT, the MCP prompts — are in
the root `CLAUDE.md` and do not need any of this.

## Language coaches (`com.coach.language`, coach-core)

Español and English are two instances of one abstraction; the sections below describe the
modes through Español, and English behaves identically unless noted.

- **`LanguageProfile`** — a record holding everything that differs, as data: `key` (URL key),
  `coachType` (語/字/文) + `conversationType` (谈), noam `studyLang`/`refLang`/`region`, sidebar
  `flag`/`label`/`vocabularyLabel`/`conversationLabel`, `topicsDir` + `topicFilePrefix`, nested
  `Prompts` (every prompt text) and `Markers` (verdict/corrections/topic markers, grade words,
  placeholders, `more natural` label, dangling topic words). Static constants `SPANISH`
  (texts in `SpanishPrompts`) and `ENGLISH` (`EnglishPrompts`); `ALL` is sidebar order.
  Changing a profile's markers breaks parsing of its already-persisted 谈 history.
- **`LanguageCoach`** — interface, abstract `profile()` plus default `start` (topic validation),
  `startConversation`, `topics` (`<prefix><level>.txt` files → `TopicSection`s), `openingPrompt`,
  `systemPrompt(meta, verdicts, forgiving)`, `conversationTranscript`, `matches` (normalised target or any
  variant). `SpanishCoach` / `EnglishCoach` are `@Component`s that only return their profile.
  **`LanguageCoaches`** is the registry (`forType`, `forKey`, `forStudyLang`, `all`).
- **Parsers take `Markers`**: `VerdictParser`, `ConversationReplyParser`, `ConversationSummaryParser`.
- **Routes are per language**: `/api/{language}/words/{translate,seed,check}`
  (`LanguageWordController`), `GET /api/coaches/{key}/topics`; an unknown key → 404.
  `POST /api/noam/lexeme-states` takes an optional `language` (studyLang code, default `es`;
  unknown → 400). `GET /api/noam/config` → `{baseUrl, profiles:{es, en?}}`.
- **English** (`english` / `english-conversation`, 🇬🇧, sidebar `#4F7FE0`): a Ukrainian speaker
  learning English, `studyLang=en, refLang=uk`, no region, topics `coaches/English/topics-b1.txt`
  + `topics-b2.txt`. 語 gives Ukrainian sentences with English hints and corrects in English;
  verdict block `===VERDICT===` with `CORRECT|PARTIAL|INCORRECT`. 谈 markers `===CORRECTIONS===` /
  `===TOPIC===`, opening "Start the conversation.", transcript `Student:`/`Tutor:`, speech `en-GB`.
  UK and US spelling both count: the 字 translate prompt emits `(colour | color) колір`, and
  `CoachService.pairTranslations` splits a barred hint into the student's own spelling (the
  target) plus `WordPair.variants`, which `matches` accepts as GOOD. A line without a bar has no
  variants (Spanish never emits one).
- **Per-language noam config**: `coach.noam.languages.<code>.{profile-id,user-id}`; the flat
  `profile-id`/`user-id` are the `es` fallback. Legacy English writes use profile `…0004` /
  user `…0003` (see `application.yml.example`).
- **Profile gate**: `NoamGateway.profileStatus(caller, profile)` → `PRESENT | ABSENT | UNKNOWN`,
  cached per token and language. A Token caller is `PRESENT` only when `/me` has a profile with
  that `studyLang` **and** `refLang`; Legacy is `PRESENT` when `/documents?language=<code>`
  answers; blank config / unreachable / non-2xx → `UNKNOWN`. `isAvailable(caller, profile)` is
  `== PRESENT`. `ChatController` rejects *starting* a 語 or 谈 chat with **403 "No <label> study
  profile in noam"** (`NoProfileException`) for a Token caller whose status is `ABSENT`;
  UNKNOWN, Legacy callers and continuing turns are never gated.
- **Client**: a `LANGUAGES` map in `script.js` (`key`, `slug`, `convSlug`, `locale`, `noamLang`,
  `refLang`, `cssClass`, `strings` — all UI chrome in the language studied, 文 texts included);
  `lang()` / `t(key, …)` read the line in front. Markup is one `.language-line[data-language]`
  (radio + `.language-mode-toggle`) per language in **both** pages. On chat.html,
  `applyCoachVisibility()` (noam.js) hides a line whose studyLang+refLang profile is missing from
  `/me` (a `/me` 404 hides every line); a failed/unknown answer or sign-out shows all lines.
  index.html never hides a line. e2e: `english-coach.spec.js`; per-profile visibility in
  `noam-bearer.spec.js`.

Three Español modes share one `SPANISH` coach type: **語** sentence practice (the only
persisted one), **字** word quizzes, and **文** documents sourced from noam. A fourth glyph,
**谈** spoken conversation, has its own `SPANISH_CONVERSATION` type (see below).

## Modes

### 字 word mode (ephemeral)

`word/WordSetStore` stores translated pairs in a
`ConcurrentHashMap` keyed by UUID id, TTL 60 min, max 500 entries. `coach/Text`
provides `normalizeKey` (NFD + strip diacritics + lowercase + trim). SPANISH with
blank/null topic → `startSpanish(null)` → `CoachMeta(SPANISH, null, null)`,
system prompt = `SPANISH_PERSONA` only (no topic clause). `parseWordList` splits
on commas/newlines (dash-comment stripped per line before the comma split), trims, then strips leading/trailing non-letter chars from each entry (so wrapping `( )`, quotes, or list numbering don't leak into the stored word or grading).
`maskHint` reveals the first `ceil(len/4)` chars of each word, masks the rest with
`·` (U+00B7), preserves spaces. `pairTranslations` calls `SentenceParser`
on the LLM output and matches echoed español back to the original tokens via
`normalizeKey` with positional fallback. `WORD_TRANSLATE_SYSTEM` drives the
translate step. Routes: `POST /api/{language}/words/translate` → `LanguageWordController`
(returns `{setId, items:[{prompt,hint,answer}]}` — the full `answer` ships so the
client can reveal it when the user clicks the hint icon); `POST /api/{language}/words/check`
takes `{setId,answers,hintsUsed}` and grades by index (case/accent-insensitive, no LLM),
returning `{results:[{prompt,answer,correct,fullHint}]}`. Client tri-state: green =
correct & no hint, yellow = correct but full hint, red = wrong; the review set carried
into the next practice = red ∪ yellow (only clean-correct words drop). Neither endpoint
writes JSONL or meta.json. `/translate` also backfills each pair's `WordPair.lexemeId`:
`LanguageWordController.withLexemeIds` upserts the whole batch in noam via
`NoamGateway.createLexemes` before the shuffle (so pairs and drafts stay positionally
aligned), skipped entirely — not even an HTTP call — when `noamGateway.isAvailable()` is
false. This is why a **hand-typed** 字 quiz now reports grades to noam on `/check` just
like a 文-seeded one; `lexemeId` is no longer "null for a hand-typed list". The "practice
missed" button (and the 語/字 toggle) POST
`/api/chat {coachType:'spanish', message:words}` with no topic, seeding a persisted
語 conversation with `OPENING_WITH_WORDS_NO_TOPIC`; "De nuevo 字" restarts a 字 quiz
over all words.
### 語 verdict reporting (noam-gated)

when `NoamGateway.isAvailable()`, every turn's
system prompt for a `SPANISH` conversation gets `spanishVerdicts=true`
(`ChatController` → `CoachService.systemPrompt(meta, true)`), which appends
`SPANISH_VERDICT_INSTRUCTION` to the persona — instructing the tutor, on a *correction*
reply only (never a new-sentences reply), to end with a line-for-line
`===EVALUACIÓN===` block: one `(hint) CORRECTO|PARCIAL|INCORRECTO` line per corrected
sentence. `coach/VerdictParser.parse()` (coach-core) splits the reply at that marker
line, mapping `CORRECTO`→`GOOD`, `PARCIAL`→`HARD`, `INCORRECTO`→`AGAIN`; a missing or
malformed block degrades to "no verdicts" rather than a broken reply, and a
verdict-only reply (nothing left after stripping) falls back to a placeholder
("Revisión completada.") since persisting empty content would brick the next
Anthropic turn. `ChatController` persists and returns only the stripped answer — the
block itself never reaches storage or the client, which is why T17 needed no frontend
change. Stripped verdicts go to `noam/LanguageReviewReporter`: each verdict's
comma-separated hint words are split and deduped across the whole turn by
`Text.normalizeKey`, the *worst* grade winning a repeat (`AGAIN` < `HARD` < `GOOD`);
the surviving words are upserted via `NoamGateway.createLexemes` and one review is
posted per resulting lexeme id via `recordReview` (`source: EXAM`) — a noam failure is
logged and swallowed per word, the same pattern as `LanguageWordController`'s own
review posting. With noam unconfigured or unreachable, 語 behaves exactly as it did
before T17, system prompt included.
### 文 documents mode (noam-sourced, ephemeral)

a third Español mode that studies
vocabulary from **noam**, a sibling vocabulary-platform repo (REST API at
`http://localhost:8080/api/v1` in dev). Flow: the 文 screen (Documentos tab — noam's
documents, plus upload and per-document delete; Cola tab — the profile's
spaced-repetition study queue) →
a per-document/per-queue study-item list with study/known/ignored triage → Proceed
flushes the triage marks to noam, then seeds a 字 quiz straight from the checked
items' own noam translations via `POST /api/{language}/words/seed` (no LLM call —
`LanguageWordController.seed` builds `WordPair`s from client-supplied
`{lexemeId, term, gloss}` triples) → grades post back to noam on `/check` → a
topic screen (the same grid `enterTopicSetup` uses) → 語 sentence practice on the
missed words only. `WordPair` carries a nullable `lexemeId` (noam's lexeme id — null
only when a hand-typed list's own backfill above also came up empty, e.g. noam
unavailable); ids live only in `WordSetStore` — 文 mode writes no JSONL
and no `.meta.json` sidecar, and nothing is persisted until a 語 chat is actually
started afterwards. Grading (`LanguageWordController.grade()`): correct with no hint
→ `GOOD`, correct with the full hint revealed → `HARD`, wrong → `AGAIN`; every
graded `/check` call posts one review per lexeme-bearing word to noam via
`NoamGateway.recordReview` (`source: EXAM`), including re-quizzes — a noam outage
there is swallowed per word (logged, not thrown), since the set is single-use and
one failed post must not cost the grades of every word after it. Transport split:
reads (documents, study-items, the study queue) go browser→noam directly against
`coach.noam.base-url`; so do the two document writes that carry no `userId`
(`POST /documents` upload, `DELETE /documents/{id}`). Only the writes that *could*
leak noam's `userId` (lexeme-states, reviews) go browser→coach-web→noam through
`noam/NoamGateway` so the id never reaches the browser —
`GET /api/noam/config` hands the client only `{baseUrl, profileId}`. Those writes relay
the caller's identity as a `NoamCaller` (sealed: `Token(accessToken)` | `Legacy`),
resolved once per request by `web/NoamCallerResolver` and passed down explicitly:
`Token` (valid Bearer) → `PUT /me/lexeme-states` / `POST /me/reviews` with
`Authorization: Bearer …`; `Legacy` (anonymous) → `/users/{yml user-id}/…`, no header.
`createLexemes` (`POST /lexemes`, shared lexicon) stays anonymous for both.
**Deleting a document** is offered twice, both routed through one
`confirmDeleteDocument` → `openConfirmModal` → `deleteNoamDocument` chain: a dustbin
overlaying each grid card's top-right corner, and one beside the title in a document's
own study list. The grid card is itself a `<button>`, so the dustbin is a *sibling*
inside a `.noam-doc-card` wrapper rather than a child — nested buttons are invalid HTML,
and the card is `disabled` for every non-EXTRACTED document, which would swallow clicks
aimed at a nested child; a FAILED or still-processing document is exactly the one worth
dropping, so its dustbin stays live while its card stays dead. Nothing is sent before
the modal is confirmed, and a rejected delete (noam answers **409 while the ingestion
job is PENDING/RUNNING**, a routine outcome) leaves the modal up with the reason printed
in it rather than closing, which would read as a delete that worked. Success is
optimistic on the grid (drop the card, then reconcile with a silent refetch) and routes
the study list back to the Documentos tab through the same teardown Back uses, so the
triage marks made before the delete still flush — they are about lexemes, which outlive
the document. The Cola tab passes no `onDelete` to `renderNoamItemList`: its list is the
profile's queue, not a document. Config:
`AppConfig.Noam` binds `coach.noam.base-url` / `profile-id` / `user-id`; both ids
are hardcoded for v1, pending a `GET /profiles/{id}` lookup in noam, and are used only by
anonymous callers (signed-in ones act on their own noam data via their token). Degradation:
if noam is unreachable (`GET /api/noam/config` fails, or the initial documents
probe does), the 文 glyph is disabled (`probeNoamAvailability` /
`disableDocumentsMode` in `noam.js`); a failed marks-flush on Proceed blocks it
(shows an error, keeps the list up) since a 502 must never silently drop triage.
Frontend split: `static/noam.js` holds all 文-mode JS, loaded after `script.js` in
`index.html` and reusing its top-level globals (`API_URL`, `chatMessages`,
`resetToSetup`, …); `script.js` itself keeps only the 語/字 flows. coach-web uses
only noam's pre-existing endpoints and enum values — noam also needs a CORS
allowance for the coach origin, tracked in the noam repo, not here.
### 谈 conversation mode (spoken, never touches noam)

A fourth glyph in the same `#spanishModeToggle`, but **its own coach type**,
`SPANISH_CONVERSATION` (slug `spanish-conversation`), not a flag on `SPANISH`, so every
`SPANISH` branch (verdicts → noam, `SentenceParser`, topics, 字 seeding) stays untouched and
an English twin can be added later as a second type + persona. Clicking 谈 POSTs
`/api/chat {coachType:'spanish-conversation', message:''}` right away (no topic screen;
a message, topic or files → 400). Only that explicit click starts one (a second tap while it is
in flight is ignored); the Español radio, even when left on 谈, falls back to the 語 setup screen. `LanguageCoach.startConversation()` stores
`CoachMeta(SPANISH_CONVERSATION, null, null)`, and the first user turn is
`prompts().conversationOpening()` ("Empieza la conversación."). Every turn's system
prompt is `prompts().conversationPersona()` (`SpanishPrompts.CONVERSATION_PERSONA`) — never the
verdict instruction — plus the forgiving clause below when the turn asks for it. The persona
is a native speaker from Spain having a *spoken* chat: 1–3 short sentences, one question at most,
follow the user's thread with curiosity, then bridge to a new topic when it runs dry (work-related
about half the time), never repeat a topic, never correct out loud.

Reply format: spoken text, an optional `===CORRECCIONES===` block (≤ 3 lines
`original → corregido — explicación`, only when the user's last message has real errors,
ignoring speech-recognition noise), then a mandatory last `===TEMA===` line naming the current
topic in 1–2 words. The parser also accepts drifted markers (`=== Tema ===`, `**…**`, glued
mid-line) and strips a `más natural:` label from a correction. `coach/ConversationReplyParser` (pure, never throws) splits it into
`ConversationReply(spokenText, corrections, topic)`. **Unlike 語's verdicts, which are stripped
before persisting, the raw reply is persisted** so the model keeps seeing its own format in
the resent history; `ChatController` and `ConversationHistory.load` derive `answer`/`content` =
spoken text and `corrections` (`[]` for this coach, `null` for every other) at read time.

Topic capture: after the assistant turn is persisted, once the chat has ≥
`LanguageCoach.CONVERSATION_TOPIC_AFTER_ROUNDS` (3) user replies besides the opening and
`meta.topic()` is still null, the parsed topic is saved into `CoachMeta.topic` **once** and never
overwritten (a missing `===TEMA===` line just retries next turn). `CoachMeta.preview()` is
`🇪🇸 Conversación` until then and `🇪🇸 🎤 <topic>` after. The client reloads the sidebar after
every 谈 turn to pick it up.

Client: `voice.js` (`window.coachVoice`, see root `CLAUDE.md`) gives push-to-talk 🎤 (the
transcript lands in the input box after any typed prefix and is **never auto-sent**) and a 🔊
auto-speak toggle (`coach.voice.autoSpeak`). The mic is a `continuous` session that closes
only on a second 🎤 tap, Send, any hand edit of the input (an `input` event — typing,
Backspace, paste; arrows don't count), or `SILENCE_MS` (6 s) without a result, counted from `audiostart` so a slow permission prompt
never closes it; a session the browser
ends on its own is restarted with the text so far kept. 🎤 is amber `connecting` from the click
until the first session's `audiostart` (`onReady`), then red `listening` — speech before that is
never captured. Only *live* replies are spoken (the chat-start reply
and `sendMessage` success), never history, draft restore or outbox replay. Each tutor bubble gets
a ▶ replay button, and corrections render as a `.corrections-card` that is never spoken. The voice
controls show only while a `spanish-conversation` chat is open. No noam call is ever made for 谈.

**😌 Forgiving mode.** An optional `forgiving` Boolean on `ChatRequest` (null → false, ignored by
every other coach) makes `LanguageCoach.systemPrompt` append `prompts().conversationForgiving()` to
the 谈 persona for that turn only — the prompt is rebuilt every turn, so toggling mid-chat takes
effect from the next one. The clause (Spanish text in Spanish, English in English) overrides the
"≤ 3 lines" rule: correct only meaning-breaking errors, ignore minor slips (articles, plural -s,
"feedbacks", small preposition/tense slips), no "more natural" suggestions, **at most 1** correction
line, never correct likely speech-recognition garbling ("cloth code"), and when unsure don't
correct. Marker format is unchanged, so `ConversationReplyParser` is untouched. Off, the prompt is
byte-identical to the plain persona. The summary POST's `forgiving` likewise appends
`conversationSummaryForgiving()` (≤ 10 most important meaning-breaking corrections, garbling skipped;
`expression — meaning` lines stay uncapped); an existing summary is still returned as is. Client:
a 😌 checkbox beside 🎤/🔊 (visible exactly when the mic is), a per-language localStorage pref
`coach.voice.forgiving.<es|en>` (default es off, en on; an in-memory copy wins when storage
refuses), sent with every 谈 turn and with the summary POST — but only while the mic is supported,
so a hidden checkbox never applies a stale pref. Alongside it, an in-memory 15:00 session countdown
right of Send starts once the first real user message is answered (a failed send doesn't start it);
at 00:00 with an empty input, no reply pending and the mic closed it opens the summary confirm
modal, and Cancel re-arms it for 5:00.

**Summary (📋✓ button).** After the confirm modal, `POST /api/conversations/{id}/summary`
(`web/ConversationSummaryController`, body `{model?, effort?, forgiving?}`) makes one extra LLM call: the whole
chat is rendered by `LanguageCoach.conversationTranscript` (`Estudiante:`/`Tutor:` lines, the synthetic
opening skipped, `===CORRECCIONES===` blocks kept) and sent as a **single user message** with
`prompts().conversationSummary()` (`SpanishPrompts.CONVERSATION_SUMMARY`), so the call is decoupled
from the tutor persona; `forgiving: true` appends `conversationSummaryForgiving()`.
`ConversationSummaryParser` turns the lines into `SummaryItem(original, phrase, note)`:
`original → phrase` is a correction, `phrase — note` a taught expression (the prompt asks for 2–3
topic phrases when there is nothing else). The result is stored in the sidecar `<id>.summary.jsonl`
and is idempotent (a repeat POST returns it with no LLM call); an LLM failure — or an answer that
parses to no items — saves nothing, so the chat stays open (the client retries the POST once before
showing the error in the modal). 📋✓ is hidden while a turn is in flight; an admin's read-only view
loads the summary through `GET /api/admin/users/{userId}/conversations/{id}/summary`. `GET` returns it or 404 `No summary`. Once a summary exists the chat is **closed**:
`POST /api/chat` on it → 409 `Conversation is closed` (`ConversationClosedException`), and the
client hides the composer. The client's 語 button seeds a new chat with the `phrase` of each item,
one per line (`seedLanguageChat`, shared with `practiceMissed`). Gotchas: `conversationFiles()` skips
`*.summary.jsonl`, and an id ending in `.summary` is treated as nonexistent so it can't alias the
sidecar; archiving a summarized chat writes `archive/<id>.zip` with both files. `ConversationItem` /
`AdminConversationItem` carry `summarized`, from which the client draws the sidebar badge.

## The noam boundary

- **`noam/NoamGateway`** — the only class in `coach-web` that talks to noam (write-backs
  only; reads are browser-direct). `isAvailable(NoamCaller)` — a config check plus a 60s-cached
  probe (2s timeout, never throws): a reachability probe of `GET {baseUrl}/documents?language=es`
  for `Legacy`; for `Token`, `GET {baseUrl}/me` with the Bearer, true only when the caller's
  profiles include `studyLang: "es"` (cached per access token, so one user's outcome is never
  another's) — is the single gate for every noam side-effect, the Spanish system prompt's verdict
  instruction included, and the one documented exception to "reads are browser-direct".
  It leaks no `userId`: a blank config (for `Legacy` callers a blank `user-id` too; a
  `Token` caller needs none) short-circuits to `false` with no HTTP call, and
  any probe failure (including an unchecked `IllegalArgumentException` from a malformed
  or scheme-less `coach.noam.base-url`) is caught and cached as `false`. `createLexemes(List<LexemeDraft>)` batch-upserts words via
  `POST /lexemes`, chunked at 25 drafts per request (each item costs one sidecar call in
  noam), and returns lexeme ids positionally aligned with the input — `null` for any
  draft it can't confidently place. Contract facts worth keeping: `POST /lexemes` is an
  idempotent upsert keyed on `(language, type, canonicalKey)`, so callers never persist
  ids to dedupe; `refLanguage` is `"en"` exactly when a draft carries an English gloss and
  omitted otherwise, because noam rejects an item with a `translation` but no
  `refLanguage` — `LanguageWordController`'s drafts carry one, `LanguageReviewReporter`'s
  verdict drafts never do, so noam auto-fills their gloss with a cheap LLM call under its
  own default ref language; `contextSentence` is omitted, which is not free — noam feeds
  it to that auto-fill to disambiguate the sense, so verdict words get a context-free
  gloss. Per-item rejections never fail the request — they come back in `failed[]` with a
  200/201 — so a whole chunk is nulled only on a non-2xx (`400` for an empty or >100-item
  batch, neither reachable from here; `502` when nothing was created and a dependency was
  down), where `createLexemeChunk` never reaches alignment at all. On a 2xx, `lexemes[]`
  holds the successes in request order and every other request item appears in `failed[]`
  by surface, so alignment walks the chunk taking ids in order and skipping the surfaces
  listed as failed; a response whose counts don't add up to the chunk size is discarded
  wholesale (all `null`) rather than partially matched — mis-pairing here would report
  one word's SRS grade against a different lexeme.

## Design decisions

- **Lexeme registration (語/字 → noam) is best-effort and invisible** — with noam
  unconfigured or unreachable, both modes behave exactly as they did before T14–T17,
  system prompt included: no verdict instruction is added, `/translate` skips the
  backfill without making an HTTP call, and a mid-stream noam failure degrades to
  "no id for this word" rather than surfacing an error to the user.
## Testing

`NoamGateway`'s default `isAvailable(caller, profile) == false` (Mockito's stock boolean answer,
unstubbed) is what keeps the pre-existing Spanish tests in `ChatApiTest` on their old,
noam-free paths; a test exercising T14–T17 behavior must
`when(noamGateway.isAvailable(any(), any())).thenReturn(true)` explicitly.

`noam/NoamGatewayTest` is Mockito-free — an in-process
`com.sun.net.httpserver.HttpServer`, mirroring `DocFetchGatewayTest`'s pattern.

文 mode's Playwright specs are `noam-documents-flow.spec.js`, `noam-study-list.spec.js`,
`noam-word-source-cache.spec.js`, and `noam-document-delete.spec.js`. A change to `script.js` or `noam.js` is not
verified until `npx playwright test` has been run, even if `mvn test` and
`node --check` both pass.
