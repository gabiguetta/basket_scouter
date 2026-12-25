"""Products the user doesn't want in the deal lists: one by one, or by a word in the name.

Never by a guessed category: a wrong guess would hide a deal without anyone noticing (user,
2026-12-25). A word rule is literal: a product is hidden when its name contains that whole
word (all of them, if several), and the app shows what that covers before it is saved.

Hiding affects what the app suggests ("cheaper here", stock-up, alerts), not what the user
looks up: search, scans, the shopping list and receipts still show everything. A word rule
also leaves out products the user buys; hiding such a product takes hiding it itself.
"""
from __future__ import annotations

import re
import sqlite3
from datetime import datetime
from functools import lru_cache

SCHEMA = """
CREATE TABLE IF NOT EXISTS hidden_deals (
    device_id   TEXT NOT NULL,
    kind        TEXT NOT NULL,          -- product | words
    value       TEXT NOT NULL,          -- GTIN-14 or chain:item_code; or the words, sorted
    name        TEXT,                   -- the product's name, or the words as the user saw them
    hidden_at   TEXT NOT NULL,
    PRIMARY KEY (device_id, kind, value)
);
"""

_WORD = re.compile(r"[^\W\d_](?:[^\W\d_]|['\"](?=[^\W\d_]))*'?")
# Pack sizes and filler: no use as a rule.
_NOT_WORDS = set("גר גרם ג'ר קג ק\"ג קילו מל מ\"ל ליטר ל יח יח' יחידות יחידה של עם ללא או עד ב ה את על סמ ס\"מ מטר".split())


@lru_cache(maxsize=50_000)
def words_of(name: str | None) -> tuple[str, ...]:
    """The words of a product name, in order: "וויסקי מקאלן 12 700 מ"ל" -> [וויסקי, מקאלן]."""
    text = (name or "").replace("׳", "'").replace("`", "'").replace("״", '"')
    out = []
    for w in (m.group(0).lower() for m in _WORD.finditer(text)):
        w = w if w.endswith("ג'") or w.endswith("צ'") else w.rstrip("'")
        if len(w) > 1 and w not in _NOT_WORDS and w not in out:
            out.append(w)
    return tuple(out)


def _norm(name: str | None) -> str:
    return " ".join((name or "").split())


def product_id(chain: str, item_code: str, gtin: str | None) -> str:
    return gtin or f"{chain}:{item_code}"


class Hidden:
    """One user's rules. bought: product ids of what they buy, which word rules never hide."""

    def __init__(self, rows=(), bought=()):
        self.products = {r["value"] for r in rows if r["kind"] == "product"}
        # The same product under another barcode (sizes of one diaper) has the same name.
        self.names = {_norm(r["name"]) for r in rows if r["kind"] == "product" and r["name"]}
        self.words = [frozenset(r["value"].split()) for r in rows if r["kind"] == "words"]
        self.bought = set(bought)

    def __bool__(self) -> bool:
        return bool(self.products or self.words)

    def product(self, *ids: str | None, name: str | None = None) -> bool:
        return any(i in self.products for i in ids if i) or bool(name and _norm(name) in self.names)

    def by_words(self, name: str | None, pid: str) -> bool:
        if not self.words or pid in self.bought:
            return False
        have = set(words_of(name))
        return any(rule <= have for rule in self.words)

    def listing(self, l) -> bool:
        pid = product_id(l.chain, l.item_code, l.gtin)
        return self.product(pid, name=l.name) or self.by_words(l.name, pid)

    def row(self, r: dict) -> bool:
        """For a stock-up row (its product may be a family's main product)."""
        return self.product(r["product"], product_id(r["chain"], r["item_code"], r["gtin"]), name=r["name"]) \
            or self.by_words(r["name"], product_id(r["chain"], r["item_code"], r["gtin"]))

    def alert(self, a: dict) -> bool:
        """An alert is about something the user buys: only hiding the product itself counts."""
        return self.product(a["product"], product_id(a["chain"], a["item_code"], a["gtin"]), name=a["name"])


def rows(conn: sqlite3.Connection, device: str) -> list[sqlite3.Row]:
    return conn.execute("SELECT kind, value, name, hidden_at FROM hidden_deals WHERE device_id = ? "
                        "ORDER BY hidden_at DESC, rowid DESC", (device,)).fetchall()


def version(conn: sqlite3.Connection, device: str | None) -> str:
    n, last = conn.execute("SELECT COUNT(*), GROUP_CONCAT(kind || value) FROM (SELECT kind, value FROM hidden_deals "
                           "WHERE device_id IS ? ORDER BY kind, value)", (device,)).fetchone()
    return f"{n}:{last}"


def load(conn: sqlite3.Connection, device: str | None) -> Hidden:
    found = rows(conn, device) if device else []
    if not any(r["kind"] == "words" for r in found):
        return Hidden(found)
    from .personal import usual_products
    return Hidden(found, (p.key for p in usual_products(conn, device)))


def hide(conn: sqlite3.Connection, device: str, kind: str, value: str, name: str | None) -> str:
    """Returns the rule's stored value (its id for restore())."""
    if kind == "words":
        found = words_of(value)
        if not found:
            raise ValueError("no words to hide by")
        value, name = " ".join(sorted(found)), " ".join(found)
    with conn:
        conn.execute("INSERT OR IGNORE INTO hidden_deals VALUES (?,?,?,?,?)",
                     (device, kind, value, _norm(name) or None, datetime.now().isoformat(sep=" ", timespec="seconds")))
    return value


def restore(conn: sqlite3.Connection, device: str, kind: str | None = None, value: str | None = None) -> int:
    """One rule, or with no arguments all of them."""
    with conn:
        if kind is None:
            return conn.execute("DELETE FROM hidden_deals WHERE device_id = ?", (device,)).rowcount
        return conn.execute("DELETE FROM hidden_deals WHERE device_id = ? AND kind = ? AND value = ?",
                            (device, kind, value)).rowcount
