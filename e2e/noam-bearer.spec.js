const { test, expect } = require('@playwright/test');
const { MODELS_RESPONSE } = require('./fixtures');

// Signed-in chat.html reads/writes the caller's own noam data: the browser-direct
// reads go to noam's token-scoped /me/* routes with the Bearer, the write detours
// through coach-web (which relays the token), and the shared documents list stays
// anonymous (noam rejects an invalid header on any route, so none is sent).
// Every tokened call is stubbed — the real webServer's auth-service isn't running.

const NOAM_BASE = 'http://noam.test';
const DOC_ID = 'doc-1';
const PROFILE_ID = 'p-es';
const USER = { id: '11111111-1111-1111-1111-111111111111', email: 'ana@example.com' };

const json = (route, body, status = 200) =>
    route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
const bearerOf = request => request.headers()['authorization'] || null;

function tokenPair(n) {
    const later = ms => new Date(Date.now() + ms).toISOString();
    return {
        accessToken: `access-${n}`, accessExpiresAt: later(3600_000),
        refreshToken: `refresh-${n}`, refreshExpiresAt: later(7 * 24 * 3600_000), user: USER,
    };
}

const row = i => ({ lexeme: { id: `lex-${i}`, displayText: `palabra${i}` }, translation: `word${i}` });

/** `state.valid` = access tokens noam/coach-web accept; others get 401 on tokened routes. */
async function routeSignedIn(page, { profiles } = {}) {
    const state = {
        valid: new Set(['access-1']),
        noam: [],            // [method + path, bearer] of every noam call
        lexemeStates: [],    // {bearer, body}
        refreshes: 0,
        // noam's real /me shape: StudyProfile carries `profileId`, not `id`.
        profiles: profiles || [
            { profileId: 'p-en', studyLang: 'en', refLang: 'uk' },
            { profileId: PROFILE_ID, studyLang: 'es', refLang: 'en' },
        ],
        profilesFor: {},     // access token -> that account's profiles, for a second user
        noamRejectsAll: false, // noam turns away every Bearer, even ones auth-service just issued
        holdMe: {},          // access token -> promise its GET /me answer waits on
    };
    await page.addInitScript(value => {
        if (sessionStorage.getItem('seeded')) return;
        sessionStorage.setItem('seeded', '1');
        localStorage.setItem('coach.auth.tokens', value);
    }, JSON.stringify(tokenPair(1)));

    await page.route('**/api/**', route => route.request().headers()['authorization']
        ? json(route, { message: 'unstubbed bearer request' }, 599)
        : route.continue());
    const guarded = handler => route => {
        const bearer = bearerOf(route.request());
        if (bearer && !state.valid.has(bearer.replace(/^Bearer /, '')))
            return json(route, { message: 'Session expired' }, 401);
        return handler(route, route.request());
    };
    await page.route('**/api/models', guarded(route => json(route, MODELS_RESPONSE)));
    await page.route('**/api/conversations', guarded(route => json(route, [])));
    await page.route('**/api/auth/me', route => json(route, { message: 'Session expired' }, 401));
    await page.route('**/api/auth/logout', route => route.fulfill({ status: 204, body: '' }));
    await page.route('**/api/auth/refresh', route => {
        state.refreshes++;
        const pair = tokenPair(2);
        state.valid.add(pair.accessToken);
        return json(route, pair);
    });
    await page.route('**/api/noam/config', route =>
        json(route, { baseUrl: NOAM_BASE, profiles: { es: 'legacy-profile' } }));
    await page.route('**/api/noam/lexeme-states', guarded((route, request) => {
        state.lexemeStates.push({ bearer: bearerOf(request), body: JSON.parse(request.postData()) });
        return route.fulfill({ status: 204, body: '' });
    }));
    await page.route('**/api/spanish/words/seed', guarded(route => json(route, { setId: 's', items: [] })));

    const noam = handler => async (route, request) => {
        request = route.request();
        const bearer = bearerOf(request);
        state.noam.push([`${request.method()} ${new URL(request.url()).pathname}`, bearer]);
        if (route.request().method() === 'OPTIONS') return route.fulfill({
            status: 204,
            headers: { 'access-control-allow-origin': '*', 'access-control-allow-headers': '*', 'access-control-allow-methods': '*' },
        });
        if (bearer && (state.noamRejectsAll || !state.valid.has(bearer.replace(/^Bearer /, ''))))
            return route.fulfill({ status: 401, contentType: 'application/json',
                headers: { 'access-control-allow-origin': '*' }, body: '{}' });
        return handler(route);
    };
    const ok = body => route => route.fulfill({
        contentType: 'application/json', headers: { 'access-control-allow-origin': '*' }, body: JSON.stringify(body),
    });
    await page.route(`${NOAM_BASE}/me`, noam(async route => {
        const token = (bearerOf(route.request()) || '').replace(/^Bearer /, '');
        if (state.holdMe[token]) await state.holdMe[token];
        return ok({ userId: USER.id, profiles: state.profilesFor[token] || state.profiles })(route);
    }));
    await page.route(`${NOAM_BASE}/documents?language=es`, noam(ok([
        { id: DOC_ID, title: 'Mi documento', language: 'es', status: 'EXTRACTED', createdAt: '2026-09-01T10:00:00Z' },
    ])));
    await page.route(`${NOAM_BASE}/me/documents/${DOC_ID}/study-items**`, noam(ok({ items: [row(0), row(1)] })));
    await page.route(`${NOAM_BASE}/me/profiles/*/study-queue**`, noam(ok([row(5)])));
    return state;
}

async function enterNoam(page) {
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="documents"]');
}

const callsTo = (state, key) => state.noam.filter(([k]) => k === key);

test('signed-in 文 probes GET /me with the Bearer and uses the es profile', async ({ page }) => {
    const state = await routeSignedIn(page);
    await enterNoam(page);
    await page.click('.noam-doc-row');
    await expect(page.locator('.noam-study-row').first()).toBeVisible();

    expect(callsTo(state, 'GET /me')[0][1]).toBe('Bearer access-1');
    expect(callsTo(state, `GET /me/documents/${DOC_ID}/study-items`)[0][1]).toBe('Bearer access-1');
    // The documents list is shared and anonymous: no header at all.
    expect(callsTo(state, 'GET /documents').every(([, bearer]) => bearer === null)).toBe(true);
    expect(state.noam.some(([key]) => key.startsWith('GET /users') || key.includes('/profiles/legacy'))).toBe(false);
});

test('signed-in Cola reads the es profile study queue with the Bearer', async ({ page }) => {
    const state = await routeSignedIn(page);
    await enterNoam(page);
    await page.click('.noam-tab[data-tab="cola"]');
    await expect(page.locator('.noam-study-row')).toHaveCount(1);

    const calls = callsTo(state, `GET /me/profiles/${PROFILE_ID}/study-queue`);
    expect(calls).toHaveLength(1);
    expect(calls[0][1]).toBe('Bearer access-1');
});

test('marking a word known posts /api/noam/lexeme-states with the Bearer', async ({ page }) => {
    const state = await routeSignedIn(page);
    await enterNoam(page);
    await page.click('.noam-doc-row');
    await page.locator('.noam-study-row').first().locator('.noam-mark-known').click();
    await page.click('.noam-study-back');

    await expect.poll(() => state.lexemeStates).toEqual([
        { bearer: 'Bearer access-1', body: { lexemeIds: ['lex-0'], state: 'KNOWN', language: 'es' } },
    ]);
});

test('a noam 401 refreshes once and retries the read with the new token', async ({ page }) => {
    const state = await routeSignedIn(page);
    await enterNoam(page);
    state.valid.delete('access-1');
    await page.click('.noam-doc-row');
    await expect(page.locator('.noam-study-row').first()).toBeVisible();

    expect(state.refreshes).toBe(1);
    const calls = callsTo(state, `GET /me/documents/${DOC_ID}/study-items`);
    expect(calls.map(([, bearer]) => bearer)).toEqual(['Bearer access-1', 'Bearer access-2']);
});

test('a signed-in user with no es profile gets 文 disabled', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: 'p-en', studyLang: 'en', refLang: 'uk' }] });
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="documents"]')).toBeDisabled();
});

const documentsButton = page => page.locator('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="documents"]');
const spanishLine = page => page.locator('.language-line[data-language="spanish"]');

test('applyCoachVisibility_onlyEnUkProfile_hidesSpanishLine', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: 'p-en', studyLang: 'en', refLang: 'uk' }] });
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(spanishLine(page)).toBeHidden();
});

test('applyCoachVisibility_esProfileWithOtherRefLang_hidesSpanishLine', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: 'p-es-uk', studyLang: 'es', refLang: 'uk' }] });
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(spanishLine(page)).toBeHidden();
});

test('applyCoachVisibility_meFails_showsSpanishLine', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: 'p-en', studyLang: 'en', refLang: 'uk' }] });
    await page.route(`${NOAM_BASE}/me`, route => route.fulfill({
        status: 500, contentType: 'application/json', headers: { 'access-control-allow-origin': '*' }, body: '{}',
    }));
    await page.goto('/chat.html');
    // The probe has run to its failure branch once 文 is disabled.
    await expect(documentsButton(page)).toBeDisabled();

    await expect(spanishLine(page)).toBeVisible();
});

const englishLine = page => page.locator('.language-line[data-language="english"]');

test('applyCoachVisibility_onlyEsEnProfile_hidesEnglishLineShowsSpanish', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: PROFILE_ID, studyLang: 'es', refLang: 'en' }] });
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(englishLine(page)).toBeHidden();
    await expect(spanishLine(page)).toBeVisible();
});

test('applyCoachVisibility_bothProfiles_showsBothLines', async ({ page }) => {
    await routeSignedIn(page);
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(englishLine(page)).toBeVisible();
    await expect(spanishLine(page)).toBeVisible();
});

test('applyCoachVisibility_enProfileWithOtherRefLang_hidesEnglishLine', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: 'p-en-es', studyLang: 'en', refLang: 'es' }] });
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(englishLine(page)).toBeHidden();
});

test('applyCoachVisibility_meFails_showsEnglishLine', async ({ page }) => {
    await routeSignedIn(page, { profiles: [{ profileId: PROFILE_ID, studyLang: 'es', refLang: 'en' }] });
    await page.route(`${NOAM_BASE}/me`, route => route.fulfill({
        status: 500, contentType: 'application/json', headers: { 'access-control-allow-origin': '*' }, body: '{}',
    }));
    await page.goto('/chat.html');
    await expect(documentsButton(page)).toBeDisabled();

    await expect(englishLine(page)).toBeVisible();
});

test('applyCoachVisibility_indexHtmlWithoutLegacyProfile_neverHides', async ({ page }) => {
    await page.route('**/api/models', route => json(route, MODELS_RESPONSE));
    await page.route('**/api/conversations', route => json(route, []));
    await page.route('**/api/noam/config', route => json(route, { baseUrl: NOAM_BASE, profiles: {} }));
    await page.goto('/');
    await expect(documentsButton(page)).toBeDisabled();

    await expect(spanishLine(page)).toBeVisible();
});
const storedTokens = page => page.evaluate(() => JSON.parse(localStorage.getItem('coach.auth.tokens')));

/** Log out here, then sign in as access-<n> from another tab (the storage event signs this one in). */
async function switchAccount(page, n) {
    await page.evaluate(() => window.coachAuth.logout());
    await expect(page.locator('#authOverlay')).toBeVisible();
    const other = await page.context().newPage();
    await other.goto('/style.css');
    await other.evaluate(value => localStorage.setItem('coach.auth.tokens', value),
        JSON.stringify({ ...tokenPair(n), user: { id: '22222222-2222-2222-2222-222222222222', email: 'ben@example.com' } }));
    await other.close();
    await expect(page.locator('#authOverlay')).toBeHidden();
}

test('signing in as another account re-resolves the noam profile', async ({ page }) => {
    const state = await routeSignedIn(page);
    state.valid.add('access-b');
    state.profilesFor['access-b'] = [{ profileId: 'p-es-b', studyLang: 'es', refLang: 'en' }];
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await switchAccount(page, 'b');
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="documents"]');
    await page.click('.noam-tab[data-tab="cola"]');
    await expect(page.locator('.noam-study-row')).toHaveCount(1);

    const calls = callsTo(state, 'GET /me/profiles/p-es-b/study-queue');
    expect(calls.map(([, bearer]) => bearer)).toEqual(['Bearer access-b']);
    expect(callsTo(state, `GET /me/profiles/${PROFILE_ID}/study-queue`)).toHaveLength(0);
});

test('a previous account\'s probe finishing late never overwrites the new account\'s profile', async ({ page }) => {
    const state = await routeSignedIn(page);
    let releaseFirst;
    state.holdMe['access-1'] = new Promise(resolve => { releaseFirst = resolve; });
    state.valid.add('access-b');
    state.profilesFor['access-b'] = [{ profileId: 'p-es-b', studyLang: 'es', refLang: 'en' }];
    await page.goto('/chat.html');
    await expect.poll(() => callsTo(state, 'GET /me').length).toBe(1);

    await switchAccount(page, 'b');
    await expect(documentsButton(page)).toBeEnabled();
    const lateAnswer = page.waitForResponse(response => response.url() === `${NOAM_BASE}/me`
        && response.request().headers()['authorization'] === 'Bearer access-1');
    releaseFirst();
    await lateAnswer;
    // Let the late probe run to completion before 文 reads noamConfig.
    await page.evaluate(() => new Promise(resolve => setTimeout(resolve, 100)));
    await page.click('.language-mode-toggle[data-language="spanish"] .mode-btn[data-mode="documents"]');
    await page.click('.noam-tab[data-tab="cola"]');
    await expect(page.locator('.noam-study-row')).toHaveCount(1);

    expect(callsTo(state, 'GET /me/profiles/p-es-b/study-queue')).toHaveLength(1);
    expect(callsTo(state, `GET /me/profiles/${PROFILE_ID}/study-queue`)).toHaveLength(0);
});

test('文 disabled for an account without an es profile is enabled after switching to one with it', async ({ page }) => {
    const state = await routeSignedIn(page, { profiles: [{ profileId: 'p-en', studyLang: 'en', refLang: 'uk' }] });
    state.valid.add('access-b');
    state.profilesFor['access-b'] = [{ profileId: 'p-es-b', studyLang: 'es', refLang: 'en' }];
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    await expect(documentsButton(page)).toBeDisabled();
    await expect(spanishLine(page)).toBeHidden();

    await switchAccount(page, 'b');

    await expect(documentsButton(page)).toBeEnabled();
    await expect(spanishLine(page)).toBeVisible();
});

test('a 401 from noam itself never signs the user out of coach', async ({ page }) => {
    const state = await routeSignedIn(page);
    state.noamRejectsAll = true;
    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(documentsButton(page)).toBeDisabled();
    await expect(page.locator('#authOverlay')).not.toBeVisible();
    // The pair auth-service issued is kept (rotated at most once by the refresh-and-retry).
    expect(await storedTokens(page)).not.toBeNull();
    expect(state.refreshes).toBeLessThanOrEqual(1);
});
