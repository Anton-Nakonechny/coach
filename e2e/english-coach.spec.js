const { test, expect } = require('@playwright/test');
const { MODELS_RESPONSE } = require('./fixtures');

// The English coach: a second line in the coach panel, the Español line's twin on the
// same LANGUAGES map — its own strings, slug, locale and sidebar colour. index.html
// never hides a language line (chat.html's per-profile visibility is in noam-bearer.spec.js).

const json = (route, body, status = 200) =>
    route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });

const englishLine = page => page.locator('.language-line[data-language="english"]');
const englishGlyph = (page, mode) =>
    page.locator(`.language-mode-toggle[data-language="english"] .mode-btn[data-mode="${mode}"]`);

/** A stubbed index.html; `conversations` seeds the sidebar, every /api/chat post is recorded. */
async function setup(page, { conversations = [], recognition = false } = {}) {
    const state = { posts: [], translatePosts: [] };
    await page.addInitScript(withRecognition => {
        window.__spoken = [];
        Object.defineProperty(window, 'speechSynthesis', { value: {
            getVoices: () => [], speaking: false,
            speak: u => window.__spoken.push({ text: u.text, lang: u.lang }),
            cancel: () => { } } });
        class FakeRecognition { start() { } stop() { this.onend?.(); } abort() { this.onend?.(); } }
        window.SpeechRecognition = window.webkitSpeechRecognition = withRecognition ? FakeRecognition : undefined;
    }, recognition);
    await page.route('**/api/models', route => json(route, MODELS_RESPONSE));
    // Like the server, the listing gains the 谈 chat once it is started (the client reads its coachType there).
    await page.route('**/api/conversations', route => json(route, state.posts.length
        ? [{ conversationId: 'conv-en', preview: '🇬🇧 Conversation', coachType: 'english-conversation' }, ...conversations]
        : conversations));
    await page.route('**/api/noam/config', route => json(route, { baseUrl: 'http://noam.test', profiles: {} }));
    await page.route('**/api/coaches/english/topics', route =>
        json(route, [{ level: 'B1', topics: ['Present perfect'] }, { level: 'B2', topics: ['Mixed conditionals'] }]));
    await page.route('**/api/english/words/translate', route => {
        state.translatePosts.push(JSON.parse(route.request().postData()));
        return json(route, { setId: 'set-1', items: [{ prompt: 'колір', hint: 'co····', answer: 'colour' }] });
    });
    // The client re-reads a chat it just started, so the history follows the posts like the server's.
    const history = [];
    await page.route('**/api/conversations/conv-en', route => json(route, history));
    await page.route('**/api/chat', route => {
        const body = JSON.parse(route.request().postData());
        state.posts.push(body);
        const answer = 'Hi! How is your day going?';
        history.push({ role: 'user', content: 'Start the conversation.' }, { role: 'assistant', content: answer, corrections: [] });
        return json(route, { conversationId: 'conv-en', answer, corrections: [] });
    });
    await page.goto('/');
    await page.waitForLoadState('networkidle');
    return state;
}

test('indexHtml_bothLanguageLinesShown', async ({ page }) => {
    await setup(page);

    await expect(page.locator('.language-line[data-language="spanish"]')).toBeVisible();
    await expect(englishLine(page)).toBeVisible();
    await expect(englishLine(page)).toContainText('English');
    for (const mode of ['language', 'words', 'documents', 'conversation'])
        await expect(englishGlyph(page, mode)).toHaveCount(1);
});

test('englishRadio_showsEnglishWelcomeAndEnglishTopics', async ({ page }) => {
    await setup(page);

    await englishLine(page).locator('input[type="radio"]').check();

    await expect(page.locator('.message.assistant').first()).toContainText('New chat');
    await expect(page.locator('.topic-button', { hasText: 'Mixed conditionals' })).toBeVisible();
});

test('english字_translatesThroughEnglishRouteWithEnglishStrings', async ({ page }) => {
    const state = await setup(page);
    await englishGlyph(page, 'words').click();
    await expect(page.locator('.message.assistant').last()).toContainText('vocabulary');

    await page.fill('#chatInput', 'colour');
    await page.click('#sendButton');

    await expect.poll(() => state.translatePosts.length).toBe(1);
    await expect(page.locator('.word-answer').first()).toHaveAttribute('placeholder', 'English…');
    await expect(page.getByRole('button', { name: 'Check ✓' })).toBeVisible();
});

test('english谈_click_startsEnglishConversationAndSpeaksEnGb', async ({ page }) => {
    const state = await setup(page);

    await englishGlyph(page, 'conversation').click();

    await expect(page.locator('.message.assistant').last()).toContainText('How is your day going?');
    expect(state.posts[0]).toMatchObject({ coachType: 'english-conversation', message: '' });
    await expect.poll(() => page.evaluate(() => window.__spoken.length)).toBeGreaterThan(0);
    const langs = await page.evaluate(() => window.__spoken.map(s => s.lang));
    expect(langs.every(l => l === 'en-GB')).toBe(true);
});

test('sidebar_englishRows_blueClassAndColour', async ({ page }) => {
    await setup(page, { conversations: [
        { conversationId: 'en-1', preview: '🇬🇧 English · Present perfect', coachType: 'english' },
        { conversationId: 'en-2', preview: '🇬🇧 🎤 Remote work', coachType: 'english-conversation' },
        { conversationId: 'es-1', preview: '🇪🇸 Español · Ser y estar', coachType: 'spanish' },
    ] });

    const englishRows = page.locator('.conversation-item.english-chat');
    await expect(englishRows).toHaveCount(2);
    const color = await englishRows.first().evaluate(el => getComputedStyle(el).color);
    expect(color).toBe('rgb(79, 127, 224)');
    await expect(page.locator('.conversation-item.spanish-chat')).toHaveCount(1);
});

test('sidebarOpen_englishConversation_selectsEnglishRadioAndGlyph谈', async ({ page }) => {
    await setup(page, { conversations: [
        { conversationId: 'conv-en', preview: '🇬🇧 Conversation', coachType: 'english-conversation' },
    ] });

    await page.click('.conversation-item.english-chat');

    await expect(englishLine(page).locator('input[type="radio"]')).toBeChecked();
    await expect(englishGlyph(page, 'conversation')).toHaveAttribute('aria-pressed', 'true');
});

test('english谈_forgivingCheckbox_checkedByDefaultWithEnglishTooltipAndSentTrue', async ({ page }) => {
    const state = await setup(page, { recognition: true });
    await englishGlyph(page, 'conversation').click();
    await expect(page.locator('.message.assistant').last()).toContainText('How is your day going?');

    const checkbox = page.locator('#forgivingCheckbox');
    await expect(checkbox).toBeVisible();
    await expect(checkbox).toBeChecked();
    await expect(checkbox).toHaveAttribute('title', 'Forgiving mode');
    await expect(checkbox).toHaveAttribute('aria-label', 'Forgiving mode');

    await page.fill('#chatInput', 'I have went to work');
    await page.click('#sendButton');
    await expect.poll(() => state.posts.length).toBe(2);
    expect(state.posts[1].forgiving).toBe(true);
});
