import * as logger from "firebase-functions/logger";
import { HttpError } from "./httpError";

const SCRIBE_ENDPOINT = "https://api.elevenlabs.io/v1/speech-to-text";
const SCRIBE_MODEL_ID = "scribe_v1";

// The Cloud Monitoring alert that emails the owner matches this text (functions/README.md).
const QUOTA_EXHAUSTED_LOG = "ELEVENLABS_QUOTA_EXHAUSTED";
const QUOTA_ERROR_CODES = ["quota_exceeded", "insufficient_credits"];

interface ScribeResponse {
  text: string;
}

interface ScribeErrorResponse {
  detail?: { code?: string; status?: string };
}

/**
 * Forwards the obfuscated WAV to ElevenLabs Scribe and returns the raw transcript.
 * The audio buffer is never written to disk and is discarded once this call returns
 * (design doc's "Data retention" section) — the caller must not persist `wavBuffer`.
 * The request is aborted after `timeoutMs`, and that ends the call with a 504.
 */
export async function transcribeWithElevenLabsScribe(
  wavBuffer: Buffer,
  apiKey: string,
  timeoutMs: number,
): Promise<string> {
  const formData = new FormData();
  formData.append("model_id", SCRIBE_MODEL_ID);
  formData.append("file", new Blob([wavBuffer], { type: "audio/wav" }), "answer.wav");

  // The timer covers reading the body too: fetch resolves once the headers arrive.
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), timeoutMs);
  let parsed: ScribeResponse;
  try {
    const response = await fetch(SCRIBE_ENDPOINT, {
      method: "POST",
      headers: { "xi-api-key": apiKey },
      body: formData,
      signal: controller.signal,
    });
    if (!response.ok) {
      const body = await response.text();
      console.error(`ElevenLabs Scribe error (${response.status}):`, body.slice(0, 500));
      if (isQuotaExhausted(response.status, body)) {
        logger.error(QUOTA_EXHAUSTED_LOG, { httpStatus: response.status });
      }
      throw new HttpError(502, "Transcription service error");
    }
    parsed = (await response.json()) as ScribeResponse;
  } catch (error) {
    if (controller.signal.aborted) {
      throw new HttpError(504, `Transcription timed out after ${timeoutMs} ms`);
    }
    throw error;
  } finally {
    clearTimeout(timeout);
  }

  if (!parsed.text) {
    throw new HttpError(502, "ElevenLabs Scribe returned no transcript text");
  }
  return parsed.text;
}

/**
 * ElevenLabs reports used-up credits as 402, or as `quota_exceeded` in the legacy `detail.status` field
 * under another status. A 429 is a rate limit, not a used-up quota.
 */
function isQuotaExhausted(httpStatus: number, body: string): boolean {
  if (httpStatus === 402) {
    return true;
  }
  try {
    const detail = (JSON.parse(body) as ScribeErrorResponse | null)?.detail;
    return [detail?.code, detail?.status].some((code) => code !== undefined && QUOTA_ERROR_CODES.includes(code));
  } catch {
    return false;
  }
}
