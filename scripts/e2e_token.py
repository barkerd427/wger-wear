#!/usr/bin/env python3
"""Signs a test user in on a LOCAL wger dev stack with the device grant (client `wger-wear`) and prints
the access token on stdout (nothing else). For scripts/emulator-tests.sh only; never point it at a real
server. Reads the password from the env var named by WGER_E2E_PASSWORD_VAR (default WATCHTEST_PASSWORD)
in the KEY=VALUE file WGER_E2E_ENV.

Usage: WGER_E2E_ENV=/path/to/.env scripts/e2e_token.py [user]
"""
import http.cookiejar
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ.get("WGER_E2E_URL", "http://localhost:8000")
SCOPE = "openid profile api:read api:write"


def env_value(path, key):
    for line in open(path, encoding="utf-8"):
        m = re.match(r"^([A-Z][A-Z0-9_]*)=(.*)$", line.rstrip("\n"))
        if m and m.group(1) == key:
            v = m.group(2)
            return v[1:-1] if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'" else v
    sys.exit(f"{key} not found in {path}")


def call(opener, method, url, data=None, headers=None):
    body = urllib.parse.urlencode(data).encode() if data is not None else None
    h = dict(headers or {})
    if body is not None:
        h["Content-Type"] = "application/x-www-form-urlencoded"
    req = urllib.request.Request(url, data=body, method=method, headers=h)
    try:
        r = opener.open(req)
        return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def csrf(html):
    return re.search(r'name="csrfmiddlewaretoken" value="([^"]+)"', html).group(1)


def main():
    host = urllib.parse.urlparse(BASE).hostname
    if host not in ("localhost", "127.0.0.1", "10.0.2.2"):
        sys.exit(f"refusing non-local wger {BASE}")
    user = sys.argv[1] if len(sys.argv) > 1 else "watchtest"
    password = env_value(os.environ["WGER_E2E_ENV"], os.environ.get("WGER_E2E_PASSWORD_VAR", "WATCHTEST_PASSWORD"))
    plain = urllib.request.build_opener()
    st, body = call(plain, "POST", f"{BASE}/identity/o/api/device/code", {"client_id": "wger-wear", "scope": SCOPE})
    if st != 200:
        sys.exit(f"device/code: HTTP {st}")
    dc = json.loads(body)
    op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    _, html = call(op, "GET", f"{BASE}/en/user/login")
    call(op, "POST", f"{BASE}/en/user/login", {"login": user, "password": password, "csrfmiddlewaretoken": csrf(html)},
         {"Referer": f"{BASE}/en/user/login"})
    _, html = call(op, "GET", dc["verification_uri_complete"])
    call(op, "POST", dc["verification_uri_complete"], {"csrfmiddlewaretoken": csrf(html), "action": "confirm"},
         {"Referer": dc["verification_uri_complete"]})
    for _ in range(6):
        st, body = call(plain, "POST", f"{BASE}/identity/o/api/token", {
            "grant_type": "urn:ietf:params:oauth:grant-type:device_code",
            "device_code": dc["device_code"], "client_id": "wger-wear"})
        if st == 200:
            print(json.loads(body)["access_token"])
            return
        time.sleep(dc.get("interval", 5) + 1)
    sys.exit("device grant not approved (the user-code check allows 5 tries a minute; wait and retry)")


if __name__ == "__main__":
    main()
