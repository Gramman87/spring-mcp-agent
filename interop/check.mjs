// Connects to a running server with the official TypeScript MCP client. The server and the JUnit
// tests both use the Java SDK, so this is the check that another implementation can talk to it.
// Usage: node check.mjs [url]   (default http://localhost:8080/mcp)
import assert from "node:assert/strict";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";

const url = new URL(process.argv[2] ?? "http://localhost:8080/mcp");
const client = new Client({ name: "interop-check", version: "1.0.0" });
await client.connect(new StreamableHTTPClientTransport(url));

const server = client.getServerVersion();
assert.equal(server.name, "spring-mcp-agent");

const { tools } = await client.listTools();
assert.deepEqual(tools.map((t) => t.name).sort(), ["calculate", "get_weather", "lookup_customer"]);

const product = await client.callTool({ name: "calculate", arguments: { a: 12, b: 8, op: "multiply" } });
assert.ok(!product.isError);
assert.equal(JSON.parse(product.content[0].text).result, 96);

const customer = await client.callTool({ name: "lookup_customer", arguments: { id: "C-1001" } });
assert.ok(!customer.isError);
assert.match(customer.content[0].text, /Northwind Traders/);

const failed = await client.callTool({ name: "calculate", arguments: { a: 1, b: 0, op: "divide" } });
assert.equal(failed.isError, true);

await assert.rejects(client.callTool({ name: "delete_everything", arguments: {} }));

await client.close();
console.log(`OK: ${server.name} ${server.version} at ${url}`);
