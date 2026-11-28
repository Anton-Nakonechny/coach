// Google sign-in (device flow) for chat.html, and the optional admin sign-in on
// index.html. Loaded before script.js on both pages and exposes one global,
// window.coachAuth; script.js's apiFetch is its only consumer besides this file.
//
// The browser only ever talks to its own origin: coach-web proxies /api/auth/* to
// the auth-service (auth.client.proxy.enabled). Tokens live in localStorage so every
// tab of this origin shares one session. Plain-http LAN origins are not a secure
// context — no navigator.locks, no crypto.randomUUID — and a private window can make
// localStorage throw, so every access is guarded and an in-memory copy carries the
// session for this tab when storage refuses it.
(function () {
    const TOKENS_KEY = 'coach.auth.tokens';
    const AUTH_URL = '/api/auth';
    const required = window.COACH_AUTH_REQUIRED === true;

    let memoryTokens = null;
    let refreshing = null;      // the one in-flight refresh every concurrent 401 waits on
    let loginAttempt = 0;       // bumped to orphan a superseded poll loop
    let overlay = null;
    let resolveReady;
    const ready = new Promise(resolve => { resolveReady = resolve; });
    const listeners = { signin: [], signout: [] };

    // ── Storage ──────────────────────────────────────────────

    function readTokens() {
        try {
            const raw = localStorage.getItem(TOKENS_KEY);
            if (raw) return JSON.parse(raw);
        } catch {}
        return memoryTokens;
    }

    function writeTokens(tokens) {
        memoryTokens = tokens;
        try { localStorage.setItem(TOKENS_KEY, JSON.stringify(tokens)); } catch (e) {
            console.warn('Could not persist the sign-in; it lasts for this tab only:', e);
        }
    }

    function clear() {
        memoryTokens = null;
        try { localStorage.removeItem(TOKENS_KEY); } catch {}
        renderAuthBar();
    }

    // A pair whose refresh token has lapsed can never be renewed, so it counts as
    // signed out up front instead of costing a doomed 401 + refresh round trip.
    function validTokens() {
        const tokens = readTokens();
        if (!tokens || !tokens.accessToken || !tokens.refreshToken) return null;
        const refreshExpiry = Date.parse(tokens.refreshExpiresAt);
        if (refreshExpiry && refreshExpiry <= Date.now()) return null;
        return tokens;
    }

    function getAccessToken() {
        const tokens = validTokens();
        return tokens ? tokens.accessToken : null;
    }

    function user() {
        const tokens = validTokens();
        return tokens ? tokens.user || null : null;
    }

    // ── Refresh ──────────────────────────────────────────────

    /**
     * Swap the pair after `failedToken` drew a 401, resolving to the access token to
     * retry with — or null when the session is over (tokens cleared, login shown on a
     * page that requires it). Rejects, leaving the tokens alone, when the auth
     * service can't be reached: an outage is not a logout.
     *
     * Every refresh token works exactly once, and reusing a rotated one revokes the
     * whole session in every tab. So concurrent 401s in this page share one call, and
     * before making it the stored pair is re-read: if it no longer holds the token
     * that failed, another tab has already rotated it and its result is used instead.
     */
    function refreshOnce(failedToken) {
        if (refreshing) return refreshing;
        refreshing = doRefresh(failedToken).finally(() => { refreshing = null; });
        return refreshing;
    }

    async function doRefresh(failedToken) {
        const stored = validTokens();
        if (!stored) { signedOut(); return null; }
        if (stored.accessToken !== failedToken) return stored.accessToken;
        const response = await fetch(`${AUTH_URL}/refresh`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ refreshToken: stored.refreshToken }),
        });
        if (response.status === 401) {
            clear();
            signedOut();
            return null;
        }
        const data = await response.json().catch(() => ({}));
        if (!response.ok) throw new Error(data.message || 'Sign-in service unavailable, try again');
        writeTokens(data);
        renderAuthBar();
        return data.accessToken;
    }

    // ── Session events ───────────────────────────────────────

    function on(event, fn) { listeners[event].push(fn); }

    function emit(event) {
        listeners[event].forEach(fn => {
            try { fn(); } catch (e) { console.error(e); }
        });
    }

    function signedIn() {
        hideLogin();
        renderAuthBar();
        resolveReady();
        emit('signin');
    }

    function signedOut() {
        renderAuthBar();
        if (required) showLogin();
    }

    async function logout() {
        const token = getAccessToken();
        // Signed out locally whatever the server says: a dead network or a
        // half-revoked session must never leave the user stuck signed in.
        if (token) {
            try {
                await fetch(`${AUTH_URL}/logout`, { method: 'POST', headers: { Authorization: `Bearer ${token}` } });
            } catch (e) {
                console.warn('Logout call failed; signing out locally anyway:', e);
            }
        }
        clear();
        emit('signout');
        signedOut();
    }

    // Another tab signed in, rotated the pair, or logged out.
    window.addEventListener('storage', e => {
        if (e.key !== TOKENS_KEY && e.key !== null) return;
        try { memoryTokens = e.newValue ? JSON.parse(e.newValue) : null; } catch { memoryTokens = null; }
        if (getAccessToken() && overlay && !overlay.hidden) signedIn();
        else if (!getAccessToken()) signedOut();
        else renderAuthBar();
    });

    // ── Login screen ─────────────────────────────────────────

    function el(tag, props = {}, children = []) {
        const node = document.createElement(tag);
        Object.assign(node, props);
        children.forEach(c => node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c));
        return node;
    }

    // Idempotent: any API call made while signed out lands here (the outbox retries
    // on every visibilitychange, and opening the verification link in another tab
    // fires one), and must not throw away a code the user is halfway through entering.
    function showLogin() {
        if (overlay && !overlay.hidden) return;
        if (!overlay) {
            // chat.html's is an opaque gate over the whole app; index.html's a dismissible modal.
            overlay = el('div', { id: 'authOverlay', className: required ? 'auth-overlay auth-gate' : 'auth-overlay' });
            overlay.setAttribute('role', 'dialog');
            overlay.setAttribute('aria-modal', 'true');
            overlay.setAttribute('aria-labelledby', 'authTitle');
            document.body.appendChild(overlay);
        }
        overlay.hidden = false;
        if (required) checkThenRenderStart();
        else renderStart();
    }

    // auth-service down means nobody can sign in, so the open admin page is the only way
    // in. The proxy answers 503 for an unreachable service; a live one rejects a token-less
    // /me with 401, which makes it a side-effect-free healthcheck. The gate stays blank
    // meanwhile so the login card never flashes before a redirect, and any other failure
    // (coach-web itself unreachable) falls through to the card, where the admin page
    // would not load either.
    async function checkThenRenderStart() {
        const attempt = loginAttempt;
        overlay.replaceChildren();
        let down = false;
        try {
            down = (await fetch(`${AUTH_URL}/me`)).status === 503;
        } catch {}
        if (attempt !== loginAttempt) return;
        if (down) goToLegacyAdmin();
        else renderStart();
    }

    // replace, not assign: Back must not return to a login page that can only fail.
    function goToLegacyAdmin() {
        location.replace('index.html');
    }

    function hideLogin() {
        loginAttempt++;
        if (overlay) overlay.hidden = true;
    }

    function card(...children) {
        const header = el('div', { className: 'auth-card-header' }, [
            el('h2', { id: 'authTitle', textContent: required ? 'Sign in to Coach' : 'Admin sign-in' }),
        ]);
        // chat.html has nothing to show without a session; index.html works without one.
        if (!required) {
            const close = el('button', { className: 'icon-button auth-close', textContent: '×', type: 'button' });
            close.setAttribute('aria-label', 'Close');
            close.addEventListener('click', hideLogin);
            header.appendChild(close);
        }
        overlay.replaceChildren(el('div', { className: 'auth-card' }, [header, ...children]));
    }

    function primaryButton(label, onClick) {
        const btn = el('button', { className: 'auth-primary', textContent: label, type: 'button' });
        btn.addEventListener('click', onClick);
        return btn;
    }

    function renderStart(note = '') {
        card(
            el('p', { className: 'auth-text', textContent: 'Use your Google account. You will approve a short code on any device.' }),
            ...(note ? [el('p', { className: 'auth-error', textContent: note })] : []),
            primaryButton('Sign in with Google', startDeviceLogin),
        );
    }

    function renderExpired() {
        card(
            el('p', { className: 'auth-error', textContent: 'Code expired, try again.' }),
            primaryButton('Start over', startDeviceLogin),
        );
    }

    function renderCode(start, status) {
        const code = el('div', { className: 'auth-code-row' }, [
            el('span', { id: 'authUserCode', className: 'auth-code', textContent: start.userCode }),
        ]);
        // The same copy button the chat bubbles use, insecure-origin fallback and all —
        // this page is usually opened over plain http from a phone.
        if (typeof buildCopyButton === 'function') code.appendChild(buildCopyButton(start.userCode, 'Copy code'));
        const link = el('a', {
            id: 'authVerificationLink', href: start.verificationUrl,
            target: '_blank', rel: 'noopener noreferrer', textContent: start.verificationUrl,
        });
        card(
            el('p', { className: 'auth-text' }, ['Open ', link, ' on any device and enter this code:']),
            code,
            status,
        );
    }

    // ── Device flow ──────────────────────────────────────────

    async function postJson(path, body) {
        const response = await fetch(`${AUTH_URL}${path}`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body || {}),
        });
        const data = await response.json().catch(() => ({}));
        return { response, data };
    }

    async function startDeviceLogin() {
        const attempt = ++loginAttempt;
        let start;
        try {
            const { response, data } = await postJson('/device/start');
            if (!response.ok) throw new Error(data.message || 'Could not start sign-in');
            start = data;
        } catch (e) {
            if (attempt === loginAttempt) renderStart(e.message === 'Failed to fetch'
                ? "Couldn't reach the server — try again." : e.message);
            return;
        }
        if (attempt !== loginAttempt) return;
        const status = el('p', { className: 'auth-status', textContent: 'Waiting for approval…' });
        renderCode(start, status);
        pollDeviceLogin(attempt, start, status);
    }

    async function pollDeviceLogin(attempt, start, status) {
        const expiresAt = Date.parse(start.expiresAt);
        let interval = start.interval;
        while (attempt === loginAttempt) {
            await new Promise(resolve => setTimeout(resolve, interval * 1000));
            if (attempt !== loginAttempt) return;
            if (expiresAt && Date.now() >= expiresAt) { renderExpired(); return; }
            let result;
            try {
                result = await postJson('/device/poll', { loginId: start.loginId });
            } catch {
                status.textContent = "Couldn't reach the server — still trying…";
                continue;
            }
            if (attempt !== loginAttempt) return;
            const { response, data } = result;
            if (response.status === 200) {
                writeTokens(data);
                signedIn();
                return;
            }
            if (response.status === 202) {
                // slow_down hands back a longer interval, and it has to be honoured.
                if (data.interval) interval = data.interval;
                status.textContent = 'Waiting for approval…';
                continue;
            }
            if (response.status === 410) { renderExpired(); return; }
            if (response.status === 401) { renderStart(data.message || 'This Google account cannot sign in.'); return; }
            // Google or the auth service hiccuped; the code is still good until it expires.
            status.textContent = `${data.message || 'Sign-in service unavailable'} — still trying…`;
        }
    }

    // ── Signed-in bar ────────────────────────────────────────

    // A sidebar row rather than the header: the header only exists on phones.
    function renderAuthBar() {
        const bar = document.getElementById('authBar');
        if (!bar) return;
        if (getAccessToken()) {
            const logoutBtn = el('button', { id: 'logoutButton', className: 'auth-link', textContent: 'Logout', type: 'button' });
            logoutBtn.addEventListener('click', logout);
            const who = user();
            bar.replaceChildren(
                el('span', { id: 'authEmail', className: 'auth-email', textContent: who ? who.email : 'Signed in' }),
                logoutBtn,
            );
        } else if (required) {
            bar.replaceChildren();
        } else {
            const signIn = el('button', { className: 'auth-link', textContent: 'Admin sign-in', type: 'button' });
            signIn.addEventListener('click', showLogin);
            bar.replaceChildren(signIn);
        }
        bar.hidden = !bar.childElementCount;
    }

    // ── Authenticated fetch ──────────────────────────────────

    function withBearer(init, token) {
        return { ...init, headers: { ...init.headers, Authorization: `Bearer ${token}` } };
    }

    /**
     * fetch(url, init) plus the session, on any URL. A 401 means the token was turned
     * away before the route ran, so the pair is refreshed once (shared with every other
     * request that failed at that moment) and the request retried exactly once. With no
     * usable session, or one that cannot be renewed, resolves to null for the caller to
     * decide (apiFetch throws SignInRequiredError; noam.js falls back to disabled).
     * `required` pages additionally show the login screen. The caller's final 401
     * response is returned when the page needs no session.
     *
     * Only /refresh decides that a session is over. A retry that still draws a 401 went
     * out with a pair auth-service has just issued, so the rejection is the target's own
     * (noam disagreeing about the token, say): it comes back as a plain 401 response and
     * the session stays.
     */
    async function authFetch(url, init = {}) {
        const token = getAccessToken();
        if (!token) {
            if (required) showLogin();
            return null;
        }
        const response = await fetch(url, withBearer(init, token));
        if (response.status !== 401) return response;
        const fresh = await refreshOnce(token);
        if (fresh) return fetch(url, withBearer(init, fresh));
        return required ? null : response;
    }

    window.coachAuth = {
        required,
        getAccessToken,
        refreshOnce,
        fetch: authFetch,
        clear,
        showLogin,
        logout,
        user,
        on,
        // Resolves once there is a session — at once on a page that needs none.
        ready: () => ready,
    };

    renderAuthBar();
    if (!required || getAccessToken()) resolveReady();
    else showLogin();
})();
