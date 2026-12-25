"""The household's shopping list: free text, optionally tied to a product.

Items are whatever the user typed ("שיבולת שועל", "משהו לעוגה"); nothing has to
be found in the catalog. When they want to know where to shop, each item is
matched at each store: the exact product if they linked one, else what they
bought before under that name, else the cheapest similar product there.
"""
from __future__ import annotations

import functools
import math
import re
import sqlite3
import statistics
import threading
import time
from datetime import datetime, timedelta

from israeli_prices import to_gtin14

from .categories import category
from .deals import Listing, Market, StoreKey
from .pricing import per_unit

SCHEMA = """
CREATE TABLE IF NOT EXISTS shopping_items (
    id              INTEGER PRIMARY KEY,
    owner           TEXT NOT NULL,          -- device or household id
    text            TEXT NOT NULL,
    product         TEXT,                   -- GTIN-14 when the user picked a product
    product_name    TEXT,
    checked         INTEGER NOT NULL DEFAULT 0,
    qty             INTEGER NOT NULL DEFAULT 1,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS shopping_owner ON shopping_items (owner, checked);
-- Everything ever typed, for autocomplete.
CREATE TABLE IF NOT EXISTS shopping_history (
    owner           TEXT NOT NULL,
    text            TEXT NOT NULL,
    product         TEXT,
    product_name    TEXT,
    times           INTEGER NOT NULL DEFAULT 1,
    last_used       TEXT NOT NULL,
    PRIMARY KEY (owner, text)
);
-- Changes phones made (possibly offline) and sent, by the phone's own id for the change: a change sent
-- again because the answer got lost is applied once. item: the line an "add" went to.
CREATE TABLE IF NOT EXISTS shopping_ops (
    op              TEXT PRIMARY KEY,
    item            INTEGER,
    applied_at      TEXT NOT NULL
);
"""

_QTY = re.compile(r"^(\d{1,2})\s*(?:x|X|×|\*|יח'?|יחידות)?\s+(.+)$"     # "2 חלב", "2x חלב", "3 יח חלב"
                  r"|^(.+?)\s*(?:x|X|×|\*)\s*(\d{1,2})$"                 # "חלב x2", "חלב *2"
                  r"|^(.+?)\s+([1-9])$")                                   # "חלב 2" (not "במבה 80": a size)
_QTY_WORDS = {"שני": 2, "שתי": 2, "זוג": 2, "שלוש": 3, "שלושה": 3, "ארבע": 4, "ארבעה": 4, "חמש": 5, "חמישה": 5}
_WORD = re.compile(r"[^\s\"'׳״.,()\-]+")


def migrate(conn) -> None:
    cols = {r[1] for r in conn.execute("PRAGMA table_info(shopping_history)")}
    if cols and "product_name" not in cols:
        with conn:
            conn.execute("ALTER TABLE shopping_history ADD COLUMN product_name TEXT")
    cols = {r[1] for r in conn.execute("PRAGMA table_info(shopping_items)")}
    if cols and "qty" not in cols:
        with conn:
            conn.execute("ALTER TABLE shopping_items ADD COLUMN qty INTEGER NOT NULL DEFAULT 1")
    # products once saved with the 13 digits on the pack: prices are kept by 14, so they were never found
    for table in ("shopping_items", "shopping_history") if cols else ():
        for (p,) in conn.execute(f"SELECT DISTINCT product FROM {table} WHERE length(product) < 14").fetchall():
            if to_gtin14(p):
                with conn:
                    conn.execute(f"UPDATE {table} SET product = ? WHERE product = ?", (to_gtin14(p), p))


def _now() -> str:
    # to the microsecond: the phones notice each other's changes by it, and two can fall in one second
    return datetime.now().isoformat(sep=" ", timespec="microseconds")


_last_id = 0
_id_lock = threading.Lock()


def _new_id(conn) -> int:
    """Never one that was used before: a phone with an old screen would tick another item."""
    last = conn.execute("SELECT MAX(COALESCE((SELECT MAX(id) FROM shopping_items), 0),"
                        " COALESCE((SELECT MAX(item) FROM shopping_ops), 0))").fetchone()[0]
    global _last_id      # one given and deleted within the same millisecond isn't in the tables any more
    with _id_lock:
        _last_id = max(last + 1, int(time.time() * 1000), _last_id + 1)
        return _last_id


def parse_qty(text: str) -> tuple[int, str]:
    """"2 חלב" / "חלב x2" / "חלב 2" / "שני חלב" -> (2, "חלב"). Not "חלב 3%" or "קפה 200"."""
    text = text.strip()
    # "12 ביצים" is one carton, "פמפרס 5" a size, "7 אפ" a drink
    if re.match(r"^(?:6|10|12|15|18|20|24|30)\s+ביצים", text) or re.match(r"^7\s*(?:אפ|up)\b", text, re.I) or (
            re.search(r"פמפרס|האגיס|חיתול|טיטול", text) and re.search(r"\s[1-7]$", text)):
        return 1, text
    first, _, rest = text.partition(" ")
    if first in _QTY_WORDS and rest.strip():
        return _QTY_WORDS[first], rest.strip()
    m = _QTY.match(text)
    if not m:
        return 1, text
    if m.group(1):
        return max(1, int(m.group(1))), m.group(2).strip()
    if m.group(4):
        return max(1, int(m.group(4))), m.group(3).strip()
    if m.group(5).split()[-1] in ("מידה", "שלב", "גודל", "מס", "מס'"):
        return 1, text                       # "פמפרס מידה 5": a size, not five of it
    return int(m.group(6)), m.group(5).strip()


def _row(r) -> dict:
    return {"id": r["id"], "text": r["text"], "product": r["product"], "product_name": r["product_name"],
            "checked": bool(r["checked"]), "qty": r["qty"], "created_at": r["created_at"], "updated_at": r["updated_at"]}


def items(conn, owner: str) -> list[dict]:
    rows = conn.execute("SELECT * FROM shopping_items WHERE owner = ? ORDER BY checked, id", (owner,)).fetchall()
    return [_row(r) for r in rows]


def version(conn, owner: str) -> str:
    """Changes when the list changes: the app polls this to stay in sync."""
    r = conn.execute("SELECT COUNT(*), MAX(updated_at), SUM(checked) FROM shopping_items WHERE owner = ?", (owner,)).fetchone()
    return f"{r[0]}:{r[1]}:{r[2]}"


def _add(conn, owner: str, texts: list[str], product: str | None = None, product_name: str | None = None,
         literal: bool = False) -> list[dict]:
    """Add one item per text (a pasted list adds many). Keep-style checkboxes are stripped;
    an item ticked there ("☑ קפה", "[x] קפה") comes in already checked. With a product, the text is
    that product's name: a number in it ("מגבונים 4*56") is its pack, not how many to buy.
    literal: the same for any text (a deleted line coming back)."""
    now = _now()
    product = product and (to_gtin14(product) or product)
    added, merged = [], set()
    for t in texts:
        ticked = bool(re.match(r"^\s*(?:[☑✓✔✅]|\[[xX]\])", t))
        t = re.sub(r"^\s*(?:[☐☑✓✔✅•\-*]|\[[ xX]?\])\s*", "", t).strip()
        n, t = (1, t) if product or literal else parse_qty(t)
        if not t:
            continue
        if not ticked:   # already on the list, not yet bought: one more of it, not a second line
            same = conn.execute(     # another product under the same words is another line
                "SELECT id FROM shopping_items WHERE owner = ? AND checked = 0 AND text = ?"
                " AND (? IS NULL OR product IS NULL OR product = ?) ORDER BY id LIMIT 1",
                (owner, t[:120], product, product)).fetchone()
            if same:
                conn.execute("UPDATE shopping_items SET qty = MIN(99, qty + ?), product = COALESCE(product, ?),"
                             " product_name = COALESCE(product_name, ?), updated_at = ? WHERE id = ?",
                             (n, product, product_name, now, same[0]))
                added.append(same[0])
                merged.add(same[0])
                continue
        prod, prod_name = product, product_name
        if prod is None:   # tied to a product before under the same words: keep it
            prev = conn.execute(
                "SELECT product, product_name FROM shopping_history WHERE owner = ? AND text = ? AND product IS NOT NULL",
                (owner, t[:120])).fetchone()
            if prev:
                prod, prod_name = prev[0], prev[1]
        rid = conn.execute(
            "INSERT INTO shopping_items (id, owner, text, product, product_name, checked, qty, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
            (_new_id(conn), owner, t[:120], prod, prod_name, int(ticked), n, now, now)).lastrowid
        conn.execute(
            """INSERT INTO shopping_history (owner, text, product, product_name, last_used) VALUES (?,?,?,?,?)
               ON CONFLICT(owner, text) DO UPDATE SET times = times + 1, last_used = excluded.last_used,
               product = COALESCE(excluded.product, product), product_name = COALESCE(excluded.product_name, product_name)""",
            (owner, t[:120], prod, prod_name, now))
        added.append(rid)
    rows = {r["id"]: r for r in conn.execute(
        f"SELECT * FROM shopping_items WHERE id IN ({','.join('?' * len(added))})", added)} if added else {}
    return [{**_row(rows[i]), "merged": i in merged} for i in dict.fromkeys(added) if i in rows]


def add(conn, owner: str, texts: list[str], product: str | None = None, product_name: str | None = None) -> list[dict]:
    with conn:
        return _add(conn, owner, texts, product, product_name)


def _update(conn, owner: str, item_id: int, **changes) -> dict:
    allowed = {k: v for k, v in changes.items() if k in ("text", "product", "product_name", "checked", "qty") and v is not None}
    if allowed.get("product"):
        allowed["product"] = to_gtin14(allowed["product"]) or allowed["product"]
    if "qty" in allowed:
        allowed["qty"] = max(1, min(99, int(allowed["qty"])))
    before = conn.execute("SELECT text FROM shopping_items WHERE id = ? AND owner = ?", (item_id, owner)).fetchone()
    if before is None:
        raise KeyError(item_id)
    if "text" in allowed:
        n, text = parse_qty(allowed["text"])
        allowed["text"] = text[:120]
        if not text:
            raise ValueError("empty text")
        if n > 1:
            allowed["qty"] = n
        if allowed["text"] != before[0] and not allowed.get("product"):
            allowed.update(product=None, product_name=None)     # it was the old words' product
    if changes.get("unlink"):
        allowed.update(product=None, product_name=None)
    if changes.get("unlink"):      # and don't tie the same words to it next time
        conn.execute("UPDATE shopping_history SET product = NULL, product_name = NULL WHERE owner = ? AND text = ?",
                     (owner, before[0]))
    if allowed:
        sets = ", ".join(f"{k} = ?" for k in allowed)
        conn.execute(f"UPDATE shopping_items SET {sets}, updated_at = ? WHERE id = ? AND owner = ?",
                     [int(v) if isinstance(v, bool) else v for v in allowed.values()] + [_now(), item_id, owner])
    if allowed.get("product"):
        row = conn.execute("SELECT text FROM shopping_items WHERE id = ?", (item_id,)).fetchone()
        if row:   # next time this text is typed, suggest the same product
            conn.execute("UPDATE shopping_history SET product = ?, product_name = ? WHERE owner = ? AND text = ?",
                         (allowed["product"], allowed.get("product_name"), owner, row[0]))
    return _row(conn.execute("SELECT * FROM shopping_items WHERE id = ? AND owner = ?", (item_id, owner)).fetchone())


def update(conn, owner: str, item_id: int, **changes) -> dict:
    with conn:
        return _update(conn, owner, item_id, **changes)


def delete(conn, owner: str, item_id: int | None = None, checked_only: bool = False) -> int:
    with conn:
        if item_id is not None:
            return conn.execute("DELETE FROM shopping_items WHERE id = ? AND owner = ?", (item_id, owner)).rowcount
        if checked_only:
            return conn.execute("DELETE FROM shopping_items WHERE owner = ? AND checked = 1", (owner,)).rowcount
    return 0


def sync(conn, owner: str, ops: list[dict]) -> dict:
    """Apply changes a phone made, in order, and answer with the list as it is now.

    Each op: {"op": unique id, "do": "add" | "set" | "delete" | "clear", ...}. "item" is a line's id, or
    the op id of the "add" that made it (the phone was offline and doesn't know the id yet). An op seen
    before is skipped. One that no longer makes sense (the line was deleted on the other phone) is
    dropped, so it can't hold up the rest. Database errors do propagate: the phone keeps its changes
    and sends them again.
    """
    ids: dict[str, int] = {}

    def line(ref) -> int:
        if isinstance(ref, int):
            return ref
        r = conn.execute("SELECT item FROM shopping_ops WHERE op = ?", (str(ref),)).fetchone()
        if r is None or r[0] is None:
            raise KeyError(ref)
        return r[0]

    def apply(o: dict) -> int | None:
        do = o.get("do")
        if do == "add":
            got = _add(conn, owner, [str(o["text"])], _str(o.get("product")), _str(o.get("product_name")),
                       literal=bool(o.get("literal")))
            return got[0]["id"] if got else None
        if do == "set":
            _update(conn, owner, line(o["item"]), text=_str(o.get("text")), product=_str(o.get("product")),
                    product_name=_str(o.get("product_name")), qty=o.get("qty"),
                    checked=None if o.get("checked") is None else bool(o["checked"]), unlink=bool(o.get("unlink")))
        elif do == "delete":
            conn.execute("DELETE FROM shopping_items WHERE id = ? AND owner = ?", (line(o["item"]), owner))
        elif do == "clear":       # only the lines that phone showed as bought, and only if they still are
            for ref in o["items"]:
                try:
                    conn.execute("DELETE FROM shopping_items WHERE id = ? AND owner = ? AND checked = 1", (line(ref), owner))
                except KeyError:
                    pass
        return None

    for o in ops:
        op = str(o.get("op") or "")[:80]
        if not op:
            continue
        seen = conn.execute("SELECT item FROM shopping_ops WHERE op = ?", (op,)).fetchone()
        if seen is None:
            try:
                with conn:
                    item = apply(o)
                    conn.execute("INSERT INTO shopping_ops (op, item, applied_at) VALUES (?,?,?)", (op, item, _now()))
            except (KeyError, ValueError, TypeError, OverflowError):
                item = None              # dropped for good: sending it again must not bring it back
                with conn:
                    conn.execute("INSERT INTO shopping_ops (op, item, applied_at) VALUES (?,NULL,?)", (op, _now()))
        else:
            item = seen[0]
        if item is not None:
            ids[op] = item
    with conn:
        conn.execute("DELETE FROM shopping_ops WHERE applied_at < ?",
                     ((datetime.now() - timedelta(days=90)).isoformat(sep=" "),))
    return {"items": items(conn, owner), "version": version(conn, owner), "ids": ids, "ask_receipt": ask_receipt(conn, owner)}


ASK_RECEIPT = (5, 3, 12)    # this many lines ticked within 3 hours, for 12 hours: they were just shopping


def ask_receipt(conn, owner: str, now: datetime | None = None) -> bool:
    """Time to ask for the receipt: a shop's worth of ticks, and no receipt from either phone since."""
    n, within, keep = ASK_RECEIPT
    now = now or datetime.now()
    ticks = [datetime.fromisoformat(r[0]) for r in conn.execute(
        "SELECT updated_at FROM shopping_items WHERE owner = ? AND checked = 1 AND updated_at >= ? ORDER BY updated_at DESC",
        (owner, (now - timedelta(hours=keep)).isoformat(sep=" "))).fetchall()]
    trip = [t for t in ticks if ticks[0] - t <= timedelta(hours=within)]
    if len(trip) < n:
        return False
    got = conn.execute("SELECT MAX(uploaded_at) FROM receipts WHERE device_id = ?", (owner,)).fetchone()[0]
    return got is None or datetime.fromisoformat(got) < trip[-1]


def _str(v) -> str | None:
    return None if v is None else str(v)


def suggest(conn, owner: str, q: str, usual_names: list[tuple[str, str | None]], limit: int = 8) -> list[dict]:
    """Autocomplete: what this household typed before, then products they bought. Never required."""
    q = q.strip()
    if not q:
        return []
    out, seen = [], set()
    rows = conn.execute(
        """SELECT text, product FROM shopping_history WHERE owner = ? AND text LIKE ?
           ORDER BY (text LIKE ?) DESC, times DESC, last_used DESC LIMIT ?""",
        (owner, f"%{q}%", f"{q}%", limit)).fetchall()
    for r in rows:
        if r["text"] not in seen:
            seen.add(r["text"])
            out.append({"text": r["text"], "product": r["product"], "source": "list"})
    for name, product in usual_names:
        if len(out) >= limit:
            break
        if name and q in name and name not in seen:
            seen.add(name)
            out.append({"text": name, "product": product, "source": "bought"})
    return out


# --- where to buy ----------------------------------------------------------------------

_NIQQUD = re.compile(r"[\u0591-\u05BD\u05BF\u05C1-\u05C7]")
_CURLY = str.maketrans({"\u2019": "'", "\u2018": "'", "\u02bc": "'", "\u05f3": "'", "\u00b4": "'", "`": "'",
                        "\u201c": '"', "\u201d": '"', "\u201e": '"', "\u05f4": '"', "\u05be": " ", "\u2013": " ", "\u2014": " "})
_LATIN = {"coca": "קוקה", "coke": "קולה", "cola": "קולה", "zero": "זירו", "nutella": "נוטלה", "pampers": "פמפרס",
          "huggies": "האגיס", "oreo": "אוראו", "kinder": "קינדר", "nescafe": "נסקפה", "bamba": "במבה", "bissli": "ביסלי",
          "milka": "מילקה", "heinz": "היינץ", "sprite": "ספרייט", "fanta": "פאנטה", "pringles": "פרינגלס"}


def _tidy(text: str) -> str:
    """What someone typed, as the chains would write it: straight quotes, no niqqud, punctuation or
    remarks in brackets, "3 %" as "3%", the first of "חלב/שמנת"."""
    t = _NIQQUD.sub("", text.translate(_CURLY))
    t = re.sub(r"\([^)]*\)", " ", t) if re.sub(r"\([^)]*\)", " ", t).strip() else t
    t = re.sub(r"(\d)\s+%", r"\1%", t)
    t = re.split(r"(?<=[^\s\d])\s*/\s*(?=[^\W\d])", t)[0]
    t = re.sub(r"[^\w\s\"'.,%\-]", " ", t)
    return " ".join(_LATIN.get(w.lower(), w) for w in t.split())


def _words(text: str) -> list[str]:
    found = [w for w in _tokens(_tidy(text)) if len(w) >= 2 and not w.isdigit()]
    found = [w for w in found if w not in _MEASURE_WORDS] or found
    # the first word is what the thing is: "3% חלב" is "חלב 3%"
    return [w for w in found if not w[0].isdigit()] + [w for w in found if w[0].isdigit()]


# "קילו עגבניות", "חבילת קפה": how much, not what
_MEASURE_WORDS = {"קילו", "קג", "חצי", "רבע", "ליטר", "גרם", "חבילה", "חבילת", "חבילות", "שקית", "בקבוק", "בקבוקי", "ארגז", "יח"}


_SUFFIXES = {"", "ים", "ות"}   # plural endings: "ביצה"/"ביצים" no, but "עגבני" ~ "עגבניות"; not "חלב" ~ "חלבה"


def _word_in(word: str, token: str) -> bool:
    """Whole words only: "חלב" is in "חלב 3%", not in "סחלב"; "סוכר" is not in "סוכריות"."""
    return (token.startswith(word) and token[len(word):] in _SUFFIXES
            or word.startswith(token) and len(token) >= 3 and word[len(token):] in _SUFFIXES
            # the user's construct plural: "תפוחי אדמה" ~ "תפוח אדמה"
            or len(token) >= 3 and word == token + "י"
            # singular / plural of the same noun ("עגבניות" ~ "עגבניה"), both inflected: not "סוכר" ~ "סוכריות"
            or len(word) >= 4 and word[:3] == token[:3] and _stem(word) == _stem(token) != word and _stem(token) != token)


_ABBREV = re.compile(r'תפו["\'״]?א(?![א-ת])')    # תפו"א / תפוא: potatoes
_POTATO = re.compile(r"תפוח(?:י|ים)?[\s\-]+אדמה")
_INNER_QUOTE = re.compile(r"(?<=[א-ת])[\"'`׳״´](?=[א-ת])")     # ג'ל, צ'יפס, ק"ג: one word, however it is quoted
_LONE_TSADI = re.compile(r"(?<![א-ת])צ (?=[א-ת]{2})")          # some chains write "צ יפס"


# Different words for one thing
_SAME = [(re.compile(r"(?:סבון|נוזל)(?:\s+נוזלי)?\s+ל?(?:(?:שטיפת|ניקוי|הדחת)\s+)?כלים"), "נוזל כלים"),
         (re.compile(r"קפה\s+שחור"), "קפה טורקי")]


@functools.lru_cache(maxsize=200_000)
def _tokens(name: str, same: bool = True) -> tuple[str, ...]:
    """The words of a name. Potatoes are one word, so that apples ("תפוחים") aren't potatoes.
    same=False: without unifying synonyms (search looks for the words as they are typed)."""
    for pattern, to in _SAME if same else ():
        name = pattern.sub(to, name)
    name = _POTATO.sub("תפוחאדמה", _ABBREV.sub("תפוח אדמה", name))
    return tuple(_WORD.findall(_INNER_QUOTE.sub("", _LONE_TSADI.sub("צ", name))))


@functools.lru_cache(maxsize=200_000)
def plain_tokens(name: str) -> tuple[str, ...]:
    """The words as written, for names that are shown (search groups)."""
    return tuple(_WORD.findall(_ABBREV.sub("תפוח אדמה", name)))


def _matches(name: str | None, words: list[str]) -> int:
    """0: no; 2: the name starts with the first word (it is that thing); 1: all words appear as words,
    the first one within the first two ("תנובה חלב": a brand, then the thing)."""
    if not name or not words:
        return 0
    tokens = _tokens(name)
    if not all(any(_word_in(w, t) for t in tokens) for w in words):
        return 0
    if tokens and _word_in(words[0], tokens[0]):
        return 2
    return 1 if any(_word_in(words[0], t) for t in tokens[1:2]) else 0


def _cache(market: Market, name: str) -> dict:
    """Memo kept on the Market itself: it is rebuilt when prices load, and the memo goes with it."""
    caches = market.__dict__.setdefault("_shopping_cache", {})
    c = caches.setdefault(name, {})
    if len(c) > 5000:
        c.clear()
    return c


def _kind_of(market: Market, words: list[str]) -> str | None:
    """The category of what the words name, from products that start with them at any store
    ("חלב" -> dairy). Used to keep "שוקולד חלב" (snacks) from standing in for milk."""
    cache = _cache(market, "kind")
    ck = tuple(words)
    if ck not in cache:
        counts: dict[str, int] = {}
        for key in market.listings:
            for l in _starting(market, key, words):
                if _matches(l.name, words) == 2:
                    k = category(l.name, l.is_weighted)
                    if k != "other":
                        # loose produce named just that ("מלפפון") is what the word means, however many
                        # variants there are (pickled cucumbers in jars)
                        plain = len([t for t in _tokens(l.name) if not t.isdigit()]) <= len(words) + 1
                        counts[k] = counts.get(k, 0) + (1000 if plain and l.is_weighted else 1)
        cache[ck] = max(counts, key=counts.get) if counts else None
    return cache[ck]


def _strong_gtins(market: Market, words: list[str]) -> set[str]:
    cache = _cache(market, "strong")
    ck = tuple(words)
    if ck not in cache:
        cache[ck] = {l.gtin for key in market.listings for l in _starting(market, key, words)
                     if l.gtin and _matches(l.name, words) == 2}
    return cache[ck]


def _candidates(market: Market, key: StoreKey, words: list[str]) -> list[Listing]:
    cache = _cache(market, "cands")
    ck = (key, tuple(words))
    if ck not in cache:
        found = {k: _find_candidates(market, k, words) for k in market.stores}
        plain = {k: [l for l in ls if not _other_form(l.name, words)] for k, ls in found.items()}
        # "קפה" isn't an iced coffee drink: another form of the thing stands in only when no store has the thing
        for k, ls in (plain if any(plain.values()) else found).items():
            cache[(k, tuple(words))] = ls
    return cache.get(ck, [])


# Words that make it another form of the thing, which whoever wants it would have written.
_OTHER_FORM = {"קלוי", "קלויה", "מעושן", "מעושנת", "שימורי", "שימורים", "שימור", "במלח", "בחומץ", "כבוש", "כבושים", "חמוץ", "חמוצים",
               "תופח", "טחונה", "קצוצה", "קצוץ", "מיובש", "מיובשת", "מיובשים", "בריאבוע", "קפוא", "קפואה", "קפואים", "קפואות", "דיאט",
               "זירו", "נטול", "נטולת", "מטוגן", "מטוגנים", "חתוכים", "חתוכות"}
_COLD_DRINK = {"משקה", "קר", "קרה", "אפר", "ספרינג", "פיוז", "פיוזטי", "נסטי"}     # of drinks only: "אקסטרה קר" is a formula


def _other_form(name: str | None, words: list[str]) -> bool:
    forms = [t for t in _tokens(name or "") if t in _OTHER_FORM or t in _COLD_DRINK and category(name) == "drinks"]
    return any(not any(_word_in(w, t) for w in words) for t in forms)


def _found_anywhere(market: Market, words: list[str]) -> int:
    return sum(bool(_candidates(market, k, words)) for k in market.stores)


def _skeleton(word: str) -> str:
    """Without the letters people add and drop: "ניר" / "נייר", "בסמטי" / "בסמאטי"."""
    return re.sub("[אוי]", "", word[1:-1]).join((word[0], word[-1]))


def _one_typo(a: str, b: str) -> bool:
    """One letter added, dropped, changed, or two neighbours swapped."""
    if abs(len(a) - len(b)) > 1 or a == b:
        return False
    i = next((i for i, (x, y) in enumerate(zip(a, b)) if x != y), min(len(a), len(b)))
    if len(a) == len(b):
        return a[i + 1:] == b[i + 1:] or a[i + 2:] == b[i + 2:] and a[i:i + 2] == b[i:i + 2][::-1]
    return a[i + 1:] == b[i:] if len(a) > len(b) else a[i:] == b[i + 1:]


def _look_for(market: Market, text: str) -> list[str]:
    """The words to match. When no store has anything by them as typed: the same words in another
    order ("אחיד לחם"), then with one misspelled word put right by the words the chains use."""
    words = _words(text)
    if not words:
        return words
    cache = _cache(market, "look_for")
    ck = tuple(words)
    if ck not in cache:
        cache[ck] = _find_words(market, words)
    return cache[ck]


def _find_words(market: Market, words: list[str]) -> list[str]:
    if _found_anywhere(market, words):
        return words
    orders = [[w] + [x for x in words if x is not w] for w in words[1:] if not w[0].isdigit()]
    for o in orders:
        # the words together at the start: "חלב שקדים" isn't "שקדים בציפוי שוקולד חלב"
        close = [all(any(_word_in(w, t) for t in _tokens(l.name)[:len(o) + 1]) for w in o)
                 for k in market.stores for l in _candidates(market, k, o)]
        if close and sum(close) * 2 >= len(close):
            return o
    vocab = market.__dict__.get("_vocabulary")
    if vocab is None:
        vocab = {}
        for listings in market.listings.values():
            for l in listings.values():
                for t in set(_tokens(l.name or "")):
                    if len(t) >= 3 and not re.search(r"\d", t):
                        vocab[t] = vocab.get(t, 0) + 1
        vocab = market.__dict__["_vocabulary"] = {t: n for t, n in vocab.items() if n >= 3}
    options = []
    for i, w in enumerate(words):
        if len(w) < 3 or w[0].isdigit():
            continue
        near = [t for t in vocab if t != w and (_skeleton(t) == _skeleton(w) and abs(len(t) - len(w)) <= 2 and len(_skeleton(w)) >= (2 if len(words) > 1 else 3)
                                                or len(w) >= 5 and t[0] == w[0] and _one_typo(w, t))]
        for t in sorted(near, key=lambda t: -vocab[t])[:4]:
            fixed = words[:i] + [t] + words[i + 1:]
            options.append((_found_anywhere(market, fixed), vocab[t], fixed))
    best = max(options, default=None)
    return best[2] if best and best[0] else words


def _starting(market: Market, key: StoreKey, words: list[str]) -> list[Listing]:
    """A store's listings with a word that starts like the first word: all that can match it."""
    index = _cache(market, "starts")
    if key not in index:
        by: dict[str, dict[str, Listing]] = {}
        for code, l in market.listings.get(key, {}).items():
            for t in _tokens(l.name or ""):
                by.setdefault(t[:2], {})[code] = l
        index[key] = {k: list(v.values()) for k, v in by.items()}
    return index[key].get(words[0][:2], []) if words else []


def _find_candidates(market: Market, key: StoreKey, words: list[str]) -> list[Listing]:
    found = [(m, l) for l in _starting(market, key, words)
             if not market.is_suspect(l) and (m := _matches(l.name, words))]
    if not found:
        return []
    # Clear matches ("טונה ..."), and brand-first ones ("סטארקיסט טונה ...") only when another chain
    # names that very product with our word first: "נודלס ביצים" stays out of "ביצים".
    strong = _strong_gtins(market, words)
    out = [l for m, l in found if m == 2 or (l.gtin and l.gtin in strong)]
    # Keep to the kind of thing the words name at the stores overall: "חלב" at a drugstore is a face lotion.
    kind = _kind_of(market, words)
    if kind is not None:
        out = [l for l in out if category(l.name, l.is_weighted) == kind]
    return out


_COUNT = re.compile(r"(\d+)\s*(?:יח|יחידות|יחי|ביצים|חיתולים)")


def _size(market: Market, l: Listing) -> tuple[float, str] | None:
    """Pack size in grams / ml / units, with its measure: comparable across "1 ליטר" and "250 מ"ל"."""
    size, unit = market.size_of(l)
    if (not size or size == 1) and not l.is_weighted and (m := _COUNT.search(l.name or "")) and int(m.group(1)) > 1:
        return float(m.group(1)), "יחידה"     # chains record an 18-egg carton as "1 unit"
    u = per_unit(l.effective, size, unit, l.is_weighted)
    if not u or not u[0]:
        return None
    return (l.effective / u[0] * (100 if u[1].startswith("100") else 1)), u[1]


_NAMED_SIZE = re.compile(r"(\d+(?:\.\d+)?)\s*(ק[\"'״]?ג|קילו|גרם|גר|ג|ליטר|ל|מ[\"'״]?ל)(?![\u0590-\u05FF])")


def _sure_size(market: Market, l: Listing) -> tuple[float, str] | None:
    """The pack size, from the name when the chains record none or "1 unit" ("צ'יפס 1.5 ק\"ג")."""
    z = _size(market, l)
    if z and z[1] != "יחידה":
        return z
    if m := _NAMED_SIZE.search(l.name or ""):
        q, unit = float(m.group(1)), re.sub(r"[\"'״]", "", m.group(2))
        big = unit in ("קג", "קילו", "ליטר", "ל")
        return q * (1000 if big else 1), "100 גרם" if unit in ("קג", "קילו", "גרם", "גר", "ג") else '100 מ"ל'
    return z


def _measure(market: Market, l: Listing) -> str | None:
    s = _size(market, l)
    return s[1] if s else None


def _reference(market: Market, words: list[str]) -> tuple[float | None, str | None]:
    """The usual pack size for these words across all the stores ("סוכר": 1 kg, not a 10 g vanilla
    sachet), and the measure most of them are sold by when it's a clear majority ("חלב": liters,
    which leaves out condensed milk by the gram)."""
    sized = [z for key in market.stores for l in _candidates(market, key, words) if (z := _size(market, l))]
    counts: dict[str, int] = {}
    for _, m in sized:
        counts[m] = counts.get(m, 0) + 1
    top = max(counts, key=counts.get) if counts else None
    sizes = [q for q, m in sized if m == top]
    main = top if top and counts[top] >= 0.6 * len(sized) else None
    return (statistics.median(sizes) if sizes else None), main


# Taking more than the list says to get a multi-buy price ("3 for 10" when 2 are on the list): people do
# it for a saving they notice, not for a shekel, and not for a pile of units they didn't want.
ROUND_UP_MIN = 3.0          # saves at least this much against buying those units without the offer
ROUND_UP_PCT = 0.20         # and at least this part of it
ROUND_UP_TIMES = 2          # and is at most this many times the amount on the list


def _at_offer(o, times: int, n: int) -> float:
    """`times` rounds of a multi-buy offer of `n` units. Offers keep a rounded unit price (3 for 10 ->
    3.33), so a sum an agora or two off a round amount is that amount."""
    one = o.unit_price * n
    return times * (round(one, 1) if abs(one - round(one, 1)) <= 0.005 * n + 1e-9 else one)


def _worth_more(qty: int, planned: float, buy: int, pay: float) -> bool:
    """Is taking `buy` units for `pay` worth it, when the planned `qty` cost `planned`?"""
    if pay <= planned + 0.005:      # costs no more than the planned amount: nothing to weigh
        return True
    without = planned * buy / qty
    return buy <= ROUND_UP_TIMES * qty and without - pay >= max(ROUND_UP_MIN, ROUND_UP_PCT * without)


def pay_for(l: Listing, qty: int, more: bool = True, spend: float = 0.0) -> dict:
    """What `qty` units really cost here. A multi-buy price counts only for units bought at it, up to the
    offer's limit, and an offer with a minimum purchase only when `spend` (the rest of the basket) reaches
    it. When an offer needs a few more units and that's worth it, those are bought too.
    price: for the `qty` units alone (what stores are compared by); buy / pay: units taken and the amount
    at the till; offer: the one counted; tip: a better offer that wasn't. more=False: exactly `qty`."""
    general = [o for o in l.offers if not o.members_only]
    open_ = [o for o in general if (o.min_basket or 0) <= spend]
    room = lambda o: o.max_units or math.inf
    single = min((o for o in open_ if o.buy_qty <= 1 and room(o) >= qty), key=lambda o: o.unit_price, default=None)
    one = single.unit_price if single else l.regular
    best = {"price": one * qty, "buy": qty, "pay": one * qty, "offer": single}
    rounds = [(o, math.ceil(o.buy_qty)) for o in open_ if o is not single and o.unit_price < one]
    for o, n in rounds:
        times = int(min(qty, room(o)) // n)
        cost = _at_offer(o, times, n) + (qty - times * n) * one
        if times and cost < best["price"] - 0.005:
            best = {"price": cost, "buy": qty, "pay": cost, "offer": o}
    exact = best["pay"]
    for o, n in rounds:
        buy = math.ceil(qty / n) * n
        pay = _at_offer(o, buy // n, n)
        # units far beyond the plan are no saving, even for nothing: then it costs what is paid
        price = pay * qty / buy if buy <= ROUND_UP_TIMES * qty else pay
        if more and qty < buy <= room(o) and _worth_more(qty, exact, buy, pay) and price < best["price"] - 0.005:
            best = {"price": price, "buy": buy, "pay": pay, "offer": o}
    tip = min((o for o in general if o is not best["offer"] and o.unit_price * qty < best["price"] - 0.005),
              key=lambda o: o.unit_price, default=None)
    return {**best, "price": round(best["price"], 2), "pay": round(best["pay"], 2), "tip": tip}


# "מלפפון ×4" is four cucumbers, not four kilos. No price file says what one weighs: the vegetables are the
# FDA's typical weights (tomato, pepper, onion, potato 148 g, carrot 78 g), the rest are estimates, and
# the app shows the result as one. Anything not here (grapes, watermelon, herbs) stays by the kilo.
_PIECE_KG = [(re.compile(p), kg) for p, kg in (
    (r"שרי|תמר|מיובש|בצל ירוק|שאלוט|בייבי|מיני", None),
    (r"^מלפפון", 0.10), (r"^גזר", 0.08), (r"^תפוז", 0.25), (r"^(?:עגבני|פלפל|בצל|תפו|אגס|אפרסק|נקטרינ|אפרסמון|סלק|קישו)", 0.15),
    (r"^(?:בטטה|אבוקדו|אשכולית)", 0.25), (r"^(?:לימון|קלמנטינ|מנדרינ|קיווי|שזיף)", 0.09),
    (r"^(?:בננ)", 0.15), (r"^(?:חציל|מנגו)", 0.35))]
_IN_KILOS = re.compile(r"קילו|ק[\"'״׳]?ג(?![א-ת])")


def _pieces_kg(l: Listing, text: str, qty: int) -> float | None:
    """About how many kilos `qty` pieces of this loose vegetable are; None when it isn't bought by the piece."""
    if qty < 2 or not l.is_weighted or l.gtin and _kilo_pack(l.name) or _IN_KILOS.search(text) or category(l.name, True) != "produce":
        return None
    name = (l.name or "").strip()
    return next((round(kg * qty, 2) if kg else None for p, kg in _PIECE_KG if p.search(name)), None)


def _priced(market: Market, l: Listing, qty: int, match: str, more: bool = True, spend: float = 0.0, kilos=None) -> dict:
    if kg := kilos and kilos(l):
        whole = max(1, int(kg))         # an offer for 2 kg counts once two are bought
        per_kg = pay_for(l, whole, False, spend)
        one = per_kg["price"] / whole
        return {**_priced(market, l, whole, match, False, spend), "price": round(one * kg, 2), "pay": round(one * kg, 2),
                "unit_price": round(one, 2), "qty": qty, "buy": qty, "tip": None, "kg": kg}
    b = pay_for(l, qty, more, spend)
    unit, tip = b["price"] / qty, b["tip"]
    size, measure = market.size_of(l)
    u = per_unit(unit, size, measure, l.is_weighted)
    return {"name": l.name, "price": b["price"], "unit_price": round(unit, 2), "qty": qty,
            "buy": b["buy"], "pay": b["pay"], "gtin": l.gtin, "match": match, "is_weighted": l.is_weighted,
            "offer": b["offer"].description if b["offer"] else None,
            # an offer that needs more units than it's worth taking, or a bigger purchase: shown, not counted
            "tip": {"unit_price": tip.unit_price, "buy": math.ceil(tip.buy_qty),
                    "condition": next((c for c in tip.conditions if (tip.min_basket or 0) > spend), None)} if tip else None,
            "_per_unit": (u[0], u[1]) if u else None, "_size": _size(market, l),
            # the same without taking more than planned
            "_plain": _priced(market, l, qty, match, False, spend) if b["buy"] > qty else None}


def _settle(found: dict[StoreKey, dict]) -> dict[StoreKey, dict]:
    """Buying more than planned must beat the cheapest way to buy just what was planned at any of the
    stores, not only that store's own shelf price ("3 for 19.90" where one is also 19.90)."""
    base = min((_as_planned(p)["price"] for p in found.values()), default=None)
    out = {}
    for k, p in found.items():
        plain = p.get("_plain")
        if plain and not _worth_more(p["qty"], base, p["buy"], p["pay"]):
            p = {**plain, "tip": plain["tip"] or {"unit_price": round(p["pay"] / p["buy"], 2), "buy": p["buy"], "condition": None}
                 if plain["gtin"] == p["gtin"] and plain["name"] == p["name"] else plain["tip"]}
        out[k] = p
    return out


def _as_planned(p: dict) -> dict:
    return p.get("_plain") or p


def _public(p: dict) -> dict:
    return {f: v for f, v in p.items() if not f.startswith("_")}


def _pick(market: Market, cands: list[Listing], ref_size: float | None, measure: str | None = None,
          qty: int = 1, more: bool = True, spend: float = 0.0) -> Listing | None:
    """The cheapest per 100g / liter / unit, among packs of a usual size (not a 5 kg sack for "rice").
    Sold by weight wins when there is such a product ("עגבניות": loose, per kg, not a cherry-tomato
    pack); otherwise mainstream products (sold by 2+ chains) over niche ones."""
    loose = [l for l in cands if l.is_weighted and len([t for t in _tokens(l.name or "") if not t.isdigit()]) <= 3]
    if loose and any(l.is_weighted and not l.gtin for l in loose):
        # loose produce named just that ("מלפפון", per kg), whatever the jars around it weigh
        cands, measure, ref_size = loose, None, None
    else:
        if measure:
            cands = [l for l in cands if _measure(market, l) in (measure, None)] or cands
        if any(l.is_weighted for l in cands):
            # loose, or a kilo pack ("תמר מג'הול 1 ק\"ג" next to loose dates)
            cands = [l for l in cands if l.is_weighted or _kilo_pack(l.name)]
        else:
            common = [l for l in cands if l.gtin and len({o.chain for o in market.by_gtin.get(l.gtin, [])}) >= 2]
            cands = common or cands
    sized = []
    for l in cands:
        z = _size(market, l)
        u = per_unit(pay_for(l, qty, more, spend)["price"] / qty, *market.size_of(l), l.is_weighted)
        sized.append((l, z[0] if z and (measure is None or z[1] == measure) else None, u[0] if u else None))
    sizes = [q for _, q, _ in sized if q]
    ref = ref_size or (statistics.median(sizes) if sizes else None)
    ok = [t for t in sized if ref is None or t[1] is None or 0.5 * ref <= t[1] <= 2 * ref] or sized
    priced = [t for t in ok if t[2] is not None]
    if priced:
        return min(priced, key=lambda t: t[2])[0]
    return min(ok, key=lambda t: pay_for(t[0], qty, more, spend)["price"])[0] if ok else None


# Words that don't change what the product is: packaging, marketing, kashrut, units.
_NEUTRAL = {
    "שקית", "בשקית", "צנצנת", "בצנצנת", "קופסה", "קופסא", "בקופסה", "קרטון", "בקרטון", "בקבוק", "פחית", "מארז",
    "רשת", "ברשת", "ארוז", "ארוזה", "תפזורת", "בתפזורת", "שקיל", "במשקל", "חדש", "חדשה", "קלאסי", "קלאסית",
    "מובחר", "מובחרת", "מובחרים", "פרימיום", "איכות", "משובח", "טבעי", "טבעית", "ישראל", "ישראלי", "טרי", "טרייה",
    "חצוי", "חצויה", "שלם", "שלמה", "מהדרין", "כשר", "בד\"ץ", "בדץ", "בד\"צ", "בדצ", "חלק", "פיקוח", "ענק", "ענקית", "גדול", "גדולה", "קטן", "קטנה", "יח", "יחידות",
    "יחידה", "גרם", "גר", "ג", "קג", "ק\"ג", "קילו", "ליטר", "ל", "מל", "מ\"ל", "מיליליטר", "אינטרנט", "מבצע",
    "שומן", "רמי", "לוי", "שופרסל", "ויקטורי", "יוחננוף", "אושר", "עד", "ברקת", "חביב", "השוק", "מחסני", "פארם",
}
_COMPANY = {"בע", "בעמ", "מ", "תעשיות", "מזון", "שיווק", "ושיווק", "ייצור", "יבוא", "חברה", "החברה", "מפעלי",
            "השקעות", "גרופ", "ישראל", "לא", "ידוע", "כללי", "general"}
_FINALS = str.maketrans("ךםןףץ", "כמנפצ")


@functools.lru_cache(maxsize=100_000)
def _stem(token: str) -> str:
    """Plural/singular and final letters aside: 'עגבניות', 'עגבניה', 'עגבנייה' -> 'עגבנ'."""
    for e in ("ייה", "יות", "יה", "ות", "ים", "ה"):     # before the final letters: "ים" ends in one
        if token.endswith(e) and len(token) - len(e) >= 3:
            return token[: -len(e)].translate(_FINALS)
    return token.translate(_FINALS)


BRAND_MIN_LISTINGS = 10   # a manufacturer word seen this often is a brand ("סוגת"), not a kind ("גולדן": 6)


def _maker_words(manufacturer: str | None) -> set[str]:
    return {w for w in _tokens(manufacturer or "") if len(w) >= 3 and w.lower() not in _COMPANY}


def _brands(market: Market) -> set[str]:
    """Common manufacturer words ("סוגת", "תנובה", "ויליגר"): a brand doesn't make it another product."""
    cache = market.__dict__.get("_brand_words")
    if cache is None:
        counts: dict[str, int] = {}
        for listings in market.listings.values():
            for l in listings.values():
                for w in _maker_words(l.manufacturer):
                    counts[w] = counts.get(w, 0) + 1
        cache = {w for w, n in counts.items() if n >= BRAND_MIN_LISTINGS}
        market.__dict__["_brand_words"] = cache
    return cache


QUALIFIER_WORDS = 2   # kind words follow the thing's name ("סוכר דמררה", "טונה בשמן קנולה"), before the size


_GRADES = {"מידה", "שלב", "גודל", "מס"}
_UNITS = {"ג", "גר", "גרם", "קג", "ק", "קילו", "ל", "ליטר", "מל", "מ", "יח", "יחידות", "מ\"ל", "ק\"ג", "ס\"מ", "סמ", "מטר"}


def family_key(market: Market, name: str | None, gtin: str | None = None) -> tuple[str, ...]:
    """What the product is, without what usually doesn't matter to the buyer: brand and maker,
    kashrut, origin, packaging and pack size. "קוטג' מהדרין 9% 250 גרם" and "קוטג' תנובה 9% שומן 250ג"
    -> (קוטג, 9%). Grades and sizes that change the product stay: "מידה5", egg L/M, fat %."""
    if not name:
        return ()
    brands = _brands(market)
    makers = set().union(*(_maker_words(o.manufacturer) for o in market.by_gtin.get(gtin, []))) if gtin else set()
    out = []
    for raw in _tokens(name):
        t = raw.strip("`*+")
        if not t:
            continue
        if re.search(r"\d", t):
            glued = re.match(r"^([^\d]{2,}?)([\d.]+%?)([^\d]*)$", t)   # "מלוח300ג", "חמוצה27%", "מידה5"
            if t.endswith("%"):
                if glued:
                    out.append(_stem(glued.group(1)))
                out.append(glued.group(2) if glued else t)      # fat / alcohol: part of what it is
            elif glued and glued.group(1) in _GRADES:
                out.append(t)                                   # "מידה5": a grade, not a pack size
            elif glued and (glued.group(3) in _UNITS or not glued.group(3)):
                if glued.group(1) not in _UNITS:
                    out.append(_stem(glued.group(1)))           # the word, without its glued pack size
            continue
        if t in _UNITS or t in _NEUTRAL or t in _COMPANY or t in brands or t in makers or len(t) < 2:
            continue
        out.append(_stem(t))
    sclass = _size_class(name)
    return tuple(out) + ((f"[{sclass}]",) if sclass else ())


def family_index(market: Market, key: StoreKey) -> dict[tuple[str, ...], list[Listing]]:
    """A store's listings by family key (built once per Market and store)."""
    cache = _cache(market, "family_index")
    if key not in cache:
        idx: dict[tuple[str, ...], list[Listing]] = {}
        for l in market.listings.get(key, {}).values():
            if not market.is_suspect(l) and (k := family_key(market, l.name, l.gtin)):
                idx.setdefault(k, []).append(l)
        cache[key] = idx
    return cache[key]


def same_family(market: Market, a: Listing, b: Listing) -> bool:
    """The same product for the buyer: same family key and a comparable pack (or both by weight)."""
    if a.is_weighted != b.is_weighted:
        return False
    if family_key(market, a.name, a.gtin) != family_key(market, b.name, b.gtin):
        return False
    za, zb = _size(market, a), _size(market, b)
    if not za or not zb:
        return za == zb
    return za[1] == zb[1] and SAME_SIZE[0] <= za[0] / zb[0] <= SAME_SIZE[1]


def _qualifiers(market: Market, name: str | None, words: list[str], makers: set[str] = frozenset()) -> frozenset[str]:
    """The words right after the thing's name that make it a particular kind of it:
    "סוכר דמררה שקית 1קג" for "סוכר" -> {דמררה}; "סוכר סוגת 1 ק\"ג" -> {} (brand, then size).
    Whatever follows the size is brand or packaging ("גבינה צהובה 22% נעם"). `makers`: this
    product's manufacturer words ("קוואקר")."""
    if not name:
        return frozenset()
    tokens = _tokens(name)
    hits = [j for j, t in enumerate(tokens) if any(_word_in(w, t) for w in words)]
    if not hits:
        return frozenset()
    brands = _brands(market)
    out = set()
    for raw in tokens[max(hits) + 1:]:
        t = re.sub(r"\d+", "", raw)     # "בשמן4" is "בשמן", then the size starts
        if len(t) >= 2 and not (t in _NEUTRAL or t in brands or t in makers
                                or any(n.startswith(t) for n in _NEUTRAL if len(t) >= 3)):
            out.add(_stem(t))
        if t != raw or raw.isdigit() or len(out) >= QUALIFIER_WORDS:
            break
    return frozenset(out)


def _kind_of_listing(market: Market, l: Listing, words: list[str]) -> frozenset[str]:
    cache = _cache(market, "listing_kind")
    ck = (l.chain, l.store_id, l.item_code, tuple(words))
    if ck not in cache:
        cache[ck] = _find_kind_of_listing(market, l, words)
    return cache[ck]


def _find_kind_of_listing(market: Market, l: Listing, words: list[str]) -> frozenset[str]:
    """A product's qualifiers, its brand known from its manufacturer at any chain ("קוואקר")."""
    group = (market.by_gtin.get(l.gtin, []) if l.gtin else []) or [l]
    makers = set().union(*(_maker_words(o.manufacturer) for o in group))
    return _qualifiers(market, l.name, words, makers)


def _same_kind(market: Market, item: dict, words: list[str], found: dict[StoreKey, dict], repick) -> dict[StoreKey, dict]:
    """Don't compare different products: a "similar" pick may not add a defining word the reference
    lacks (white sugar vs. demerara). The reference is what the user chose or bought, else the plainest
    of the stores' picks. A store whose pick fails gets its closest compatible product, or none."""
    sims = {k: p for k, p in found.items() if p["match"] == "similar"}
    if not sims or not words:
        return found
    def kind(p: dict, any_name: bool = False) -> frozenset[str]:
        group = market.by_gtin.get(p["gtin"], []) if p.get("gtin") else []
        if any_name and group:      # one chain's "סוכר סוגת" is another's "סוכר לבן סוגת": white sugar
            return frozenset().union(*(_kind_of_listing(market, l, words) for l in group))
        lst = next(iter(group), None)
        return _kind_of_listing(market, lst, words) if lst else _qualifiers(market, p["name"], words)

    sure = [p for p in found.values() if p["match"] != "similar"]
    if sure:
        ref = kind(sure[0], any_name=True)
    else:
        # the kind most stores have, the plainest on a tie (white sugar over demerara), then the cheapest
        kinds = [(kind(p), p["price"]) for p in sims.values()]
        ref = min(kinds, key=lambda kp: (-sum(1 for q, _ in kinds if q == kp[0]), len(kp[0]), kp[1]))[0]
    # Apples, pears, grapes: every store names its varieties, and any of them is "תפוחים"
    loose = [p for p in sims.values() if p["is_weighted"] and category(p["name"], True) == "produce"]
    varieties = not sure and len(loose) >= 3 and sum(kind(p) <= ref for p in loose) * 2 < len(loose)
    out = dict(found)
    for k, p in sims.items():
        if kind(p) <= ref:
            continue
        again = repick(k, lambda l: _kind_of_listing(market, l, words) <= ref)
        if again:
            out[k] = again
        elif not (varieties and p in loose):
            out.pop(k)
    if sure:
        return _same_pack(market, words, ref, out, sure, repick)
    return _same_size(market, words, ref, out, repick)


# A store missing items must save at least this much to beat one that has more of the list.
WORTH_ANOTHER_STOP = 5.0
WORTH_ANOTHER_STOP_PCT = 0.05
SAME_SIZE = (0.75, 1.34)  # a "similar" pack this far from the others' usual size is another deal (18 vs 12 eggs)


SAME_PACK = (0.9, 1.12)    # standing in for a product they chose or bought: the same pack, give or take


def _same_pack(market: Market, words: list[str], ref, found: dict[StoreKey, dict], sure: list[dict], repick) -> dict[StoreKey, dict]:
    """In place of the product they chose or bought, where a store doesn't sell it: only a pack of the
    same size. A size nobody states can't be trusted (1 kg of chips isn't a cheaper 1.5 kg)."""
    own = [l for p in sure if p.get("gtin") for l in market.by_gtin.get(p["gtin"], [])]
    if any(p["is_weighted"] for p in sure) or any(category(p["name"], False) == "produce" for p in sure):
        return found        # by the kilo, or a bunch of greens: compared as they are sold
    usual = next((z for l in own if (z := _sure_size(market, l))), None)

    def fits(l: Listing) -> bool:
        z = _sure_size(market, l)
        return bool(usual and z and z[1] == usual[1] and SAME_PACK[0] <= z[0] / usual[0] <= SAME_PACK[1])

    out = dict(found)
    for k, p in found.items():
        if p["match"] != "similar":
            continue
        l = next((l for l in market.listings[k].values() if l.name == p["name"] and l.gtin == p.get("gtin")), None)
        if l and fits(l):
            continue
        again = repick(k, lambda l: _kind_of_listing(market, l, words) <= ref and fits(l)) if usual else None
        if again:
            out[k] = again
        else:
            out.pop(k)
    return out


def _same_size(market: Market, words: list[str], ref, found: dict[StoreKey, dict], repick) -> dict[StoreKey, dict]:
    sized = [p["_size"] for p in found.values() if p.get("_size")]
    if not sized or len(sized) < 3 and not any(p["match"] != "similar" for p in found.values()):
        return found
    sure = next((p["_size"] for p in found.values() if p["match"] != "similar" and p.get("_size")), None)
    if sure:        # the pack the user chose or bought is the one to compare
        usual, main = sure
    else:
        measures = [m for _, m in sized]
        main = max(set(measures), key=measures.count)
        usual = statistics.median(q for q, m in sized if m == main)
    lo, hi = SAME_SIZE[0] * usual, SAME_SIZE[1] * usual

    def fits(z) -> bool:
        return z is None or z[1] != main or lo <= z[0] <= hi

    out = dict(found)
    for k, p in found.items():
        if p["match"] != "similar" or fits(p.get("_size")):
            continue
        again = repick(k, lambda l: _kind_of_listing(market, l, words) <= ref and fits(_size(market, l)))
        if again and fits(again.get("_size")):
            out[k] = again
        else:
            out.pop(k)
    return out


_SIZE_CLASSES = {"S": "S", "קטן": "S", "קטנות": "S", "M": "M", "בינוני": "M", "בינוניות": "M",
                 "L": "L", "גדול": "L", "גדולות": "L", "XL": "XL", "ענק": "XL", "ענקיות": "XL"}


_GRADE = re.compile(r"(?:מידה|שלב)\s*-?\s*([1-8])(?!\d)")
_DIAPERS = re.compile(r"פמפרס|האגיס|חיתול|טיטול")


def _grade(name: str | None) -> str | None:
    """Diaper size / formula stage: "פמפרס מידה 5" and "פמפרס 5" -> "5"."""
    m = _GRADE.search(name or "") or (_DIAPERS.search(name or "") and re.search(r"\s([1-8])$", name or ""))
    return m.group(1) if m else None


def _size_class(name: str | None) -> str | None:
    """S/M/L/XL as eggs are graded ("ביצים גדול L 18 יח'" -> L). Only for eggs: "גדול" means
    nothing on most products."""
    if not name or "ביצ" not in name:
        return None
    found = {_SIZE_CLASSES[t] for t in re.findall(r"[A-Za-z]+|[\u0590-\u05FF]+", name) if t in _SIZE_CLASSES}
    return found.pop() if len(found) == 1 else None


def _price_item(market: Market, key: StoreKey, item: dict, guess_gtin: str | None,
                ref_hint: tuple[float | None, str | None] = (None, None), allowed=None) -> dict | None:
    text, qty = item["text"], max(1, item.get("qty") or 1)      # the amount was read when it was added
    kilos = item.get("_pieces") and (lambda l: _pieces_kg(l, item["text"], qty))
    spend = item.get("_spend", {}).get(key, 0.0)
    gtin = item["product"] or guess_gtin
    if gtin:
        lst = next((l for l in market.by_gtin.get(gtin, []) if (l.chain, l.store_id) == key and not market.is_suspect(l)), None)
        if lst:
            return _priced(market, lst, qty, "exact" if item["product"] else "bought", spend=spend, kilos=kilos)
        if item["product"]:
            # the exact product isn't sold here: fall back to similar products by its name,
            # without its packaging words ("ביצים 12 יח גדול L" -> ביצים, of size class L)
            text = item.get("product_name") or text
            words = [w for w in _words(text) if w not in _NEUTRAL] or _words(text)
            text = " ".join(words)
    words = _look_for(market, text)
    sclass = _size_class(item["text"]) or _size_class(item.get("product_name"))
    ref_size, measure = ref_hint
    if gtin and market.by_gtin.get(gtin) and (z := _size(market, market.by_gtin[gtin][0])):
        ref_size, measure = z
    cands = _candidates(market, key, words)
    if sclass:      # L eggs are compared with L eggs; a name that doesn't say is a last resort
        cands = [l for l in cands if _size_class(l.name) == sclass] or [l for l in cands if not _size_class(l.name)]
    grade = _grade(item["text"]) or _grade(item.get("product_name"))
    if grade:     # size 5 diapers, stage 2 formula
        cands = [l for l in cands if _grade(l.name) == grade] or [l for l in cands if not _grade(l.name)]
    if allowed is not None:
        cands = [l for l in cands if allowed(l)]
    if item["product"] and item.get("_bought"):     # what they buy instead at a store without it, of any brand
        plain_words = [w for w in words if w not in _brands(market)]
        own = [l for l in _candidates(market, key, plain_words) if l.gtin in item["_bought"]
               and (allowed is None or allowed(l))
               and _size_class(l.name) == sclass and _grade(l.name) == grade] if plain_words else []
        cands = own or cands
    lst = _pick(market, cands, ref_size, measure, qty, False, spend)
    if lst is None:
        return None
    if kilos and kilos(lst):
        return {**_priced(market, lst, qty, "similar", spend=spend, kilos=kilos), "_weak": _matches(lst.name, words) == 1}
    plain = {**_priced(market, lst, qty, "similar", False, spend), "_weak": _matches(lst.name, words) == 1}
    lst = _pick(market, cands, ref_size, measure, qty, True, spend)
    bulk = {**_priced(market, lst, qty, "similar", True, spend), "_weak": _matches(lst.name, words) == 1, "_plain": plain}
    # the offer's product has to be worth it next to the best single one here, for its size too
    a, b = bulk["_per_unit"], plain["_per_unit"]
    if bulk["buy"] > qty and _worth_more(qty, plain["price"], bulk["buy"], bulk["pay"]) and not (
            a and b and a[1] == b[1] and a[0] > (1 - ROUND_UP_PCT) * b[0]):
        return bulk
    return plain


# A "similar" pick is taken for another product when it costs over 3x the cheaper stores' picks and,
# where pack sizes are known, over 2x their price per 100g / liter / unit too.
SIMILAR_PRICE_RATIO = 3.0
SIMILAR_UNIT_RATIO = 2.0


def _same_measure(found: dict[StoreKey, dict]) -> dict[StoreKey, dict]:
    """A price per kg and the price of a pack don't compare ("עגבניות שרי": ₪18.90/kg is cheaper than
    a ₪15.90 box), unless the pack weighs about a kilo. The chosen product's way counts, else most stores'."""
    if len({p["is_weighted"] for p in found.values()}) < 2:
        return found
    sure = next((p for p in found.values() if p["match"] != "similar"), None)
    weighted = sure["is_weighted"] if sure else 2 * sum(p["is_weighted"] for p in found.values()) >= len(found)
    return {k: p for k, p in found.items()
            if p["match"] != "similar" or p["is_weighted"] == weighted or weighted and _kilo_pack(p["name"])}


_KILO = re.compile(r"(?<![\d.])(?:1|1\.0)\s*(?:ק[\"'״]?ג|קילו)|(?<!\d)(?:9\d0|1000)\s*ג|(?<![\d.] )קילו")


def _kilo_pack(name: str | None) -> bool:
    """By its name: chains often record a box of any size as "1 kg"."""
    return bool(_KILO.search(name or ""))


def _drop_outliers(found: dict[StoreKey, dict]) -> dict[StoreKey, dict]:
    """Similar picks that are evidently another product: sold by a different measure than most
    stores' ("שוקולד חלב" by grams where milk is by liter), or far pricier per unit than the cheaper
    stores ("טונה": smoked tuna at ₪249/kg where the others are canned)."""
    units: dict[str, list[float]] = {}
    for p in found.values():
        if p.get("_per_unit"):
            units.setdefault(p["_per_unit"][1], []).append(p["_per_unit"][0])
    main = max(units, key=lambda u: len(units[u])) if units else None
    n_main = len(units.get(main, []))
    prices = sorted(p["price"] for p in found.values())
    low_price = prices[(len(prices) - 1) // 4] if len(prices) >= 3 else None
    keep = {}
    for k, p in found.items():
        pu, weak = p.get("_per_unit"), p.get("_weak", False)
        if p["match"] == "similar":
            if pu and main and n_main >= 3:
                # by another measure, and only loosely named so ("מקופלת חלב" for milk)
                if pu[1] != main and weak and len(units[pu[1]]) * 2 < n_main:
                    continue
            # Far pricier than the cheaper stores, by the shelf price and (when known) per unit too:
            # chains record pack sizes inconsistently (a 12-egg carton as "1 unit"), so not by unit alone.
            if low_price and p["price"] > SIMILAR_PRICE_RATIO * low_price:
                vals = sorted(units.get(pu[1], [])) if pu else []
                if not pu or len(vals) < 3 or pu[0] > SIMILAR_UNIT_RATIO * vals[(len(vals) - 1) // 4]:
                    continue
        keep[k] = p
    return keep


def _guess(item: dict, usual: list[tuple[str, str | None, int]]) -> str | None:
    """The product the household bought before under this text (most often bought)."""
    if item["product"]:
        return None
    words = _words(item["text"])
    hits = [(times, gtin) for name, gtin, times in usual if gtin and _matches(name, words)]
    return max(hits)[1] if hits else None


def _basket_offers(market: Market, key: StoreKey) -> list:
    cache = _cache(market, "basket_offers")
    if key not in cache:
        cache[key] = [o for l in market.listings[key].values() for o in l.offers if o.min_basket and not o.members_only]
    return cache[key]


def plan(market: Market, list_items: list[dict], usual: list[tuple[str, str | None, int]],
         usual_store: StoreKey | None = None, online: frozenset[StoreKey] = frozenset(), pieces: bool = False) -> dict:
    """What the unchecked items cost at each of the user's stores, like for like; the best store;
    which store is the household's usual one and which are online; and the trip summary: usual store vs.
    the usually-cheapest vs. online with delivery, plus sales on list items at stores they pass by.
    pieces: count several of a loose vegetable by their weight (the app asks for it once it can say so)."""
    bought = frozenset(g for _, g, _ in usual if g)
    todo = [{**i, "_pieces": pieces, "_bought": bought} for i in list_items if not i["checked"]]
    stores = list(market.stores)
    guesses = {i["id"]: _guess(i, usual) for i in todo}

    def price_all(todo: list[dict]) -> dict[int, dict[StoreKey, dict]]:
        prices = {}
        for i in todo:
            words = _look_for(market, i.get("product_name") or i["text"])
            hint = _reference(market, words) if words else (None, None)
            g = guesses[i["id"]]
            found = {k: p for k in stores if (p := _price_item(market, k, i, g, hint))}
            found = _same_kind(market, i, _look_for(market, i["text"]) or words, found,
                               lambda k, ok, i=i, g=g, hint=hint: _price_item(market, k, i, g, hint, allowed=ok))
            prices[i["id"]] = _settle(_drop_outliers(_same_measure(found)))
        return prices

    prices = price_all(todo)
    # "4.90 on purchases over 75": counted at a store where this list, without such offers, gets there
    spend = {k: round(sum(ps[k]["pay"] for ps in prices.values() if k in ps), 2) for k in stores}
    if any(o.min_basket and o.min_basket <= spend[k] for k in stores for o in _basket_offers(market, k)):
        todo = [{**i, "_spend": spend} for i in todo]
        prices = price_all(todo)

    # Like for like: a store that lacks an item still costs what that item costs elsewhere (its median
    # price at the stores that have it). Items no store has don't count against anyone.
    typical = {iid: statistics.median(p["price"] for p in ps.values()) for iid, ps in prices.items() if ps}
    per_store = []
    for k in stores:
        here = [prices[i["id"]][k] for i in todo if k in prices[i["id"]]]
        n, total = len(here), round(sum(p["price"] for p in here), 2)
        pay = round(sum(p.get("pay", p["price"]) for p in here), 2)
        missing = [i for i in todo if k not in prices[i["id"]] and i["id"] in typical]
        missing_cost = round(sum(typical[i["id"]] for i in missing), 2)
        per_store.append({"chain": k[0], "store_id": k[1], "store": market.labels.get(k), "items_found": n,
                          "of_items": len(typical), "total": pay, "missing": [i["text"] for i in missing],
                          # paid for units beyond the list's amounts (offers worth taking more for);
                          # kept out of `estimated`, which compares the same amounts everywhere
                          "extra": round(pay - total, 2),
                          "buy_more": [{"id": i["id"], "text": i["text"], "qty": p["qty"], "buy": p["buy"], "pay": p["pay"]}
                                       for i in todo if (p := prices[i["id"]].get(k)) and p["buy"] > p["qty"]],
                          "missing_cost": missing_cost, "estimated": round(total + missing_cost, 2)})
        # the bottom line stores are ranked by: an online order also costs its delivery
        fee = ONLINE_DELIVERY.get(k[0], DEFAULT_DELIVERY) if k in online else 0.0
        # the shop takes no order this small: not a place to buy this list
        minimum = ONLINE_MIN_ORDER.get(k[0]) if k in online and n else None
        too_small = minimum is not None and pay < minimum
        per_store[-1].update(delivery=fee, final=round(total + missing_cost + fee, 2),
                             enough=bool(n and n * 2 >= len(typical)) and not too_small,
                             min_order=minimum if too_small else None)
    # a store with under half the items isn't a place to do this shopping, however its estimate looks
    per_store.sort(key=lambda s: (s["items_found"] == 0, not s["enough"], s["final"],
                                  -s["items_found"]))
    # One trip beats a tiny saving: a store that has more of the list wins unless the cheaper one
    # (which leaves items to buy elsewhere) saves a noticeable amount.
    ok = [st for st in per_store if st["enough"]]
    if ok:
        fuller = max(ok, key=lambda st: (st["items_found"], -st["final"]))
        if fuller is not ok[0] and fuller["final"] - ok[0]["final"] < max(
                WORTH_ANOTHER_STOP, WORTH_ANOTHER_STOP_PCT * fuller["final"]):
            per_store.remove(fuller)
            per_store.insert(0, fuller)
    best = per_store[0] if per_store and per_store[0]["items_found"] else None

    for st in per_store:
        k = (st["chain"], st["store_id"])
        st["usual"] = k == usual_store
        st["online"] = k in online
    trip = _trip(market, todo, prices, per_store, usual_store, online)

    rows = []
    for i in todo:
        found = list(prices[i["id"]].items())
        # The product they chose or bought leads wherever it is sold; a stand-in at a store without it
        # is listed, never offered instead.
        own = [kv for kv in found if kv[1]["match"] != "similar"]
        lead = own or found
        cheapest = min(lead, key=lambda kv: kv[1]["price"], default=None)
        plain = min(lead, key=lambda kv: _as_planned(kv[1])["price"], default=None)
        tied = [market.labels.get(k) for k, v in lead
                if cheapest and k != cheapest[0] and abs(v["price"] - cheapest[1]["price"]) < 0.005]
        rows.append({
            "id": i["id"], "text": i["text"], "product": i["product"], "guess": guesses[i["id"]],
            "cheapest": {"store": market.labels.get(cheapest[0]), **_public(cheapest[1])} if cheapest else None,
            # when the cheapest needs buying more than planned: where the planned amount costs least
            "as_planned": {"store": market.labels.get(plain[0]), "price": _as_planned(plain[1])["price"]}
                          if cheapest and cheapest[1]["buy"] > cheapest[1]["qty"] else None,
            "tied": tied,
            "prices": [{"chain": k[0], "store_id": k[1], "store": market.labels.get(k), **_public(v)}
                       for k, v in sorted(found, key=lambda kv: (bool(own) and kv[1]["match"] == "similar", kv[1]["price"]))],
        })
    return {"items": rows, "stores": per_store, "best": best, "trip": trip,
            "unmatched": [i["text"] for i in todo if not prices[i["id"]]]}


# The trip decision: by default the user goes to their usual store (the one on most receipts). The app
# speaks up only when another option would change that: the usually-cheapest store saves enough to be
# worth the trip, or an online order costs about the same with delivery (for when there's no time).
# Stores the user only passes by matter when an item on the list is on a good sale there.
WORTH_THE_TRIP = (15.0, 0.08)   # the cheapest store must save >= ₪15 and >= 8% (like for like)
ONLINE_MARGIN = 10.0            # an online order is an option when it costs at most this much more
# Delivery + picking fees per online chain; Victory's from its terms and a real invoice. The other
# chains were reported at the same fee in 12/2026.
ONLINE_DELIVERY = {"victory": 35.90}
DEFAULT_DELIVERY = 35.90
# The smallest order a chain takes, after discounts (victoryonline.co.il/terms, 12/2026).
ONLINE_MIN_ORDER = {"victory": 250.0}
DROP_IN_SAVING = (1.0, 0.10)    # a sale at a pass-by store: >= ₪1 and >= 10% below the usual store's price


def _trip(market: Market, todo: list[dict], prices: dict, per_store: list[dict],
          usual_store: StoreKey | None, online: frozenset[StoreKey]) -> dict:
    by_key = {(st["chain"], st["store_id"]): st for st in per_store}
    def row(k, **extra):
        st = by_key.get(k)
        if not st or not st["items_found"]:
            return None
        return {"chain": k[0], "store_id": k[1], "store": st["store"], "total": st["total"],
                "items_found": st["items_found"], "of_items": st["of_items"], "missing": st["missing"],
                "estimated": st["estimated"], "extra": st["extra"], "buy_more": st["buy_more"], **extra}
    cheapest = market.cheapest_store()
    on = next((k for k in market.stores if k in online and by_key.get(k, {}).get("items_found")), None)
    usual = usual_store if usual_store in by_key else None
    priced = len([i for i in todo if prices[i["id"]]])

    # Sales on list items at the stores the household only passes by.
    ref = usual or cheapest
    drop_in = []
    for k in market.stores:
        if k in (usual, cheapest) or k in online:
            continue
        found = []
        for i in todo:
            here, base = prices[i["id"]].get(k), prices[i["id"]].get(ref) if ref else None
            if not here or not here.get("offer"):
                continue
            if here["match"] == "similar" and any(x["match"] != "similar" for x in prices[i["id"]].values()):
                continue        # on sale, but not the product they buy
            instead = base["price"] if base else statistics.median(x["price"] for x in prices[i["id"]].values())
            saving = round(instead - here["price"], 2)
            if saving >= DROP_IN_SAVING[0] and saving >= DROP_IN_SAVING[1] * instead:
                found.append({"id": i["id"], "text": i["text"], "name": here["name"], "price": here["price"],
                              "instead": instead, "offer": here["offer"], "saving": saving,
                              "qty": here["qty"], "buy": here["buy"], "pay": here["pay"]})
        if found:
            drop_in.append({"chain": k[0], "store_id": k[1], "store": market.labels.get(k),
                            "items": sorted(found, key=lambda x: -x["saving"])})
    base = by_key[usual]["estimated"] if usual else None
    cheap = row(cheapest) if cheapest and cheapest != usual else None
    if cheap and base is not None:
        saving = base - cheap["estimated"]
        if saving < WORTH_THE_TRIP[0] or saving < WORTH_THE_TRIP[1] * base:
            cheap = None
    elif base is None:
        cheap = None        # nothing to weigh it against: the full comparison is one tap away
    web = None
    if on and on != usual:
        fee = ONLINE_DELIVERY.get(on[0], DEFAULT_DELIVERY)
        web = row(on, delivery=fee, with_delivery=round(by_key[on]["estimated"] + fee, 2))
        if base is None or by_key[on]["min_order"] or web and web["with_delivery"] > base + ONLINE_MARGIN:
            web = None
    return {
        "priced_items": priced,
        # the usual store is shown only next to an option worth weighing against it
        "usual": row(usual) if usual and (cheap or web) else None,
        "cheapest": cheap,
        "online": web,
        "drop_in": drop_in,
    }


def candidates(market: Market, item: dict, usual: list[tuple[str, str | None, int]], limit: int = 12) -> list[dict]:
    """Products this item could mean, to link it: the household's own first, then
    common products (sold by more chains) at the user's stores."""
    words = _look_for(market, item["text"])
    out, seen = [], set()
    for name, gtin, times in sorted(usual, key=lambda u: -u[2]):
        if gtin and _matches(name, words) and gtin not in seen:
            seen.add(gtin)
            out.append({"gtin": gtin, "name": name, "bought": times, "chains": len({l.chain for l in market.by_gtin.get(gtin, [])})})
    ref_size, measure = _reference(market, words)

    def usual_size(l: Listing) -> bool:
        # Leave out the odd pack ("שיבולת שועל": a 150 g yogurt among 500 g bags).
        z = _size(market, l)
        if not ref_size or not z:
            return True
        return (measure is None or z[1] == measure) and 0.3 * ref_size <= z[0] <= 3 * ref_size

    pool: dict[str, list[Listing]] = {}
    for key in market.stores:
        for l in _candidates(market, key, words):
            if l.gtin and l.gtin not in seen and usual_size(l):
                pool.setdefault(l.gtin, []).append(l)
    ranked = sorted(pool.items(), key=lambda kv: (-len({l.chain for l in kv[1]}), min(l.effective for l in kv[1])))
    for gtin, ls in ranked[: max(0, limit - len(out))]:
        out.append({"gtin": gtin, "name": max((l.name for l in ls if l.name), key=len, default=None), "bought": 0,
                    "chains": len({l.chain for l in ls}), "from_price": min(l.effective for l in ls)})
    return out[:limit]
