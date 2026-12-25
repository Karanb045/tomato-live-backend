#!/usr/bin/env python3
"""Exercise dispatch with 300 orders and 100 periodically pinging riders."""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import math
import os
import threading
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
NEAR = {"lat": 12.97, "lng": 77.59}
ITEM = {"name": "Phase 5 dispatch simulation", "qty": 1, "price": 100}
MAX_NETWORK_ATTEMPTS = 4
NETWORK_RETRY_BACKOFF_SECONDS = 0.25
RATE_LIMIT_RESPONSES = 0
RATE_LIMIT_LOCK = threading.Lock()


class TransientNetworkError(RuntimeError):
    pass


def read_webhook_secret():
    secret = os.environ.get("PAYMENT_WEBHOOK_SECRET")
    if secret:
        return secret

    env_file = ROOT / ".env"
    if env_file.exists():
        for line in env_file.read_text(encoding="utf-8").splitlines():
            name, separator, value = line.partition("=")
            if separator and name.strip() == "PAYMENT_WEBHOOK_SECRET":
                value = value.strip().strip("\"'")
                if value:
                    return value
    raise RuntimeError(
        "Set PAYMENT_WEBHOOK_SECRET or provide it in the repository-root .env file"
    )


def api_request(base_url, method, path, token=None, body=None, headers=None,
                expected=(200,), timeout=15, raw_body=None):
    request_headers = dict(headers or {})
    if token:
        request_headers["Authorization"] = "Bearer " + token
    data = raw_body
    if body is not None:
        if raw_body is not None:
            raise ValueError("Pass either body or raw_body, not both")
        data = json.dumps(body, separators=(",", ":")).encode("utf-8")
        request_headers["Content-Type"] = "application/json"

    request = urllib.request.Request(
        base_url + path, data=data, headers=request_headers, method=method
    )
    for attempt in range(1, MAX_NETWORK_ATTEMPTS + 1):
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                status = response.status
                content = response.read()
            break
        except urllib.error.HTTPError as error:
            status = error.code
            content = error.read()
            if status == 429:
                global RATE_LIMIT_RESPONSES
                with RATE_LIMIT_LOCK:
                    RATE_LIMIT_RESPONSES += 1
            break
        except (urllib.error.URLError, TimeoutError, OSError) as error:
            if attempt == MAX_NETWORK_ATTEMPTS:
                raise TransientNetworkError(
                    f"{method} {path} failed after {attempt} attempts: {error}"
                ) from error
            time.sleep(NETWORK_RETRY_BACKOFF_SECONDS * attempt)

    if status not in expected:
        message = content.decode("utf-8", errors="replace")[:500]
        raise RuntimeError(f"{method} {path} returned HTTP {status}: {message}")
    if not content:
        return status, None
    try:
        return status, json.loads(content)
    except json.JSONDecodeError as error:
        raise RuntimeError(f"{method} {path} returned invalid JSON") from error


def signed_payment(base_url, secret, order):
    event = {
        "id": "phase5-" + str(uuid.uuid4()),
        "type": "payment.succeeded",
        "data": {"order_id": order["id"], "amount": order["total"]},
    }
    raw_body = json.dumps(event, separators=(",", ":")).encode("utf-8")
    timestamp = str(int(time.time()))
    signed_bytes = timestamp.encode("ascii") + b"." + raw_body
    digest = hmac.new(secret.encode("utf-8"), signed_bytes, hashlib.sha256).hexdigest()
    _, response = api_request(
        base_url,
        "POST",
        "/api/payments/webhook",
        raw_body=raw_body,
        headers={
            "Content-Type": "application/json",
            "X-Signature": f"t={timestamp},v1={digest}",
        },
        expected=(200,),
        timeout=20,
    )
    return response


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True, help="Application root URL")
    parser.add_argument("--orders", type=int, default=300)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--duration-seconds", type=int, default=120)
    parser.add_argument("--rider-capacity", type=int, default=4)
    parser.add_argument("--drain-timeout-seconds", type=int, default=90)
    parser.add_argument(
        "--complete-orders",
        action="store_true",
        help="Have riders pick up and deliver accepted orders, releasing capacity",
    )
    return parser.parse_args()


def main():
    args = parse_args()
    if min(args.orders, args.riders, args.duration_seconds, args.rider_capacity) < 1:
        raise RuntimeError("Orders, riders, duration, and rider capacity must be positive")

    base_url = args.base_url.rstrip("/")
    secret = read_webhook_secret()
    _, actors = api_request(
        base_url,
        "POST",
        "/api/eval/actors",
        body={
            "riders": args.riders,
            "restaurants": args.orders,
            "customers": args.orders,
            "near": NEAR,
            "rider_capacity": args.rider_capacity,
        },
        expected=(200,),
        timeout=60,
    )
    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    if (len(riders), len(restaurants), len(customers)) != (
        args.riders, args.orders, args.orders
    ):
        raise RuntimeError("Eval actor endpoint returned an unexpected actor count")

    stop = threading.Event()
    lock = threading.Lock()
    ready_at = {}
    accepted = []
    pending_by_rider = {rider["id"]: {} for rider in riders}
    active_load_by_rider = {rider["id"]: 0 for rider in riders}
    client_network_errors = []
    app_errors = []
    client_network_error_count = 0
    app_error_count = 0
    peak_observed_load = {rider["id"]: 0 for rider in riders}

    def record_error(message, network=False):
        nonlocal client_network_error_count, app_error_count
        with lock:
            target = client_network_errors if network else app_errors
            if network:
                client_network_error_count += 1
            else:
                app_error_count += 1
            if len(target) < 10:
                target.append(message)

    def observe_capacity():
        for rider in riders:
            rider_id = rider["id"]
            observed = active_load_by_rider[rider_id] + len(pending_by_rider[rider_id])
            peak_observed_load[rider_id] = max(peak_observed_load[rider_id], observed)

    def rider_loop(index, rider):
        next_ping = 0.0
        consecutive_errors = 0
        while not stop.is_set():
            now = time.monotonic()
            try:
                if now >= next_ping:
                    drift = math.sin(now / 7.0 + index) * 0.0002
                    api_request(
                        base_url,
                        "POST",
                        f"/api/riders/{rider['id']}/location",
                        token=rider["token"],
                        body={"lat": NEAR["lat"] + drift, "lng": NEAR["lng"] + drift},
                    )
                    next_ping = now + 5.0

                _, offer_response = api_request(
                    base_url,
                    "GET",
                    f"/api/riders/{rider['id']}/offers",
                    token=rider["token"],
                )
                offers = offer_response["offers"]
                with lock:
                    pending_by_rider[rider["id"]] = {
                        offer["offer_id"]: offer["order_id"] for offer in offers
                    }
                    observe_capacity()

                for offer in offers:
                    status, _ = api_request(
                        base_url,
                        "POST",
                        f"/api/riders/{rider['id']}/offers/{offer['offer_id']}/accept",
                        token=rider["token"],
                        expected=(200, 409),
                    )
                    if status == 200:
                        assigned_at = time.monotonic()
                        with lock:
                            accepted.append({
                                "order_id": offer["order_id"],
                                "offer_id": offer["offer_id"],
                                "rider_id": rider["id"],
                                "assigned_at": assigned_at,
                            })
                            pending_by_rider[rider["id"]].pop(offer["offer_id"], None)
                            active_load_by_rider[rider["id"]] += 1
                            observe_capacity()
                        if args.complete_orders:
                            api_request(
                                base_url,
                                "POST",
                                f"/api/orders/{offer['order_id']}/status",
                                token=rider["token"],
                                body={"status": "PICKED_UP"},
                            )
                            api_request(
                                base_url,
                                "POST",
                                f"/api/orders/{offer['order_id']}/status",
                                token=rider["token"],
                                body={"status": "DELIVERED"},
                            )
                            with lock:
                                active_load_by_rider[rider["id"]] -= 1
                                observe_capacity()
                consecutive_errors = 0
            except Exception as error:  # Keep the remaining riders active on transient failures.
                record_error(f"Rider {index}: {error}", isinstance(error, TransientNetworkError))
                consecutive_errors += 1
                if consecutive_errors >= 10:
                    break
            stop.wait(1.0)

    rider_threads = [
        threading.Thread(target=rider_loop, args=(index, rider), daemon=True)
        for index, rider in enumerate(riders)
    ]
    for thread in rider_threads:
        thread.start()

    def prepare_order(index):
        customer = customers[index]
        restaurant = restaurants[index]
        _, order = api_request(
            base_url,
            "POST",
            "/api/orders",
            token=customer["token"],
            body={
                "restaurant_id": restaurant["id"],
                "items": [ITEM],
                "delivery_location": NEAR,
            },
            headers={"Idempotency-Key": str(uuid.uuid4())},
            expected=(201,),
        )
        signed_payment(base_url, secret, order)
        api_request(
            base_url,
            "POST",
            f"/api/orders/{order['id']}/status",
            token=restaurant["token"],
            body={"status": "ACCEPTED"},
        )
        with lock:
            ready_at[order["id"]] = time.monotonic()
        api_request(
            base_url,
            "POST",
            f"/api/orders/{order['id']}/status",
            token=restaurant["token"],
            body={"status": "READY"},
        )
        return order["id"], customer["token"]

    order_ids = []
    order_tokens = {}
    started_at = time.monotonic()
    interval = args.duration_seconds / args.orders
    with concurrent.futures.ThreadPoolExecutor(max_workers=50) as executor:
        futures = []
        for index in range(args.orders):
            target = started_at + index * interval
            delay = target - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            futures.append(executor.submit(prepare_order, index))
        submission_finished_at = time.monotonic()
        for index, future in enumerate(futures):
            try:
                order_id, customer_token = future.result()
                order_ids.append(order_id)
                order_tokens[order_id] = customer_token
            except Exception as error:
                record_error(f"Order {index}: {error}", isinstance(error, TransientNetworkError))

    deadline = time.monotonic() + args.drain_timeout_seconds
    expected_ready = set(order_ids)
    while time.monotonic() < deadline:
        with lock:
            assigned_ids = {assignment["order_id"] for assignment in accepted}
            all_riders_free = not any(active_load_by_rider.values())
        if expected_ready.issubset(assigned_ids) and (
            not args.complete_orders or all_riders_free
        ):
            break
        time.sleep(1)
    stop.set()
    for thread in rider_threads:
        thread.join(timeout=10)

    server_statuses = {}
    for order_id in order_ids:
        try:
            _, server_order = api_request(
                base_url,
                "GET",
                f"/api/orders/{order_id}",
                token=order_tokens[order_id],
                expected=(200,),
            )
            server_statuses[order_id] = server_order["status"]
        except Exception as error:
            record_error(f"Truth lookup {order_id}: {error}", isinstance(error, TransientNetworkError))

    with lock:
        assignments = list(accepted)
        pending = {key: dict(value) for key, value in pending_by_rider.items()}
        observed_loads = dict(peak_observed_load)
        current_loads = dict(active_load_by_rider)
    simulation_assignments = [
        assignment for assignment in assignments
        if assignment["order_id"] in expected_ready
    ]
    other_assignments = len(assignments) - len(simulation_assignments)
    counts_by_order = {}
    for assignment in assignments:
        counts_by_order.setdefault(assignment["order_id"], []).append(assignment["rider_id"])

    double_assignments = {
        order_id: assigned_riders
        for order_id, assigned_riders in counts_by_order.items()
        if len(assigned_riders) > 1
    }
    actual_capacities = {rider["id"]: rider["capacity"] for rider in riders}
    for rider_id, outstanding in pending.items():
        observed_loads[rider_id] = max(
            observed_loads.get(rider_id, 0),
            current_loads[rider_id] + len(outstanding),
        )
    over_capacity = {
        rider_id: load
        for rider_id, load in observed_loads.items()
        if load > actual_capacities[rider_id]
    }
    assigned_simulation_orders = {
        order_id for order_id, status in server_statuses.items()
        if status in {"ACCEPTED", "PICKED_UP", "DELIVERED"}
    }
    unassigned = expected_ready - assigned_simulation_orders
    free_capacity = sum(
        max(
            0,
            actual_capacities[rider_id]
            - current_loads[rider_id]
            - len(pending.get(rider_id, {})),
        )
        for rider_id in actual_capacities
    )
    stuck_while_free = sorted(unassigned) if free_capacity > 0 else []
    durations = sorted(
        assignment["assigned_at"] - ready_at[assignment["order_id"]]
        for assignment in simulation_assignments
        if assignment["order_id"] in ready_at
    )
    average_seconds = sum(durations) / len(durations) if durations else None
    p95_seconds = (
        durations[max(0, math.ceil(len(durations) * 0.95) - 1)] if durations else None
    )
    violations = bool(
        double_assignments or over_capacity or unassigned or
        client_network_error_count or app_error_count
    )

    print("Phase 5 dispatch simulation")
    print(f"Base URL: {base_url}")
    print(f"Orders ready: {len(expected_ready)} / {args.orders}")
    print(f"Order submission window: {submission_finished_at - started_at:.1f}s")
    print(f"Orders completed by riders: {args.complete_orders}")
    print(f"Accepted simulation assignments: {len(simulation_assignments)}")
    print(f"Other existing orders assigned to simulation riders: {other_assignments}")
    print(f"Double assignments: {len(double_assignments)}")
    print(f"Riders over capacity: {len(over_capacity)}")
    print(f"Orders stuck while a rider was free: {len(stuck_while_free)}")
    print(f"Unassigned orders after drain: {len(unassigned)}")
    print(f"Remaining free rider capacity: {free_capacity}")
    if average_seconds is None:
        print("Time to assign: unavailable (no completed assignments)")
    else:
        print(f"Time to assign: average {average_seconds:.3f}s; p95 {p95_seconds:.3f}s")
    print(f"Client network errors: {client_network_error_count}")
    for error in client_network_errors:
        print(f"  NETWORK: {error}")
    print(f"Application/order errors: {app_error_count}")
    print(f"Rate-limit responses (HTTP 429): {RATE_LIMIT_RESPONSES}")
    for error in app_errors:
        print(f"  ERROR: {error}")
    if double_assignments:
        print(f"  Affected orders: {list(double_assignments)[:10]}")
    if over_capacity:
        print(f"  Over-capacity riders: {over_capacity}")
    if stuck_while_free:
        print(f"  Stuck orders: {stuck_while_free[:10]}")
    print("RESULT: FAIL" if violations else "RESULT: PASS")
    return 1 if violations else 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as error:
        print(f"Simulation failed: {error}")
        raise SystemExit(1)
