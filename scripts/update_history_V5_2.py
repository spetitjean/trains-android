import argparse
import json
import os
import re
import tempfile
import time
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone
from pathlib import Path
import duckdb

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_HISTORY_OUT = REPO_ROOT / "data" / "nrw_history.json"

BASE_HF = "https://huggingface.co/datasets/piebro/deutsche-bahn-data/resolve/main"
HF_API_BASE = "https://huggingface.co/api/datasets/piebro/deutsche-bahn-data/tree/main"
OCT_URL = f"{BASE_HF}/monthly_processed_data/data-2026-10.parquet"
HEADERS = {"User-Agent": "TrainsReliabilityPrototype/0.5"}

KNOWN_STATION_EVAS: dict[str, set[str]] = {
    "Leverkusen Mitte": {"8000080"},
    "Düsseldorf Hbf": {"8000085"},
}


def download_with_retry(url: str, dest_path: str, retries: int = 3) -> None:
    last_err = None
    for attempt in range(1, retries + 1):
        try:
            req = urllib.request.Request(url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=30) as resp, open(dest_path, "wb") as out:
                while True:
                    chunk = resp.read(1024 * 256)
                    if not chunk:
                        break
                    out.write(chunk)
            return
        except Exception as exc:
            last_err = exc
            if attempt < retries:
                time.sleep(2 * attempt)
    raise RuntimeError(f"Failed to download {url} after {retries} attempts: {last_err}")


def list_recent_raw_urls(last_n_days: int = 7, max_lookback_days: int = 35) -> list[str]:
    """Find Parquet files for the most recent N days with available data across month boundaries."""
    urls: list[str] = []
    days_with_data = 0
    now_utc = datetime.now(timezone.utc)

    for offset in range(max_lookback_days):
        day_dt = now_utc - timedelta(days=offset)
        api_url = (
            f"{HF_API_BASE}/raw_data/"
            f"year={day_dt.year:04d}/month={day_dt.month:02d}/day={day_dt.day:02d}"
        )
        try:
            req = urllib.request.Request(api_url, headers=HEADERS)
            with urllib.request.urlopen(req, timeout=15) as resp:
                entries = json.loads(resp.read().decode("utf-8"))
            day_files = [
                f"{BASE_HF}/{item['path']}"
                for item in entries
                if item.get("path", "").endswith(".parquet")
            ]
            if day_files:
                urls.extend(sorted(day_files))
                days_with_data += 1
                if days_with_data >= last_n_days:
                    break
        except Exception:
            continue

    return sorted(set(urls))


def discover_eva_ids(
    con: duckdb.DuckDBPyConnection,
    sample_url: str,
    target_stations: list[str],
) -> dict[str, str]:
    """Infer EVA -> station_name mappings while keeping KNOWN_STATION_EVAS seeded."""
    eva_to_station: dict[str, str] = {
        eva: station
        for station, evas in KNOWN_STATION_EVAS.items()
        for eva in evas
    }

    name_predicates = " OR ".join(
        f"response_data LIKE '%{name.replace(chr(39), chr(39)*2)}%'"
        for name in target_stations
    ) or "FALSE"

    with tempfile.NamedTemporaryFile(suffix=".parquet", delete=False) as tmp_f:
        tmp_path = tmp_f.name
    try:
        download_with_retry(sample_url, tmp_path)
        rows = con.execute(
            f"""
            SELECT api_name, response_data
            FROM read_parquet('{tmp_path}')
            WHERE status_code = '200'
              AND lower(api_name) LIKE '%timetable%'
              AND response_data IS NOT NULL
              AND ({name_predicates})
            LIMIT 50
            """
        ).fetchall()
    finally:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)

    for api_name, xml_str in rows:
        try:
            root = ET.fromstring(xml_str)
        except ET.ParseError:
            continue
        station_attr = (root.attrib.get("station") or "").strip()
        matched_station = None
        for name in target_stations:
            if name in station_attr or name in xml_str:
                matched_station = name
                break
        if matched_station:
            evas = set(re.findall(r"\b80\d{5,7}\b", f"{api_name or ''} {station_attr}"))
            for elem in [root] + root.findall(".//s"):
                eva_attr = (elem.attrib.get("eva") or "").strip()
                if re.fullmatch(r"80\d{5,7}", eva_attr):
                    evas.add(eva_attr)
            for eva in evas:
                eva_to_station[eva] = matched_station

    return eva_to_station


def resolve_station_name(
    raw_station: str | None,
    api_name: str | None,
    eva_to_station: dict[str, str],
    target_stations: set[str],
) -> str | None:
    for cand in (raw_station or "", api_name or ""):
        c = cand.strip()
        if not c:
            continue
        if c in target_stations:
            return c
        if c in eva_to_station:
            return eva_to_station[c]
        for eva, name in eva_to_station.items():
            if eva in c:
                return name
        for name in target_stations:
            if name in c:
                return name
    return None


def parse_timetable_xml(
    xml_str: str,
    fallback_station: str | None,
    eva_to_station: dict[str, str],
    target_stations: set[str],
) -> list[dict]:
    out = []
    if not xml_str:
        return out
    try:
        root = ET.fromstring(xml_str)
    except ET.ParseError:
        return out

    station_name = resolve_station_name(
        root.attrib.get("station"),
        fallback_station,
        eva_to_station,
        target_stations,
    )
    if not station_name:
        return out

    for s in root.findall(".//s"):
        tl = s.find("tl")
        ar = s.find("ar")
        dp = s.find("dp")

        out.append({
            "train_type": tl.attrib.get("t") if tl is not None else None,
            "train_number": tl.attrib.get("n") if tl is not None else None,
            "line_number": (dp.attrib.get("l") if dp is not None else None)
            or (ar.attrib.get("l") if ar is not None else None),
            "station_name": station_name,
            "arrival_planned_time": ar.attrib.get("pt") if ar is not None else None,
            "arrival_change_time": ar.attrib.get("ct") if ar is not None else None,
            "departure_planned_time": dp.attrib.get("pt") if dp is not None else None,
            "departure_change_time": dp.attrib.get("ct") if dp is not None else None,
            "arrival_is_canceled": (ar.attrib.get("cs") == "c") if ar is not None else False,
            "departure_is_canceled": (dp.attrib.get("cs") == "c") if dp is not None else False,
        })
    return out


def deduplicate_records(records: list[dict]) -> list[dict]:
    seen = set()
    deduped = []
    for r in records:
        key = (
            str(r.get("train_number") or ""),
            str(r.get("station_name") or ""),
            str(r.get("arrival_planned_time") or ""),
            str(r.get("departure_planned_time") or ""),
        )
        if key not in seen:
            seen.add(key)
            deduped.append(r)
    return deduped


def main(last_n_days: int = 7, output_path: Path = DEFAULT_HISTORY_OUT) -> None:
    target_stations = list(KNOWN_STATION_EVAS.keys())
    target_set = set(target_stations)
    station_sql_list = ", ".join(
        "'" + name.replace("'", "''") + "'" for name in target_stations
    )

    con = duckdb.connect()
    con.execute("SET memory_limit='1GB'; SET threads=2;")

    # 1. Load October processed records for configured stations
    with tempfile.NamedTemporaryFile(suffix=".parquet", delete=False) as tmp_oct:
        oct_path = tmp_oct.name
    try:
        download_with_retry(OCT_URL, oct_path)
        oct_query = f"""
        SELECT
            train_type,
            train_number,
            line_number,
            station_name,
            CAST(arrival_planned_time AS VARCHAR) AS arrival_planned_time,
            CAST(arrival_change_time AS VARCHAR) AS arrival_change_time,
            CAST(departure_planned_time AS VARCHAR) AS departure_planned_time,
            CAST(departure_change_time AS VARCHAR) AS departure_change_time,
            arrival_is_canceled,
            departure_is_canceled
        FROM read_parquet('{oct_path}')
        WHERE station_name IN ({station_sql_list})
        """
        oct_rows = con.execute(oct_query).fetchall()
        oct_cols = [d[0] for d in con.description]
        records = [dict(zip(oct_cols, r)) for r in oct_rows]
    finally:
        if os.path.exists(oct_path):
            os.remove(oct_path)

    print(f"Loaded {len(records)} October rows.")

    # 2. Discover EVA IDs & scan recent raw Parquet files one at a time
    recent_urls = list_recent_raw_urls(last_n_days=last_n_days)
    eva_to_station = {
        eva: station
        for station, evas in KNOWN_STATION_EVAS.items()
        for eva in evas
    }
    if recent_urls:
        eva_to_station = discover_eva_ids(con, recent_urls[-1], target_stations)
        print(f"Discovered EVA mappings: {eva_to_station}")

    like_clauses = [
        f"response_data LIKE '%{name.replace(chr(39), chr(39)*2)}%'"
        for name in target_stations
    ] + [
        f"api_name LIKE '%{eva}%' OR response_data LIKE '%{eva}%'"
        for eva in eva_to_station
    ]
    where_filter = " OR ".join(f"({c})" for c in like_clauses) or "TRUE"

    recent_records = []
    for idx, url in enumerate(recent_urls, start=1):
        fname = url.rsplit("/", 1)[-1]
        print(f"[{idx}/{len(recent_urls)}] Downloading & scanning {fname}...", flush=True)
        with tempfile.NamedTemporaryFile(suffix=".parquet", delete=False) as tmp_f:
            tmp_path = tmp_f.name
        try:
            download_with_retry(url, tmp_path)
            q = f"""
            SELECT api_name, response_data
            FROM read_parquet('{tmp_path}')
            WHERE status_code = '200'
              AND lower(api_name) LIKE '%timetable%'
              AND response_data IS NOT NULL
              AND ({where_filter})
            """
            cur = con.execute(q)
            while True:
                batch = cur.fetchmany(200)
                if not batch:
                    break
                for api_name, xml_str in batch:
                    recent_records.extend(
                        parse_timetable_xml(xml_str, api_name, eva_to_station, target_set)
                    )
        finally:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)

    combined = deduplicate_records(records + recent_records)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        json.dump(combined, f, indent=2, ensure_ascii=False)

    print(
        f"Saved {len(combined)} deduplicated rows to {output_path} "
        f"(Oct: {len(records)}, Recent parsed: {len(recent_records)})"
    )


if __name__ == "__main__":
    arg_parser = argparse.ArgumentParser(description="Collect recent timetable history.")
    arg_parser.add_argument("--days", type=int, default=7)
    arg_parser.add_argument("--output", type=Path, default=DEFAULT_HISTORY_OUT)
    parsed_args = arg_parser.parse_args()
    main(last_n_days=parsed_args.days, output_path=parsed_args.output)
