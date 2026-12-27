#!/usr/bin/env python3
"""What are the locks and the database rules worth? The same rush against four versions of this code:

    as it is | rules dropped | locks removed | both removed

"Locks removed" means a copy of the source without any FOR UPDATE, where accept() reads the rider's counter,
checks it in Java and writes it back: the version most people write first. "Rules dropped" means without the two
unique indexes on offers and the CHECK on riders. Two servers share one database, as on the live link.
Afterwards scripts/audit.sql works out from the raw history what went wrong.

    docker compose up -d postgres redis
    DB_PASSWORD=... python3 scripts/proof/remove_locks.py --rounds 3
Needs Java 21, Maven and psql. Works on copies and on databases of its own (proof_1 to proof_4).
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PORTS = (18090, 18091)
HOST, DB_PORT = os.environ.get("DB_HOST", "localhost"), os.environ.get("DB_PORT", "5432")
ENV = {**os.environ, "PGPASSWORD": os.environ.get("DB_PASSWORD", "postgres"), "WEBHOOK_SECRET": "proof-only",
       "JWT_SECRET": "proof-only-" * 8, "EVAL_ENABLED": "true"}
VERSIONS = [("as it is", True, True), ("rules dropped", True, False), ("locks removed", False, True), ("both removed", False, False)]
ROW_LOCK = re.compile(r"\s+FOR (NO KEY )?UPDATE( OF \w+)?( SKIP LOCKED)?")


def psql(database, *command):
    done = subprocess.run(["psql", "-h", HOST, "-p", DB_PORT, "-U", "postgres", "-d", database, "-qtA", "-v", "ON_ERROR_STOP=1", *command],
                          env=ENV, capture_output=True, text=True)
    if done.returncode:
        raise SystemExit(f"psql: {done.stderr}")
    return done.stdout


def swap(text, old, new):
    assert text.count(old) == 1, f"the code has changed, this no longer fits: {old[:60]}"
    return text.replace(old, new)


def without_locks(source):
    removed = 0
    for file in (source / "src/main/java").rglob("*.java"):
        text, found = ROW_LOCK.subn("", file.read_text())
        removed += found
        if file.name == "OfferService.java":  # read, check, write
            text = swap(text, '''int reserved = db.sql("UPDATE riders SET active_orders = active_orders + 1 WHERE user_id = ? AND active_orders < capacity")
                .param(riderId).update();''', '''int[] now = db.sql("SELECT active_orders, capacity FROM riders WHERE user_id = ?").param(riderId)
                .query((rs, n) -> new int[]{rs.getInt(1), rs.getInt(2)}).single();
        int reserved = now[0] >= now[1] ? 0
                : db.sql("UPDATE riders SET active_orders = ? WHERE user_id = ?").params(now[0] + 1, riderId).update();''')
        if file.name == "DispatchService.java":  # with two open offers for one order, take the first and go on
            text = swap(text, '''rs.getBoolean("live")))
                .optional();''', '''rs.getBoolean("live")))
                .list().stream().findFirst();''')
        file.write_text(text)
    assert removed == 8, f"expected 8 row locks, found {removed}"


def build(folder):
    subprocess.run(os.environ.get("MVN", "mvn -B -q package -DskipTests").split(), cwd=folder, check=True)
    return folder / "target/tomato-live.jar"


def measure(number, jar, rules, orders, seconds, logs):
    database = f"proof_{number}"
    psql("postgres", "-c", f"DROP DATABASE IF EXISTS {database} WITH (FORCE)", "-c", f"CREATE DATABASE {database}")
    servers, files = [], []
    try:
        for port in PORTS:
            files.append(open(logs / f"{database}-{port}.log", "w"))
            servers.append(subprocess.Popen(["java", "-jar", str(jar)], stdout=files[-1], stderr=subprocess.STDOUT, env={
                **ENV, "PORT": str(port), "SERVER_NAME": f"server-{port}", "DB_URL": f"jdbc:postgresql://{HOST}:{DB_PORT}/{database}"}))
            wait_for(port)
        if not rules:
            psql(database, "-c", "DROP INDEX one_pending_offer_per_order, one_accepted_offer_per_order",
                 "-c", "ALTER TABLE riders DROP CONSTRAINT riders_check")
        rush = subprocess.run([sys.executable, str(REPO / "scripts/simulate.py"), "--orders", str(orders), "--seconds", str(seconds),
                               f"http://localhost:{PORTS[0]}"], env=ENV, capture_output=True, text=True).stdout
        time.sleep(3)
        broken = dict(line.rsplit("|", 1) for line in psql(database, "-f", str(REPO / "scripts/audit.sql")).splitlines())
    finally:
        for server in servers:
            server.kill()
            server.wait()
        for file in files:
            file.close()
    refused = sum(file.read_text().count("Caused by: org.postgresql.util.PSQLException") for file in logs.glob(f"{database}-*.log"))
    p95 = re.search(r"p95 ([\d.]+)s", rush)
    return [broken["an order had two riders at the same time"], broken["a rider carried more than their capacity"],
            broken["a rider's counter does not match the orders in hand"], str(refused), p95.group(1) + " s" if p95 else "?"]


def wait_for(port):
    for _ in range(120):
        try:
            urllib.request.urlopen(f"http://localhost:{port}/health", timeout=2).read()
            return
        except OSError:
            time.sleep(1)
    raise SystemExit(f"the server on port {port} did not start")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--rounds", type=int, default=1)
    ap.add_argument("--orders", type=int, default=300)
    ap.add_argument("--seconds", type=int, default=10)
    args = ap.parse_args()
    work = Path(tempfile.mkdtemp(prefix="proof-"))
    jars = {}
    for locks, name in ((True, "with"), (False, "without")):
        folder = work / name
        shutil.copytree(REPO, folder, ignore=shutil.ignore_patterns(".git", "target", "docs", "_to_delete"))
        if not locks:
            without_locks(folder)
        jars[locks] = build(folder)

    results = {name: [] for name, _, _ in VERSIONS}
    for round_ in range(args.rounds):
        for number, (name, locks, rules) in enumerate(VERSIONS, 1):
            results[name].append(measure(number, jars[locks], rules, args.orders, args.seconds, work))
            print(f"round {round_ + 1}, {name}: {results[name][-1]}", flush=True)
            time.sleep(5)

    print(f"\n{args.orders} orders in {args.seconds} s, 100 riders, two servers, {args.rounds} round(s)\n")
    print("| Version | Orders given to two riders | Riders over capacity | Wrong counters | Writes refused by PostgreSQL | p95 wait |")
    print("|---|---|---|---|---|---|")
    for name, rows in results.items():
        print(f"| {name} | " + " | ".join(", ".join(column) for column in zip(*rows)) + " |")
    clean = all(row[:3] == ["0", "0", "0"] for name in ("as it is", "rules dropped") for row in results[name])
    # The rules alone promise one thing: no order goes to two riders. They cannot see a counter that lost an update.
    clean = clean and all(row[0] == "0" for row in results["locks removed"])
    raise SystemExit(0 if clean else 1)


if __name__ == "__main__":
    main()
