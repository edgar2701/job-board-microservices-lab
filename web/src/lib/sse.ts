// One event of the text/event-stream protocol, as the notifications service writes it.
export interface SseFrame {
  id: string | null;
  event: string;
  data: string;
}

// Incremental parser: takes already decoded text, buffers partial lines, emits complete frames.
export function createSseParser(onFrame: (f: SseFrame) => void): { push(text: string): void } {
  // The unfinished line only; each push scans just its own text, so a long line stays linear.
  let pending = '';
  // A chunk that ended with CR may be followed by an LF that belongs to the same line end.
  let skipLeadingLf = false;
  // The last id seen persists across frames, as the SSE spec says.
  let lastId: string | null = null;
  let eventType = 'message';
  let dataLines: string[] = [];

  function dispatch(): void {
    if (dataLines.length > 0) {
      onFrame({ id: lastId, event: eventType, data: dataLines.join('\n') });
    }
    eventType = 'message';
    dataLines = [];
  }

  function handleLine(line: string): void {
    if (line === '') {
      dispatch();
      return;
    }
    if (line.startsWith(':')) return;

    const colon = line.indexOf(':');
    const field = colon === -1 ? line : line.slice(0, colon);
    let value = colon === -1 ? '' : line.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);

    if (field === 'event') eventType = value === '' ? 'message' : value;
    else if (field === 'data') dataLines.push(value);
    else if (field === 'id') lastId = value;
  }

  return {
    push(text: string): void {
      let start = 0;
      if (skipLeadingLf && text.length > 0) {
        skipLeadingLf = false;
        if (text.startsWith('\n')) start = 1;
      }

      for (let i = start; i < text.length; i++) {
        const ch = text[i];
        if (ch !== '\r' && ch !== '\n') continue;
        const line = pending + text.slice(start, i);
        pending = '';
        if (ch === '\r') {
          if (i + 1 < text.length) {
            if (text[i + 1] === '\n') i++;
          } else {
            skipLeadingLf = true;
          }
        }
        start = i + 1;
        handleLine(line);
      }
      pending += text.slice(start);
    },
  };
}

// A non-200 answer to the stream request; retryAfter is the Retry-After header in seconds, or null.
export class SseHttpError extends Error {
  status: number;
  retryAfter: number | null;

  constructor(status: number, retryAfter: number | null) {
    super(`SSE connection answered HTTP ${status}`);
    this.name = 'SseHttpError';
    this.status = status;
    this.retryAfter = retryAfter;
  }
}

function parseRetryAfter(value: string | null): number | null {
  if (value === null) return null;
  const trimmed = value.trim();
  return /^[0-9]+$/.test(trimmed) ? Number(trimmed) : null;
}

function abortError(): DOMException {
  return new DOMException('The operation was aborted.', 'AbortError');
}

export interface ConnectSseOptions {
  url: string;
  token: string;
  lastEventId: string | null;
  fetchFn: typeof fetch;
  signal: AbortSignal;
  onOpen: () => void;
  onFrame: (f: SseFrame) => void;
  onBytes: () => void;
}

// One streaming GET. Resolves when the server ends the body; rejects with SseHttpError for a non-200
// and with an AbortError when the signal aborts.
const noop = (): void => undefined;

export async function connectSse(opts: ConnectSseOptions): Promise<void> {
  const { signal } = opts;
  // A fetchFn may ignore the signal, so the signal is checked here as well.
  if (signal.aborted) throw abortError();

  // The abort handling exists before fetchFn is called: the race below rejects on abort even when
  // fetchFn never settles, and the listener cancels the body or the reader as soon as one exists.
  let rejectAbort: (error: Error) => void = noop;
  const abortPromise = new Promise<never>((_resolve, reject) => {
    rejectAbort = reject;
  });
  abortPromise.catch(noop); // handled even after nothing races against it any more
  let activeBody: ReadableStream<Uint8Array> | null = null;
  let activeReader: ReadableStreamDefaultReader<Uint8Array> | null = null;
  const onAbort = (): void => {
    rejectAbort(abortError());
    if (activeReader !== null) void activeReader.cancel().catch(noop);
    else if (activeBody !== null) void activeBody.cancel().catch(noop);
  };
  signal.addEventListener('abort', onAbort);

  try {
    const headers: Record<string, string> = {
      Authorization: `Bearer ${opts.token}`,
      Accept: 'text/event-stream',
    };
    if (opts.lastEventId !== null) headers['Last-Event-ID'] = opts.lastEventId;

    const fetched = opts.fetchFn(opts.url, { headers, signal });
    let response: Response;
    try {
      response = await Promise.race([fetched, abortPromise]);
    } catch (error) {
      // An abort may win the race while fetchFn settles later; its body must not leak.
      fetched.then((late) => {
        void late.body?.cancel().catch(noop);
      }, noop);
      throw error;
    }

    const body = response.body;
    activeBody = body;
    let reader: ReadableStreamDefaultReader<Uint8Array> | null = null;
    try {
      if (signal.aborted) throw abortError();
      if (response.status !== 200) {
        throw new SseHttpError(response.status, parseRetryAfter(response.headers.get('Retry-After')));
      }

      opts.onOpen();
      if (signal.aborted) throw abortError();
      if (body === null) return;

      reader = body.getReader();
      activeReader = reader;
      const decoder = new TextDecoder();
      const parser = createSseParser(opts.onFrame);
      for (;;) {
        const result = await reader.read();
        // A read cancelled by an abort reports done, so the signal decides the outcome here.
        if (signal.aborted) throw abortError();
        if (result.done) break;
        opts.onBytes();
        parser.push(decoder.decode(result.value, { stream: true }));
      }
      parser.push(decoder.decode());
    } catch (error) {
      if (signal.aborted) throw abortError();
      throw error;
    } finally {
      if (reader !== null) {
        void reader.cancel().catch(noop);
        reader.releaseLock();
      } else if (body !== null) {
        void body.cancel().catch(noop);
      }
    }
  } finally {
    signal.removeEventListener('abort', onAbort);
  }
}
