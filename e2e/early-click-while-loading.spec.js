const { test, expect } = require('@playwright/test');
const { MODELS_RESPONSE } = require('./fixtures');

// The page is interactive before it finishes booting: the listeners are wired first, then
// models, the owner filter and the sidebar load, and only then does a cold start draw the
// "New chat" welcome. A screen the user picked in between must survive that last step.
//
// /api/conversations is held until the test releases it, so the click always lands
// mid-boot. Its one sidebar row is the "boot finished" signal: the cold-start screen is
// decided synchronously right after the list renders.

const WORDS_PROMPT = /Escribe o pega palabras en español/;
const WELCOME = /New chat\. Pick a model/;

async function holdBoot(page) {
    let release;
    const held = new Promise(resolve => { release = resolve; });
    await page.route('**/api/models', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify(MODELS_RESPONSE) })
    );
    await page.route('**/api/conversations', async route => {
        await held;
        await route.fulfill({ contentType: 'application/json', body: JSON.stringify([
            { conversationId: 'c1', coachType: null, preview: 'Hola', summarized: false }]) });
    });
    await page.route('**/api/coaches/spanish/topics', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify([{ level: 'B1', topics: ['Ser y estar'] }]) })
    );
    await page.goto('/');
    return async () => {
        release();
        await expect(page.locator('.conversation-item', { hasText: 'Hola' })).toBeVisible();
    };
}

test('wordsGlyph_clickedWhileBooting_keepsWordsScreenAndQuizWorks', async ({ page }) => {
    await page.route('**/api/spanish/words/translate', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify({
            setId: 's1', items: [{ prompt: 'Cat', hint: 'g···', answer: 'gato' }] }) })
    );
    const finishBoot = await holdBoot(page);

    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="words"]');
    await expect(page.locator('.message.assistant', { hasText: WORDS_PROMPT })).toBeVisible();
    await finishBoot();

    await expect(page.locator('.message.assistant', { hasText: WORDS_PROMPT })).toBeVisible();
    await expect(page.locator('.message.assistant', { hasText: WELCOME })).toHaveCount(0);
    await page.fill('#chatInput', 'gato');
    await page.click('#sendButton');
    await expect(page.locator('button.topic-button', { hasText: 'Comprobar' })).toBeVisible();
});

test('coachRadio_selectedWhileBooting_keepsTopicGrid', async ({ page }) => {
    const finishBoot = await holdBoot(page);

    await page.check('input[name="coach"][value="spanish"]');
    await expect(page.locator('#topicGrid')).toBeVisible();
    await finishBoot();

    await expect(page.locator('#topicGrid')).toBeVisible();
    await expect(page.locator('.message.assistant', { hasText: WELCOME })).toHaveCount(0);
});

test('untouchedPage_afterBoot_showsWelcome', async ({ page }) => {
    const finishBoot = await holdBoot(page);
    await expect(page.locator('.message.assistant')).toHaveCount(0);

    await finishBoot();

    await expect(page.locator('.message.assistant', { hasText: WELCOME })).toBeVisible();
});
