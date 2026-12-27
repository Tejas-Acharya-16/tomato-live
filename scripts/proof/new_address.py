#!/usr/bin/env python3
"""Redis or PostgreSQL dies together with one server, and Docker starts both again. How long does it take until
each server reaches it again? Sometimes the two come back with each other's address. In every second round that is
forced: they are started in the order that gives the database a new address.

Each server is asked directly, without the load balancer, because that would hide a server that is still lost.

    WEBHOOK_SECRET=... ./deploy/setup.sh localhost
    WEBHOOK_SECRET=... python3 scripts/proof/new_address.py redis --minutes 15
"""
import argparse
import json
import random
import sys
import time
import urllib.error
import urllib.request

from chaos import COMPOSE, container, kill, sh

SERVERS = {"app": 8080, "app-2": 8081}


def ask(port, path, body=None, token=None):
    request = urllib.request.Request(f"http://127.0.0.1:{port}{path}", body and json.dumps(body).encode(), {
        "Content-Type": "application/json", **({"Authorization": "Bearer " + token} if token else {})})
    with urllib.request.urlopen(request, timeout=6) as response:
        return json.loads(response.read())


def address(service):
    return sh("sudo", "docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", container(service))


def swap(part, victim):
    """Docker gives a starting container the lowest free address. So the one with the higher address goes first."""
    last = {name: int(address(name).rsplit(".", 1)[1]) for name in (part, victim)}
    names = [container(name) for name in sorted(last, key=last.get, reverse=True)]
    sh("sudo", "docker", "stop", "-t", "0", *names)
    for name in names:
        sh("sudo", "docker", "start", name)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("part", choices=["redis", "postgres"])
    ap.add_argument("--minutes", type=float, default=15)
    ap.add_argument("--limit", type=float, default=20, help="seconds that are still fine")
    args = ap.parse_args()
    part = args.part
    rider = ask(8080, "/api/eval/actors", {"riders": 1, "restaurants": 1, "customers": 1})["riders"][0]
    end, times, moved, rounds = time.time() + args.minutes * 60, {"moved": [], "same": [], "killed": []}, 0, 0
    while time.time() < end:
        victim, rounds = random.choice(list(SERVERS)), rounds + 1
        before = address(part)
        kill(part, victim) if rounds % 2 else swap(part, victim)
        died, back = time.time(), {}
        while len(back) < 2 and time.time() - died < 900:
            for name, port in SERVERS.items():
                if name in back:
                    continue
                try:
                    if part == "redis":
                        ask(port, f"/api/riders/{rider['id']}/location", {"lat": 12.9, "lng": 77.6}, rider["token"])
                    else:
                        ask(port, "/health")  # reads from PostgreSQL
                    back[name] = time.time() - died
                except (OSError, ValueError):  # refused, 503 or no answer yet
                    pass
            time.sleep(.2)
        after = address(part)
        moved += before != after
        for name in SERVERS:
            times["killed" if name == victim else "moved" if before != after else "same"].append(back.get(name, 900))
        print(f"{time.strftime('%H:%M:%S')} {victim} and {part} killed, {part} {before} -> {after}: "
              + ", ".join(f"{name} back after {back.get(name, 900):.1f} s" for name in SERVERS), flush=True)
        if max(back.get(name, 900) for name in SERVERS) > 20:
            lines = sh(*COMPOSE, "logs", "--no-color", "--since", f"{int(time.time() - died) + 5}s", *SERVERS).splitlines()
            seen = [line[:260] for line in lines if any(word in line for word in
                    ("econnect", " WARN ", " ERROR ", "Caused by", "Starting Tomato", "Started Tomato"))]
            print("\n".join("    " + line for line in (seen if len(seen) < 60 else seen[:30] + seen[-30:])), flush=True)
        time.sleep(12)  # Docker waits longer and longer with a container that dies within 10 s

    print("\n| | Times | Typical | Slowest |\n|---|---|---|---|")
    for who, name in (("same", f"The server that stayed up, {part} has its old address"), ("moved", f"The server that stayed up, {part} has a new address"),
                      ("killed", "The server that was killed, start included")):
        t = sorted(times[who])
        if t:
            print(f"| {name} | {len(t)} | {t[len(t) // 2]:.1f} s | {t[-1]:.1f} s |")
    print(f"\n{part} had a new address {moved} times.")
    sys.exit(1 if max(max(t) for t in times.values() if t) > args.limit else 0)


if __name__ == "__main__":
    main()
