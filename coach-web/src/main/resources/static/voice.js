// Browser-only speech for the conversation coaches (Español 谈 today, English later).
// Both halves are the Web Speech API: recognition streams the microphone to the
// browser's own speech service (Google for Chrome/Edge, Apple for Safari; Firefox has
// none, so `supported` is false there) and needs a secure context; synthesis uses the
// OS voices, on-device. The coach server never sees audio, only the text the user sends.
// No dependencies, no network calls of its own, no alert().
(function () {
    const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition;
    const AUTO_SPEAK_KEY = 'coach.voice.autoSpeak';

    // localStorage can throw (private modes, blocked site data), so every access is
    // guarded and an in-memory copy keeps the toggle working for this page's lifetime.
    let autoSpeakMemory = true;
    const prefs = {
        get autoSpeak() {
            try {
                const stored = localStorage.getItem(AUTO_SPEAK_KEY);
                if (stored !== null) return stored === 'true';
            } catch { }
            return autoSpeakMemory;
        },
        set autoSpeak(value) {
            autoSpeakMemory = !!value;
            try { localStorage.setItem(AUTO_SPEAK_KEY, String(autoSpeakMemory)); } catch { }
        },
    };

    const canSpeak = 'speechSynthesis' in window && typeof window.SpeechSynthesisUtterance === 'function';

    // On-device recognition (Chrome's processLocally) is used only when the browser
    // reports the language pack as already installed; nothing is ever downloaded from
    // here. The check is async, so its answer applies from the next utterance on.
    const onDevice = {};
    function probeOnDevice(lang) {
        if (lang in onDevice) return;
        onDevice[lang] = false;
        try {
            if (typeof Recognition.available !== 'function') return;
            Promise.resolve(Recognition.available({ langs: [lang], processLocally: true }))
                .then(status => { onDevice[lang] = status === 'available'; })
                .catch(() => { });
        } catch { }
    }

    function cancel() {
        if (!canSpeak) return;
        try { window.speechSynthesis.cancel(); } catch { }
    }

    // The API has no pause setting: a non-continuous session ends on the first breath,
    // so the session is continuous and this is the pause that closes the mic instead.
    const SILENCE_MS = 6000;

    /**
     * One utterance of push-to-talk. Interim and final transcripts are the whole
     * utterance so far; the caller decides where they go. Listens until stop(),
     * SILENCE_MS without a result (counted from the first audio, never during a
     * permission prompt), or a fatal error; a session the browser closes on
     * its own is restarted with the text so far kept in front. onReady fires once, when
     * the first session's audio actually flows: words spoken before it are never heard.
     * Returns { stop() }.
     */
    function listen({ lang, onReady, onInterim, onFinal, onError, onEnd } = {}) {
        cancel(); // barge-in: talking over the tutor silences it
        probeOnDevice(lang);
        let committed = ''; // the text of sessions the browser already closed
        let latest = '';
        let ready = false;
        let done = false;
        let ended = false;
        let rec;
        let silenceTimer;

        function finish() {
            if (ended) return;
            ended = true;
            done = true;
            clearTimeout(silenceTimer);
            onEnd?.();
        }

        function stop() {
            done = true;
            try { rec.stop(); } catch { finish(); }
        }

        function armSilence() {
            clearTimeout(silenceTimer);
            silenceTimer = setTimeout(stop, SILENCE_MS);
        }

        function start() {
            rec = new Recognition();
            rec.lang = lang;
            rec.interimResults = true;
            rec.continuous = true;
            rec.maxAlternatives = 1;
            if (onDevice[lang] && 'processLocally' in rec) rec.processLocally = true;
            rec.onaudiostart = () => {
                armSilence();
                if (ready) return;
                ready = true;
                onReady?.();
            };
            rec.onresult = event => {
                let text = '';
                let final = false;
                for (let i = 0; i < event.results.length; i++) {
                    text += event.results[i][0].transcript;
                    final = !!event.results[i].isFinal;
                }
                latest = [committed, text.trim()].filter(Boolean).join(' ');
                armSilence();
                if (final) onFinal?.(latest);
                else onInterim?.(latest);
            };
            rec.onerror = event => {
                const error = event.error || 'error';
                if (error !== 'no-speech') done = true;
                onError?.(error);
            };
            rec.onend = () => {
                if (done) return finish();
                committed = latest;
                start();
            };
            try {
                rec.start();
            } catch (e) {
                // Deferred, so the caller never hears of the end before listen() returns.
                done = true;
                queueMicrotask(() => {
                    onError?.(e.name || 'error');
                    finish();
                });
            }
        }

        start();
        return { stop };
    }

    // Markdown would be read out symbol by symbol, and code not at all usefully.
    function sanitize(text) {
        return String(text || '')
            .replace(/```[\s\S]*?```/g, ' ')
            .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
            .replace(/^\s*(?:[-*+]|\d+[.)])\s+/gm, '')
            .replace(/[#*_`]/g, '')
            .replace(/[ \t]+/g, ' ')
            .trim();
    }

    // Chrome silently cuts an utterance off after about 15 s, so a reply is queued
    // sentence by sentence. No lookbehind: Safari < 16.4 can't even parse one.
    function sentences(text) {
        return sanitize(text)
            .replace(/([.?!…])\s+/g, '$1\n')
            .split(/\n+/)
            .map(s => s.replace(/\s+/g, ' ').trim())
            .filter(Boolean);
    }

    function pickVoice(lang) {
        let voices = [];
        try { voices = window.speechSynthesis.getVoices() || []; } catch { }
        const norm = v => (v.lang || '').replace('_', '-').toLowerCase();
        const exact = lang.toLowerCase();
        const base = exact.split('-')[0];
        return voices.find(v => norm(v).startsWith(exact)) || voices.find(v => norm(v).startsWith(base)) || null;
    }

    // A new reply replaces whatever is still being read, so speech never lags the screen.
    function speak(text, lang) {
        if (!canSpeak) return;
        cancel();
        const voice = pickVoice(lang);
        sentences(text).forEach(sentence => {
            const utterance = new SpeechSynthesisUtterance(sentence);
            utterance.lang = lang;
            if (voice) utterance.voice = voice;
            try { window.speechSynthesis.speak(utterance); } catch { }
        });
    }

    window.coachVoice = {
        supported: !!Recognition && !!window.isSecureContext,
        canSpeak,
        listen,
        speak,
        cancel,
        prefs,
    };
})();
