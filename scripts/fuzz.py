#!/usr/bin/env python3
"""Schemathesis, a tool that knows nothing about this project, reads /openapi.json and invents requests: valid ones,
broken ones, missing headers, wrong methods, wrong types. Every answer must match the description, and none may be a 500.
It runs once as each role, and knows one real order and one real rider, so that it also gets past the 404s.

    pip install schemathesis
    DEMO_PASSWORD=... python3 scripts/fuzz.py http://localhost:8080 [--examples 100]
Needs EVAL_ENABLED=true. Do not point it at the live link: it creates thousands of orders and accounts.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.request
import uuid
from pathlib import Path

# Not checked: whether everything outside the description is refused, because other common spellings and empty filters are
# accepted on purpose, and whether everything inside it is accepted, because "the total is above 0" cannot be described.
SKIPPED = "negative_data_rejection,positive_data_acceptance"


def call(url, body, **headers):
    request = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json", **headers})
    return json.loads(urllib.request.urlopen(request, timeout=30).read())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("base")
    ap.add_argument("--examples", type=int, default=100)
    args = ap.parse_args()
    actors = call(args.base + "/api/eval/actors", {"riders": 1, "restaurants": 1, "customers": 1})
    kitchen, customer, rider = (actors[kind][0] for kind in ("restaurants", "customers", "riders"))
    order = call(args.base + "/api/orders", {"restaurant_id": kitchen["id"], "items": [{"name": "Biryani", "qty": 1, "price": 90}]},
                 **{"Authorization": "Bearer " + customer["token"], "Idempotency-Key": str(uuid.uuid4())})["id"]
    admin = call(args.base + "/api/auth/login", {"email": "admin@demo.tomato", "password": os.environ["DEMO_PASSWORD"]})["token"]

    config = Path(tempfile.mkdtemp()) / "schemathesis.toml"
    config.write_text("".join(f'[[operations]]\ninclude-path-regex = "{path}"\nparameters = {{ id = "{known}" }}\n\n'
                              for path, known in (("^/api/orders/", order), ("^/api/ops/orders/", order), ("^/api/riders/", rider["id"]))))
    requests = failures = 0
    for role, token in (("customer", customer["token"]), ("restaurant", kitchen["token"]), ("rider", rider["token"]), ("admin", admin)):
        out = subprocess.run(["st", "--config-file", str(config), "run", args.base + "/openapi.json", "-H", "Authorization: Bearer " + token,
                              "--checks", "all", "--exclude-checks", SKIPPED, "--max-examples", str(args.examples), "--continue-on-failure", "--no-color"],
                             capture_output=True, text=True, cwd=config.parent).stdout  # it leaves a cache behind
        sent = re.search(r"([\d,]+) generated", out)
        if not sent:
            sys.exit(f"Schemathesis did not run:\n{out[-3000:]}")
        found = re.search(r"(\d+) unique failures?", out)
        requests, failures = requests + int(sent[1].replace(",", "")), failures + (int(found[1]) if found else 0)
        print(f"{role}: {sent[1]} requests, {found[1] if found else 0} failures", flush=True)
        if found:
            print(out)
    print(f"{requests} requests, {failures} failures")
    raise SystemExit(1 if failures else 0)


if __name__ == "__main__":
    main()
