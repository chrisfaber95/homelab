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
  const keep = new Set<Node>();
  let next: Node = end;
  for (let i = wanted.length - 1; i >= 0; i--) { // from the back, so each row goes before the one after it
    const [k, sig, make] = wanted[i] as [string, string, () => HTMLElement];
    let node = old.get(k);
    if (!node || node.dataset.sig !== sig) {
      node = make();
      node.dataset.key = k;
      node.dataset.sig = sig;
    }
    keep.add(node);
    if (node.nextSibling !== next) parent.insertBefore(node, next);
    next = node;
  }
  for (const node of old.values()) if (!keep.has(node)) node.remove();
}

/** A list's end marker: put it in the page after the heading, then call `reconcile` on it. */
export const listEnd = (): Comment => document.createComment("list");
