"""The user's own data: receipt history (with lines they can drop) and "my products".

Everything here is per device (the anonymous id the app sends); a device
only ever sees and changes its own receipts and products.
"""

from __future__ import annotations

import sqlite3

from .deals import Market, StoreKey
from .load import NO_MAKER, norm_store
from .personal import UsualProduct, usual_products
from .receipt import Line, ParsedReceipt, _listing_at, compare


class NotFound(LookupError):
    pass


def list_receipts(conn: sqlite3.Connection, device: str, labels: dict[StoreKey, str]) -> list[dict]:
    rows = conn.execute(
        """SELECT r.*, (SELECT COUNT(*) FROM receipt_lines l WHERE l.receipt_id = r.id AND l.excluded = 0) AS kept
           FROM receipts r WHERE r.device_id = ? ORDER BY COALESCE(r.purchased_at, r.uploaded_at) DESC""",
        (device,),
    ).fetchall()
    return [{
        "receipt_id": r["id"], "chain": r["chain"], "store_id": r["store_id"],
        "store": labels.get((r["chain"], r["store_id"])) or _store_name(conn, r["chain"], r["store_id"]),
        "purchased_at": r["purchased_at"], "total": r["total"],
        "lines": r["kept"], "complete": bool(r["complete"]) if r["complete"] is not None else None,
    } for r in rows]


def _store_name(conn, chain: str, store_id: str) -> str | None:
    row = conn.execute("SELECT name FROM stores WHERE chain = ? AND store_id = ?", (chain, store_id)).fetchone()
    return row[0] if row else None


def _receipt_row(conn, device: str, rid: int) -> sqlite3.Row:
    row = conn.execute("SELECT * FROM receipts WHERE id = ? AND device_id IS ?", (rid, device)).fetchone()
    if row is None:
        raise NotFound(f"receipt {rid}")
    return row


def receipt_detail(conn: sqlite3.Connection, device: str, rid: int,
                   everywhere: Market, market: Market | None) -> dict:
    """A saved receipt: every line as read (named, and whether the user removed
    it), and the comparison over the kept lines. `market` must include the
    receipt's store; None when we no longer follow that store."""
    r = _receipt_row(conn, device, rid)
    store = (r["chain"], norm_store(r["store_id"]))
    rows = conn.execute("SELECT * FROM receipt_lines WHERE receipt_id = ? ORDER BY line_no", (rid,)).fetchall()
    lines = []
    for l in rows:
        lst = _listing_at(everywhere, store, l["item_code"]) if store in everywhere.listings else None
        name = lst.name if lst else _item_name(conn, r["chain"], l["item_code"], l["gtin"]) or l["name"]
        lines.append({
            "line_no": l["line_no"], "code": l["item_code"], "name": name,
            "qty": l["qty"], "weight_kg": l["weight_kg"], "unit_price": l["unit_price"], "total": l["total"],
            "excluded": bool(l["excluded"]), "recognized": lst is not None,
        })
    kept = ParsedReceipt(
        [Line(l["item_code"], l["qty"], l["weight_kg"], l["unit_price"], l["total"]) for l in rows if not l["excluded"]],
        r["purchased_at"], r["total"],
    )
    # A coupon on the whole receipt isn't saved by itself: it is what the lines exceed the total by
    printed = sum(l["total"] or 0 for l in rows)
    if r["complete"] and r["total"] and printed:
        kept.charges = round(min(0.0, r["total"] - printed) * kept.lines_sum / printed, 2)
    result = compare(market, kept, store) if market is not None and store in market.listings else {
        "store": {"chain": store[0], "store_id": store[1], "label": _store_name(conn, *store)},
        "purchased_at": r["purchased_at"], "total": r["total"], "comparisons": [], "unrecognized_lines": [],
    }
    result["receipt_id"] = rid
    result["lines"] = lines
    return result


def _item_name(conn, chain: str, code: str, gtin: str | None) -> str | None:
    row = conn.execute("SELECT name FROM items WHERE chain = ? AND item_code = ?", (chain, code)).fetchone()
    if row is None and gtin:
        row = conn.execute("SELECT name FROM items WHERE gtin = ? AND name IS NOT NULL LIMIT 1", (gtin,)).fetchone()
    return row[0] if row else None


def receipt_store(conn: sqlite3.Connection, device: str, rid: int) -> StoreKey:
    r = _receipt_row(conn, device, rid)
    return r["chain"], norm_store(r["store_id"])


def set_line_excluded(conn: sqlite3.Connection, device: str, rid: int, line_no: int, excluded: bool) -> None:
    _receipt_row(conn, device, rid)
    with conn:
        cur = conn.execute("UPDATE receipt_lines SET excluded = ? WHERE receipt_id = ? AND line_no = ?",
                           (int(excluded), rid, line_no))
    if cur.rowcount == 0:
        raise NotFound(f"line {line_no}")


def delete_receipt(conn: sqlite3.Connection, device: str, rid: int) -> None:
    _receipt_row(conn, device, rid)
    with conn:
        conn.execute("DELETE FROM receipt_lines WHERE receipt_id = ?", (rid,))
        conn.execute("DELETE FROM receipts WHERE id = ?", (rid,))


# --- my products -------------------------------------------------------------------

def my_products(conn: sqlite3.Connection, device: str, labels: dict[StoreKey, str],
                everywhere: Market | None = None) -> list[dict]:
    """One row per product family: variants the user bought ("קוטג' מהדרין", "קוטג' תנובה") are one
    product; `also` / `variants` list the others (removing the row removes them all)."""
    from .personal import families
    products = usual_products(conn, device)
    fams = families(everywhere, products) if everywhere is not None else None
    groups = [f.members for f in fams] if fams is not None else [[p] for p in products]
    def row(ms: list[UsualProduct]) -> dict:
        p = ms[0]
        last = max(ms, key=lambda m: m.last_bought or "")
        return {
            "product": p.key, "name": p.name, "barcode": p.code if p.chain is None else None,
            "from_receipts": any(m.times > 0 for m in ms), "times_bought": sum(m.times for m in ms),
            "last_bought": last.last_bought, "last_paid": last.last_paid,
            "per_kg": p.chain is not None,   # in-store codes are produce
            "last_store": labels.get((last.chain, norm_store(last.store_id))) if last.chain and last.store_id else None,
            "watched": any(m.watched for m in ms),
            "also": [m.key for m in ms[1:]],
            "variants": sorted({m.name for m in ms[1:] if m.name and m.name != p.name}),
        }
    return [row(ms) for ms in groups]


def remove_product(conn: sqlite3.Connection, device: str, product: str) -> None:
    """Off "my products": unmarked, and hidden if it came from receipts."""
    with conn:
        conn.execute("DELETE FROM watchlist WHERE device_id = ? AND product = ?", (device, product))
        conn.execute("INSERT OR IGNORE INTO hidden_products VALUES (?, ?)", (device, product))


def unhide(conn: sqlite3.Connection, device: str, product: str) -> None:
    with conn:
        conn.execute("DELETE FROM hidden_products WHERE device_id = ? AND product = ?", (device, product))


def personal_version(conn: sqlite3.Connection, device: str | None) -> str:
    """Changes whenever anything alerts depend on changes, for caching."""
    from . import hidden
    return hidden.version(conn, device) + "|" + "|".join(str(v) for v in conn.execute(
        """SELECT
             (SELECT COALESCE(MAX(uploaded_at), '') || COUNT(*) FROM receipts WHERE device_id IS ? OR device_id IS NULL),
             (SELECT COUNT(*) || ':' || COALESCE(SUM(l.excluded), 0) FROM receipt_lines l
                JOIN receipts r ON r.id = l.receipt_id WHERE r.device_id IS ?),
             (SELECT GROUP_CONCAT(product) FROM (SELECT product FROM watchlist WHERE device_id IS ? ORDER BY product)),
             (SELECT GROUP_CONCAT(product) FROM (SELECT product FROM hidden_products WHERE device_id IS ? ORDER BY product))""",
        (device, device, device, device)).fetchone())


# --- search ------------------------------------------------------------------------

def search_products(conn: sqlite3.Connection, query: str, limit: int = 30) -> list[dict]:
    """Barcoded products whose name has every word of the query; the ones most
    chains sell first (more likely what the user means, and comparable)."""
    words = [w for w in query.split() if w][:5]
    if not words:
        return []
    where = " AND ".join("name LIKE ?" for _ in words)
    rows = conn.execute(
        f"""SELECT gtin, MIN(name) AS name, MIN(CASE WHEN TRIM(manufacturer) NOT IN ({','.join('?' * len(NO_MAKER))}) THEN manufacturer END) AS manufacturer, COUNT(DISTINCT chain) AS chains
            FROM items WHERE gtin IS NOT NULL AND name IS NOT NULL AND {where}
            GROUP BY gtin ORDER BY chains DESC, LENGTH(MIN(name)) LIMIT ?""",
        [*NO_MAKER, *(f"%{w}%" for w in words), limit],
    ).fetchall()
    return [{"barcode": r["gtin"], "name": r["name"], "manufacturer": r["manufacturer"], "chains": r["chains"]}
            for r in rows]


def month_summary(conn: sqlite3.Connection, device: str, month: str, everywhere: Market,
                  market_with) -> dict:
    """What the month's receipts cost, and what the same baskets cost at the user's
    other stores today. `market_with(store)` gives a Market of the user's stores plus
    the receipt's own. Today's prices, not the purchase day's (no older history yet)."""
    rows = conn.execute(
        """SELECT id, chain, store_id, total FROM receipts
           WHERE device_id = ? AND substr(COALESCE(purchased_at, uploaded_at), 1, 7) = ?""",
        (device, month)).fetchall()
    spent = round(sum(r["total"] or 0 for r in rows), 2)
    by_store: dict[str, float] = {}
    alt_store: dict[str, float] = {}       # whole baskets moved to one other store
    split_saving = 0.0                     # each item where it is cheapest
    items: dict[str, dict] = {}
    for r in rows:
        store = (r["chain"], norm_store(r["store_id"]))
        label = everywhere.labels.get(store) or _store_name(conn, *store) or r["chain"]
        by_store[label] = round(by_store.get(label, 0) + (r["total"] or 0), 2)
        market = market_with(store) if store in everywhere.labels else None
        if market is None:
            continue
        detail = receipt_detail(conn, device, r["id"], everywhere, market)
        cheapest: dict[str, tuple[float, dict, str]] = {}
        for c in detail["comparisons"]:
            alt_store[c["store"]] = round(alt_store.get(c["store"], 0) + c["saving"], 2)
            for it in c["items"]:
                if it["gap"] > 0 and (it["item_code"] not in cheapest or it["gap"] > cheapest[it["item_code"]][0]):
                    cheapest[it["item_code"]] = (it["gap"], it, c["store"])
        for code, (gap, it, where) in cheapest.items():
            split_saving += gap
            agg = items.setdefault(it["name"] or code, {"name": it["name"] or code, "overpaid": 0.0, "times": 0,
                                                       "cheaper_at": where, "bought_at": label})
            agg["overpaid"] = round(agg["overpaid"] + gap, 2)
            agg["times"] += 1
    best = max(alt_store.items(), key=lambda kv: kv[1], default=None)
    return {
        "month": month, "receipts": len(rows), "spent": spent,
        "by_store": [{"store": s, "spent": v} for s, v in sorted(by_store.items(), key=lambda kv: -kv[1])],
        "best_single_store": {"store": best[0], "saving": best[1]} if best and best[1] > 0 else None,
        "split_saving": round(split_saving, 2),
        "top_overpaid": sorted(items.values(), key=lambda i: -i["overpaid"])[:5],
        "prices_as_of": "today",
    }
