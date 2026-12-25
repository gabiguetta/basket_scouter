"""SQLite schema. Prices and promotions are derived from data/raw and can be loaded again;
receipts, shopping lists, households and followed products exist ONLY here: never delete
data/prices.db to rebuild it. `backup` keeps a week of daily copies in data/backups.

Prices are stored as intervals rather than daily rows: a row in
price_history means "this store sold this item at this price in every
snapshot from first_seen to last_seen". A new row starts only when the
price changes, which keeps a year of history small. A gap (item missing
from snapshots) shows up as last_seen lagging behind the store's latest
snapshot.
"""

from __future__ import annotations

import sqlite3
from datetime import datetime
from pathlib import Path

from .config import DB_PATH

SCHEMA = """
PRAGMA journal_mode = WAL;

-- Stores users added from the branch catalog; collected like stores.toml's.
CREATE TABLE IF NOT EXISTS added_stores (
    chain       TEXT NOT NULL,
    store_id    TEXT NOT NULL,      -- as published (what the chain's portal expects)
    label       TEXT NOT NULL,
    added_by    TEXT,               -- device id
    added_at    TEXT NOT NULL,
    PRIMARY KEY (chain, store_id)
);

CREATE TABLE IF NOT EXISTS stores (
    chain           TEXT NOT NULL,
    store_id        TEXT NOT NULL,      -- normalized: leading zeros stripped
    name            TEXT,
    address         TEXT,
    city            TEXT,
    sub_chain_id    TEXT,
    sub_chain_name  TEXT,
    store_type      INTEGER,
    updated_at      TEXT,
    PRIMARY KEY (chain, store_id)
);

-- Chain-level catalog: one row per item code a chain publishes.
-- gtin is the cross-chain join key (NULL for internal / weighted codes).
CREATE TABLE IF NOT EXISTS items (
    chain               TEXT NOT NULL,
    item_code           TEXT NOT NULL,
    gtin                TEXT,
    name                TEXT,
    manufacturer        TEXT,
    quantity            REAL,
    unit_qty            TEXT,
    unit_of_measure     TEXT,
    is_weighted         INTEGER,
    qty_in_package      REAL,
    updated_at          TEXT,
    PRIMARY KEY (chain, item_code)
);
CREATE INDEX IF NOT EXISTS items_gtin ON items (gtin);

CREATE TABLE IF NOT EXISTS price_history (
    id          INTEGER PRIMARY KEY,
    chain       TEXT NOT NULL,
    store_id    TEXT NOT NULL,
    item_code   TEXT NOT NULL,
    price       REAL NOT NULL,
    unit_price  REAL,
    first_seen  TEXT NOT NULL,          -- snapshot time, naive Israel local time
    last_seen   TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS price_history_item ON price_history (chain, store_id, item_code, last_seen);

CREATE TABLE IF NOT EXISTS promotions (
    chain                   TEXT NOT NULL,
    store_id                TEXT NOT NULL,
    promotion_id            TEXT NOT NULL,
    description             TEXT,
    start_time              TEXT,
    end_time                TEXT,
    club_id                 TEXT,       -- raw label as published
    is_coupon               INTEGER,
    allow_multiple_discounts INTEGER,
    min_items_offered       REAL,
    reward_type             INTEGER,
    min_qty                 REAL,
    discounted_price        REAL,
    discount_rate           REAL,
    min_purchase_amount     REAL,
    remarks                 TEXT,
    additional_restrictions TEXT,
    first_seen              TEXT NOT NULL,
    last_seen               TEXT NOT NULL,
    PRIMARY KEY (chain, store_id, promotion_id)
);

CREATE TABLE IF NOT EXISTS promotion_items (
    chain                       TEXT NOT NULL,
    store_id                    TEXT NOT NULL,
    promotion_id                TEXT NOT NULL,
    item_code                   TEXT NOT NULL,
    gtin                        TEXT,
    is_gift_item                INTEGER,
    reward_type                 INTEGER,
    min_qty                     REAL,
    max_qty                     REAL,
    discount_rate               REAL,
    discounted_price            REAL,
    discounted_price_per_unit   REAL,
    group_id                    INTEGER,
    min_purchase_amount         REAL,
    last_seen                   TEXT,   -- the last file that had this item in the promotion
    PRIMARY KEY (chain, store_id, promotion_id, item_code)
);
CREATE INDEX IF NOT EXISTS promotion_items_item ON promotion_items (chain, store_id, item_code);

-- Latest snapshot time per store and file kind, to tell "item gone" from "no data".
CREATE TABLE IF NOT EXISTS snapshots (
    chain       TEXT NOT NULL,
    store_id    TEXT NOT NULL,
    kind        TEXT NOT NULL,          -- price | promo
    taken_at    TEXT NOT NULL,
    PRIMARY KEY (chain, store_id, kind, taken_at)
);

-- The user's own purchases (from receipt photos): the basis for personal alerts.
CREATE TABLE IF NOT EXISTS receipts (
    id              INTEGER PRIMARY KEY,
    device_id       TEXT,                   -- anonymous id the app generates; NULL = from before ids
    chain           TEXT NOT NULL,
    store_id        TEXT NOT NULL,
    purchased_at    TEXT,
    total           REAL,
    n_lines         INTEGER,
    complete        INTEGER,                -- lines add up to the printed total
    uploaded_at     TEXT NOT NULL,
    receipt_no      TEXT                    -- printed receipt number, when OCR read it
);
CREATE INDEX IF NOT EXISTS receipts_device ON receipts (device_id, chain, store_id, purchased_at);
CREATE TABLE IF NOT EXISTS receipt_lines (
    receipt_id      INTEGER NOT NULL REFERENCES receipts(id) ON DELETE CASCADE,
    line_no         INTEGER NOT NULL,
    item_code       TEXT NOT NULL,
    gtin            TEXT,
    qty             REAL,
    weight_kg       REAL,
    unit_price      REAL,
    total           REAL,
    excluded        INTEGER NOT NULL DEFAULT 0,   -- the user removed it (misread line)
    name            TEXT,                         -- as printed, for products missing from the price files
    PRIMARY KEY (receipt_id, line_no)
);
CREATE INDEX IF NOT EXISTS receipt_lines_item ON receipt_lines (item_code);

-- Products from the user's receipts that they removed from "my products".
CREATE TABLE IF NOT EXISTS hidden_products (
    device_id       TEXT NOT NULL,
    product         TEXT NOT NULL,          -- same keys as watchlist
    PRIMARY KEY (device_id, product)
);

-- Products the user marked "I buy this" (from a scan), besides what receipts show.
CREATE TABLE IF NOT EXISTS watchlist (
    device_id       TEXT NOT NULL,
    product         TEXT NOT NULL,          -- GTIN-14, or chain:item_code for in-store codes
    name            TEXT,
    added_at        TEXT NOT NULL,
    PRIMARY KEY (device_id, product)
);

CREATE TABLE IF NOT EXISTS loaded_files (
    path        TEXT PRIMARY KEY,       -- relative to data/raw
    loaded_at   TEXT NOT NULL,
    n_rows      INTEGER
);
"""


def connect(path: Path = DB_PATH, check_same_thread: bool = True) -> sqlite3.Connection:
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(path, check_same_thread=check_same_thread, timeout=30)
    conn.row_factory = sqlite3.Row
    _migrate(conn)
    conn.executescript(SCHEMA)
    from .household import SCHEMA as HOUSEHOLD_SCHEMA
    conn.executescript(HOUSEHOLD_SCHEMA)
    from .hidden import SCHEMA as HIDDEN_SCHEMA
    conn.executescript(HIDDEN_SCHEMA)
    from .shopping import SCHEMA as SHOPPING_SCHEMA, migrate as shopping_migrate
    shopping_migrate(conn)
    conn.executescript(SHOPPING_SCHEMA)
    return conn


def _migrate(conn: sqlite3.Connection) -> None:
    line_cols = {r[1] for r in conn.execute("PRAGMA table_info(receipt_lines)")}
    if line_cols and "excluded" not in line_cols:
        with conn:
            conn.execute("ALTER TABLE receipt_lines ADD COLUMN excluded INTEGER NOT NULL DEFAULT 0")
    if line_cols and "name" not in line_cols:
        with conn:
            conn.execute("ALTER TABLE receipt_lines ADD COLUMN name TEXT")
    _migrate_receipts_v2(conn)
    receipt_cols = {r[1] for r in conn.execute("PRAGMA table_info(receipts)")}
    if receipt_cols and "receipt_no" not in receipt_cols:
        with conn:
            conn.execute("ALTER TABLE receipts ADD COLUMN receipt_no TEXT")
    promo_cols = {r[1] for r in conn.execute("PRAGMA table_info(promotion_items)")}
    if promo_cols and "last_seen" not in promo_cols:
        with conn:
            conn.execute("ALTER TABLE promotion_items ADD COLUMN last_seen TEXT")
            conn.execute("""UPDATE promotion_items SET last_seen = (
                SELECT p.last_seen FROM promotions p WHERE p.chain = promotion_items.chain
                   AND p.store_id = promotion_items.store_id AND p.promotion_id = promotion_items.promotion_id)""")


def _migrate_receipts_v2(conn: sqlite3.Connection) -> None:
    """receipts v1 had UNIQUE(chain, store_id, purchased_at, total) and no device:
    a re-upload without a readable total was saved again as a new receipt."""
    cols = {r[1] for r in conn.execute("PRAGMA table_info(receipts)")}
    if not cols or "device_id" in cols:
        return
    with conn:
        conn.executescript("""
            CREATE TABLE receipts_v2 (
                id INTEGER PRIMARY KEY, device_id TEXT, chain TEXT NOT NULL, store_id TEXT NOT NULL,
                purchased_at TEXT, total REAL, n_lines INTEGER, complete INTEGER, uploaded_at TEXT NOT NULL);
            INSERT INTO receipts_v2
                SELECT r.id, NULL, r.chain, r.store_id, r.purchased_at, r.total,
                       (SELECT COUNT(*) FROM receipt_lines l WHERE l.receipt_id = r.id), NULL, r.uploaded_at
                FROM receipts r;
            -- Same store and minute = same receipt: keep the copy with the most lines.
            DELETE FROM receipts_v2 WHERE purchased_at IS NOT NULL AND id NOT IN (
                SELECT (SELECT id FROM receipts_v2 b WHERE b.chain = a.chain AND b.store_id = a.store_id
                          AND b.purchased_at = a.purchased_at
                        ORDER BY b.total IS NULL, b.n_lines DESC, b.id LIMIT 1)
                FROM receipts_v2 a WHERE a.purchased_at IS NOT NULL);
            DELETE FROM receipt_lines WHERE receipt_id NOT IN (SELECT id FROM receipts_v2);
            DROP TABLE receipts;
            ALTER TABLE receipts_v2 RENAME TO receipts;
        """)


KEEP_BACKUPS = 7


def backup(path: Path | None = None, folder: Path | None = None) -> Path:
    """A daily copy of the database: receipts and the shopping list exist nowhere else. Keeps the last week."""
    src_path = Path(path or DB_PATH)
    folder = folder or src_path.parent / "backups"
    folder.mkdir(parents=True, exist_ok=True)
    out = folder / f"prices-{datetime.now():%Y-%m-%d}.db"
    part = out.with_suffix(".part")
    part.unlink(missing_ok=True)
    src, dst = sqlite3.connect(src_path), sqlite3.connect(part)
    try:
        src.backup(dst)
        ok = dst.execute("PRAGMA quick_check").fetchone()[0]
    finally:
        dst.close()
        src.close()
    if ok != "ok":
        raise sqlite3.DatabaseError(f"the copy is damaged: {ok}")
    part.replace(out)
    for old in sorted(folder.glob("prices-????-??-??.db"))[:-KEEP_BACKUPS]:
        old.unlink()
    return out
