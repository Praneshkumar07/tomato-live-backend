#!/usr/bin/env python3
"""
Tomato Live Load Simulator (G2)
Simulates moving riders and concurrent orders end-to-end, asserting:
  - Zero double assignments (every order assigned to at most 1 rider)
  - Zero rider capacity violations
  - Full lifecycle completion (PLACED -> PAID -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED)

Usage:
  python scripts/simulator.py --base-url http://localhost:8080 --orders 200 --riders 100
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import http.client
import json
import random
import threading
import time
import urllib.parse
import uuid

BASE_LAT = 12.9716
BASE_LNG = 77.5946

_thread_local = threading.local()


def _get_conn(parsed, timeout):
    key = (parsed.scheme, parsed.hostname, parsed.port)
    conn = getattr(_thread_local, "conn", None)
    if conn is not None and getattr(_thread_local, "conn_key", None) == key:
        return conn
    if conn is not None:
        try:
            conn.close()
        except Exception:
            pass
    if parsed.scheme == "https":
        conn = http.client.HTTPSConnection(parsed.hostname, parsed.port or 443, timeout=timeout)
    else:
        conn = http.client.HTTPConnection(parsed.hostname, parsed.port or 80, timeout=timeout)
    _thread_local.conn = conn
    _thread_local.conn_key = key
    return conn


def _reset_conn():
    conn = getattr(_thread_local, "conn", None)
    if conn is not None:
        try:
            conn.close()
        except Exception:
            pass
    _thread_local.conn = None


def http_json(method, url, body=None, headers=None, timeout=30, retries=3, raw_body=None):
    parsed = urllib.parse.urlsplit(url)
    path = parsed.path + (f"?{parsed.query}" if parsed.query else "")
    if raw_body is not None:
        data = raw_body.encode("utf-8") if isinstance(raw_body, str) else raw_body
    else:
        data = json.dumps(body).encode("utf-8") if body is not None else None

    req_headers = {"Content-Type": "application/json", "Connection": "keep-alive"}
    if headers:
        req_headers.update(headers)

    last_err = None
    for attempt in range(retries):
        try:
            conn = _get_conn(parsed, timeout)
            conn.request(method, path, body=data, headers=req_headers)
            resp = conn.getresponse()
            raw = resp.read().decode("utf-8")
            if resp.will_close:
                _reset_conn()
            try:
                payload = json.loads(raw) if raw else {}
            except Exception:
                payload = {"raw": raw}
            return resp.status, payload
        except (http.client.HTTPException, OSError, TimeoutError) as e:
            last_err = e
            _reset_conn()
            if attempt < retries - 1:
                time.sleep(0.2 * (attempt + 1) + random.uniform(0.0, 0.15))
    return 0, {"error": str(last_err)}


def sign_webhook(secret, raw_body_str):
    ts = int(time.time())
    signed = f"{ts}.{raw_body_str}".encode("utf-8")
    sig = hmac.new(secret.encode("utf-8"), signed, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="Tomato Live Simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=40)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    parser.add_argument("--timeout", type=int, default=150)
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    t_start = time.time()

    print(f"[1/4] Seeding actors at {base} ({args.riders} riders, {args.restaurants} restaurants, {args.customers} customers)...")
    code, actors = http_json("POST", f"{base}/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "near": {"lat": BASE_LAT, "lng": BASE_LNG},
        "rider_capacity": args.capacity,
    })
    if code != 200:
        raise RuntimeError(f"Failed to seed actors: HTTP {code} -> {actors}")

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    # Shared metrics protected by a lock
    lock = threading.Lock()
    stop_event = threading.Event()
    order_assignments = {}      # order_id -> set of rider_ids that accepted it
    delivered_orders = set()
    double_assignments = 0
    capacity_violations = 0
    pings_sent = 0
    errors = []

    def rider_loop(rider):
        nonlocal double_assignments, capacity_violations, pings_sent
        rid = rider["id"]
        token = rider["token"]
        cap = rider["capacity"]
        auth = {"Authorization": f"Bearer {token}"}

        lat = BASE_LAT + random.uniform(-0.02, 0.02)
        lng = BASE_LNG + random.uniform(-0.02, 0.02)
        active = []
        last_ping = 0.0

        time.sleep(random.uniform(0.0, 2.5))

        while not stop_event.is_set():
            now = time.time()
            # Move slightly and ping location every ~5 seconds
            if now - last_ping >= 5.0 or last_ping == 0.0:
                lat += random.uniform(-0.0005, 0.0005)
                lng += random.uniform(-0.0005, 0.0005)
                c, _ = http_json("POST", f"{base}/api/riders/{rid}/location", {"lat": lat, "lng": lng}, auth)
                if c == 200:
                    with lock:
                        pings_sent += 1
                last_ping = now

            # Poll pending dispatch offers
            if len(active) < cap:
                c, resp = http_json("GET", f"{base}/api/riders/{rid}/offers", headers=auth)
                if c == 200:
                    for offer in resp.get("offers", []):
                        offer_id = offer["offer_id"]
                        order_id = offer["order_id"]
                        ac, aresp = http_json(
                            "POST",
                            f"{base}/api/riders/{rid}/offers/{offer_id}/accept",
                            headers=auth,
                        )
                        if ac == 200:
                            active.append(order_id)
                            with lock:
                                assigned = order_assignments.setdefault(order_id, set())
                                assigned.add(rid)
                                if len(assigned) > 1:
                                    double_assignments += 1
                                if len(active) > cap:
                                    capacity_violations += 1

            # Progress one active order: PICKED_UP -> DELIVERED
            if active:
                oid = active.pop(0)
                c1, r1 = http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "PICKED_UP"}, auth)
                if c1 != 200:
                    with lock:
                        errors.append(f"PICKED_UP failed for {oid}: {c1} {r1}")
                    continue
                time.sleep(0.2)
                c2, r2 = http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "DELIVERED"}, auth)
                if c2 == 200:
                    with lock:
                        delivered_orders.add(oid)
                else:
                    with lock:
                        errors.append(f"DELIVERED failed for {oid}: {c2} {r2}")

            time.sleep(1.5)

    print(f"[2/4] Starting {len(riders)} moving rider threads...")
    rider_threads = []
    for r in riders:
        t = threading.Thread(target=rider_loop, args=(r,), daemon=True)
        t.start()
        rider_threads.append(t)

    # Give riders 2 seconds to register initial GPS locations in Redis GEO
    time.sleep(2.0)

    def create_and_ready_order(idx):
        cust = customers[idx % len(customers)]
        rest = restaurants[idx % len(restaurants)]
        total = round(random.uniform(150.0, 950.0), 2)
        d_lat = BASE_LAT + random.uniform(-0.025, 0.025)
        d_lng = BASE_LNG + random.uniform(-0.025, 0.025)

        c, order = http_json(
            "POST",
            f"{base}/api/orders",
            {"restaurant_id": rest["id"], "total": total, "delivery_lat": d_lat, "delivery_lng": d_lng},
            {"Authorization": f"Bearer {cust['token']}", "Idempotency-Key": f"sim-{idx}-{uuid.uuid4()}"},
        )
        if c not in (200, 201):
            return False, f"Order create failed: {c} {order}"

        order_id = order["id"]

        # Send signed payment webhook
        wh_body = json.dumps({
            "id": f"evt_sim_{idx}_{uuid.uuid4().hex[:8]}",
            "type": "payment.succeeded",
            "data": {"order_id": order_id, "amount": total},
        }, separators=(",", ":"))
        sig = sign_webhook(args.webhook_secret, wh_body)
        wc, wresp = http_json(
            "POST",
            f"{base}/api/payments/webhook",
            headers={"X-Signature": sig},
            raw_body=wh_body,
        )
        if wc != 200:
            return False, f"Webhook failed: {wc} {wresp}"

        rest_auth = {"Authorization": f"Bearer {rest['token']}"}
        c1, r1 = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "ACCEPTED"}, rest_auth)
        if c1 != 200:
            return False, f"ACCEPTED failed: {c1} {r1}"
        c2, r2 = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "READY"}, rest_auth)
        if c2 != 200:
            return False, f"READY failed: {c2} {r2}"

        return True, order_id

    print(f"[3/4] Dispatching {args.orders} concurrent orders...")
    ready_orders = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        futures = [pool.submit(create_and_ready_order, i) for i in range(args.orders)]
        for f in concurrent.futures.as_completed(futures):
            ok, info = f.result()
            if ok:
                ready_orders.append(info)
            else:
                errors.append(info)

    ready_set = set(ready_orders)
    print(f"      {len(ready_set)}/{args.orders} orders placed, paid, and marked READY. Waiting for deliveries...")

    deadline = time.time() + args.timeout
    while time.time() < deadline:
        with lock:
            done = len(delivered_orders & ready_set)
        if done >= len(ready_set):
            break
        print(f"      Progress: {done}/{len(ready_set)} delivered | pings={pings_sent}")
        time.sleep(3)

    stop_event.set()
    for t in rider_threads:
        t.join(timeout=2)

    sim_delivered = delivered_orders & ready_set
    elapsed = round(time.time() - t_start, 2)
    print("\n[4/4] === SIMULATION REPORT ===")
    print(f"Elapsed time         : {elapsed}s")
    print(f"Orders READY         : {len(ready_set)}/{args.orders}")
    print(f"Orders DELIVERED     : {len(sim_delivered)}/{len(ready_set)}")
    print(f"Location pings sent  : {pings_sent}")
    print(f"Double assignments   : {double_assignments}")
    print(f"Capacity violations  : {capacity_violations}")
    print(f"Errors               : {len(errors)}")
    if errors:
        for e in errors[:5]:
            print("  -", e)

    assert double_assignments == 0, "FAILED: Double assignment detected!"
    assert capacity_violations == 0, "FAILED: Rider capacity violation detected!"
    assert len(sim_delivered) == len(ready_set), "FAILED: Not all orders were delivered before timeout!"
    print("RESULT: PASS (Zero double assignments, zero capacity violations)")


if __name__ == "__main__":
    main()
