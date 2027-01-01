export type Child = Node | string | null | undefined | false;

/** Small element builder: `class`, `text` and every other key as an attribute. */
export function el(tag: string, attrs: Record<string, string> = {}, ...kids: Child[]): HTMLElement {
  const n = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === "class") n.className = v;
    else if (k === "text") n.textContent = v;
    else n.setAttribute(k, v);
  }
  for (const k of kids) if (k) n.append(k);
  return n;
}

/** `<div class="row-meta">` with one span per non-empty part. */
export function meta(...parts: Child[]): HTMLElement {
  return el("div", { class: "row-meta" }, ...parts.filter(Boolean).map((p) => el("span", {}, p)));
}

/**
 * Update a list in place (H-031): the keyed rows sit directly before `end`, a comment node that marks the list's end.
 * A row whose data did not change keeps its DOM node; only new, changed and removed rows are touched, so scroll position,
 * focus and anything typed or opened elsewhere on the page survive. `none` shows when `items` is empty.
 */
export function reconcile<T>(end: Node, items: T[], key: (t: T) => string, build: (t: T) => HTMLElement, none?: HTMLElement): void {
  const parent = end.parentNode;
  if (!parent) return;
  const old = new Map<string, HTMLElement>();
  for (let n = end.previousSibling; n instanceof HTMLElement && n.dataset.key !== undefined; n = n.previousSibling) {
    old.set(n.dataset.key, n);
  }
  const wanted: [string, string, () => HTMLElement][] = items.length || !none
    ? items.map((t) => [key(t), JSON.stringify(t), () => build(t)])
    : [["\0none", none.textContent ?? "", () => none.cloneNode(true) as HTMLElement]];
  // Gone rows go first and a changed row is replaced where it stands, so its neighbours never move: moving a node takes
  // the focus out of it.
  const keys = new Set(wanted.map(([k]) => k));
  for (const [k, node] of old) if (!keys.has(k)) node.remove();
  let next: Node = end;
  for (let i = wanted.length - 1; i >= 0; i--) { // from the back, so each row goes before the one after it
    const [k, sig, make] = wanted[i] as [string, string, () => HTMLElement];
    const had = old.get(k);
    let node = had;
    if (!node || node.dataset.sig !== sig) {
      node = make();
      node.dataset.key = k;
      node.dataset.sig = sig;
      had?.replaceWith(node);
    }
    if (node.nextSibling !== next) parent.insertBefore(node, next);
    next = node;
  }
}

/** One piece of a page, drawn again only when its `data` changed. Without data it is drawn once. */
export interface Part { key: string; data?: unknown; build: () => HTMLElement }

/** A page made of parts, updated in place by `reconcile`; returns the function that shows a new state. */
export function partsOf(main: HTMLElement): (parts: (Part | null)[]) => void {
  const end = listEnd();
  main.replaceChildren(end);
  return (parts) => reconcile(end, parts.filter((p) => p !== null), (p) => p.key, (p) => p.build());
}

/** A list's end marker: put it in the page after the heading, then call `reconcile` on it. */
export const listEnd = (): Comment => document.createComment("list");
