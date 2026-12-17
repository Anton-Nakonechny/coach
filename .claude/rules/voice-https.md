---
paths:
  - "coach-web/src/main/resources/static/voice.js"
  - "coach-web/src/main/resources/static/*.html"
  - "coach-web/src/main/java/com/coach/noam/**"
---

# Voice and the HTTPS setup

**Voice (`voice.js`)** — `window.coachVoice`, a generic, dependency-free wrapper over the
browser's Web Speech API, used today only by the Español 谈 mode (see
`.claude/rules/espanol-noam.md`). The coach server never receives audio, only the text the
user presses Send on. Speech → text is `SpeechRecognition`/`webkitSpeechRecognition`: Chrome/Edge
stream the mic audio to Google's speech service, Safari uses Apple's (on-device for some
languages), and Firefox has none, so the mic button stays hidden. Text → speech is
`speechSynthesis` with on-device OS voices (`es-ES`). The mic needs a **secure context**
(HTTPS or `localhost`), so on the LAN `http://anakon.local:9999` it's hidden. HTTPS is
`https://anakon.local:9443`, served by Caddy on the server Mac (`brew services start caddy`,
config tracked at `deploy/Caddyfile` (`/opt/homebrew/etc/Caddyfile` is a symlink to it: `ln -sfn "$PWD/deploy/Caddyfile" /opt/homebrew/etc/Caddyfile`, then `brew services restart caddy`): `anakon.local:9443, localhost:9443 { tls <cert> <key>; handle_path /noam/*
{ reverse_proxy localhost:8080 }; reverse_proxy localhost:9999 }`). Spring stays plain HTTP on
9999, so both URLs work side by side — one port can't carry both protocols, hence 9443. The cert
is minted by **mkcert** (`mkcert -cert-file ~/.caddy-certs/anakon.pem -key-file
~/.caddy-certs/anakon-key.pem anakon.local localhost 127.0.0.1 ::1`), the same CA `~/agentic/mumu`
uses, so devices already trusted for mumu need nothing; otherwise install
`"$(mkcert -CAROOT)/rootCA.pem"` once per device. Proxying noam under the same origin avoids
mixed content — and the `/noam` block strips `Origin` when it is the proxy's own (`@selfOrigin header_regexp Origin ^https://(anakon\.local|localhost):9443$` + `request_header @selfOrigin -Origin`), because Chrome adds `Origin` to same-origin POSTs and noam's CORS filter (only the :9999 origins) would 403 file uploads; point the local `coach.noam.base-url` at `https://anakon.local:9443/noam/api/v1`
(the http page can fetch it too). The JVM doesn't trust the mkcert CA, so if `NoamGateway` writes
fail with `PKIX path building failed`, import it (`keytool -importcert -cacerts -alias mkcert
-file "$(mkcert -CAROOT)/rootCA.pem"`). The http and https URLs are different origins: sign-in,
drafts and the outbox (all `localStorage`) are separate per URL. It loads before `script.js`; bump `voice.js?v=N` in both pages on every change.
