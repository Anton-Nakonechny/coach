// API base URL - relative path so it works from any host
const API_URL = '/api';

// Sign-in (auth.js, loaded first). chat.html requires a session; index.html is the
// open admin panel, where signing in is optional and only unlocks /api/admin/*.
const auth = window.coachAuth || null;
const authRequired = !!(auth && auth.required);

/** Raised instead of sending anonymously when chat.html has no session left. */
class SignInRequiredError extends Error {
    constructor() {
        super('Sign in to continue.');
        this.name = 'SignInRequiredError';
    }
}

// Whether a call carries the session. On chat.html every one does: sent anonymously
// it would land in the legacy folder. On index.html only the admin routes do — a
// token on /api/chat or /api/conversations switches them to the admin's own folder,
// and the legacy chats this page exists to show would vanish.
function sendsToken(path) {
    return authRequired || path.startsWith('/admin/');
}

/**
 * fetch(`${API_URL}${path}`) plus the session (coachAuth.fetch: Bearer, one shared
 * refresh on 401, one retry). A session that cannot be renewed shows the login screen
 * and, on chat.html, throws SignInRequiredError rather than resolving, so no caller
 * mistakes it for an answer and the outbox keeps the turn. A network failure, the
 * refresh's included, still rejects with the TypeError the outbox already knows how
 * to queue.
 */
async function apiFetch(path, init = {}) {
    const url = `${API_URL}${path}`;
    if (!auth || !sendsToken(path)) return fetch(url, init);
    const response = await auth.fetch(url, init);
    if (response) return response;
    if (authRequired) throw new SignInRequiredError();
    return fetch(url, init);
}

// Matches the phone breakpoint in style.css where the rails become drawers
const mobileQuery = window.matchMedia('(max-width: 768px)');

// Global state
let currentConversationId = null;
let currentModel = null;
let currentEffort = null;
let models = [];
let effortLevels = [];
let pendingAttachments = []; // [{id, file, kind, objectUrl?}]
let conversationCoach = {};  // conversationId -> coachType slug ('none' for plain chats)
let activeSetup = null;   // null | 'language' | 'language-words' | 'claude-architect' | 'java' | 'system-design' | 'noam'
let selectedTopic = null;
const languageTopics = {};  // LANGUAGES key -> its cached { level, topics } sections
let certTopics = null;
let javaTopicsCache = null;
let systemDesignTopicsCache = null;
let systemDesignDrills = new Set(); // conversationIds of System Design Fundamentals-drill chats
// Pure client-side flow tracking (no server-side "is this a question" parsing exists
// for the Java coach and the System Design drill): true only right after starting a topic/random question or
// clicking "Next question" — consumed by the very next assistant reply's activateQuiz()
// call, then reset. Never set on a reload/history open, so controls stay absent there.
let javaAwaitingQuestion = false;
let languageMode = 'language';  // the active language line's glyph: 'language' (語) | 'words' (字) | 'documents' (文) | 'conversation' (谈)
let pendingMissedWords = null; // word list string for "practice missed" flow

// One entry per language coach; each owns a line in the coach panel (radio + 語/字/文/谈
// toggle, both tagged data-language="<key>"). Everything language-specific the client
// does goes through the active entry:
//   key       radio value, data-language, /api/<key>/words/*, /api/coaches/<key>/topics
//   slug      coachType of a 語 chat (and the 字 seed's practice chat)
//   convSlug  coachType of a 谈 chat — its own type on the server, a glyph of this line here
//   locale    speech recognition/synthesis and date formatting
//   noamLang / refLang  the noam profile this line needs (studyLang / refLang), and the
//             `language` sent with noam documents, uploads and lexeme-states
//   cssClass  sidebar row class
//   strings   UI chrome, in the language studied (a function takes arguments)
const LANGUAGES = {
    spanish: {
        key: 'spanish',
        slug: 'spanish',
        convSlug: 'spanish-conversation',
        locale: 'es-ES',
        noamLang: 'es',
        refLang: 'en',
        cssClass: 'spanish-chat',
        strings: {
            welcome: 'Nuevo chat. Elige un modelo a la izquierda y un tema abajo, e introduce una lista de palabras para practicar.',
            wordsPrompt: glyph => `Modo ${glyph} — vocabulario. Escribe o pega palabras en español separadas por comas.`,
            pickTopic: 'Elige un tema primero',
            pickDocument: 'Elige un documento primero',
            answerPlaceholder: 'español…',
            check: 'Comprobar ✓',
            setExpired: 'El conjunto de palabras ha expirado. Vuelve a introducir las palabras.',
            again: glyph => `De nuevo ${glyph}`,
            // Agrees with the count: 1 → "la falla", N → "las N fallas".
            practicePrefix: (count, kind) => {
                const [one, many] = kind === 'phrase' ? ['frase', 'frases'] : ['falla', 'fallas'];
                return count === 1 ? `Practicar la ${one} en modo ` : `Practicar las ${count} ${many} en modo `;
            },
            micLabel: 'Hablar',
            speakLabel: 'Leer respuestas en voz alta',
            summaryLabel: 'Resumen de correcciones',
            forgivingMode: 'Modo indulgente',
            micBlocked: 'Micrófono bloqueado: permítelo en los ajustes del sitio',
            micError: error => `Error del micrófono: ${error}`,
            replay: 'Escuchar otra vez',
            correctionsTitle: 'Correcciones de tu mensaje',
            summaryTitle: 'Resumen de la conversación',
            summaryConfirmTitle: 'Terminar la conversación',
            summaryConfirmMessage: 'Se creará el resumen de correcciones y la conversación quedará cerrada.',
            summaryConfirmLabel: 'Resumir',
            summaryBusyLabel: 'Resumiendo…',
            summaryFailed: 'No se pudo crear el resumen',
            summarized: 'Resumida',
            // 文 (noam.js)
            noamUnavailable: 'noam no está disponible',
            noamUnavailableError: 'noam no está disponible.',
            noamNoProfile: 'sin perfil de español en noam',
            documentsTab: 'Documentos',
            queueTab: 'Cola',
            docStatus: { UPLOADED: 'procesando', PARSED: 'procesando', EXTRACTED: 'listo', FAILED: 'fallido' },
            uploadDocument: 'Subir documento',
            refresh: 'Actualizar',
            loadingDocuments: 'Cargando documentos…',
            documentsLoadFailed: 'No se pudieron cargar los documentos.',
            retry: 'Reintentar',
            noDocuments: 'Todavía no hay documentos en español. Sube uno para empezar.',
            untitled: '(sin título)',
            deleteDocument: 'Eliminar documento',
            deleteDocumentMessage: title => `¿Eliminar «${title}»? Las palabras que ya has aprendido se conservan.`,
            deleteLabel: 'Eliminar',
            deleteBusyLabel: 'Eliminando…',
            deleteFailed: status => `Error al eliminar (HTTP ${status})`,
            noNewWords: 'No hay palabras nuevas.',
            back: 'Volver',
            selectAll: 'Seleccionar todo',
            proceed: 'Continuar',
            loadingWords: 'Cargando palabras…',
            wordsLoadFailed: 'No se pudieron cargar las palabras.',
            studyWord: term => `Estudiar ${term}`,
            markKnown: 'conocida',
            markIgnored: 'ignorar',
            noTranslation: 'Las palabras seleccionadas no tienen traducción — elige otras.',
            saveFailed: status => `Error al guardar (HTTP ${status})`,
            noDueWords: 'No hay palabras pendientes.',
            pickTopicForMissed: glyph => `Elige un tema para practicar las palabras falladas en modo ${glyph}.`,
            dropToUpload: 'Suelta el archivo para subirlo',
            retryUpload: 'Reintentar subida',
            fileTooLarge: 'El archivo supera el límite de 32 MB.',
            uploadFailed: status => `Error al subir (HTTP ${status})`,
            noamUnreachable: 'No se pudo conectar con noam. Comprueba tu conexión e inténtalo de nuevo.',
            noamHttpError: raw => `noam devolvió un error (${raw}).`,
            close: 'Cerrar',
            cancel: 'Cancelar',
            fileLabel: 'Archivo',
            titleLabel: 'Título (opcional)',
            titlePlaceholder: 'Título del documento',
            upload: 'Subir',
            uploading: 'Subiendo…',
            pickFile: 'Elige un archivo primero.',
        },
    },
    english: {
        key: 'english',
        slug: 'english',
        convSlug: 'english-conversation',
        locale: 'en-GB',
        noamLang: 'en',
        refLang: 'uk',
        cssClass: 'english-chat',
        strings: {
            welcome: 'New chat. Pick a model on the left and a topic below, then enter a list of words to practise.',
            wordsPrompt: glyph => `Mode ${glyph} — vocabulary. Type or paste English words separated by commas.`,
            pickTopic: 'Pick a topic first',
            pickDocument: 'Pick a document first',
            answerPlaceholder: 'English…',
            check: 'Check ✓',
            setExpired: 'The word set has expired. Enter the words again.',
            again: glyph => `Again ${glyph}`,
            practicePrefix: (count, kind) => {
                const [one, many] = kind === 'phrase' ? ['phrase', 'phrases'] : ['mistake', 'mistakes'];
                return count === 1 ? `Practise the ${one} in mode ` : `Practise the ${count} ${many} in mode `;
            },
            micLabel: 'Speak',
            speakLabel: 'Read replies aloud',
            summaryLabel: 'Corrections summary',
            forgivingMode: 'Forgiving mode',
            micBlocked: 'Microphone blocked: allow it in the site settings',
            micError: error => `Microphone error: ${error}`,
            replay: 'Listen again',
            correctionsTitle: 'Corrections to your message',
            summaryTitle: 'Conversation summary',
            summaryConfirmTitle: 'End the conversation',
            summaryConfirmMessage: 'The corrections summary will be created and the conversation will be closed.',
            summaryConfirmLabel: 'Summarise',
            summaryBusyLabel: 'Summarising…',
            summaryFailed: 'Could not create the summary',
            summarized: 'Summarised',
            // 文 (noam.js)
            noamUnavailable: 'noam is unavailable',
            noamUnavailableError: 'noam is unavailable.',
            noamNoProfile: 'no English profile in noam',
            documentsTab: 'Documents',
            queueTab: 'Queue',
            docStatus: { UPLOADED: 'processing', PARSED: 'processing', EXTRACTED: 'ready', FAILED: 'failed' },
            uploadDocument: 'Upload document',
            refresh: 'Refresh',
            loadingDocuments: 'Loading documents…',
            documentsLoadFailed: 'Could not load the documents.',
            retry: 'Retry',
            noDocuments: 'No English documents yet. Upload one to start.',
            untitled: '(untitled)',
            deleteDocument: 'Delete document',
            deleteDocumentMessage: title => `Delete “${title}”? Words you have already learnt are kept.`,
            deleteLabel: 'Delete',
            deleteBusyLabel: 'Deleting…',
            deleteFailed: status => `Delete failed (HTTP ${status})`,
            noNewWords: 'No new words.',
            back: 'Back',
            selectAll: 'Select all',
            proceed: 'Continue',
            loadingWords: 'Loading words…',
            wordsLoadFailed: 'Could not load the words.',
            studyWord: term => `Study ${term}`,
            markKnown: 'known',
            markIgnored: 'ignore',
            noTranslation: 'The selected words have no translation — pick others.',
            saveFailed: status => `Save failed (HTTP ${status})`,
            noDueWords: 'No words due.',
            pickTopicForMissed: glyph => `Pick a topic to practise the missed words in mode ${glyph}.`,
            dropToUpload: 'Drop the file to upload it',
            retryUpload: 'Retry upload',
            fileTooLarge: 'The file exceeds the 32 MB limit.',
            uploadFailed: status => `Upload failed (HTTP ${status})`,
            noamUnreachable: 'Could not reach noam. Check your connection and try again.',
            noamHttpError: raw => `noam returned an error (${raw}).`,
            close: 'Close',
            cancel: 'Cancel',
            fileLabel: 'File',
            titleLabel: 'Title (optional)',
            titlePlaceholder: 'Document title',
            upload: 'Upload',
            uploading: 'Uploading…',
            pickFile: 'Pick a file first.',
        },
    },
};
let activeLanguage = 'spanish';   // the LANGUAGES key the coach panel last put in front

/** The active language's LANGUAGES entry. */
function lang() {
    return LANGUAGES[activeLanguage];
}

/** The active language's UI string; a function-valued one is called with `args`. */
function t(key, ...args) {
    const s = lang().strings[key];
    return typeof s === 'function' ? s(...args) : s;
}

/** The language whose 語 or 谈 chats carry this coachType, or null. */
function languageForSlug(coachType) {
    return Object.values(LANGUAGES).find(l => l.slug === coachType || l.convSlug === coachType) || null;
}

const isConversationSlug = coachType => !!languageForSlug(coachType) && languageForSlug(coachType).convSlug === coachType;

// A chat's language comes to the front before its bubbles are drawn, so the corrections
// and summary cards they contain speak the chat's language, not the last one picked.
function activateLanguageOf(coachType) {
    const language = languageForSlug(coachType);
    if (language) activeLanguage = language.key;
}

const CLAUDE_WELCOME = 'New chat. Pick a topic below — I will quiz you with exam-style multiple-choice questions and explain every answer.';
const JAVA_WELCOME = 'New chat. Pick a topic below, or Random question — I will ask interview-style Java questions one at a time and grade every answer.';
const SYSTEM_DESIGN_WELCOME = 'New chat. Pick a case below, or Random case — I will run a mock system design interview: ask me for requirements, think aloud, and attach a sketch image when you want me to look at a diagram. Fundamentals drill quizzes concepts and numbers instead.';
const SYSTEM_DESIGN_DRILL = 'Fundamentals drill';
const NEXT_QUESTION = 'Next question.';
const JAVA_HINT = 'Give me a hint.';
const JAVA_REVEAL = 'Reveal the answer.';
const GLYPH_LABELS = { '語': 'language mode', '字': 'words mode', '文': 'documents mode', '谈': 'conversation mode' };
const voice = window.coachVoice || null;

marked.use({ renderer: { link(token) {
    const html = marked.Renderer.prototype.link.call(this, token);
    return html.replace(/^<a /, '<a target="_blank" rel="noopener noreferrer" ');
} } });

const BILLING_URL = 'https://console.anthropic.com/settings/billing';
const BILLING_TRIGGER = /credit balance|plans?\s*&\s*billing/i;

function humanizeError(error) {
    if (error.name === 'AbortError')
        return "The request timed out — the server may still be processing. Please try again.";
    const raw = error.message || String(error);
    if (raw === 'Failed to fetch')
        return "Couldn't reach the server — the network may be down. Please try again.";
    // Anthropic SDK exceptions arrive as "400: {<json>}" — extract the inner message.
    const m = /^\d{3}:\s*(\{[\s\S]+)$/.exec(raw);
    if (m) {
        try { return JSON.parse(m[1])?.error?.message || raw; } catch {}
    }
    return raw;
}

function withBillingLink(message) {
    if (BILLING_TRIGGER.test(message))
        return `${message}\n\n[Add credits at Anthropic Billing →](${BILLING_URL})`;
    return message;
}

function addError(error, retryHint = '') {
    const bubble = addMessage(withBillingLink(`Error: ${humanizeError(error)}${retryHint}`), 'assistant');
    // Rendered as an assistant bubble like any other, which is a problem for the one
    // consumer that keys off "the last assistant bubble": most addError callers run
    // activateQuiz() right behind, and the Java coach's one-shot javaAwaitingQuestion
    // would be spent here — stapling the failed turn's controls onto the error while
    // the retry's real question arrives bare. Marked so activateJavaControls can pass
    // over it without consuming the flag.
    bubble.classList.add('error-bubble');
    bubble.querySelector('.replay-button')?.remove();
    return bubble;
}

// DOM elements
let chatMessages, chatInput, sendButton, modelButtons, effortSelect, effortNote,
    conversationList, clearAllButton, attachButton, fileInput, attachmentStrip,
    composerError, dropOverlay, coachNote, offlineBanner,
    sidebar, coachPanel, sidebarToggle, coachToggle, drawerBackdrop,
    micButton, speakButton, summaryButton, forgivingToggle, forgivingCheckbox, conversationTimer,
    sidebarCollapse, coachCollapse, sidebarRestore, coachRestore;

document.addEventListener('DOMContentLoaded', async () => {
    chatMessages    = document.getElementById('chatMessages');
    chatInput       = document.getElementById('chatInput');
    sendButton      = document.getElementById('sendButton');
    modelButtons    = document.getElementById('modelButtons');
    effortSelect    = document.getElementById('effortSelect');
    effortNote      = document.getElementById('effortNote');
    conversationList = document.getElementById('conversationList');
    clearAllButton  = document.getElementById('clearAllButton');
    attachButton    = document.getElementById('attachButton');
    fileInput       = document.getElementById('fileInput');
    attachmentStrip = document.getElementById('attachmentStrip');
    composerError   = document.getElementById('composerError');
    dropOverlay     = document.getElementById('dropOverlay');
    coachNote       = document.getElementById('coachNote');
    offlineBanner   = document.getElementById('offlineBanner');
    sidebar         = document.getElementById('sidebar');
    coachPanel      = document.getElementById('coachPanel');
    sidebarToggle      = document.getElementById('sidebarToggle');
    coachToggle        = document.getElementById('coachToggle');
    drawerBackdrop     = document.getElementById('drawerBackdrop');
    micButton          = document.getElementById('micButton');
    speakButton        = document.getElementById('speakButton');
    summaryButton      = document.getElementById('summaryButton');
    if (summaryButton) summaryButton.innerHTML = SUMMARY_SVG;
    forgivingToggle    = document.getElementById('forgivingToggle');
    forgivingCheckbox  = document.getElementById('forgivingCheckbox');
    conversationTimer  = document.getElementById('conversationTimer');
    sidebarCollapse   = document.getElementById('sidebarCollapse');
    coachCollapse      = document.getElementById('coachCollapse');
    sidebarRestore     = document.getElementById('sidebarRestore');
    coachRestore       = document.getElementById('coachRestore');

    setupEventListeners();
    setupDragAndDrop();
    applyPanelState();
    // chat.html stays behind its login screen, calling nothing, until signed in.
    if (auth) await auth.ready();
    await loadModels();
    await loadOwnerFilter();
    await loadConversations();
    // A restored draft owns the screen; only a cold start gets the welcome message.
    // Neither may overwrite a screen the user already picked during the loads above
    // (the listeners are live from setupEventListeners on, so a glyph or coach click
    // can land mid-boot on a slow connection).
    if (paneUntouched() && !restoreDraft()) startNewChat();
    flushOutbox();
    if (auth) watchSession();
});

// Every screen the user can open writes to the pane synchronously (resetToSetup plus
// its bubble or grid, startCoachChat's spinner), and a topic grid sets activeSetup
// before it fetches, so an empty pane with no setup means nobody has picked one yet.
function paneUntouched() {
    return !activeSetup && chatMessages.childElementCount === 0;
}

// Registered once the page has booted, so only a later sign-in fires them: a
// session that expired mid-chat (whose queued turns were waiting for exactly
// this), or another account after a logout.
function watchSession() {
    auth.on('signin', async () => {
        await loadOwnerFilter();
        await loadConversations();
        flushOutbox();
    });
    // An explicit logout only; an expired session keeps the pane, so a queued
    // turn's bubble is still there for its answer after the next sign-in.
    auth.on('signout', async () => {
        if (!authRequired) {
            await loadOwnerFilter();
            await loadConversations();
            return;
        }
        startNewChat();
        conversationList.replaceChildren();
    });
}

function setupEventListeners() {
    sendButton.addEventListener('click', sendMessage);
    chatInput.addEventListener('keydown', (e) => {
        if (e.key !== 'Enter') return;
        if (e.ctrlKey || e.metaKey) {
            e.preventDefault();
            insertNewlineAtCursor();
        } else if (!e.shiftKey) {
            e.preventDefault();
            sendMessage();
        }
    });
    // Editing by hand takes over from the mic; the transcript only fills by assignment,
    // which fires no input event, so this never closes it on its own.
    chatInput.addEventListener('input', closeMic);
    chatInput.addEventListener('input', autoResize);
    chatInput.addEventListener('input', saveDraftSoon);
    chatInput.addEventListener('input', maybeAutoSummarise);
    chatInput.addEventListener('paste', handlePaste);
    document.getElementById('newChatButton').addEventListener('click', () => {
        startNewChat();
        closeDrawers();
    });
    effortSelect.addEventListener('change', () => { currentEffort = effortSelect.value; });
    clearAllButton.addEventListener('click', clearAllConversations);
    document.getElementById('ownerFilter')?.addEventListener('change', e => {
        ownerFilter = e.target.value;
        loadConversations();
    });
    attachButton.addEventListener('click', () => fileInput.click());
    fileInput.addEventListener('change', () => { addFiles(fileInput.files); fileInput.value = ''; });
    document.querySelectorAll('input[name="coach"]').forEach(radio =>
        radio.addEventListener('change', () => {
            closeDrawers();
            onCoachSelected(radio.value);
        }));
    sidebarToggle.addEventListener('click', () => toggleDrawer(sidebar, sidebarToggle));
    coachToggle.addEventListener('click', () => toggleDrawer(coachPanel, coachToggle));
    drawerBackdrop.addEventListener('click', closeDrawers);
    document.addEventListener('keydown', (e) => { if (e.key === 'Escape') closeDrawers(); });
    // Crossing the breakpoint (rotation, resize) clears drawer state so the
    // desktop layout never inherits a stale .open class or visible backdrop.
    mobileQuery.addEventListener('change', (e) => { if (!e.matches) closeDrawers(); });
    // 語/字/文/谈 mode toggles — each glyph button selects its own mode of its own line
    languageModeToggles().forEach(toggle => toggle.addEventListener('click', (e) => {
        const mode = e.target.dataset.mode;
        if (mode) selectLanguageMode(mode, toggle.dataset.language);
    }));
    // Persist before the tab can be discarded, and retry the outbox whenever the
    // device comes back — a phone waking on the home network usually only fires
    // visibilitychange, never a reload.
    window.addEventListener('pagehide', saveDraftNow);
    window.addEventListener('offline', () => setServerReachable(false));
    window.addEventListener('online', () => { setServerReachable(true); flushOutbox(); });
    document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'hidden') saveDraftNow();
        else flushOutbox();
    });
    sidebarCollapse.addEventListener('click', () => togglePanelCollapsed('sidebar'));
    sidebarRestore.addEventListener('click', () => togglePanelCollapsed('sidebar'));
    coachCollapse.addEventListener('click', () => togglePanelCollapsed('coach'));
    coachRestore.addEventListener('click', () => togglePanelCollapsed('coach'));
    micButton?.addEventListener('click', toggleListening);
    speakButton?.addEventListener('click', toggleAutoSpeak);
    summaryButton?.addEventListener('click', () => confirmSummary());
    forgivingCheckbox?.addEventListener('change', () => setForgivingPref(voiceLanguage(), forgivingCheckbox.checked));
}

// ── 谈 voice (voice.js) ─────────────────────────────────────────
// Push-to-talk only: a transcript lands in the composer and waits for Send. Only
// live replies are read aloud — never history, a restored draft or an outbox replay.

let listening = null;     // { stop() } while the mic is open
let voiceChatId = null;   // the 谈 conversation the voice controls currently belong to

function isVoiceChat() {
    return !!currentConversationId && isConversationSlug(conversationCoach[currentConversationId]);
}

// The open 谈 chat's language, whichever line is in front.
function voiceLanguage(id = currentConversationId) {
    return languageForSlug(conversationCoach[id]) || lang();
}

// The open 谈 chat's speech locale.
function voiceLocale() {
    return voiceLanguage().locale;
}

// 😌 Forgiving mode: a global per-language pref (like voice.js's autoSpeak), sent with every
// 谈 turn and with the summary. Nothing saved → on for English, off for Spanish.
// A choice made on this page wins over storage, so a refused write is still honoured here.
const FORGIVING_DEFAULTS = { es: false, en: true };
const forgivingKey = language => `coach.voice.forgiving.${language.noamLang}`;
const forgivingThisPage = {};   // noamLang → boolean, set by the checkbox

function forgivingPref(language) {
    if (language.noamLang in forgivingThisPage) return forgivingThisPage[language.noamLang];
    try {
        const saved = localStorage.getItem(forgivingKey(language));
        if (saved !== null) return saved === 'true';
    } catch { /* storage refused: fall back to the default */ }
    return !!FORGIVING_DEFAULTS[language.noamLang];
}

function setForgivingPref(language, on) {
    forgivingThisPage[language.noamLang] = on;
    try { localStorage.setItem(forgivingKey(language), String(on)); } catch { /* kept for this page only */ }
}

// Sent only while the 😌 checkbox can show (it follows the mic): without speech
// recognition the user never sees the pref, so a stale stored one must not apply.
function forgivingField(language) {
    return voice?.supported ? { forgiving: forgivingPref(language) } : {};
}

function stopVoice() {
    closeMic();
    voice?.cancel();
}

// Detaches the session first: Chrome may still flush a result after stop(), and it must
// not refill a composer that was just sent or belongs to a chat left behind.
function closeMic() {
    const mic = listening;
    if (!mic) return;
    listening = null;
    micButton?.classList.remove('connecting', 'listening');
    mic.stop();
}

// Shown only while a 谈 chat is open; leaving it (another chat, another coach, a
// setup screen) silences the tutor and closes the mic.
function syncVoiceControls() {
    if (!micButton || !speakButton) return;
    applyComposerVisibility();
    const id = isVoiceChat() ? currentConversationId : null;
    if (id !== voiceChatId) {
        if (voiceChatId) stopVoice();
        voiceChatId = id;
    }
    micButton.hidden = !(id && voice?.supported);
    speakButton.hidden = !(id && voice?.canSpeak);
    if (forgivingToggle) forgivingToggle.hidden = micButton.hidden;
    if (id && forgivingCheckbox) forgivingCheckbox.checked = forgivingPref(voiceLanguage());
    if (id) labelVoiceControls();
    speakButton.setAttribute('aria-pressed', String(!!voice?.prefs.autoSpeak));
    syncSummaryButton();
    syncSessionTimer();
}

// The markup's labels are the first language's; a 谈 chat relabels them in its own.
function labelVoiceControls() {
    const label = (button, key) => {
        if (!button) return;
        button.setAttribute('aria-label', t(key));
        button.title = t(key);
    };
    label(micButton, 'micLabel');
    label(speakButton, 'speakLabel');
    label(summaryButton, 'summaryLabel');
    label(forgivingCheckbox, 'forgivingMode');
    if (forgivingToggle) forgivingToggle.title = t('forgivingMode');
}

function speakLive(text) {
    if (isVoiceChat() && voice?.canSpeak && voice.prefs.autoSpeak) voice.speak(text, voiceLocale());
}

function toggleAutoSpeak() {
    const on = !voice.prefs.autoSpeak;
    voice.prefs.autoSpeak = on;
    speakButton.setAttribute('aria-pressed', String(on));
    if (!on) voice.cancel();
}

function toggleListening() {
    if (listening) {
        listening.stop();
        return;
    }
    // Whatever was typed before stays in front of the transcript.
    const prefix = chatInput.value.trimEnd();
    const fill = text => {
        if (listening !== session) return;
        chatInput.value = prefix && text ? `${prefix} ${text}` : prefix || text;
        autoResize();
    };
    composerError.textContent = '';
    // Amber until the browser's audio actually flows, so nobody talks into a closed mic.
    micButton.classList.add('connecting');
    const session = listening = voice.listen({
        lang: voiceLocale(),
        onReady: () => {
            if (listening !== session) return;
            micButton.classList.replace('connecting', 'listening');
        },
        onInterim: fill,
        onFinal: text => { fill(text); saveDraftSoon(); },
        onError: error => {
            if (error === 'aborted' || error === 'no-speech') return;
            composerError.textContent = error === 'not-allowed' || error === 'service-not-allowed'
                ? t('micBlocked')
                : t('micError', error);
        },
        onEnd: () => {
            if (listening !== session) return;
            listening = null;
            micButton.classList.remove('connecting', 'listening');
            maybeAutoSummarise();   // an expired session waited for the mic to close
        },
    });
}

// ── 谈 session timer (⏱) ───────────────────────────────────────
// A gentle end to a spoken session: 15:00 from the first answered message in the open 谈 chat,
// then the summary modal opens by itself once the input box is empty and the mic is closed. Cancel re-arms it for
// 5:00, forever. In memory only — a reload or another chat drops it until the next send.
// The deadline is wall-clock, so a throttled background tab or a pending reply can't stretch it.

const SESSION_MS = 15 * 60_000;
const SESSION_EXTENSION_MS = 5 * 60_000;
let sessionTimer = null;   // { chatId, deadline, interval } while started

function startSessionTimer(ms) {
    const chatId = currentConversationId;
    stopSessionTimer();
    sessionTimer = { chatId, deadline: Date.now() + ms, interval: setInterval(tickSessionTimer, 1000) };
    tickSessionTimer();
}

function stopSessionTimer() {
    if (sessionTimer) clearInterval(sessionTimer.interval);
    sessionTimer = null;
    syncSessionTimer();
}

const sessionRemainingMs = () => Math.max(0, sessionTimer.deadline - Date.now());

function tickSessionTimer() {
    syncSessionTimer();
    if (sessionRemainingMs() > 0) return;
    // 00:00 stays on screen; from here only an emptied box or a rendered reply re-checks.
    clearInterval(sessionTimer.interval);
    maybeAutoSummarise();
}

// Shown exactly while the mic is and a session is running.
function syncSessionTimer() {
    if (!conversationTimer) return;
    conversationTimer.hidden = !sessionTimer || !micButton || micButton.hidden;
    if (!sessionTimer) return;
    const seconds = Math.ceil(sessionRemainingMs() / 1000);
    const pad = n => String(n).padStart(2, '0');
    conversationTimer.textContent = `${pad(Math.floor(seconds / 60))}:${pad(seconds % 60)}`;
}

// The first answered send in a 谈 chat starts it (a failed one doesn't); a reload or a chat switch has already dropped it.
function maybeStartSessionTimer() {
    if (sessionTimer || !isVoiceChat() || micButton?.hidden !== false) return;
    startSessionTimer(SESSION_MS);
}

let turnPending = false;

function maybeAutoSummarise() {
    if (!sessionTimer || sessionRemainingMs() > 0) return;
    if (sessionTimer.chatId !== currentConversationId) return;
    if (chatInput.value.trim() || turnPending || listening) return;
    if (!summaryButton || summaryButton.hidden || summaryButton.disabled) return;
    if (document.querySelector('.noam-modal-backdrop')) return;
    confirmSummary(() => { if (sessionTimer) startSessionTimer(SESSION_EXTENSION_MS); });
}

// ── 谈 summary (📋✓) ────────────────────────────────────────────
// One LLM call turns the chat's corrections and taught expressions into a phrase list,
// stored server-side; the chat is then closed (the server answers 409 to further turns).

// Clipboard + check, sized by CSS (the composer button and the sidebar badge differ).
const SUMMARY_SVG = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"></path><rect x="8" y="2" width="8" height="4" rx="1" ry="1"></rect><path d="m9 14 2 2 4-4"></path></svg>';

const closedConversations = new Set();   // ids whose summary exists: no more turns

function isClosedChat() {
    return !!currentConversationId && closedConversations.has(currentConversationId);
}

// The composer row is hidden for another user's chat (read-only) and for a closed one.
function applyComposerVisibility() {
    const composer = document.querySelector('.chat-input-container');
    if (composer) composer.hidden = !!readOnlyView || isClosedChat();
}

// Needs at least one user reply besides the opening turn, which is the first user bubble.
function syncSummaryButton() {
    if (!summaryButton) return;
    const replies = chatMessages.querySelectorAll('.message.user').length - 1;
    summaryButton.hidden = !(isVoiceChat() && !isClosedChat() && !readOnlyView && replies >= 1);
}

function setConversationClosed(id, closed) {
    if (closed) closedConversations.add(id);
    else closedConversations.delete(id);
    if (closed && id === currentConversationId) {
        stopSessionTimer();
        stopVoice();
        chatInput.value = '';
        autoResize();
        clearDraft();
    }
    syncVoiceControls();
}

function plainSummaryLine({ original, phrase, note }) {
    if (original) return `${original} → ${phrase}`;
    return note ? `${phrase} — ${note}` : phrase;
}

function buildSummaryCard(summary) {
    const card = document.createElement('div');
    card.className = 'summary-card';
    const title = document.createElement('div');
    title.className = 'corrections-title';
    title.textContent = t('summaryTitle');
    card.appendChild(title);
    summary.items.forEach(item => {
        const row = document.createElement('div');
        row.className = 'correction-row';
        const strong = document.createElement('strong');
        strong.textContent = item.phrase;
        if (item.original) {
            const del = document.createElement('del');
            del.textContent = item.original;
            row.append(del, ' → ', strong);
        } else {
            row.appendChild(strong);
            if (item.note) row.append(' — ', item.note);
        }
        card.appendChild(row);
    });
    return card;
}

// Last bubble of a closed chat. No _snapshot (it is not a turn the draft should replay)
// and no replay button (never spoken).
function addSummaryMessage(summary) {
    const messageDiv = document.createElement('div');
    messageDiv.className = 'message assistant summary-message';
    const contentDiv = document.createElement('div');
    contentDiv.className = 'message-content';
    contentDiv.appendChild(buildSummaryCard(summary));
    const phrases = summary.items.map(i => i.phrase);
    if (phrases.length) {
        const practice = missedButton(phrases, '語', () => practiceSummary(phrases), 'phrase');
        practice.classList.add('summary-practice');
        contentDiv.appendChild(practice);
    }
    messageDiv.appendChild(contentDiv);
    messageDiv.appendChild(buildCopyButton(summary.items.map(plainSummaryLine).join('\n')));
    chatMessages.appendChild(messageDiv);
    chatMessages.scrollTop = chatMessages.scrollHeight;
    return messageDiv;
}

// `onCancel` only from the session timer, which re-arms itself when the modal is dismissed.
function confirmSummary(onCancel) {
    const id = currentConversationId;
    if (!id || isClosedChat()) return;
    openConfirmModal({
        title: t('summaryConfirmTitle'),
        message: t('summaryConfirmMessage'),
        confirmLabel: t('summaryConfirmLabel'),
        busyLabel: t('summaryBusyLabel'),
        onConfirm: () => createSummary(id),
        onCancel,
    });
}

async function postSummary(id) {
    const response = await apiFetch(`/conversations/${id}/summary`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ model: currentModel, effort: currentEffort, ...forgivingField(voiceLanguage(id)) }),
    });
    const data = await response.json().catch(() => ({}));
    if (!response.ok) throw Object.assign(new Error(data.message || t('summaryFailed')), { status: response.status });
    return data;
}

// One silent retry, only where a second try can succeed: a dropped connection (TypeError)
// or a 5xx (an LLM answer the server couldn't parse saves nothing). A 4xx or a
// SignInRequiredError would fail the same way again. Then it throws so the modal shows the
// reason and the chat stays open.
const isRetryableSummaryError = e => e instanceof TypeError || e.status >= 500;

async function createSummary(id) {
    const loading = createLoadingMessage();
    chatMessages.appendChild(loading);
    chatMessages.scrollTop = chatMessages.scrollHeight;
    try {
        const data = await postSummary(id).catch(e => isRetryableSummaryError(e) ? postSummary(id) : Promise.reject(e));
        loading.remove();
        if (id === currentConversationId) addSummaryMessage(data);
        setConversationClosed(id, true);
        loadConversations();
    } finally {
        loading.remove();
    }
}

// Reopening a closed chat: its summary is the last message and the composer stays away.
// An admin's read-only view of another user's chat reads it through the admin route.
async function loadSummaryInto(id) {
    const owner = readOnlyView?.conversationId === id ? readOnlyView.ownerId : null;
    const path = owner ? `/admin/users/${owner}/conversations/${id}/summary` : `/conversations/${id}/summary`;
    try {
        const response = await apiFetch(path);
        if (!response.ok || (id !== currentConversationId && id !== readOnlyView?.conversationId)) return;
        addSummaryMessage(await response.json());
        setConversationClosed(id, true);
    } catch (e) {
        console.error('Failed to load summary:', e);
    }
}

function buildReplayButton(content) {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'icon-button replay-button';
    btn.setAttribute('aria-label', t('replay'));
    btn.title = t('replay');
    btn.textContent = '▶';
    btn.addEventListener('click', () => {
        voice.cancel();
        voice.speak(content, voiceLocale());
    });
    return btn;
}

// Written, never spoken: the tutor's fixes for the user's last message.
function buildCorrectionsCard(corrections) {
    const card = document.createElement('div');
    card.className = 'corrections-card';
    const title = document.createElement('div');
    title.className = 'corrections-title';
    title.textContent = t('correctionsTitle');
    card.appendChild(title);
    corrections.forEach(({ original, corrected, explanation }) => {
        const row = document.createElement('div');
        row.className = 'correction-row';
        const del = document.createElement('del');
        del.textContent = original;
        const strong = document.createElement('strong');
        strong.textContent = corrected;
        row.append(del, ' → ', strong);
        if (explanation) {
            const note = document.createElement('span');
            note.className = 'correction-explanation';
            note.textContent = explanation;
            row.appendChild(note);
        }
        card.appendChild(row);
    });
    return card;
}

// ── Desktop panel collapse ──────────────────────────────────────
// Independent of the mobile drawers above: lets a wide-screen user permanently
// hide a rail to free up chat width, persisted so a reload doesn't spring it
// back open. CSS scopes .collapsed / .panel-restore-tab to desktop widths only,
// so this state is inert on phones where the header drawer toggles apply instead.

const PANEL_COLLAPSE_KEY = 'coach.collapsedPanels';

function loadCollapsedPanels() {
    try { return JSON.parse(localStorage.getItem(PANEL_COLLAPSE_KEY)) || {}; } catch { return {}; }
}

function applyPanelState() {
    const collapsed = loadCollapsedPanels();
    sidebar.classList.toggle('collapsed', !!collapsed.sidebar);
    sidebarRestore.hidden = !collapsed.sidebar;
    coachPanel.classList.toggle('collapsed', !!collapsed.coach);
    coachRestore.hidden = !collapsed.coach;
}

function togglePanelCollapsed(key) {
    const collapsed = loadCollapsedPanels();
    collapsed[key] = !collapsed[key];
    localStorage.setItem(PANEL_COLLAPSE_KEY, JSON.stringify(collapsed));
    applyPanelState();
}

// ── Offline draft + outbox ───────────────────────────────────
// Mobile Chrome discards background tabs and re-navigates on focus, so a phone
// carried out of the server's network loses both the rendered sentences and the
// answers typed against them. Three pieces make that survivable without a service
// worker (which needs a secure context this plain-http LAN origin can't offer):
// the /api/models payload is cached so a cold offline load still has a model key
// to send with, the on-screen chat plus composer text are snapshotted to
// localStorage, and a send that fails on the network is queued and replayed once
// the server is reachable again. An in-flight 字 quiz is deliberately out of
// scope: its pairs live in the server's WordSetStore, which is single-use and
// expires after an hour, so a deferred /check could not be graded anyway.

// chat.html keeps a draft and outbox of its own: a turn queued there belongs to the
// signed-in user, and replayed by index.html it would land, anonymously, in the
// legacy folder — as a legacy turn replayed by chat.html would land in the user's.
const STORAGE_SCOPE = authRequired ? 'coach.chat' : 'coach';
const DRAFT_KEY  = `${STORAGE_SCOPE}.draft`;
const OUTBOX_KEY = `${STORAGE_SCOPE}.outbox`;
const MODELS_KEY = 'coach.models';
const DRAFT_MAX_MESSAGES = 40;

let serverReachable = true;
let draftTimer = null;
let flushing = false;

// A turn queued before its chat has been minted carries conversationId: null, and
// so does a turn queued in a *different* chat started while still offline — the
// two are indistinguishable from the body alone. This token disambiguates them:
// it is regenerated whenever the composer starts addressing a fresh unminted
// chat, so flushOutbox can hand the first mint's id to that chat's later turns
// and only to those.
let pendingChatKey = newChatKey();

// crypto.randomUUID() needs a secure context, which this plain-http LAN origin
// is not; time plus a little entropy is enough for ids only this device mints.
function newId() {
    return `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
}

function newChatKey() {
    return `pending-${newId()}`;
}

function readJson(key) {
    try { return JSON.parse(localStorage.getItem(key)); } catch { return null; }
}

// Reports whether the write landed. setItem throws on a full quota and in some
// private-storage modes, and one caller — the outbox — is holding the only copy
// of something, so it has to be able to ask.
function writeJson(key, value) {
    try {
        localStorage.setItem(key, JSON.stringify(value));
        return true;
    } catch (e) {
        console.warn(`Could not persist ${key}:`, e);
        return false;
    }
}

// Every rendered bubble keeps the arguments it was built from (see addMessage),
// so the chat redraws identically without asking the server for it again.
function snapshotMessages() {
    return [...chatMessages.querySelectorAll('.message')]
        .map(el => el._snapshot)
        .filter(Boolean)
        .slice(-DRAFT_MAX_MESSAGES);
}

function saveDraftNow() {
    clearTimeout(draftTimer);
    if (!chatMessages || readOnlyView) return;
    const messages = snapshotMessages();
    // The same refusal clearDraft makes, against the other way the snapshot can
    // lose an undelivered turn: not a delete but an overwrite. resetToSetup empties
    // the pane for 字 / a topic grid / the noam shell, and the next save — the
    // welcome bubble's deferred one, or the first keystroke in the composer —
    // would persist a pane the pending bubble is no longer in. The last coherent
    // snapshot is worth more than the newer text: only it can put the bubble back
    // for settleQueued to land the replayed answer on.
    // Some pending bubble is not enough. There is one draft slot, and two chats
    // can each be holding a queued turn — a chat started offline while an earlier
    // one's turn was still waiting. A pane that covers only its own turn would
    // take the slot from the chat it does not cover, and that chat's bubble
    // exists nowhere else: its turn could then never settle, never be handed
    // back, and so never leave the outbox — which freezes this guard, and
    // clearDraft with it, shut for the rest of the browser install.
    const drawn = new Set(messages.map(m => m.outboxId));
    const coversTheOutbox = readOutbox().every(item => drawn.has(item.id));
    if (!coversTheOutbox) return;
    if (!messages.length && !chatInput.value) { clearDraft(); return; }
    writeJson(DRAFT_KEY, {
        savedAt: Date.now(),
        conversationId: currentConversationId,
        coachType: conversationCoach[currentConversationId] || 'none',
        composerText: chatInput.value,
        language: activeLanguage,
        languageMode,
        activeSetup,
        // Travels with the snapshot because the turns it groups do: a reload
        // between two offline sends would otherwise mint a fresh key for the
        // second one and split one chat across two server conversations.
        pendingChatKey,
        messages,
    });
}

function saveDraftSoon() {
    clearTimeout(draftTimer);
    draftTimer = setTimeout(saveDraftNow, 300);
}

// Refused while the outbox still holds a turn. A queued turn's pending bubble
// exists only in this snapshot, and settleQueued needs it on screen to land the
// replayed answer — so an emptied chat pane (resetToSetup, a new chat, the noam
// shell) must not be allowed to take the undelivered turn down with it.
function clearDraft() {
    clearTimeout(draftTimer);
    if (readOutbox().length > 0) return;
    try { localStorage.removeItem(DRAFT_KEY); } catch {}
}

/**
 * Redraw the last snapshot over the empty chat pane. Only worth doing when there
 * is something to rescue — typed text, an undelivered turn, or an unreachable
 * server; otherwise a plain reload should still land on a fresh chat the way it
 * always has. Returns true when it took over the screen, so the caller can skip
 * startNewChat().
 */
// 'spanish-words' is what a draft saved before the language map called the 字 screen.
const isWordsSetup = setup => setup === 'language-words' || setup === 'spanish-words';

function restoreDraft() {
    const draft = readJson(DRAFT_KEY);
    if (!draft || !draft.messages || !draft.messages.length) return false;
    if (serverReachable && !draft.composerText && readOutbox().length === 0) return false;

    // A coach's topic grid renders outside addMessage, so its snapshot is nothing
    // but an orphaned welcome bubble: restoring it would show an instruction whose
    // grid is gone, and the composer would send the answer as prose. Better to
    // start clean — carrying the typed text across, since that much does survive.
    // 字 is the exception, and the reason this is a split rather than a blanket
    // bail: its entire UI *is* that one bubble, so it restores faithfully.
    const wordsSetup = isWordsSetup(draft.activeSetup);
    const gridSetup = draft.activeSetup && !wordsSetup;
    // A language line is the one setup that lets a real turn be sent from its own screen
    // (once a topic is picked), and activeSetup only clears when the answer
    // arrives — so a queued turn can be sitting inside a grid snapshot. It
    // outranks the orphaned welcome: wiping the pane would take its bubble with
    // it and leave the replayed answer nothing to land on.
    const queuedTurn = draft.messages.some(m => m.outboxId);
    if (gridSetup && !queuedTurn) {
        if (!draft.composerText) return false;
        chatInput.value = draft.composerText;
        autoResize();
        return false;
    }

    if (draft.pendingChatKey) pendingChatKey = draft.pendingChatKey;
    currentConversationId = draft.conversationId || null;
    const coachType = draft.coachType || 'none';
    if (currentConversationId) conversationCoach[currentConversationId] = coachType;
    if (LANGUAGES[draft.language]) activeLanguage = draft.language;
    activateLanguageOf(coachType);

    chatMessages.innerHTML = '';
    draft.messages.forEach(m => {
        const el = addMessage(m.content, m.role, m.attachments, m.sentences, m.question, m.corrections);
        if (!m.outboxId) return;
        el.classList.add('pending');
        el._snapshot.outboxId = m.outboxId;
    });
    chatInput.value = draft.composerText || '';
    autoResize();
    resetSetupState();
    // 字 is the only setup worth carrying over: restoring it is what makes the
    // redrawn "pega palabras" prompt route a pasted list to the 字 quiz instead of
    // posting it to /api/chat as prose. A grid setup that got this far did so on
    // the strength of its queued turn and its grid is gone, so keeping its name
    // would only make sendMessage refuse the next message ("Elige un tema primero").
    activeSetup = wordsSetup ? 'language-words' : null;
    setCoachRadio(coachType);
    setLanguageMode(isConversationSlug(coachType) ? 'conversation' : draft.languageMode || draft.spanishMode || 'language');
    highlightActiveConversation();
    activateQuiz();
    return true;
}

function readOutbox() {
    const items = readJson(OUTBOX_KEY);
    return Array.isArray(items) ? items : [];
}

/**
 * Queue a turn for replay, or null when the queue would not take it.
 *
 * The caller has already cleared the composer, so the queue is about to hold the
 * only copy of this text. If the write did not land there is nothing to replay
 * it from, and a bubble marked `pending` would be promising a send that can
 * never happen — the caller has to be told so it can hand the text back instead.
 */
function queueSend(body, javaAwaiting = false) {
    const item = {
        id: newId(),
        queuedAt: Date.now(),
        chatKey: body.conversationId || pendingChatKey,
        // javaAwaitingQuestion is global and one-shot, so a turn that leaves for the
        // queue has to take it along: left set, an unrelated direct send's answer
        // would spend it, and the replayed question would arrive with no controls.
        ...(javaAwaiting && { javaAwaiting: true }),
        body,
    };
    return writeJson(OUTBOX_KEY, [...readOutbox(), item]) ? item : null;
}

function dropFromOutbox(id) {
    writeJson(OUTBOX_KEY, readOutbox().filter(i => i.id !== id));
}

/**
 * Hand a freshly minted conversation to the turns of that same chat still
 * waiting in the queue, on disk and — during a drain — in the list being
 * iterated. Holding the id only in a variable loses it the moment the drain
 * stops early or the mint happens on a direct send instead: the next flush would
 * post the rest of that chat with conversationId: null and mint a second server
 * conversation for what the user sees as one chat.
 *
 * `queued` is the drain's own in-memory copy (already read before the loop) and
 * `minterId` the item that did the minting, since it has left the stored queue
 * but not that copy.
 */
function adoptMintedConversation(chatKey, conversationId, queued = null, minterId = null) {
    if (!conversationId) return;
    const redirect = item => {
        if (item.id === minterId || item.chatKey !== chatKey || item.body.conversationId) return item;
        // coachType/topic is how a turn asks to *start* a coach chat, and the
        // server refuses it next to a conversationId ("coachType can only be set
        // when starting a new chat"). That chat exists now, so only the id stays.
        const { coachType, topic, ...body } = item.body;
        return { ...item, body: { ...body, conversationId } };
    };
    if (queued) queued.forEach((item, i) => { queued[i] = redirect(item); });
    writeJson(OUTBOX_KEY, readOutbox().map(redirect));
}

/**
 * How long a chat turn may hold the connection open before it is abandoned.
 *
 * Minutes, not seconds: no response headers arrive until the model has finished
 * generating (server-side timeout is 5m). Shared by the direct send and the
 * replay drain, because a half-open socket — a phone moving from WiFi to
 * cellular — strands either one the same way. A function rather than a constant
 * so the e2e suite can shrink it and watch the timer fire.
 */
function turnTimeoutMs() {
    return 6 * 60 * 1000;
}

// fetch() rejects with a TypeError when the request never left the device or the
// host couldn't be resolved. A timeout arrives as an AbortError and a rejection
// from the server as our own Error — both may have been processed already, so
// only a TypeError is safe to replay automatically.
function isNetworkFailure(error) {
    return error instanceof TypeError || error.message === 'Failed to fetch';
}

/**
 * Replay queued turns oldest-first, stopping at the first still-unreachable send.
 *
 * Guarded against re-entry: a phone waking on the home network fires `online` and
 * `visibilitychange` back to back, and two overlapping drains would both read the
 * queue before either could remove anything — POSTing every item twice, which the
 * server happily persists twice. (The guard is per-tab; two tabs sharing this
 * origin's localStorage would still double-send.)
 */
async function flushOutbox() {
    if (flushing) return;
    const items = readOutbox();
    if (!items.length) return;
    flushing = true;
    try {
        for (const item of items) {
            // A turn the server already refused is never sent again. It is still
            // here because the chat it came from was off screen when the refusal
            // arrived; every drain is another chance to hand its text back.
            if (item.rejected) { failQueued(item, new Error(item.rejected)); continue; }
            // settleQueued renders, and a malformed answer can throw from there —
            // long after the turn was delivered and dropped from the queue. Same
            // distinction sendMessage draws with its own flag: past this point a
            // failure says nothing about whether the server is reachable, so it
            // must not stop the drain or flip the UI offline.
            let delivered = false;
            // `flushing` is held for the whole of this await, and every other way
            // into the drain — `online`, `visibilitychange`, the next successful
            // send — short-circuits on it. A socket that goes half-open would
            // therefore wedge the queue for the rest of the session while the
            // banner kept promising the send would resume, so the replay takes
            // the same deadline the direct send does.
            const controller = new AbortController();
            const abortTimer = setTimeout(() => controller.abort(), turnTimeoutMs());
            try {
                const response = await apiFetch('/chat', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(item.body),
                    signal: controller.signal,
                });
                const data = await response.json().catch(() => ({}));
                delivered = true;
                // The server answered, whatever it answered — so the banner must
                // stop claiming it is unreachable.
                setServerReachable(true);
                if (response.ok) {
                    dropFromOutbox(item.id);
                    if (!item.body.conversationId)
                        adoptMintedConversation(item.chatKey, data.conversationId, items, item.id);
                    settleQueued(item, data);
                } else {
                    // Terminal: a rejection will not become an acceptance on retry,
                    // so this turn is done being sent — but its text is never
                    // silently destroyed, which is failQueued's whole job.
                    failQueued(item, new Error(data.message || 'A queued message was rejected'));
                    // The same stale id sendMessage drops on a 404: the text is back in
                    // the composer, and the next send must mint a chat of its own.
                    const foreign = response.status === 404 && authRequired && item.body.conversationId;
                    if (foreign && item.body.conversationId === currentConversationId) {
                        currentConversationId = null;
                        pendingChatKey = newChatKey();
                        highlightActiveConversation();
                    }
                }
            } catch (e) {
                if (delivered) {
                    console.warn('A replayed answer could not be rendered:', e);
                    continue;
                }
                // The session ended and the login screen is up. Not an outage and not
                // a rejection: the turn stays queued, untouched, and the drain resumes
                // from watchSession's sign-in handler.
                if (e instanceof SignInRequiredError) break;
                // An abort lands here too, and wants the same treatment a dropped
                // connection gets: the turn stays queued, the drain stops, and the
                // banner says so. Its clientTurnId is what stops the retry from
                // double-posting a turn the server did take.
                setServerReachable(false);
                break;
            } finally {
                clearTimeout(abortTimer);
            }
        }
    } finally {
        flushing = false;
    }
    renderOutboxNote();
    loadConversations();
}

/** The on-screen bubble a queued turn was drawn as, if it is still mounted. */
function pendingBubble(item) {
    return [...chatMessages.querySelectorAll('.message.user.pending')]
        .find(el => el._snapshot && el._snapshot.outboxId === item.id);
}

/**
 * A replayed turn the server refused. The text lives nowhere else by now — the
 * composer was cleared when it was queued — so it has to come back to the user,
 * and to the right chat: `chatInput` and `chatMessages` are whatever pane is
 * mounted, which during a drain need not be the one this turn came from. Its own
 * bubble being on screen is the proof that it is, exactly as settleQueued reads
 * that same signal. Otherwise the turn stays queued — never sent again, but
 * still holding its chat's draft snapshot open — until that chat is back.
 */
function failQueued(item, error) {
    const bubble = pendingBubble(item);
    if (bubble) {
        dropFromOutbox(item.id);
        bubble.remove();
        // The composer stayed free while this turn waited, so it may already hold
        // a newer draft. Both texts exist nowhere else, so the rejected one goes
        // in above the draft rather than over it.
        const typed = chatInput.value;
        chatInput.value = typed ? `${item.body.message}\n\n${typed}` : item.body.message;
        autoResize();
        if (item.javaAwaiting) javaAwaitingQuestion = true;
        addError(error, typed
            ? ' Retry: your message has been restored above the draft you were typing — edit and press Enter.'
            : ' Retry: your message has been restored — press Enter to send again.');
        return;
    }
    writeJson(OUTBOX_KEY, readOutbox().map(i =>
        i.id === item.id ? { ...i, rejected: error.message } : i));
}

/** Land a replayed turn's answer, but only when its pending bubble is on screen. */
function settleQueued(item, data) {
    const bubble = pendingBubble(item);
    if (!bubble) return;
    bubble.classList.remove('pending');
    delete bubble._snapshot.outboxId;
    currentConversationId = data.conversationId;
    // A coach-first turn takes its setup screen down with it, exactly as
    // sendMessage's own success path does and for the same reason: the chat it
    // asked for exists now, so the next message must not resend coachType/topic
    // alongside the id it just minted.
    if (item.body.coachType) { activeSetup = null; selectedTopic = null; }
    // addMessage always appends, but the later queued turns' bubbles are already
    // mounted below this one — so the answer is moved up under the turn it
    // answers, which is also the order snapshotMessages then persists.
    // Never spoken: a replayed answer arrives whenever the network comes back, long
    // after the user stopped waiting for it.
    const answer = addMessage(data.answer, 'assistant', null, data.sentences, data.question, data.corrections);
    bubble.after(answer);
    // The token this turn carried into the queue comes back with its answer — and
    // that answer was moved up under its own turn, so it need not be the last
    // assistant bubble in the pane: activateQuiz is told which bubble it is.
    if (item.javaAwaiting) javaAwaitingQuestion = true;
    activateQuiz(answer);
    saveDraftNow();
}

function setServerReachable(reachable) {
    serverReachable = reachable;
    renderOutboxNote();
}

function renderOutboxNote() {
    if (!offlineBanner) return;
    const items = readOutbox();
    // A rejected turn is queued but not waiting to be sent — it is waiting for
    // its own chat to come back on screen — so it is counted separately or the
    // banner would promise a send that will never happen.
    const rejected = items.filter(i => i.rejected).length;
    const queued = items.length - rejected;
    const plural = queued === 1 ? 'message' : 'messages';
    let text = '';
    if (serverReachable) text = queued ? `⏳ ${queued} ${plural} queued — sending…` : '';
    else text = queued
        ? `⏳ Offline — ${queued} ${plural} queued; sending resumes when the server is reachable.`
        : '⏳ Offline — the server is unreachable. Keep typing; your draft is saved on this device.';
    if (rejected) {
        const note = rejected === 1
            ? '⚠️ A rejected message is waiting in the chat it came from.'
            : `⚠️ ${rejected} rejected messages are waiting in the chats they came from.`;
        text = text ? `${text} ${note}` : note;
    }
    offlineBanner.textContent = text;
    offlineBanner.hidden = !text;
}

function languageModeToggles() {
    return [...document.querySelectorAll('.language-mode-toggle')];
}

/** The 語/字/文/谈 toggle of one language line (the active one by default), or null. */
function languageModeToggle(key = activeLanguage) {
    return document.querySelector(`.language-mode-toggle[data-language="${key}"]`);
}

// Paints the active line's glyph; every other line rests on 語.
function setLanguageMode(mode) {
    languageMode = mode;
    languageModeToggles().forEach(toggle => {
        const shown = toggle.dataset.language === activeLanguage ? mode : 'language';
        toggle.querySelectorAll('.mode-btn').forEach(b => {
            const active = b.dataset.mode === shown;
            b.classList.toggle('active', active);
            b.setAttribute('aria-pressed', String(active));
        });
    });
}

// Selecting any glyph also selects its language's coach. Right after word feedback,
// choosing 語/字 re-drills the missed words — into sentence practice or a fresh
// quiz — the same outcome as the two in-dialog buttons.
function hintsFromOpenChat() {
    const blocks = chatMessages.querySelectorAll('.sentence-cards');
    if (!blocks.length) return [];
    const seen = new Set();
    const words = [];
    for (const part of [...blocks[blocks.length - 1].querySelectorAll('.hint-icon')]
        .flatMap(icon => (icon.dataset.tooltip || '').split(','))) {
        const word = part.trim();
        const key = word.toLowerCase();
        if (word && !seen.has(key)) { seen.add(key); words.push(word); }
    }
    return words;
}

// Per-glyph dispatch: 語/字 keep every side-effect the old flip handler had
// (missed-words shortcuts, re-drilling an open 語 chat); 文 always opens the
// noam documents shell with none of those shortcuts.
function selectLanguageMode(mode, key = activeLanguage) {
    // Re-clicking the already-active glyph is a no-op — it must not discard an
    // open chat via onCoachSelected(<language>) → resetToSetup(). The one
    // exception: a pending missed-words drill still needs to fire even when its
    // glyph is already the active mode (e.g. re-clicking 語 after word feedback).
    // 谈 is exempt while no open 谈 chat can take a turn (none open, or a closed one):
    // its click is what starts one.
    const startsConversation = mode === 'conversation' && (!isVoiceChat() || isClosedChat());
    const sameLine = key === activeLanguage;
    if (sameLine && mode === languageMode && !startsConversation && !(pendingMissedWords && pendingMissedWords.length)) return;
    // Missed words and an open chat's hints are the previous line's vocabulary.
    if (!sameLine) pendingMissedWords = null;
    setCoachRadio(key);
    setLanguageMode(mode);
    if (mode === 'conversation') {
        startLanguageConversation();
        return;
    }
    if (mode === 'documents') {
        enterNoamSetup();
        return;
    }
    if (pendingMissedWords && pendingMissedWords.length) {
        if (mode === 'language') practiceMissed(pendingMissedWords);
        else retryMissedInWords(pendingMissedWords);
        return;
    }
    const hints = mode === 'words' && sameLine ? hintsFromOpenChat() : [];
    if (hints.length) retryMissedInWords(hints);
    else onCoachSelected(key);
}

// ── Mobile drawers ───────────────────────────────────────────

function openDrawer(panel, toggle) {
    closeDrawers();
    panel.classList.add('open');
    toggle.setAttribute('aria-expanded', 'true');
    drawerBackdrop.hidden = false;
}

function closeDrawers() {
    sidebar.classList.remove('open');
    coachPanel.classList.remove('open');
    sidebarToggle.setAttribute('aria-expanded', 'false');
    coachToggle.setAttribute('aria-expanded', 'false');
    drawerBackdrop.hidden = true;
}

function toggleDrawer(panel, toggle) {
    document.body.classList.add('drawer-anim');
    if (panel.classList.contains('open')) closeDrawers();
    else openDrawer(panel, toggle);
}

// ── Coach panel ──────────────────────────────────────────────

// The radio group mirrors the open conversation's coach: selecting a coach creates a
// fresh coach chat and stays there; opening a conversation from history sets the radio
// to its stored coach (a programmatic check fires no change event, so this never loops).
function setCoachRadio(value) {
    // 語 and 谈 chats have coach types of their own but live under their language's radio,
    // and checking that radio puts the language in front.
    const language = LANGUAGES[value] || languageForSlug(value);
    if (language) {
        activeLanguage = language.key;
        value = language.key;
    }
    const radio = document.querySelector(`input[name="coach"][value="${value}"]`)
        || document.querySelector('input[name="coach"][value="none"]');
    radio.checked = true;
}

function setCoachRadiosDisabled(disabled) {
    document.querySelectorAll('input[name="coach"]').forEach(r => { r.disabled = disabled; });
}

// Clear the state that drives sendMessage's dispatch (as opposed to
// languageMode, which only drives the 語/字/文/谈 glyph pixels). Anything that
// enters a coach setup screen or opens a persisted conversation must call
// this so sendMessage doesn't keep routing to a setup that's no longer shown.
function resetSetupState() {
    activeSetup = null;
    selectedTopic = null;
    pendingMissedWords = null;
    javaAwaitingQuestion = false;
}

async function onCoachSelected(value) {
    coachNote.textContent = '';
    resetSetupState();
    if (value === 'none') {
        startNewChat();
        return;
    }
    if (LANGUAGES[value]) {
        // A radio click on another line arrives with the previous line's glyph still set.
        if (value !== activeLanguage) {
            activeLanguage = value;
            setLanguageMode('language');
        }
        if (languageMode === 'words') {
            enterWordsSetup();
        } else if (languageMode === 'documents') {
            enterNoamSetup();
        } else if (languageMode === 'conversation') {
            // Only an explicit 谈 click starts a (billed) conversation: the radio,
            // left on 谈 by an earlier chat, falls back to the 語 setup screen.
            setLanguageMode('language');
            enterLanguageSetup();
        } else {
            enterLanguageSetup();
        }
        return;
    }
    if (value === 'claude-architect') {
        enterCertSetup();
        return;
    }
    if (value === 'java') {
        enterJavaSetup();
        return;
    }
    if (value === 'system-design') {
        enterSystemDesignSetup();
        return;
    }

    await startCoachChat({
        message: '',
        coachType: value,
        model: currentModel,
        effort: currentEffort,
    }, 'Failed to start coach chat');
}

// Start (or fail to start) a coach conversation from a ready request body.
// Refresh the sidebar first so the coach map knows the new conversation, then
// open it (which also keeps the radio on the chosen coach). openOpts forwards
// through to openConversation — e.g. noam.js's chooseTopicThenPractice passes
// {preserveNoamSource: true} so the topic screen it inserts before this call
// doesn't cost the noam lexemeId cache the same way practiceMissed already
// protects its own (topic-less) route into 語.
// onFailure, if given, replaces the default startNewChat() recovery on a failed
// POST — for a caller whose current screen is the only way back to data that
// startNewChat's resetSetupState() would otherwise wipe (e.g. noam.js's
// chooseTopicThenPractice and pendingMissedWords).
async function startCoachChat(body, errorLabel, openOpts, onFailure) {
    activeSetup = null;
    setCoachRadiosDisabled(true);
    chatMessages.innerHTML = '';
    const loadingMessage = createLoadingMessage();
    chatMessages.appendChild(loadingMessage);

    try {
        const response = await apiFetch('/chat', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body),
        });
        if (!response.ok) {
            const err = await response.json().catch(() => ({}));
            throw new Error(err.message || errorLabel);
        }
        const data = await response.json();
        await loadConversations();
        await openConversation(data.conversationId, openOpts);
        return data;
    } catch (error) {
        if (onFailure) onFailure();
        else startNewChat();
        addError(error);
        return null;
    } finally {
        setCoachRadiosDisabled(false);
    }
}

// 谈: no topic screen — the tutor opens the conversation straight away, and that
// opening is the first live reply, so it is read aloud.
// A second 谈 tap while the first start is in flight would mint a second chat.
let conversationStarting = false;

async function startLanguageConversation() {
    if (conversationStarting) return;
    conversationStarting = true;
    try {
        const data = await startCoachChat({
            message: '',
            coachType: lang().convSlug,
            model: currentModel,
            effort: currentEffort,
        }, 'Failed to start conversation');
        if (data && data.conversationId === currentConversationId) speakLive(data.answer);
    } finally {
        conversationStarting = false;
    }
}

async function enterLanguageSetup() {
    const key = activeLanguage;
    const topics = await enterTopicSetup({
        welcome: t('welcome'),
        setupName: 'language',
        endpoint: `/coaches/${key}/topics`,
        gridId: 'topicGrid',
        cached: languageTopics[key],
        render: renderLanguageTopicSections,
        onPick: topic => { selectedTopic = topic; setActive('.topic-button', 'topic', topic); },
    });
    if (topics) languageTopics[key] = topics;
}

// Clear the chat pane back to an in-panel setup screen — no conversation open.
function resetToSetup() {
    setReadOnly(null);
    currentConversationId = null;
    pendingChatKey = newChatKey();
    chatMessages.innerHTML = '';
    highlightActiveConversation();
    coachNote.textContent = '';
}

function enterWordsSetup() {
    resetToSetup();
    pendingMissedWords = null;
    addMessage(t('wordsPrompt', `<span data-tooltip="${GLYPH_LABELS['字']}">字</span>`), 'assistant');
    activeSetup = 'language-words';
}

// Fetch one coach's topic list. Split out of enterTopicSetup because that function
// wipes the pane before it fetches and calls startNewChat() on failure — fine for a
// setup screen entered from a radio click, fatal for a caller whose current screen is
// the only way back to its data (noam.js's chooseTopicThenPractice and its graded
// results). Such a caller loads the topics itself first, then passes them as `cached`.
async function fetchTopics(endpoint) {
    const resp = await apiFetch(endpoint);
    const data = await resp.json();
    if (!resp.ok) throw new Error(data.message || 'Failed to load topics');
    return data;
}

// Render a coach's topic grid, lazily fetching (and returning) its topic list.
// Returns null if loading failed, so the caller keeps its existing cache.
async function enterTopicSetup({ welcome, setupName, endpoint, gridId, cached, onPick, render = renderTopicGrid }) {
    resetToSetup();
    addMessage(welcome, 'assistant');
    activeSetup = setupName;

    let topics = cached;
    if (!topics) {
        try {
            topics = await fetchTopics(endpoint);
        } catch (e) {
            startNewChat();
            addError(e);
            return null;
        }
    }
    render(gridId, topics, onPick);
    return topics;
}

// Build one clickable topic button (shared by the flat grid and the level sections).
function topicButton(topic, onClick) {
    const btn = document.createElement('button');
    btn.className = 'topic-button';
    btn.dataset.topic = topic;
    btn.textContent = topic;
    btn.addEventListener('click', () => onClick(topic));
    return btn;
}

function renderTopicGrid(gridId, topics, onClick) {
    const grid = document.createElement('div');
    grid.className = 'topic-grid';
    grid.id = gridId;
    topics.forEach(t => grid.appendChild(topicButton(t, onClick)));
    chatMessages.appendChild(grid);
}

// Language topics arrive as ordered { level, topics } sections; render each as a
// labelled column (e.g. B1, B2) of buttons in workbook order.
function renderLanguageTopicSections(gridId, sections, onClick) {
    const wrap = document.createElement('div');
    wrap.className = 'topic-sections';
    wrap.id = gridId;
    sections.forEach(({ level, topics }) => {
        const section = document.createElement('div');
        section.className = 'topic-section';
        const heading = document.createElement('h4');
        heading.textContent = level;
        section.appendChild(heading);
        const pairs = document.createElement('div');
        pairs.className = 'topic-pairs';
        topics.forEach(t => pairs.appendChild(topicButton(t, onClick)));
        section.appendChild(pairs);
        wrap.appendChild(section);
    });
    chatMessages.appendChild(wrap);
}

async function enterCertSetup() {
    const topics = await enterTopicSetup({
        welcome: CLAUDE_WELCOME,
        setupName: 'claude-architect',
        endpoint: '/coaches/claude-architect/topics',
        gridId: 'certTopicGrid',
        cached: certTopics,
        onPick: t => startCertChat(t),
    });
    if (topics) certTopics = topics;
}

async function startCertChat(topic) {
    await startCoachChat({
        message: '',
        coachType: 'claude-architect',
        topic,
        model: currentModel,
        effort: currentEffort,
    }, 'Failed to start quiz');
}

// Returns whether the turn was actually sent: a click landing while an earlier
// send is still in flight does nothing, and its caller's one-shot state (the Java
// coach's flag, a hint button's own disable) must not be spent on a non-send.
function sendQuizReply(text) {
    if (chatInput.disabled) return false;
    chatInput.value = text;
    sendMessage();
    return true;
}

async function enterJavaSetup() {
    const topics = await enterTopicSetup({
        welcome: JAVA_WELCOME,
        setupName: 'java',
        endpoint: '/coaches/java/topics',
        gridId: 'javaTopicGrid',
        cached: javaTopicsCache,
        render: renderJavaTopicGrid,
        onPick: t => startJavaChat(t),
    });
    if (topics) javaTopicsCache = topics;
}

// The Java topic grid adds one extra button beyond the plain per-topic ones: a
// global "Random question" pick (confirmed 2026-09-23, §4 Q2) that starts one of
// the real topics at random and stays in it — no cross-topic pooling.
function renderJavaTopicGrid(gridId, topics, onClick) {
    renderTopicGrid(gridId, topics, onClick);
    appendRandomButton(gridId, topics, onClick, '🎲 Random question');
}

function appendRandomButton(gridId, topics, onClick, label) {
    const randomBtn = document.createElement('button');
    randomBtn.className = 'topic-button random-topic-button';
    randomBtn.textContent = label;
    randomBtn.addEventListener('click', () => onClick(topics[Math.floor(Math.random() * topics.length)]));
    document.getElementById(gridId).appendChild(randomBtn);
}

async function startJavaChat(topic) {
    javaAwaitingQuestion = true;
    // openConversation (which startCoachChat calls on success) runs resetSetupState()
    // — which clears this same flag — right before it calls activateQuiz(), so the
    // flag set above must be told to survive that reset; see the preserveJavaFlow
    // handling in openConversation.
    await startCoachChat({
        message: '',
        coachType: 'java',
        topic,
        model: currentModel,
        effort: currentEffort,
    }, 'Failed to start interview', { preserveJavaFlow: true });
}

async function enterSystemDesignSetup() {
    const topics = await enterTopicSetup({
        welcome: SYSTEM_DESIGN_WELCOME,
        setupName: 'system-design',
        endpoint: '/coaches/system-design/topics',
        gridId: 'systemDesignTopicGrid',
        cached: systemDesignTopicsCache,
        render: renderSystemDesignTopicGrid,
        onPick: t => startSystemDesignChat(t),
    });
    if (topics) systemDesignTopicsCache = topics;
}

// The per-case buttons, then 🎲 Random (picks among the cases only — the drill is not a
// case and never comes up at random), then the Fundamentals drill as its own button.
function renderSystemDesignTopicGrid(gridId, topics, onClick) {
    renderTopicGrid(gridId, topics, onClick);
    appendRandomButton(gridId, topics, onClick, '🎲 Random case');
    const drillBtn = topicButton(SYSTEM_DESIGN_DRILL, onClick);
    drillBtn.classList.add('drill-topic-button');
    document.getElementById(gridId).appendChild(drillBtn);
}

async function startSystemDesignChat(topic) {
    // Only the drill asks questions one at a time, so only it arms the Java-style
    // hint / reveal / next row; an interview is free-form dialogue.
    const drill = topic === SYSTEM_DESIGN_DRILL;
    if (drill) javaAwaitingQuestion = true;
    await startCoachChat({
        message: '',
        coachType: 'system-design',
        topic,
        model: currentModel,
        effort: currentEffort,
    }, drill ? 'Failed to start drill' : 'Failed to start interview', { preserveJavaFlow: drill });
}

// ── Attachment validation & state ────────────────────────────

const ALLOWED_TYPES = new Set([
    'image/png', 'image/jpeg', 'image/gif', 'image/webp',
    'application/pdf', 'text/plain', 'text/markdown', 'text/csv',
    'application/json', 'application/xml', 'application/zip',
]);
const ALLOWED_EXT    = /\.(png|jpe?g|gif|webp|pdf|txt|md|csv|json|xml|zip)$/i;
const MAX_FILE_SIZE  = 32 * 1024 * 1024;
const MAX_FILE_COUNT = 20;

// Client-side id for a pending attachment (never sent to the server). crypto.randomUUID
// only exists in a secure context (HTTPS or localhost), so it is undefined when the page
// is opened over plain http from another machine — fall back to a timestamp+random id.
const uid = () =>
    (crypto.randomUUID?.() ?? `att-${Date.now()}-${Math.random().toString(36).slice(2)}`);

async function addFiles(fileList) {
    let firstError = null;
    for (const file of Array.from(fileList)) {
        if (pendingAttachments.length >= MAX_FILE_COUNT) {
            firstError = firstError || `Max ${MAX_FILE_COUNT} files per message`;
            break;
        }
        if (!ALLOWED_TYPES.has(file.type) && !ALLOWED_EXT.test(file.name)) {
            firstError = firstError || `"${file.name}" is not a supported type`;
            continue;
        }
        if (file.size > MAX_FILE_SIZE) {
            firstError = firstError || `"${file.name}" exceeds the 32 MB limit`;
            continue;
        }
        // dedupe by name + size
        if (pendingAttachments.some(a => a.file.name === file.name && a.file.size === file.size)) continue;

        // Copy the bytes into memory now. A File from the picker or drag-drop only
        // references the disk file, and Chrome aborts the whole request with
        // ERR_UPLOAD_FILE_CHANGED if that file is touched before fetch reads it
        // (macOS keeps rewriting fresh screenshots, cloud sync touches files too).
        let copy;
        try {
            copy = new File([await file.arrayBuffer()], file.name, { type: file.type });
        } catch {
            firstError = firstError || `Couldn't read "${file.name}" — try attaching it again`;
            continue;
        }

        const kind = (copy.type === 'application/zip' || /\.zip$/i.test(copy.name)) ? 'ZIP'
                   : copy.type.startsWith('image/') ? 'IMAGE'
                   : 'DOCUMENT';
        pendingAttachments.push({
            id: uid(),
            file: copy,
            kind,
            objectUrl: kind === 'IMAGE' ? URL.createObjectURL(copy) : null,
        });
    }
    composerError.textContent = firstError || '';
    renderAttachmentStrip();
}

function renderAttachmentStrip() {
    if (!pendingAttachments.length) {
        attachmentStrip.hidden = true;
        attachmentStrip.innerHTML = '';
        chatInput.placeholder = 'Message Claude...';
        return;
    }
    attachmentStrip.hidden = false;
    chatInput.placeholder = 'Add a message (optional)...';
    attachmentStrip.innerHTML = '';
    pendingAttachments.forEach(a => attachmentStrip.appendChild(buildPendingChip(a)));
}

function buildPendingChip(a) {
    const chip = document.createElement('div');
    if (a.kind === 'IMAGE') {
        chip.className = 'attachment-chip image-chip';
        const img = document.createElement('img');
        img.src = a.objectUrl;
        img.alt = a.file.name;
        img.className = 'chip-thumbnail';
        chip.appendChild(img);
    } else {
        chip.className = `attachment-chip ${a.kind === 'ZIP' ? 'zip-chip' : 'doc-chip'}`;
        const icon = document.createElement('span');
        icon.className = 'chip-icon';
        icon.setAttribute('aria-hidden', 'true');
        icon.textContent = a.kind === 'ZIP' ? '🗜' : '📄';
        const info = document.createElement('div');
        info.className = 'chip-info';
        const name = document.createElement('span');
        name.className = 'chip-name';
        name.textContent = a.file.name;
        const meta = document.createElement('span');
        meta.className = 'chip-meta';
        meta.textContent = a.kind === 'ZIP' ? 'will be expanded' : formatSize(a.file.size);
        info.appendChild(name);
        info.appendChild(meta);
        chip.appendChild(icon);
        chip.appendChild(info);
    }
    chip.appendChild(buildRemoveButton(a.id, a.file.name));
    return chip;
}

function buildRemoveButton(id, filename) {
    const btn = document.createElement('button');
    btn.className = 'chip-remove';
    btn.setAttribute('aria-label', `Remove ${filename}`);
    btn.textContent = '×';
    btn.addEventListener('click', () => {
        const idx = pendingAttachments.findIndex(a => a.id === id);
        if (idx === -1) return;
        const [removed] = pendingAttachments.splice(idx, 1);
        if (removed.objectUrl) URL.revokeObjectURL(removed.objectUrl);
        composerError.textContent = '';
        renderAttachmentStrip();
        if (!pendingAttachments.length) chatInput.focus();
    });
    return btn;
}

function formatSize(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1048576) return `${Math.round(bytes / 1024)} KB`;
    return `${(bytes / 1048576).toFixed(1)} MB`;
}

// ── Paste ────────────────────────────────────────────────────

function handlePaste(e) {
    const imageFiles = Array.from(e.clipboardData?.items || [])
        .filter(item => item.kind === 'file' && item.type.startsWith('image/'))
        .map(item => {
            const raw = item.getAsFile();
            return new File([raw], `pasted-${Date.now()}.png`, { type: raw.type });
        });
    if (!imageFiles.length) return;
    e.preventDefault();
    addFiles(imageFiles);
}

// ── Drag and drop ────────────────────────────────────────────

function setupDragAndDrop() {
    const container = document.querySelector('.chat-input-container');
    let dragCounter = 0;

    // 文 mode brings its own drop zone on the documents grid, and its composer can't send
    // anything anyway, so the composer's drag affordances stand down there: otherwise both
    // overlays light up at once and a near-miss drop becomes an unsendable attachment.
    const isFileDrag = e => activeSetup !== 'noam' && e.dataTransfer?.types?.includes('Files');

    document.addEventListener('dragenter', (e) => {
        if (!isFileDrag(e)) return;
        e.preventDefault();
        if (++dragCounter === 1) {
            container.classList.add('drag-over');
            dropOverlay.hidden = false;
        }
    });

    document.addEventListener('dragleave', () => {
        dragCounter = Math.max(0, dragCounter - 1);
        if (dragCounter === 0) {
            container.classList.remove('drag-over');
            dropOverlay.hidden = true;
        }
    });

    document.addEventListener('dragover', (e) => { if (isFileDrag(e)) e.preventDefault(); });

    // Prevent near-miss drops from navigating the page
    window.addEventListener('drop', (e) => {
        e.preventDefault();
        dragCounter = 0;
        container.classList.remove('drag-over');
        dropOverlay.hidden = true;
    });

    container.addEventListener('drop', (e) => {
        if (activeSetup === 'noam') return;
        addFiles(e.dataTransfer.files);
    });
}

// ── Model / effort ───────────────────────────────────────────

async function loadModels() {
    let data = null;
    let reached = false;
    try {
        const response = await apiFetch('/models');
        // A response arriving is what proves the server is there, whatever it
        // says — the same evidence the send paths use. An error body is still an
        // answer, so it clears the banner even though it is unusable below.
        reached = true;
        data = await response.json();
        // ApiExceptionHandler serialises a failure as perfectly good JSON, so a
        // 500 parses cleanly and the catch never runs. Caching that would poison
        // the payload an offline cold start depends on, and leave data.models
        // undefined — and this runs first in the boot chain, unguarded, so the
        // throw would take restoreDraft and the outbox replay down with it.
        if (response.ok && Array.isArray(data?.models)) writeJson(MODELS_KEY, data);
        else data = readJson(MODELS_KEY);
    } catch (e) {
        // Offline cold start: the cached payload keeps the model rail usable and,
        // more importantly, gives a queued turn a model key to be replayed with.
        data = readJson(MODELS_KEY);
        console.warn('Could not reach /api/models; falling back to the cached payload:', e);
    }
    setServerReachable(reached);
    // A cache written by an older build, or none at all, is no reason to strand
    // the boot chain either.
    if (!data || !Array.isArray(data.models)) return;

    models = data.models;
    effortLevels = data.effortLevels;
    currentModel = data.defaultModel;
    currentEffort = data.defaultEffort;

    modelButtons.innerHTML = '';
    models.forEach(m => {
        const btn = document.createElement('button');
        btn.className = 'model-button';
        btn.textContent = m.label;
        btn.dataset.key = m.key;
        if (m.key === currentModel) btn.classList.add('active');
        btn.addEventListener('click', () => selectModel(m.key));
        modelButtons.appendChild(btn);
    });

    effortSelect.innerHTML = effortLevels
        .map(level => `<option value="${level}">${level}</option>`)
        .join('');
    effortSelect.value = currentEffort;

    applyEffortAvailability();
}

function setActive(selector, attr, value) {
    document.querySelectorAll(selector).forEach(el => {
        el.classList.toggle('active', el.dataset[attr] === value);
    });
}

function selectModel(key) {
    currentModel = key;
    setActive('.model-button', 'key', key);
    applyEffortAvailability();
}

function applyEffortAvailability() {
    const model = models.find(m => m.key === currentModel);
    const supported = model ? model.supportsEffort : false;
    effortSelect.disabled = !supported;
    effortNote.textContent = supported ? '' : 'Not applicable for this model';
}

// ── Composer utilities ───────────────────────────────────────

function insertNewlineAtCursor() {
    const start = chatInput.selectionStart;
    const end = chatInput.selectionEnd;
    const value = chatInput.value;
    if (!value) return;
    chatInput.value = value.slice(0, start) + '\n' + value.slice(end);
    chatInput.selectionStart = chatInput.selectionEnd = start + 1;
    autoResize();
}

function autoResize() {
    const before = chatInput.offsetHeight;
    chatInput.style.height = 'auto';
    chatInput.style.height = `${chatInput.scrollHeight}px`;
    const delta = chatInput.offsetHeight - before;
    if (delta > 0) chatMessages.scrollTop += delta;
}

// ── Send ─────────────────────────────────────────────────────

async function sendMessage() {
    if (readOnlyView) return;
    const message = chatInput.value.trim();
    if (!message && pendingAttachments.length === 0) return;
    if (activeSetup === 'language' && !selectedTopic) {
        composerError.textContent = t('pickTopic');
        return;
    }
    if (activeSetup === 'claude-architect' || activeSetup === 'java' || activeSetup === 'system-design') {
        composerError.textContent = 'Select a topic first';
        return;
    }
    if (activeSetup === 'language-words') {
        translateWords(message);
        return;
    }
    if (activeSetup === 'noam') {
        composerError.textContent = t('pickDocument');
        return;
    }

    closeMic();

    // Snapshot & clear before anything async
    const attachmentsSnapshot = [...pendingAttachments];
    pendingAttachments = [];
    renderAttachmentStrip();
    composerError.textContent = '';

    chatInput.value = '';
    autoResize();
    chatInput.disabled  = true;
    sendButton.disabled = true;
    attachButton.disabled = true;

    const isLanguageFirst = activeSetup === 'language';
    const userBubble = addMessage(message, 'user', attachmentsSnapshot);
    if (summaryButton) summaryButton.hidden = true;   // no summary of a chat mid-turn
    turnPending = true;

    const loadingMessage = createLoadingMessage();
    chatMessages.appendChild(loadingMessage);
    chatMessages.scrollTop = chatMessages.scrollHeight;

    // Built before the try so the catch can queue this exact body for a replay.
    const body = {
        message,
        model: currentModel,
        effort: currentEffort,
        conversationId: currentConversationId,
        // A connection can drop after the server has taken the turn and before
        // the answer gets back — fetch() rejects with the same TypeError either
        // way, so a replay is unavoidable and may be a duplicate. This id is how
        // the server recognises the second copy and answers it with the first
        // one's response instead of persisting the turn again.
        clientTurnId: newId(),
        ...(isLanguageFirst && { coachType: lang().slug, topic: selectedTopic }),
        ...(isVoiceChat() && forgivingField(voiceLanguage())),
    };
    const payload = JSON.stringify(body);

    // Abort if the server doesn't respond in time; see turnTimeoutMs.
    const controller = new AbortController();
    const abortTimer = setTimeout(() => controller.abort(), turnTimeoutMs());

    // The try below also wraps parsing and rendering the answer, and a TypeError
    // from there (a malformed question reaching buildQuizBlock, say) is
    // indistinguishable from an unreachable host to isNetworkFailure. Only a
    // failure raised while this is still false may be queued for replay — past
    // that point the server has the turn and replaying it would double-post it.
    let fetchSettled = false;

    try {
        let response;
        if (attachmentsSnapshot.length > 0) {
            const form = new FormData();
            form.append('request', new Blob([payload], { type: 'application/json' }));
            attachmentsSnapshot.forEach(a => form.append('files', a.file, a.file.name));
            response = await apiFetch('/chat', { method: 'POST', body: form, signal: controller.signal });
        } else {
            response = await apiFetch('/chat', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: payload,
                signal: controller.signal,
            });
        }
        fetchSettled = true;
        // A phone that left the LAN but kept cellular never fires `online`
        // (navigator.onLine stays true), so a response arriving is the only thing
        // that can clear a banner an earlier failed send put up.
        setServerReachable(true);
        // Signed in, a conversation outside this account's own folder is a 404 — a
        // stale id from a draft written by the open index.html, or from whoever
        // used this browser before. It can never be continued here, so the id is
        // dropped and the turn handed back in a fresh chat.
        if (response.status === 404 && authRequired && body.conversationId) {
            startNewChat();
            throw new Error('That conversation belongs to another account, so a new chat was started.');
        }
        if (!response.ok) {
            const err = await response.json().catch(() => ({}));
            throw new Error(err.message || 'Request failed');
        }
        // Images are already rendered in the DOM; safe to revoke object URLs now.
        // On any failure the catch keeps them alive for the restored chips instead.
        attachmentsSnapshot.forEach(a => { if (a.objectUrl) URL.revokeObjectURL(a.objectUrl); });

        const data = await response.json();
        loadingMessage.remove();
        // A turn queued from this same chat before it had an id is waiting for
        // the one this send just minted; hand it over before the drain below
        // reaches it, or it will mint a conversation of its own.
        if (!body.conversationId) adoptMintedConversation(pendingChatKey, data.conversationId);

        if (isLanguageFirst) {
            activeSetup = null;
            selectedTopic = null;
            await loadConversations();
            await openConversation(data.conversationId);
        } else {
            const isNew = !currentConversationId;
            currentConversationId = data.conversationId;
            addMessage(data.answer, 'assistant', null, data.sentences, data.question, data.corrections);
            speakLive(data.answer);
            activateQuiz();
            syncSummaryButton();
            maybeStartSessionTimer();   // only an answered turn starts the ⏱
            // A 谈 chat's caption changes once the server captures its topic, and
            // only the server knows which turn did — so every turn refreshes it.
            if (isNew || isVoiceChat()) loadConversations();
        }
        // This send is the proof that the server is back, and on a phone that
        // kept cellular it is the only proof there will be — `online` never
        // fires. Anything still queued has been waiting for exactly this.
        if (readOutbox().length) flushOutbox();
    } catch (error) {
        loadingMessage.remove();
        // The server never saw this turn, so it can wait on disk and be replayed
        // verbatim — the bubble stays on screen marked pending instead of the
        // text bouncing back into the composer. Attachments are excluded: a File
        // can't be serialized into the queue.
        if (!fetchSettled && isNetworkFailure(error) && attachmentsSnapshot.length === 0 && message) {
            setServerReachable(false);
            // A queue that would not take the turn cannot replay it either, so the
            // text falls through to the path below and goes back to the composer.
            // Claiming it was queued would be the one way to lose it outright.
            const queued = queueSend(body, javaAwaitingQuestion);
            if (queued) {
                javaAwaitingQuestion = false;
                userBubble.classList.add('pending');
                userBubble._snapshot.outboxId = queued.id;
                saveDraftNow();
                return;
            }
            userBubble.remove();
        }
        // Re-enable any quiz buttons that were disabled before the failed send,
        // so the user can still pick an answer without losing the question.
        chatMessages.querySelectorAll('.quiz-option:disabled')
            .forEach(btn => { btn.disabled = false; });
        // Restore attachments so the user can retry without re-attaching.
        pendingAttachments = attachmentsSnapshot;
        renderAttachmentStrip();
        if (message) chatInput.value = message;
        const retryHint = attachmentsSnapshot.length > 0 || message
            ? ' Retry: your message and attachments have been restored — press Enter to send again.'
            : '';
        addError(error, retryHint);
        activateQuiz();
    } finally {
        clearTimeout(abortTimer);
        chatInput.disabled  = false;
        sendButton.disabled = false;
        attachButton.disabled = false;
        turnPending = false;
        syncSummaryButton();
        chatInput.focus();
        maybeAutoSummarise();
    }
}

// ── 字 word-quiz flow ─────────────────────────────────────────

async function translateWords(words) {
    if (!words) return;
    composerError.textContent = '';
    chatInput.value = '';
    autoResize();
    chatInput.disabled = true;
    sendButton.disabled = true;
    attachButton.disabled = true;

    // The pasted list is not echoed as a message — it would reveal the words we quiz on.
    const loadingMessage = createLoadingMessage();
    chatMessages.appendChild(loadingMessage);
    chatMessages.scrollTop = chatMessages.scrollHeight;

    try {
        const resp = await apiFetch(`/${lang().key}/words/translate`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ words, model: currentModel, effort: currentEffort }),
        });
        const data = await resp.json();
        if (!resp.ok) throw new Error(data.message || 'Error translating words');
        loadingMessage.remove();
        activeSetup = null;
        buildWordCheck(data.setId, data.items);
    } catch (err) {
        loadingMessage.remove();
        addError(err);
    } finally {
        chatInput.disabled = false;
        sendButton.disabled = false;
        attachButton.disabled = false;
        chatInput.focus();
    }
}

function buildWordCheck(setId, items) {
    const container = document.createElement('div');
    container.className = 'word-check';

    const inputMinWidth = `${Math.max(...items.map(i => i.answer.length)) + 5}ch`;

    const rows = items.map((item, index) => {
        const row = document.createElement('div');
        row.className = 'word-row';

        const prompt = document.createElement('span');
        prompt.className = 'word-english';
        prompt.textContent = item.prompt;

        const hint = document.createElement('span');
        hint.className = 'hint-icon';
        hint.dataset.tooltip = item.hint;
        hint.textContent = '?';
        hint.title = item.hint;
        // Clicking escalates the partial hint to the full word (a "full hint"), pins the
        // tooltip, and flags the row so the grade counts it as yellow even when correct.
        hint.addEventListener('click', () => {
            hint.dataset.tooltip = item.answer;
            hint.title = item.answer;
            hint.classList.add('revealed');
            row.dataset.fullHint = 'true';
        });

        const input = document.createElement('input');
        input.type = 'text';
        input.className = 'word-answer';
        input.placeholder = t('answerPlaceholder');
        input.style.minWidth = inputMinWidth;
        // Enter walks down the list; only the last row submits. Submitting early would
        // grade every untouched row as wrong, and a wrong grade is now reported to noam.
        input.addEventListener('keydown', e => {
            if (e.key !== 'Enter') return;
            e.preventDefault();
            const next = rows[index + 1];
            if (next) next.querySelector('.word-answer').focus();
            else checkWords(setId, rows, checkBtn);
        });

        row.appendChild(prompt);
        row.appendChild(hint);
        row.appendChild(input);
        return row;
    });
    rows.forEach(r => container.appendChild(r));

    const checkBtn = document.createElement('button');
    checkBtn.className = 'topic-button';
    checkBtn.textContent = t('check');
    checkBtn.style.alignSelf = 'flex-start';
    checkBtn.addEventListener('click', () => checkWords(setId, rows, checkBtn));
    container.appendChild(checkBtn);

    const msgDiv = document.createElement('div');
    msgDiv.className = 'message assistant';
    const inner = document.createElement('div');
    inner.className = 'message-content';
    inner.appendChild(container);
    msgDiv.appendChild(inner);
    chatMessages.appendChild(msgDiv);
    chatMessages.scrollTop = chatMessages.scrollHeight;
    if (rows.length > 0) rows[0].querySelector('.word-answer').focus();
}

async function checkWords(setId, rows, checkBtn) {
    const answers = rows.map(r => r.querySelector('.word-answer').value);
    const hintsUsed = rows.map(r => r.dataset.fullHint === 'true');
    rows.forEach(r => { r.querySelector('.word-answer').disabled = true; });

    try {
        const resp = await apiFetch(`/${lang().key}/words/check`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ setId, answers, hintsUsed }),
        });
        if (resp.status === 404) {
            addMessage(t('setExpired'), 'assistant');
            rows.forEach(r => { r.querySelector('.word-answer').disabled = false; });
            activeSetup = 'language-words';
            return;
        }
        const data = await resp.json();
        if (!resp.ok) throw new Error(data.message || 'Error checking answers');

        data.results.forEach((result, i) => {
            const row = rows[i];
            if (!row) return;
            // Tri-state: green = correct w/o hint, yellow = correct but full hint, red = wrong.
            const state = !result.correct ? 'incorrect' : result.fullHint ? 'hinted' : 'correct';
            row.classList.add(state);

            const grade = document.createElement('span');
            grade.className = 'word-grade';
            grade.textContent = result.correct ? '✓' : '✗';
            row.appendChild(grade);

            if (!result.correct) {
                const reveal = document.createElement('span');
                reveal.className = 'word-spanish-reveal';
                reveal.textContent = result.answer;
                row.appendChild(reveal);
            }
        });

        // Review set = wrong OR full-hint words; only clean-correct words are dropped.
        const review = data.results.filter(r => !r.correct || r.fullHint).map(r => r.answer);
        const all = data.results.map(r => r.answer);
        pendingMissedWords = review.length > 0 ? review : null;

        const actions = document.createElement('div');
        actions.className = 'word-actions';
        if (review.length > 0) {
            actions.appendChild(missedButton(review, '語', () => practiceMissed(review)));
            actions.appendChild(missedButton(review, '字', () => retryMissedInWords(review)));
        }
        const again = document.createElement('button');
        again.className = 'topic-button';
        again.innerHTML = t('again', `<span data-tooltip="${GLYPH_LABELS['字']}">字</span>`);
        again.addEventListener('click', () => retryMissedInWords(all));
        actions.appendChild(again);
        if (checkBtn) checkBtn.hidden = true;
        const container = rows[0].closest('.word-check');
        if (container) container.appendChild(actions);
    } catch (err) {
        addError(err);
        rows.forEach(r => { r.querySelector('.word-answer').disabled = false; });
    }
}

// A result button whose grammar agrees with the count; kind is 'miss' or 'phrase'.
function missedButton(missed, glyph, onClick, kind = 'miss') {
    const btn = document.createElement('button');
    btn.className = 'topic-button';
    const prefix = t('practicePrefix', missed.length, kind);
    btn.innerHTML = `${prefix}<span data-tooltip="${GLYPH_LABELS[glyph] || ''}">${glyph}</span>`;
    btn.addEventListener('click', onClick);
    return btn;
}

// Restart a 字 quiz seeded with only the given (failed) words of the active language.
function retryMissedInWords(words) {
    setCoachRadio(activeLanguage);
    setLanguageMode('words');
    resetToSetup();
    activeSetup = 'language-words';
    translateWords(words.join(', '));
}

async function practiceMissed(words) {
    // preserveNoamSource: this conversation carries the SAME missed words a
    // noam-sourced 字 quiz just graded, and the user is expected to return to
    // 字 — openConversation's setLanguageMode('language') must not wipe the
    // lexemeId cache that return trip needs (noam.js Hook #2).
    await seedLanguageChat(words.join(', '), { preserveNoamSource: true });
}

// One phrase per line: phrases may contain commas, and the server inserts the text verbatim.
function practiceSummary(phrases) {
    return seedLanguageChat(phrases.join('\n'));
}

// Starts a persisted 語 chat seeded with the given text.
async function seedLanguageChat(wordStr, openOpts) {
    chatInput.disabled = true;
    sendButton.disabled = true;
    const loadingMessage = createLoadingMessage();
    chatMessages.appendChild(loadingMessage);
    chatMessages.scrollTop = chatMessages.scrollHeight;
    try {
        const resp = await apiFetch('/chat', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                message: wordStr,
                model: currentModel,
                effort: currentEffort,
                coachType: lang().slug,
            }),
        });
        const data = await resp.json();
        if (!resp.ok) throw new Error(data.message || 'Failed to start practice');
        loadingMessage.remove();
        await loadConversations();
        await openConversation(data.conversationId, openOpts);
    } catch (err) {
        loadingMessage.remove();
        addError(err);
    } finally {
        chatInput.disabled = false;
        sendButton.disabled = false;
        chatInput.focus();
    }
}

function createLoadingMessage() {
    const messageDiv = document.createElement('div');
    messageDiv.className = 'message assistant';
    messageDiv.innerHTML = `
        <div class="message-content">
            <div class="loading"><span></span><span></span><span></span></div>
        </div>
    `;
    return messageDiv;
}

// ── Message rendering ─────────────────────────────────────────

const COPY_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="9" width="13" height="13" rx="2" ry="2"></rect><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"></path></svg>`;
const CHECK_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="20 6 9 17 4 12"></polyline></svg>`;
const CROSS_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"></line><line x1="6" y1="6" x2="18" y2="18"></line></svg>`;

// `navigator.clipboard` exists only in a secure context, and a phone can never reach
// this dev server on `localhost` — localhost on a phone is the phone. It arrives by
// mDNS name (http://anakon.local:9999) or LAN IP (http://192.168.0.13:9999), and
// neither is one of the privileged origins browsers exempt from the rule, so the whole
// Clipboard API is absent there. `document.execCommand('copy')` is not gated that way,
// so it backs both failure modes: the API missing outright, and `writeText` rejecting
// (a denied permission, or an iOS in-app WKWebView opened from Telegram/Slack/Gmail).
// Runs synchronously so the copy stays inside the user gesture that iOS requires.
function legacyCopy(text) {
    const area = document.createElement('textarea');
    area.value = text;
    // iOS refuses to select a readonly textarea, and ignores `.select()` on one it will
    // — it wants contentEditable plus setSelectionRange. Kept on-screen but
    // invisible: display:none / visibility:hidden would make it unselectable, and 16px
    // avoids the iOS zoom-on-focus.
    area.contentEditable = 'true';
    area.readOnly = false;
    area.style.cssText = 'position:fixed;top:0;left:0;width:1px;height:1px;'
                       + 'padding:0;border:none;opacity:0;font-size:16px;';
    document.body.appendChild(area);

    const active = document.activeElement;
    const selection = window.getSelection();
    const previous = selection.rangeCount > 0 ? selection.getRangeAt(0) : null;

    // Every browser copies the *focused* field's own selection, and a textarea's text
    // is its `value`, not a child text node — a Range over it would select nothing, so
    // focus + setSelectionRange is what carries the copy. The document selection is
    // only cleared, so a leftover page selection can't compete with the field's.
    // Without the focus, execCommand still reports success and copies nothing.
    selection.removeAllRanges();
    area.focus();
    area.setSelectionRange(0, text.length);

    let copied = false;
    try {
        copied = document.execCommand('copy');
    } finally {
        // Leave the user's own selection and focus as they were; copying should not
        // clear a selection, and stolen focus pops the on-screen keyboard on a phone.
        selection.removeAllRanges();
        if (previous) selection.addRange(previous);
        area.remove();
        active?.focus?.();
    }
    return copied;
}

// Also used by auth.js for the sign-in code, hence the label.
function buildCopyButton(content, label = 'Copy message') {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'icon-button copy-button';
    btn.setAttribute('aria-label', label);
    btn.innerHTML = COPY_SVG;

    // Re-armed, never stacked: without clearing the pending one, a second click inside
    // the window has its own confirmation wiped by the first click's stale reset.
    let reset = null;
    const flash = (svg, label) => {
        btn.innerHTML = svg;
        btn.setAttribute('aria-label', label);
        clearTimeout(reset);
        reset = setTimeout(() => {
            btn.innerHTML = COPY_SVG;
            btn.setAttribute('aria-label', label);
        }, 1200);
    };
    const copied = () => flash(CHECK_SVG, 'Copied');
    // Never silent: a swallowed failure is what made this read as flaky rather than broken.
    const fallback = () => legacyCopy(content) ? copied() : flash(CROSS_SVG, 'Copy failed');

    btn.addEventListener('click', () => {
        if (navigator.clipboard) {
            navigator.clipboard.writeText(content).then(copied).catch(fallback);
            return;
        }
        fallback();
    });
    return btn;
}

// attachments is optional; entries are either pending shape {file, kind, objectUrl}
// or history shape {fileId, filename, mediaType, kind}.
function addMessage(content, type, attachments, sentences, question, corrections) {
    const messageDiv = document.createElement('div');
    messageDiv.className = `message ${type}`;

    const contentDiv = document.createElement('div');
    contentDiv.className = 'message-content';

    if (attachments && attachments.length > 0) {
        const strip = document.createElement('div');
        strip.className = 'message-attachments';
        attachments.forEach(a => {
            const filename  = a.file ? a.file.name : a.filename;
            const { kind }  = a;
            const objectUrl = a.objectUrl || null;

            if (kind === 'IMAGE' && objectUrl) {
                const img = document.createElement('img');
                img.src       = objectUrl;
                img.alt       = filename;
                img.className = 'message-attachment-thumb';
                strip.appendChild(img);
            } else {
                const chip = document.createElement('div');
                chip.className = `message-chip${kind === 'ZIP' ? ' zip' : ''}`;
                const glyph = kind === 'IMAGE' ? '🖼' : kind === 'ZIP' ? '🗜' : '📄';
                const icon  = document.createElement('span');
                icon.setAttribute('aria-hidden', 'true');
                icon.textContent = glyph;
                const label = document.createElement('span');
                label.className  = 'chip-name';
                label.textContent = filename;
                chip.appendChild(icon);
                chip.appendChild(label);
                strip.appendChild(chip);
            }
        });
        contentDiv.appendChild(strip);
    }

    if (content) {
        if (type === 'assistant' && question) {
            contentDiv.appendChild(buildQuizBlock(question));
        } else if (type === 'assistant' && sentences && sentences.length) {
            contentDiv.appendChild(buildSentenceCards(sentences));
        } else if (type === 'assistant') {
            const html = document.createElement('div');
            html.innerHTML = marked.parse(content);
            contentDiv.appendChild(html);
        } else {
            const text = document.createElement('div');
            text.textContent = content;
            contentDiv.appendChild(text);
        }
    }

    if (type === 'assistant' && corrections && corrections.length)
        contentDiv.appendChild(buildCorrectionsCard(corrections));

    messageDiv.appendChild(contentDiv);
    if (content) messageDiv.appendChild(buildCopyButton(content));
    if (content && type === 'assistant' && isVoiceChat() && voice?.canSpeak)
        messageDiv.appendChild(buildReplayButton(content));
    chatMessages.appendChild(messageDiv);
    chatMessages.scrollTop = chatMessages.scrollHeight;
    // Keep what this bubble was built from so the chat can be snapshotted for an
    // offline reload. File/objectUrl don't survive JSON, so attachments collapse
    // to the chip shape a restored bubble would render anyway.
    messageDiv._snapshot = {
        content, role: type, sentences, question, corrections,
        attachments: attachments && attachments.map(a =>
            ({ filename: a.file ? a.file.name : a.filename, kind: a.kind })),
    };
    saveDraftSoon();
    return messageDiv;
}

function buildSentenceCards(sentences) {
    const container = document.createElement('div');
    container.className = 'sentence-cards';
    sentences.forEach(({ hint, sentence }) => {
        const card = document.createElement('div');
        card.className = 'sentence-card';
        card.dataset.sentence = sentence;

        const text = document.createElement('span');
        text.className = 'sentence-text';
        text.textContent = sentence;

        const hintIcon = document.createElement('span');
        hintIcon.className = 'hint-icon';
        hintIcon.setAttribute('data-tooltip', hint);
        hintIcon.textContent = '?';

        card.appendChild(text);
        card.appendChild(hintIcon);
        container.appendChild(card);
    });
    container.addEventListener('click', e => {
        const card = e.target.closest('.sentence-card');
        if (!card) return;
        const sep = chatInput.value.trimEnd() ? '\n' : '';
        chatInput.value = chatInput.value.trimEnd() + sep + card.dataset.sentence + '\n';
        autoResize();
        chatInput.focus();
    });
    return container;
}

function buildQuizBlock(question) {
    const block = document.createElement('div');
    block.className = 'quiz-block';

    const stem = document.createElement('div');
    stem.className = 'quiz-stem';
    stem.textContent = question.stem;
    block.appendChild(stem);

    const optionsDiv = document.createElement('div');
    optionsDiv.className = 'quiz-options';
    question.options.forEach(({ letter, text }) => {
        const btn = document.createElement('button');
        btn.className = 'quiz-option';
        btn.disabled = true;
        const fullText = `${letter}) ${text}`;
        btn.textContent = fullText;
        btn.dataset.answer = fullText;
        optionsDiv.appendChild(btn);
    });
    optionsDiv.addEventListener('click', e => {
        const btn = e.target.closest('.quiz-option:not(:disabled)');
        if (!btn) return;
        optionsDiv.querySelectorAll('.quiz-option').forEach(b => { b.disabled = true; });
        btn.classList.add('chosen');
        sendQuizReply(btn.dataset.answer);
    });
    block.appendChild(optionsDiv);
    return block;
}

// Dispatches to whichever coach owns the currently open conversation. Claude
// Architect's controls key off the server-parsed `question` field (there's always
// exactly one quiz-block per question reply); the Java coach has no such parsing
// and relies entirely on javaAwaitingQuestion, set only by an explicit user action.
// `javaTarget` names the bubble the Java controls belong on, for the one caller
// whose answer isn't the last assistant bubble in the pane (settleQueued moves a
// replayed answer up under its own turn); everyone else lets it default.
function activateQuiz(javaTarget) {
    // Only Claude Architect's next-question-row is transient (rebuilt on every
    // call based on whether the last message still has live options). A Java
    // controls-row is appended at most once per question and must survive every
    // later call — a follow-up reply, a hint, a reveal — so it isn't in this
    // sweep; activateJavaControls() refuses to append a second one to a bubble
    // that already has one.
    chatMessages.querySelectorAll('.next-question-row').forEach(el => el.remove());

    const coach = conversationCoach[currentConversationId] || 'none';
    if (coach === 'claude-architect') activateClaudeQuiz();
    else if (coach === 'java' || systemDesignDrills.has(currentConversationId)) activateJavaControls(javaTarget);
}

function activateClaudeQuiz() {
    const assistantMessages = chatMessages.querySelectorAll('.message.assistant');
    if (!assistantMessages.length) return;
    const last = assistantMessages[assistantMessages.length - 1];
    const options = last.querySelectorAll('.quiz-option');
    if (options.length) {
        options.forEach(btn => { btn.disabled = false; });
    } else {
        const row = document.createElement('div');
        row.className = 'next-question-row';
        const btn = document.createElement('button');
        btn.className = 'next-question';
        btn.textContent = 'Next question ▸';
        btn.addEventListener('click', () => sendQuizReply(NEXT_QUESTION));
        row.appendChild(btn);
        last.querySelector('.message-content').appendChild(row);
    }
}

// Attaches the hint/reveal/next-question trio to the assistant reply that just
// arrived, but only when it is the reply to an explicit "ask a question" action
// (starting a topic, Random question, or clicking Next question) — never on a
// plain follow-up reply, and never on a reload (the flag starts false and nothing
// on the load path sets it true, per §4a #3 of the feature spec).
function activateJavaControls(target) {
    if (!javaAwaitingQuestion) return;
    const assistantMessages = chatMessages.querySelectorAll('.message.assistant');
    const host = target || assistantMessages[assistantMessages.length - 1];
    if (!host) return;
    // The question this flow is waiting for hasn't arrived yet — this is the report
    // that it failed — so the token stays armed for the retry that replaces it.
    if (host.classList.contains('error-bubble')) return;
    javaAwaitingQuestion = false;
    // Every path that arms the token is expected to produce exactly one question, so
    // a bubble that already carries a row means the token was stale; spending it is
    // what stops it from leaking onto a later reply.
    if (host.querySelector('.java-controls-row')) return;
    // One live row at a time. Earlier rows stay on screen under the questions they
    // belong to (the reveal is part of that transcript), but their buttons post into
    // the conversation as it is *now* — an old hint would be answered against the
    // current question and would hand out a hint the budget already spent.
    chatMessages.querySelectorAll('.java-controls-row button').forEach(b => { b.disabled = true; });
    host.querySelector('.message-content').appendChild(buildJavaControls());
}

// Hint and reveal are one-shot per question (confirmed 2026-09-23, §4 Q4): hint
// disables only itself, reveal disables both — but only once the reply is really on
// its way, so a click swallowed by an in-flight send costs nothing. Next question is
// not one-shot; sendQuizReply no-ops while a send is in flight, so double-clicking
// it can't double-post either.
function buildJavaControls() {
    const row = document.createElement('div');
    row.className = 'java-controls-row';

    const hint = document.createElement('button');
    hint.className = 'java-hint';
    hint.textContent = '?';
    hint.title = 'Give me a hint';
    hint.addEventListener('click', () => {
        if (sendQuizReply(JAVA_HINT)) hint.disabled = true;
    });

    const reveal = document.createElement('button');
    reveal.className = 'java-reveal';
    reveal.textContent = '☀️';
    reveal.title = 'Reveal the answer';
    reveal.addEventListener('click', () => {
        if (!sendQuizReply(JAVA_REVEAL)) return;
        hint.disabled = true;
        reveal.disabled = true;
    });

    const next = document.createElement('button');
    next.className = 'next-question';
    next.textContent = 'Next question ▸';
    next.addEventListener('click', () => {
        // Armed only on the path that really sends. sendMessage() is async and gets
        // no further than its first await before this returns, so arming it here is
        // still well ahead of the answer that consumes it.
        if (sendQuizReply(NEXT_QUESTION)) javaAwaitingQuestion = true;
    });

    row.appendChild(hint);
    row.appendChild(reveal);
    row.appendChild(next);
    return row;
}

// ── Conversations ─────────────────────────────────────────────

function startNewChat() {
    resetSetupState();
    setReadOnly(null);
    currentConversationId = null;
    // Turns queued from here belong to this chat, not to the unminted one the
    // user just walked away from — even though both carry conversationId: null.
    pendingChatKey = newChatKey();
    chatMessages.innerHTML = '';
    addMessage("New chat. Pick a model on the left and ask me anything.", 'assistant');
    // After the welcome bubble, not before: addMessage schedules a deferred save
    // that would otherwise rewrite the draft with it 300 ms later. Clearing here
    // cancels that timer too, so an untouched new chat really does leave nothing.
    clearDraft();
    highlightActiveConversation();
    setCoachRadio('none');
    coachNote.textContent = '';
    chatInput.focus();
}

// Small sunburst mark standing in for the "Claude" word in claude-architect history rows.
function claudeLogoIcon() {
    return svgIcon('claude-logo-icon', '<path fill="currentColor" d="m4.7144 15.9555 4.7174-2.6471.079-.2307-.079-.1275h-.2307l-.7893-.0486-2.6956-.0729-2.3375-.0971-2.2646-.1214-.5707-.1215-.5343-.7042.0546-.3522.4797-.3218.686.0608 1.5179.1032 2.2767.1578 1.6514.0972 2.4468.255h.3886l.0546-.1579-.1336-.0971-.1032-.0972L6.973 9.8356l-2.55-1.6879-1.3356-.9714-.7225-.4918-.3643-.4614-.1578-1.0078.6557-.7225.8803.0607.2246.0607.8925.686 1.9064 1.4754 2.4893 1.8336.3643.3035.1457-.1032.0182-.0728-.164-.2733-1.3539-2.4467-1.445-2.4893-.6435-1.032-.17-.6194c-.0607-.255-.1032-.4674-.1032-.7285L6.287.1335 6.6997 0l.9957.1336.419.3642.6192 1.4147 1.0018 2.2282 1.5543 3.0296.4553.8985.2429.8318.091.255h.1579v-.1457l.1275-1.706.2368-2.0947.2307-2.6957.0789-.7589.3764-.9107.7468-.4918.5828.2793.4797.686-.0668.4433-.2853 1.8517-.5586 2.9021-.3643 1.9429h.2125l.2429-.2429.9835-1.3053 1.6514-2.0643.7286-.8196.85-.9046.5464-.4311h1.0321l.759 1.1293-.34 1.1657-1.0625 1.3478-.8804 1.1414-1.2628 1.7-.7893 1.36.0729.1093.1882-.0183 2.8535-.607 1.5421-.2794 1.8396-.3157.8318.3886.091.3946-.3278.8075-1.967.4857-2.3072.4614-3.4364.8136-.0425.0304.0486.0607 1.5482.1457.6618.0364h1.621l3.0175.2247.7892.522.4736.6376-.079.4857-1.2142.6193-1.6393-.3886-3.825-.9107-1.3113-.3279h-.1822v.1093l1.0929 1.0686 2.0035 1.8092 2.5075 2.3314.1275.5768-.3218.4554-.34-.0486-2.2039-1.6575-.85-.7468-1.9246-1.621h-.1275v.17l.4432.6496 2.3436 3.5214.1214 1.0807-.17.3521-.6071.2125-.6679-.1214-1.3721-1.9246L14.38 17.959l-1.1414-1.9428-.1397.079-.674 7.2552-.3156.3703-.7286.2793-.6071-.4614-.3218-.7468.3218-1.4753.3886-1.9246.3157-1.53.2853-1.9004.17-.6314-.0121-.0425-.1397.0182-1.4328 1.9672-2.1796 2.9446-1.7243 1.8456-.4128.164-.7164-.3704.0667-.6618.4008-.5889 2.386-3.0357 1.4389-1.882.929-1.0868-.0062-.1579h-.0546l-6.3385 4.1164-1.1293.1457-.4857-.4554.0608-.7467.2307-.2429 1.9064-1.3114Z"/>');
}

// 14px, 24-unit-viewBox inline icon used by the sidebar history rows.
function svgIcon(cls, markup) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', cls);
    svg.setAttribute('width', '14');
    svg.setAttribute('height', '14');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    svg.innerHTML = markup;
    return svg;
}

// Small database cylinder (three stacked disks) standing in for the "System Design" word.
function systemDesignLogoIcon() {
    return svgIcon('system-design-logo-icon', `
        <ellipse cx="12" cy="5" rx="8" ry="3" fill="none" stroke="currentColor" stroke-width="2"></ellipse>
        <path fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"
              d="M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"></path>`);
}

// Small coffee-cup mark standing in for the "Java" word in java-coach history rows.
function javaLogoIcon() {
    return svgIcon('java-logo-icon', `
        <path fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"
              d="M4 9h13v6a4 4 0 0 1-4 4H8a4 4 0 0 1-4-4V9Z"></path>
        <path fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"
              d="M17 10h1.5a2.5 2.5 0 0 1 0 5H17"></path>
        <path fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round"
              d="M8 2c-.6.8-.6 1.4 0 2.2M12 2c-.6.8-.6 1.4 0 2.2"></path>`);
}

// ── Admin view (index.html) ───────────────────────────────────
// The sidebar filter reads other users' chats through /api/admin/*; the default,
// Legacy, is the unowned list this page has always shown, anonymously. Another
// user's chat opens read-only — writing into it is the future impersonation phase —
// and never sets currentConversationId: a send from here goes out anonymously,
// and the legacy scope would quietly mint a legacy file under that same id.

let ownerFilter = 'legacy';   // 'legacy' | 'all' | a userId
let readOnlyView = null;      // { ownerId, ownerEmail, conversationId } while one is on screen

async function loadOwnerFilter() {
    const select = document.getElementById('ownerFilter');
    const note = document.getElementById('ownerFilterNote');
    if (!select || authRequired) return;
    let users = null;
    try {
        const response = await apiFetch('/admin/users');
        if (response.ok) users = await response.json();
        else if (response.status === 401) note.textContent = 'Admin sign-in required';
        else if (response.status === 403) note.textContent = 'Admin role required';
        else note.textContent = 'Admin view unavailable';
    } catch (e) {
        console.warn('Could not load the admin user list:', e);
        note.textContent = 'Admin view unavailable';
    }
    select.hidden = !users;
    note.hidden = !!users;
    if (!users) {
        ownerFilter = 'legacy';
        select.replaceChildren();
        return;
    }
    const option = (value, label) => {
        const opt = document.createElement('option');
        opt.value = value;
        opt.textContent = label;
        return opt;
    };
    select.replaceChildren(
        option('all', 'All'),
        option('legacy', 'Legacy'),
        ...users.map(u => option(u.userId, u.email || u.userId)));
    if (![...select.options].some(o => o.value === ownerFilter)) ownerFilter = 'legacy';
    select.value = ownerFilter;
}

async function fetchConversationItems() {
    if (ownerFilter === 'legacy') {
        const response = await apiFetch('/conversations');
        return response.json();
    }
    const query = ownerFilter === 'all' ? '' : `?userId=${encodeURIComponent(ownerFilter)}`;
    const response = await apiFetch(`/admin/conversations${query}`);
    const data = await response.json();
    if (!response.ok) throw new Error(data.message || 'Failed to load conversations');
    return data;
}

// Read-only: the composer, its attachments and the glyphs that would post are
// all out of reach, and a banner says whose chat this is. null puts them back.
function setReadOnly(view) {
    readOnlyView = view;
    const banner = document.getElementById('readOnlyBanner');
    if (banner) {
        banner.textContent = view ? `Read-only: ${view.ownerEmail || view.ownerId}` : '';
        banner.hidden = !view;
    }
    applyComposerVisibility();
    // 文 may already be disabled by noam.js (noam unreachable), so the glyphs get
    // back exactly the state they had, not a blanket enable.
    document.querySelectorAll('.language-mode-toggle .mode-btn').forEach(b => {
        if (view && !('readOnlyWas' in b.dataset)) {
            b.dataset.readOnlyWas = String(b.disabled);
            b.disabled = true;
        } else if (!view && 'readOnlyWas' in b.dataset) {
            b.disabled = b.dataset.readOnlyWas === 'true';
            delete b.dataset.readOnlyWas;
        }
    });
}

async function openOwnedConversation(item) {
    try {
        const response = await apiFetch(`/admin/users/${item.ownerId}/conversations/${item.conversationId}`);
        if (!response.ok) throw new Error('Failed to load conversation');
        const messages = await response.json();
        resetSetupState();
        currentConversationId = null;
        pendingChatKey = newChatKey();
        // Before the bubbles go in, so none of them is snapshotted as this page's draft.
        setReadOnly({ ownerId: item.ownerId, ownerEmail: item.ownerEmail, conversationId: item.conversationId });
        chatMessages.innerHTML = '';
        activateLanguageOf(item.coachType);
        messages.forEach(m => addMessage(m.content, m.role, m.attachments, m.sentences, m.question, m.corrections));
        setCoachRadio(item.coachType || 'none');
        setLanguageMode(isConversationSlug(item.coachType) ? 'conversation' : 'language');
        highlightActiveConversation();
        coachNote.textContent = '';
        if (isConversationSlug(item.coachType)) await loadSummaryInto(item.conversationId);
    } catch (e) {
        console.error(e);
        coachNote.textContent = 'Failed to load conversation — refresh or click it in the sidebar.';
    }
}

async function loadConversations() {
    try {
        const items = await fetchConversationItems();
        conversationList.innerHTML = '';
        // Clear-all archives this page's own (legacy) folder, so it is offered only there.
        clearAllButton.hidden = !items.length || ownerFilter !== 'legacy';
        if (!items.length) {
            conversationList.innerHTML = '<span class="muted">No conversations yet</span>';
            return;
        }
        conversationCoach = {};
        systemDesignDrills = new Set();
        items.forEach(item => {
            conversationCoach[item.conversationId] = item.coachType || 'none';
            // The drill and the interviews share a coach slug; only the preview tells them apart.
            if (item.coachType === 'system-design' && item.preview.endsWith(' · ' + SYSTEM_DESIGN_DRILL))
                systemDesignDrills.add(item.conversationId);

            const row = document.createElement('div');
            row.className = 'conversation-row';

            const btn = document.createElement('button');
            btn.className = 'conversation-item';
            if (item.coachType === 'claude-architect') {
                btn.classList.add('claude-chat');
                btn.appendChild(claudeLogoIcon());
                btn.appendChild(document.createTextNode(item.preview.replace(/^Claude\s*·\s*/, '')));
            } else if (item.coachType === 'java') {
                btn.classList.add('java-chat');
                btn.appendChild(javaLogoIcon());
                btn.appendChild(document.createTextNode(item.preview.replace(/^Java\s*·\s*/, '')));
            } else if (item.coachType === 'system-design') {
                btn.classList.add('system-design-chat');
                btn.appendChild(systemDesignLogoIcon());
                btn.appendChild(document.createTextNode(item.preview.replace(/^System Design\s*·\s*/, '')));
            } else {
                const language = languageForSlug(item.coachType);
                if (language) btn.classList.add('language-chat', language.cssClass);
                else if (item.coachType) btn.classList.add('coach-chat');
                btn.textContent = item.preview;
            }
            btn.title = btn.textContent;
            if (item.summarized) {
                const badge = document.createElement('span');
                const label = (languageForSlug(item.coachType) || lang()).strings.summarized;
                badge.className = 'summary-badge';
                badge.setAttribute('aria-label', label);
                badge.title = label;
                badge.innerHTML = SUMMARY_SVG;
                btn.appendChild(badge);
            }
            btn.dataset.id = item.conversationId;
            if (item.ownerId && ownerFilter === 'all') {
                const owner = document.createElement('span');
                owner.className = 'conversation-owner';
                owner.textContent = item.ownerEmail || item.ownerId;
                btn.appendChild(owner);
            }
            btn.addEventListener('click', () => {
                if (item.ownerId) openOwnedConversation(item);
                else openConversation(item.conversationId);
                closeDrawers();
            });

            const del = document.createElement('button');
            del.className = 'conversation-delete icon-button';
            del.title = 'Delete conversation';
            del.setAttribute('aria-label', 'Delete conversation');
            del.innerHTML = `
                <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                    <polyline points="3 6 5 6 21 6"></polyline>
                    <path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"></path>
                    <path d="M10 11v6"></path><path d="M14 11v6"></path>
                    <path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"></path>
                </svg>`;
            del.addEventListener('click', () => deleteConversation(item.conversationId, item.ownerId));

            row.appendChild(del);
            row.appendChild(btn);
            conversationList.appendChild(row);
        });
        highlightActiveConversation();
    } catch (e) {
        console.error('Failed to load conversations:', e);
    }
}

async function deleteConversation(conversationId, ownerId) {
    const path = ownerId
        ? `/admin/users/${ownerId}/conversations/${conversationId}`
        : `/conversations/${conversationId}`;
    try {
        const response = await apiFetch(path, { method: 'DELETE' });
        if (!response.ok) throw new Error('Failed to delete conversation');
        if (conversationId === currentConversationId || conversationId === readOnlyView?.conversationId)
            startNewChat();
        await loadConversations();
    } catch (e) {
        console.error(e);
    }
}

async function clearAllConversations() {
    if (!confirm('Clear all conversation history? Archived copies are kept on the server.')) return;
    try {
        const response = await apiFetch('/conversations', { method: 'DELETE' });
        if (!response.ok) throw new Error('Failed to clear history');
        startNewChat();
        await loadConversations();
    } catch (e) {
        console.error(e);
    }
}

async function openConversation(conversationId, opts) {
    try {
        const response = await apiFetch(`/conversations/${conversationId}`);
        if (!response.ok) throw new Error('Failed to load conversation');
        const messages = await response.json();
        setReadOnly(null);
        currentConversationId = conversationId;
        chatMessages.innerHTML = '';
        const coach = conversationCoach[conversationId] || 'none';
        activateLanguageOf(coach);
        messages.forEach(m => addMessage(m.content, m.role, m.attachments, m.sentences, m.question, m.corrections));
        highlightActiveConversation();
        setCoachRadio(coach);
        // Words/documents modes are client-only overlays on top of a persisted
        // 語 chat — no stored conversation is ever "in" 字 or 文. Reset the
        // glyph so it doesn't keep showing whatever mode was active before,
        // and reset the setup-dispatch state alongside it so sendMessage
        // doesn't keep routing to whatever setup screen was open before.
        // opts forwards through to setLanguageMode (e.g. practiceMissed's
        // preserveNoamSource) — every other caller omits it and behaves as before.
        setLanguageMode(isConversationSlug(coach) ? 'conversation' : 'language', opts);
        resetSetupState();
        // resetSetupState() just cleared javaAwaitingQuestion — the one caller that
        // needs it to survive into this activateQuiz() call (startJavaChat, via
        // startCoachChat) opts back in explicitly, so every other caller (opening a
        // conversation from history, a reload) keeps controls absent as intended.
        if (opts && opts.preserveJavaFlow) javaAwaitingQuestion = true;
        activateQuiz();
        if (isConversationSlug(coach)) await loadSummaryInto(conversationId);
    } catch (e) {
        console.error(e);
        coachNote.textContent = 'Failed to load conversation — refresh or click it in the sidebar.';
    }
}

// Every move between chats and setup screens ends here, so the voice controls
// follow the open chat from the same place.
function highlightActiveConversation() {
    setActive('.conversation-item', 'id', currentConversationId || readOnlyView?.conversationId);
    if (sessionTimer?.chatId !== currentConversationId) stopSessionTimer();
    syncVoiceControls();
}
