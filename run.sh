#!/bin/bash
# Start the Coach web app (REST API + UI). The port is configured in
# coach-web/src/main/resources/application.yml (9999).
#
# The Anthropic API key is loaded by Spring itself, via spring.config.import in
# application.yml (the gitignored .env.key / .env).
set -euo pipefail
cd "$(dirname "$0")"

# Caddy serves https://anakon.local:9443 in front of 9999 (the mic needs a secure
# context; see the voice.js notes in CLAUDE.md). Optional: without it only plain http works.
if command -v caddy >/dev/null; then
    if pgrep -x caddy >/dev/null; then
        echo "Caddy is up (https://anakon.local:9443)"
    else
        echo "Starting Caddy (https://anakon.local:9443) ..."
        brew services start caddy || echo "WARNING: Caddy failed to start; https is unavailable" >&2
    fi
else
    echo "Caddy not installed; https://anakon.local:9443 unavailable (http still works)"
fi

echo "Starting Coach web app ..."
# `spring-boot:run` is a direct CLI goal, so `-am` would also run it on coach-parent /
# coach-core (no main class) and fail before the web app boots. Build the reactor once
# with `-am install`, then run ONLY coach-web without `-am`.
mvn -pl coach-web -am -DskipTests clean install
exec mvn -pl coach-web spring-boot:run
