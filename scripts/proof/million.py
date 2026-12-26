#!/usr/bin/env python3
"""Is it still fast with one million old orders in the database? The same rush before and after filling it, on two
servers that share one database. Then every read the app offers, 12 times each, because PostgreSQL may settle on
another plan after the fifth call: that is how a list that took 1.9 s was found here.

    docker compose up -d postgres redis
    DB_PASSWORD=... python3 scripts/proof/million.py
Needs Java 21, Maven and psql. Works on a database of its own (proof_million, about 2 GB).
"""
import json
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

from remove_locks import DB_PORT, ENV, HOST, PORTS, REPO, build, psql, wait_for

DATABASE = "proof_million"
BASE = f"http://localhost:{PORTS[0]}"
SLOW = 0.3  # seconds
STATES = ("PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED")


def call(path, token=None, body=None):
    request = urllib.request.Request(BASE + path, json.dumps(body).encode() if body else None, {"Content-Type": "application/json"})
    if token:
        request.add_header("Authorization", "Bearer " + token)
    started = time.time()
    answer = urllib.request.urlopen(request, timeout=60).read()
    return time.time() - started, json.loads(answer)


def rush(orders=300, seconds=30):
    out = subprocess.run([sys.executable, str(REPO / "scripts/simulate.py"), "--orders", str(orders), "--seconds", str(seconds), BASE],
                         env=ENV, capture_output=True, text=True).stdout
    good = f"{orders}/{orders} in" in out and "violations: 0" in out and "errors: none" in out
    p50, p95 = re.search(r"p50 ([\d.]+)s, p95 ([\d.]+)s", out).groups()
    return good, float(p50), float(p95)


def reads():
    """The slowest of 12 calls, without the first one."""
    token = {role: call("/api/auth/login", body={"email": f"{role}@demo.tomato", "password": ENV["DEMO_PASSWORD"]})[1]["token"]
             for role in ("customer", "restaurant", "rider", "admin")}
    last = call("/api/orders?limit=100", token["admin"])[1]["orders"][-1]["id"]
    pages = [(role, "/api/orders?limit=100") for role in token] + [(role, f"/api/orders?limit=100&status={s}") for role in token for s in STATES]
    pages += [("admin", p) for p in (f"/api/orders?limit=100&before={last}", f"/api/orders/{last}", "/api/ops/now", "/api/ops/delays", "/api/ops/surge")]
    return {f"{role} {path.replace(last, '...')}": max([call(path, token[role])[0] for _ in range(12)][1:]) for role, path in pages}


def main():
    ENV["DEMO_PASSWORD"] = "proof-only-1"
    work = Path(tempfile.mkdtemp(prefix="proof-"))
    folder = work / "app"
    shutil.copytree(REPO, folder, ignore=shutil.ignore_patterns(".git", "target", "docs", "_to_delete"))
    jar = build(folder)
    psql("postgres", "-c", f"DROP DATABASE IF EXISTS {DATABASE} WITH (FORCE)", "-c", f"CREATE DATABASE {DATABASE}")
    servers = []
    try:
        for port in PORTS:
            servers.append(subprocess.Popen(["java", "-jar", str(jar)], stdout=open(work / f"{port}.log", "w"), stderr=subprocess.STDOUT, env={
                **ENV, "PORT": str(port), "SERVER_NAME": f"server-{port}", "DB_URL": f"jdbc:postgresql://{HOST}:{DB_PORT}/{DATABASE}"}))
            wait_for(port)
        rush()  # warms up Java, does not count
        empty = rush()
        print("empty database:", empty, flush=True)
        psql(DATABASE, "-f", str(REPO / "scripts/proof/million.sql"))
        psql(DATABASE, "-c", "SELECT pg_stat_reset()")
        full = rush()
        print("one million old orders:", full, flush=True)
        slowest = reads()
        time.sleep(2)
        scans = psql(DATABASE, "-c", """SELECT relname || ' ' || seq_scan FROM pg_stat_user_tables WHERE seq_scan > 0
                                        AND relname IN ('orders', 'order_events', 'offers', 'payment_events', 'users', 'riders')""").split("\n")[:-1]
        size = psql(DATABASE, "-c", "SELECT count(*) || ' orders, ' || pg_size_pretty(pg_database_size(current_database())) FROM orders").strip()
        started = time.time()
        rules = [line.rsplit("|", 1) for line in psql(DATABASE, "-f", str(REPO / "scripts/audit.sql")).splitlines() if not line.startswith("---")]
        took = time.time() - started
    finally:
        for server in servers:
            server.kill()
            server.wait()

    for page, seconds in sorted(slowest.items(), key=lambda x: -x[1])[:5]:
        print(f"{seconds * 1000:7.0f} ms  {page}")
    broken = [name for name, count in rules if count != "0"]
    print(f"\n{size}, two servers, 300 orders in 30 s with 100 riders\n")
    print("| | Empty | One million old orders |\n|---|---|---|")
    print(f"| Food ready to rider accepted, p50 / p95 | {empty[1]} s / {empty[2]} s | {full[1]} s / {full[2]} s |")
    print(f"| Slowest of {len(slowest)} different reads | | {max(slowest.values()) * 1000:.0f} ms |")
    print(f"| Big tables read from start to end by the app | | {', '.join(scans) or 'none'} |")
    print(f"| Audit of the whole history ({len(rules)} rules) | | {took:.0f} s, broken: {', '.join(broken) or 'none'} |")
    raise SystemExit(0 if empty[0] and full[0] and full[2] <= 2 * empty[2] and max(slowest.values()) < SLOW and not scans and not broken else 1)


if __name__ == "__main__":
    main()
