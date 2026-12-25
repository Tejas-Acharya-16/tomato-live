#!/usr/bin/env python3
"""Riders who do not behave: a second opinion on dispatch, next to the well-behaved riders of simulate.py.

    WEBHOOK_SECRET=... python3 scripts/odd_riders.py http://localhost:8080 [scenario ...]

At the end every order is read back, and what the server says is compared with what the riders were told.
"""
import argparse
import os
import random
import sys
import threading
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor

import contract_check as c

SCENARIOS = {
    "ignore 30% of offers, accept 10% too late": dict(riders=60, orders=150, seconds=60, ignore=.3, late=.1),
    "four phones per rider, all tapping accept": dict(riders=50, orders=120, seconds=40, phones=4),
    "riders accept offers of other riders": dict(riders=60, orders=120, seconds=40, thieves=8),
    "one kitchen, one customer, three per rider": dict(riders=60, orders=200, seconds=40, restaurants=1, customers=1, capacity=3),
    "nobody ever delivers": dict(riders=30, orders=100, seconds=20, deliver=False),
    "look for offers only every 4 to 6 seconds": dict(riders=100, orders=300, seconds=120, look_every=(4, 6)),
    "200 orders within 2 seconds": dict(riders=100, orders=200, seconds=2),
}


class Run:
    def __init__(self, riders, orders, seconds, restaurants=10, customers=20, capacity=2, ignore=0, late=0, phones=1,
                 thieves=0, deliver=True, look_every=(1, 3)):
        self.group = c.actors(riders=riders, restaurants=restaurants, customers=customers, capacity=capacity)
        self.orders, self.seconds, self.capacity, self.deliver = orders, seconds, capacity, deliver
        self.ignore, self.late, self.phones, self.thieves, self.look_every = ignore, late, phones, thieves, look_every
        # Without deliveries only this many orders can ever find a rider.
        self.expected = orders if deliver else min(orders, riders * capacity)
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.taps = ThreadPoolExecutor(60)
        self.answers = Counter()        # (kind of tap, HTTP status) -> how often
        self.winners = defaultdict(set)  # order -> riders who were told that it is theirs
        self.carrying = defaultdict(dict)  # rider -> {order: since when}
        self.placed = []
        self.problems = []

    def tap(self, kind, rider, offer, wait=0):
        time.sleep(wait)
        status, _ = c.accept(rider, offer)
        with self.lock:
            self.answers[kind, status] += 1
            if status != 200:
                return
            if kind != "own offer":
                self.problems.append(f"{kind} was accepted")
            self.winners[offer["order_id"]].add(rider["id"])
            self.carrying[rider["id"]].setdefault(offer["order_id"], time.time())

    def ping(self, rider):
        at = [self.group["near"][k] + random.uniform(-.02, .02) for k in ("lat", "lng")]
        while not self.stop.is_set():
            c.ping(rider, *at)
            self.stop.wait(5)

    def ride(self, rider):
        seen, ignored = set(), set()
        while not self.stop.wait(random.uniform(*self.look_every)):
            for offer in c.offers(rider):
                new = offer["offer_id"] not in seen
                seen.add(offer["offer_id"])
                if new and self.thieves:
                    for thief in random.sample(self.group["riders"], self.thieves):
                        if thief is not rider:
                            self.taps.submit(self.tap, "somebody else's offer", thief, offer)
                mood = random.random() if new else 1
                if mood < self.ignore + self.late:
                    ignored.add(offer["offer_id"])
                    if mood >= self.ignore:
                        self.taps.submit(self.tap, "late accept", rider, offer, 31.5)
                if offer["offer_id"] not in ignored:
                    for done in [self.taps.submit(self.tap, "own offer", rider, offer) for _ in range(self.phones)]:
                        done.result()
            if self.deliver:
                self.deliver_due(rider)

    def deliver_due(self, rider):
        with self.lock:
            due = [order for order, since in self.carrying[rider["id"]].items() if time.time() - since > 6]
        for order in due:
            c.status({"id": order}, rider, "PICKED_UP")
            c.status({"id": order}, rider, "DELIVERED")
            with self.lock:
                del self.carrying[rider["id"]][order]

    def place(self, number):
        time.sleep(number * self.seconds / self.orders)
        customer = self.group["customers"][number % len(self.group["customers"])]
        restaurant = self.group["restaurants"][number % len(self.group["restaurants"])]
        order = c.place(customer, restaurant)[1]
        c.pay(order)
        for step in ("ACCEPTED", "READY"):
            if c.status(order, restaurant, step)[0] != 200:
                self.problems.append(f"{step} was refused")
        self.placed.append((order["id"], customer))

    def compare(self):
        """The riders' story against the server's."""
        load = Counter()
        for order, customer in self.placed:
            body = c.call("GET", f"/api/orders/{order}", token=customer["token"])[1]
            told = self.winners.get(order, set())
            if len(told) > 1:
                self.problems.append("two riders were told that an order is theirs")
            if told and told != {body["rider_id"]}:
                self.problems.append("the server names another rider")
            if sum(e["note"] == "rider assigned" for e in body["timeline"]) > 1:
                self.problems.append("an order was assigned twice")
            if body["status"] in ("READY", "PICKED_UP") and body["rider_id"]:
                load[body["rider_id"]] += 1
        if load and max(load.values()) > self.capacity:
            self.problems.append("a rider carries too much")

    def __call__(self):
        threads = [threading.Thread(target=f, args=(r,), daemon=True) for r in self.group["riders"] for f in (self.ping, self.ride)]
        for thread in threads:
            thread.start()
        time.sleep(4)  # every rider is on the map before the first order
        with ThreadPoolExecutor(self.orders) as pool:
            list(pool.map(self.place, range(self.orders)))
        give_up = time.time() + 240
        while len(self.winners) < self.expected and time.time() < give_up:
            time.sleep(1)
        time.sleep(5)  # would anybody get one more than there should be?
        self.stop.set()
        for thread in threads:
            thread.join(15)
        self.compare()
        if len(self.winners) != self.expected:
            self.problems.append("not every order found a rider, or too many did")
        answers = ", ".join(f"{kind} {status}: {n}" for (kind, status), n in sorted(self.answers.items()))
        return f"{len(self.winners)} of {self.expected} orders found a rider. {answers}. Problems: {Counter(self.problems) or 0}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("base")
    parser.add_argument("scenario", nargs="*", help="words from the scenarios to run; default all")
    args = parser.parse_args()
    c.args = argparse.Namespace(base=args.base.rstrip("/"), secret=os.environ["WEBHOOK_SECRET"], track_from=None)
    broken = False
    for name, settings in SCENARIOS.items():
        if args.scenario and not any(word in name for word in args.scenario):
            continue
        run = Run(**settings)
        print(f"{name}\n   {run()}", flush=True)
        broken |= bool(run.problems)
    sys.exit(broken)
