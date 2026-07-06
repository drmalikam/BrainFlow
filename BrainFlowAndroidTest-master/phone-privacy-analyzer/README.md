# Phone Privacy Analyzer

Turn a capture of your phone's network activity into a plain-English report:
**who did each app talk to, how much, how often — and which of it is allowed,
blocked, or suspicious by *your* rules.**

No root. No cloud. No dependencies (pure Python 3 standard library).

```
python analyze.py sample_data/sample_pcapdroid.csv --policy policy.example.json --html report.html
```

---

## The workflow

1. **Capture on the phone** with [PCAPdroid](https://github.com/emanuele-f/PCAPdroid)
   (free, open source, no root — it uses Android's local VPN API).
   Start capture → use your phone normally → stop → **Export → CSV**.
2. **Copy the CSV to your computer.**
3. **Run this tool** on it. You get a terminal report + optional HTML.

The capture app solves *getting* the data. This tool is the **brain**: it
classifies destinations into human categories, applies your policy, and flags
what deserves a look.

---

## What each verdict means

- **allowed** — matches a category you trust, no red flags.
- **blocked** — on your deny-list (domain or category). These already violate
  your stated rules; consider blocking the app/domain for real in a firewall
  app like Rethink DNS or NetGuard.
- **suspicious** — *worth a look, not proven bad.* Triggered by: an
  uncategorised destination, a large upload, frequent beaconing, activity in
  your quiet hours, or plain-HTTP (unencrypted) traffic.

Categories collapse everything into buckets you can reason about:
`Advertising, Analytics, Social, Cloud/CDN, Content, First-party, Unknown`.

---

## Your policy (`policy.json`)

Copy `policy.example.json` to `policy.json` and edit:

| Field | Meaning |
|---|---|
| `allow_categories` | Categories you're fine with globally |
| `deny_categories` | Categories that count as a violation (e.g. `Advertising`) |
| `allow_domains` / `deny_domains` | Per-domain overrides (win over categories) |
| `upload_flag_bytes` | Upload size that flags a connection as a big upload |
| `beacon_flag_count` | Connection count to one host that counts as beaconing |
| `quiet_hours` | Local hours where any activity is extra suspicious |

Extend the knowledge base in `data/trackers.json`, or point `--trackers` at a
bigger exported blocklist (Exodus Privacy, DuckDuckGo Tracker Radar, Disconnect).

---

## What this CAN and CANNOT tell you  (read this)

**CAN:**
- *Who* each app contacted — domain from cleartext DNS / TLS SNI, plus the
  owning company where known.
- *How much* and *how often*, and *when* (including odd-hour beaconing).
- Per-app attribution (PCAPdroid records which app opened each connection).
- A big upload from a photo/gallery app — a strong *hint* worth investigating.

**CANNOT:**
- **Read encrypted payloads.** ~95% of traffic is TLS. This tool sees the
  envelope (who/how much), never the letter (what). It can't *prove* an upload
  contained your photos vs. a crash log.
- **Link a sensor access to a packet.** "App used the mic" is a local Android
  event (see the built-in **Privacy Dashboard**, Android 12+), not a network
  event. Joining "read the mic" to "sent to IP X" needs app instrumentation
  (root + Frida), which is out of scope here.
- **Name a raw IP's owner offline.** IPs with no hostname are bucketed as
  `Unknown`; add a WHOIS/ASN lookup to enrich them (see Roadmap).

So you get **two complementary pictures**: this tool for *network behaviour*,
and Android's Privacy Dashboard for *sensor/permission access*. Together they
cover most of "is this app spying on me?" — but they stay separate reports.

---

## Roadmap (easy next steps)

- **IP enrichment:** offline ASN/GeoIP lookup so raw IPs get an owner + country.
- **Bigger tracker DB:** import Exodus Privacy's list automatically.
- **Diff mode:** compare two captures to spot new destinations over time.
- **Phase 2:** wrap this classification engine inside an on-device Android app
  (the VpnService approach), so the report is generated live on the phone.

---

## Files

| File | Purpose |
|---|---|
| `analyze.py` | CLI: parse CSV → classify → score → report (text + HTML) |
| `classifier.py` | Category lookup + allowed/blocked/suspicious policy logic |
| `data/trackers.json` | Seed domain→category→owner database (extend this) |
| `policy.example.json` | Example personal policy |
| `sample_data/` | A sample PCAPdroid export so it runs out of the box |
