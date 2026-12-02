import { el } from "./dom";
import { subscribe } from "./stream";

const clock = (iso: string): string =>
  new Date(iso).toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit", second: "2-digit" });

interface LogLine { at: string; kind: string; text: string }

/** One log panel: shows the lines pushed on GET /api/stream/log/<key>, until the run is done. */
export class LogView {
  private next = 0;
  private unsubscribe: (() => void) | undefined;
  private empty: HTMLElement | null = null;

  /** `onDone` gets the final page data of the task or run (the `detail` of the `done` event, or null). */
  constructor(private readonly key: string, private readonly box: HTMLElement,
    private readonly onDone?: (detail: unknown) => void) {}

  start(): void {
    if (this.unsubscribe) return;
    if (!this.next) {
      this.empty = el("div", { class: "log-end", text: "No lines yet." });
      this.box.append(this.empty);
    }
    this.unsubscribe = subscribe({
      url: `/api/stream/log/${this.key}`,
      end: ["done", "error"],
      on: {
        lines: (d) => this.lines(d as { lines: LogLine[]; next: number }),
        done: (d) => {
          const { detail } = d as { detail?: unknown };
          this.finish("Done.");
          this.onDone?.(detail ?? null);
        },
        error: () => this.finish("Could not read the log."),
      },
    });
  }

  stop(): void {
    this.unsubscribe?.();
    this.unsubscribe = undefined;
  }

  /** Append the lines not shown yet: the stream resumes from the last id, and this guards the rest. */
  private lines(d: { lines: LogLine[]; next: number }): void {
    if (d.next <= this.next) return;
    const fresh = d.lines.slice(Math.max(0, d.lines.length - (d.next - this.next)));
    const atBottom = this.box.scrollHeight - this.box.scrollTop - this.box.clientHeight < 24;
    this.empty?.remove();
    this.empty = null;
    for (const line of fresh) {
      this.box.append(el("div", { class: `k-${line.kind}` },
        el("time", { datetime: line.at, text: clock(line.at) }), line.text));
    }
    this.next = d.next;
    if (atBottom) this.box.scrollTop = this.box.scrollHeight;
  }

  private finish(text: string): void {
    this.empty?.remove();
    this.empty = null;
    this.box.append(el("div", { class: "log-end", text }));
    this.stop();
  }
}
