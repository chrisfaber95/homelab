// A tiny static server for the visual tests: the built frontend (dist/) under /app/, the stylesheet and fonts under
// /static/ and, for every other path, dist/index.html (the pages are client-side routed; the backend does the same).
// /static/ is read from the backend's ui-web folder; when a later change moves the styles into dist/, it falls back
// to dist/. The API is not served: the tests mock it.
import { createServer } from "node:http";
import { readFile } from "node:fs/promises";
import { dirname, extname, join, normalize, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const dist = join(root, "dist");
const uiWeb = join(root, "..", "backend", "src", "main", "ui-web");
const port = Number(process.env.E2E_PORT ?? 4173);
const TYPES = {
  ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8",
  ".woff2": "font/woff2", ".map": "application/json", ".svg": "image/svg+xml",
};

async function read(base, rel) {
  const file = normalize(join(base, rel));
  if (!file.startsWith(base)) return null;
  try { return { file, body: await readFile(file) }; } catch { return null; }
}

createServer(async (req, res) => {
  const path = decodeURIComponent(new URL(req.url ?? "/", "http://x").pathname);
  let hit = null;
  if (path.startsWith("/app/")) hit = await read(dist, path.slice(4));
  else if (path.startsWith("/static/")) hit = (await read(uiWeb, path.slice(7))) ?? (await read(dist, path.slice(7)));
  else if (!path.startsWith("/api/")) hit = await read(dist, "/index.html");
  if (!hit) {
    res.writeHead(404, { "content-type": "text/plain" }).end("not found");
    return;
  }
  res.writeHead(200, { "content-type": TYPES[extname(hit.file)] ?? "application/octet-stream" }).end(hit.body);
}).listen(port, "127.0.0.1", () => console.log(`e2e server on http://127.0.0.1:${port}`));
