const { test, expect } = require('@playwright/test');
const { MODELS_RESPONSE } = require('./fixtures');

const NOAM_BASE = 'http://noam.test';

// The draft snapshot has several writers and no owner, so ordinary navigation
// can quietly destroy state that an undelivered turn still depends on. These
// cover the three ways that happens.

async function routeDefaults(page) {
    await page.route('**/api/models', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify(MODELS_RESPONSE) })
    );
    await page.route('**/api/conversations', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify([]) })
    );
}

/** /api/chat that is unreachable until `state.offline` is cleared. */
async function routeChat(page, state) {
    await page.route('**/api/chat', async route => {
        if (state.offline) return route.abort('failed');
        const body = JSON.parse(route.request().postData());
        state.posts.push(body);
        await route.fulfill({
            contentType: 'application/json',
            body: JSON.stringify({
                conversationId: body.conversationId || 'conv-1',
                answer: `respuesta a ${body.message}`,
            }),
        });
    });
}

const readDraft = page => page.evaluate(() => {
    try { return JSON.parse(localStorage.getItem('coach.draft')); } catch { return null; }
});

async function send(page, text) {
    await page.fill('#chatInput', text);
    await page.press('#chatInput', 'Enter');
}

test('a brand new chat leaves no draft behind', async ({ page }) => {
    await routeDefaults(page);
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    // startNewChat clears the draft and then posts its welcome bubble, whose own
    // deferred save rewrites the key 300 ms later — so the clear has to outlive
    // that, or the invariant it implies simply doesn't hold.
    await page.click('#newChatButton');
    await page.waitForTimeout(500);

    expect(await readDraft(page)).toBeNull();
});

test('entering a setup screen keeps an undelivered turn recoverable', async ({ page }) => {
    const state = { offline: true, posts: [] };
    await routeDefaults(page);
    await routeChat(page, state);
    // The 文 button starts disabled until probeNoamAvailability() resolves; stub
    // both calls it makes so the probe succeeds and the button is clickable.
    await page.route('**/api/noam/config', route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify({ baseUrl: NOAM_BASE, profiles: { es: 'p1' } }) })
    );
    await page.route(`${NOAM_BASE}/documents?language=es`, route =>
        route.fulfill({ contentType: 'application/json', body: JSON.stringify([]) })
    );

    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await send(page, 'primera');
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    // 文 empties the chat pane for the documents shell. The queued turn survives
    // in the outbox, so its bubble snapshot must survive too — without it the
    // next flush has nothing to settle the answer onto and drops it silently.
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="documents"]');
    // The noam shell posts no bubble of its own, so nothing schedules a save
    // until the user types — and then the snapshot is of a pane the pending
    // bubble is no longer in. clearDraft's refusal doesn't cover that: this
    // overwrites the key rather than removing it.
    await page.fill('#chatInput', 'otra cosa');
    await page.evaluate(() => window.saveDraftNow());

    const draft = await readDraft(page);
    expect(draft).not.toBeNull();
    expect(draft.messages.some(m => m.content === 'primera' && m.outboxId)).toBe(true);

    // Reload offline: the pending bubble comes back and the replayed answer lands.
    await page.reload();
    await page.waitForLoadState('networkidle');
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    state.offline = false;
    await page.evaluate(() => window.flushOutbox());

    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a primera');
    await expect(page.locator('.message.user.pending')).toHaveCount(0);
});

test('a setup screen that posts its own bubble still keeps an undelivered turn', async ({ page }) => {
    const state = { offline: true, posts: [] };
    await routeDefaults(page);
    await routeChat(page, state);

    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await send(page, 'primera');
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    // 字 wipes the pane and adds its own welcome bubble, whose deferred save
    // rewrites the draft 300 ms later with no hand on the keyboard — the same
    // overwrite the noam shell needs a keystroke for.
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="words"]');
    await expect(page.locator('.message.assistant').last()).toContainText('字');
    await page.waitForTimeout(500);

    const draft = await readDraft(page);
    expect(draft.messages.some(m => m.content === 'primera' && m.outboxId)).toBe(true);

    await page.reload();
    await page.waitForLoadState('networkidle');
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    state.offline = false;
    await page.evaluate(() => window.flushOutbox());

    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a primera');
    await expect(page.locator('.message.user.pending')).toHaveCount(0);
});

test('a restored 字 screen can still route a pasted word list', async ({ page }) => {
    await routeDefaults(page);
    let translateWords = null;
    await page.route('**/api/spanish/words/translate', async route => {
        translateWords = JSON.parse(route.request().postData()).words;
        await route.fulfill({
            contentType: 'application/json',
            body: JSON.stringify({ setId: 'set-1', items: [{ prompt: 'wine', hint: 'v···', answer: 'vino' }] }),
        });
    });
    await page.route('**/api/chat', route => route.abort('failed'));

    await page.goto('/');
    await page.waitForLoadState('networkidle');

    // 字's whole UI is one addMessage bubble, so it is in the snapshot — unlike a
    // topic grid. Type into it without sending, then reload.
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="words"]');
    await expect(page.locator('.message.assistant').last()).toContainText('字');
    await page.fill('#chatInput', 'vino');
    await page.evaluate(() => window.saveDraftNow());

    await page.reload();
    await page.waitForLoadState('networkidle');
    await expect(page.locator('.message.assistant').last()).toContainText('字');
    await expect(page.locator('#chatInput')).toHaveValue('vino');

    // The restored prompt asks for a word list, so sending one must mint a quiz —
    // not post prose to /api/chat with no way back except toggling 語 first.
    await page.press('#chatInput', 'Enter');

    await expect(page.locator('.word-answer').first()).toBeVisible();
    expect(translateWords).toBe('vino');
});

test('an undelivered turn outranks the topic-grid fallback', async ({ page }) => {
    const state = { offline: true, posts: [] };
    await routeDefaults(page);
    await routeChat(page, state);
    await page.route('**/api/coaches/spanish/topics', route =>
        route.fulfill({
            contentType: 'application/json',
            body: JSON.stringify([{ level: 'A1', topics: ['viajes'] }]),
        })
    );

    await page.goto('/');
    await page.waitForLoadState('networkidle');

    // Unlike the other setups, Español lets a real turn be sent once a topic is
    // picked — and activeSetup stays 'spanish' until a response arrives, so the
    // reload below finds a queued turn inside a setup snapshot.
    await page.click('input[name="coach"][value="spanish"]');
    await page.click('#topicGrid .topic-button');
    await send(page, 'primera');
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    await page.evaluate(() => window.saveDraftNow());
    await page.reload();
    await page.waitForLoadState('networkidle');

    // Wiping the pane for a fresh chat would take the pending bubble with it, and
    // the replayed answer would have nothing to land on.
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    state.offline = false;
    await page.evaluate(() => window.flushOutbox());

    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a primera');
    await expect(page.locator('.message.user.pending')).toHaveCount(0);
});

test('a restored topic grid falls back to a fresh chat rather than an orphaned welcome', async ({ page }) => {
    await routeDefaults(page);
    await page.route('**/api/coaches/spanish/topics', route =>
        route.fulfill({
            contentType: 'application/json',
            body: JSON.stringify([{ level: 'A1', topics: ['viajes'] }]),
        })
    );
    await page.route('**/api/chat', route => route.abort('failed'));

    await page.goto('/');
    await page.waitForLoadState('networkidle');

    // A topic grid renders outside addMessage, so only its welcome bubble is in
    // the snapshot — restoring that alone would show an instruction with no grid.
    await page.click('input[name="coach"][value="spanish"]');
    await expect(page.locator('#topicGrid .topic-button').first()).toBeVisible();
    await page.fill('#chatInput', 'hola');
    await page.evaluate(() => window.saveDraftNow());

    await page.reload();
    await page.waitForLoadState('networkidle');

    await expect(page.locator('.message.assistant').last()).toContainText('New chat');
});
