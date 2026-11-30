import argparse
import json
import re
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_INPUT = REPO_ROOT / "data" / "nrw_history.json"
DEFAULT_OUTPUT = REPO_ROOT / "app" / "src" / "main" / "assets" / "reliability_7d.json"


def normalize_train_number(raw: str | None) -> str | None:
    if not raw:
        return None
    m = re.search(r"\d+", str(raw).strip())
    return m.group(0).lstrip("0") or "0" if m else None


def normalize_line(train_type: str | None, line_number: str | None) -> str | None:
    t = (train_type or "").strip().upper()
    l = (line_number or "").strip().upper()
    if t and l:
        if l.startswith(t):
            return re.sub(r"\s+", "", l)
        return re.sub(r"\s+", "", f"{t}{l}")
    return re.sub(r"\s+", "", l or t) or None


def parse_hhmm_or_iso(val: str | None) -> int | None:
    """Best-effort minute-of-day or epoch-minute parser for pt/ct comparison."""
    if not val:
        return None
    s = str(val).strip()
    for fmt in (
        "%Y-%m-%dT%H:%M:%S",
        "%Y-%m-%d %H:%M:%S",
        "%Y-%m-%dT%H:%M",
        "%y%m%d%H%M%S",
        "%y%m%d%H%M",
    ):
        try:
            dt = datetime.strptime(s[:19], fmt)
            return int(dt.timestamp() // 60)
        except ValueError:
            continue
    m = re.search(r"\b(\d{1,2}):(\d{2})\b", s)
    if m:
        return int(m.group(1)) * 60 + int(m.group(2))
    return None


def row_to_status(row: dict) -> tuple[str | None, str]:
    """Return (date_or_sort_key, human_status) for a timetable row."""
    if row.get("departure_is_canceled") or row.get("arrival_is_canceled"):
        status = "Canceled"
    else:
        pt = parse_hhmm_or_iso(row.get("departure_planned_time") or row.get("arrival_planned_time"))
        ct = parse_hhmm_or_iso(row.get("departure_change_time") or row.get("arrival_change_time"))
        if pt is not None and ct is not None:
            diff = ct - pt
            if abs(diff) > 720:
                diff = diff + 1440 if diff < 0 else diff - 1440
            if diff <= 0:
                status = "On time"
            else:
                status = f"+{diff} min"
        else:
            status = "On time"

    raw_ts = str(
        row.get("departure_planned_time")
        or row.get("arrival_planned_time")
        or row.get("departure_change_time")
        or ""
    ).strip()
    day_key = raw_ts[:10] if len(raw_ts) >= 10 else raw_ts
    return day_key, status


def build_summary(rows: list[dict], max_items: int = 7) -> dict:
    train_entries: dict[str, list[tuple[str, str]]] = defaultdict(list)
    line_entries: dict[str, list[tuple[str, str]]] = defaultdict(list)
    station_train_entries: dict[str, dict[str, list[tuple[str, str]]]] = defaultdict(
        lambda: defaultdict(list)
    )
    station_line_entries: dict[str, dict[str, list[tuple[str, str]]]] = defaultdict(
        lambda: defaultdict(list)
    )

    for row in rows:
        day_key, status = row_to_status(row)
        t_key = normalize_train_number(row.get("train_number"))
        l_key = normalize_line(row.get("train_type"), row.get("line_number"))
        s_key = str(row.get("station_name") or "").strip()

        if t_key:
            train_entries[t_key].append((day_key, status))
            if s_key:
                station_train_entries[s_key][t_key].append((day_key, status))
        if l_key:
            line_entries[l_key].append((day_key, status))
            if s_key:
                station_line_entries[s_key][l_key].append((day_key, status))

    def compact(grouped: dict[str, list[tuple[str, str]]]) -> dict[str, list[str]]:
        out: dict[str, list[str]] = {}
        for k, items in sorted(grouped.items()):
            items_sorted = sorted(items, key=lambda pair: pair[0])
            out[k] = [st for _, st in items_sorted[-max_items:]]
        return out

    by_station: dict[str, dict[str, dict[str, list[str]]]] = {}
    all_stations = sorted(set(station_train_entries.keys()) | set(station_line_entries.keys()))
    for s_key in all_stations:
        by_station[s_key] = {
            "by_train": compact(station_train_entries[s_key]),
            "by_line": compact(station_line_entries[s_key]),
        }

    return {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "by_train": compact(train_entries),
        "by_line": compact(line_entries),
        "by_station": by_station,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate 7-day reliability summary JSON.")
    parser.add_argument("--input", type=Path, default=DEFAULT_INPUT)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    args = parser.parse_args()

    rows = json.loads(args.input.read_text(encoding="utf-8"))
    summary = build_summary(rows, max_items=7)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print(
        f"Wrote {args.output} with {len(summary['by_train'])} train keys, "
        f"{len(summary['by_line'])} line keys, and {len(summary['by_station'])} stations."
    )


if __name__ == "__main__":
    main()
