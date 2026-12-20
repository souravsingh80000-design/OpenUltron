/**
 * Direct, OpenAI-compatible cloud chat for the Android app's standalone mode
 * (NVIDIA build.nvidia.com, OpenRouter, any `/chat/completions` endpoint).
 *
 * - Nemotron: thinking is switched off (`chat_template_kwargs.enable_thinking`),
 *   or it spends the whole token budget reasoning silently and answers nothing.
 * - Streams with SSE and parses defensively: `[DONE]`, error frames, comment
 *   lines, CRLF, malformed chunks, a last line without a newline, and servers
 *   that ignore `stream` and answer with one JSON body.
 * - Failures become readable errors with the provider's own message. The API
 *   key is only ever sent in the Authorization header: it is never part of an
 *   error message or a log line.
 */

export type ChatMessage = { role: string; content: string };

export const NVIDIA_BASE = 'https://integrate.api.nvidia.com/v1';
export const NEMOTRON_MODEL = 'nvidia/nemotron-3.5-lightning-30b-a3b';

export const isNemotron = (model: string): boolean => /nemotron/i.test(model);

function hostOf(base: string): string {
  try {
    return new URL(base).hostname.toLowerCase();
  } catch {
    return '';
  }
}

export const chatUrl = (base: string): string => `${base.trim().replace(/\/+$/, '')}/chat/completions`;

/** Short replies stay snappy; detailed ones get room so answers are not cut off. */
export const maxTokensFor = (replyStyle: 'short' | 'detailed'): number => (replyStyle === 'short' ? 1024 : 2048);

export function buildCloudBody(
  base: string,
  model: string,
  messages: ChatMessage[],
  opts: { replyStyle?: 'short' | 'detailed'; temperature?: number } = {},
): Record<string, unknown> {
  const body: Record<string, unknown> = {
    model,
    messages,
    temperature: opts.temperature ?? 0.6,
    max_tokens: maxTokensFor(opts.replyStyle ?? 'detailed'),
    stream: true,
  };
  // NVIDIA's Nemotron chat template reads enable_thinking. OpenRouter does not
  // take template kwargs (it has its own `reasoning` field), so skip it there.
  if (isNemotron(model) && !hostOf(base).endsWith('openrouter.ai')) {
    body.chat_template_kwargs = { enable_thinking: false };
  }
  return body;
}

/** A failed cloud call, with the provider's own explanation when it gave one. */
export class CloudChatError extends Error {
  constructor(
    message: string,
    readonly status?: number,
  ) {
    super(message);
    this.name = 'CloudChatError';
  }
}

const MAX_DETAIL = 300;

/** Pull a human-readable reason out of an error body (JSON or text). */
export function describeErrorBody(text: string): string {
  const t = text.trim();
  if (!t) return '';
  try {
    const j = JSON.parse(t);
    const msg =
      (typeof j?.error === 'string' && j.error) ||
      j?.error?.message ||
      j?.detail?.message ||
      (typeof j?.detail === 'string' && j.detail) ||
      j?.message ||
      j?.title;
    if (msg) return String(msg).slice(0, MAX_DETAIL);
  } catch {
    /* not JSON */
  }
  return t.replace(/\s+/g, ' ').slice(0, MAX_DETAIL);
}

function providerName(url: string): string {
  const h = hostOf(url);
  if (h.endsWith('nvidia.com')) return 'NVIDIA';
  if (h.endsWith('openrouter.ai')) return 'OpenRouter';
  return h || 'cloud';
}

const HINTS: Record<number, string> = {
  401: 'check the API key in Settings > Phone',
  403: 'this key is not allowed to use that model',
  404: 'check the API address and model name',
  429: 'rate limited, wait a moment',
};

export async function errorFromResponse(url: string, res: Response): Promise<CloudChatError> {
  let detail = '';
  try {
    detail = describeErrorBody(await res.text());
  } catch {
    /* body unreadable */
  }
  const hint = HINTS[res.status] ?? (res.status >= 500 ? 'the provider had a problem, try again' : '');
  const msg = `${providerName(url)} error ${res.status}${detail ? `: ${detail}` : ''}${hint ? ` (${hint})` : ''}`;
  return new CloudChatError(msg, res.status);
}

type Chunk = {
  error?: { message?: string } | string;
  choices?: Array<{ delta?: { content?: unknown }; message?: { content?: unknown }; text?: unknown; finish_reason?: string | null }>;
};

function contentOf(j: Chunk): { text: string; finish?: string | null } {
  const c = j.choices?.[0];
  const v = c?.delta?.content ?? c?.message?.content ?? c?.text;
  return { text: typeof v === 'string' ? v : '', finish: c?.finish_reason };
}

function frameError(j: Chunk): string | null {
  if (!j.error) return null;
  return typeof j.error === 'string' ? j.error : j.error.message || 'stream error';
}

/**
 * Parse an SSE byte stream into content deltas. Exported for tests.
 * `onFinish` receives the last non-null finish_reason seen.
 */
export async function* parseSSE(
  body: ReadableStream<Uint8Array>,
  onFinish?: (reason: string) => void,
): AsyncGenerator<string> {
  const reader = body.getReader();
  const dec = new TextDecoder();
  let buf = '';
  const handle = function* (line: string): Generator<string, boolean> {
    const l = line.replace(/\r$/, '');
    if (!l.startsWith('data:')) return false; // comments (": keep-alive"), event:, id:, blanks
    const data = l.slice(5).trim();
    if (!data) return false;
    if (data === '[DONE]') return true;
    let j: Chunk;
    try {
      j = JSON.parse(data);
    } catch {
      return false; // a malformed chunk is skipped, not fatal
    }
    const err = frameError(j);
    if (err) throw new CloudChatError(describeErrorBody(JSON.stringify({ error: err })) || 'stream error');
    const { text, finish } = contentOf(j);
    if (finish) onFinish?.(finish);
    if (text) yield text;
    return false;
  };
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true });
      const lines = buf.split('\n');
      buf = lines.pop() ?? '';
      for (const line of lines) if (yield* handle(line)) return;
    }
    buf += dec.decode();
    if (buf) yield* handle(buf); // last line without a trailing newline
  } finally {
    reader.releaseLock();
  }
}

/**
 * Stream a reply. Yields `{ delta }` like the HUD's other streams. Throws
 * CloudChatError on HTTP errors, error frames and empty replies.
 */
export async function* streamCloudChat(
  url: string,
  body: Record<string, unknown>,
  headers: HeadersInit,
  signal: AbortSignal,
): AsyncGenerator<{ delta: string }> {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream, application/json', ...headers },
    body: JSON.stringify({ ...body, stream: true }),
    signal,
  });
  if (!res.ok) throw await errorFromResponse(url, res);
  if (!res.body) throw new CloudChatError(`${providerName(url)} sent no response body`);

  let got = false;
  let finish = '';
  const type = res.headers.get('content-type') || '';
  if (type.includes('application/json')) {
    // The server ignored `stream` and answered in one piece.
    const j = (await res.json()) as Chunk;
    const err = frameError(j);
    if (err) throw new CloudChatError(`${providerName(url)}: ${err}`);
    const { text, finish: f } = contentOf(j);
    finish = f || '';
    if (text) {
      got = true;
      yield { delta: text };
    }
  } else {
    for await (const delta of parseSSE(res.body, (r) => (finish = r))) {
      got = true;
      yield { delta };
    }
  }
  if (!got) {
    throw new CloudChatError(
      finish === 'length'
        ? `${providerName(url)} returned no text before the token limit (the model may still be "thinking")`
        : `${providerName(url)} returned an empty reply`,
    );
  }
}
