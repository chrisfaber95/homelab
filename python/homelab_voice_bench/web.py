"""HTTP calls to the services that are measured."""
import json
import urllib.error
import urllib.request


def http(method, url, body=None, headers=None, timeout=300):
    """(status, body), also when the status is an error."""
    req = urllib.request.Request(url, data=body, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def post_json(url, obj, timeout=300):
    status, data = http("POST", url, json.dumps(obj).encode(), {"Content-Type": "application/json"}, timeout)
    if status != 200:
        raise RuntimeError(f"{url}: HTTP {status}: {data[:200]!r}")
    return data


def answers(url, timeout=2):
    try:
        return http("GET", url, timeout=timeout)[0] == 200
    except OSError:
        return False
