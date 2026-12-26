#!/usr/bin/env python3
"""How many customers can watch their order live at once? Every viewer has an own order on the way, with an own rider
who sends a position every 5 seconds. Measured are the time from the rider's position to the customer's screen,
messages that never arrive, and whether ordinary requests still work next to it.

    JWT_SECRET=... PSQL="psql postgresql://..." python3 scripts/proof/viewers.py --viewers 1000,4000 http://localhost:8080 [second server]

The tokens are made here with the secret of the servers, because thousands of sign-ins would only test the sign-in limit.
"""
import argparse
import asyncio
import base64
import hashlib
import hmac
import json
import os
import re
import shlex
import ssl
import subprocess
import time
import uuid
from collections import deque
from urllib.parse import urlparse

SECRET = os.environ["JWT_SECRET"].encode()
LAT = re.compile(rb'"lat":([\d.]+)')
TLS = ssl._create_unverified_context()  # the load balancer signs its own certificate for localhost
EVERY = 5  # seconds between two positions of a rider


def b64(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=")


def token(user, role):
    now = int(time.time())
    body = b64(b'{"alg":"HS256"}') + b"." + b64(json.dumps({"sub": user, "role": role, "iat": now, "exp": now + 7200}).encode())
    return (body + b"." + b64(hmac.new(SECRET, body, hashlib.sha256).digest())).decode()


def request(path, customer, extra=""):
    return f"GET {path} HTTP/1.1\r\nHost: localhost\r\n{extra}Authorization: Bearer {token(customer, 'CUSTOMER')}\r\n\r\n".encode()


def fill(count):
    """One restaurant, `count` customers, riders and orders that have been picked up."""
    rows = [tuple(str(uuid.uuid4()) for _ in range(3)) for _ in range(count)]
    kitchen = str(uuid.uuid4())
    users = [f"('{kitchen}','RESTAURANT','viewers',12.9,77.5)"]
    for customer, rider, _ in rows:
        users += [f"('{customer}','CUSTOMER','viewers',12.9,77.6)", f"('{rider}','RIDER','viewers',NULL,NULL)"]
    sql = "BEGIN;INSERT INTO users(id,role,name,lat,lng) VALUES " + ",".join(users) + ";"
    sql += "INSERT INTO riders(user_id,capacity,active_orders) VALUES " + ",".join(f"('{r}',1,1)" for _, r, _ in rows) + ";"
    sql += ("INSERT INTO orders(id,customer_id,restaurant_id,rider_id,status,paid,total,items,drop_lat,drop_lng,idempotency_key,request_hash) VALUES "
            + ",".join(f"('{o}','{c}','{kitchen}','{r}','PICKED_UP',true,1,'[]',12.9,77.6,'{o}','x')" for c, r, o in rows) + ";COMMIT;ANALYZE;")
    subprocess.run([*shlex.split(os.environ["PSQL"]), "-q", "-v", "ON_ERROR_STOP=1"], input=sql, text=True, check=True)
    return rows


class Viewer(asyncio.Protocol):
    """One customer's browser. Notes when each position arrived."""

    def __init__(self, run, order, customer):
        self.run, self.order, self.customer, self.rest, self.seen = run, order, customer, b"", 0
        self.answered = asyncio.get_running_loop().create_future()

    def connection_made(self, transport):
        self.transport = transport
        transport.write(request(f"/api/orders/{self.order}/track", self.customer))

    def data_received(self, data):
        now = time.time()
        data = self.rest + data
        if not self.answered.done():
            self.answered.set_result(int(data[9:12]))
        end = 0
        for found in LAT.finditer(data):
            step, end = round((float(found[1]) - 10) * 1e5), found.end()
            if step > self.seen:
                self.seen = step
                self.run.delays.append(now - self.run.sent[self.order][step])
        self.rest = data[max(end, len(data) - 60):]

    def connection_lost(self, error):
        self.run.closed += 1
        if not self.answered.done():
            self.answered.set_result(0)


class Riders:
    """A few connections that send positions, one after the other. The server closes a connection after 100 requests."""

    def __init__(self, hosts, workers=60):
        self.hosts, self.queue, self.bad = hosts, asyncio.Queue(), 0
        self.tasks = [asyncio.create_task(self.work(hosts[i % len(hosts)])) for i in range(workers)]

    async def work(self, host):
        writer = None
        while True:
            rider, bearer, note, lat = await self.queue.get()
            body = b'{"lat":%.5f,"lng":77.59}' % lat
            try:
                if writer is None:
                    reader, writer = await asyncio.open_connection(**host)
                    left = 90
                note()
                writer.write(b"POST /api/riders/%s/location HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer %s\r\nContent-Type: application/json\r\n"
                             b"Content-Length: %d\r\n\r\n%s" % (rider.encode(), bearer, len(body), body))
                head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 10)
                self.bad += b" 200" not in head[:15]
                await reader.readuntil(b"\r\n0\r\n\r\n" if b"chunked" in head else b"}")
                left -= 1
            except (OSError, EOFError, TimeoutError, asyncio.IncompleteReadError):
                self.bad += 1
                left = 0
            if left <= 0 and writer:
                writer.close()
                writer = None

    def stop(self):
        for task in self.tasks:
            task.cancel()


class Run:
    def __init__(self, bases, pause=0):
        self.pause = pause
        self.hosts = [{"host": u.hostname, "port": u.port or 443, **({"ssl": TLS, "server_hostname": "localhost"} if u.scheme == "https" else {})}
                      for u in map(urlparse, bases)]
        self.delays, self.sent, self.closed, self.other, self.stop = deque(), {}, 0, [], False

    async def others(self, customer, order):
        """Somebody else who just wants to see an order, with a new connection each time."""
        while not self.stop:
            for host in self.hosts:
                started = time.time()
                try:
                    async with asyncio.timeout(5):
                        reader, writer = await asyncio.open_connection(**host)
                        writer.write(request(f"/api/orders/{order}", customer, "Connection: close\r\n"))
                        good = b" 200" in (await reader.readline())
                        writer.close()
                except (TimeoutError, OSError):
                    good = False
                self.other.append(time.time() - started if good else 99)
            await asyncio.sleep(.25)

    async def go(self, count, seconds):
        loop = asyncio.get_running_loop()
        rows = fill(count)
        self.sent = {order: {} for _, _, order in rows}
        viewers, gate = [], asyncio.Semaphore(200)

        async def join(number, customer, order):
            async with gate:
                viewer = Viewer(self, order, customer)
                viewers.append(viewer)
                try:
                    await loop.create_connection(lambda: viewer, **self.hosts[number % len(self.hosts)])
                    return await asyncio.wait_for(asyncio.shield(viewer.answered), 10)
                except (TimeoutError, OSError):
                    return 0

        answers = await asyncio.gather(*(join(i, c, o) for i, (c, _, o) in enumerate(rows)))
        riders = Riders(self.hosts)
        watcher = asyncio.create_task(self.others(rows[0][0], rows[0][2]))
        bearer = [token(rider, "RIDER").encode() for _, rider, _ in rows]
        step, start = 0, time.time()
        while time.time() - start < seconds:
            step += 1
            for i, (_, rider, order) in enumerate(rows):
                due = start + (step - 1) * EVERY + i * EVERY / count
                if (wait := due - time.time()) > .002:
                    await asyncio.sleep(wait)
                elif i % 50 == 0:
                    await asyncio.sleep(0)
                riders.queue.put_nowait((rider, bearer[i], lambda o=order, k=step: self.sent[o].setdefault(k, time.time()), 10 + step * 1e-5))
        await asyncio.sleep(5)
        late, self.stop = riders.queue.qsize(), True
        riders.stop()
        if self.pause:  # to look at the server with everybody still connected
            print("holding", flush=True)
            await asyncio.sleep(self.pause)
        await watcher
        watching = [v for v in viewers if v.answered.done() and v.answered.result() == 200]
        behind = sum(v.seen != step for v in watching)
        delays, other = sorted(self.delays) or [0], sorted(self.other)
        for v in viewers:
            if hasattr(v, "transport"):
                v.transport.close()
        failed = sum(o == 99 for o in other)
        self.refused = answers.count(503)
        self.good = (len(self.delays) == step * len(watching) and not behind and not riders.bad and not late and not failed
                     and answers.count(200) + answers.count(503) == count)
        return (count, len(watching), answers.count(503), f"{len(self.delays)} of {step * len(watching)}", percentile(delays, .5), percentile(delays, .99),
                f"{delays[-1] * 1000:.0f} ms", percentile(other, .99), f"{failed} of {len(other)}")


def percentile(values, share):
    return f"{values[int(len(values) * share)] * 1000:.0f} ms"


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("bases", nargs="+")
    ap.add_argument("--viewers", default="1000,4000")
    ap.add_argument("--seconds", type=int, default=30)
    ap.add_argument("--hold", type=int, default=0, help="stay connected this long at the end")
    ap.add_argument("--places", type=int, default=4000, help="MAX_VIEWERS of all servers together")
    args = ap.parse_args()
    print("| Viewers | Watching | Refused with 503 | Positions that arrived | p50 | p99 | Slowest | Other requests, p99 | Other requests that failed |")
    print("|---|---|---|---|---|---|---|---|---|", flush=True)
    good = True
    for count in map(int, args.viewers.split(",")):
        run = Run(args.bases, args.hold)
        print("| " + " | ".join(map(str, await run.go(count, args.seconds))) + " |", flush=True)
        refused = max(0, count - args.places)
        good &= run.good and run.refused == refused
        await asyncio.sleep(40)  # a server notices at the second keep-alive that somebody has left
    raise SystemExit(0 if good else 1)


asyncio.run(main())
