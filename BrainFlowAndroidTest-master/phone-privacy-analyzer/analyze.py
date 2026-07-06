#!/usr/bin/env python3
"""Phone Privacy Analyzer — turn a PCAPdroid connection export into a plain-English
report of who your phone talked to, grouped by app, classified, and flagged.

USAGE
    python analyze.py sample_data/sample_pcapdroid.csv
    python analyze.py my_export.csv --policy policy.example.json --html report.html

INPUT
    A CSV exported from PCAPdroid (no root needed):
      PCAPdroid app -> stop capture -> share/export -> CSV.
    Column names vary between versions; this tool auto-detects the common ones.

WHAT IT DOES / DOESN'T
    Uses destination hostname (from the TLS SNI / DNS, which is cleartext) and
    per-app attribution that PCAPdroid records. It classifies *who* each app
    talks to and *how much/how often* — it never sees encrypted payloads, so it
    cannot prove "this upload was your gallery". See README for the full picture.
"""

from __future__ import annotations

import argparse
import csv
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

from classifier import CATEGORIES, Classifier, Policy, _human_bytes, verdict

HERE = Path(__file__).resolve().parent

# Logical field -> candidate CSV header names (lowercased), in priority order.
COLUMN_ALIASES = {
    "app":        ["app", "app_name", "application"],
    "host":       ["info", "server_name", "sni", "host", "domain", "hostname"],
    "url":        ["url"],
    "dst_ip":     ["dst_ip", "dest_ip", "remote_ip", "dst", "destination_ip"],
    "dst_port":   ["dst_port", "dest_port", "remote_port", "destination_port"],
    "sent":       ["sent", "sent_bytes", "bytes_sent", "uploaded", "tx_bytes"],
    "rcvd":       ["rcvd", "rcvd_bytes", "bytes_rcvd", "received", "downloaded", "rx_bytes"],
    "first_seen": ["first_seen", "first_seen_ms", "first", "start", "start_time"],
    "last_seen":  ["last_seen", "last_seen_ms", "last", "end", "end_time"],
    "l7proto":    ["l7proto", "l7_proto", "protocol", "proto"],
}


def resolve_columns(header: list[str]) -> dict:
    lower = {h.lower().strip(): h for h in header}
    resolved = {}
    for logical, candidates in COLUMN_ALIASES.items():
        for cand in candidates:
            if cand in lower:
                resolved[logical] = lower[cand]
                break
    return resolved


def parse_ts(value: str) -> datetime | None:
    """PCAPdroid timestamps are epoch millis; be lenient about seconds too."""
    value = (value or "").strip()
    if not value:
        return None
    try:
        n = int(float(value))
    except ValueError:
        # Try ISO format as a fallback.
        try:
            return datetime.fromisoformat(value)
        except ValueError:
            return None
    if n > 1_000_000_000_000:  # milliseconds
        n //= 1000
    try:
        return datetime.fromtimestamp(n, tz=timezone.utc).astimezone()
    except (OverflowError, OSError, ValueError):
        return None


def to_int(value: str) -> int:
    try:
        return int(float((value or "0").strip()))
    except ValueError:
        return 0


class Flow:
    """One aggregated (app, destination) pair."""

    __slots__ = ("app", "host", "category", "owner", "sent", "rcvd",
                 "count", "hours", "unencrypted", "first", "last")

    def __init__(self, app, host):
        self.app = app
        self.host = host
        self.category = "Unknown"
        self.owner = ""
        self.sent = 0
        self.rcvd = 0
        self.count = 0
        self.hours = set()
        self.unencrypted = False
        self.first = None
        self.last = None


def analyze(csv_path: str, policy: Policy, clf: Classifier) -> dict:
    with open(csv_path, newline="", encoding="utf-8", errors="replace") as f:
        reader = csv.reader(f)
        try:
            header = next(reader)
        except StopIteration:
            raise SystemExit("Empty CSV — nothing to analyze.")
        cols = resolve_columns(header)
        if "app" not in cols or ("host" not in cols and "dst_ip" not in cols):
            raise SystemExit(
                "Could not find the columns I need (an app column and a "
                "host/dst_ip column).\nHeader was:\n  " + ",".join(header) +
                "\nExport as CSV from PCAPdroid, or map columns manually in COLUMN_ALIASES."
            )
        idx = {k: header.index(v) for k, v in cols.items()}

        flows: dict[tuple, Flow] = {}
        rows = 0
        for row in reader:
            if not row or len(row) < len(header):
                continue
            rows += 1
            app = row[idx["app"]].strip() if "app" in idx else "unknown app"
            host = row[idx["host"]].strip() if "host" in idx else ""
            dst_ip = row[idx["dst_ip"]].strip() if "dst_ip" in idx else ""
            dest = host or dst_ip or "unknown"

            key = (app, dest)
            fl = flows.get(key)
            if fl is None:
                fl = Flow(app, dest)
                cat, owner = clf.categorize(dest, app_domain_hint=None)
                fl.category, fl.owner = cat, owner
                flows[key] = fl

            fl.count += 1
            fl.sent += to_int(row[idx["sent"]]) if "sent" in idx else 0
            fl.rcvd += to_int(row[idx["rcvd"]]) if "rcvd" in idx else 0

            port = row[idx["dst_port"]].strip() if "dst_port" in idx else ""
            l7 = (row[idx["l7proto"]].strip().upper() if "l7proto" in idx else "")
            if port == "80" or l7 == "HTTP":
                fl.unencrypted = True

            for tskey in ("first_seen", "last_seen"):
                if tskey in idx:
                    ts = parse_ts(row[idx[tskey]])
                    if ts:
                        fl.hours.add(ts.hour)
                        if fl.first is None or ts < fl.first:
                            fl.first = ts
                        if fl.last is None or ts > fl.last:
                            fl.last = ts

    # Score every flow.
    scored = []
    for fl in flows.values():
        status, reasons = verdict(
            fl.category, fl.host, fl.sent, fl.count, fl.hours, policy
        )
        if fl.unencrypted:
            reasons.append("sent over plain HTTP (unencrypted)")
            if status == "allowed":
                status = "suspicious"
        scored.append((status, fl, reasons))

    return {"flows": scored, "rows": rows}


STATUS_ORDER = {"blocked": 0, "suspicious": 1, "allowed": 2}
STATUS_ICON = {"blocked": "[BLOCKED]", "suspicious": "[SUSPECT]", "allowed": "[ok]"}


def render_text(result: dict) -> str:
    flows = result["flows"]
    out: list[str] = []
    total_sent = sum(fl.sent for _, fl, _ in flows)
    total_rcvd = sum(fl.rcvd for _, fl, _ in flows)
    apps = sorted({fl.app for _, fl, _ in flows})
    counts = defaultdict(int)
    for status, _, _ in flows:
        counts[status] += 1

    out.append("=" * 70)
    out.append("PHONE PRIVACY REPORT")
    out.append("=" * 70)
    out.append(f"Connections analyzed : {result['rows']}")
    out.append(f"Distinct app+dest     : {len(flows)}")
    out.append(f"Apps seen             : {len(apps)}")
    out.append(f"Data out / in         : {_human_bytes(total_sent)} up, {_human_bytes(total_rcvd)} down")
    out.append(f"Verdicts              : {counts['blocked']} blocked, "
               f"{counts['suspicious']} suspicious, {counts['allowed']} allowed")
    out.append("")

    # ---- Top of report: everything that needs your attention ----
    flagged = sorted(
        [x for x in flows if x[0] != "allowed"],
        key=lambda x: (STATUS_ORDER[x[0]], -x[1].sent),
    )
    out.append("-" * 70)
    out.append("NEEDS YOUR ATTENTION")
    out.append("-" * 70)
    if not flagged:
        out.append("Nothing flagged. Every connection matched an allowed category.")
    for status, fl, reasons in flagged:
        out.append(f"{STATUS_ICON[status]}  {fl.app}  ->  {fl.host}")
        out.append(f"      {fl.category} ({fl.owner})")
        out.append(f"      {fl.count} connection(s), {_human_bytes(fl.sent)} up / "
                   f"{_human_bytes(fl.rcvd)} down")
        out.append(f"      Why: {'; '.join(reasons)}")
        out.append("")

    # ---- Per-app breakdown ----
    out.append("-" * 70)
    out.append("BY APP  (what each app is talking to)")
    out.append("-" * 70)
    by_app = defaultdict(list)
    for status, fl, reasons in flows:
        by_app[fl.app].append((status, fl, reasons))
    for app in sorted(by_app):
        rows = by_app[app]
        cat_counts = defaultdict(int)
        for _, fl, _ in rows:
            cat_counts[fl.category] += 1
        cat_summary = ", ".join(f"{c}:{n}" for c, n in sorted(cat_counts.items()))
        app_sent = sum(fl.sent for _, fl, _ in rows)
        out.append(f"\n{app}   ({_human_bytes(app_sent)} up across {len(rows)} destinations)")
        out.append(f"   categories: {cat_summary}")
        for status, fl, reasons in sorted(rows, key=lambda x: STATUS_ORDER[x[0]]):
            out.append(f"   {STATUS_ICON[status]:10} {fl.host:38} {fl.category:12} "
                       f"{fl.count:>4}x  {_human_bytes(fl.sent):>8} up")

    out.append("")
    out.append("-" * 70)
    out.append("Reminder: hostnames come from cleartext DNS/SNI; encrypted payloads")
    out.append("are never inspected. 'Suspicious' means 'worth a look', not 'proven bad'.")
    out.append("-" * 70)
    return "\n".join(out)


def render_html(result: dict) -> str:
    flows = result["flows"]
    color = {"blocked": "#c0392b", "suspicious": "#e67e22", "allowed": "#27ae60"}
    rows_html = []
    for status, fl, reasons in sorted(
        flows, key=lambda x: (STATUS_ORDER[x[0]], -x[1].sent)
    ):
        rows_html.append(
            f"<tr style='border-left:6px solid {color[status]}'>"
            f"<td><b>{_esc(status)}</b></td><td>{_esc(fl.app)}</td>"
            f"<td>{_esc(fl.host)}</td><td>{_esc(fl.category)}</td>"
            f"<td>{_esc(fl.owner)}</td><td>{fl.count}</td>"
            f"<td>{_human_bytes(fl.sent)}</td><td>{_esc('; '.join(reasons))}</td></tr>"
        )
    return f"""<!doctype html><meta charset=utf-8>
<title>Phone Privacy Report</title>
<style>body{{font-family:system-ui,sans-serif;margin:2rem;color:#222}}
table{{border-collapse:collapse;width:100%}}td,th{{padding:.4rem .6rem;
border-bottom:1px solid #eee;text-align:left;font-size:14px}}
th{{background:#f6f6f6}}</style>
<h1>Phone Privacy Report</h1>
<p>{result['rows']} connections, {len(flows)} app+destination pairs.
Hostnames from cleartext DNS/SNI; payloads never inspected.</p>
<table><tr><th>Verdict</th><th>App</th><th>Destination</th><th>Category</th>
<th>Owner</th><th>Conns</th><th>Up</th><th>Why</th></tr>
{''.join(rows_html)}</table>"""


def _esc(s: str) -> str:
    return (str(s).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))


def main(argv=None):
    p = argparse.ArgumentParser(description="Classify a PCAPdroid export into a privacy report.")
    p.add_argument("csv", help="PCAPdroid connection export (.csv)")
    p.add_argument("--policy", help="JSON policy file (see policy.example.json)")
    p.add_argument("--trackers", default=str(HERE / "data" / "trackers.json"),
                   help="Tracker/category database (default: data/trackers.json)")
    p.add_argument("--html", help="Also write an HTML report to this path")
    args = p.parse_args(argv)

    if not Path(args.csv).exists():
        raise SystemExit(f"No such file: {args.csv}")

    clf = Classifier(args.trackers)
    policy = Policy.load(args.policy)
    result = analyze(args.csv, policy, clf)

    print(render_text(result))
    if args.html:
        Path(args.html).write_text(render_html(result), encoding="utf-8")
        print(f"\nHTML report written to {args.html}")


if __name__ == "__main__":
    main()
