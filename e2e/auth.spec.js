const { test, expect } = require('@playwright/test');
const { MODELS_RESPONSE } = require('./fixtures');

// Sign-in for chat.html (login-gated) and the admin view in index.html (open).
//
// The webServer is the real coach-web, booted with the developer's application.yml,
// whose auth.client.base-url points at an auth-service that isn't running here. Any
// request reaching it WITH a Bearer header goes through the real filter and comes
// back 503 — so every call these tests make with a token is stubbed, and a guard
// route records any Authorization header that would have leaked through anyway.

const TOKENS_KEY = 'coach.auth.tokens';
const USER = { id: '11111111-1111-1111-1111-111111111111', email: 'ana@example.com' };

function tokenPair(n, user = USER) {
    const later = ms => new Date(Date.now() + ms).toISOString();
    return {
        accessToken: `access-${n}`,
        accessExpiresAt: later(60 * 60 * 1000),
        refreshToken: `refresh-${n}`,
        refreshExpiresAt: later(7 * 24 * 60 * 60 * 1000),
        user,
    };
}

const json = (route, body, status = 200) =>
    route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });

const bearerOf = request => request.headers()['authorization'] || null;

/**
 * Stubs for everything a signed-in chat.html (or index.html) touches. `state.valid`
 * is the set of access tokens the fake server accepts; anything else carrying a
 * Bearer header gets the filter's 401. `state.calls` records [path, bearer] pairs.
 */
async function stubBackend(page, overrides = {}) {
    const state = {
        valid: new Set(['access-1']),
        calls: [],
        leaks: [],
        refreshCalls: [],
        logoutCalls: [],
        refreshResponse: () => ({ status: 200, body: tokenPair(2) }),
        refreshDelayMs: 0,
        authUp: true,
        conversations: [],
        chat: null,
        posts: [],
        ...overrides,
    };
    // Registered first, so it runs last: only requests no stub below claims.
    await page.route('**/api/**', route => {
        const bearer = bearerOf(route.request());
        if (!bearer) return route.continue();
        state.leaks.push(new URL(route.request().url()).pathname);
        return json(route, { message: 'unstubbed bearer request' }, 599);
    });
    const guarded = handler => route => {
        const request = route.request();
        const bearer = bearerOf(request);
        state.calls.push([new URL(request.url()).pathname, bearer]);
        if (bearer && !state.valid.has(bearer.replace(/^Bearer /, '')))
            return json(route, { message: 'Session expired' }, 401);
        return handler(route, request);
    };
    await page.route('**/api/models', guarded(route => json(route, MODELS_RESPONSE)));
    await page.route('**/api/conversations', guarded(route => json(route, state.conversations)));
    await page.route('**/api/conversations/*', guarded(route => json(route, [
        { role: 'user', content: 'pregunta vieja' },
        { role: 'assistant', content: 'respuesta vieja' },
    ])));
    await page.route('**/api/chat', guarded((route, request) => {
        const body = JSON.parse(request.postData());
        state.posts.push({ body, bearer: bearerOf(request) });
        if (state.chat) return state.chat(route, body);
        return json(route, { conversationId: body.conversationId || 'conv-1', answer: `respuesta a ${body.message}` });
    }));
    // The pre-login healthcheck: a live auth-service rejects a token-less /me with 401.
    // A signed-in chat.html probes noam (GET {baseUrl}/me with the Bearer) once the session
    // exists; the developer's real config would send that token to a real host. No config
    // keeps 文 disabled and every call local.
    await page.route('**/api/noam/config', route => json(route, { message: 'noam unavailable' }, 503));
    await page.route('**/api/auth/me', route => state.authUp
        ? json(route, { message: 'Session expired' }, 401)
        : json(route, { message: 'Sign-in service unavailable, try again' }, 503));
    await page.route('**/api/auth/refresh', async (route, request) => {
        state.refreshCalls.push(JSON.parse(request.postData()));
        if (state.refreshDelayMs) await new Promise(r => setTimeout(r, state.refreshDelayMs));
        const { status, body } = state.refreshResponse();
        if (status === 200) state.valid.add(body.accessToken);
        return json(route, body, status);
    });
    await page.route('**/api/auth/logout', route => {
        state.logoutCalls.push(bearerOf(route.request()));
        return route.fulfill({ status: 204 });
    });
    return state;
}

/** Device-flow stubs: `polls` is the scripted list of poll answers, the last one repeating. */
async function stubDeviceFlow(page, state, { polls, expiresInMs = 10 * 60 * 1000, interval = 0.1 }) {
    state.starts = 0;
    state.polls = 0;
    await page.route('**/api/auth/device/start', route => {
        state.starts++;
        return json(route, {
            loginId: `login-${state.starts}`,
            userCode: 'WDJB-MJHT',
            verificationUrl: 'https://www.google.com/device',
            expiresAt: new Date(Date.now() + expiresInMs).toISOString(),
            interval,
        });
    });
    await page.route('**/api/auth/device/poll', route => {
        const answer = polls[Math.min(state.polls, polls.length - 1)];
        state.polls++;
        if (answer.status === 200) state.valid.add(answer.body.accessToken);
        return json(route, answer.body, answer.status);
    });
}

const PENDING = { status: 202, body: { status: 'pending', interval: 0.1 } };
const SUCCESS = { status: 200, body: tokenPair(1) };

/** Store a pair before the page's own scripts run, once — a later reload keeps what the page left. */
async function seedTokens(page, pair = tokenPair(1)) {
    await page.addInitScript(([key, value]) => {
        if (sessionStorage.getItem('seeded')) return;
        sessionStorage.setItem('seeded', '1');
        localStorage.setItem(key, value);
    }, [TOKENS_KEY, JSON.stringify(pair)]);
}

const storedTokens = page => page.evaluate(key => {
    try { return JSON.parse(localStorage.getItem(key)); } catch { return 'unreadable'; }
}, TOKENS_KEY);

async function send(page, text) {
    await page.fill('#chatInput', text);
    await page.press('#chatInput', 'Enter');
}

// ── chat.html ────────────────────────────────────────────────────

test('chat.html without tokens shows the login screen and calls no chat API', async ({ page }) => {
    const state = await stubBackend(page);
    const apiCalls = [];
    // Same-origin only: noam.js's browser-direct probe of the noam host is not a
    // coach API, and /api/noam/config needs no session in this phase. The token-less
    // /api/auth/me is the login gate's own healthcheck, not a data call.
    page.on('request', r => {
        const url = new URL(r.url());
        if (url.port !== String(process.env.TEST_PORT || 9999)) return;
        if (url.pathname.startsWith('/api/') && !url.pathname.startsWith('/api/noam/') && url.pathname !== '/api/auth/me') apiCalls.push(url.pathname);
    });

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');

    await expect(page.locator('#authOverlay')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Sign in with Google' })).toBeVisible();
    expect(apiCalls).toEqual([]);
    expect(state.leaks).toEqual([]);
});

test('the device code screen polls until approval, then opens the chat', async ({ page }) => {
    const state = await stubBackend(page);
    await stubDeviceFlow(page, state, { polls: [PENDING, PENDING, SUCCESS] });

    await page.goto('/chat.html');
    await page.getByRole('button', { name: 'Sign in with Google' }).click();

    await expect(page.locator('#authUserCode')).toHaveText('WDJB-MJHT');
    const link = page.locator('#authVerificationLink');
    await expect(link).toHaveAttribute('href', 'https://www.google.com/device');
    await expect(link).toHaveAttribute('target', '_blank');
    await expect(page.locator('#authOverlay .copy-button')).toBeVisible();

    await expect(page.locator('#authOverlay')).toBeHidden();
    expect(state.polls).toBe(3);
    await expect(page.locator('.message.assistant').first()).toContainText('New chat');
    await expect(page.locator('#authEmail')).toHaveText(USER.email);
    expect((await storedTokens(page)).accessToken).toBe('access-1');
    // The chat booted only now, and with the token it was just handed.
    await expect.poll(() => state.calls.find(([path]) => path === '/api/conversations')?.[1])
        .toBe('Bearer access-1');
    expect(state.leaks).toEqual([]);
});

test('a slow_down answer stretches the poll interval', async ({ page }) => {
    const state = await stubBackend(page);
    await stubDeviceFlow(page, state, {
        polls: [{ status: 202, body: { status: 'slow_down', interval: 1.5 } }, SUCCESS],
    });

    await page.goto('/chat.html');
    await page.getByRole('button', { name: 'Sign in with Google' }).click();
    await expect.poll(() => state.polls).toBe(1);
    await page.waitForTimeout(700);
    // Still on the stretched interval, not the 0.1 s it started with.
    expect(state.polls).toBe(1);
    await expect(page.locator('#authOverlay')).toBeHidden({ timeout: 5000 });
});

test('/api/chat carries the access token', async ({ page }) => {
    const state = await stubBackend(page);
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    await expect(page.locator('#authOverlay')).toBeHidden();
    await send(page, 'hola');

    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a hola');
    expect(state.posts[0].bearer).toBe('Bearer access-1');
    expect(state.leaks).toEqual([]);
});

test('a 401 refreshes once and retries with the new token', async ({ page }) => {
    const state = await stubBackend(page);
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    state.valid.delete('access-1');   // the access token expires mid-session
    await send(page, 'hola');

    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a hola');
    expect(state.refreshCalls).toEqual([{ refreshToken: 'refresh-1' }]);
    const chatCalls = state.calls.filter(([path]) => path === '/api/chat').map(([, bearer]) => bearer);
    expect(chatCalls).toEqual(['Bearer access-1', 'Bearer access-2']);
    // Only the retry got past the filter, and it is the one turn that was sent.
    expect(state.posts).toHaveLength(1);
    expect((await storedTokens(page)).refreshToken).toBe('refresh-2');
});

test('two concurrent 401s share one refresh', async ({ page }) => {
    const state = await stubBackend(page, { refreshDelayMs: 300 });
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    state.valid.delete('access-1');
    state.calls.length = 0;

    const statuses = await page.evaluate(() =>
        Promise.all([apiFetch('/conversations'), apiFetch('/models')]).then(rs => rs.map(r => r.status)));

    expect(statuses).toEqual([200, 200]);
    expect(state.refreshCalls).toHaveLength(1);
    const retried = state.calls.filter(([, bearer]) => bearer === 'Bearer access-2').map(([path]) => path).sort();
    expect(retried).toEqual(['/api/conversations', '/api/models']);
});

test('a token another tab already refreshed is reused instead of refreshing again', async ({ page }) => {
    const state = await stubBackend(page);
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    // Another tab rotated the pair: what is stored no longer matches what just failed.
    await page.evaluate(([key, value]) => localStorage.setItem(key, value), [TOKENS_KEY, JSON.stringify(tokenPair(2))]);

    const token = await page.evaluate(() => coachAuth.refreshOnce('access-1'));

    expect(token).toBe('access-2');
    expect(state.refreshCalls).toHaveLength(0);
});

test('a failed refresh clears the tokens and shows the login screen', async ({ page }) => {
    const state = await stubBackend(page, {
        refreshResponse: () => ({ status: 401, body: { message: 'Session expired' } }),
    });
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    state.valid.delete('access-1');
    await send(page, 'hola');

    await expect(page.locator('#authOverlay')).toBeVisible();
    expect(await storedTokens(page)).toBeNull();
    expect(state.refreshCalls).toHaveLength(1);
    // The unsent text is not lost behind the login screen.
    await expect(page.locator('#chatInput')).toHaveValue('hola');
});

test('a replay that hits a failed refresh stays queued and goes out after sign-in', async ({ page }) => {
    const state = await stubBackend(page, {
        refreshResponse: () => ({ status: 401, body: { message: 'Session expired' } }),
    });
    await seedTokens(page);
    await stubDeviceFlow(page, state, { polls: [{ status: 200, body: tokenPair(3) }] });

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    state.chat = route => route.abort('failed');      // offline: the turn is queued
    await send(page, 'hola');
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    state.chat = null;
    state.valid.delete('access-1');                   // back online, but the session died
    await page.evaluate(() => window.flushOutbox());

    await expect(page.locator('#authOverlay')).toBeVisible();
    const outbox = () => page.evaluate(() => JSON.parse(localStorage.getItem('coach.chat.outbox') || '[]').length);
    expect(await outbox()).toBe(1);
    await expect(page.locator('.message.user.pending')).toHaveCount(1);

    await page.getByRole('button', { name: 'Sign in with Google' }).click();
    await expect(page.locator('#authOverlay')).toBeHidden();

    await expect(page.locator('.message.user.pending')).toHaveCount(0);
    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a hola');
    expect(state.posts.at(-1).bearer).toBe('Bearer access-3');
    expect(await outbox()).toBe(0);
});

test('continuing a conversation this account does not own starts a new chat', async ({ page }) => {
    const state = await stubBackend(page, {
        conversations: [{ conversationId: 'not-mine', preview: 'pregunta vieja', coachType: null }],
        chat: (route, body) => body.conversationId === 'not-mine'
            ? json(route, { message: 'Conversation not found' }, 404)
            : json(route, { conversationId: 'conv-new', answer: `respuesta a ${body.message}` }),
    });
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    await page.click('.conversation-item[data-id="not-mine"]');
    await expect(page.locator('.message.assistant').first()).toContainText('respuesta vieja');
    await send(page, 'hola');

    await expect(page.locator('#chatInput')).toHaveValue('hola');
    await expect(page.locator('.message', { hasText: 'respuesta vieja' })).toHaveCount(0);
    await page.press('#chatInput', 'Enter');

    await expect(page.locator('.message.assistant').last()).toContainText('respuesta a hola');
    expect(state.posts.at(-1).body.conversationId).toBeNull();
});

test('logout calls the logout endpoint, clears storage and shows the login screen', async ({ page }) => {
    const state = await stubBackend(page);
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    await page.click('#logoutButton');

    await expect(page.locator('#authOverlay')).toBeVisible();
    expect(state.logoutCalls).toEqual(['Bearer access-1']);
    expect(await storedTokens(page)).toBeNull();
});

test('logout still signs out when the logout call fails', async ({ page }) => {
    await stubBackend(page);
    await page.route('**/api/auth/logout', route => route.abort('failed'));
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    await page.click('#logoutButton');

    await expect(page.locator('#authOverlay')).toBeVisible();
    expect(await storedTokens(page)).toBeNull();
});

test('a denied or expired code offers to start over', async ({ page }) => {
    const state = await stubBackend(page);
    await stubDeviceFlow(page, state, { polls: [{ status: 410, body: { message: 'expired' } }] });

    await page.goto('/chat.html');
    await page.getByRole('button', { name: 'Sign in with Google' }).click();

    await expect(page.locator('#authOverlay')).toContainText('Code expired, try again');
    await page.getByRole('button', { name: 'Start over' }).click();
    await expect.poll(() => state.starts).toBe(2);
});

test('an unavailable sign-in service sends chat.html to the legacy admin page before any modal', async ({ page }) => {
    await stubBackend(page, { authUp: false });

    await page.goto('/chat.html');

    await expect(page).toHaveURL(/\/(index\.html)?$/);
    await expect(page.locator('#authOverlay .auth-card')).toHaveCount(0);
});

test('a refresh that finds the sign-in service down keeps the user on chat.html', async ({ page }) => {
    const state = await stubBackend(page, {
        refreshResponse: () => ({ status: 503, body: { message: 'Sign-in service unavailable, try again' } }),
    });
    await seedTokens(page);

    await page.goto('/chat.html');
    await page.waitForLoadState('networkidle');
    state.valid.delete('access-1');
    await send(page, 'hola');

    await expect.poll(() => state.refreshCalls.length).toBe(1);
    await page.waitForLoadState('networkidle');
    // An outage is not a logout, and not a reason to leave: the signed-in page, its
    // outbox and the pair all stay for when the service returns.
    await expect(page).toHaveURL(/\/chat\.html$/);
    await expect(page.locator('#authOverlay')).not.toBeVisible();
    expect((await storedTokens(page)).refreshToken).toBe('refresh-1');
});

test('polling stops once the code itself has expired', async ({ page }) => {
    const state = await stubBackend(page);
    await stubDeviceFlow(page, state, { polls: [PENDING], expiresInMs: 600 });

    await page.goto('/chat.html');
    await page.getByRole('button', { name: 'Sign in with Google' }).click();

    await expect(page.locator('#authOverlay')).toContainText('Code expired, try again');
    const settled = state.polls;
    await page.waitForTimeout(500);
    expect(state.polls).toBe(settled);
});

// ── index.html (admin panel) ─────────────────────────────────────

const ANA_CHAT = {
    ownerId: USER.id, ownerEmail: USER.email, conversationId: 'c-ana',
    preview: 'hola de ana', coachType: null, updatedAt: '2026-11-03T10:00:00Z',
};
const LEGACY_IN_ALL = {
    ownerId: null, ownerEmail: null, conversationId: 'c-legacy',
    preview: 'legacy chat', coachType: null, updatedAt: '2026-11-02T10:00:00Z',
};

/** Admin + legacy stubs for index.html, recording the Authorization header of each call. */
async function stubAdmin(page, { locked = false } = {}) {
    const state = { calls: [] };
    const record = handler => route => {
        const request = route.request();
        const url = new URL(request.url());
        state.calls.push({ path: url.pathname + url.search, bearer: bearerOf(request) });
        return handler(route, request, url);
    };
    const admin = handler => record((route, request, url) => {
        if (locked && !bearerOf(request)) return json(route, { message: 'Sign in as an admin to use this page' }, 401);
        return handler(route, request, url);
    });
    await page.route('**/api/models', record(route => json(route, MODELS_RESPONSE)));
    await page.route('**/api/conversations', record(route =>
        json(route, [{ conversationId: 'c-legacy', preview: 'legacy chat', coachType: null }])));
    await page.route('**/api/conversations/c-legacy', record(route => json(route, [
        { role: 'user', content: 'legacy question' },
        { role: 'assistant', content: 'legacy answer' },
    ])));
    await page.route('**/api/chat', record((route, request) => {
        const body = JSON.parse(request.postData());
        return json(route, { conversationId: body.conversationId || 'c-new', answer: 'ok' });
    }));
    await page.route('**/api/admin/users', admin(route => json(route, [
        { userId: USER.id, email: USER.email, lastSeenAt: '2026-11-03T10:00:00Z', conversationCount: 1 },
    ])));
    await page.route('**/api/admin/conversations**', admin((route, request, url) =>
        json(route, url.searchParams.get('userId') ? [ANA_CHAT] : [ANA_CHAT, LEGACY_IN_ALL])));
    await page.route(`**/api/admin/users/${USER.id}/conversations/c-ana`, admin(route => json(route, [
        { role: 'user', content: 'pregunta de ana' },
        { role: 'assistant', content: 'respuesta para ana' },
    ])));
    return state;
}

test('index.html stays open: no login screen, legacy chats listed by default', async ({ page }) => {
    await stubAdmin(page);
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await expect(page.locator('#authOverlay')).toHaveCount(0);
    await expect(page.locator('#ownerFilter')).toHaveValue('legacy');
    await expect(page.locator('.conversation-item')).toHaveText(['legacy chat']);
});

test('the admin filter lists a user\'s chats and opens one read-only', async ({ page }) => {
    const state = await stubAdmin(page);
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await page.selectOption('#ownerFilter', USER.id);
    await expect(page.locator('.conversation-item')).toHaveText(['hola de ana']);
    expect(state.calls.map(c => c.path)).toContain(`/api/admin/conversations?userId=${USER.id}`);

    await page.click('.conversation-item[data-id="c-ana"]');
    await expect(page.locator('.message.assistant').last()).toContainText('respuesta para ana');
    await expect(page.locator('#readOnlyBanner')).toHaveText(`Read-only: ${USER.email}`);
    await expect(page.locator('#chatInput')).toBeHidden();
    await expect(page.locator('#sendButton')).toBeHidden();
    await expect(page.locator('#attachButton')).toBeHidden();
    await expect(page.locator('.mode-btn').first()).toBeDisabled();

    // Back to a legacy chat: writable again, through the old anonymous route.
    await page.selectOption('#ownerFilter', 'legacy');
    await page.click('.conversation-item[data-id="c-legacy"]');
    await expect(page.locator('.message.assistant').last()).toContainText('legacy answer');
    await expect(page.locator('#readOnlyBanner')).toBeHidden();
    await expect(page.locator('#chatInput')).toBeVisible();
});

test('an admin opening a user\'s summarized 谈 chat sees its summary from the admin route', async ({ page }) => {
    const state = await stubAdmin(page);
    const talk = { ...ANA_CHAT, coachType: 'spanish-conversation', summarized: true };
    await page.route('**/api/admin/conversations**', route => json(route, [talk]));
    await page.route(`**/api/admin/users/${USER.id}/conversations/c-ana/summary`, route => {
        state.calls.push({ path: new URL(route.request().url()).pathname });
        return json(route, { items: [{ original: 'yo sabo', phrase: 'yo sé' }], model: 'sonnet-5-5', ts: '2026-12-03T10:00:00Z' });
    });
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await page.selectOption('#ownerFilter', USER.id);
    await page.click('.conversation-item[data-id="c-ana"]');

    await expect(page.locator('.summary-card')).toContainText('yo sé');
    expect(state.calls.map(c => c.path)).not.toContain('/api/conversations/c-ana/summary');
    await expect(page.locator('#readOnlyBanner')).toHaveText(`Read-only: ${USER.email}`);
});

test('the All filter shows every owner\'s email', async ({ page }) => {
    await stubAdmin(page);
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await page.selectOption('#ownerFilter', 'all');
    await expect(page.locator('.conversation-item')).toHaveCount(2);
    await expect(page.locator('.conversation-row', { hasText: 'hola de ana' }).locator('.conversation-owner'))
        .toHaveText(USER.email);
    // A legacy chat inside "All" opens through the old route, writable.
    await page.click('.conversation-item[data-id="c-legacy"]');
    await expect(page.locator('.message.assistant').last()).toContainText('legacy answer');
    await expect(page.locator('#chatInput')).toBeVisible();
});

test('after admin sign-in the token goes only to /api/admin, never to legacy routes', async ({ page }) => {
    const state = await stubAdmin(page, { locked: true });
    await seedTokens(page);
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await expect(page.locator('#authEmail')).toHaveText(USER.email);
    await page.selectOption('#ownerFilter', USER.id);
    await expect(page.locator('.conversation-item')).toHaveText(['hola de ana']);
    await page.selectOption('#ownerFilter', 'legacy');
    await page.click('.conversation-item[data-id="c-legacy"]');
    await expect(page.locator('.message.assistant').last()).toContainText('legacy answer');
    await send(page, 'legacy follow-up');
    await expect(page.locator('.message.assistant').last()).toContainText('ok');

    const adminCalls = state.calls.filter(c => c.path.startsWith('/api/admin/'));
    const otherCalls = state.calls.filter(c => !c.path.startsWith('/api/admin/'));
    expect(adminCalls.length).toBeGreaterThan(0);
    expect(adminCalls.every(c => c.bearer === 'Bearer access-1')).toBe(true);
    expect(otherCalls.map(c => c.path)).toEqual(expect.arrayContaining(
        ['/api/conversations', '/api/conversations/c-legacy', '/api/chat']));
    expect(otherCalls.filter(c => c.bearer)).toEqual([]);
});

test('a locked admin API hides the filter and asks for admin sign-in', async ({ page }) => {
    await stubAdmin(page, { locked: true });
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await expect(page.locator('#ownerFilter')).toBeHidden();
    await expect(page.locator('#ownerFilterNote')).toHaveText('Admin sign-in required');
    await expect(page.getByRole('button', { name: 'Admin sign-in' })).toBeVisible();
    // Legacy chats still work anonymously.
    await expect(page.locator('.conversation-item')).toHaveText(['legacy chat']);
});
