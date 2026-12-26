#!/usr/bin/env python3
"""Removes one safety rule at a time from a copy of the code and runs all tests. Every time a test must fail.
A test suite that stays green without a rule does not protect that rule. Every run gets an empty database, so that
what one broken version leaves behind cannot make the next one fail.

    docker compose up -d postgres redis
    DB_PASSWORD=... python3 scripts/proof/remove_rules.py [--part 1/4]
Needs Java 21, Maven and psql. About a minute per rule.
"""
import argparse
import os
import re
import shutil
import signal
import subprocess
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
CODE = "src/main/java/com/tomato/"
RULES = [  # what is allowed once the rule is gone, file, code, replacement
    ("accept with no space left", "dispatch/OfferService.java", ' AND active_orders < capacity")', '")'),
    ("accept after 30 s", "dispatch/OfferService.java", "|| !offer.live()", ""),
    ("accept without locking the order", "dispatch/OfferService.java", "orders.lock(ref.orderId())", "orders.get(ref.orderId())"),
    ("accept somebody else's offer", "dispatch/OfferService.java", ".filter(r -> r.riderId().equals(riderId))", ""),
    ("offer more than a rider can carry", "dispatch/DispatchService.java", "if (free.get() - open <= 0) return false;", "if (free.get() <= 0) return false;"),
    ("ask the same rider again at once", "dispatch/DispatchService.java", "free.removeAll(alreadyAsked(order));", ""),
    ("a failing order blocks the queue", "dispatch/DispatchService.java", "interval '10 seconds' WHERE", "interval '0 seconds' WHERE"),
    ("a newer order overtakes the oldest", "dispatch/DispatchService.java", "if (surge.longestWaitingNear(riderId).equals(oldest)) return oldest;", "return oldest;"),
    ("riders who went quiet are asked first", "rider/LocationStore.java", "at < now - QUIET_AFTER_MS ? quiet : riders", "false ? quiet : riders"),
    ("any status after any status", "order/OrderService.java", "if (!order.status().canMoveTo(next)) {", "if (false) {"),
    ("cook before payment", "order/OrderService.java", "if (next == OrderStatus.ACCEPTED && !order.paid()) {", "if (false) {"),
    ("change a status without locking the order", "order/OrderService.java", "Order order = orders.lock(orderId);\n        authorize", "Order order = orders.get(orderId);\n        authorize"),
    ("cancel a paid order without a refund", "order/OrderService.java", "if (order.paid()) refunds.owe(order);", ""),
    ("one idempotency key for two different orders", "order/OrderService.java", "if (!order.requestHash().equals(hash)) {", "if (false) {"),
    ("count a repeated payment", "payment/PaymentService.java", "if (fresh == 0) return false;", ""),
    ("pay any amount", "payment/PaymentService.java", "if (order.total().compareTo(amount) != 0) {", "if (false) {"),
    ("keep money that came after the cancellation", "payment/PaymentService.java", "if (order.status() == OrderStatus.CANCELLED) refunds.owe(order);", ""),
    ("accept an old signature", "payment/SignatureVerifier.java", "> TOLERANCE_SECONDS", "> 9_000_000_000L"),
    ("accept any signature", "payment/SignatureVerifier.java", "if (!MessageDigest.isEqual(expected, given))", "if (false)"),
    ("retry a failed refund without a pause", "payment/RefundService.java", "interval '1 minute' * power", "interval '0 minute' * power"),
    ("an ETA that forgets the other customer", "tracking/Eta.java", "seconds += HAND_OVER;\n", "seconds = 0;\n"),
    ("more viewers than the memory holds", "tracking/TrackingHub.java", "viewers.incrementAndGet() > maxViewers", "viewers.incrementAndGet() < 0"),
    ("read the watched orders while they change", "order/OrderRepository.java", '= ANY(?::uuid[])").param(copy)', 'IN (:ids)").param("ids", ids)'),
    ("the AI may claim a stage not reached", "support/AnswerCheck.java", "!namesAStageNotReached(text, order) &&", ""),
    ("twice the limit at the turn of the minute", "common/RateLimiter.java", "before * (1 - passed) + current + 1 <= limit", "current + 1 <= limit"),
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--part", default="1/1", help="2/4 = the second quarter, to share the work between machines")
    part, parts = map(int, ap.parse_args().part.split("/"))
    copy = Path(tempfile.mkdtemp(prefix="proof-")) / "tomato-live"
    shutil.copytree(REPO, copy, ignore=shutil.ignore_patterns(".git", "target", "docs", "_to_delete"))
    host, port = os.environ.get("DB_HOST", "localhost"), os.environ.get("DB_PORT", "5432")
    redis = os.environ.get("REDIS_URL", "redis://localhost:6379")
    env = {**os.environ, "PGPASSWORD": os.environ.get("DB_PASSWORD", "postgres"), "DB_URL": f"jdbc:postgresql://{host}:{port}/proof_rules"}
    unnoticed = []
    print("| Rule removed: now possible is ... | Noticed by |\n|---|---|", flush=True)
    for number, (name, path, rule, without) in enumerate(RULES[part - 1::parts]):
        file = copy / CODE / path
        text = file.read_text()
        assert rule in text, f"the code has changed, this no longer fits: {name}"
        file.write_text(text.replace(rule, without, 1))
        subprocess.run(["psql", "-h", host, "-p", port, "-U", "postgres", "-q", "-c", "DROP DATABASE IF EXISTS proof_rules WITH (FORCE)",
                        "-c", "CREATE DATABASE proof_rules"], env=env, check=True, stderr=subprocess.DEVNULL)
        env["REDIS_URL"] = f"{redis}/{number % 16}"
        with open(copy / "test.log", "w") as log:
            tests = subprocess.Popen(os.environ.get("MVN_TEST", "mvn -B test").split(), cwd=copy, env=env, stdout=log,
                                     stderr=subprocess.STDOUT, start_new_session=True)
            try:
                tests.wait(timeout=300)
                endless = False
            except subprocess.TimeoutExpired:
                os.killpg(tests.pid, signal.SIGKILL)
                endless = True
        out = (copy / "test.log").read_text()
        file.write_text(text)
        if "COMPILATION ERROR" in out:
            raise SystemExit(f"{name}: does not compile\n{out[-2000:]}")
        failed = sorted(set(re.findall(r"ERROR]\s+(\w+Test\.\w+)", out)))
        if endless:
            failed.append("the tests, which no longer come to an end")
        print(f"| {name} | {', '.join(failed) or '**nobody**'} |", flush=True)
        if not failed:
            unnoticed.append(name)
    raise SystemExit(f"no test noticed: {', '.join(unnoticed)}" if unnoticed else 0)


if __name__ == "__main__":
    main()
