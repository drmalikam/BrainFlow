"""Turn a raw destination (domain or IP) into a human category + owner, and
decide whether a connection is allowed / blocked / suspicious per your policy.

No third-party dependencies. The tracker knowledge lives in data/trackers.json
(a small seed list you can extend, or replace with an exported blocklist).
"""

from __future__ import annotations

import ipaddress
import json
from dataclasses import dataclass, field
from pathlib import Path


# Big, human-understandable buckets. Everything collapses into one of these.
CATEGORIES = (
    "Advertising",
    "Analytics",
    "Social",
    "Cloud/CDN",
    "Content",
    "First-party",
    "Unknown",
)


@dataclass
class Policy:
    """Your rules. Loaded from a JSON file; every field has a sane default."""

    # Categories you're fine with, globally.
    allow_categories: set = field(default_factory=lambda: {"Cloud/CDN", "Content", "First-party"})
    # Categories you never want (a hit here = policy violation).
    deny_categories: set = field(default_factory=lambda: {"Advertising"})
    # Exact domains/suffixes to always allow or always deny (override categories).
    allow_domains: set = field(default_factory=set)
    deny_domains: set = field(default_factory=set)
    # A connection sending more than this many bytes up while receiving little
    # looks like an upload/exfiltration and gets flagged.
    upload_flag_bytes: int = 1_000_000
    # More than this many separate connections to the same host = "beaconing".
    beacon_flag_count: int = 30
    # Hours you consider "quiet" (local time). Activity here is extra suspicious.
    quiet_hours: list = field(default_factory=lambda: [0, 1, 2, 3, 4, 5])

    @classmethod
    def load(cls, path: str | None) -> "Policy":
        if not path:
            return cls()
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
        return cls(
            allow_categories=set(raw.get("allow_categories", cls().allow_categories)),
            deny_categories=set(raw.get("deny_categories", cls().deny_categories)),
            allow_domains=set(raw.get("allow_domains", [])),
            deny_domains=set(raw.get("deny_domains", [])),
            upload_flag_bytes=int(raw.get("upload_flag_bytes", cls().upload_flag_bytes)),
            beacon_flag_count=int(raw.get("beacon_flag_count", cls().beacon_flag_count)),
            quiet_hours=list(raw.get("quiet_hours", cls().quiet_hours)),
        )


class Classifier:
    def __init__(self, trackers_path: str):
        data = json.loads(Path(trackers_path).read_text(encoding="utf-8"))
        # Normalise keys to lowercase suffixes.
        self.domains = {k.strip().lower(): v for k, v in data.get("domains", {}).items()}

    def _suffix_match(self, host: str):
        """Return the tracker entry whose domain is a suffix of `host`, if any.

        'ads.doubleclick.net' -> matches key 'doubleclick.net'.
        Prefers the longest (most specific) matching suffix.
        """
        host = host.strip().lower().rstrip(".")
        best = None
        best_len = -1
        for suffix, meta in self.domains.items():
            if host == suffix or host.endswith("." + suffix):
                if len(suffix) > best_len:
                    best, best_len = meta, len(suffix)
        return best

    def categorize(self, host: str, app_domain_hint: str | None = None) -> tuple[str, str]:
        """Return (category, owner) for a destination host or IP string."""
        if not host or host in ("-", "unknown"):
            return "Unknown", "unknown"

        # Raw IP with no hostname: we can't name the owner without a WHOIS/ASN
        # lookup, so bucket it honestly as Unknown for offline classification.
        if _is_ip(host):
            return "Unknown", f"IP {host} (no hostname; needs WHOIS/ASN lookup)"

        hit = self._suffix_match(host)
        if hit:
            return hit["category"], hit["owner"]

        # First-party heuristic: destination shares the app's own domain.
        if app_domain_hint and host.endswith(app_domain_hint):
            return "First-party", "app's own servers"

        return "Unknown", host


def _is_ip(host: str) -> bool:
    try:
        ipaddress.ip_address(host)
        return True
    except ValueError:
        return False


def verdict(category: str, host: str, sent_bytes: int, conn_count: int,
            hours_seen: set, policy: Policy) -> tuple[str, list[str]]:
    """Return ('allowed'|'blocked'|'suspicious', [human reasons])."""
    host_l = (host or "").lower()
    reasons: list[str] = []

    # Explicit per-domain overrides win.
    if any(host_l == d or host_l.endswith("." + d) for d in policy.deny_domains):
        return "blocked", ["on your deny-list"]
    if any(host_l == d or host_l.endswith("." + d) for d in policy.allow_domains):
        return "allowed", ["on your allow-list"]

    status = "allowed"
    if category in policy.deny_categories:
        status = "blocked"
        reasons.append(f"category '{category}' is on your deny-list")
    elif category not in policy.allow_categories:
        # Unknown / uncategorised — treat with suspicion rather than trust.
        status = "suspicious"
        reasons.append(f"category '{category}' is not on your allow-list")

    # Behavioural red flags escalate an otherwise-allowed connection.
    if sent_bytes >= policy.upload_flag_bytes:
        reasons.append(f"large upload ({_human_bytes(sent_bytes)} sent)")
        status = "suspicious" if status == "allowed" else status
    if conn_count >= policy.beacon_flag_count:
        reasons.append(f"frequent beaconing ({conn_count} connections)")
        status = "suspicious" if status == "allowed" else status
    if hours_seen & set(policy.quiet_hours):
        q = sorted(hours_seen & set(policy.quiet_hours))
        reasons.append(f"activity during quiet hours ({', '.join(f'{h:02d}:00' for h in q)})")
        status = "suspicious" if status == "allowed" else status

    if not reasons:
        reasons.append("matches an allowed category with no red flags")
    return status, reasons


def _human_bytes(n: int) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024:
            return f"{n:.0f} {unit}"
        n /= 1024
    return f"{n:.1f} TB"
