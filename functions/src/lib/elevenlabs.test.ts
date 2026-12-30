// Runs against a stubbed `fetch`: the ElevenLabs API is paid, and a used-up quota cannot be produced on demand.
import { afterEach, describe, it, mock } from "node:test";
import assert from "node:assert/strict";
import { transcribeWithElevenLabsScribe } from "./elevenlabs";
import { HttpError } from "./httpError";

const TIMEOUT_MS = 1_000;

function stubScribe(status: number, body: string): void {
  mock.method(globalThis, "fetch", async () => new Response(body, { status }));
}

/**
 * Transcribes against the stubbed error and returns everything written to stderr, where error logs go.
 * The Functions logger keeps its own reference to `console.error`, so stubbing that would miss its entries.
 */
async function errorLogsOfFailedTranscription(status: number, body: string): Promise<string> {
  stubScribe(status, body);
  const stderr = mock.method(process.stderr, "write", () => true);
  await assert.rejects(
    transcribeWithElevenLabsScribe(Buffer.from("wav"), "key", TIMEOUT_MS),
    (error: unknown) => error instanceof HttpError && error.statusCode === 502,
  );
  return stderr.mock.calls.map((call) => String(call.arguments[0])).join("\n");
}

describe("transcribeWithElevenLabsScribe", () => {
  afterEach(() => mock.restoreAll());

  it("returns the transcript", async () => {
    stubScribe(200, JSON.stringify({ text: "an answer" }));
    assert.equal(await transcribeWithElevenLabsScribe(Buffer.from("wav"), "key", TIMEOUT_MS), "an answer");
  });

  const quotaErrors: [string, number, string][] = [
    ["a 402", 402, JSON.stringify({ detail: { type: "payment_required", code: "insufficient_credits" } })],
    ["a 402 with an unreadable body", 402, "<html>"],
    ["the legacy quota_exceeded status", 401, JSON.stringify({ detail: { status: "quota_exceeded" } })],
  ];
  for (const [name, status, body] of quotaErrors) {
    it(`logs ELEVENLABS_QUOTA_EXHAUSTED for ${name}`, async () => {
      assert.match(await errorLogsOfFailedTranscription(status, body), /"severity":"ERROR".*ELEVENLABS_QUOTA_EXHAUSTED/);
    });
  }

  const otherErrors: [string, number, string][] = [
    ["an invalid key", 401, JSON.stringify({ detail: { status: "invalid_api_key" } })],
    ["a rate limit", 429, JSON.stringify({ detail: { code: "rate_limit_exceeded" } })],
    ["a validation error with a list as its detail", 422, JSON.stringify({ detail: [{ msg: "bad file" }] })],
    ["an unreadable body", 500, "oops"],
    ["a null body", 500, "null"],
  ];
  for (const [name, status, body] of otherErrors) {
    it(`does not log ELEVENLABS_QUOTA_EXHAUSTED for ${name}`, async () => {
      const logs = await errorLogsOfFailedTranscription(status, body);
      assert.match(logs, /ElevenLabs Scribe error/);
      assert.doesNotMatch(logs, /ELEVENLABS_QUOTA_EXHAUSTED/);
    });
  }
});
