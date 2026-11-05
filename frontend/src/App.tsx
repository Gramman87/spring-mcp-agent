import { useRef, useState } from "react";
import { streamChat, type ToolCall, type TurnSummary } from "./api";

interface Turn {
  user: string;
  // Claude can call several tools in one turn, so each keeps its own result.
  toolCalls: (ToolCall & { ok?: boolean })[];
  answer: string;
  streaming: boolean;
  engine?: TurnSummary["engine"];
  notice?: string | null;
}

const SUGGESTIONS = [
  "What is 12 * 8?",
  "Look up customer C-1001",
  "What's the weather in Boulder?",
];

export default function App() {
  const [input, setInput] = useState("");
  const [turns, setTurns] = useState<Turn[]>([]);
  const [busy, setBusy] = useState(false);
  const cancelRef = useRef<(() => void) | null>(null);

  function send(message: string) {
    const text = message.trim();
    if (!text || busy) return;

    setBusy(true);
    setInput("");
    const index = turns.length;
    setTurns((t) => [...t, { user: text, toolCalls: [], answer: "", streaming: true }]);

    const update = (patch: Partial<Turn>) =>
      setTurns((t) => t.map((turn, i) => (i === index ? { ...turn, ...patch } : turn)));

    cancelRef.current = streamChat(text, {
      onToolCall: (call) => setTurns((t) =>
        t.map((turn, i) => (i === index ? { ...turn, toolCalls: [...turn.toolCalls, call] } : turn)),
      ),
      onToolResult: (result) => setTurns((t) =>
        t.map((turn, i) => {
          if (i !== index) return turn;
          // Results arrive in call order: this one belongs to the earliest call still waiting.
          const waiting = turn.toolCalls.findIndex((c) => c.ok === undefined);
          return {
            ...turn,
            toolCalls: turn.toolCalls.map((c, j) => (j === waiting ? { ...c, ok: Boolean(result.ok) } : c)),
          };
        }),
      ),
      onToken: (token) => setTurns((t) =>
        t.map((turn, i) => (i === index ? { ...turn, answer: turn.answer + token } : turn)),
      ),
      onDone: ({ engine, notice }) => {
        update({ streaming: false, engine, notice });
        setBusy(false);
      },
      onError: () => {
        update({ answer: "⚠️ Could not reach the agent. Is the backend running on :8080?", streaming: false });
        setBusy(false);
      },
    });
  }

  return (
    <div className="app">
      <header>
        <h1>Spring MCP Agent</h1>
        <p>Spring Boot tool server + streaming agent · React SSE client</p>
      </header>

      <div className="thread">
        {turns.length === 0 && (
          <div className="empty">
            <p>Ask the agent something. It picks from the published tools and streams the answer back.</p>
            <div className="suggestions">
              {SUGGESTIONS.map((s) => (
                <button key={s} onClick={() => send(s)}>{s}</button>
              ))}
            </div>
          </div>
        )}

        {turns.map((turn, i) => (
          <div key={i} className="turn">
            <div className="msg user">{turn.user}</div>
            {turn.toolCalls.map((call, j) => (
              <div key={j} className="tool">
                <span className="badge">tool</span>
                <code>{call.tool}({JSON.stringify(call.args)})</code>
                {call.ok !== undefined && (
                  <span className={call.ok ? "ok" : "err"}>{call.ok ? "✓" : "✕"}</span>
                )}
              </div>
            ))}
            <div className="msg agent">
              {turn.answer}
              {turn.streaming && <span className="cursor">▍</span>}
            </div>
            {turn.engine && (
              <div className="engine">
                <span className={`engine-badge ${turn.engine}`}>
                  {turn.engine === "claude" ? "Claude" : "Rule-based demo"}
                </span>
                {turn.notice && <span>{turn.notice}</span>}
              </div>
            )}
          </div>
        ))}
      </div>

      <form
        className="composer"
        onSubmit={(e) => {
          e.preventDefault();
          send(input);
        }}
      >
        <input
          value={input}
          onChange={(e) => setInput(e.target.value)}
          placeholder="Ask about math, customer C-1001, or the weather…"
          disabled={busy}
        />
        <button type="submit" disabled={busy || !input.trim()}>Send</button>
      </form>
    </div>
  );
}
