// The one push-stream client of the page (H-031): server-sent events over fetch, not `EventSource`, because the browser
// hides the `:keep-alive` comments the server writes and a silently dead connection could not be told from a quiet one.
//
// - A tab holds at most one stream. Subscriptions form a stack: the newest one is connected, the ones below wait (and
//   resume from their last event id when they are on top again).
// - A hidden tab closes its stream; when it is visible again the stream opens at once and its first event is the
//   current state.
// - A failed or ended connection is retried after 1 s, 2 s, 4 s ... capped at 30 s. A connection that delivered an
//   event starts the delay at 1 s again.
// - Nothing received for DEAD_AFTER (not even a comment; the server writes one every 10 s) means the connection is dead:
//   it is closed and replaced. Worst case after a backend restart: 30 s delay plus the connect, inside the 35 s goal.

export const DELAY_FIRST = 1000;
export const DELAY_MAX = 30000;
export const DEAD_AFTER = 25000;

export interface Subscription {
  /** The stream's URL. After a reconnect `Last-Event-ID` carries the id of the last event received. */
  url: string;
  /** Handlers by event name; `data` is the parsed JSON body of the event. */
  on: Record<string, (data: unknown) => void>;
  /** Event names after which the server closes the stream for good: the client closes it too and never reconnects. */
  end?: string[];
}

interface Entry {
  sub: Subscription;
  lastId: string;
  ended: boolean;
}

const stack: Entry[] = [];
let current: { entry: Entry; abort: AbortController } | undefined;
let retry: ReturnType<typeof setTimeout> | undefined;
let failures = 0;
let listening = false;

const hidden = (): boolean => typeof document !== "undefined" && document.hidden;

/** The delay before retry number `failures` (0 is the first): 1 s, 2 s, 4 s, ... up to 30 s. */
export const backoff = (n: number): number => Math.min(DELAY_FIRST * 2 ** n, DELAY_MAX);

/** Start a stream; stops it again with the returned function. The newest subscription is the one connected. */
export function subscribe(sub: Subscription): () => void {
  const entry: Entry = { sub, lastId: "", ended: false };
  if (!listening && typeof document !== "undefined") {
    listening = true;
    document.addEventListener("visibilitychange", () => (hidden() ? disconnect() : reconnectNow()));
  }
  stack.push(entry);
  reconnectNow();
  return () => {
    const i = stack.indexOf(entry);
    if (i < 0) return;
    stack.splice(i, 1);
    if (current?.entry === entry) reconnectNow();
  };
}

function disconnect(): void {
  clearTimeout(retry);
  retry = undefined;
  current?.abort.abort();
  current = undefined;
}

/** Close what is open and connect the newest subscription at once (a new subscription, a tab that is visible again). */
function reconnectNow(): void {
  disconnect();
  failures = 0;
  connect();
}

function connect(): void {
  const entry = stack[stack.length - 1];
  if (!entry || entry.ended || hidden()) return;
  const abort = new AbortController();
  current = { entry, abort };
  void read(entry, abort);
}

function scheduleRetry(abort: AbortController): void {
  if (current?.abort !== abort) return; // replaced or closed meanwhile
  abort.abort();
  current = undefined;
  clearTimeout(retry);
  retry = setTimeout(connect, backoff(failures));
  failures += 1;
}

async function read(entry: Entry, abort: AbortController): Promise<void> {
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  const alive = (): void => {
    clearTimeout(watchdog);
    watchdog = setTimeout(() => scheduleRetry(abort), DEAD_AFTER);
  };
  try {
    alive();
    const headers: Record<string, string> = { Accept: "text/event-stream" };
    if (entry.lastId) headers["Last-Event-ID"] = entry.lastId;
    const r = await fetch(entry.sub.url, { headers, cache: "no-store", signal: abort.signal });
    if (!r.ok || !r.body) throw new Error(`${entry.sub.url}: HTTP ${r.status}`);
    const reader = r.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    let name = "message";
    let data: string[] = [];
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      alive();
      buffer += decoder.decode(value, { stream: true });
      let nl: number;
      while ((nl = buffer.search(/\r\n|\n|\r/)) >= 0) {
        const line = buffer.slice(0, nl);
        buffer = buffer.slice(nl + (buffer.startsWith("\r\n", nl) ? 2 : 1));
        if (line === "") { // a blank line ends the event
          if (data.length) {
            failures = 0;
            dispatch(entry, name, data.join("\n"));
            if (entry.ended) { clearTimeout(watchdog); abort.abort(); if (current?.abort === abort) current = undefined; return; }
          }
          name = "message";
          data = [];
        } else if (line.startsWith("event:")) name = line.slice(6).trim();
        else if (line.startsWith("data:")) data.push(line.slice(5).replace(/^ /, ""));
        else if (line.startsWith("id:")) entry.lastId = line.slice(3).trim();
        // other lines, and comments (":keep-alive"), only count as a sign of life (alive() above)
      }
    }
  } catch { /* aborted, refused or dropped: retried below */ }
  clearTimeout(watchdog);
  scheduleRetry(abort);
}

function dispatch(entry: Entry, name: string, raw: string): void {
  const handler = entry.sub.on[name];
  if (entry.sub.end?.includes(name)) entry.ended = true;
  if (!handler) return;
  try {
    handler(JSON.parse(raw));
  } catch (e) {
    console.error(`stream event ${name}:`, e);
  }
}
