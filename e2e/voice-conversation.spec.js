const { test, expect } = require('@playwright/test');
const { MODELS_RESPONSE } = require('./fixtures');

// Español 谈: a spoken conversation. Speech runs in the browser (Web Speech API), so
// both halves are replaced with fakes before the page loads — headless Chromium has a
// real webkitSpeechRecognition that would otherwise try to open a microphone.
// push-to-talk only fills the composer (never sends), and only live replies are read
// aloud; history, draft restore and outbox replay stay silent.

const CONVERSATION_ID = 'conv-1';
const OPENING = 'Hola, ¿qué tal? ¿Cómo te ha ido el día?';
const OPENING_INSTRUCTION = 'Empieza la conversación.';
const SUMMARY = {
    items: [
        { original: 'la cantidad calorías', phrase: 'la cantidad de calorías', note: '' },
        { original: 'refería de frase', phrase: 'me refería a la frase', note: '' },
        { original: '', phrase: 'tener mono de algo', note: 'tener muchísimas ganas de algo' },
    ],
    model: 'sonnet-4-6', effort: 'medium', ts: '2026-12-03T10:00:00Z',
};
const CORRECTION = { original: 'yo he ido', corrected: 'fui', explanation: 'Con «ayer» se usa el indefinido.' };

async function fakeSpeech(page, { recognition = true } = {}) {
    await page.addInitScript(withRecognition => {
        window.__rec = [];
        class FakeRecognition {
            constructor() { window.__rec.push(this); }
            // The mic opens a moment after start(); __holdAudio keeps it closed until audioStart().
            start() {
                this.started = true;
                if (!window.__holdAudio) queueMicrotask(() => this.audioStart());
            }
            audioStart() { this.onaudiostart?.(); }
            stop() { this.onend?.(); }
            abort() { this.onend?.(); }
            // Continuous mode: a final result does not end the session.
            emit(text, isFinal) {
                const r = [{ transcript: text }];
                r.isFinal = isFinal;
                this.onresult?.({ resultIndex: 0, results: [r] });
            }
            // The browser closing the session on its own (a long pause, a network blip).
            end() { this.onend?.(); }
            fail(error) { this.onerror?.({ error }); this.onend?.(); }
        }
        window.SpeechRecognition = window.webkitSpeechRecognition = withRecognition ? FakeRecognition : undefined;
        window.__spoken = [];
        window.__cancelled = 0;
        Object.defineProperty(window, 'speechSynthesis', { value: {
            getVoices: () => [], speaking: false,
            speak: u => window.__spoken.push({ text: u.text, lang: u.lang }),
            cancel: () => { window.__cancelled++; } } });
    }, recognition);
}

/**
 * Fake backend for one 谈 conversation. The listing, the transcript and the replies are
 * built from the same state, so the sidebar row, conversationCoach and a reopened pane
 * all agree, like the server. `existing` seeds a conversation already on disk.
 */
// summaryFailures: how many POSTs answer summaryStatus before the next one succeeds.
async function setup(page, { existing = false, recognition = true, summary = null, summaryStatus = 200,
                             summaryFailures = Infinity } = {}) {
    await fakeSpeech(page, { recognition });
    const state = { posts: [], started: existing, preview: '🇪🇸 Conversación', history: [], turns: 0,
        summary, summaryStatus, summaryFailures, summaryPosts: [] };
    if (existing) {
        state.history = [
            { role: 'user', content: OPENING_INSTRUCTION },
            { role: 'assistant', content: OPENING, corrections: [] },
            { role: 'user', content: 'Ayer yo he ido al trabajo en bici' },
            { role: 'assistant', content: '¡Qué sano! ¿Vas siempre en bici?', corrections: [CORRECTION] },
        ];
    }
    await page.route('**/api/models', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify(MODELS_RESPONSE) })
    );
    await page.route('**/api/coaches/spanish/topics', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify([{ level: 'B1', topics: ['Ser y estar'] }]) })
    );
    await page.route('**/api/conversations', route =>
        route.fulfill({
            contentType: 'application/json',
            body: JSON.stringify(state.started
                ? [{ conversationId: CONVERSATION_ID, coachType: 'spanish-conversation', preview: state.preview,
                    summarized: !!state.summary },
                    ...(summary ? [{ conversationId: 'other', coachType: 'spanish', preview: '🇪🇸 Ser y estar', summarized: false }] : [])]
                : []),
        })
    );
    await page.route('**/api/conversations/practice-1', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify([
            { role: 'user', content: 'la cantidad de calorías' },
            { role: 'assistant', content: 'Vamos a practicar.', corrections: null }]) })
    );
    await page.route(`**/api/conversations/${CONVERSATION_ID}/summary`, route => {
        if (route.request().method() === 'POST') {
            state.summaryPosts.push(JSON.parse(route.request().postData()));
            if (state.summaryStatus !== 200 && state.summaryPosts.length <= state.summaryFailures)
                return route.fulfill({ status: state.summaryStatus, contentType: 'application/json',
                    body: JSON.stringify({ message: 'Summary exploded' }) });
            state.summary = SUMMARY;
            return route.fulfill({ contentType: 'application/json', body: JSON.stringify(SUMMARY) });
        }
        return state.summary
            ? route.fulfill({ contentType: 'application/json', body: JSON.stringify(state.summary) })
            : route.fulfill({ status: 404, contentType: 'application/json', body: JSON.stringify({ message: 'No summary' }) });
    });
    await page.route(`**/api/conversations/${CONVERSATION_ID}`, route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify(state.history) })
    );
    await page.route('**/api/chat', route => {
        const body = JSON.parse(route.request().postData());
        state.posts.push(body);
        if (body.coachType === 'spanish') {
            return route.fulfill({ contentType: 'application/json',
                body: JSON.stringify({ conversationId: 'practice-1', answer: 'Vamos a practicar.', corrections: null }) });
        }
        if (state.summary && body.conversationId)
            return route.fulfill({ status: 409, contentType: 'application/json',
                body: JSON.stringify({ message: 'Conversation is closed' }) });
        let answer, corrections;
        if (body.coachType === 'spanish-conversation') {
            state.started = true;
            answer = OPENING;
            corrections = [];
            state.history.push({ role: 'user', content: OPENING_INSTRUCTION });
        } else {
            state.turns++;
            answer = `Respuesta ${state.turns}. ¿Y qué más?`;
            corrections = [CORRECTION];
            state.history.push({ role: 'user', content: body.message });
            if (state.turns >= 3) state.preview = '🇪🇸 🎤 Trabajo remoto';
        }
        state.history.push({ role: 'assistant', content: answer, corrections });
        return route.fulfill({
            contentType: 'application/json',
            body: JSON.stringify({ conversationId: CONVERSATION_ID, answer, corrections }),
        });
    });
    await page.goto('/');
    await page.waitForLoadState('networkidle');
    return state;
}

const spokenText = page => page.evaluate(() => window.__spoken.map(s => s.text).join(' '));
const cancelled = page => page.evaluate(() => window.__cancelled);
const lastRecognition = (page, fn, ...args) =>
    page.evaluate(([fn, args]) => window.__rec[window.__rec.length - 1][fn](...args), [fn, args]);

async function startConversation(page) {
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="conversation"]');
    await expect(page.locator('.message.assistant').last()).toContainText(OPENING);
}

test('conversationGlyph谈_click_startsChatAndSpeaksOpeningInSpanish', async ({ page }) => {
    const state = await setup(page);
    await startConversation(page);

    expect(state.posts).toHaveLength(1);
    expect(state.posts[0]).toMatchObject({ coachType: 'spanish-conversation', message: '' });
    expect(state.posts[0].topic).toBeUndefined();
    await expect.poll(() => spokenText(page)).toContain('¿Cómo te ha ido el día?');
    const langs = await page.evaluate(() => window.__spoken.map(s => s.lang));
    expect(langs.every(l => l === 'es-ES')).toBe(true);
    await expect(page.locator('input[name="coach"][value="spanish"]')).toBeChecked();
    await expect(page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="conversation"]')).toHaveAttribute('aria-pressed', 'true');
    await expect(page.locator('#micButton')).toBeVisible();
    await expect(page.locator('#speakButton')).toBeVisible();
});

test('micButton_finalResult_fillsInputWithoutSending', async ({ page }) => {
    const state = await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
    await lastRecognition(page, 'emit', 'ayer fui al trabajo', true);

    await expect(page.locator('#chatInput')).toHaveValue('ayer fui al trabajo');
    await page.click('#micButton');
    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
    await page.waitForTimeout(300);
    expect(state.posts).toHaveLength(1);

    await page.click('#sendButton');
    await expect.poll(() => state.posts.length).toBe(2);
    expect(state.posts[1]).toMatchObject({ message: 'ayer fui al trabajo', conversationId: CONVERSATION_ID });
});

test('micButton_beforeAudioStart_showsConnectingNotListening', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__holdAudio = true; });

    await page.click('#micButton');

    await expect(page.locator('#micButton')).toHaveClass(/connecting/);
    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
});

test('micButton_audioStart_switchesToListening', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__holdAudio = true; });

    await page.click('#micButton');
    await lastRecognition(page, 'audioStart');

    await expect(page.locator('#micButton')).toHaveClass(/listening/);
    await expect(page.locator('#micButton')).not.toHaveClass(/connecting/);
});

test('micButton_browserRestart_staysListening', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__holdAudio = true; });

    await page.click('#micButton');
    await lastRecognition(page, 'audioStart');
    await lastRecognition(page, 'emit', 'ayer fui', true);
    await lastRecognition(page, 'end');

    await expect.poll(() => page.evaluate(() => window.__rec.length)).toBe(2);
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
    await expect(page.locator('#micButton')).not.toHaveClass(/connecting/);
});

test('micButton_failBeforeAudioStart_clearsConnecting', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__holdAudio = true; });

    await page.click('#micButton');
    await lastRecognition(page, 'fail', 'not-allowed');

    await expect(page.locator('#micButton')).not.toHaveClass(/connecting/);
    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
});

test('typingWhileListening_stopsMicAndKeepsTranscript', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', false);
    await page.locator('#chatInput').press('End');
    await page.keyboard.type(' y');

    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fui y');
});

test('typingWhileListening_lateResultDoesNotOverwriteTyping', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', false);
    await page.locator('#chatInput').press('End');
    await page.keyboard.type(' y');
    await lastRecognition(page, 'emit', 'ayer fui al trabajo', true);

    await expect(page.locator('#chatInput')).toHaveValue('ayer fui y');
});

test('typingWhileConnecting_stopsMic', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__holdAudio = true; });

    await page.click('#micButton');
    await page.locator('#chatInput').press('x');

    await expect(page.locator('#micButton')).not.toHaveClass(/connecting/);
    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
});

test('arrowKeyWhileListening_keepsListening', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', false);
    await page.locator('#chatInput').press('ArrowLeft');

    await page.waitForTimeout(300);
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
});

test('backspaceWhileListening_stopsMicAndKeepsEdit', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fuí', true);
    await page.locator('#chatInput').press('End');
    await page.keyboard.press('Backspace');

    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fu');
    await lastRecognition(page, 'emit', 'ayer fuí al trabajo', true);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fu');
});

test('micButton_pauseAfterFinalResult_keepsListening', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    // A non-continuous session is what Chrome closes on the first pause.
    expect(await page.evaluate(() => window.__rec[0].continuous)).toBe(true);
    await lastRecognition(page, 'emit', 'ayer fui', true);

    await page.waitForTimeout(300);
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
});

test('micButton_browserEndsSessionMidPause_restartsAndKeepsTranscript', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', true);
    await lastRecognition(page, 'end');

    await expect.poll(() => page.evaluate(() => window.__rec.length)).toBe(2);
    expect(await page.evaluate(() => window.__rec[1].started)).toBe(true);
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
    await lastRecognition(page, 'emit', 'al trabajo', true);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fui al trabajo');
});

test('micButton_silenceLongerThanTimeout_stopsListening', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', true);
    await page.clock.runFor(6100);

    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fui');
});

test('micButton_silenceShorterThanTimeout_keepsListening', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', true);
    await page.clock.runFor(5000);

    await expect(page.locator('#micButton')).toHaveClass(/listening/);
});

test('micButton_clickWhileListening_stopsWithoutRestart', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui', true);
    await page.click('#micButton');

    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
    await page.waitForTimeout(300);
    expect(await page.evaluate(() => window.__rec.length)).toBe(1);
});

test('sendWhileListening_closesMicSoTheSpokenReplyIsNotTranscribed', async ({ page }) => {
    const state = await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer fui al trabajo', true);
    await page.click('#sendButton');

    await expect.poll(() => state.posts.length).toBe(2);
    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
    expect(await page.evaluate(() => window.__rec.length)).toBe(1);
});

test('micButton_interim_keepsTypedPrefix', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.fill('#chatInput', 'Bueno,');
    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'yo creo', false);
    await expect(page.locator('#chatInput')).toHaveValue('Bueno, yo creo');
    await lastRecognition(page, 'emit', 'yo creo que sí', true);
    await expect(page.locator('#chatInput')).toHaveValue('Bueno, yo creo que sí');
});

test('micButton_permissionDenied_showsComposerError', async ({ page }) => {
    await setup(page);
    await startConversation(page);

    await page.click('#micButton');
    await lastRecognition(page, 'fail', 'not-allowed');

    await expect(page.locator('#composerError')).toHaveText('Micrófono bloqueado: permítelo en los ajustes del sitio');
    await expect(page.locator('#micButton')).not.toHaveClass(/listening/);
});

test('sendAfterMic_reply_speaksSpokenTextAndShowsCorrectionsCardNotSpoken', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__spoken = []; });

    await page.click('#micButton');
    await lastRecognition(page, 'emit', 'ayer yo he ido al trabajo', true);
    await page.click('#sendButton');

    const reply = page.locator('.message.assistant').last();
    await expect(reply).toContainText('Respuesta 1.');
    const card = reply.locator('.corrections-card');
    await expect(card).toBeVisible();
    await expect(card).toContainText('Correcciones de tu mensaje');
    await expect(card.locator('del')).toHaveText('yo he ido');
    await expect(card.locator('strong')).toHaveText('fui');
    await expect(card).toContainText('Con «ayer» se usa el indefinido.');

    await expect.poll(() => spokenText(page)).toContain('Respuesta 1.');
    const spoken = await spokenText(page);
    expect(spoken).not.toContain('fui');
    expect(spoken).not.toContain('indefinido');
});

test('historyLoad_conversationChat_showsCardsAndDoesNotSpeak', async ({ page }) => {
    await setup(page, { existing: true });

    await page.click('.conversation-item');

    await expect(page.locator('.message.assistant').last()).toContainText('¿Vas siempre en bici?');
    await expect(page.locator('.corrections-card')).toHaveCount(1);
    await expect(page.locator('.corrections-card del')).toHaveText('yo he ido');
    await page.waitForTimeout(300);
    expect(await spokenText(page)).toBe('');
});

test('replayButton_click_speaksThatBubbleAgain', async ({ page }) => {
    await setup(page, { existing: true });
    await page.click('.conversation-item');
    await expect(page.locator('.message.assistant .replay-button')).toHaveCount(2);

    const before = await cancelled(page);
    await page.locator('.message.assistant').first().locator('.replay-button').click();

    await expect.poll(() => spokenText(page)).toContain('¿Cómo te ha ido el día?');
    expect(await spokenText(page)).not.toContain('bici');
    expect(await cancelled(page)).toBeGreaterThan(before);
});

test('micStart_whileSpeaking_cancelsSpeech', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await expect.poll(() => spokenText(page)).toContain('Hola');

    const before = await cancelled(page);
    await page.click('#micButton');
    expect(await cancelled(page)).toBeGreaterThan(before);
});

test('speakToggle_off_cancelsAndPersistsAcrossReload', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    const speak = page.locator('#speakButton');
    await expect(speak).toHaveAttribute('aria-pressed', 'true');

    const before = await cancelled(page);
    await speak.click();
    await expect(speak).toHaveAttribute('aria-pressed', 'false');
    expect(await cancelled(page)).toBeGreaterThan(before);

    await page.reload();
    await page.waitForLoadState('networkidle');
    await page.click('.conversation-item');
    await expect(page.locator('#speakButton')).toHaveAttribute('aria-pressed', 'false');

    await page.fill('#chatInput', 'Muy bien, gracias');
    await page.click('#sendButton');
    await expect(page.locator('.message.assistant').last()).toContainText('Respuesta 1.');
    await page.waitForTimeout(300);
    expect(await spokenText(page)).toBe('');
});

test('voiceControls_otherCoachOr語_hidden', async ({ page }) => {
    await setup(page);
    await expect(page.locator('#micButton')).toBeHidden();
    await expect(page.locator('#speakButton')).toBeHidden();

    await startConversation(page);
    await expect(page.locator('#micButton')).toBeVisible();

    const before = await cancelled(page);
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]');
    await expect(page.locator('#topicGrid')).toBeVisible();
    await expect(page.locator('#micButton')).toBeHidden();
    await expect(page.locator('#speakButton')).toBeHidden();
    expect(await cancelled(page)).toBeGreaterThan(before);

    await page.click('input[name="coach"][value="none"]');
    await expect(page.locator('#micButton')).toBeHidden();
    await expect(page.locator('#speakButton')).toBeHidden();
});

test('noSpeechRecognition_micHiddenButTypedConversationWorks', async ({ page }) => {
    const state = await setup(page, { recognition: false });
    await startConversation(page);

    await expect(page.locator('#micButton')).toBeHidden();
    await expect(page.locator('#speakButton')).toBeVisible();

    await page.fill('#chatInput', 'Hoy he trabajado mucho');
    await page.click('#sendButton');
    await expect(page.locator('.message.assistant').last()).toContainText('Respuesta 1.');
    expect(state.posts[1]).toMatchObject({ message: 'Hoy he trabajado mucho' });
    await expect.poll(() => spokenText(page)).toContain('Respuesta 1.');
});

test('sidebarOpen_conversationChat_selectsEspanolRadioAndGlyph谈', async ({ page }) => {
    await setup(page, { existing: true });

    const item = page.locator('.conversation-item');
    await expect(item).toHaveText('🇪🇸 Conversación');
    await item.click();

    await expect(page.locator('input[name="coach"][value="spanish"]')).toBeChecked();
    await expect(page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="conversation"]')).toHaveClass(/active/);
    await expect(page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]')).not.toHaveClass(/active/);
    await expect(page.locator('#micButton')).toBeVisible();
});

test('conversationTurn_success_reloadsSidebarShowingNewCaption', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    const item = page.locator('.conversation-item');
    await expect(item).toHaveText('🇪🇸 Conversación');

    for (let i = 1; i <= 3; i++) {
        await page.fill('#chatInput', `Turno ${i}`);
        await page.click('#sendButton');
        await expect(page.locator('.message.assistant').last()).toContainText(`Respuesta ${i}.`);
    }

    await expect(item).toHaveText('🇪🇸 🎤 Trabajo remoto');
});

test('micButton_permissionPromptLongerThanSilence_staysConnecting', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__holdAudio = true; });

    await page.click('#micButton');
    await page.clock.runFor(7000);
    await expect(page.locator('#micButton')).toHaveClass(/connecting/);

    await lastRecognition(page, 'audioStart');
    await lastRecognition(page, 'emit', 'ayer fui', true);
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fui');
});

test('conversationGlyph谈_doubleClick_startsOneChat', async ({ page }) => {
    const state = await setup(page);
    // Hold the start POST so the second click lands while the first is in flight.
    await page.route('**/api/chat', async route => {
        await new Promise(r => setTimeout(r, 300));
        await route.fallback();
    });

    await page.dblclick('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="conversation"]');

    await expect(page.locator('.message.assistant').last()).toContainText(OPENING);
    await page.waitForTimeout(500);
    expect(state.posts).toHaveLength(1);
});

test('espanolRadio_afterLeaving谈Chat_showsSetupWithoutStartingChat', async ({ page }) => {
    const state = await setup(page, { existing: true });
    await page.click('.conversation-item');
    await expect(page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="conversation"]')).toHaveClass(/active/);

    await page.click('input[name="coach"][value="none"]');
    await page.click('input[name="coach"][value="spanish"]');

    await expect(page.locator('#topicGrid')).toBeVisible();
    await page.waitForTimeout(300);
    expect(state.posts).toHaveLength(0);
    await expect(page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]')).toHaveClass(/active/);
});

test('liveReply_whileOlderReplyPlaying_cancelsItFirst', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await expect.poll(() => spokenText(page)).toContain('Hola');

    const before = await cancelled(page);
    await page.fill('#chatInput', 'Muy bien');
    await page.click('#sendButton');

    await expect.poll(() => spokenText(page)).toContain('Respuesta 1.');
    expect(await cancelled(page)).toBeGreaterThan(before);
});

test('liveReply_multiSentence_queuesOneUtterancePerSentence', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.evaluate(() => { window.__spoken = []; });

    await page.fill('#chatInput', 'Muy bien');
    await page.click('#sendButton');

    await expect.poll(() => page.evaluate(() => window.__spoken.map(s => s.text)))
        .toEqual(['Respuesta 1.', '¿Y qué más?']);
});

test('voiceJs_source_hasNoRegexLookbehind', async ({ request }) => {
    // Safari < 16.4 can't parse a lookbehind: the whole file would fail to load.
    const source = await (await request.get('/voice.js')).text();
    expect(source).not.toMatch(/\(\?<[=!]/);
});

// ── Summary (📋✓): LLM recap of the corrections, closes the chat, seeds 語 practice ──

async function openExistingChat(page) {
    await page.click('.conversation-item[data-id="conv-1"]');
    await expect(page.locator('.message.assistant').last()).toBeVisible();
}

test('summaryButton_freshChatOnlyOpening_hidden', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await expect(page.locator('#micButton')).toBeVisible();
    await expect(page.locator('#summaryButton')).toBeHidden();
});

test('summaryButton_afterOneReply_visibleAndHiddenIn語', async ({ page }) => {
    await setup(page);
    await startConversation(page);
    await page.fill('#chatInput', 'ayer fui al trabajo');
    await page.click('#sendButton');
    await expect(page.locator('.message.assistant').last()).toContainText('Respuesta 1');

    await expect(page.locator('#summaryButton')).toBeVisible();
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]');
    await expect(page.locator('#summaryButton')).toBeHidden();
});

test('summaryButton_noSpeechRecognition_stillVisible', async ({ page }) => {
    await setup(page, { existing: true, recognition: false });
    await openExistingChat(page);
    await expect(page.locator('#micButton')).toBeHidden();
    await expect(page.locator('#summaryButton')).toBeVisible();
});

test('summaryButton_cancelModal_sendsNothing', async ({ page }) => {
    const state = await setup(page, { existing: true });
    await openExistingChat(page);

    await page.click('#summaryButton');
    await expect(page.locator('.noam-confirm-modal')).toContainText('Terminar la conversación');
    await page.click('.noam-confirm-modal button:has-text("Cancelar")');

    await expect(page.locator('.noam-confirm-modal')).toHaveCount(0);
    expect(state.summaryPosts).toHaveLength(0);
    await expect(page.locator('.chat-input-container')).toBeVisible();
});

test('summaryButton_confirm_postsModelEffortRendersCardAndClosesChat', async ({ page }) => {
    const state = await setup(page, { existing: true });
    await openExistingChat(page);

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect.poll(() => state.summaryPosts.length).toBe(1);
    expect(state.summaryPosts[0]).toEqual({ model: 'sonnet-4-6', effort: 'medium', forgiving: false });
    const card = page.locator('.summary-card');
    await expect(card).toContainText('Resumen de la conversación');
    await expect(card.locator('.correction-row')).toHaveCount(3);
    await expect(card.locator('.correction-row').first().locator('del')).toHaveText('la cantidad calorías');
    await expect(card.locator('.correction-row').first().locator('strong')).toHaveText('la cantidad de calorías');
    await expect(card.locator('.correction-row').last().locator('strong')).toHaveText('tener mono de algo');
    await expect(card.locator('.correction-row').last()).toContainText('tener muchísimas ganas de algo');
    await expect(page.locator('.chat-input-container')).toBeHidden();
    await expect(page.locator('#summaryButton')).toBeHidden();
    await expect(page.locator('.message:has(.summary-card) .replay-button')).toHaveCount(0);
    await expect(page.getByRole('button', { name: 'Practicar las 3 frases en modo 語' })).toBeVisible();
    await expect(page.locator('.noam-confirm-modal')).toHaveCount(0);
});

test('summaryButton_confirm_sidebarItemGainsBadge', async ({ page }) => {
    await setup(page, { existing: true });
    await openExistingChat(page);
    await expect(page.locator('.conversation-item[data-id="conv-1"] .summary-badge')).toHaveCount(0);

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect(page.locator('.conversation-item[data-id="conv-1"] .summary-badge')).toHaveCount(1);
});

test('summaryPracticeButton_click_seedsSpanishChatWithPhrasesOnePerLine', async ({ page }) => {
    const state = await setup(page, { existing: true, summary: SUMMARY });
    await openExistingChat(page);

    await page.getByRole('button', { name: 'Practicar las 3 frases en modo 語' }).click();

    await expect.poll(() => state.posts.length).toBe(1);
    expect(state.posts[0]).toMatchObject({
        coachType: 'spanish',
        message: 'la cantidad de calorías\nme refería a la frase\ntener mono de algo',
    });
    await expect(page.locator('.message.assistant').last()).toContainText('Vamos a practicar.');
});

test('openConversation_summarized_rendersSummaryLastAndHidesComposer', async ({ page }) => {
    await setup(page, { existing: true, summary: SUMMARY });
    await openExistingChat(page);

    await expect(page.locator('.message').last().locator('.summary-card')).toBeVisible();
    await expect(page.locator('.chat-input-container')).toBeHidden();
    await expect(page.locator('#summaryButton')).toBeHidden();
    await expect(page.locator('#micButton')).toBeHidden();
});

test('openConversation_afterSummarized_otherModeRestoresComposer', async ({ page }) => {
    await setup(page, { existing: true, summary: SUMMARY });
    await openExistingChat(page);
    await expect(page.locator('.chat-input-container')).toBeHidden();

    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]');

    await expect(page.locator('.chat-input-container')).toBeVisible();
});

test('openConversation_notSummarized_summaryMissIsIgnored', async ({ page }) => {
    await setup(page, { existing: true });
    await openExistingChat(page);

    await expect(page.locator('.summary-card')).toHaveCount(0);
    await expect(page.locator('.chat-input-container')).toBeVisible();
});

test('sidebar_summarizedItem_showsBadgeAfterTopicTextOthersDont', async ({ page }) => {
    await setup(page, { existing: true, summary: SUMMARY });

    const item = page.locator('.conversation-item[data-id="conv-1"]');
    await expect(item.locator('.summary-badge')).toHaveCount(1);
    expect(await item.evaluate(el => el.lastElementChild.classList.contains('summary-badge')
        && el.firstChild.nodeType === Node.TEXT_NODE)).toBe(true);
    await expect(page.locator('.conversation-item[data-id="other"] .summary-badge')).toHaveCount(0);
});

test('summaryButton_postFailsTwice_showsErrorInModalAndKeepsChatOpen', async ({ page }) => {
    const state = await setup(page, { existing: true, summaryStatus: 500 });
    await openExistingChat(page);

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect(page.locator('.noam-modal-error')).toContainText('Summary exploded');
    expect(state.summaryPosts).toHaveLength(2);
    await expect(page.locator('.summary-card')).toHaveCount(0);
    await expect(page.locator('.chat-input-container')).toBeVisible();
    await expect(page.locator('#summaryButton')).toBeVisible();
});

test('summaryButton_firstPostFails_retriesOnceAndRendersCard', async ({ page }) => {
    const state = await setup(page, { existing: true, summaryStatus: 500, summaryFailures: 1 });
    await openExistingChat(page);

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect(page.locator('.summary-card')).toBeVisible();
    expect(state.summaryPosts).toHaveLength(2);
    await expect(page.locator('.noam-confirm-modal')).toHaveCount(0);
    await expect(page.locator('.chat-input-container')).toBeHidden();
});

test('summaryButton_postRejected4xx_noRetryShowsError', async ({ page }) => {
    const state = await setup(page, { existing: true, summaryStatus: 400 });
    await openExistingChat(page);

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect(page.locator('.noam-modal-error')).toContainText('Summary exploded');
    expect(state.summaryPosts).toHaveLength(1);
});

test('summaryButton_firstPostNetworkFailure_retriesOnceAndRendersCard', async ({ page }) => {
    const state = await setup(page, { existing: true });
    await openExistingChat(page);
    let aborted = false;
    await page.route(`**/api/conversations/${CONVERSATION_ID}/summary`, route => {
        if (route.request().method() !== 'POST' || aborted) return route.fallback();
        aborted = true;
        return route.abort('failed');
    });

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect(page.locator('.summary-card')).toBeVisible();
    expect(aborted).toBe(true);
    expect(state.summaryPosts).toHaveLength(1);
});

test('conversationButton_onClosedChat_startsNewConversation', async ({ page }) => {
    const state = await setup(page, { existing: true, summary: SUMMARY });
    await openExistingChat(page);
    await expect(page.locator('.chat-input-container')).toBeHidden();
    // The server mints a fresh id for the new chat; the shared fake would reuse the closed one.
    await page.route('**/api/chat', route => {
        state.posts.push(JSON.parse(route.request().postData()));
        return route.fulfill({ contentType: 'application/json',
            body: JSON.stringify({ conversationId: 'conv-2', answer: OPENING, corrections: [] }) });
    });
    await page.route('**/api/conversations/conv-2', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify([
            { role: 'user', content: OPENING_INSTRUCTION },
            { role: 'assistant', content: OPENING, corrections: [] }]) })
    );

    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="conversation"]');

    await expect.poll(() => state.posts.length).toBe(1);
    expect(state.posts[0]).toMatchObject({ coachType: 'spanish-conversation', message: '' });
    expect(state.posts[0].conversationId).toBeFalsy();
    await expect(page.locator('.chat-input-container')).toBeVisible();
});

test('summaryButton_whileReplyIsPending_hiddenThenBack', async ({ page }) => {
    await setup(page, { existing: true });
    await openExistingChat(page);
    let release;
    const held = new Promise(resolve => { release = resolve; });
    await page.route('**/api/chat', async route => { await held; await route.fallback(); });

    await page.fill('#chatInput', 'ayer fui al trabajo');
    await page.click('#sendButton');

    await expect(page.locator('#summaryButton')).toBeHidden();
    release();
    await expect(page.locator('.message.assistant').last()).toContainText('Respuesta 1');
    await expect(page.locator('#summaryButton')).toBeVisible();
});

test('openConversation_summaryWithNoItems_hidesPracticeButton', async ({ page }) => {
    await setup(page, { existing: true, summary: { ...SUMMARY, items: [] } });
    await openExistingChat(page);

    await expect(page.locator('.summary-card')).toBeVisible();
    await expect(page.locator('.summary-practice')).toHaveCount(0);
});

// ── 😌 Forgiving mode: a per-language pref sent with every 谈 turn and with the summary ──

const forgiving = page => page.locator('#forgivingCheckbox');

test('forgivingCheckbox_谈_visibleWithMicHiddenElsewhere', async ({ page }) => {
    await setup(page);
    await expect(forgiving(page)).toBeHidden();

    await startConversation(page);
    await expect(forgiving(page)).toBeVisible();

    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]');
    await expect(page.locator('#topicGrid')).toBeVisible();
    await expect(forgiving(page)).toBeHidden();

    await page.click('input[name="coach"][value="none"]');
    await expect(forgiving(page)).toBeHidden();
});

test('forgivingCheckbox_noSpeechRecognition_hidden', async ({ page }) => {
    await setup(page, { recognition: false });
    await startConversation(page);

    await expect(page.locator('#speakButton')).toBeVisible();
    await expect(forgiving(page)).toBeHidden();
});

test('forgivingCheckbox_spanish_uncheckedByDefaultWithSpanishTooltipAndSentFalse', async ({ page }) => {
    const state = await setup(page);
    await startConversation(page);

    await expect(forgiving(page)).not.toBeChecked();
    await expect(forgiving(page)).toHaveAttribute('title', 'Modo indulgente');
    await expect(forgiving(page)).toHaveAttribute('aria-label', 'Modo indulgente');

    await page.fill('#chatInput', 'ayer fui al trabajo');
    await page.click('#sendButton');
    await expect.poll(() => state.posts.length).toBe(2);
    expect(state.posts[1].forgiving).toBe(false);
});

test('forgivingCheckbox_checked_persistsAcrossReloadAndRidesTurnAndSummary', async ({ page }) => {
    const state = await setup(page, { existing: true });
    await openExistingChat(page);

    await forgiving(page).check();
    expect(await page.evaluate(() => localStorage.getItem('coach.voice.forgiving.es'))).toBe('true');
    await page.fill('#chatInput', 'ayer fui al trabajo');
    await page.click('#sendButton');
    await expect.poll(() => state.posts.length).toBe(1);
    expect(state.posts[0].forgiving).toBe(true);

    await page.reload();
    await page.waitForLoadState('networkidle');
    await openExistingChat(page);
    await expect(forgiving(page)).toBeChecked();

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');
    await expect.poll(() => state.summaryPosts.length).toBe(1);
    expect(state.summaryPosts[0]).toEqual({ model: 'sonnet-4-6', effort: 'medium', forgiving: true });
});

test('forgivingCheckbox_storageRefused_keptForThePageAndSent', async ({ page }) => {
    await page.addInitScript(() => {
        const refuse = key => key.startsWith('coach.voice.forgiving');
        const { getItem, setItem } = Storage.prototype;
        Storage.prototype.getItem = function (key) {
            if (refuse(key)) throw new DOMException('denied', 'SecurityError');
            return getItem.call(this, key);
        };
        Storage.prototype.setItem = function (key, value) {
            if (refuse(key)) throw new DOMException('denied', 'SecurityError');
            return setItem.call(this, key, value);
        };
    });
    const state = await setup(page, { existing: true });
    await openExistingChat(page);

    await forgiving(page).check();
    await sendTurn(page);
    expect(state.posts[0].forgiving).toBe(true);

    // Leaving and reopening the chat re-syncs the checkbox from the pref.
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]');
    await expect(page.locator('#topicGrid')).toBeVisible();
    await openExistingChat(page);
    await expect(forgiving(page)).toBeChecked();

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');
    await expect.poll(() => state.summaryPosts.length).toBe(1);
    expect(state.summaryPosts[0].forgiving).toBe(true);
});

test('forgivingCheckbox_noSpeechRecognition_prefNotSentWithTurnOrSummary', async ({ page }) => {
    await page.addInitScript(() => localStorage.setItem('coach.voice.forgiving.es', 'true'));
    const state = await setup(page, { existing: true, recognition: false });
    await openExistingChat(page);
    await expect(forgiving(page)).toBeHidden();

    await sendTurn(page);
    expect(state.posts[0]).not.toHaveProperty('forgiving');

    await page.click('#summaryButton');
    await page.click('.noam-confirm-modal button:has-text("Resumir")');
    await expect.poll(() => state.summaryPosts.length).toBe(1);
    expect(state.summaryPosts[0]).toEqual({ model: 'sonnet-4-6', effort: 'medium' });
});

// ── ⏱ Session timer: 15:00 from the first real message, then the summary modal ──

const timer = page => page.locator('#conversationTimer');
const confirmModal = page => page.locator('.noam-confirm-modal');
const MINUTE = 60_000;

async function sendTurn(page, text = 'ayer fui al trabajo') {
    await page.fill('#chatInput', text);
    await page.click('#sendButton');
    // The click disables the composer synchronously; it comes back once the reply rendered.
    await expect(page.locator('#chatInput')).toBeEnabled();
}

test('sessionTimer_firstMessage_appearsAt15AndCountsDown', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    await expect(timer(page)).toBeHidden();

    await sendTurn(page);
    await expect(timer(page)).toBeVisible();
    await expect(timer(page)).toHaveText('15:00');

    await page.clock.runFor(61_000);
    await expect(timer(page)).toHaveText('13:59');
});

test('sessionTimer_expiredWithEmptyBox_opensSummaryModal', async ({ page }) => {
    await page.clock.install();
    const state = await setup(page);
    await startConversation(page);
    await sendTurn(page);

    await page.clock.runFor(15 * MINUTE);

    await expect(timer(page)).toHaveText('00:00');
    await expect(confirmModal(page)).toContainText('Terminar la conversación');
    expect(state.summaryPosts).toHaveLength(0);
});

test('sessionTimer_expiredWithText_waitsUntilBoxIsEmpty', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    await sendTurn(page);
    await page.fill('#chatInput', 'y luego');

    await page.clock.runFor(15 * MINUTE + 2000);
    await expect(timer(page)).toHaveText('00:00');
    await expect(confirmModal(page)).toHaveCount(0);

    await page.fill('#chatInput', '');
    await expect(confirmModal(page)).toBeVisible();
});

test('sessionTimer_expiredWhileReplyPending_opensAfterReplyRenders', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    await sendTurn(page);
    let release;
    const held = new Promise(resolve => { release = resolve; });
    await page.route('**/api/chat', async route => { await held; await route.fallback(); });

    // Expire it just after the send, well inside the turn's own abort timeout.
    await page.clock.runFor(15 * MINUTE - 2000);
    await page.fill('#chatInput', 'otra cosa');
    await page.click('#sendButton');
    await page.clock.runFor(4000);
    await expect(timer(page)).toHaveText('00:00');
    await expect(confirmModal(page)).toHaveCount(0);

    release();
    await expect(page.locator('.message.assistant').last()).toContainText('Respuesta 2');
    await expect(confirmModal(page)).toBeVisible();
});

test('sessionTimer_expiredWhileMicListening_opensOnlyAfterMicStops', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    await sendTurn(page);

    // Inside the mic's 6 s silence window, so only the user closes it.
    await page.clock.runFor(15 * MINUTE - 2000);
    await page.click('#micButton');
    await expect(page.locator('#micButton')).toHaveClass(/listening/);
    await page.clock.runFor(3000);
    await expect(timer(page)).toHaveText('00:00');
    await expect(confirmModal(page)).toHaveCount(0);

    await page.click('#micButton');
    await expect(confirmModal(page)).toBeVisible();
});

test('sessionTimer_firstSendFails_notStartedUntilATurnIsAnswered', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    let failNext = true;
    await page.route('**/api/chat', route => {
        if (!failNext) return route.fallback();
        failNext = false;
        return route.fulfill({ status: 500, contentType: 'application/json',
            body: JSON.stringify({ message: 'Boom' }) });
    });

    await sendTurn(page);
    await expect(page.locator('#chatInput')).toHaveValue('ayer fui al trabajo');
    await expect(timer(page)).toBeHidden();

    await page.clock.runFor(MINUTE);
    await sendTurn(page);
    await expect(timer(page)).toHaveText('15:00');
});

test('sessionTimer_cancel_restartsAtFiveMinutesAndReopens', async ({ page }) => {
    await page.clock.install();
    await setup(page);
    await startConversation(page);
    await sendTurn(page);
    await page.clock.runFor(15 * MINUTE);
    await expect(confirmModal(page)).toBeVisible();

    await page.click('.noam-confirm-modal button:has-text("Cancelar")');
    await expect(confirmModal(page)).toHaveCount(0);
    await expect(timer(page)).toHaveText('05:00');

    await page.clock.runFor(5 * MINUTE);
    await expect(confirmModal(page)).toBeVisible();
    await page.click('.noam-confirm-modal button:has-text("Cancelar")');
    await expect(timer(page)).toHaveText('05:00');
});

test('sessionTimer_confirm_closesChatAndHidesTimer', async ({ page }) => {
    await page.clock.install();
    const state = await setup(page);
    await startConversation(page);
    await sendTurn(page);
    await page.clock.runFor(15 * MINUTE);

    await page.click('.noam-confirm-modal button:has-text("Resumir")');

    await expect(page.locator('.summary-card')).toBeVisible();
    expect(state.summaryPosts).toHaveLength(1);
    await expect(page.locator('.chat-input-container')).toBeHidden();
    await expect(timer(page)).toBeHidden();
});

test('sessionTimer_reload_hiddenUntilNextMessageStartsFresh15', async ({ page }) => {
    await page.clock.install();
    await setup(page, { existing: true });
    await openExistingChat(page);
    await sendTurn(page);
    await page.clock.runFor(3 * MINUTE);
    await expect(timer(page)).toHaveText('12:00');

    await page.reload();
    await page.waitForLoadState('networkidle');
    await openExistingChat(page);
    await expect(timer(page)).toBeHidden();

    await sendTurn(page, 'otra vez');
    await expect(timer(page)).toHaveText('15:00');
});

test('sessionTimer_chatSwitchOr語_hiddenAndReset', async ({ page }) => {
    await page.clock.install();
    await setup(page, { existing: true });
    await openExistingChat(page);
    await sendTurn(page);
    await expect(timer(page)).toBeVisible();

    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="language"]');
    await expect(page.locator('#topicGrid')).toBeVisible();
    await expect(timer(page)).toBeHidden();

    await openExistingChat(page);
    await expect(page.locator('#micButton')).toBeVisible();
    await expect(timer(page)).toBeHidden();
});
