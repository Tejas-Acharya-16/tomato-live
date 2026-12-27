#!/usr/bin/env python3
"""Hours of random failures. The complete setup of the live link runs on this machine: load balancer, two servers,
PostgreSQL, Redis. In every round 120 orders and 40 riders meet a failure at a random moment. First every failure
comes alone, later two or three follow each other.

The clients behave like phones: when an answer does not come, they ask again. So in the end
  - every order must be delivered, by exactly the rider who was told "yes, it is yours",
  - nothing that was answered with a 200 may be lost,
  - scripts/audit.sql must find no broken rule in the whole history.
A round takes about 46 s. One of more than 75 s is reported as SLOW, because something stayed broken.

    WEBHOOK_SECRET=... ./deploy/setup.sh localhost
    WEBHOOK_SECRET=... python3 scripts/proof/chaos.py --minutes 300
"""
import argparse
import hashlib
import hmac
import http.client
import json
import os
import random
import re
import ssl
import subprocess
import sys
import threading
import time
import uuid
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SECRET = os.environ["WEBHOOK_SECRET"].encode()
TLS = ssl._create_unverified_context()  # the load balancer signs its own certificate for localhost
COMPOSE = ["sudo", "docker", "compose", "--profile", "prod"]


def sh(*command):
    """Stops the test if the command fails: a failure that never struck would prove nothing."""
    done = subprocess.run(command, cwd=REPO, capture_output=True, text=True)
    if done.returncode:
        raise RuntimeError(f"{' '.join(command)}: {done.stderr[-300:]}")
    return done.stdout.strip()


def container(service):
    return sh(*COMPOSE, "ps", "-aq", service)


def kill(*services):
    """As if the process crashed or the power failed. Docker starts it again by itself."""
    pids = [running(s) for s in services]
    sh("sudo", "kill", "-9", *pids)


def running(service):
    """The process of a container. After an earlier failure it may need a moment to come back."""
    for _ in range(60):
        pid = sh("sudo", "docker", "inspect", "-f", "{{.State.Pid}}", container(service))
        if pid != "0":
            return pid
        time.sleep(.5)
    raise RuntimeError(f"{service} did not come back")


def freeze(service, seconds):
    """It answers nothing and closes nothing: worse than a crash, because nobody is told."""
    running(service)
    name = container(service)
    sh("sudo", "docker", "pause", name)
    time.sleep(seconds)
    sh("sudo", "docker", "unpause", name)


FAILURES = {
    "one server killed": lambda: kill(random.choice(["app", "app-2"])),
    "both servers killed at once": lambda: kill("app", "app-2"),
    "one server frozen for 10 s": lambda: freeze(random.choice(["app", "app-2"]), 10),
    "one server replaced (deploy)": lambda: sh(*COMPOSE, "up", "-d", "--force-recreate", "--no-deps", "app-2"),
    "PostgreSQL killed": lambda: kill("postgres"),
    "PostgreSQL frozen for 8 s": lambda: freeze("postgres", 8),
    "Redis killed, all positions lost": lambda: kill("redis"),
    "Redis frozen for 8 s": lambda: freeze("redis", 8),
    "Redis and one server killed": lambda: kill("redis", random.choice(["app", "app-2"])),
    "load balancer killed": lambda: kill("caddy"),
}


class Clients:
    """One round: 120 orders in 40 s, and 40 riders who take and deliver them."""

    def __init__(self, orders=120, riders=40, seconds=40):
        self.seconds, self.lock, self.own = seconds, threading.Lock(), threading.local()
        self.answers, self.repeats, self.refused = [], Counter(), defaultdict(int)
        self.promised = {}    # order -> the rider who got a 200 for accepting it
        self.delivered = set()
        self.problems = []
        self.stop = threading.Event()
        near = {"lat": round(random.uniform(9, 29), 3), "lng": round(random.uniform(70, 86), 3)}
        self.near, self.orders = near, [None] * orders
        self.actors = self.ask("POST", "/api/eval/actors", body={
            "riders": riders, "restaurants": 10, "customers": 20, "near": near, "rider_capacity": 2})[1]

    def ask(self, method, path, token=None, body=None, raw=None, headers=None, patience=120):
        """Repeats until there is a real answer. Returns (status, body)."""
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
        head = {"Content-Type": "application/json", **(headers or {}), **({"Authorization": "Bearer " + token} if token else {})}
        give_up = time.time() + patience
        while True:
            try:
                if not hasattr(self.own, "line"):
                    self.own.line = http.client.HTTPSConnection("localhost", timeout=15, context=TLS)
                self.own.line.request(method, path, data, head)
                response = self.own.line.getresponse()
                text = response.read()
                why = response.status
                if response.status < 500 and response.status != 429:
                    with self.lock:
                        self.answers.append(time.time())
                    return response.status, json.loads(text or b"{}")
            except (OSError, http.client.HTTPException, ValueError) as e:
                why = type(e).__name__
                self.own.__dict__.pop("line").close()
            with self.lock:
                self.repeats[f"{why} {re.sub('[0-9a-f-]{36}', '*', path)}"] += 1
            if time.time() > give_up:
                raise TimeoutError(f"no answer to {method} {path} for {patience} s")
            time.sleep(.5)

    def move(self, order, token, status):
        """A repeated request may find its own work already done: then the order shows the new status."""
        code, answer = self.ask("POST", f"/api/orders/{order}/status", token, {"status": status})
        if code == 200:
            return True
        now = self.ask("GET", f"/api/orders/{order}", token)[1].get("status")
        if now == status:
            return True
        with self.lock:
            self.problems.append(f"{status} for {order}: {code} {answer}, the order is {now}")
        return False

    def customer(self, i):
        time.sleep(i * self.seconds / len(self.orders))
        customer, kitchen = random.choice(self.actors["customers"]), random.choice(self.actors["restaurants"])
        code, order = self.ask("POST", "/api/orders", customer["token"], {
            "restaurant_id": kitchen["id"], "items": [{"name": "biryani", "qty": 1, "price": 220}]},
            headers={"Idempotency-Key": str(uuid.uuid4())})
        if code not in (200, 201):
            self.problems.append(f"order refused: {code} {order}")
            return
        self.orders[i] = order["id"]
        event = json.dumps({"id": "evt_" + uuid.uuid4().hex, "type": "payment.succeeded",
                            "data": {"order_id": order["id"], "amount": order["total"]}}).encode()
        at = str(int(time.time()))
        signature = hmac.new(SECRET, at.encode() + b"." + event, hashlib.sha256).hexdigest()
        code, answer = self.ask("POST", "/api/payments/webhook", raw=event, headers={"X-Signature": f"t={at},v1={signature}"})
        if code != 200:
            self.problems.append(f"payment refused: {code} {answer}")
        _ = self.move(order["id"], kitchen["token"], "ACCEPTED") and self.move(order["id"], kitchen["token"], "READY")

    def rider(self, rider):
        lat, lng = (self.near[k] + random.uniform(-.02, .02) for k in ("lat", "lng"))
        path, pinged = f"/api/riders/{rider['id']}", 0
        try:
            while not self.stop.is_set():
                if time.time() - pinged > 5:
                    pinged = time.time()
                    self.ask("POST", path + "/location", rider["token"], {"lat": lat, "lng": lng})
                for offer in self.ask("GET", path + "/offers", rider["token"])[1].get("offers", []):
                    code, answer = self.ask("POST", f"{path}/offers/{offer['offer_id']}/accept", rider["token"])
                    if code != 200:
                        with self.lock:
                            self.refused[answer.get("error", {}).get("code", code)] += 1
                        continue
                    order = offer["order_id"]
                    with self.lock:
                        if self.promised.setdefault(order, rider["id"]) != rider["id"]:
                            self.problems.append(f"{order} was promised to two riders")
                    time.sleep(random.uniform(1, 4))
                    if self.move(order, rider["token"], "PICKED_UP") and self.move(order, rider["token"], "DELIVERED"):
                        with self.lock:
                            self.delivered.add(order)
                time.sleep(1)
        except TimeoutError as e:
            self.problems.append(str(e))

    def run(self, failures):
        riders = [threading.Thread(target=self.rider, args=(r,), daemon=True) for r in self.actors["riders"]]
        for thread in riders:
            thread.start()
        time.sleep(3)
        started = time.time()
        with ThreadPoolExecutor(len(self.orders)) as pool:
            customers = [pool.submit(self.customer, i) for i in range(len(self.orders))]
            time.sleep(random.uniform(5, 30))
            struck = time.time()
            for failure in failures:
                failure()
                time.sleep(random.uniform(0, 6) if len(failures) > 1 else 0)
            for c in customers:
                if c.exception():
                    self.problems.append(str(c.exception()))
        placed = {o for o in self.orders if o}
        while not placed <= self.delivered and time.time() - started < 240:
            time.sleep(1)
        took = time.time() - started
        self.stop.set()
        for thread in riders:
            thread.join(20)
        for order in placed - self.delivered:
            self.problems.append(f"{order} was never delivered")
        # What the server remembers must be what the riders were told.
        for order in placed & self.delivered:
            token = next(r["token"] for r in self.actors["riders"] if r["id"] == self.promised[order])
            now = self.ask("GET", f"/api/orders/{order}", token)[1]
            if now.get("status") != "DELIVERED" or now.get("rider_id") != self.promised[order]:
                self.problems.append(f"{order} was delivered by {self.promised[order]}, the server says {now}")
        moments = sorted(a for a in self.answers if a >= struck - 1)
        silence = max((b - a for a, b in zip(moments, moments[1:])), default=0)
        return len(placed), len(self.delivered), silence, took


def audit():
    """All rules, over the whole history. Work that is only a moment behind gets a minute to finish."""
    for _ in range(13):
        done = subprocess.run([*COMPOSE, "exec", "-T", "postgres", "psql", "-U", "postgres", "tomato", "-qtA"], cwd=REPO, text=True,
                              capture_output=True, input=(REPO / "scripts/audit.sql").read_text())
        rows = dict(line.rsplit("|", 1) for line in done.stdout.splitlines() if "|" in line)
        broken = {rule: n for rule, n in rows.items() if not rule.startswith("---") and n != "0"}
        if rows and not broken:
            break
        time.sleep(5)
    return broken if rows else {"the audit did not run": done.stderr[:200]}, int(rows.get("--- looked at: orders", 0))


def memory():
    return sh("sudo", "docker", "stats", "--no-stream", "--format", "{{.Name}} {{.MemUsage}}", *[container(s) for s in ("app", "app-2")]).replace("\n", ", ")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--minutes", type=float, default=10)
    args = ap.parse_args()
    print(f"memory at the start: {memory()}", flush=True)
    end, table, bad, slow, strikes, number, plan = time.time() + args.minutes * 60, defaultdict(list), 0, 0, 0, 0, []
    while time.time() < end:
        if not plan:  # every failure once in random order, then as many rounds with two or three in a row, and again
            plan = [random.sample(list(FAILURES), random.choice([2, 3])) for _ in FAILURES] if number % 20 == 10 else \
                   [[f] for f in random.sample(list(FAILURES), len(FAILURES))]
        names, number = plan.pop(), number + 1
        name = ", then ".join(names)
        clients = Clients()
        placed, delivered, silence, took = clients.run([FAILURES[n] for n in names])
        strikes += len(names)
        broken, total = audit()
        table[name if len(names) == 1 else "two or three of these in a row"].append((placed, delivered, silence, took))
        verdict = "BROKEN" if clients.problems or broken or placed != len(clients.orders) else "SLOW" if took > 75 else "ok"
        print(f"{time.strftime('%H:%M:%S')} round {number:3} {verdict:6} {name}: {delivered} of {placed} delivered in {took:.0f} s, "
              f"no answer for {silence:.1f} s, {sum(clients.repeats.values())} repeats, {total} orders audited", flush=True)
        if verdict != "ok":
            bad += verdict == "BROKEN"
            slow += verdict == "SLOW"
            print("    asked again because of:", dict(clients.repeats.most_common(6)), flush=True)
            for line in [*clients.problems[:10], *(f"audit: {rule}: {n}" for rule, n in broken.items())]:
                print("    " + line, flush=True)
            lines = sh(*COMPOSE, "logs", "--no-color", "--since", f"{int(took) + 60}s", "app", "app-2").splitlines()
            # Without the stack traces: only what each server said, and the exception that caused it.
            said = [line[:250] for line in lines if any(word in line for word in (" WARN ", " ERROR ", "econnect", "Caused by"))]
            print("\n".join("    " + line for line in said[:40] + said[-40:]), flush=True)
        time.sleep(5)

    print(f"\nmemory at the end: {memory()}\n\n| Failure in the middle of 120 orders | Times | Delivered | Longest time without any answer | Slowest round |\n|---|---|---|---|---|")
    for name, rounds in sorted(table.items()):
        print(f"| {name[0].upper() + name[1:]} | {len(rounds)} | {sum(r[1] for r in rounds)} of {sum(r[0] for r in rounds)} "
              f"| {sorted(r[2] for r in rounds)[len(rounds) // 2]:.1f} s typical, {max(r[2] for r in rounds):.1f} s worst | {max(r[3] for r in rounds):.0f} s |")
    print(f"\n{number} rounds, {strikes} failures, {total} orders audited, {bad} rounds with a problem, {slow} slow rounds")
    sys.exit(1 if bad or slow else 0)


if __name__ == "__main__":
    main()
