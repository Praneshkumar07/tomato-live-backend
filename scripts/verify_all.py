#!/usr/bin/env python3
"""
Tomato Live — Full Evaluation Checklist Verifier (M1–M7 + Bonus Rate Limiting)
Runs end-to-end assertions against a live or local deployment.

Usage:
  python scripts/verify_all.py --base-url https://172.198.70.42.sslip.io
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import http.client
import json
import threading
import time
import urllib.parse
import uuid


class CheckFailed(Exception):
    pass


def req_http(method, url, body=None, headers=None, timeout=30, raw_body=None):
    parsed = urllib.parse.urlsplit(url)
    path = parsed.path + (f"?{parsed.query}" if parsed.query else "")
    if raw_body is not None:
        data = raw_body.encode("utf-8") if isinstance(raw_body, str) else raw_body
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
    else:
        data = None

    req_headers = {}
    if data is not None:
        req_headers["Content-Type"] = "application/json"
    if headers:
        req_headers.update(headers)

    conn_cls = http.client.HTTPSConnection if parsed.scheme == "https" else http.client.HTTPConnection
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    conn = conn_cls(parsed.hostname, port, timeout=timeout)
    try:
        conn.request(method, path, body=data, headers=req_headers)
        resp = conn.getresponse()
        raw = resp.read().decode("utf-8", errors="replace")
        resp_headers = {k.lower(): v for k, v in resp.getheaders()}
        try:
            payload = json.loads(raw) if raw else {}
        except Exception:
            payload = {"_raw": raw}
        return resp.status, resp_headers, payload
    finally:
        conn.close()


def sign_webhook(secret, raw_body, ts=None):
    ts = int(time.time()) if ts is None else ts
    sig = hmac.new(secret.encode("utf-8"), f"{ts}.{raw_body}".encode("utf-8"), hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def assert_error_format(payload, expected_status, label):
    for field in ("code", "message", "status", "timestamp"):
        if field not in payload:
            raise CheckFailed(f"{label}: missing error field '{field}' in {payload}")
    if payload["status"] != expected_status:
        raise CheckFailed(f"{label}: expected error.status={expected_status}, got {payload}")


def seed_actors(base, riders, restaurants, customers, lat, lng, capacity=2):
    code, _, data = req_http("POST", f"{base}/api/eval/actors", {
        "riders": riders,
        "restaurants": restaurants,
        "customers": customers,
        "near": {"lat": lat, "lng": lng},
        "rider_capacity": capacity,
    })
    if code != 200:
        raise CheckFailed(f"POST /api/eval/actors failed: HTTP {code} {data}")
    return data


def create_paid_ready_order(base, cust_token, rest_id, rest_token, d_lat, d_lng, secret, total=350.00):
    idem = f"verify-{uuid.uuid4()}"
    c, _, order = req_http(
        "POST", f"{base}/api/orders",
        {"restaurant_id": rest_id, "total": total, "delivery_lat": d_lat, "delivery_lng": d_lng},
        {"Authorization": f"Bearer {cust_token}", "Idempotency-Key": idem},
    )
    if c not in (200, 201):
        raise CheckFailed(f"Create order failed: {c} {order}")
    oid = order["id"]

    wh_body = json.dumps({
        "id": f"evt_verify_{uuid.uuid4().hex[:10]}",
        "type": "payment.succeeded",
        "data": {"order_id": oid, "amount": total},
    }, separators=(",", ":"))
    wc, _, wdata = req_http(
        "POST", f"{base}/api/payments/webhook",
        headers={"X-Signature": sign_webhook(secret, wh_body)},
        raw_body=wh_body,
    )
    if wc != 200 or wdata.get("duplicate") is not False:
        raise CheckFailed(f"Webhook failed: {wc} {wdata}")

    rest_auth = {"Authorization": f"Bearer {rest_token}"}
    for st in ("ACCEPTED", "READY"):
        sc, _, sdata = req_http("POST", f"{base}/api/orders/{oid}/status", {"status": st}, rest_auth)
        if sc != 200 or sdata.get("status") != st:
            raise CheckFailed(f"Transition to {st} failed: {sc} {sdata}")
    return oid


class SseCollector:
    """Streams GET /api/orders/:id/track in a background thread and parses SSE events."""

    def __init__(self, base_url, order_id, token):
        self.url = f"{base_url}/api/orders/{order_id}/track"
        self.token = token
        self.events = []
        self.error = None
        self._stop = threading.Event()
        self._conn = None
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self):
        self._thread.start()

    def stop(self):
        self._stop.set()
        if self._conn is not None:
            try:
                self._conn.close()
            except Exception:
                pass
        self._thread.join(timeout=3)

    def wait_for(self, predicate, timeout=15):
        deadline = time.time() + timeout
        while time.time() < deadline:
            for ev in list(self.events):
                if predicate(ev):
                    return ev
            time.sleep(0.2)
        return None

    def _run(self):
        parsed = urllib.parse.urlsplit(self.url)
        conn_cls = http.client.HTTPSConnection if parsed.scheme == "https" else http.client.HTTPConnection
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        try:
            self._conn = conn_cls(parsed.hostname, port, timeout=45)
            self._conn.request("GET", parsed.path, headers={
                "Authorization": f"Bearer {self.token}",
                "Accept": "text/event-stream",
            })
            resp = self._conn.getresponse()
            if resp.status != 200:
                self.error = f"SSE HTTP {resp.status}"
                return

            event_name = None
            data_lines = []
            while not self._stop.is_set():
                line_bytes = resp.fp.readline()
                if not line_bytes:
                    break
                line = line_bytes.decode("utf-8", errors="replace").rstrip("\r\n")
                if line.startswith(":"):
                    continue
                if line == "":
                    if data_lines:
                        raw_json = "\n".join(data_lines)
                        try:
                            self.events.append((event_name or "message", json.loads(raw_json)))
                        except Exception:
                            pass
                    event_name = None
                    data_lines = []
                elif line.startswith("event:"):
                    event_name = line[6:].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[5:].strip())
        except Exception as ex:
            if not self._stop.is_set():
                self.error = str(ex)


def main():
    parser = argparse.ArgumentParser(description="Verify all Tomato Live checklist requirements")
    parser.add_argument("--base-url", default="https://172.198.70.42.sslip.io")
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    results = []

    def run_check(name, fn):
        print(f"\n--- {name} ---")
        try:
            detail = fn()
            print(f"PASS: {detail}")
            results.append((name, True, detail))
        except Exception as ex:
            print(f"FAIL: {ex}")
            results.append((name, False, str(ex)))

    # =========================================================================
    # Pre-arm M3 Offline Detection (60s silence timer runs in background)
    # Isolated coordinates: Delhi (28.6139, 77.2090)
    # =========================================================================
    offline_actors = seed_actors(base, 1, 1, 1, 28.6139, 77.2090, capacity=2)
    offline_rider = offline_actors["riders"][0]
    c_ping, _, _ = req_http(
        "POST", f"{base}/api/riders/{offline_rider['id']}/location",
        {"lat": 28.6140, "lng": 77.2091},
        {"Authorization": f"Bearer {offline_rider['token']}"},
    )
    if c_ping != 200:
        raise RuntimeError(f"Initial offline-test rider ping failed: {c_ping}")
    offline_ping_ts = time.time()

    # =========================================================================
    # 1. M1 + Engineering: Health, OpenAPI /docs, Auth, Roles, Validation, Error Format
    # =========================================================================
    def check_m1():
        hc, _, hdata = req_http("GET", f"{base}/health")
        if hc != 200 or hdata.get("status") != "ok":
            raise CheckFailed(f"/health returned {hc} {hdata}")

        dc, _, _ = req_http("GET", f"{base}/docs")
        if dc not in (200, 301, 302):
            raise CheckFailed(f"/docs returned {dc}")

        oc, _, odata = req_http("GET", f"{base}/v3/api-docs")
        if oc != 200 or "paths" not in odata:
            raise CheckFailed(f"/v3/api-docs returned {oc}")

        # Missing JWT -> 401 uniform error
        uc, _, udata = req_http("GET", f"{base}/api/orders/{uuid.uuid4()}")
        if uc != 401:
            raise CheckFailed(f"Unauthenticated GET expected 401, got {uc}")
        assert_error_format(udata, 401, "401 error")

        # Seed actors for role & validation checks (Chennai coords)
        actors = seed_actors(base, 2, 1, 2, 13.0827, 80.2707, capacity=2)
        for k in ("riders", "restaurants", "customers"):
            if not actors.get(k):
                raise CheckFailed(f"/api/eval/actors missing {k}")
        if "capacity" not in actors["riders"][0]:
            raise CheckFailed("Eval rider missing capacity field")

        # Role enforcement: RIDER cannot create order -> 403
        fc, _, fdata = req_http(
            "POST", f"{base}/api/orders",
            {"restaurant_id": actors["restaurants"][0]["id"], "total": 100.0, "delivery_lat": 13.09, "delivery_lng": 80.28},
            {"Authorization": f"Bearer {actors['riders'][0]['token']}", "Idempotency-Key": f"role-{uuid.uuid4()}"},
        )
        if fc != 403:
            raise CheckFailed(f"RIDER creating order expected 403, got {fc} {fdata}")
        assert_error_format(fdata, 403, "403 error")

        # Input validation: negative total -> 400
        vc, _, vdata = req_http(
            "POST", f"{base}/api/orders",
            {"restaurant_id": actors["restaurants"][0]["id"], "total": -50.0, "delivery_lat": 13.09, "delivery_lng": 80.28},
            {"Authorization": f"Bearer {actors['customers'][0]['token']}", "Idempotency-Key": f"val-{uuid.uuid4()}"},
        )
        if vc != 400:
            raise CheckFailed(f"Negative total expected 400, got {vc} {vdata}")
        assert_error_format(vdata, 400, "400 validation error")

        return f"/health=200, /docs={dc}, /v3/api-docs={len(odata['paths'])} paths, 401/403/400 verified"

    run_check("M1 — Auth, Roles, Validation, Error Format & Docs", check_m1)

    # =========================================================================
    # 2. M2 + M6: Idempotency, State Machine, Cancellation & Signed Payment Webhook
    # =========================================================================
    shared = {}

    def check_m2_m6():
        actors = seed_actors(base, 1, 1, 2, 13.0827, 80.2707, capacity=2)
        c1 = actors["customers"][0]
        c2 = actors["customers"][1]
        rest = actors["restaurants"][0]
        cust_auth = {"Authorization": f"Bearer {c1['token']}"}
        rest_auth = {"Authorization": f"Bearer {rest['token']}"}

        # Idempotent creation
        idem_key = f"idem-{uuid.uuid4()}"
        body = {"restaurant_id": rest["id"], "total": 420.50, "delivery_lat": 13.090, "delivery_lng": 80.280}
        code1, _, o1 = req_http("POST", f"{base}/api/orders", body, {**cust_auth, "Idempotency-Key": idem_key})
        code2, _, o2 = req_http("POST", f"{base}/api/orders", body, {**cust_auth, "Idempotency-Key": idem_key})
        if code1 not in (200, 201) or code2 not in (200, 201):
            raise CheckFailed(f"Order create failed: {code1}, {code2}")
        if o1["id"] != o2["id"]:
            raise CheckFailed(f"Idempotency violated: {o1['id']} != {o2['id']}")
        for field in ("id", "status", "total"):
            if field not in o1:
                raise CheckFailed(f"Order JSON missing required field '{field}'")

        oid = o1["id"]

        # GET /api/orders/:id check (owner allowed, other customer forbidden)
        gc, _, gdata = req_http("GET", f"{base}/api/orders/{oid}", headers=cust_auth)
        if gc != 200 or gdata["id"] != oid:
            raise CheckFailed(f"GET /api/orders/:id failed: {gc} {gdata}")
        oc_forb, _, _ = req_http("GET", f"{base}/api/orders/{oid}", headers={"Authorization": f"Bearer {c2['token']}"})
        if oc_forb != 403:
            raise CheckFailed(f"Other customer GET order expected 403, got {oc_forb}")

        # Illegal transition 1: ACCEPTED before payment succeeds -> rejected
        ac_unpaid, _, adata = req_http("POST", f"{base}/api/orders/{oid}/status", {"status": "ACCEPTED"}, rest_auth)
        if ac_unpaid not in (400, 409):
            raise CheckFailed(f"Unpaid ACCEPTED expected 400/409, got {ac_unpaid} {adata}")

        # Illegal transition 2: PLACED -> READY skipping ACCEPTED -> rejected
        sk, _, _ = req_http("POST", f"{base}/api/orders/{oid}/status", {"status": "READY"}, rest_auth)
        if sk not in (400, 409):
            raise CheckFailed(f"PLACED->READY skip expected 400/409, got {sk}")

        # M6 Webhook: forged signature -> 401
        event_id = f"evt_m6_{uuid.uuid4().hex[:8]}"
        wh_body = json.dumps({
            "id": event_id,
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": 420.50},
        }, separators=(",", ":"))
        now_ts = int(time.time())

        fc, _, fdata = req_http(
            "POST", f"{base}/api/payments/webhook",
            headers={"X-Signature": f"t={now_ts},v1=deadbeef"},
            raw_body=wh_body,
        )
        if fc != 401:
            raise CheckFailed(f"Forged webhook expected 401, got {fc} {fdata}")

        # M6 Webhook: stale timestamp (>5 min old replay) -> 401
        stale_sig = sign_webhook(args.webhook_secret, wh_body, ts=now_ts - 400)
        sc, _, sdata = req_http(
            "POST", f"{base}/api/payments/webhook",
            headers={"X-Signature": stale_sig},
            raw_body=wh_body,
        )
        if sc != 401:
            raise CheckFailed(f"Stale webhook expected 401, got {sc} {sdata}")

        # M6 Webhook: valid signature -> 200 duplicate=false
        valid_sig = sign_webhook(args.webhook_secret, wh_body, ts=now_ts)
        vc, _, vdata = req_http(
            "POST", f"{base}/api/payments/webhook",
            headers={"X-Signature": valid_sig},
            raw_body=wh_body,
        )
        if vc != 200 or vdata.get("duplicate") is not False:
            raise CheckFailed(f"Valid webhook expected 200 duplicate=false, got {vc} {vdata}")

        # M6 Webhook: duplicate replay -> 200 duplicate=true (idempotent)
        rc, _, rdata = req_http(
            "POST", f"{base}/api/payments/webhook",
            headers={"X-Signature": valid_sig},
            raw_body=wh_body,
        )
        if rc != 200 or rdata.get("duplicate") is not True:
            raise CheckFailed(f"Replayed webhook expected 200 duplicate=true, got {rc} {rdata}")

        # Now ACCEPTED succeeds after payment
        ac_ok, _, aok = req_http("POST", f"{base}/api/orders/{oid}/status", {"status": "ACCEPTED"}, rest_auth)
        if ac_ok != 200 or aok.get("status") != "ACCEPTED":
            raise CheckFailed(f"Paid ACCEPTED failed: {ac_ok} {aok}")

        # Cancellation rule check on a fresh order
        cc_create, _, co = req_http(
            "POST", f"{base}/api/orders", body,
            {**cust_auth, "Idempotency-Key": f"cancel-{uuid.uuid4()}"},
        )
        c_cancel, _, cdata = req_http("POST", f"{base}/api/orders/{co['id']}/status", {"status": "CANCELLED"}, cust_auth)
        if c_cancel != 200 or cdata.get("status") != "CANCELLED":
            raise CheckFailed(f"Cancel PLACED order failed: {c_cancel} {cdata}")
        c_after, _, _ = req_http("POST", f"{base}/api/orders/{co['id']}/status", {"status": "ACCEPTED"}, rest_auth)
        if c_after not in (400, 409):
            raise CheckFailed(f"Transition out of CANCELLED expected 400/409, got {c_after}")

        # Save an unpaid order for M7 AI Support check later
        _, _, unpaid_o = req_http(
            "POST", f"{base}/api/orders", body,
            {**cust_auth, "Idempotency-Key": f"support-{uuid.uuid4()}"},
        )
        shared["unpaid_order_id"] = unpaid_o["id"]
        shared["support_cust_token"] = c1["token"]
        shared["other_cust_token"] = c2["token"]

        return "Idempotent create, illegal transitions blocked, cancel rules enforced, forged/stale=401, replay dedup=true"

    run_check("M2 & M6 — State Machine, Idempotency & Payment Webhook", check_m2_m6)

    # =========================================================================
    # 3. M3 (Nearest Rider) + M4 (30s Offer Timeout, Late Accept 409 & Rollover)
    # Isolated coordinates: Mumbai (19.0760, 72.8777)
    # =========================================================================
    def check_m4_timeout_rollover():
        actors = seed_actors(base, 2, 1, 1, 19.0760, 72.8777, capacity=2)
        near_rider = actors["riders"][0]
        far_rider = actors["riders"][1]
        rest = actors["restaurants"][0]
        cust = actors["customers"][0]

        # Place near_rider ~0.1km away, far_rider ~2.5km away
        req_http("POST", f"{base}/api/riders/{near_rider['id']}/location",
                 {"lat": 19.0765, "lng": 72.8780}, {"Authorization": f"Bearer {near_rider['token']}"})
        req_http("POST", f"{base}/api/riders/{far_rider['id']}/location",
                 {"lat": 19.0980, "lng": 72.8850}, {"Authorization": f"Bearer {far_rider['token']}"})

        oid = create_paid_ready_order(base, cust["token"], rest["id"], rest["token"], 19.0850, 72.8850, args.webhook_secret)

        # Wait up to 6s for near_rider to receive the offer
        near_offer_id = None
        for _ in range(12):
            _, _, odata = req_http("GET", f"{base}/api/riders/{near_rider['id']}/offers",
                                   headers={"Authorization": f"Bearer {near_rider['token']}"})
            for o in odata.get("offers", []):
                if o["order_id"] == oid:
                    near_offer_id = o["offer_id"]
                    break
            if near_offer_id:
                break
            time.sleep(0.5)

        if not near_offer_id:
            raise CheckFailed("Nearest rider did not receive dispatch offer within 6s")

        # Keep both riders online while intentionally letting the 30s offer expire
        print("      Waiting 32s to test 30-second offer timeout & rollover to next nearest rider...")
        for _ in range(2):
            time.sleep(16)
            req_http("POST", f"{base}/api/riders/{near_rider['id']}/location",
                     {"lat": 19.0765, "lng": 72.8780}, {"Authorization": f"Bearer {near_rider['token']}"})
            req_http("POST", f"{base}/api/riders/{far_rider['id']}/location",
                     {"lat": 19.0980, "lng": 72.8850}, {"Authorization": f"Bearer {far_rider['token']}"})

        # Late acceptance by near_rider MUST fail with 409
        late_code, _, late_data = req_http(
            "POST", f"{base}/api/riders/{near_rider['id']}/offers/{near_offer_id}/accept",
            headers={"Authorization": f"Bearer {near_rider['token']}"},
        )
        if late_code != 409:
            raise CheckFailed(f"Late accept after 30s expected 409, got {late_code} {late_data}")

        # Order must automatically roll over to far_rider
        far_offer_id = None
        for _ in range(16):
            _, _, fdata = req_http("GET", f"{base}/api/riders/{far_rider['id']}/offers",
                                   headers={"Authorization": f"Bearer {far_rider['token']}"})
            for o in fdata.get("offers", []):
                if o["order_id"] == oid:
                    far_offer_id = o["offer_id"]
                    break
            if far_offer_id:
                break
            time.sleep(0.5)

        if not far_offer_id:
            raise CheckFailed("Expired offer did not roll over to the second nearest rider")

        ac, _, adata = req_http(
            "POST", f"{base}/api/riders/{far_rider['id']}/offers/{far_offer_id}/accept",
            headers={"Authorization": f"Bearer {far_rider['token']}"},
        )
        if ac != 200 or adata.get("status") != "ACCEPTED":
            raise CheckFailed(f"Second rider accept failed: {ac} {adata}")

        return f"Nearest rider got offer first; late accept rejected ({late_code} {late_data.get('code')}); rolled over & accepted by 2nd rider"

    run_check("M3/M4 — Nearest Rider, 30s Timeout, Late Accept 409 & Rollover", check_m4_timeout_rollover)

    # =========================================================================
    # 4. M5: Live SSE Tracking & Dynamic Haversine ETA
    # Isolated coordinates: Hyderabad (17.3850, 78.4867)
    # =========================================================================
    def check_m5_sse():
        actors = seed_actors(base, 1, 1, 1, 17.3850, 78.4867, capacity=2)
        rider = actors["riders"][0]
        rest = actors["restaurants"][0]
        cust = actors["customers"][0]
        rider_auth = {"Authorization": f"Bearer {rider['token']}"}

        # Start rider near restaurant; customer ~4km away
        req_http("POST", f"{base}/api/riders/{rider['id']}/location", {"lat": 17.3855, "lng": 78.4870}, rider_auth)
        oid = create_paid_ready_order(base, cust["token"], rest["id"], rest["token"], 17.4200, 78.4867, args.webhook_secret)

        sse = SseCollector(base, oid, cust["token"])
        sse.start()
        try:
            snap = sse.wait_for(lambda ev: ev[0] == "snapshot", timeout=10)
            if not snap:
                raise CheckFailed(f"Did not receive initial SSE snapshot (err={sse.error})")

            # Rider polls & accepts offer
            offer_id = None
            for _ in range(12):
                _, _, odata = req_http("GET", f"{base}/api/riders/{rider['id']}/offers", headers=rider_auth)
                for o in odata.get("offers", []):
                    if o["order_id"] == oid:
                        offer_id = o["offer_id"]
                        break
                if offer_id:
                    break
                time.sleep(0.5)
            if not offer_id:
                raise CheckFailed("Rider did not get offer during SSE test")

            req_http("POST", f"{base}/api/riders/{rider['id']}/offers/{offer_id}/accept", headers=rider_auth)
            req_http("POST", f"{base}/api/orders/{oid}/status", {"status": "PICKED_UP"}, rider_auth)

            ev_picked = sse.wait_for(lambda ev: ev[0] == "update" and ev[1].get("status") == "PICKED_UP", timeout=10)
            if not ev_picked:
                raise CheckFailed(f"No SSE update for PICKED_UP (events={len(sse.events)})")
            dist_before = ev_picked[1]["distance_km"]
            eta_before = ev_picked[1]["eta_minutes"]

            # Move rider much closer to customer (from 17.3855 -> 17.4150, target 17.4200)
            req_http("POST", f"{base}/api/riders/{rider['id']}/location", {"lat": 17.4150, "lng": 78.4867}, rider_auth)
            ev_moved = sse.wait_for(
                lambda ev: ev[0] == "update" and ev[1].get("rider_lat") is not None and abs(ev[1]["rider_lat"] - 17.4150) < 0.001,
                timeout=10,
            )
            if not ev_moved:
                raise CheckFailed("No SSE location update received after rider GPS ping")
            dist_after = ev_moved[1]["distance_km"]
            eta_after = ev_moved[1]["eta_minutes"]
            if dist_after >= dist_before:
                raise CheckFailed(f"Distance did not decrease as rider moved closer: {dist_before} -> {dist_after}")

            # Deliver order
            req_http("POST", f"{base}/api/orders/{oid}/status", {"status": "DELIVERED"}, rider_auth)
            ev_done = sse.wait_for(lambda ev: ev[0] == "update" and ev[1].get("status") == "DELIVERED", timeout=10)
            if not ev_done or ev_done[1].get("eta_minutes") != 0:
                raise CheckFailed(f"No DELIVERED SSE event with eta=0 (got {ev_done})")

            shared["delivered_order_id"] = oid
            shared["delivered_cust_token"] = cust["token"]
            return f"SSE snapshot + {len(sse.events)-1} updates received; dist {dist_before}km->{dist_after}km, ETA {eta_before}m->{eta_after}m->0m"
        finally:
            sse.stop()

    run_check("M5 — Live SSE Tracking & Dynamic Haversine ETA", check_m5_sse)

    # =========================================================================
    # 5. M7: Grounded AI Support & Delay Classifier
    # =========================================================================
    def check_m7_ai_support():
        # 1. Unpaid PLACED order
        c1, _, d1 = req_http(
            "POST", f"{base}/api/support/ask",
            {"order_id": shared["unpaid_order_id"], "question": "Where is my order and why is it late?"},
            {"Authorization": f"Bearer {shared['support_cust_token']}"},
        )
        if c1 != 200:
            raise CheckFailed(f"AI support failed: {c1} {d1}")
        if d1.get("status") != "PLACED" or d1.get("grounded") is not True:
            raise CheckFailed(f"Expected grounded PLACED response, got {d1}")
        if not d1.get("tools_called"):
            raise CheckFailed(f"Expected non-empty tools_called, got {d1}")
        dc = d1.get("delay_classification", {})
        if dc.get("reason") != "PAYMENT_PENDING":
            raise CheckFailed(f"Expected delay reason PAYMENT_PENDING, got {dc}")

        # 2. Delivered order (confirms it reads real state, never invents status)
        c2, _, d2 = req_http(
            "POST", f"{base}/api/support/ask",
            {"order_id": shared["delivered_order_id"], "question": "Where is my order right now?"},
            {"Authorization": f"Bearer {shared['delivered_cust_token']}"},
        )
        if c2 != 200 or d2.get("status") != "DELIVERED":
            raise CheckFailed(f"Delivered order AI support mismatch: {c2} {d2}")
        if d2.get("delay_classification", {}).get("reason") != "DELIVERED":
            raise CheckFailed(f"Expected delay reason DELIVERED, got {d2.get('delay_classification')}")

        # 3. Cross-user access blocked -> 403
        c3, _, _ = req_http(
            "POST", f"{base}/api/support/ask",
            {"order_id": shared["unpaid_order_id"], "question": "Show me this order"},
            {"Authorization": f"Bearer {shared['other_cust_token']}"},
        )
        if c3 != 403:
            raise CheckFailed(f"Cross-user support ask expected 403, got {c3}")

        return f"Grounded=true, tools={d1['tools_called']}, delay={dc['reason']} / DELIVERED, cross-user=403"

    run_check("M7 — Grounded AI Support, Tool Calls & Delay Classifier", check_m7_ai_support)

    # =========================================================================
    # 6. Bonus (+30): Redis Sliding-Window Rate Limiter (20/min on /api/support/ask)
    # =========================================================================
    def check_bonus_rate_limit():
        actors = seed_actors(base, 1, 1, 1, 13.0827, 80.2707, capacity=2)
        c_tok = actors["customers"][0]["token"]
        r_id = actors["restaurants"][0]["id"]
        _, _, o = req_http(
            "POST", f"{base}/api/orders",
            {"restaurant_id": r_id, "total": 199.0, "delivery_lat": 13.09, "delivery_lng": 80.28},
            {"Authorization": f"Bearer {c_tok}", "Idempotency-Key": f"rl-{uuid.uuid4()}"},
        )
        oid = o["id"]

        def hit(i):
            return req_http(
                "POST", f"{base}/api/support/ask",
                {"order_id": oid, "question": f"Status {i}"},
                {"Authorization": f"Bearer {c_tok}"},
            )

        with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
            responses = list(pool.map(hit, range(23)))

        ok_count = sum(1 for code, _, _ in responses if code == 200)
        rl_responses = [(code, hdrs, body) for code, hdrs, body in responses if code == 429]
        if ok_count != 20 or len(rl_responses) < 1:
            raise CheckFailed(f"Expected 20 OK and >=1 429, got {ok_count} OK and {len(rl_responses)} x 429")

        _, rl_hdrs, rl_body = rl_responses[0]
        if "retry-after" not in rl_hdrs or "x-ratelimit-limit" not in rl_hdrs:
            raise CheckFailed(f"Missing rate-limit headers in 429 response: {rl_hdrs}")
        assert_error_format(rl_body, 429, "429 rate limit error")

        return f"20 allowed, {len(rl_responses)} blocked with 429 (X-RateLimit-Limit={rl_hdrs['x-ratelimit-limit']}, Retry-After={rl_hdrs['retry-after']}s)"

    run_check("Bonus (+30) — Redis Sliding-Window Rate Limiting", check_bonus_rate_limit)

    # =========================================================================
    # 7. M3: 60-Second Offline Detection & Re-Online Recovery
    # =========================================================================
    def check_m3_offline():
        remaining = 63.0 - (time.time() - offline_ping_ts)
        if remaining > 0:
            print(f"      Waiting {remaining:.1f}s for 60-second rider silence TTL to expire...")
            time.sleep(remaining)

        r = offline_actors["riders"][0]
        rest = offline_actors["restaurants"][0]
        cust = offline_actors["customers"][0]
        r_auth = {"Authorization": f"Bearer {r['token']}"}

        oid = create_paid_ready_order(base, cust["token"], rest["id"], rest["token"], 28.6200, 77.2150, args.webhook_secret)
        time.sleep(3)

        _, _, odata = req_http("GET", f"{base}/api/riders/{r['id']}/offers", headers=r_auth)
        if any(o["order_id"] == oid for o in odata.get("offers", [])):
            raise CheckFailed("Silent rider (>60s) still received a dispatch offer!")

        # Rider pings again -> comes back online -> sweeper dispatches the waiting order
        req_http("POST", f"{base}/api/riders/{r['id']}/location", {"lat": 28.6140, "lng": 77.2091}, r_auth)
        got_after_online = False
        for _ in range(14):
            _, _, odata2 = req_http("GET", f"{base}/api/riders/{r['id']}/offers", headers=r_auth)
            if any(o["order_id"] == oid for o in odata2.get("offers", [])):
                got_after_online = True
                break
            time.sleep(0.5)
        if not got_after_online:
            raise CheckFailed("Rider did not receive waiting order after coming back online")

        return "Silent rider (>60s) skipped during dispatch, then received offer upon pinging back online"

    run_check("M3 — 60-Second Rider Offline Detection & Recovery", check_m3_offline)

    # =========================================================================
    # Scorecard
    # =========================================================================
    print("\n================ VERIFICATION SCORECARD ================")
    passed = 0
    for name, ok, detail in results:
        tag = "PASS" if ok else "FAIL"
        print(f"[{tag}] {name}")
        if ok:
            passed += 1
    print(f"Total: {passed}/{len(results)} suites passed")
    if passed != len(results):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
