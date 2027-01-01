// A mock of the backend that can hold a stream open, go silent, drop connections and be stopped and started again, which
// a fulfilled `page.route` cannot (it sends one body and ends). It serves the built frontend, the JSON of fixtures.ts
// and the push streams of docs/dashboard.md ("Push streams"): /api/stream/overview, /api/stream/log/<key>, the page
// streams /api/stream/tasks, /jobs, /briefs and /research, and the item streams /api/stream/{job,draft,run}/<key>.
import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { readFile } from "node:fs/promises";
import type { Socket } from "node:net";
import { dirname, extname, join, normalize, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { API, HOME_STATE } from "./fixtures";

const dist = join(resolve(dirname(fileURLToPath(import.meta.url)), ".."), "dist");
const TYPES: Record<string, string> = {
  ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
  ".woff2": "font/woff2", ".map": "application/json", ".svg": "image/svg+xml",
};

export const MEASURE_AFTER = 300; // ms

export interface LiveItem { key: string; title: string; what: string; repo: string; model: string; url: string; cancel: string | null; started: string }
interface LogLine { at: string; kind: string; text: string }
/** `key` is set on a log stream, `page` (the API path whose body each `state` event carries) on a page or item stream. */
interface Conn { res: ServerResponse; key?: string | undefined; page?: string | undefined; muted: boolean }

/** The page streams: stream name -> API path. */
const PAGE_STREAMS: Record<string, string> = { tasks: "/api/tasks", jobs: "/api/jobs-page", briefs: "/api/briefs", research: "/api/research" };

/** The API path behind a page or item stream; undefined for the overview and the logs. */
function pagePath(stream: string): string | undefined {
  const name = stream.slice("/api/stream/".length);
  return PAGE_STREAMS[name] ?? (/^(job|draft|run)\/[\w-]+$/.test(name) ? `/api/${name}` : undefined);
}

const liveItem = (n: number, what: string): LiveItem => ({
  key: `t${n}`, title: `inbox #${n}`, what, repo: "homelab", model: "claude-sonnet-5-5", url: `/task/${n}`,
  cancel: `/task/${n}/cancel`, started: new Date().toISOString(),
});
export { liveItem };

export class MockServer {
  private server: Server | undefined;
  private readonly sockets = new Set<Socket>();
  private readonly conns = new Set<Conn>();
  private port = 0;
  /** The `/api/live` body, and what a new overview stream starts with. */
  live: { items: ReturnType<typeof liveItem>[]; queued: number; activity: string; usage_limit?: object; forge?: object | null } = { items: [liveItem(274, "Add a visual regression baseline")], queued: 1, activity: "Claude is working" };
  /** The Home card's state: what a new overview stream starts with, sent as the `home` event. */
  home: Record<string, unknown> = HOME_STATE;
  /** Log lines by key ("t270"), and the keys that are finished. */
  readonly logs = new Map<string, LogLine[]>();
  readonly finished = new Set<string>();
  task: Record<string, unknown> = { ...(API["/api/tasks/270"] as object), refresh: true, status: "running", status_text: "running", log: undefined };
  /** The bodies of the page and item streams, by API path; change one with `setPage`. An item without a body is a 404. */
  readonly pages = new Map<string, unknown>(Object.values(PAGE_STREAMS).map((p) => [p, structuredClone(API[p])]));
  /** Stream requests answered with 503 while true (a backend that is down but whose port answers). */
  refuse = false;
  /** Requests for a stream (including refused ones), and the most streams open at once (measured shortly after a request). */
  attempts = 0;
  maxOpen = 0;
  keepAliveMs = 10_000;
  private keepAlive: ReturnType<typeof setInterval> | undefined;

  get url(): string { return `http://127.0.0.1:${this.port}`; }
  get open(): number { return this.conns.size; }

  async start(port = this.port): Promise<void> {
    this.server = createServer((req, res) => void this.handle(req, res));
    this.server.on("connection", (s) => { this.sockets.add(s); s.on("close", () => this.sockets.delete(s)); });
    await new Promise<void>((ok) => this.server?.listen(port, "127.0.0.1", ok));
    this.port = (this.server.address() as { port: number }).port;
    this.keepAlive = setInterval(() => { for (const c of this.conns) if (!c.muted) c.res.write(":keep-alive\n\n"); }, this.keepAliveMs);
  }

  /** Stop like a backend that goes down: every connection is cut and the port is free. */
  async stop(): Promise<void> {
    clearInterval(this.keepAlive);
    this.dropConnections();
    const server = this.server;
    this.server = undefined;
    if (server) await new Promise<void>((ok) => { server.close(() => ok()); server.closeAllConnections(); });
  }

  /** Cut every connection; the server keeps running. */
  dropConnections(): void {
    for (const s of this.sockets) s.destroy();
    this.conns.clear();
  }

  /** The open streams stop sending anything, not even keep-alives, but stay open: a connection that died silently. */
  silenceOpenStreams(): void { for (const c of this.conns) c.muted = true; }

  setLive(live: typeof this.live): void {
    this.live = live;
    for (const c of this.conns) if (!c.muted && !c.key && !c.page) this.sse(c, "state", live);
  }

  /** Change the data of a page or item (by API path) and push it to its open streams. */
  setPage(path: string, body: unknown): void {
    this.pages.set(path, body);
    for (const c of this.conns) if (!c.muted && c.page === path) this.sse(c, "state", body);
  }

  /** An item is deleted: its streams get `gone` and close. */
  deletePage(path: string): void {
    this.pages.delete(path);
    for (const c of [...this.conns]) if (c.page === path) { this.sse(c, "gone", {}); c.res.end(); }
  }

  /** The home state changes: every open overview stream gets a `home` event (and no `state` event). */
  setHome(home: Record<string, unknown>): void {
    this.home = home;
    for (const c of this.conns) if (!c.muted && !c.key && !c.page) this.sse(c, "home", home);
  }

  log(key: string): LogLine[] {
    let lines = this.logs.get(key);
    if (!lines) this.logs.set(key, (lines = []));
    return lines;
  }

  appendLog(key: string, text: string): void {
    const lines = this.log(key);
    lines.push({ at: new Date().toISOString(), kind: "info", text });
    for (const c of this.conns) if (!c.muted && c.key === key) this.sse(c, "lines", { lines: [lines[lines.length - 1]], next: lines.length }, lines.length);
  }

  /** The data of the task or run a log belongs to: the `detail` of its `done` event. */
  private detail(key: string): unknown { return key.startsWith("r") ? this.pages.get(`/api/run/${key.slice(1)}`) : this.task; }

  /** The task (or the run, whose final data is set with `setPage`) ends: `done` goes out and the log streams close. */
  finish(key: string): void {
    this.finished.add(key);
    if (key.startsWith("t")) this.task = { ...this.task, status: "done", status_text: "done", refresh: false, ended: new Date().toISOString() };
    for (const c of [...this.conns]) {
      if (c.key !== key || c.muted) continue;
      this.sse(c, "done", { next: this.log(key).length, done: true, detail: this.detail(key) }, this.log(key).length);
      c.res.end();
    }
  }

  private sse(c: Conn, event: string, data: unknown, id?: number): void {
    c.res.write(`${id === undefined ? "" : `id: ${id}\n`}event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
  }

  private async handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    const path = decodeURIComponent(new URL(req.url ?? "/", "http://x").pathname);
    if (path.startsWith("/api/stream/")) return this.stream(path, req, res);
    if (path.startsWith("/api/")) {
      const body = path === "/api/home/state" ? this.home : path === "/api/live" ? this.live : path === "/api/tasks/270" ? this.task : this.pages.has(path) ? this.pages.get(path) : API[path];
      res.writeHead(body === undefined ? 404 : 200, { "content-type": "application/json", "cache-control": "no-store" });
      res.end(JSON.stringify(body ?? { error: "no fixture" }));
      return;
    }
    const rel = path.startsWith("/app/") ? path.slice(4) : "/index.html";
    const file = normalize(join(dist, rel));
    try {
      if (!file.startsWith(dist)) throw new Error("outside dist");
      const body = await readFile(file);
      res.writeHead(200, { "content-type": TYPES[extname(file)] ?? "application/octet-stream" }).end(body);
    } catch {
      res.writeHead(404).end("not found");
    }
  }

  private stream(path: string, req: IncomingMessage, res: ServerResponse): void {
    this.attempts += 1;
    if (this.refuse) { res.writeHead(503).end(); return; }
    const page = pagePath(path);
    if (page && !this.pages.has(page)) { res.writeHead(404).end(); return; }
    res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-store" });
    const log = /^\/api\/stream\/log\/(f1|[tr]\d+)$/.exec(path);
    const conn: Conn = { res, key: log?.[1], page, muted: false };
    this.conns.add(conn);
    res.on("close", () => this.conns.delete(conn));
    // Measured after a grace period: the close of a stream the client just replaced may reach the server a moment late.
    setTimeout(() => { this.maxOpen = Math.max(this.maxOpen, this.conns.size); }, MEASURE_AFTER);
    if (log) {
      const from = Number(req.headers["last-event-id"] ?? 0) || 0;
      const key = log[1] as string;
      const lines = this.log(key);
      if (lines.length > from) this.sse(conn, "lines", { lines: lines.slice(from), next: lines.length }, lines.length);
      if (this.finished.has(key)) {
        this.sse(conn, "done", { next: lines.length, done: true, detail: this.detail(key) }, lines.length);
        res.end();
      }
    } else if (page) {
      this.sse(conn, "state", this.pages.get(page));
    } else if (path === "/api/stream/overview") {
      this.sse(conn, "home", this.home);
      this.sse(conn, "state", this.live);
    } else {
      res.end();
    }
  }
}

export async function startMock(): Promise<MockServer> {
  const mock = new MockServer();
  await mock.start(0);
  return mock;
}
