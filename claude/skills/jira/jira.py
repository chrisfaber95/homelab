#!/usr/bin/env python3
"""Small Jira Cloud client for Claude sessions on the box (skill `jira`). Standard library only.

Credentials: ~/.config/jira/env (JIRA_SITE, JIRA_EMAIL, optional JIRA_PROJECT, JIRA_BOARD) and ~/.config/jira/token.
The token is never printed. Run with `python3 -I jira.py <command> --help` for each command's options.
"""
import argparse, base64, json, pathlib, re, sys, urllib.error, urllib.parse, urllib.request

CONF = pathlib.Path.home() / '.config/jira'


def load_conf():
    try:
        env = dict(l.split('=', 1) for l in (CONF / 'env').read_text().split('\n') if '=' in l)
        token = (CONF / 'token').read_text().strip()
    except FileNotFoundError as e:
        sys.exit(f'Missing {e.filename}: Chris has to install the Jira credentials (see SKILL.md, "Credentials").')
    for k in ('JIRA_SITE', 'JIRA_EMAIL'):
        if not env.get(k):
            sys.exit(f'{k} is missing in {CONF / "env"}.')
    env['AUTH'] = base64.b64encode(f"{env['JIRA_EMAIL']}:{token}".encode()).decode()
    return env


C = None


def api(method, path, body=None, ok404=False):
    req = urllib.request.Request(C['JIRA_SITE'].rstrip('/') + path, method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={'Authorization': 'Basic ' + C['AUTH'], 'Accept': 'application/json',
                                          'Content-Type': 'application/json'})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            t = r.read()
            return json.loads(t) if t else None
    except urllib.error.HTTPError as e:
        if ok404 and e.code == 404:
            return None
        msg = e.read().decode(errors='replace')[:800]
        hint = {401: ' (login refused: token revoked or wrong email in ~/.config/jira/env; ask Chris)',
                403: ' (no permission for this action)'}.get(e.code, '')
        sys.exit(f'{method} {path} -> HTTP {e.code}{hint}: {msg}')


# ---------- Atlassian Document Format (descriptions, comments)

def adf(text):
    """Plain text -> ADF. Blank line = new paragraph, `x` = code mark, lines starting '- ' = bullet list,
    lines starting '1. ', '2. ' ... = numbered list."""
    def inline(s):
        out = []
        for i, part in enumerate(re.split(r'`([^`]*)`', s)):
            if part:
                n = {'type': 'text', 'text': part}
                if i % 2:
                    n['marks'] = [{'type': 'code'}]
                out.append(n)
        return out or [{'type': 'text', 'text': ' '}]
    content = []
    for block in re.split(r'\n\s*\n', (text or '').strip()):
        lines = block.split('\n')
        if all(re.match(r'\d+\. ', l) for l in lines):
            content.append({'type': 'orderedList', 'content': [
                {'type': 'listItem', 'content': [{'type': 'paragraph', 'content': inline(l.split('. ', 1)[1])}]}
                for l in lines]})
        elif all(l.startswith('- ') for l in lines):
            content.append({'type': 'bulletList', 'content': [
                {'type': 'listItem', 'content': [{'type': 'paragraph', 'content': inline(l[2:])}]} for l in lines]})
        elif block.strip():
            content.append({'type': 'paragraph', 'content': inline(' '.join(lines))})
    return {'type': 'doc', 'version': 1, 'content': content}


def adf_text(node):
    if not node:
        return ''
    if node.get('type') == 'text':
        t = node.get('text', '')
        return f'`{t}`' if any(m.get('type') == 'code' for m in node.get('marks', [])) else t
    parts = [adf_text(c) for c in node.get('content', [])]
    if node.get('type') in ('paragraph', 'heading'):
        return ''.join(parts) + '\n'
    if node.get('type') == 'orderedList':
        return ''.join(f'{n}. {p}' for n, p in enumerate(parts, 1)) + '\n'
    if node.get('type') == 'bulletList':
        return ''.join('- ' + p for p in parts) + '\n'
    return ''.join(parts)


# ---------- helpers

def search(jql, fields='summary,issuetype,status,parent,labels'):
    out, token = [], None
    while True:
        q = {'jql': jql, 'fields': fields, 'maxResults': 100}
        if token:
            q['nextPageToken'] = token
        r = api('GET', '/rest/api/3/search/jql?' + urllib.parse.urlencode(q))
        out += r.get('issues', [])
        token = r.get('nextPageToken')
        if not token or r.get('isLast'):
            return out


def board():
    return int(C.get('JIRA_BOARD') or 1)


def sprints(states='active,future'):
    out, start = [], 0
    while True:
        r = api('GET', f'/rest/agile/1.0/board/{board()}/sprint?state={states}&startAt={start}&maxResults=50')
        out += r['values']
        if r.get('isLast', True):
            return out
        start += len(r['values'])


def sprint_add(sid, keys):
    for i in range(0, len(keys), 50):
        api('POST', f'/rest/agile/1.0/sprint/{sid}/issue', {'issues': keys[i:i + 50]})


def create_issue(project, itype, summary, desc=None, parent=None, labels=()):
    f = {'project': {'key': project}, 'issuetype': {'name': itype}, 'summary': summary[:255], 'labels': list(labels)}
    if desc:
        f['description'] = adf(desc)
    if parent:
        f['parent'] = {'key': parent}
    return api('POST', '/rest/api/3/issue', {'fields': f})['key']


def line(i):
    f = i['fields']
    par = (f.get('parent') or {}).get('key') or '-'
    return f"{i['key']:<10} {f['issuetype']['name']:<7} {f['status']['name']:<12} parent={par:<9} {f['summary']}"


# ---------- commands

def cmd_whoami(a):
    me = api('GET', '/rest/api/3/myself')
    print(me['displayName'], me['accountId'])


def cmd_search(a):
    for i in search(a.jql):
        print(line(i))


def cmd_get(a):
    i = api('GET', f'/rest/api/3/issue/{a.key}?fields=summary,issuetype,status,parent,labels,description,customfield_10020')
    f = i['fields']
    print(line(i))
    print('labels:', ', '.join(f.get('labels') or []) or '-')
    sp = f.get('customfield_10020') or []
    print('sprint:', ', '.join(f"{s['name']} ({s['state']}, id {s['id']})" for s in sp) or '-')
    print('\n' + adf_text(f.get('description')).strip())
    for t in api('GET', f'/rest/api/3/issue/{a.key}/transitions')['transitions']:
        print(f"transition: {t['name']} -> {t['to']['name']}")


def cmd_create(a):
    key = create_issue(a.project, a.type, a.summary, a.desc, a.parent, a.label or [])
    if a.sprint:
        sprint_add(a.sprint, [key])
    print(key)


def cmd_edit(a):
    f, upd = {}, {}
    if a.summary:
        f['summary'] = a.summary[:255]
    if a.desc is not None:
        f['description'] = adf(a.desc)
    if a.parent:
        f['parent'] = {'key': a.parent}
    labels = [{'add': l} for l in a.add_label or []] + [{'remove': l} for l in a.remove_label or []]
    if labels:
        upd['labels'] = labels
    if not f and not upd and not a.sprint:
        sys.exit('Nothing to change.')
    if f or upd:
        api('PUT', f'/rest/api/3/issue/{a.key}', {'fields': f, 'update': upd})
    if a.sprint:
        sprint_add(a.sprint, [a.key])
    print('edited', a.key)


def cmd_transition(a):
    ts = api('GET', f'/rest/api/3/issue/{a.key}/transitions')['transitions']
    t = next((t for t in ts if a.to.lower() in (t['name'].lower(), t['to']['name'].lower())), None)
    if not t:
        sys.exit(f"No transition to '{a.to}'. Possible: " + ', '.join(t['to']['name'] for t in ts))
    api('POST', f'/rest/api/3/issue/{a.key}/transitions', {'transition': {'id': t['id']}})
    print(a.key, '->', t['to']['name'])


def cmd_comment(a):
    api('POST', f'/rest/api/3/issue/{a.key}/comment', {'body': adf(a.text)})
    print('commented on', a.key)


def cmd_sprints(a):
    for s in sprints('active,future,closed' if a.all else 'active,future'):
        n = api('GET', f"/rest/agile/1.0/sprint/{s['id']}/issue?maxResults=0")['total']
        print(f"{s['id']:<5} {s['state']:<7} {n:>3} issues  {s['name']}")


def cmd_sprint_create(a):
    s = api('POST', '/rest/agile/1.0/sprint', {'name': a.name, 'originBoardId': board(), 'goal': a.goal or ''})
    print(s['id'], s['name'])


def cmd_sprint_edit(a):
    body = {k: v for k, v in (('name', a.name), ('goal', a.goal), ('startDate', a.start), ('endDate', a.end)) if v}
    if not body:
        sys.exit('Nothing to change.')
    s = api('POST', f'/rest/agile/1.0/sprint/{a.sprint}', body)
    print(s['id'], s['state'], s['name'], s.get('startDate', '-'), s.get('endDate', '-'))


def cmd_sprint_move_before(a):
    """Board order of future sprints: swap step by step until SPRINT sits just before TARGET."""
    order = [s['id'] for s in sprints('future')]
    if a.sprint not in order or a.target not in order:
        sys.exit('Both sprints must be future sprints of the board.')
    while order.index(a.sprint) > order.index(a.target):
        i = order.index(a.sprint)
        api('POST', f'/rest/agile/1.0/sprint/{a.sprint}/swap', {'sprintToSwapWith': order[i - 1]})
        order[i - 1], order[i] = order[i], order[i - 1]
    print('order:', ' '.join(map(str, order)))


def cmd_sprint_add(a):
    sprint_add(a.sprint, a.keys)
    print('added', len(a.keys), 'issues to sprint', a.sprint)


# ---------- spec sync (Lap Journal Lab and any spec in the same shape)

def short(text, n=150):
    t = text.replace('`', '').strip()
    if re.match(r'❔\s*Only Chris can check:', t):  # leading marker: keep who checks, in the title
        t = 'Chris checks: ' + re.sub(r'^❔\s*Only Chris can check:\s*', '', t)
    t = re.sub(r'\s*❔\s*(Only|only) Chris can (check|judge)[^:.]*[:.]?\s*', ' ', t).strip()
    if len(t) <= n:
        return t
    return t[:n].rsplit(' ', 1)[0].rstrip(',;:') + '…'


def parse_spec(md):
    """Milestones: '### M<n>: <title> (week <n>)' followed by '- [ ] criterion' lines."""
    out = []
    for m in re.finditer(r'^### (M(\d+)): (.*?) \((weeks? [\d to]+)\)\n(.*?)(?=^#{2,3} |\Z)', md, re.S | re.M):
        key, num, title, week, body = m.groups()
        crits = [c.strip() for c in re.findall(r'^- \[[ x]\] (.*)$', body, re.M)]
        intro = ' '.join(l.strip() for l in body.split('\n')
                         if l.strip() and not l.startswith('- [') and not l.startswith('Criteria that only Chris'))
        out.append({'key': key, 'num': int(num), 'summary': f'{key}: {title}', 'week': week, 'intro': intro,
                    'crits': [{'text': c, 'chris': '❔' in c} for c in crits]})
    return out


def cmd_sync_spec(a):
    spec = parse_spec(pathlib.Path(a.spec).read_text())
    if not spec:
        sys.exit('No milestones found: headings must look like "### M1: Title (week 1)".')
    lab = a.label
    issues = search(f'project = {a.project} AND labels = "{lab}"')
    epics = {i['fields']['summary']: i['key'] for i in issues if i['fields']['issuetype']['name'] == 'Epic'}
    tasks = {}
    for i in issues:
        p = (i['fields'].get('parent') or {}).get('key')
        if i['fields']['issuetype']['name'] != 'Epic':
            tasks.setdefault(p, {})[i['fields']['summary']] = i['key']
    sp = {s['name']: s for s in sprints()}
    plan, review = [], []
    for m in spec:
        ek = epics.get(m['summary'])
        if not ek:
            # epic renamed? match on the "M<n>:" prefix
            ek = next((k for s, k in epics.items() if s.startswith(m['key'] + ':')), None)
            if ek:
                review.append(f"{ek}: epic title in Jira differs from spec '{m['summary']}' (not renamed; use edit)")
        want = {short(c['text']): c for c in m['crits']}
        have = tasks.get(ek, {}) if ek else {}
        new = [s for s in want if s not in have]
        gone = [f'{k} {s}' for s, k in have.items() if s not in want]
        if not ek or new:
            plan.append((m, ek, [want[s] for s in new]))
        for g in gone:
            review.append(f'{g}  (under {m["key"]}: no matching criterion in the spec; changed or removed? not touched)')
    if not plan:
        print('Jira already has every milestone and criterion of the spec.')
    for m, ek, new in plan:
        print(f"{m['summary']}: {'epic ' + ek if ek else 'NEW epic'}, {len(new)} new task(s)")
        for c in new:
            print('   +', ('[chris-only] ' if c['chris'] else '') + short(c['text']))
    for r in review:
        print('review:', r)
    if a.dry_run or not plan:
        return
    for m, ek, new in plan:
        if not ek:
            ek = create_issue(a.project, 'Epic', m['summary'],
                              f"Lap Journal Lab, {m['key']} ({m['week']}). Source: SPEC.md, section 4.\n\n{m['intro']}\n\n"
                              'Done when every task under this epic is checked by running its check.', labels=[lab])
            print('created epic', ek, m['summary'])
        keys = []
        for c in new:
            k = create_issue(a.project, 'Task', short(c['text']),
                             f"{c['text']}\n\nSource: SPEC.md, section 4, {m['key']}.\n\n"
                             + ('Only Chris can check this one.' if c['chris'] else 'Tick only after running the check above.'),
                             ek, [lab] + (['chris-only'] if c['chris'] else []))
            keys.append(k)
            print('created task', k, short(c['text']))
        name = f"Lap Journal {m['key']} ({m['week']})"
        s = sp.get(name)
        if not s:
            s = api('POST', '/rest/agile/1.0/sprint', {'name': name, 'originBoardId': board(), 'goal': m['summary']})
            sp[name] = s
            print('created sprint', s['id'], name)
        if s['state'] == 'active' and not a.allow_active:
            print(f"Sprint '{name}' is active: new tasks left in the backlog (rerun with --allow-active after Chris agrees).")
        elif keys:
            sprint_add(s['id'], keys)
            print(f"added {len(keys)} task(s) to sprint {s['id']} {name}")


def main():
    global C
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest='cmd', required=True)
    conf_project = None
    try:
        conf_project = dict(l.split('=', 1) for l in (CONF / 'env').read_text().split('\n') if '=' in l).get('JIRA_PROJECT')
    except FileNotFoundError:
        pass
    proj = dict(default=conf_project or 'SCRUM', help='project key (default from JIRA_PROJECT, else SCRUM)')

    sub.add_parser('whoami', help='check the login').set_defaults(f=cmd_whoami)
    s = sub.add_parser('search', help='list issues for a JQL query'); s.add_argument('jql'); s.set_defaults(f=cmd_search)
    s = sub.add_parser('get', help='one issue with description, sprint and possible transitions'); s.add_argument('key'); s.set_defaults(f=cmd_get)
    s = sub.add_parser('create', help='create an issue')
    s.add_argument('--project', **proj); s.add_argument('--type', default='Task', help='Task, Story, Epic, Subtask')
    s.add_argument('--summary', required=True); s.add_argument('--desc', help='plain text; blank line = paragraph, `code`, "- " bullets')
    s.add_argument('--parent', help='epic key (or the task key for a Subtask)'); s.add_argument('--label', action='append')
    s.add_argument('--sprint', type=int, help='sprint id to add it to'); s.set_defaults(f=cmd_create)
    s = sub.add_parser('edit', help='change summary, description, parent, labels or sprint')
    s.add_argument('key'); s.add_argument('--summary'); s.add_argument('--desc'); s.add_argument('--parent')
    s.add_argument('--add-label', action='append'); s.add_argument('--remove-label', action='append')
    s.add_argument('--sprint', type=int); s.set_defaults(f=cmd_edit)
    s = sub.add_parser('transition', help='move to a status, e.g. "Done"'); s.add_argument('key'); s.add_argument('to'); s.set_defaults(f=cmd_transition)
    s = sub.add_parser('comment', help='add a comment'); s.add_argument('key'); s.add_argument('text'); s.set_defaults(f=cmd_comment)
    s = sub.add_parser('sprints', help='list sprints of the board with issue counts'); s.add_argument('--all', action='store_true'); s.set_defaults(f=cmd_sprints)
    s = sub.add_parser('sprint-create', help='create a future sprint'); s.add_argument('name'); s.add_argument('--goal'); s.set_defaults(f=cmd_sprint_create)
    s = sub.add_parser('sprint-edit', help='rename a sprint or set its goal and dates (ISO, e.g. 2026-12-14T09:00:00+01:00)')
    s.add_argument('sprint', type=int); s.add_argument('--name'); s.add_argument('--goal'); s.add_argument('--start'); s.add_argument('--end')
    s.set_defaults(f=cmd_sprint_edit)
    s = sub.add_parser('sprint-move-before', help='move a future sprint up the board, just before another one')
    s.add_argument('sprint', type=int); s.add_argument('target', type=int); s.set_defaults(f=cmd_sprint_move_before)
    s = sub.add_parser('sprint-add', help='move issues into a sprint'); s.add_argument('sprint', type=int); s.add_argument('keys', nargs='+'); s.set_defaults(f=cmd_sprint_add)
    s = sub.add_parser('sync-spec', help='add missing milestone epics, criterion tasks and sprints from a spec')
    s.add_argument('spec'); s.add_argument('--project', **proj); s.add_argument('--label', default='lap-journal')
    s.add_argument('--dry-run', action='store_true'); s.add_argument('--allow-active', action='store_true')
    s.set_defaults(f=cmd_sync_spec)
    a = p.parse_args()
    C = load_conf()
    a.f(a)


if __name__ == '__main__':
    main()
