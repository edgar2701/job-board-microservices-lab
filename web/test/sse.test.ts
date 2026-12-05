import { describe, it, expect } from 'vitest';
import { connectSse, createSseParser, SseHttpError, type SseFrame } from '../src/lib/sse';

const enc = new TextEncoder();
const URL_UNDER_TEST = 'http://127.0.0.1:8088/notifications/stream';
const TOKEN = 'token-for-tests';

type ConnectOpts = Parameters<typeof connectSse>[0];

function baseOpts(fetchFn: typeof fetch, over: Partial<ConnectOpts> = {}): ConnectOpts {
  return {
    url: URL_UNDER_TEST,
    token: TOKEN,
    lastEventId: null,
    fetchFn,
    signal: new AbortController().signal,
    onOpen: () => {},
    onFrame: () => {},
    onBytes: () => {},
    ...over,
  };
}

// A real ReadableStream of encoded bytes, closed after the given chunks.
function streamOf(chunks: Uint8Array[]): ReadableStream<Uint8Array> {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(chunk);
      controller.close();
    },
  });
}

function sseResponse(body: BodyInit | null, status = 200): Response {
  return new Response(body, { status, headers: { 'content-type': 'text/event-stream' } });
}

// A fake fetch that answers every call with a fresh response built by `make`; no network.
function fetchWith(make: (init: RequestInit | undefined) => Response): typeof fetch {
  return ((_input: RequestInfo | URL, init?: RequestInit) => Promise.resolve(make(init))) as unknown as typeof fetch;
}

// A body that stays open until the request signal aborts, then errors the way a real fetch body does.
function bodyUntilAbort(signal: AbortSignal | undefined): ReadableStream<Uint8Array> {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      signal?.addEventListener('abort', () => {
        controller.error(new DOMException('The operation was aborted.', 'AbortError'));
      });
    },
  });
}

// Runs connectSse over the given byte chunks and returns the frames it emitted.
async function readFrames(chunks: Uint8Array[]): Promise<SseFrame[]> {
  const frames: SseFrame[] = [];
  await connectSse(
    baseOpts(fetchWith(() => sseResponse(streamOf(chunks))), {
      onFrame: (frame) => {
        frames.push(frame);
      },
    }),
  );
  return frames;
}

// Feeds already decoded text to the parser and returns the frames.
function parse(texts: string[]): SseFrame[] {
  const frames: SseFrame[] = [];
  const parser = createSseParser((frame) => {
    frames.push(frame);
  });
  for (const text of texts) parser.push(text);
  return frames;
}

async function catchError(promise: Promise<unknown>): Promise<unknown> {
  try {
    await promise;
  } catch (error) {
    return error;
  }
  throw new Error('expected the promise to reject');
}

const SAMPLE =
  ': ping\n\n' +
  'id: 1\nevent: notification\ndata: {"actor_name":"Ana €"}\n\n' +
  'id: 2\r\nevent: notification\r\ndata: two\r\n\r\n';

const SAMPLE_FRAMES: SseFrame[] = [
  { id: '1', event: 'notification', data: '{"actor_name":"Ana €"}' },
  { id: '2', event: 'notification', data: 'two' },
];

describe('sse', () => {
  it('a frame split at every byte offset is parsed the same', async () => {
    const bytes = enc.encode(SAMPLE);
    expect(await readFrames([bytes])).toEqual(SAMPLE_FRAMES);

    for (let cut = 0; cut <= bytes.length; cut++) {
      const frames = await readFrames([bytes.slice(0, cut), bytes.slice(cut)]);
      expect(frames, `split at byte ${cut}`).toEqual(SAMPLE_FRAMES);
    }

    const oneByteAtATime = [...bytes].map((byte) => Uint8Array.of(byte));
    expect(await readFrames(oneByteAtATime)).toEqual(SAMPLE_FRAMES);
  });

  it('CRLF and LF line ends', () => {
    const frames = parse([
      'id: 1\r\nevent: notification\r\ndata: a\r\n\r\n',
      'id: 2\nevent: notification\ndata: b\n\n',
      'id: 3\r\nevent: notification\r\ndata: c\r',
      '\n\r\n',
    ]);

    expect(frames).toEqual([
      { id: '1', event: 'notification', data: 'a' },
      { id: '2', event: 'notification', data: 'b' },
      { id: '3', event: 'notification', data: 'c' },
    ]);
  });

  it('a ": ping" comment emits nothing', () => {
    expect(parse([': ping\n\n'])).toEqual([]);

    const frames = parse([': ping\n\n', 'id: 1\nevent: notification\ndata: x\n\n']);
    expect(frames).toEqual([{ id: '1', event: 'notification', data: 'x' }]);
  });

  it('multi-line data joins with \\n', () => {
    const frames = parse(['event: notification\ndata: {"a":\ndata: 1}\n\n']);

    expect(frames.map((frame) => frame.data)).toEqual(['{"a":\n1}']);
    expect(frames).toHaveLength(1);
  });

  it('id persists to the next frame without id', () => {
    const frames = parse(['id: 7\nevent: notification\ndata: one\n\nevent: notification\ndata: two\n\n']);

    expect(frames.map((frame) => frame.id)).toEqual(['7', '7']);
    expect(frames.map((frame) => frame.data)).toEqual(['one', 'two']);
  });

  it('a frame with no data is not emitted', () => {
    const frames = parse(['id: 9\nevent: notification\n\n', 'id: 10\nevent: notification\ndata: ok\n\n']);

    expect(frames).toHaveLength(1);
    expect(frames[0]?.data).toBe('ok');
  });

  it('connectSse sends Authorization and Last-Event-ID only when given, and always Accept: text/event-stream', async () => {
    const seen: Headers[] = [];
    const fetchFn = fetchWith((init) => {
      seen.push(new Headers(init?.headers));
      return sseResponse(streamOf([]));
    });

    await connectSse(baseOpts(fetchFn));
    await connectSse(baseOpts(fetchFn, { lastEventId: '42' }));

    expect(seen[0]?.get('Authorization')).toBe(`Bearer ${TOKEN}`);
    expect(seen[0]?.has('Last-Event-ID')).toBe(false);
    expect(seen[0]?.get('Accept')).toBe('text/event-stream');
    expect(seen[1]?.get('Authorization')).toBe(`Bearer ${TOKEN}`);
    expect(seen[1]?.get('Last-Event-ID')).toBe('42');
    expect(seen[1]?.get('Accept')).toBe('text/event-stream');
  });

  it('connectSse throws SseHttpError with status 401 and with retryAfter 30 for a 429 with Retry-After: 30', async () => {
    const unauthorized = await catchError(connectSse(baseOpts(fetchWith(() => sseResponse(null, 401)))));
    expect(unauthorized).toBeInstanceOf(SseHttpError);
    expect(unauthorized).toMatchObject({ status: 401, retryAfter: null });

    const tooMany = await catchError(
      connectSse(baseOpts(fetchWith(() => new Response(null, { status: 429, headers: { 'Retry-After': '30' } })))),
    );
    expect(tooMany).toBeInstanceOf(SseHttpError);
    expect(tooMany).toMatchObject({ status: 429, retryAfter: 30 });
  });

  it('connectSse resolves when the body ends', async () => {
    let controller!: ReadableStreamDefaultController<Uint8Array>;
    const body = new ReadableStream<Uint8Array>({
      start(c) {
        controller = c;
      },
    });
    const frames: SseFrame[] = [];
    let frameSeen!: () => void;
    const seen = new Promise<void>((resolve) => {
      frameSeen = resolve;
    });
    let finished = false;

    const done = connectSse(
      baseOpts(fetchWith(() => sseResponse(body)), {
        onFrame: (frame) => {
          frames.push(frame);
          frameSeen();
        },
      }),
    ).then(() => {
      finished = true;
    });

    controller.enqueue(enc.encode('id: 1\nevent: notification\ndata: a\n\n'));
    await seen;
    expect(finished).toBe(false);

    controller.close();
    await done;
    expect(finished).toBe(true);
    expect(frames.map((frame) => frame.data)).toEqual(['a']);
  });

  it('connectSse rejects with AbortError when the signal aborts', async () => {
    const abort = new AbortController();
    let markOpen!: () => void;
    const opened = new Promise<void>((resolve) => {
      markOpen = resolve;
    });

    const pending = connectSse(
      baseOpts(fetchWith((init) => sseResponse(bodyUntilAbort(init?.signal ?? undefined))), {
        signal: abort.signal,
        onOpen: () => markOpen(),
      }),
    );
    await opened;
    abort.abort();

    const error = await catchError(pending);
    expect((error as Error).name).toBe('AbortError');
  });
});
