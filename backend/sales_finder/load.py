"""Parse raw files from data/raw into the SQLite database.

Idempotent: each raw file is loaded once (tracked in loaded_files).
Files are applied in snapshot order per store, which the price-interval
logic relies on. A snapshot older than the newest one already loaded for
that store is recorded but does not touch price intervals.
"""

from __future__ import annotations

import logging
import sqlite3
import statistics
from datetime import datetime, timedelta
from decimal import Decimal
from pathlib import Path

import israeli_prices as ilp
from israeli_prices import PriceFile, PromoFile, StoresFile
from israeli_prices.chains.base import parse_filename

from .config import RAW_DIR
from .db import connect

log = logging.getLogger(__name__)


# What the chains file when they don't know the maker. "קריות זול" is one chain's filler for every kind of product.
NO_MAKER = ("", ",", "-", "---", "לא ידוע", "כללי", "General", "קריות זול")


def maker(*names: str | None) -> str | None:
    """The first real manufacturer name among them, if any."""
    return next((n.strip() for n in names if n and n.strip() not in NO_MAKER), None)


def norm_store(store_id: str | None) -> str:
    s = (store_id or "").strip()
    return str(int(s)) if s.isdigit() else s


def _f(v: Decimal | None) -> float | None:
    return float(v) if v is not None else None


def _b(v: bool | None) -> int | None:
    return int(v) if v is not None else None


def _iso(dt: datetime | None) -> str | None:
    return dt.isoformat(sep=" ") if dt else None


def _snapshot_time(path: Path) -> datetime:
    _, _, published = parse_filename(path.name)
    return published or datetime.fromtimestamp(path.stat().st_mtime)


def _pending(conn: sqlite3.Connection) -> list[tuple[datetime, Path]]:
    loaded = {r[0] for r in conn.execute("SELECT path FROM loaded_files")}
    files = []
    for p in RAW_DIR.rglob("*"):
        if not p.is_file() or p.name.endswith(".part"):
            continue
        if p.relative_to(RAW_DIR).as_posix() in loaded:
            continue
        files.append((_snapshot_time(p), p))
    # Stores files first (so store rows exist), then chronological.
    files.sort(key=lambda t: (not t[1].name.lower().startswith("stores"), t[0], t[1].name))
    return files


def _latest_snapshot(conn, chain: str, store_id: str, kind: str) -> str | None:
    row = conn.execute(
        "SELECT MAX(taken_at) FROM snapshots WHERE chain=? AND store_id=? AND kind=?",
        (chain, store_id, kind),
    ).fetchone()
    return row[0]


def _load_stores(conn, chain: str, sf: StoresFile, taken: str) -> int:
    rows = [
        (chain, norm_store(s.store_id), s.name, s.address, s.city, s.sub_chain_id,
         s.sub_chain_name, s.store_type, taken)
        for s in sf.stores
    ]
    conn.executemany(
        """INSERT INTO stores VALUES (?,?,?,?,?,?,?,?,?)
           ON CONFLICT (chain, store_id) DO UPDATE SET
             name=excluded.name, address=excluded.address, city=excluded.city,
             sub_chain_id=excluded.sub_chain_id, sub_chain_name=excluded.sub_chain_name,
             store_type=excluded.store_type, updated_at=excluded.updated_at
           WHERE excluded.updated_at >= stores.updated_at""",
        rows,
    )
    return len(rows)


MIN_SHARE = 0.5         # of the previous file's items
MAX_JUMP = 2.0          # median price change between two files, either way
INSIST_DAYS = 3         # after refusing files for this long (the store is stale by then), believe them


def _check_plausible(conn, chain: str, store_id: str, items: dict, taken: str) -> None:
    """Refuse a cut-off file or one in other units (agorot): the store keeps its last good prices, and
    goes stale if it stays that way."""
    prev = _latest_snapshot(conn, chain, store_id, "price")
    if prev is None or taken <= prev:
        return
    if datetime.fromisoformat(taken) - datetime.fromisoformat(prev) > timedelta(days=INSIST_DAYS):
        return      # days of files like this one: the store did change (or the old file was the bad one)
    old = dict(conn.execute("SELECT item_code, price FROM price_history WHERE chain=? AND store_id=? AND last_seen=?",
                            (chain, store_id, prev)).fetchall())
    if len(old) < 500:
        return
    if len(items) < MIN_SHARE * len(old):
        raise ValueError(f"only {len(items)} priced items, {len(old)} in the previous file")
    ratios = [float(i.price) / old[c] for c, i in items.items() if old.get(c)]
    if ratios and not 1 / MAX_JUMP <= statistics.median(ratios) <= MAX_JUMP:
        raise ValueError(f"prices changed x{statistics.median(ratios):.2f} at once")


def _load_prices(conn, chain: str, store_id: str, pf: PriceFile, taken: str) -> int:
    items = {i.item_code: i for i in pf.items if i.price is not None and i.price > 0}  # last row wins on dupes

    _check_plausible(conn, chain, store_id, items, taken)
    conn.executemany(
        """INSERT INTO items VALUES (?,?,?,?,?,?,?,?,?,?,?)
           ON CONFLICT (chain, item_code) DO UPDATE SET
             gtin=excluded.gtin, name=excluded.name, manufacturer=excluded.manufacturer,
             quantity=excluded.quantity, unit_qty=excluded.unit_qty,
             unit_of_measure=excluded.unit_of_measure, is_weighted=excluded.is_weighted,
             qty_in_package=excluded.qty_in_package, updated_at=excluded.updated_at
           WHERE excluded.updated_at >= items.updated_at""",
        [
            (chain, i.item_code, i.gtin, i.name, i.manufacturer, _f(i.quantity), i.unit_qty,
             i.unit_of_measure, _b(i.is_weighted), _f(i.qty_in_package), taken)
            for i in items.values()
        ],
    )

    prev = _latest_snapshot(conn, chain, store_id, "price")
    if prev is not None and taken <= prev:
        log.warning("%s/%s: price snapshot %s older than %s; intervals untouched", chain, store_id, taken, prev)
        return len(items)

    # Newest interval per item for this store.
    open_rows = {
        r["item_code"]: r
        for r in conn.execute(
            """SELECT ph.id, ph.item_code, ph.price, ph.last_seen FROM price_history ph
               JOIN (SELECT MAX(id) AS mid FROM price_history
                     WHERE chain=? AND store_id=? GROUP BY item_code) m ON ph.id = m.mid""",
            (chain, store_id),
        )
    }
    extend, insert = [], []
    for code, i in items.items():
        price = float(i.price)
        cur = open_rows.get(code)
        # Extend only if the price is unchanged and the item was in the previous snapshot.
        if cur is not None and cur["price"] == price and cur["last_seen"] == prev:
            extend.append((taken, cur["id"]))
        else:
            insert.append((chain, store_id, code, price, _f(i.unit_price), taken, taken))
    conn.executemany("UPDATE price_history SET last_seen=? WHERE id=?", extend)
    conn.executemany(
        """INSERT INTO price_history (chain, store_id, item_code, price, unit_price, first_seen, last_seen)
           VALUES (?,?,?,?,?,?,?)""",
        insert,
    )
    conn.execute("INSERT OR IGNORE INTO snapshots VALUES (?,?,?,?)", (chain, store_id, "price", taken))
    log.info("%s/%s prices @%s: %d items, %d changed/new", chain, store_id, taken, len(items), len(insert))
    return len(items)


def _load_promos(conn, chain: str, store_id: str, pf: PromoFile, taken: str) -> int:
    n = 0
    older = taken < (_latest_snapshot(conn, chain, store_id, "promo") or "")     # must not undo a newer file
    for p in pf.promotions:
        conn.execute(
            """INSERT INTO promotions VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT (chain, store_id, promotion_id) DO UPDATE SET
                 description=excluded.description, start_time=excluded.start_time,
                 end_time=excluded.end_time, club_id=excluded.club_id,
                 is_coupon=excluded.is_coupon,
                 allow_multiple_discounts=excluded.allow_multiple_discounts,
                 min_items_offered=excluded.min_items_offered, reward_type=excluded.reward_type,
                 min_qty=excluded.min_qty, discounted_price=excluded.discounted_price,
                 discount_rate=excluded.discount_rate,
                 min_purchase_amount=excluded.min_purchase_amount, remarks=excluded.remarks,
                 additional_restrictions=excluded.additional_restrictions,
                 first_seen=MIN(promotions.first_seen, excluded.first_seen),
                 last_seen=MAX(promotions.last_seen, excluded.last_seen)
               WHERE excluded.last_seen >= promotions.last_seen""",
            (chain, store_id, p.promotion_id, p.description, _iso(p.start_time), _iso(p.end_time),
             p.club_id, _b(p.is_coupon), _b(p.allow_multiple_discounts), _f(p.min_items_offered),
             p.reward_type, _f(p.min_qty), _f(p.discounted_price), _f(p.discount_rate),
             _f(p.min_purchase_amount), p.remarks, p.additional_restrictions, taken, taken),
        )
        conn.executemany(
            f"""INSERT OR {'IGNORE' if older else 'REPLACE'} INTO promotion_items
                (chain, store_id, promotion_id, item_code, gtin, is_gift_item, reward_type, min_qty, max_qty,
                 discount_rate, discounted_price, discounted_price_per_unit, group_id, min_purchase_amount, last_seen)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            [
                (chain, store_id, p.promotion_id, i.item_code, i.gtin, _b(i.is_gift_item),
                 i.reward_type, _f(i.min_qty), _f(i.max_qty), _f(i.discount_rate),
                 _f(i.discounted_price), _f(i.discounted_price_per_unit), i.group_id,
                 _f(i.min_purchase_amount), taken)
                for i in p.items
            ],
        )
        n += len(p.items)
    conn.execute("INSERT OR IGNORE INTO snapshots VALUES (?,?,?,?)", (chain, store_id, "promo", taken))
    log.info("%s/%s promos @%s: %d promotions, %d item rows", chain, store_id, taken, len(pf.promotions), n)
    return n


def load_all() -> dict[str, int]:
    conn = connect()
    stats = {"loaded": 0, "failed": 0}
    for taken_dt, path in _pending(conn):
        rel = path.relative_to(RAW_DIR)
        chain = rel.parts[0]
        taken = _iso(taken_dt)
        try:
            parsed = ilp.parse(path.read_bytes())
            with conn:  # one transaction per file
                if isinstance(parsed, StoresFile):
                    n = _load_stores(conn, chain, parsed, taken)
                else:
                    # Store id from the folder we filed it under; the file header can be blank.
                    store_id = norm_store(rel.parts[1])
                    if isinstance(parsed, PriceFile):
                        n = _load_prices(conn, chain, store_id, parsed, taken)
                    elif isinstance(parsed, PromoFile):
                        n = _load_promos(conn, chain, store_id, parsed, taken)
                    else:
                        raise TypeError(f"unexpected parse result {type(parsed).__name__}")
                conn.execute(
                    "INSERT INTO loaded_files VALUES (?,?,?)",
                    (rel.as_posix(), _iso(datetime.now()), n),
                )
            stats["loaded"] += 1
        except Exception as e:  # noqa: BLE001 - keep loading other files
            stats["failed"] += 1
            log.error("failed to load %s: %s: %s", rel.as_posix(), type(e).__name__, e)
    conn.close()
    return stats


def verify_targets() -> list[str]:
    """Check each target store against the chain's published Stores data.

    Returns problems found. A store missing from the stores table is only
    'unverified' (some chains publish their Stores file intermittently).
    """
    from .config import load_targets

    conn = connect()
    problems = []
    for t in load_targets():
        row = conn.execute(
            "SELECT name, address, city FROM stores WHERE chain=? AND store_id=?",
            (t.chain, norm_store(t.store_id)),
        ).fetchone()
        if row is None:
            log.info("%s/%s (%s): not in any Stores file yet - unverified", t.chain, t.store_id, t.label)
        elif t.expect_city and (row["city"] or "").strip() not in t.expect_city:
            msg = f"{t.chain}/{t.store_id}: expected city {t.expect_city}, Stores file says {tuple(row)}"
            log.warning(msg)
            problems.append(msg)
    conn.close()
    return problems
