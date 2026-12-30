"""Exercise replay against a quiet disposable stack seeded with PulseKit ingest fixtures."""
import argparse
import concurrent.futures
import http.client
import json
import os
import statistics
import subprocess
import time
import uuid


def query(sql):
    return subprocess.check_output(
        ["psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-c", sql], timeout=10, text=True
    ).strip()


def totals():
    row = query("""
        SELECT (SELECT count(*) FROM pulse_events),
               (SELECT count(*) FROM pulse_event_work),
               (SELECT coalesce(sum(occurrences), 0) FROM pulse_module_alerts),
               (SELECT coalesce(sum(event_count), 0) FROM pulse_crash_issues)
    """)
    return tuple(map(int, row.split("|")))


def send(port, key):
    events = [
        dict(id=f"{key}-{i}", timestamp=int(time.time() * 1000), sessionId="probe",
             kind=kind, name="probe" + kind, source={"module": "ProbeModule"},
             attributes={"message": "bench", "api_class": "probe"})
        for i, kind in enumerate(("Runtime", "Crash", "Error", "Analytics"))
    ]
    identity = dict(projectId="pulse_ab25_1", platform="android", packageName="com.example.ab1",
                    deviceId="probe", installationId="probe", buildNumber=1, sdkVersion="1")
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
    try:
        start = time.monotonic()
        conn.request("POST", "/platform/pulse/ingest", json.dumps(dict(identity=identity, events=events)),
                     {"Content-Type": "application/json"})
        reply = conn.getresponse()
        body = json.loads(reply.read())
        if reply.status != 200 or body.get("data", body).get("accepted") != 4:
            raise RuntimeError(f"ingest failed, HTTP {reply.status}")
        return time.monotonic() - start
    finally:
        conn.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("ports", type=int, nargs="+")
    parser.add_argument("--batches", type=int, choices=range(1, 49), default=8)
    args = parser.parse_args()
    if os.getenv("PGHOST") != "127.0.0.1" or not os.getenv("PGDATABASE"):
        parser.error("Select an isolated loopback PostgreSQL database")
    if not all(1024 <= port <= 65535 for port in args.ports):
        parser.error("Invalid HTTP port")
    if not query("SELECT 1 FROM pulse_module_rules WHERE pattern='ProbeModule' AND status=1"):
        parser.error("Seed an enabled global ProbeModule rule")
    rows, pending, alerts, crashes = totals()
    if pending:
        parser.error("Start with an empty work table")
    n = args.batches
    expected = (rows + n * 4, 0, alerts + n, crashes + n * 2)
    keys = [uuid.uuid4().hex for _ in range(n)]
    for phase in ("first", "replay"):
        start = time.monotonic()
        with concurrent.futures.ThreadPoolExecutor(8) as pool:
            jobs = [pool.submit(send, args.ports[i % len(args.ports)], key) for i, key in enumerate(keys)]
            durations = [job.result() for job in jobs]
        done = time.monotonic()
        current = totals()
        print(phase, "events/s", round(n * 4 / (done - start), 1),
              "median_ms", round(statistics.median(durations) * 1000, 1), "pending", current[1])
        while current[1] and time.monotonic() - done < 30:
            time.sleep(0.05)
            current = totals()
        if current != expected:
            raise RuntimeError(f"expected {expected}, got {current}")
        print("verified", current)


if __name__ == "__main__":
    main()
