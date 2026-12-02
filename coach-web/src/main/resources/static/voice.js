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

    /**
     * One utterance of push-to-talk. Interim and final transcripts are the whole
     * utterance so far; the caller decides where they go. Returns { stop() }.
     */
    function listen({ lang, onInterim, onFinal, onError, onEnd } = {}) {
        cancel(); // barge-in: talking over the tutor silences it
        const rec = new Recognition();
        rec.lang = lang;
        rec.interimResults = true;
        rec.continuous = false;
        rec.maxAlternatives = 1;
        probeOnDevice(lang);
        if (onDevice[lang] && 'processLocally' in rec) rec.processLocally = true;
        let ended = false;
        rec.onresult = event => {
            let text = '';
            let final = false;
            for (let i = 0; i < event.results.length; i++) {
                text += event.results[i][0].transcript;
                final = !!event.results[i].isFinal;
            }
            text = text.trim();
            if (final) onFinal?.(text);
            else onInterim?.(text);
        };
        rec.onerror = event => onError?.(event.error || 'error');
        rec.onend = () => {
            if (ended) return;
            ended = true;
            onEnd?.();
        };
        try {
            rec.start();
        } catch (e) {
            onError?.(e.name || 'error');
            rec.onend();
        }
        return { stop() { try { rec.stop(); } catch { rec.onend(); } } };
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
    // sentence by sentence.
    function sentences(text) {
        return sanitize(text)
            .split(/\n+|(?<=[.?!…])\s+/)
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

    function speak(text, lang) {
        if (!canSpeak) return;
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
