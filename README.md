# spring-mcp-agent

**Live demo:** https://spring-mcp-agent.onrender.com (free-tier instance; the first load after idle cold-starts in about 50 seconds)

A Spring Boot (Java 21) service that publishes tools over HTTP and runs a streaming
Claude agent against them, with a React + TypeScript client that shows tool calls and
tokens live over Server-Sent Events.

![Spring MCP Agent: the React client streaming two tool calls (calculate, lookup_customer) and their grounded answers](docs/screenshot.png)

**About "MCP":** the tool surface follows MCP's `tools/list` and `tools/call` model over
plain REST. It doesn't speak MCP's JSON-RPC protocol, so a standard MCP client can't
connect to it. For a spec-compliant server, see
[mcp-server](https://github.com/Gramman87/mcp-server).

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
External HTTP client ──────────▶ McpController ───▶ ToolRegistry ◀───────┘
                                                        │
                                  calculate, lookup_customer, get_weather
```

`ToolRegistry` is the single source of truth: the same beans are published over HTTP and
offered to the agent. The tools return fictional demo data.

## Endpoints

| Method | Path | Purpose |
| ------ | ---- | ------- |
| `GET`  | `/api/mcp/tools` | List tools |
| `POST` | `/api/mcp/tools/{name}/invoke` | Invoke a tool |
| `GET`  | `/api/agent/chat?message=…` | Streaming agent turn (SSE: `status`, then any `tool_call` / `tool_result`, `token`, `done`) |
| `POST` | `/v1/chat/completions` | OpenAI-compatible chat completions (streaming or single JSON); returns the answer text only |

## Configuration

| Variable | Default | Purpose |
| -------- | ------- | ------- |
| `ANTHROPIC_API_KEY` | none | Turns on Claude. Without it, the app runs on the rule-based planner. |
| `CLAUDE_MODEL` | `claude-opus-5-5` | Model to use. `claude-haiku-5-5` costs much less for a public demo. |
| `CLAUDE_DAILY_LIMIT` | `200` | Claude turns per UTC day. Counted in memory, so a restart resets it. |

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
