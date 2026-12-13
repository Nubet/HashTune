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


def check(base, require_trace=False, domain=None):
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
    for uid in ("hashtune-ingestion", "hashtune-runtime", "hashtune-debug",
                "hashtune-quality", "hashtune-performance"):
        dashboard = get(base, "/api/dashboards/uid/" + uid)["dashboard"]
        for panel in dashboard["panels"]:
            if uid == "hashtune-debug":
                expression = panel["targets"][0]["expr"]
                for variable in dashboard["templating"]["list"]:
                    expression = expression.replace("${" + variable["name"] + ":regex}", "")
                result = get(base, "/api/datasources/proxy/uid/loki/loki/api/v1/query_range",
                             query=expression, limit=1)
                if not result["data"]["result"]:
                    raise RuntimeError("Empty debug timeline")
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
        query='{service_name="hashtune-backend"} | json | __error__ = ""',
        limit=10,
    )
    if not logs["data"]["result"]:
        raise RuntimeError("No backend JSON logs reached Loki")
    if require_trace:
        events_filter = domain + ".completed" if domain else "recognition.completed|indexing.completed"
        correlated = get(
            base,
            "/api/datasources/proxy/uid/loki/loki/api/v1/query_range",
            query='{service_name="hashtune-backend"} | json | event =~ "%s" | traceId != ""' % events_filter,
            limit=1,
        )
        streams = correlated["data"]["result"]
        if not streams:
            raise RuntimeError(
                "No correlated pipeline logs; run an upload or recognition first"
            )
        terminal = json.loads(streams[0]["values"][0][1])
        trace_id = terminal["traceId"]
        domain = terminal["event"].split(".")[0]
        key = "recognition_id" if domain == "recognition" else "execution_id"
        query = ('{service_name="hashtune-backend"} | json | traceId = "'
                 + trace_id + '" | ' + key + ' = "' + terminal[key] + '"')
        timeline = get(base, "/api/datasources/proxy/uid/loki/loki/api/v1/query_range", query=query)
        events = [json.loads(line).get("event") for stream in timeline["data"]["result"]
                  for _, line in stream["values"]]
        expected = [domain + ".started", domain + ".completed"]
        if domain == "recognition":
            expected.append("recognition.decision")
        if any(events.count(event) != 1 for event in expected):
            raise RuntimeError(f"Incomplete or duplicated lifecycle: {events}")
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
    parser.add_argument("--domain", choices=["indexing", "recognition"],
                        help="Require a complete lifecycle and exported trace for this domain")
    args = parser.parse_args()
    deadline = time.monotonic() + args.wait
    while True:
        try:
            check(args.grafana, args.require_trace or bool(args.domain), args.domain)
            return 0
        except (OSError, ValueError, KeyError, RuntimeError) as error:
            if time.monotonic() >= deadline:
                print(f"Observability check failed: {error}", file=sys.stderr)
                return 1
            time.sleep(3)


if __name__ == "__main__":
    sys.exit(main())
