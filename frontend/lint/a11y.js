// Accessibility rules for elements built with `el("tag", { attributes }, ...children)` from src/dom.ts. The usual
// plugins only read JSX or HTML, which this page does not use, so they would pass everything.

const CONTROLS = new Set(["input", "select", "textarea"]);
const ROLES = new Set(["alert", "alertdialog", "checkbox", "dialog", "group", "img", "link", "list", "listitem", "log",
  "main", "menu", "menuitem", "navigation", "none", "option", "presentation", "progressbar", "radio", "radiogroup",
  "region", "search", "status", "switch", "tab", "table", "tablist", "tabpanel", "timer", "tooltip"]);
const ARIA = new Set(["atomic", "autocomplete", "busy", "checked", "controls", "current", "describedby", "details",
  "disabled", "expanded", "haspopup", "hidden", "invalid", "keyshortcuts", "label", "labelledby", "live", "modal",
  "multiselectable", "orientation", "owns", "placeholder", "posinset", "pressed", "readonly", "relevant", "required",
  "roledescription", "selected", "setsize", "sort", "valuemax", "valuemin", "valuenow", "valuetext"]
  .map((name) => `aria-${name}`));

const isEl = (node) => node?.type === "CallExpression" && node.callee.type === "Identifier" && node.callee.name === "el";
const tagOf = (call) => (call.arguments[0]?.type === "Literal" ? call.arguments[0].value : undefined);

/** The attribute objects of a call: `{...}`, and both branches of `cond ? {...} : {...}`. */
function attributeSets(call) {
  const given = call.arguments[1];
  if (given?.type === "ObjectExpression") return [given];
  if (given?.type !== "ConditionalExpression") return [];
  return [given.consequent, given.alternate].filter((set) => set.type === "ObjectExpression");
}

const keyOf = (property) => (property.type === "Property" ? property.key.name ?? property.key.value : undefined);
const attribute = (set, name) => set.properties.find((property) => keyOf(property) === name);
const literal = (property) => (property?.value.type === "Literal" ? property.value.value : undefined);

/** The name a call is assigned to (`const box = el(...) as HTMLInputElement`), if any. */
function variableOf(call) {
  let node = call.parent;
  while (node && /^TS(As|Satisfies|NonNull)/.test(node.type)) node = node.parent;
  return node?.type === "VariableDeclarator" && node.id.type === "Identifier" ? node.id.name : undefined;
}

function insideLabel(call) {
  for (let node = call.parent; node; node = node.parent) if (isEl(node) && tagOf(node) === "label") return true;
  return false;
}

/** A field needs a name for screen readers: a label around it, a label `for` its id, or aria-label. A placeholder is none. */
const controlLabel = {
  create(context) {
    const fields = [];
    const labelled = { ids: new Set(), names: new Set() };
    const named = (call) => {
      const set = attributeSets(call)[0];
      if (set && (literal(attribute(set, "type")) === "hidden" || attribute(set, "aria-label") || attribute(set, "aria-labelledby"))) return true;
      const id = set && literal(attribute(set, "id"));
      return insideLabel(call) || labelled.ids.has(id) || labelled.names.has(variableOf(call));
    };
    return {
      CallExpression(node) {
        if (!isEl(node)) return;
        if (CONTROLS.has(tagOf(node))) fields.push(node);
        if (tagOf(node) !== "label") return;
        for (const set of attributeSets(node)) labelled.ids.add(literal(attribute(set, "for")));
        labelled.ids.delete(undefined);
        for (const child of node.arguments.slice(2)) if (child.type === "Identifier") labelled.names.add(child.name);
      },
      "Program:exit"() {
        for (const node of fields) {
          if (!named(node)) context.report({ node, message: `This ${tagOf(node)} has no label: put it in a label, give it an id with a label for it, or an aria-label.` });
        }
      },
    };
  },
};

/** A button or link needs text, a child or an aria-label; an image needs an alt. */
const elementName = {
  create(context) {
    return {
      CallExpression(node) {
        if (!isEl(node)) return;
        const tag = tagOf(node);
        const sets = attributeSets(node);
        const has = (...names) => sets.length > 0 && sets.every((set) => names.some((name) => attribute(set, name)));
        if ((tag === "button" || tag === "a") && node.arguments.length < 3 && !has("text", "aria-label")) {
          context.report({ node, message: `This ${tag === "a" ? "link" : "button"} has no text: a screen reader cannot name it.` });
        }
        if (tag === "img" && !has("alt")) context.report({ node, message: "This image has no alt text." });
      },
    };
  },
};

/** A misspelt role or aria attribute does nothing, silently; a positive tabindex breaks the order of the page. */
const validAria = {
  create(context) {
    return {
      CallExpression(node) {
        if (!isEl(node)) return;
        for (const set of attributeSets(node)) {
          for (const property of set.properties) {
            const name = String(keyOf(property));
            if (name.startsWith("aria-") && !ARIA.has(name)) context.report({ node: property, message: `${name} is not an aria attribute.` });
            if (name === "role" && literal(property) !== undefined && !ROLES.has(literal(property))) {
              context.report({ node: property, message: `"${literal(property)}" is not a role this page knows.` });
            }
            if (name === "tabindex" && Number(literal(property)) > 0) context.report({ node: property, message: "A positive tabindex breaks the tab order." });
          }
        }
      },
    };
  },
};

export default {
  meta: { name: "page-a11y" },
  rules: { "control-label": controlLabel, "element-name": elementName, "valid-aria": validAria },
};
