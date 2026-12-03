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
async function setup(page, { existing = false, recognition = true } = {}) {
    await fakeSpeech(page, { recognition });
    const state = { posts: [], started: existing, preview: '🇪🇸 Conversación', history: [], turns: 0 };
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
                ? [{ conversationId: CONVERSATION_ID, coachType: 'spanish-conversation', preview: state.preview }]
                : []),
        })
    );
    await page.route(`**/api/conversations/${CONVERSATION_ID}`, route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify(state.history) })
    );
    await page.route('**/api/chat', route => {
        const body = JSON.parse(route.request().postData());
        state.posts.push(body);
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
    await page.click('button.mode-btn[data-mode="conversation"]');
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
    await expect(page.locator('button.mode-btn[data-mode="conversation"]')).toHaveAttribute('aria-pressed', 'true');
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
    await page.click('button.mode-btn[data-mode="language"]');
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
    await expect(page.locator('button.mode-btn[data-mode="conversation"]')).toHaveClass(/active/);
    await expect(page.locator('button.mode-btn[data-mode="language"]')).not.toHaveClass(/active/);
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

    await page.dblclick('button.mode-btn[data-mode="conversation"]');

    await expect(page.locator('.message.assistant').last()).toContainText(OPENING);
    await page.waitForTimeout(500);
    expect(state.posts).toHaveLength(1);
});

test('espanolRadio_afterLeaving谈Chat_showsSetupWithoutStartingChat', async ({ page }) => {
    const state = await setup(page, { existing: true });
    await page.click('.conversation-item');
    await expect(page.locator('button.mode-btn[data-mode="conversation"]')).toHaveClass(/active/);

    await page.click('input[name="coach"][value="none"]');
    await page.click('input[name="coach"][value="spanish"]');

    await expect(page.locator('#topicGrid')).toBeVisible();
    await page.waitForTimeout(300);
    expect(state.posts).toHaveLength(0);
    await expect(page.locator('button.mode-btn[data-mode="language"]')).toHaveClass(/active/);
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
