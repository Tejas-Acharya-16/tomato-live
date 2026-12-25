#!/usr/bin/env python3
"""Load simulator: 100 moving riders and 200 orders (use --orders 300 for the checklist load) against a running server.

    WEBHOOK_SECRET=... python3 scripts/simulate.py http://localhost:8080
Needs EVAL_ENABLED=true on the server. Standard library only.
"""
import argparse, hashlib, hmac, json, os, random, threading, time, uuid
import urllib.error, urllib.request
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor

ap = argparse.ArgumentParser()
ap.add_argument("base")
ap.add_argument("--riders", type=int, default=100)
ap.add_argument("--orders", type=int, default=200)
ap.add_argument("--seconds", type=int, default=120, help="spread order creation over this long")
args = ap.parse_args()
BASE = args.base.rstrip("/")
SECRET = os.environ["WEBHOOK_SECRET"].encode()
# A new area every time: riders from the last run count as online for another 60 s and would get offers.
CENTER = (round(random.uniform(9, 29), 3), round(random.uniform(70, 86), 3))

errors = Counter()
lock = threading.Lock()
load = defaultdict(set)     # rider -> orders being carried
assigned = {}               # order -> rider
ready_at, wait = {}, []
violations = []
stop = threading.Event()


def call(method, path, token=None, body=None, raw=None, headers=None):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=20) as res:
            return res.status, json.loads(res.read() or b"{}")
    except urllib.error.HTTPError as e:
        code = e.read().decode(errors="replace")[:120]
        with lock:
            errors[f"{e.code} {method} {path.split('/')[2]} {code}"] += 1
        return e.code, {}
    except Exception as e:
        with lock:
            errors[type(e).__name__] += 1
        return 0, {}


status, actors = call("POST", "/api/eval/actors", body={
    "riders": args.riders, "restaurants": 20, "customers": 50,
    "near": {"lat": CENTER[0], "lng": CENTER[1]}, "rider_capacity": 2})
if status != 200:
    raise SystemExit(f"eval actors failed: {status} {dict(errors)}")


def rider_loop(rider):
    lat = CENTER[0] + random.uniform(-.02, .02)
    lng = CENTER[1] + random.uniform(-.02, .02)
    carrying, last_ping = {}, 0
    path = f"/api/riders/{rider['id']}"
    time.sleep(random.random())
    while not stop.is_set():
        if time.time() - last_ping >= 5:
            lat += random.uniform(-.0005, .0005)
            lng += random.uniform(-.0005, .0005)
            call("POST", path + "/location", rider["token"], {"lat": lat, "lng": lng})
            last_ping = time.time()
        _, body = call("GET", path + "/offers", rider["token"])
        for offer in body.get("offers", []):
            code, _ = call("POST", f"{path}/offers/{offer['offer_id']}/accept", rider["token"])
            if code != 200:
                continue
            order = offer["order_id"]
            with lock:
                if order in assigned and assigned[order] != rider["id"]:
                    violations.append(f"order {order} went to two riders")
                assigned[order] = rider["id"]
                load[rider["id"]].add(order)
                if len(load[rider["id"]]) > rider["capacity"]:
                    violations.append(f"rider {rider['id']} over capacity")
                if order in ready_at:
                    wait.append(time.time() - ready_at[order])
            carrying[order] = time.time()
        for order, since in list(carrying.items()):
            if time.time() - since > 8:
                call("POST", f"/api/orders/{order}/status", rider["token"], {"status": "PICKED_UP"})
                with lock:   # release before DELIVERED frees the slot on the server
                    load[rider["id"]].discard(order)
                call("POST", f"/api/orders/{order}/status", rider["token"], {"status": "DELIVERED"})
                del carrying[order]
        time.sleep(1)


def place_order(i):
    # Sleep until this order's slot, measured from the common start (not from when a worker picks it up).
    time.sleep(max(0.0, started + i * args.seconds / args.orders - time.time()))
    customer = random.choice(actors["customers"])
    restaurant = random.choice(actors["restaurants"])
    code, order = call("POST", "/api/orders", customer["token"],
                       {"restaurant_id": restaurant["id"], "items": [{"name": "biryani", "qty": 1, "price": 220}]},
                       headers={"Idempotency-Key": str(uuid.uuid4())})
    if code not in (200, 201):
        return
    event = json.dumps({"id": "evt_" + uuid.uuid4().hex, "type": "payment.succeeded",
                        "data": {"order_id": order["id"], "amount": order["total"]}}).encode()
    t = str(int(time.time()))
    sig = hmac.new(SECRET, t.encode() + b"." + event, hashlib.sha256).hexdigest()
    call("POST", "/api/payments/webhook", raw=event, headers={"X-Signature": f"t={t},v1={sig}"})
    for step in ("ACCEPTED", "READY"):
        if step == "READY":
            with lock:
                ready_at[order["id"]] = time.time()
        call("POST", f"/api/orders/{order['id']}/status", restaurant["token"], {"status": step})


def mine():
    """Assigned orders from this run. Riders may also be offered orders somebody else left waiting nearby."""
    with lock:
        return assigned.keys() & ready_at.keys()


riders = [threading.Thread(target=rider_loop, args=(r,), daemon=True) for r in actors["riders"]]
for t in riders:
    t.start()
time.sleep(5)   # every rider has sent a first location before orders arrive
started = time.time()
with ThreadPoolExecutor(max_workers=40) as pool:
    list(pool.map(place_order, range(args.orders)))
deadline = time.time() + 120
while len(mine()) < args.orders and time.time() < deadline:
    time.sleep(2)
stop.set()

wait.sort()
print(f"orders assigned: {len(mine())}/{args.orders} in {time.time() - started:.0f}s")
if wait:
    print(f"ready -> accepted: p50 {wait[len(wait) // 2]:.1f}s, p95 {wait[int(len(wait) * .95)]:.1f}s")
print(f"double-assignment or capacity violations: {len(violations)} {violations[:3]}")
print("errors:", dict(errors.most_common(8)) or "none")
raise SystemExit(1 if violations or errors or len(mine()) < args.orders else 0)
