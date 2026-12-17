# spring-mcp-agent

[![CI](https://github.com/Gramman87/spring-mcp-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/Gramman87/spring-mcp-agent/actions/workflows/ci.yml)

**Live demo:** https://spring-mcp-agent.onrender.com (free-tier instance; the first load after idle cold-starts in about a minute)

A Spring Boot (Java 21) service that publishes tools as a real MCP server and runs a
streaming Claude agent over the same tools, with a React + TypeScript client that shows tool
calls and tokens live over Server-Sent Events.

![Spring MCP Agent: the React client streaming two tool calls (calculate, lookup_customer) and their grounded answers](docs/screenshot.png)

## Connect an MCP client

`/mcp` speaks MCP's JSON-RPC protocol over stateless Streamable HTTP, built on the official
Java SDK. Any MCP client can connect. For example, with Claude Code:

```bash
claude mcp add --transport http spring-mcp-agent https://spring-mcp-agent.onrender.com/mcp
```

The server has no authentication, so it should only ever publish harmless tools like these,
which return fictional demo data. Stateless means no sessions and no server-to-client stream, so
`GET /mcp` returns 405 and a restart can't strand a client.

The built-in agent doesn't go through `/mcp`. It calls `ToolRegistry` in process, because a
network hop to itself would add latency and nothing else.

## How a turn runs

`AgentRunner` picks the engine for each message and reports which one answered, so the UI
never presents canned output as model output.

| Situation | Who answers |
| --------- | ----------- |
| API key set, under the daily limit | Claude |
| No API key | Rule-based planner |
| Daily limit reached, or message over 1,000 characters | Rule-based planner, no API call |
| API error or refusal before any text has streamed | Rule-based planner |
| API error or refusal after text has streamed | Claude's partial answer, marked as stopped |

`ClaudeAgent` is a manual tool loop on the official Java SDK. It streams text as it arrives
and runs each requested tool from `ToolRegistry`. All results go back in a single user
message, and bad tool names or arguments return as `is_error` so Claude can correct itself.
If the browser disconnects, the turn stops and the request closes. Each turn is capped at 5
model calls.

## Architecture

```
React UI ──EventSource(SSE)──▶ AgentController ─┐                ┌─▶ ClaudeAgent (tool loop)
                                                ├─▶ AgentRunner ─┤
OpenAI client ──/v1/chat/...──▶ OpenAiCompat ───┘                └─▶ AgentService (rules)
                                                                         │
MCP client ──JSON-RPC──▶ /mcp (MCP Java SDK) ───┐                        │
                                                ├─▶ ToolRegistry ◀───────┘
REST client ──HTTP──▶ McpController ────────────┘        │
                                  calculate, lookup_customer, get_weather
```

`ToolRegistry` is the single source of truth: the same tool beans are published over MCP and
REST, and offered to the agent.

## Endpoints

| Method | Path | Purpose |
| ------ | ---- | ------- |
| `POST` | `/mcp` | MCP server (JSON-RPC over Streamable HTTP) |
| `GET`  | `/api/mcp/tools` | List tools as plain REST |
| `GET`  | `/actuator/health` | Health check for uptime monitors and keep-warm pings; returns `{"status":"UP"}` |
| `POST` | `/api/mcp/tools/{name}/invoke` | Invoke a tool as plain REST |
| `GET`  | `/api/agent/chat?message=…` | Streaming agent turn (SSE: `status`, then any `tool_call` / `tool_result`, `token`, `done`) |
| `POST` | `/v1/chat/completions` | OpenAI-compatible chat completions (streaming or single JSON); returns the answer text only |

## Configuration

| Variable | Default | Purpose |
| -------- | ------- | ------- |
| `ANTHROPIC_API_KEY` | none | Turns on Claude. Without it, the app runs on the rule-based planner. |
| `CLAUDE_MODEL` | `claude-opus-5-5` | Model to use. `claude-haiku-5-5` costs much less for a public demo. |
| `CLAUDE_DAILY_LIMIT` | `200` | Claude turns per UTC day. Counted in memory, so a restart resets it. |
| `MCP_ALLOWED_ORIGINS` | localhost and the live site | Comma-separated browser origins allowed to call `/mcp`. Requests with no `Origin` header pass. |

## Run it

**Backend** (port 8080):

```bash
export ANTHROPIC_API_KEY=...   # optional
mvn spring-boot:run
```

**Frontend** (port 5173):

```bash
cd frontend
npm install
npm run dev
```

Open http://localhost:5173 and try `What is 12 * 8?`, `Look up customer C-1001`, or
`What's the weather in Boulder?`

## Deploy

The app ships as a single container: the multi-stage `Dockerfile` bundles the React build
into the Spring Boot jar, so one service serves the UI and API from the same origin. It
binds to `$PORT`.

It runs on Render's free tier through the `render.yaml` blueprint. Set the variables above
in the Render dashboard.

```bash
docker build -t spring-mcp-agent .
docker run -p 8080:8080 -e ANTHROPIC_API_KEY spring-mcp-agent   # open http://localhost:8080
```

## Test

```bash
mvn test
```

The tests need no API key and blank any key in your environment, so they never spend
credits. `FakeAnthropic` is a local HTTP server that streams Messages API events to the real
SDK, which covers request building, stream parsing, the tool loop, and every fallback path in
the table above. That shows the app handles the API as modeled in the fake. It doesn't replace
a check against the live API.

`McpEndpointTest` connects to `/mcp` over real HTTP with the official Java MCP client. Because
the server uses the same SDK, `interop/check.mjs` also runs the official TypeScript client against
the packaged jar, and CI runs it on every push:

```bash
cd interop && npm ci && node check.mjs http://localhost:8080/mcp
```
