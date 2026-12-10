// ── 文 documents mode (noam vocabulary platform) ─────────────────
// Mode shell (T06) + Documentos tab list/upload (T07) + Cola tab (T08). Plain
// script (no modules) loaded after script.js: it reuses
// script.js's top-level `function`/`let` bindings (API_URL, chatMessages,
// LANGUAGES, lang(), t(), resetToSetup, setCoachRadio, activeSetup, GLYPH_LABELS, …)
// and registers its own DOMContentLoaded listener, which runs after script.js's
// handler has assigned the shared DOM variables (that handler is `async` and
// yields at its first `await` right after those assignments).

let noamConfig = null;      // {baseUrl, scoped, profiles: {<LANGUAGES key>: profileId}}: the legacy ids from GET /api/noam/config, or the account's own profiles on chat.html
let noamProbe = null;       // in-flight probeNoamAvailability(), awaited by anything that needs noamConfig
let noamProbeGeneration = 0; // bumped on signin/signout; a probe started under an older value drops its result
let noamTabsEl = null;      // the Documentos/Cola tab bar, so a non-click switch (Cola's back arrow) can update it too
let noamLastActiveTab = 'documentos'; // survives leaving 文 mode entirely (e.g. into a quiz) and coming back

/**
 * fetch for a noam call. `scoped` calls hit noam's token-scoped /me routes and carry the
 * session on chat.html (one refresh + retry via coachAuth.fetch, SignInRequiredError when
 * there is none). Everything else — and every call on index.html, which keeps its
 * "token only to /api/admin" rule — goes out anonymously: noam rejects an invalid
 * Authorization header on any route, so the shared documents routes must not carry one.
 */
async function noamFetch(url, init = {}, { scoped = false } = {}) {
    if (scoped && authRequired) {
        const response = await auth.fetch(url, init);
        if (response) return response;
        throw new SignInRequiredError();
    }
    return fetch(url, init);
}

// Whether this page reads/writes through the signed-in user's own noam profile.
const noamScoped = () => !!(noamConfig && noamConfig.scoped);

// The active language's noam profile id (undefined when it has none).
const noamProfileId = () => noamConfig && noamConfig.profiles[activeLanguage];

function documentsModeButton(key) {
    const toggle = languageModeToggle(key);
    return toggle ? toggle.querySelector('.mode-btn[data-mode="documents"]') : null;
}

// reasonKey names the line's own tooltip string (noamUnavailable / noamNoProfile).
function disableDocumentsMode(key, reasonKey) {
    const btn = documentsModeButton(key);
    if (btn) {
        btn.disabled = true;
        btn.setAttribute('data-tooltip', LANGUAGES[key].strings[reasonKey]);
    }
    // A slow-but-failing probe can lose a race with the user clicking 文 first:
    // languageMode is already 'documents' by the time this runs. Route back to
    // 語 so the chip reflects a live mode instead of a disabled-and-active 文.
    if (key === activeLanguage && languageMode === 'documents') setLanguageMode('language');
}

function disableAllDocumentsModes(reasonKey) {
    Object.keys(LANGUAGES).forEach(key => disableDocumentsMode(key, reasonKey));
}

function enableDocumentsMode(key) {
    const btn = documentsModeButton(key);
    if (!btn) return;
    btn.disabled = false;
    btn.removeAttribute('title');
    btn.setAttribute('data-tooltip', GLYPH_LABELS['文']);
}

// chat.html shows a language line only to an account holding that line's noam profile
// (studyLang and refLang both match). `present` maps LANGUAGES keys to profile ids;
// null means "unknown" (noam unreachable, signed out), which shows every line rather
// than locking the user out over an outage. index.html, the open admin page, never hides.
function applyCoachVisibility(present) {
    document.querySelectorAll('.language-line[data-language]').forEach(line => {
        line.hidden = authRequired && !!present && !present[line.dataset.language];
    });
}

// The signed-in account's profile id per LANGUAGES key, from noam's GET /me ({} on a
// 404: noam knows no such user, so it has no profile). Throws on any other failure.
async function fetchOwnProfiles(baseUrl) {
    const meResp = await noamFetch(`${baseUrl}/me`, {}, { scoped: true });
    if (meResp.status === 404) return {};
    if (!meResp.ok) throw new Error(`HTTP ${meResp.status}`);
    const me = await meResp.json();
    const list = (me && me.profiles) || [];
    const profiles = {};
    Object.values(LANGUAGES).forEach(l => {
        const profile = list.find(p => p.studyLang === l.noamLang && p.refLang === l.refLang);
        if (profile) profiles[l.key] = profile.profileId;
    });
    return profiles;
}

// Availability probe: never allowed to throw/reject past this function, and never
// allowed to block 語/字 — it only ever flips each line's 文 button and, on chat.html,
// whether the line shows at all.
// A sign-in or sign-out mid-probe supersedes it: its result belongs to the
// previous account, so it is dropped rather than written over the new one's.
async function probeNoamAvailability() {
    const generation = noamProbeGeneration;
    const superseded = () => generation !== noamProbeGeneration;
    const unavailable = () => {
        if (superseded()) return;
        disableAllDocumentsModes('noamUnavailable');
        applyCoachVisibility(null);
    };
    try {
        // chat.html reads the signed-in user's own noam data (token-scoped /me routes),
        // so the probe waits for the session; index.html stays anonymous.
        if (authRequired) await auth.ready();
        const configResp = await fetch(`${API_URL}/noam/config`);
        if (!configResp.ok) { unavailable(); return; }
        const config = await configResp.json();
        if (!config || !config.baseUrl) { unavailable(); return; }

        let profiles = {};
        if (authRequired) {
            profiles = await fetchOwnProfiles(config.baseUrl);
            if (superseded()) return;
            applyCoachVisibility(profiles);
        } else {
            const legacy = config.profiles || {};
            Object.values(LANGUAGES).forEach(l => { if (legacy[l.noamLang]) profiles[l.key] = legacy[l.noamLang]; });
        }
        noamConfig = { baseUrl: config.baseUrl, profiles, scoped: authRequired };

        await Promise.all(Object.values(LANGUAGES).map(async l => {
            if (!profiles[l.key]) {
                if (!superseded()) disableDocumentsMode(l.key, authRequired ? 'noamNoProfile' : 'noamUnavailable');
                return;
            }
            const probeResp = await fetch(`${config.baseUrl}/documents?language=${l.noamLang}`).catch(() => null);
            if (superseded()) return;
            if (probeResp && probeResp.ok) enableDocumentsMode(l.key);
            else disableDocumentsMode(l.key, 'noamUnavailable');
        }));
    } catch {
        unavailable();
    }
}

// Mode shell: clears the chat pane and renders the Documentos/Cola tab bar with
// an empty #noamPanel content area below it. T07/T08 fill in the actual content
// per tab; this task only wires the shell and the tab-switch bookkeeping.
function enterNoamSetup() {
    resetToSetup();
    activeSetup = 'noam';

    const shell = document.createElement('div');
    shell.className = 'noam-shell';

    const tabs = document.createElement('div');
    tabs.className = 'noam-tabs';

    const panel = document.createElement('div');
    panel.id = 'noamPanel';
    panel.className = 'noam-panel';

    const docsTab = noamTabButton(t('documentsTab'), 'documentos', panel, tabs);
    const queueTab = noamTabButton(t('queueTab'), 'cola', panel, tabs);
    tabs.appendChild(docsTab);
    tabs.appendChild(queueTab);
    shell.appendChild(tabs);
    shell.appendChild(panel);
    chatMessages.appendChild(shell);

    noamTabsEl = tabs;
    switchNoamTab(noamLastActiveTab, panel);
}

function noamTabButton(label, tabId, panel, tabs) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'noam-tab';
    btn.dataset.tab = tabId;
    btn.textContent = label;
    btn.addEventListener('click', () => switchNoamTab(tabId, panel));
    return btn;
}

// Shared by tab-button clicks and Cola's back arrow (T08): both need to flip the
// active tab pixel, remember it for the next enterNoamSetup, and rebuild the panel.
function switchNoamTab(tabId, panel) {
    noamLastActiveTab = tabId;
    if (noamTabsEl) noamTabsEl.querySelectorAll('.noam-tab').forEach(b => b.classList.toggle('active', b.dataset.tab === tabId));
    panel.dataset.activeTab = tabId;
    activateNoamTab(tabId, panel);
}

// ── T07: Documentos tab — list + upload ──────────────────────────
// Everything below fills #noamPanel when the Documentos tab is active.
// openStudyItems() is a stub here — T09 implements its body.

const NOAM_MAX_FILE_SIZE = 32 * 1024 * 1024; // 33,554,432 bytes — mirrors noam's multipart limit (see T01)

let noamDocuments = null;     // last fetched array of documents, or null before the first successful fetch
let noamDocContent = null;    // the swappable content area inside the Documentos tab (list / empty / error state)
let noamDropError = null;     // the live inline drop-error slot, replaced whenever the tab is rebuilt
let noamFetchSeq = 0;         // generation counter — only the newest list fetch is allowed to render
let noamModalBackdrop = null; // currently-open upload modal, or null
let noamUploadInFlight = false; // holds the upload modal open while its POST is pending

// Tab-switch dispatcher: called both on first entering the noam shell and on every
// Documentos/Cola click. Closes any open modal so switching tabs never leaves one
// stranded, flushes any pending study-list marks so switching tabs can't silently
// drop triage the same way Back already guards against, then rebuilds the panel for
// the newly active tab.
function activateNoamTab(tabId, panel) {
    closeUploadModal();
    closeConfirmModal();
    flushStudyMarksInBackground();
    if (tabId === 'documentos') {
        renderDocumentosTab(panel);
    } else {
        noamDocContent = null;
        noamDropError = null;
        renderColaTab(panel);
    }
}

// Builds the Documentos tab: toolbar (Subir documento / Actualizar) + drop zone + list,
// then kicks off the first fetch. Rebuilt from scratch every time the tab is (re)entered.
function renderDocumentosTab(panel) {
    panel.innerHTML = '';

    const toolbar = document.createElement('div');
    toolbar.className = 'noam-toolbar';

    const uploadBtn = document.createElement('button');
    uploadBtn.type = 'button';
    uploadBtn.className = 'topic-button';
    uploadBtn.textContent = t('uploadDocument');
    uploadBtn.addEventListener('click', openUploadModal);

    const refreshBtn = document.createElement('button');
    refreshBtn.type = 'button';
    refreshBtn.className = 'topic-button';
    refreshBtn.textContent = t('refresh');
    refreshBtn.addEventListener('click', () => fetchAndRenderDocuments());

    toolbar.appendChild(uploadBtn);
    toolbar.appendChild(refreshBtn);

    const dropError = document.createElement('div');
    dropError.className = 'noam-inline-error';
    dropError.hidden = true;
    noamDropError = dropError;

    const gridHost = document.createElement('div');
    gridHost.className = 'noam-doc-grid-host';

    const content = document.createElement('div');
    content.className = 'noam-doc-content';
    noamDocContent = content;
    gridHost.appendChild(content);

    panel.appendChild(toolbar);
    panel.appendChild(dropError);
    panel.appendChild(gridHost);

    setupNoamDropZone(gridHost);
    fetchAndRenderDocuments();
}

// Shared fetch: populates noamDocuments and re-renders, or shows the error+Reintentar
// state on any failure. `silent` marks a background refresh (the one fired right after a
// successful upload): it skips the loading placeholder AND leaves the last good render in
// place on failure, so a blip can't blank out the optimistic row it was meant to reconcile.
// Every call takes a generation number so a slow response can never overwrite a newer one.
async function fetchAndRenderDocuments({ silent = false } = {}) {
    if (!noamDocContent) return;
    if (!silent) noamDocContent.innerHTML = `<p class="muted">${t('loadingDocuments')}</p>`;
    const seq = ++noamFetchSeq;
    // The 文 button starts out enabled, so the tab can be entered while the availability
    // probe is still in flight — wait for it rather than declaring noam down for good.
    await noamProbe;
    if (seq < noamFetchSeq) return;
    if (!noamConfig || !noamConfig.baseUrl) {
        if (!silent) renderDocError(t('noamUnavailableError'));
        return;
    }
    try {
        const resp = await fetch(`${noamConfig.baseUrl}/documents?language=${lang().noamLang}`);
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        const docs = await resp.json();
        if (seq < noamFetchSeq) return;
        noamDocuments = Array.isArray(docs) ? docs : [];
        renderDocGrid();
    } catch {
        if (seq < noamFetchSeq) return;
        if (!silent) renderDocError();
    }
}

function renderDocError(message) {
    if (!noamDocContent) return;
    noamDocContent.innerHTML = '';
    const wrap = document.createElement('div');
    wrap.className = 'noam-error';
    const msg = document.createElement('p');
    msg.textContent = message || t('documentsLoadFailed');
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.className = 'topic-button';
    retry.textContent = t('retry');
    retry.addEventListener('click', () => fetchAndRenderDocuments());
    wrap.appendChild(msg);
    wrap.appendChild(retry);
    noamDocContent.appendChild(wrap);
}

function renderDocGrid() {
    if (!noamDocContent) return;
    noamDocContent.innerHTML = '';
    if (!noamDocuments || noamDocuments.length === 0) {
        const empty = document.createElement('p');
        empty.className = 'muted';
        empty.textContent = t('noDocuments');
        noamDocContent.appendChild(empty);
        return;
    }
    const sorted = [...noamDocuments].sort((a, b) => docTime(b) - docTime(a));
    const grid = document.createElement('div');
    grid.className = 'topic-grid noam-doc-grid';
    sorted.forEach(doc => grid.appendChild(buildDocRow(doc)));
    noamDocContent.appendChild(grid);
}

// Returns the grid ITEM — a wrapper around the card button, not the button itself.
// The dustbin has to be a sibling of that button rather than a child: nesting one
// button inside another is invalid HTML (browsers unnest it), and the card button is
// `disabled` for every non-EXTRACTED document, which would swallow clicks aimed at a
// nested child. A still-processing or FAILED document is exactly the one worth
// dropping, so its dustbin must stay live while its card stays dead.
function buildDocRow(doc) {
    const isExtracted = doc.status === 'EXTRACTED';
    const card = document.createElement('div');
    card.className = 'noam-doc-card';

    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'topic-button noam-doc-row';
    if (!isExtracted) btn.classList.add('noam-doc-disabled');
    btn.disabled = !isExtracted;

    const title = document.createElement('span');
    title.className = 'noam-doc-title';
    title.textContent = doc.title || t('untitled');

    const chip = document.createElement('span');
    chip.className = 'noam-status-chip';
    chip.dataset.status = doc.status;
    chip.textContent = t('docStatus')[doc.status] || (doc.status || '').toLowerCase();

    const date = document.createElement('span');
    date.className = 'noam-doc-date muted';
    date.textContent = formatNoamDate(doc.createdAt);

    btn.appendChild(title);
    btn.appendChild(chip);
    btn.appendChild(date);

    if (isExtracted) btn.addEventListener('click', () => openStudyItems(doc.id, doc.title));

    const del = noamTrashButton('noam-doc-delete', t('deleteDocument'));
    del.addEventListener('click', () => confirmDeleteDocument(doc, () => {
        // Drop the card at once, then let the regular (silent) refresh reconcile
        // against noam's own list — the same optimistic idiom as a fresh upload.
        noamDocuments = (noamDocuments || []).filter(d => d.id !== doc.id);
        renderDocGrid();
        fetchAndRenderDocuments({ silent: true });
    }));

    card.appendChild(btn);
    card.appendChild(del);
    return card;
}

// The dustbin pictogram, same 24-grid outline script.js uses for a conversation row,
// so both delete affordances in the app read as the same control.
function noamTrashButton(className, label) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = `icon-button ${className}`;
    btn.title = label;
    btn.setAttribute('aria-label', label);
    btn.innerHTML = `
        <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
            <polyline points="3 6 5 6 21 6"></polyline>
            <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"></path>
            <path d="M10 11v6"></path><path d="M14 11v6"></path>
            <path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"></path>
        </svg>`;
    return btn;
}

// Both entry points (grid card, study-list header) funnel through here so the wording,
// the busy state and the failure handling are identical wherever the dustbin is clicked.
// `afterDelete` only ever runs once noam has actually answered 204.
function confirmDeleteDocument(doc, afterDelete) {
    openConfirmModal({
        title: t('deleteDocument'),
        message: t('deleteDocumentMessage', doc.title || t('untitled')),
        confirmLabel: t('deleteLabel'),
        busyLabel: t('deleteBusyLabel'),
        onConfirm: async () => {
            await deleteNoamDocument(doc.id);
            afterDelete();
        },
    });
}

// Browser-direct, like the upload POST beside it: the delete carries no userId, so it
// has nothing for the coach-web detour to keep out of the browser. noam answers 204 on
// success, 404 if it is already gone, and 409 while its ingestion job is still running —
// that last one is a routine outcome, which is why the caller keeps the modal up.
async function deleteNoamDocument(documentId) {
    await noamProbe;
    if (!noamConfig || !noamConfig.baseUrl) throw new Error(t('noamUnavailableError'));
    const resp = await fetch(`${noamConfig.baseUrl}/documents/${documentId}`, { method: 'DELETE' });
    if (!resp.ok) {
        const err = await resp.json().catch(() => ({}));
        throw new Error(err.error || err.message || t('deleteFailed', resp.status));
    }
}

// A missing or unparseable createdAt would make the sort comparator return NaN, which
// leaves the whole array in an arbitrary order rather than just misplacing the bad row.
// Sorting such rows oldest (0) keeps the rest of the list reliably newest-first.
function docTime(doc) {
    const t = new Date(doc.createdAt).getTime();
    return Number.isNaN(t) ? 0 : t;
}

function formatNoamDate(iso) {
    const d = new Date(iso);
    if (isNaN(d.getTime())) return iso || '';
    return d.toLocaleDateString(lang().locale, { day: '2-digit', month: '2-digit', year: 'numeric' });
}

// ── T09: Study-item list (triage a document's unknown words) ─────
// Shared list component: renders checkbox/conocida/ignorar rows into #noamPanel
// and owns the Proceed flow. Paging belongs to the caller via `loadPage` — T08's
// Cola tab has no offset, so it reuses this with paging:false.

const NOAM_STUDY_LIMIT = 50;

let noamStudyEntries = null; // Map<lexemeId, {item, checked, mark, rowEl, checkboxEl, knownBtn, ignoreBtn}>
let noamStudyState = null;   // {loadPage, offset, exhausted, loading, paging} for the open list, or null
let noamMarksFlush = Promise.resolve(); // the most recent background marks flush; always settles, never rejects

function openStudyItems(documentId, title) {
    const backToGrid = () => {
        flushStudyMarksInBackground();
        renderDocumentosTab(document.getElementById('noamPanel'));
    };
    renderNoamItemList(document.getElementById('noamPanel'), {
        title,
        onBack: backToGrid,
        // Deleting the document the open list came from leaves nothing to show, so the
        // same teardown Back uses doubles as the success path: the marks made before
        // the delete are about lexemes, which outlive the document, so they still flush.
        onDelete: () => confirmDeleteDocument({ id: documentId, title }, backToGrid),
        paging: true,
        loadPage: (offset) => fetchDocumentStudyItems(documentId, offset),
    });
}

// Normalises noam's StudyItem shape into the {lexemeId, term, gloss} triple (term in the
// language studied, gloss in the reference one) the row renderer, the marks flush and
// the 字 quiz hand-off all share — the item shape /api/<language>/words/seed takes.
const toStudyItem = it => ({ lexemeId: it.lexeme.id, term: it.lexeme.displayText, gloss: it.translation });

async function fetchDocumentStudyItems(documentId, offset) {
    await noamProbe;
    if (!noamConfig || !noamConfig.baseUrl) throw new Error(t('noamUnavailableError'));
    const path = noamScoped() ? `/me/documents/${documentId}/study-items` : `/documents/${documentId}/study-items`;
    const url = `${noamConfig.baseUrl}${path}` +
        `?profileId=${noamProfileId()}&limit=${NOAM_STUDY_LIMIT}&offset=${offset}`;
    const resp = await noamFetch(url, {}, { scoped: noamScoped() });
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    const data = await resp.json();
    const items = Array.isArray(data.items) ? data.items : [];
    return items.map(toStudyItem);
}

function renderNoamItemList(panel, { title, onBack, onDelete, loadPage, paging, emptyMessage }) {
    panel.innerHTML = '';
    noamStudyEntries = new Map();
    noamStudyState = {
        loadPage, offset: 0, exhausted: false, loading: false, paging: !!paging,
        emptyMessage: emptyMessage || t('noNewWords'),
        // Marks are flushed under the language they were made in, even when the flush
        // runs after another line has been put in front.
        language: lang().noamLang,
    };

    const header = document.createElement('div');
    header.className = 'noam-study-header';
    const backBtn = document.createElement('button');
    backBtn.type = 'button';
    backBtn.className = 'icon-button noam-study-back';
    backBtn.setAttribute('aria-label', t('back'));
    backBtn.textContent = '←';
    backBtn.addEventListener('click', onBack);
    const heading = document.createElement('h3');
    heading.className = 'noam-study-title';
    heading.textContent = title || '';
    header.appendChild(backBtn);
    header.appendChild(heading);
    // Sits immediately after the title rather than floating at the far right of a wide
    // panel, so it reads as acting on the name beside it. Omitted entirely for the Cola
    // tab, whose list is the profile's queue and has no document to delete.
    if (onDelete) {
        const del = noamTrashButton('noam-study-delete', t('deleteDocument'));
        del.addEventListener('click', onDelete);
        header.appendChild(del);
    }

    const toolbar = document.createElement('div');
    toolbar.className = 'noam-study-toolbar';
    const selectAllBtn = document.createElement('button');
    selectAllBtn.type = 'button';
    selectAllBtn.className = 'topic-button';
    selectAllBtn.textContent = t('selectAll');
    // A one-shot "check every untriaged row" action rather than a synced tri-state
    // checkbox — simpler, and marked rows are deliberately left alone so a mark
    // decision already made isn't silently overridden.
    selectAllBtn.addEventListener('click', () => {
        noamStudyEntries.forEach(entry => {
            if (entry.mark) return;
            entry.checked = true;
            entry.checkboxEl.checked = true;
        });
    });
    toolbar.appendChild(selectAllBtn);

    const list = document.createElement('div');
    list.className = 'noam-study-list';

    const errorEl = document.createElement('div');
    errorEl.className = 'noam-inline-error';
    errorEl.hidden = true;

    const proceedBtn = document.createElement('button');
    proceedBtn.type = 'button';
    proceedBtn.className = 'topic-button noam-study-proceed';
    proceedBtn.textContent = t('proceed');
    proceedBtn.addEventListener('click', () => proceedStudyItems(proceedBtn, errorEl, list));

    panel.appendChild(header);
    panel.appendChild(toolbar);
    panel.appendChild(list);
    panel.appendChild(errorEl);
    panel.appendChild(proceedBtn);

    if (paging) {
        list.addEventListener('scroll', () => {
            if (list.scrollTop + list.clientHeight >= list.scrollHeight - 80) loadNextStudyPage(list);
        });
    }

    loadNextStudyPage(list);
}

// Fetches the next page and appends its rows. Serves the very first page too
// (offset starts at 0), so both the paging (documents) and single-shot (queue)
// callers drive through the same path. `state !== noamStudyState` after an await
// means renderNoamItemList ran again in the meantime (a different document, or a
// tab switch that goes through it) — the fetch landed for a list nobody shows
// any more, so its result must not touch the current DOM.
async function loadNextStudyPage(list) {
    const state = noamStudyState;
    if (!state || state.loading || state.exhausted) return;
    state.loading = true;
    if (state.offset === 0) list.innerHTML = `<p class="muted">${t('loadingWords')}</p>`;
    try {
        // Both item sources are derived from the very lexeme states a tab switch
        // may have just flushed in the background, and that POST detours through
        // coach-web while these GETs go browser-direct to noam — so without this
        // the read wins the race and re-lists words the user already triaged. The
        // "Cargando…" placeholder is already up, so the wait costs no pixels.
        await noamMarksFlush;
        const items = await state.loadPage(state.offset);
        if (state !== noamStudyState) return;
        if (state.offset === 0) list.innerHTML = '';
        items.forEach(item => addStudyRow(list, item));
        state.offset += items.length;
        if (!state.paging || items.length < NOAM_STUDY_LIMIT) state.exhausted = true;
        updateStudyEmptyState(list);
    } catch (err) {
        if (state !== noamStudyState) return;
        // Stops automatic (scroll-triggered) retries; the button below retries
        // explicitly. On a first-page failure this replaces the "Cargando…"
        // placeholder; on a later page it's appended below the rows already
        // loaded, so a mid-scroll blip never wipes what's already on screen.
        state.exhausted = true;
        if (state.offset === 0) list.innerHTML = '';
        const wrap = document.createElement('div');
        wrap.className = 'noam-error';
        const msg = document.createElement('p');
        msg.textContent = err.message ? humanizeNoamError(err) : t('wordsLoadFailed');
        const retry = document.createElement('button');
        retry.type = 'button';
        retry.className = 'topic-button';
        retry.addEventListener('click', () => { wrap.remove(); state.exhausted = false; loadNextStudyPage(list); });
        retry.textContent = t('retry');
        wrap.appendChild(msg);
        wrap.appendChild(retry);
        list.appendChild(wrap);
    } finally {
        state.loading = false;
    }
}

// Keeps the "no words" placeholder in sync with `noamStudyEntries`: removes any
// stale one before deciding whether to show a fresh one, so it can never linger
// after Proceed empties the list and a later page then repopulates it.
function updateStudyEmptyState(list) {
    const existing = list.querySelector('.noam-study-empty');
    if (existing) existing.remove();
    if (noamStudyEntries.size === 0) {
        const empty = document.createElement('p');
        empty.className = 'muted noam-study-empty';
        empty.textContent = (noamStudyState && noamStudyState.emptyMessage) || t('noNewWords');
        list.appendChild(empty);
    }
}

function addStudyRow(list, item) {
    const row = document.createElement('div');
    row.className = 'word-row noam-study-row';

    const checkbox = document.createElement('input');
    checkbox.type = 'checkbox';
    checkbox.className = 'noam-study-check';
    checkbox.setAttribute('aria-label', t('studyWord', item.term));

    const term = document.createElement('span');
    term.className = 'noam-study-spanish';
    term.textContent = item.term;

    const gloss = document.createElement('span');
    gloss.className = 'word-english';
    gloss.textContent = item.gloss;

    const knownBtn = document.createElement('button');
    knownBtn.type = 'button';
    knownBtn.className = 'topic-button noam-mark-btn noam-mark-known';
    knownBtn.textContent = t('markKnown');

    const ignoreBtn = document.createElement('button');
    ignoreBtn.type = 'button';
    ignoreBtn.className = 'topic-button noam-mark-btn noam-mark-ignore';
    ignoreBtn.textContent = t('markIgnored');

    const entry = { item, checked: false, mark: null, rowEl: row, checkboxEl: checkbox, knownBtn, ignoreBtn };

    // The checkbox and the marks contradict each other: checking it after a mark
    // clears the mark, and marking (below) unchecks the box.
    checkbox.addEventListener('change', () => {
        entry.checked = checkbox.checked;
        if (entry.checked && entry.mark) setStudyMark(entry, null);
    });
    knownBtn.addEventListener('click', () => setStudyMark(entry, entry.mark === 'KNOWN' ? null : 'KNOWN'));
    ignoreBtn.addEventListener('click', () => setStudyMark(entry, entry.mark === 'IGNORED' ? null : 'IGNORED'));

    row.appendChild(checkbox);
    row.appendChild(term);
    row.appendChild(gloss);
    row.appendChild(knownBtn);
    row.appendChild(ignoreBtn);
    list.appendChild(row);

    noamStudyEntries.set(item.lexemeId, entry);
}

function setStudyMark(entry, mark) {
    entry.mark = mark;
    entry.knownBtn.classList.toggle('active', mark === 'KNOWN');
    entry.ignoreBtn.classList.toggle('active', mark === 'IGNORED');
    if (mark) {
        entry.checked = false;
        entry.checkboxEl.checked = false;
    }
}

// Proceed: flush marks first (so a 502 never silently drops triage), then hand the
// checked items to the 字 quiz. Marks stay in `noamStudyEntries` until the flush
// actually succeeds, so re-clicking after a failure retries the same payload.
async function proceedStudyItems(proceedBtn, errorEl, list) {
    errorEl.hidden = true;
    errorEl.innerHTML = '';

    const { known, ignored } = pendingStudyMarks();
    const checkedItems = [];
    noamStudyEntries.forEach(entry => { if (entry.checked) checkedItems.push(entry.item); });

    if (known.length === 0 && ignored.length === 0 && checkedItems.length === 0) return;

    proceedBtn.disabled = true;
    const language = noamStudyState.language;
    try {
        if (known.length > 0) await postNoamLexemeStates(known, 'KNOWN', language);
        if (ignored.length > 0) await postNoamLexemeStates(ignored, 'IGNORED', language);
    } catch (err) {
        showStudyListError(errorEl, humanizeNoamError(err),
            () => proceedStudyItems(proceedBtn, errorEl, list));
        return;
    } finally {
        // Restored on every exit, the quiz hand-off included: the stub (and later a
        // throwing T10) would otherwise leave Continuar dead with the list still up.
        proceedBtn.disabled = false;
    }

    noamStudyEntries.forEach((entry, lexemeId) => {
        if (entry.mark) {
            entry.rowEl.remove();
            noamStudyEntries.delete(lexemeId);
        }
    });

    if (checkedItems.length === 0) {
        updateStudyEmptyState(list);
        // Removing rows can leave the list too short to scroll, and the scroll is the
        // only thing that ever asks for another page — so top it up from here instead.
        loadNextStudyPage(list);
        return;
    }

    // /seed 400s the whole batch on a blank gloss, so untranslated items are
    // dropped before the request goes out. When that leaves nothing, say so here —
    // startWordQuizFromNoam has no error slot to report into and would just return,
    // leaving Continuar looking dead with the selection still checked.
    const translated = checkedItems.filter(it => it.gloss && it.gloss.trim());
    if (translated.length === 0) {
        showStudyListError(errorEl, t('noTranslation'));
        return;
    }

    startWordQuizFromNoam(translated);
}

// The marks waiting to be flushed, split by state. Shared by Proceed (which awaits
// them and only then drops the rows) and Back (which fires them off and leaves).
function pendingStudyMarks() {
    const known = [];
    const ignored = [];
    noamStudyEntries.forEach(entry => {
        if (entry.mark === 'KNOWN') known.push(entry.item.lexemeId);
        else if (entry.mark === 'IGNORED') ignored.push(entry.item.lexemeId);
    });
    return { known, ignored };
}

// Leaving the list must not block on the network, so the flush goes out unawaited:
// navigation stays instant at the cost of losing the marks if the POST fails. Clearing
// noamStudyEntries afterwards makes this idempotent: activateNoamTab now calls it on
// every tab switch, and a stale list from a prior visit must not get re-flushed each time.
// Both globals are cleared together: noamStudyState alone is what loadNextStudyPage's
// staleness guard compares against, so leaving it installed would wave a page that
// landed after the teardown straight through into the nulled entries map.
function flushStudyMarksInBackground() {
    if (!noamStudyEntries) return;
    const { known, ignored } = pendingStudyMarks();
    const language = noamStudyState && noamStudyState.language;
    const sent = [];
    if (known.length > 0) sent.push(postNoamLexemeStates(known, 'KNOWN', language));
    if (ignored.length > 0) sent.push(postNoamLexemeStates(ignored, 'IGNORED', language));
    // Chained onto the flush before it rather than replacing it: a list rendered
    // since that flush has no marks of its own, so its sent[] is empty and settles
    // at once — a read waiting only on that would stop waiting for a POST still on
    // the wire. allSettled both handles the rejections (nothing else awaits these)
    // and gives the next study-item read something to wait on that can never reject.
    noamMarksFlush = Promise.allSettled([noamMarksFlush, ...sent]);
    noamStudyEntries = null;
    noamStudyState = null;
}

// `language` is the studyLang code (es/en) the server picks the noam profile by.
async function postNoamLexemeStates(lexemeIds, state, language = lang().noamLang) {
    const resp = await apiFetch('/noam/lexeme-states', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ lexemeIds, state, language }),
    });
    if (!resp.ok) {
        const err = await resp.json().catch(() => ({}));
        throw new Error(err.message || t('saveFailed', resp.status));
    }
}

// onRetry is optional: a failed network call gets a Reintentar button, but a
// selection that simply has nothing to send would only repeat itself, so that
// caller omits it and the message alone tells the user what to change.
function showStudyListError(errorEl, message, onRetry) {
    errorEl.innerHTML = '';
    errorEl.hidden = false;
    const p = document.createElement('p');
    p.textContent = message;
    errorEl.appendChild(p);
    if (!onRetry) return;
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.className = 'topic-button';
    retry.textContent = t('retry');
    retry.addEventListener('click', onRetry);
    errorEl.appendChild(retry);
}

// ── T08: Cola tab — the profile's spaced-repetition study queue ──
// Second source of study items: instead of a document's unknown words, it's
// "words this profile is due to review", straight from noam's scheduler. Reuses
// T09's renderNoamItemList/loadPage seam with paging:false (the endpoint has no
// offset), so the row rendering, marks and Proceed hand-off are identical.

function renderColaTab(panel) {
    renderNoamItemList(panel, {
        title: t('queueTab'),
        onBack: () => switchNoamTab('documentos', panel),
        paging: false,
        loadPage: fetchQueueStudyItems,
        emptyMessage: t('noDueWords'),
    });
}

// Normalises noam's study-queue entry ({lexeme, state, translation}) into the
// same {lexemeId, term, gloss} triple fetchDocumentStudyItems produces.
async function fetchQueueStudyItems() {
    await noamProbe;
    if (!noamConfig || !noamConfig.baseUrl) throw new Error(t('noamUnavailableError'));
    const path = noamScoped() ? '/me/profiles' : '/profiles';
    const url = `${noamConfig.baseUrl}${path}/${noamProfileId()}/study-queue?limit=${NOAM_STUDY_LIMIT}`;
    const resp = await noamFetch(url, {}, { scoped: noamScoped() });
    if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
    const data = await resp.json();
    const items = Array.isArray(data) ? data : [];
    return items.map(toStudyItem);
}

// ── T10: seed the 字 quiz from the noam study-item selection ──────
// Mints a set via /seed (no LLM call) from the checked {lexemeId, term, gloss}
// triples, then hands off to the same buildWordCheck/checkWords the hand-typed 字
// quiz uses — a 文-sourced set is indistinguishable in the DOM. The quiz prompts with
// the gloss (`prompt`) and expects the term (`answer`).

// Map<responseAnswer, {lexemeId, term, gloss}[]> for the active 文-sourced set,
// or null when the open 字 quiz (if any) was hand-typed/LLM-translated. A multimap,
// not a single-valued map: two different lexemes can share a surface form
// (vino, como, bajo, sobre — real Spanish homographs), so a plain Map keyed by
// term would let one overwrite the other's cache entry. Consulted (and drained
// per-lookup via shift()) by the patched retryMissedInWords below, and cleared by
// the patched setLanguageMode.
let noamWordSource = null;

async function startWordQuizFromNoam(items) {
    // /seed rejects the whole batch if any item has a blank gloss (noam study
    // items can be untranslated), and by the time that happens the checked
    // selection is already gone from the study list — so drop those items here,
    // before the request goes out, instead of losing the whole selection to a 400.
    items = (items || []).filter(it => it.gloss && it.gloss.trim());
    if (items.length === 0) return;
    chatInput.disabled = true;
    sendButton.disabled = true;
    attachButton.disabled = true;
    // The 語/字/文 glyphs aren't composer controls, but a click here would run
    // selectLanguageMode synchronously and then get stomped when this fetch resolves
    // (setLanguageMode('words') + resetToSetup()) — so disable them (every line's) for
    // the duration too.
    const glyphButtons = [...document.querySelectorAll('.language-mode-toggle .mode-btn')];
    glyphButtons.forEach(b => { b.disabled = true; });

    const loadingMessage = createLoadingMessage();
    chatMessages.appendChild(loadingMessage);
    chatMessages.scrollTop = chatMessages.scrollHeight;

    try {
        const resp = await apiFetch(`/${lang().key}/words/seed`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ items }),
        });
        const data = await resp.json().catch(() => ({}));
        if (!resp.ok) throw new Error(data.message || 'Error seeding word set');
        loadingMessage.remove();
        // The glyph toggle still reads 文 (documents mode) at this point — flip it to
        // 字 so the quiz looks and behaves like a normal one: without this, clicking 字
        // while this quiz is showing would treat it as a fresh mode switch instead of a
        // no-op and blow the quiz away into the paste-words screen.
        setLanguageMode('words');
        resetToSetup();
        activeSetup = null;
        cacheNoamWordSource(items, data.items);
        buildWordCheck(data.setId, data.items);
    } catch (err) {
        loadingMessage.remove();
        addError(err);
    } finally {
        chatInput.disabled = false;
        sendButton.disabled = false;
        attachButton.disabled = false;
        glyphButtons.forEach(b => { b.disabled = false; });
    }
}

// Mirrors Text.stripEdges (coach-core): trims leading/trailing non-letter characters
// so a request's term matches the /seed response's edge-stripped answer.
function stripEdges(s) {
    return s.replace(/^[^\p{L}]+|[^\p{L}]+$/gu, '');
}

// The /seed response edge-strips each answer (Text.stripEdges), so it can differ from
// the raw noam displayText sent in as the term. Key the cache by the RESPONSE's
// answer — that's also what /check later echoes back in results[].answer — and
// recover the matching lexemeId via the (locally edge-stripped) request term.
// Keying by term rather than gloss matters: two study items routinely share a
// gloss (saber/conocer → "to know"), and a plain Map keyed by gloss would
// collapse them, silently reporting both duplicate-gloss words' grades to one lexeme.
// Both byTerm and noamWordSource are multimaps (arrays per key), not single-valued
// Maps: two lexemes can also share the same surface form (homographs), and a
// plain Map.set would let the second overwrite the first here too. Within one such
// key, position cannot be used to pair request to response: the /seed controller
// shuffles the pairs before responding, so the two are same-length but NOT same-order.
// The gloss is what separates homograph twins ("wine" vs "he came" for vino) and /seed
// echoes it back untouched as the prompt, so match on it and fall back to the oldest
// queued entry when it doesn't resolve — a wrong pairing here would report one
// lexeme's SRS grade to the other on the next re-seeded pass.
function cacheNoamWordSource(requestItems, responseItems) {
    const byTerm = new Map();
    requestItems.forEach(it => {
        const key = stripEdges(it.term);
        if (!byTerm.has(key)) byTerm.set(key, []);
        byTerm.get(key).push(it);
    });
    noamWordSource = new Map();
    responseItems.forEach(respItem => {
        const queue = byTerm.get(respItem.answer);
        if (!queue || queue.length === 0) return;
        const match = queue.findIndex(it => it.gloss === respItem.prompt);
        const [src] = queue.splice(match >= 0 ? match : 0, 1);
        if (!noamWordSource.has(respItem.answer)) noamWordSource.set(respItem.answer, []);
        noamWordSource.get(respItem.answer).push({ lexemeId: src.lexemeId, term: respItem.answer, gloss: respItem.prompt });
    });
}

// Hook #1: while a 文-sourced quiz is active, "De nuevo 字" and the missed-words
// "字" button (both call this) must re-seed via /seed instead of translateWords'
// LLM call, so every graded pass keeps reporting to noam. A hand-typed 字 quiz never
// populates noamWordSource, so it always falls through to the original behaviour.
const retryMissedInWordsViaLlm = retryMissedInWords;
retryMissedInWords = function (words) {
    if (noamWordSource) {
        // Require every missed word to be in the cache: a partial hit would silently
        // drop the cache-miss words from the redrill instead of falling back for them.
        // .shift() (not .get()) so that if the missed list contains the same surface
        // form twice (two homograph twins both missed), each occurrence drains a
        // different queued lexemeId instead of both resolving to the same one.
        const items = words.map(w => { const q = noamWordSource.get(w); return q && q.shift(); }).filter(Boolean);
        if (items.length === words.length) {
            setCoachRadio(activeLanguage);
            setLanguageMode('words');
            startWordQuizFromNoam(items);
            return;
        }
    }
    retryMissedInWordsViaLlm(words);
};

// Hook #2: clear on leaving 字 mode entirely (→ 語 or 文). Guard on `mode !== 'words'`
// rather than clearing unconditionally: selectLanguageMode (script.js) always calls
// setLanguageMode('words') itself, synchronously, right before dispatching to
// retryMissedInWords whenever pendingMissedWords is still set and the glyph is
// re-clicked while already on 字 — an unconditional clear here would wipe the cache
// out from under that very call, before Hook #1 ever gets to read it (caught by hand:
// re-clicking 字 right after grading a noam quiz silently fell back to an LLM call).
// Staying in 'words' never needs a clear on its own — Hook #3 below clears whenever an
// LLM-backed quiz actually mints, which is the only event that makes the cache stale.
//
// The optional opts.preserveNoamSource escape hatch exists for exactly one caller:
// practiceMissed's "Practicar ... 語" detour (script.js), which sends the SAME missed
// words into a 語 sentence-practice conversation the user is expected to return from.
// Without it, openConversation's unconditional setLanguageMode('language') would wipe
// the cache before the round trip even completes, so the later 字 click could never
// report back to noam even though the words never actually changed. Every other
// caller (sidebar history clicks, the 文-unavailable fallback, etc.) omits opts and
// keeps clearing as before — only this one flow claims the words are still live.
const setLanguageModeBase = setLanguageMode;
setLanguageMode = function (mode, opts) {
    if (mode !== 'words' && !(opts && opts.preserveNoamSource)) noamWordSource = null;
    setLanguageModeBase(mode, opts);
};

// Hook #3: translateWords is the sole entry point for an LLM-backed 字 quiz — the
// fresh hand-typed paste, and Hook #1's own fallback when a missed word isn't in the
// cache. Clearing right here (rather than trying to catch every possible "the user
// moved on" event) means the cache can only ever go stale between one noam quiz and
// the next real LLM mint, never in between.
const translateWordsViaLlm = translateWords;
translateWords = function (words) {
    noamWordSource = null;
    return translateWordsViaLlm(words);
};

// ── T11: topic screen between the 字 results and 語 practice ─────
// The normal 字→語 hand-off (practiceMissed) is topic-less, but a 文-sourced quiz's
// vocabulary should get drilled through a chosen grammar structure, so this inserts
// a topic pick between the results screen and the sentence-practice chat.

// Renders the active language's topic grid (same fetch/cache/render enterLanguageSetup
// uses) into the chat pane, with a short explainer above it. Picking a topic starts
// the practice immediately — no separate confirm button.
async function chooseTopicThenPractice(words) {
    // Load the topics BEFORE handing over to enterTopicSetup, which clears the pane
    // up front and calls startNewChat() if its own fetch fails — that would take the
    // graded-results screen (and pendingMissedWords with it) down on a transient
    // /coaches/<language>/topics error, and those results are the only way back to the
    // words just graded. Fetching here leaves the results untouched on failure, and
    // passing the list as `cached` means enterTopicSetup's failure branch can't run.
    const key = activeLanguage;
    let topics = languageTopics[key];
    if (!topics) {
        try {
            topics = await fetchTopics(`/coaches/${key}/topics`);
        } catch (e) {
            addError(e);
            return;
        }
        languageTopics[key] = topics;
    }

    // This grid IS the 語 screen, so paint the glyph now rather than leaving it on 字
    // until openConversation flips it once a topic is picked. preserveNoamSource
    // because Hook #2 would otherwise clear the very cache this detour exists to
    // carry into 語 and back.
    setLanguageMode('language', { preserveNoamSource: true });
    // Nothing is selected on this grid, but selectedTopic can still hold a pick from
    // an earlier 語 setup — resetToSetup() (enterTopicSetup's teardown) only clears
    // pixels, not dispatch state. Left set, a typed message would sail past
    // sendMessage's "Elige un tema primero" guard and post a brand-new chat on a
    // topic the user never picked here, silently dropping the missed words. Cleared,
    // the guard asks for a topic. pendingMissedWords deliberately stays set: the 字
    // glyph should still re-quiz these same words from this screen.
    selectedTopic = null;

    await enterTopicSetup({
        welcome: t('pickTopicForMissed', `<span data-tooltip="${GLYPH_LABELS['語']}">語</span>`),
        setupName: 'language',
        endpoint: `/coaches/${key}/topics`,
        gridId: 'topicGrid',
        cached: topics,
        render: renderLanguageTopicSections,
        // preserveNoamSource: startCoachChat's openConversation call would otherwise
        // clear noamWordSource (Hook #2 below) the moment the practice chat opens,
        // the same loss practiceMissed's own preserveNoamSource already guards
        // against on its topic-less route into 語.
        onPick: (topic) => startCoachChat({
            message: words.join(', '),
            model: currentModel,
            effort: currentEffort,
            coachType: LANGUAGES[key].slug,
            topic,
        }, 'Failed to start practice', { preserveNoamSource: true },
        // On failure, land back on this same topic grid rather than startCoachChat's
        // default startNewChat() — that clears pendingMissedWords via resetSetupState,
        // and by this point enterTopicSetup has already replaced the graded-results
        // screen, so there'd be no way back to the missed words at all. languageTopics
        // is cached by now, so this redraw doesn't refetch.
        () => {
            pendingMissedWords = words;
            chooseTopicThenPractice(words);
        }),
    });
}

// Set only for the duration of one selectLanguageMode dispatch — see Hook #5.
let noamHandoff = null;

// Hook #4: practiceMissed is the one function both the results screen's "語" button
// and the glyph-toggle shortcut (selectLanguageMode) call to enter 語 — wrapping it
// once here routes both through the topic screen whenever the missed words came
// from noam, instead of patching each call site separately.
//
// The two callers disagree about ordering, hence noamHandoff: selectLanguageMode
// paints the mode (setLanguageMode → Hook #2 → noamWordSource = null) *before*
// dispatching here, so the glyph route arrives with the provenance already erased
// while the results-button route still has it. Hook #5 snapshots it across that
// paint and this restores it, because the words really are still noam's. A
// hand-typed 字 quiz has no noamWordSource to snapshot (Hook #3 cleared it at
// translate time), so it still falls straight through to topic-less practice.
const practiceMissedTopicless = practiceMissed;
practiceMissed = function (words) {
    const source = noamWordSource || noamHandoff;
    if (source) {
        noamWordSource = source;
        chooseTopicThenPractice(words);
        return;
    }
    practiceMissedTopicless(words);
};

// Hook #5: carry noamWordSource across selectLanguageMode's paint-then-dispatch, for
// Hook #4 above. Scoped to that one synchronous dispatch and cleared in a finally,
// so no later event can resurrect a provenance that legitimately went away — the
// reason this is a snapshot rather than a weaker clear in Hook #2.
const selectLanguageModeBase = selectLanguageMode;
selectLanguageMode = function (mode, key) {
    noamHandoff = noamWordSource;
    try {
        selectLanguageModeBase(mode, key);
    } finally {
        noamHandoff = null;
    }
};

// ── Drag-and-drop onto the grid ───────────────────────────────
// Mirrors setupDragAndDrop()'s visual idiom from script.js (dragCounter + .drop-overlay
// shown/hidden on dragenter/dragleave/drop) but scoped to the Documentos grid host
// instead of the chat composer, with its own overlay element and its own drop-error slot.

function setupNoamDropZone(gridHost) {
    let dragCounter = 0;
    const isFileDrag = e => e.dataTransfer?.types?.includes('Files');

    const overlay = document.createElement('div');
    overlay.className = 'drop-overlay';
    overlay.hidden = true;
    overlay.setAttribute('aria-hidden', 'true');
    overlay.innerHTML = `<span>⬇ ${t('dropToUpload')}</span><span class="drop-hint">.txt · .pdf · .epub · .html</span>`;
    gridHost.appendChild(overlay);

    const show = () => { gridHost.classList.add('drag-over'); overlay.hidden = false; };
    const hide = () => { gridHost.classList.remove('drag-over'); overlay.hidden = true; };

    gridHost.addEventListener('dragenter', (e) => {
        if (!isFileDrag(e)) return;
        e.preventDefault();
        if (++dragCounter === 1) show();
    });
    gridHost.addEventListener('dragleave', () => {
        dragCounter = Math.max(0, dragCounter - 1);
        if (dragCounter === 0) hide();
    });
    gridHost.addEventListener('dragover', (e) => { if (isFileDrag(e)) e.preventDefault(); });
    gridHost.addEventListener('drop', (e) => {
        e.preventDefault();
        dragCounter = 0;
        hide();
        const file = e.dataTransfer.files && e.dataTransfer.files[0];
        if (file) handleDroppedFile(file);
    });
}

function stripExtension(filename) {
    const idx = filename.lastIndexOf('.');
    return idx > 0 ? filename.slice(0, idx) : filename;
}

// The error slot is looked up through noamDropError rather than captured, because a tab
// switch mid-upload rebuilds the tab and detaches the element this closure was created
// with — writing into that detached node would report the failure to nobody.
function handleDroppedFile(file) {
    clearNoamInlineError();
    const title = stripExtension(file.name);
    performNoamUpload(file, title, {
        onError: (msg) => showNoamInlineError(msg, () => handleDroppedFile(file)),
    });
}

function showNoamInlineError(message, onRetry) {
    const el = noamDropError;
    if (!el) return;
    el.innerHTML = '';
    el.hidden = false;
    const p = document.createElement('p');
    p.textContent = message;
    el.appendChild(p);
    if (onRetry) {
        const retry = document.createElement('button');
        retry.type = 'button';
        retry.className = 'topic-button';
        retry.textContent = t('retryUpload');
        retry.addEventListener('click', onRetry);
        el.appendChild(retry);
    }
}

function clearNoamInlineError() {
    if (!noamDropError) return;
    noamDropError.hidden = true;
    noamDropError.innerHTML = '';
}

// ── Shared upload path (modal Subir + drag-and-drop both call this) ──
// The 32 MB client-side check MUST run before the POST: noam's CORS headers are only
// written after multipart size validation, so an oversized upload otherwise surfaces as
// an opaque "Failed to fetch" with no real error message reachable from JS (see the note
// at the bottom of T07's task file).
async function performNoamUpload(file, title, { onError } = {}) {
    if (file.size > NOAM_MAX_FILE_SIZE) {
        onError && onError(t('fileTooLarge'));
        return false;
    }
    // Same reason fetchAndRenderDocuments waits: a file can be dropped or submitted right
    // after entering 文 mode, while the availability probe is still resolving.
    await noamProbe;
    if (!noamConfig || !noamConfig.baseUrl) {
        onError && onError(t('noamUnavailableError'));
        return false;
    }
    try {
        const form = new FormData();
        form.append('file', file, file.name);
        form.append('language', lang().noamLang);
        if (title) form.append('title', title);
        const resp = await fetch(`${noamConfig.baseUrl}/documents`, { method: 'POST', body: form });
        if (!resp.ok) {
            const err = await resp.json().catch(() => ({}));
            throw new Error(err.error || err.message || t('uploadFailed', resp.status));
        }
        const job = await resp.json();
        addOptimisticDocument(job, title || stripExtension(file.name));
        fetchAndRenderDocuments({ silent: true });
        return true;
    } catch (error) {
        onError && onError(humanizeNoamError(error));
        return false;
    }
}

function humanizeNoamError(error) {
    const raw = error?.message || String(error);
    if (raw === 'Failed to fetch') return t('noamUnreachable');
    if (/^HTTP \d+$/.test(raw)) return t('noamHttpError', raw);
    return raw;
}

// Shows the new document as "procesando…" immediately, ahead of the background refresh
// that will reconcile it against noam's authoritative record.
function addOptimisticDocument(job, title) {
    if (!job || !job.documentId) return;
    const optimistic = {
        id: job.documentId,
        title: title || t('untitled'),
        language: lang().noamLang,
        status: 'UPLOADED',
        createdAt: new Date().toISOString(),
    };
    noamDocuments = [optimistic, ...(noamDocuments || []).filter(d => d.id !== optimistic.id)];
    renderDocGrid();
}

// ── Confirmation modal (destructive actions) ──────────────────
// Its own backdrop global rather than a second user of noamModalBackdrop: the upload
// modal's close is gated on noamUploadInFlight, and sharing one slot would let either
// modal's teardown remove the other's node and strand the reference.
//
// `onConfirm` resolving closes the modal; it throwing leaves the modal up with the
// reason printed inside it. That asymmetry is the point — noam answers 409 to a delete
// while the document's ingestion job is still running, so a refusal is routine, and a
// modal that closed on failure would read as a delete that worked.
//
// `onCancel` (optional) runs once when the modal goes away without a successful confirm —
// Cancelar, ×, Escape, a backdrop click, or another modal replacing it.

let noamConfirmBackdrop = null;
let noamConfirmInFlight = false;
let noamConfirmOnCancel = null;

function openConfirmModal({ title, message, confirmLabel, busyLabel, onConfirm, onCancel }) {
    if (noamConfirmInFlight) return;
    closeConfirmModal();
    noamConfirmOnCancel = onCancel || null;

    const backdrop = document.createElement('div');
    backdrop.className = 'noam-modal-backdrop';
    backdrop.addEventListener('click', (e) => { if (e.target === backdrop) closeConfirmModal(); });

    const modal = document.createElement('div');
    modal.className = 'noam-modal noam-confirm-modal';
    modal.setAttribute('role', 'dialog');
    modal.setAttribute('aria-modal', 'true');
    modal.setAttribute('aria-labelledby', 'noamConfirmTitle');

    const header = document.createElement('div');
    header.className = 'noam-modal-header';
    const heading = document.createElement('h3');
    heading.id = 'noamConfirmTitle';
    heading.textContent = title;
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'icon-button noam-modal-close';
    closeBtn.setAttribute('aria-label', t('close'));
    closeBtn.textContent = '×';
    closeBtn.addEventListener('click', closeConfirmModal);
    header.appendChild(heading);
    header.appendChild(closeBtn);

    const body = document.createElement('p');
    body.className = 'noam-confirm-message';
    body.textContent = message;

    const errorEl = document.createElement('p');
    errorEl.className = 'noam-modal-error';
    errorEl.hidden = true;

    const actions = document.createElement('div');
    actions.className = 'noam-modal-actions';
    const cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'topic-button';
    cancelBtn.textContent = t('cancel');
    cancelBtn.addEventListener('click', closeConfirmModal);
    const confirmBtn = document.createElement('button');
    confirmBtn.type = 'button';
    confirmBtn.className = 'topic-button noam-confirm-danger';
    confirmBtn.textContent = confirmLabel;
    confirmBtn.addEventListener('click', async () => {
        errorEl.hidden = true;
        noamConfirmInFlight = true;
        setConfirmModalBusy(true);
        confirmBtn.textContent = busyLabel || confirmLabel;
        try {
            await onConfirm();
            // Cleared before the close, which is gated on it; a confirmed modal is not cancelled.
            noamConfirmInFlight = false;
            noamConfirmOnCancel = null;
            closeConfirmModal();
        } catch (err) {
            noamConfirmInFlight = false;
            setConfirmModalBusy(false);
            confirmBtn.textContent = confirmLabel;
            errorEl.textContent = humanizeNoamError(err);
            errorEl.hidden = false;
        }
    });
    actions.appendChild(cancelBtn);
    actions.appendChild(confirmBtn);

    modal.appendChild(header);
    modal.appendChild(body);
    modal.appendChild(errorEl);
    modal.appendChild(actions);
    backdrop.appendChild(modal);
    document.body.appendChild(backdrop);
    noamConfirmBackdrop = backdrop;

    document.addEventListener('keydown', noamConfirmEscHandler);
    // Focus lands on Cancelar, not the destructive button: a stray Enter right after
    // opening should do nothing rather than delete the document.
    cancelBtn.focus();
}

function setConfirmModalBusy(busy) {
    if (!noamConfirmBackdrop) return;
    noamConfirmBackdrop.querySelectorAll('button').forEach(b => { b.disabled = busy; });
}

function noamConfirmEscHandler(e) {
    if (e.key === 'Escape') closeConfirmModal();
}

function closeConfirmModal() {
    if (noamConfirmInFlight) return;
    if (!noamConfirmBackdrop) return;
    noamConfirmBackdrop.remove();
    noamConfirmBackdrop = null;
    document.removeEventListener('keydown', noamConfirmEscHandler);
    const onCancel = noamConfirmOnCancel;
    noamConfirmOnCancel = null;
    onCancel?.();
}

// ── "Subir documento" modal ───────────────────────────────────

function openUploadModal() {
    // Mirrors closeUploadModal's guard: reopening mid-upload would strand the busy backdrop
    // in the DOM with no reference left to remove it.
    if (noamUploadInFlight) return;
    closeUploadModal();

    const backdrop = document.createElement('div');
    backdrop.className = 'noam-modal-backdrop';
    backdrop.addEventListener('click', (e) => { if (e.target === backdrop) closeUploadModal(); });

    const modal = document.createElement('div');
    modal.className = 'noam-modal';
    modal.setAttribute('role', 'dialog');
    modal.setAttribute('aria-modal', 'true');
    modal.setAttribute('aria-labelledby', 'noamUploadTitle');

    const header = document.createElement('div');
    header.className = 'noam-modal-header';
    const heading = document.createElement('h3');
    heading.id = 'noamUploadTitle';
    heading.textContent = t('uploadDocument');
    const closeBtn = document.createElement('button');
    closeBtn.type = 'button';
    closeBtn.className = 'icon-button noam-modal-close';
    closeBtn.setAttribute('aria-label', t('close'));
    closeBtn.textContent = '×';
    closeBtn.addEventListener('click', closeUploadModal);
    header.appendChild(heading);
    header.appendChild(closeBtn);

    const fileLabel = document.createElement('label');
    fileLabel.className = 'noam-modal-field';
    fileLabel.textContent = t('fileLabel');
    const fileInputEl = document.createElement('input');
    fileInputEl.type = 'file';
    fileInputEl.accept = '.txt,.pdf,.epub,.html,.htm';
    fileLabel.appendChild(fileInputEl);

    const titleLabel = document.createElement('label');
    titleLabel.className = 'noam-modal-field';
    titleLabel.textContent = t('titleLabel');
    const titleInputEl = document.createElement('input');
    titleInputEl.type = 'text';
    titleInputEl.placeholder = t('titlePlaceholder');
    titleLabel.appendChild(titleInputEl);

    const errorEl = document.createElement('p');
    errorEl.className = 'noam-modal-error';
    errorEl.hidden = true;

    const actions = document.createElement('div');
    actions.className = 'noam-modal-actions';
    const cancelBtn = document.createElement('button');
    cancelBtn.type = 'button';
    cancelBtn.className = 'topic-button';
    cancelBtn.textContent = t('cancel');
    cancelBtn.addEventListener('click', closeUploadModal);
    const submitBtn = document.createElement('button');
    submitBtn.type = 'button';
    submitBtn.className = 'topic-button';
    submitBtn.textContent = t('upload');
    submitBtn.addEventListener('click', () => submitUploadModal(fileInputEl, titleInputEl, errorEl, submitBtn));
    actions.appendChild(cancelBtn);
    actions.appendChild(submitBtn);

    modal.appendChild(header);
    modal.appendChild(fileLabel);
    modal.appendChild(titleLabel);
    modal.appendChild(errorEl);
    modal.appendChild(actions);
    backdrop.appendChild(modal);
    document.body.appendChild(backdrop);
    noamModalBackdrop = backdrop;

    document.addEventListener('keydown', noamModalEscHandler);
    fileInputEl.focus();
}

async function submitUploadModal(fileInputEl, titleInputEl, errorEl, submitBtn) {
    const file = fileInputEl.files[0];
    if (!file) {
        errorEl.textContent = t('pickFile');
        errorEl.hidden = false;
        return;
    }
    errorEl.hidden = true;
    // Lock the modal for the duration of the POST. Without this, closing it mid-upload
    // (Escape, ×, Cancelar, backdrop) detaches errorEl, so the failure is reported into a
    // node nobody can see; and reopening it mid-upload would let this call's trailing
    // closeUploadModal() dismiss the *second* modal along with its fresh file selection.
    noamUploadInFlight = true;
    setUploadModalBusy(true);
    submitBtn.textContent = t('uploading');
    // On failure the file input is left untouched, so its selection survives for a retry.
    const ok = await performNoamUpload(file, titleInputEl.value.trim(), {
        onError: (msg) => { errorEl.textContent = msg; errorEl.hidden = false; },
    });
    noamUploadInFlight = false;
    setUploadModalBusy(false);
    submitBtn.textContent = t('upload');
    if (ok) closeUploadModal();
}

// Disables every control in the open modal (Subir, Cancelar, ×) while an upload runs.
function setUploadModalBusy(busy) {
    if (!noamModalBackdrop) return;
    noamModalBackdrop.querySelectorAll('button').forEach(b => { b.disabled = busy; });
}

function noamModalEscHandler(e) {
    if (e.key === 'Escape') closeUploadModal();
}

function closeUploadModal() {
    if (noamUploadInFlight) return;
    if (!noamModalBackdrop) return;
    noamModalBackdrop.remove();
    noamModalBackdrop = null;
    document.removeEventListener('keydown', noamModalEscHandler);
}

document.addEventListener('DOMContentLoaded', () => {
    // Fire-and-forget, but the promise is kept: fetchAndRenderDocuments awaits it
    // so an early 文 click doesn't read a not-yet-assigned noamConfig. The extra
    // .catch is a belt-and-braces guard against an uncaught rejection ever reaching
    // the page (e.g. from a future edit to probeNoamAvailability's body).
    noamProbe = probeNoamAvailability().catch(() => disableAllDocumentsModes('noamUnavailable'));

    // chat.html resolves the profile per account, so a logout drops it and the next
    // sign-in (another account, maybe with other language profiles) probes afresh.
    // Neither event fires on boot, only on a later sign-in or an explicit logout.
    if (!authRequired) return;
    auth.on('signout', () => {
        noamProbeGeneration++;
        noamConfig = null;
        disableAllDocumentsModes('noamUnavailable');
        applyCoachVisibility(null);
    });
    auth.on('signin', () => {
        noamProbeGeneration++;
        noamConfig = null;
        noamProbe = probeNoamAvailability().catch(() => disableAllDocumentsModes('noamUnavailable'));
    });
});
