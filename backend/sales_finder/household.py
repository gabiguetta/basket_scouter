"""A household: several phones that share receipts, products and the store list.

Every per-user row is stored under an owner id: the phone's own id, or, once it
joins a household, the household's id ("hh-..."). Joining moves the phone's data
into the household; leaving gives the phone its own copy of everything, so it is
never a one-way door.
"""
from __future__ import annotations

import json
import secrets
import time
import uuid
from datetime import datetime, timedelta

INVITE_MINUTES = 15
SCHEMA = """
CREATE TABLE IF NOT EXISTS households (
    device_id       TEXT PRIMARY KEY,
    household_id    TEXT NOT NULL,
    joined_at       TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS household_invites (
    code            TEXT PRIMARY KEY,
    household_id    TEXT NOT NULL,
    expires_at      TEXT NOT NULL
);
-- The shared store list (phones keep their own list when not in a household).
CREATE TABLE IF NOT EXISTS household_stores (
    household_id    TEXT PRIMARY KEY,
    stores          TEXT NOT NULL,          -- JSON list of "chain:store_id"
    updated_at      TEXT NOT NULL
);
-- The store they usually go to, when they said so (otherwise it's read off the receipts).
CREATE TABLE IF NOT EXISTS usual_stores (
    owner           TEXT PRIMARY KEY,       -- household or phone
    chain           TEXT NOT NULL,
    store_id        TEXT NOT NULL
);
"""


MAX_WRONG_CODES = 20      # within the life of a code, by all phones together
_wrong_codes: list[float] = []


class HouseholdError(ValueError):
    pass


class TooManyTries(HouseholdError):
    pass


def _now() -> datetime:
    return datetime.now()


def ensure_schema(conn) -> None:
    conn.executescript(SCHEMA)


def owner(conn, device: str) -> str:
    """Whose data this phone sees: its household's, or its own."""
    row = conn.execute("SELECT household_id FROM households WHERE device_id = ?", (device,)).fetchone()
    return row[0] if row else device


def _move(conn, src: str, dst: str) -> None:
    """All of src's rows become dst's (products marked by both are kept once)."""
    conn.execute("UPDATE receipts SET device_id = ? WHERE device_id = ?", (dst, src))
    for table in ("watchlist", "hidden_products", "hidden_deals"):
        conn.execute(f"UPDATE OR IGNORE {table} SET device_id = ? WHERE device_id = ?", (dst, src))
        conn.execute(f"DELETE FROM {table} WHERE device_id = ?", (src,))
    conn.execute("UPDATE added_stores SET added_by = ? WHERE added_by = ?", (dst, src))
    conn.execute("UPDATE OR IGNORE usual_stores SET owner = ? WHERE owner = ?", (dst, src))
    conn.execute("DELETE FROM usual_stores WHERE owner = ?", (src,))
    conn.execute("UPDATE shopping_items SET owner = ? WHERE owner = ?", (dst, src))
    conn.execute("UPDATE OR IGNORE shopping_history SET owner = ? WHERE owner = ?", (dst, src))
    conn.execute("DELETE FROM shopping_history WHERE owner = ?", (src,))


def _copy(conn, src: str, dst: str) -> None:
    """dst gets its own copy of src's receipts and products."""
    for r in conn.execute("SELECT * FROM receipts WHERE device_id = ?", (src,)).fetchall():
        cols = [k for k in r.keys() if k != "id"]
        new_id = conn.execute(
            f"INSERT INTO receipts ({','.join(cols)}) VALUES ({','.join('?' * len(cols))})",
            [dst if k == "device_id" else r[k] for k in cols]).lastrowid
        line_cols = [c[1] for c in conn.execute("PRAGMA table_info(receipt_lines)") if c[1] != "receipt_id"]
        conn.execute(
            f"INSERT INTO receipt_lines (receipt_id, {','.join(line_cols)}) "
            f"SELECT ?, {','.join(line_cols)} FROM receipt_lines WHERE receipt_id = ?", (new_id, r["id"]))
    conn.execute("INSERT OR IGNORE INTO watchlist (device_id, product, name, added_at) "
                 "SELECT ?, product, name, added_at FROM watchlist WHERE device_id = ?", (dst, src))
    conn.execute("INSERT INTO shopping_items (owner, text, product, product_name, checked, qty, created_at, updated_at) "
                 "SELECT ?, text, product, product_name, checked, qty, created_at, updated_at FROM shopping_items "
                 "WHERE owner = ? ORDER BY id", (dst, src))
    conn.execute("INSERT OR IGNORE INTO shopping_history (owner, text, product, product_name, times, last_used) "
                 "SELECT ?, text, product, product_name, times, last_used FROM shopping_history WHERE owner = ?",
                 (dst, src))
    conn.execute("INSERT OR IGNORE INTO usual_stores SELECT ?, chain, store_id FROM usual_stores WHERE owner = ?", (dst, src))
    conn.execute("INSERT OR IGNORE INTO hidden_products (device_id, product) "
                 "SELECT ?, product FROM hidden_products WHERE device_id = ?", (dst, src))
    conn.execute("INSERT OR IGNORE INTO hidden_deals (device_id, kind, value, name, hidden_at) "
                 "SELECT ?, kind, value, name, hidden_at FROM hidden_deals WHERE device_id = ?", (dst, src))


def members(conn, household_id: str) -> int:
    return conn.execute("SELECT COUNT(*) FROM households WHERE household_id = ?", (household_id,)).fetchone()[0]


def status(conn, device: str) -> dict:
    hh = owner(conn, device)
    if hh == device:
        return {"in_household": False, "members": 1, "stores": None}
    row = conn.execute("SELECT stores FROM household_stores WHERE household_id = ?", (hh,)).fetchone()
    return {"in_household": True, "members": members(conn, hh), "stores": json.loads(row[0]) if row else None}


def invite(conn, device: str) -> dict:
    """A short code another phone enters to join. The first invite creates the household."""
    with conn:
        hh = owner(conn, device)
        if hh == device:
            hh = f"hh-{uuid.uuid4()}"
            _move(conn, device, hh)
            conn.execute("INSERT INTO households VALUES (?,?,?)", (device, hh, _now().isoformat(sep=" ", timespec="seconds")))
        conn.execute("DELETE FROM household_invites WHERE expires_at < ?", (_now().isoformat(sep=" "),))
        code = f"{secrets.randbelow(10**6):06d}"
        expires = _now() + timedelta(minutes=INVITE_MINUTES)
        conn.execute("INSERT OR REPLACE INTO household_invites VALUES (?,?,?)",
                     (code, hh, expires.isoformat(sep=" ", timespec="seconds")))
    return {"code": code, "expires_at": expires.isoformat(sep=" ", timespec="seconds"), "minutes": INVITE_MINUTES}


def join(conn, device: str, code: str, stores: list[str] | None = None) -> dict:
    """Join with an invite code. This phone's receipts and products join the household's."""
    global _wrong_codes
    now = time.monotonic()
    _wrong_codes = [t for t in _wrong_codes if now - t < INVITE_MINUTES * 60]
    if len(_wrong_codes) >= MAX_WRONG_CODES:     # six digits can be guessed, given enough tries
        raise TooManyTries("too many wrong codes: try again later")
    with conn:
        row = conn.execute("SELECT household_id, expires_at FROM household_invites WHERE code = ?", (code,)).fetchone()
        if row is None or row[1] < _now().isoformat(sep=" "):
            _wrong_codes.append(now)
            raise HouseholdError("invalid or expired code")
        hh = row[0]
        current = owner(conn, device)
        if current == hh:
            return status(conn, device)
        if current != device:
            raise HouseholdError("already in another household: leave it first")
        _move(conn, device, hh)
        conn.execute("INSERT INTO households VALUES (?,?,?)", (device, hh, _now().isoformat(sep=" ", timespec="seconds")))
        conn.execute("DELETE FROM household_invites WHERE code = ?", (code,))
        if stores:   # the household's list gains the joiner's stores
            have = set(json.loads(r[0])) if (r := conn.execute(
                "SELECT stores FROM household_stores WHERE household_id = ?", (hh,)).fetchone()) else set()
            _set_stores(conn, hh, sorted(have | set(stores)))
    return status(conn, device)


def leave(conn, device: str) -> dict:
    """Back to this phone's own data: a copy of everything shared so far."""
    with conn:
        hh = owner(conn, device)
        if hh == device:
            return status(conn, device)
        stores = conn.execute("SELECT stores FROM household_stores WHERE household_id = ?", (hh,)).fetchone()
        conn.execute("DELETE FROM households WHERE device_id = ?", (device,))
        if members(conn, hh) == 0:        # the last one out takes the data, no copy needed
            _move(conn, hh, device)
            conn.execute("DELETE FROM household_stores WHERE household_id = ?", (hh,))
            conn.execute("DELETE FROM household_invites WHERE household_id = ?", (hh,))
        else:
            _copy(conn, hh, device)
    result = status(conn, device)
    result["stores"] = json.loads(stores[0]) if stores else None   # the phone keeps the shared list
    return result


def _set_stores(conn, hh: str, stores: list[str]) -> None:
    conn.execute("INSERT OR REPLACE INTO household_stores VALUES (?,?,?)",
                 (hh, json.dumps(sorted(set(stores))), _now().isoformat(sep=" ", timespec="seconds")))


def set_stores(conn, device: str, stores: list[str]) -> dict:
    with conn:
        hh = owner(conn, device)
        if hh == device:
            raise HouseholdError("not in a household")
        _set_stores(conn, hh, stores)
    return status(conn, device)
