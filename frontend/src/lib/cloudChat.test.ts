import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  buildCloudBody,
  chatUrl,
  CloudChatError,
  describeErrorBody,
  NEMOTRON_MODEL,
  NVIDIA_BASE,
  parseSSE,
  streamCloudChat,
} from './cloudChat';

const KEY = 'fake-test-key-not-a-real-credential';
const msgs = [{ role: 'user', content: 'hello' }];

/** A ReadableStream that delivers the given string pieces as separate reads. */
function streamOf(...pieces: string[]): ReadableStream<Uint8Array> {
  const enc = new TextEncoder();
  return new ReadableStream({
    start(c) {
      for (const p of pieces) c.enqueue(enc.encode(p));
      c.close();
    },
  });
}

const sse = (...pieces: string[]) =>
  new Response(streamOf(...pieces), { status: 200, headers: { 'content-type': 'text/event-stream' } });

async function collect(gen: AsyncGenerator<{ delta: string }>): Promise<string> {
  let out = '';
  for await (const { delta } of gen) out += delta;
  return out;
}

afterEach(() => vi.unstubAllGlobals());

describe('buildCloudBody', () => {
  it('builds an OpenAI-compatible NVIDIA request with thinking disabled for Nemotron', () => {
    const b = buildCloudBody(NVIDIA_BASE, NEMOTRON_MODEL, msgs, { replyStyle: 'detailed' });
    expect(b).toMatchObject({ model: NEMOTRON_MODEL, messages: msgs, stream: true, max_tokens: 2048 });
    expect(b.chat_template_kwargs).toEqual({ enable_thinking: false });
  });

  it('uses at least 1024 tokens even for short replies', () => {
    expect(buildCloudBody(NVIDIA_BASE, NEMOTRON_MODEL, msgs, { replyStyle: 'short' }).max_tokens).toBe(1024);
  });

  it('leaves other models untouched', () => {
    const b = buildCloudBody('https://openrouter.ai/api/v1', 'google/gemini-2.5-flash', msgs);
    expect(b).not.toHaveProperty('chat_template_kwargs');
    expect(b.model).toBe('google/gemini-2.5-flash');
  });

  it('does not send NVIDIA template kwargs to OpenRouter, even for Nemotron', () => {
    expect(buildCloudBody('https://openrouter.ai/api/v1', 'nvidia/nemotron-nano-9b-v2', msgs)).not.toHaveProperty(
      'chat_template_kwargs',
    );
  });

  it('builds the endpoint URL from a base with or without a trailing slash', () => {
    expect(chatUrl(NVIDIA_BASE)).toBe('https://integrate.api.nvidia.com/v1/chat/completions');
    expect(chatUrl(`${NVIDIA_BASE}/ `)).toBe('https://integrate.api.nvidia.com/v1/chat/completions');
  });
});

describe('parseSSE', () => {
  const chunk = (t: string) => `data: ${JSON.stringify({ choices: [{ delta: { content: t } }] })}\n\n`;

  it('joins deltas split across reads, with CRLF, comments and [DONE]', async () => {
    const whole = `: keep-alive\r\n${chunk('Hel')}${chunk('lo')}data: [DONE]\n\n${chunk('ignored')}`;
    const pieces = [whole.slice(0, 7), whole.slice(7, 40), whole.slice(40)];
    let out = '';
    for await (const d of parseSSE(streamOf(...pieces))) out += d;
    expect(out).toBe('Hello');
  });

  it('skips malformed chunks and empty deltas instead of failing', async () => {
    let out = '';
    for await (const d of parseSSE(streamOf('data: {not json\n\n', 'data: {"choices":[{"delta":{}}]}\n\n', chunk('ok'))))
      out += d;
    expect(out).toBe('ok');
  });

  it('reads a final line that has no trailing newline', async () => {
    let out = '';
    for await (const d of parseSSE(streamOf(chunk('a'), `data: ${JSON.stringify({ choices: [{ delta: { content: 'b' } }] })}`)))
      out += d;
    expect(out).toBe('ab');
  });

  it('throws the provider message from an error frame', async () => {
    const gen = parseSSE(streamOf(chunk('x'), 'data: {"error":{"message":"model overloaded"}}\n\n'));
    await expect(
      (async () => {
        for await (const _ of gen) void _;
      })(),
    ).rejects.toThrow('model overloaded');
  });

  it('reports the finish reason', async () => {
    let reason = '';
    for await (const _ of parseSSE(
      streamOf(`data: ${JSON.stringify({ choices: [{ delta: { content: 'x' }, finish_reason: 'stop' }] })}\n\n`),
      (r) => (reason = r),
    ))
      void _;
    expect(reason).toBe('stop');
  });
});

describe('streamCloudChat', () => {
  it('sends the key only in the Authorization header and the Nemotron body', async () => {
    const fetchMock = vi.fn(async () => sse(`data: {"choices":[{"delta":{"content":"Hi"}}]}\n\ndata: [DONE]\n\n`));
    vi.stubGlobal('fetch', fetchMock);
    const body = buildCloudBody(NVIDIA_BASE, NEMOTRON_MODEL, msgs);
    const out = await collect(
      streamCloudChat(chatUrl(NVIDIA_BASE), body, { Authorization: `Bearer ${KEY}` }, new AbortController().signal),
    );
    expect(out).toBe('Hi');
    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('https://integrate.api.nvidia.com/v1/chat/completions');
    expect((init.headers as Record<string, string>).Authorization).toBe(`Bearer ${KEY}`);
    const sent = JSON.parse(String(init.body));
    expect(sent.chat_template_kwargs).toEqual({ enable_thinking: false });
    expect(sent.stream).toBe(true);
    expect(String(init.body)).not.toContain(KEY);
  });

  it('turns an HTTP error into a visible message with the provider reason, never the key', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => new Response(JSON.stringify({ status: 401, title: 'Unauthorized', detail: 'Authentication failed' }), { status: 401 })),
    );
    const err = await collect(
      streamCloudChat(chatUrl(NVIDIA_BASE), {}, { Authorization: `Bearer ${KEY}` }, new AbortController().signal),
    ).catch((e) => e);
    expect(err).toBeInstanceOf(CloudChatError);
    expect(err.status).toBe(401);
    expect(err.message).toContain('NVIDIA error 401');
    expect(err.message).toContain('Authentication failed');
    expect(err.message).toContain('API key');
    expect(err.message).not.toContain(KEY);
  });

  it('reports an empty reply instead of returning silently', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => sse('data: [DONE]\n\n')));
    await expect(collect(streamCloudChat(chatUrl(NVIDIA_BASE), {}, {}, new AbortController().signal))).rejects.toThrow(
      'empty reply',
    );
  });

  it('explains a reply cut off at the token limit with no text (thinking left on)', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => sse(`data: {"choices":[{"delta":{},"finish_reason":"length"}]}\n\n`)));
    await expect(collect(streamCloudChat(chatUrl(NVIDIA_BASE), {}, {}, new AbortController().signal))).rejects.toThrow(
      'token limit',
    );
  });

  it('accepts a server that ignores stream and answers with one JSON body', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(
        async () =>
          new Response(JSON.stringify({ choices: [{ message: { content: 'whole answer' }, finish_reason: 'stop' }] }), {
            status: 200,
            headers: { 'content-type': 'application/json' },
          }),
      ),
    );
    expect(await collect(streamCloudChat(chatUrl(NVIDIA_BASE), {}, {}, new AbortController().signal))).toBe('whole answer');
  });
});

describe('describeErrorBody', () => {
  it('reads OpenAI, NVIDIA and plain-text error shapes', () => {
    expect(describeErrorBody('{"error":{"message":"bad model"}}')).toBe('bad model');
    expect(describeErrorBody('{"detail":"Function not found"}')).toBe('Function not found');
    expect(describeErrorBody('upstream   timeout')).toBe('upstream timeout');
    expect(describeErrorBody('')).toBe('');
  });
});
