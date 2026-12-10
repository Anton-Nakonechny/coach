---
paths:
  - "coach-mcp/**"
---

# coach-mcp (MCP server)

- **`mcp/McpServerConfig` + `mcp/ClaudeQuizPrompt` + `mcp/CoachTopicsPrompt`** (the whole `coach-mcp` app) —
  a standalone MCP server (Streamable HTTP, MCP Java SDK `mcp-core` +
  `mcp-json-jackson2`) at `POST /mcp` on **port 9998**, its own
  `CoachMcpApplication` + minimal `application.yml`. The transport is a plain
  servlet registered at the exact mapping. The sync server is built with
  `immediateExecution(true)` — handlers run on the servlet thread, never offloaded to
  `boundedElastic`; offloaded, an instant JSON-RPC error reply sometimes raced Tomcat's async
  setup and the client read an empty response ("Unexpected end of file from server"). Don't remove
  it. Exposes two MCP prompts — prompts only
  by design: no MCP tools, and no MCP resources so the gitignored exam PDF and doc
  snapshots stay unreachable:
  - `claude-architect-quiz(topic)` (topic argument completable from `claudeTopics()`):
    `prompts/get` returns the same `CLAUDE_PERSONA` + topic file + official-docs text
    `CoachService.systemPrompt()` builds for the web chat, followed by the same
    random-bullet opening instruction, as a single user-role message — the MCP host
    (e.g. Claude Code after
    `claude mcp add --transport http coach http://localhost:9998/mcp`) owns the
    conversation and the LLM call. This app depends only on `coach-core`: the
    Anthropic SDK and persistence aren't on its classpath at all, and `coach-web` no
    longer serves `/mcp`. The topic value is quote-stripped and resolved by unique
    case-insensitive fragment (Claude Code splits slash-command args on whitespace
    and passes only the first token); unknown/missing/ambiguous topic → JSON-RPC `-32602`.
  - `topics` (no arguments — appears as `/coach:topics`): lists the sorted Claude
    Architect blueprint stems via `CoachService.claudeTopics()` as a single user-role
    message, so users can discover available topics without starting a quiz.
  `McpApiTest` (in `coach-mcp`) covers both prompts black-box (initialize handshake
  mints an `mcp-session-id` header; later JSON-RPC responses arrive as SSE `data:`
  lines); it fakes only the `DocFetchGateway` boundary — there are no Anthropic
  gateways in this module to mock.
