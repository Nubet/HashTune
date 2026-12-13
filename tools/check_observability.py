#!/usr/bin/env python3
"""Check provisioned dashboards, all PromQL expressions, scraping and log delivery through Grafana."""

import argparse
import json
import sys
import time
from urllib.parse import urlencode
from urllib.request import urlopen


def get(base, path, **params):
    query = "?" + urlencode(params) if params else ""
    with urlopen(base.rstrip("/") + path + query, timeout=15) as response:
        return json.load(response)


def check(base, require_trace=False):
    prometheus = "/api/datasources/proxy/uid/prometheus/api/v1/"
    up = get(base, prometheus + "query", query='up{job="hashtune"}')
    if not up["data"]["result"] or any(
        float(row["value"][1]) != 1 for row in up["data"]["result"]
    ):
        raise RuntimeError("Prometheus cannot scrape the backend management port")
    fresh = get(
        base,
        prometheus + "query",
        query="time() - hashtune_indexing_queue_refreshed_timestamp",
    )
    if not fresh["data"]["result"] or any(
        float(row["value"][1]) > 60 for row in fresh["data"]["result"]
    ):
        raise RuntimeError("Queue observation is missing or stale")
    catalog = get(
        base,
        prometheus + "query",
        query="time() - hashtune_catalog_refreshed_timestamp",
    )
    if not catalog["data"]["result"] or any(
        float(row["value"][1]) > 120 for row in catalog["data"]["result"]
    ):
        raise RuntimeError("PostgreSQL index size observation is missing or stale")
    checked = 0
    for uid in ("hashtune-ingestion", "hashtune-runtime"):
        dashboard = get(base, "/api/dashboards/uid/" + uid)["dashboard"]
        for panel in dashboard["panels"]:
            if panel.get("datasource", {}).get("uid") != "prometheus":
                continue
            for target in panel["targets"]:
                result = get(
                    base,
                    prometheus + "query",
                    query=target["expr"].replace("$traffic", "application"),
                )
                if result["status"] != "success":
                    raise RuntimeError(f"Invalid dashboard query: {panel['title']}")
                checked += 1
    rules = get(base, prometheus + "rules")["data"]["groups"]
    if not rules or any(
        rule.get("health") != "ok" for group in rules for rule in group["rules"]
    ):
        raise RuntimeError("Prometheus alert evaluation is unhealthy")
    logs = get(
        base,
        "/api/datasources/proxy/uid/loki/loki/api/v1/query_range",
        query='{service_name="hashtune-backend"} | json',
        limit=10,
    )
    if not logs["data"]["result"]:
        raise RuntimeError("No backend JSON logs reached Loki")
    if require_trace:
        correlated = get(
            base,
            "/api/datasources/proxy/uid/loki/loki/api/v1/query_range",
            query='{service_name="hashtune-backend"} | json | event = "pipeline.stage" | traceId != ""',
            limit=1,
        )
        streams = correlated["data"]["result"]
        if not streams:
            raise RuntimeError(
                "No correlated pipeline logs; run an upload or recognition first"
            )
        trace_id = json.loads(streams[0]["values"][0][1])["traceId"]
        trace = get(base, "/api/datasources/proxy/uid/tempo/api/traces/" + trace_id)
        if not trace.get("batches") and not trace.get("resourceSpans"):
            raise RuntimeError("The log's trace is missing from Tempo")
    print(
        f"OK: backend scrape, fresh queue, {checked} dashboard queries, alerts, JSON logs"
        + (" and correlated trace" if require_trace else "")
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--grafana", default="http://localhost:3001")
    parser.add_argument(
        "--wait", type=float, default=90, help="Maximum startup wait in seconds"
    )
    parser.add_argument(
        "--require-trace",
        action="store_true",
        help="Require a pipeline log linked to an exported Tempo trace",
    )
    args = parser.parse_args()
    deadline = time.monotonic() + args.wait
    while True:
        try:
            check(args.grafana, args.require_trace)
            return 0
        except (OSError, ValueError, KeyError, RuntimeError) as error:
            if time.monotonic() >= deadline:
                print(f"Observability check failed: {error}", file=sys.stderr)
                return 1
            time.sleep(3)


if __name__ == "__main__":
    sys.exit(main())
