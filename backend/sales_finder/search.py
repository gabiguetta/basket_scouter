"""Search by name: how much does X cost, and where is it cheapest. Only looks; adds nothing anywhere.

Results are barcoded products (one per barcode, across the user's stores) and, for things sold
without a barcode (produce, deli), one result per cleaned-up name ("עגבניות ישראל שקיל" and
"עגבניות" at another chain are both "עגבניות")."""
from __future__ import annotations

import sqlite3
from collections import Counter, defaultdict
from functools import lru_cache

from . import shopping
from .categories import category
from .deals import Listing, Market, StoreKey
from .load import norm_store

# Words that describe origin / packing / sale mode, not the thing itself.
_FILLER = {"ישראל", "שקיל", "שקילה", "במשקל", "לק\"ג", "ק\"ג", "קג", "קילו", "טרי", "טריים", "טריה", "ארוז", "ארוזה",
           "יבוא", "מובחר", "מובחרים", "מובחרות", "סוג", "בתפזורת", "תפזורת", "אינטרנט", "אורגני", "אורגנית"}
_PUNCT = str.maketrans({c: " " for c in ".`'׳-/,()*"})
_SPLIT = str.maketrans({c: " " for c in "./,()*"})      # quotes and "-" are the tokenizer's: "ג'ל", "תפוח-אדמה"
_FINALS = str.maketrans("ךםןףץ", "כמנפצ")
_ENDINGS = ("ייה", "יות", "יה", "ות", "ים", "ה")


def name_key(name: str) -> str:
    """'עגבניות ישראל שקיל' -> 'עגבניות': the name without origin / packing words."""
    toks = [t for t in shopping.plain_tokens(name.translate(_PUNCT)) if t not in _FILLER and not t.isdigit()]
    return " ".join(toks) or name.strip()


def _stem(token: str) -> str:
    for e in _ENDINGS:      # before the final letters: "ים" ends in one
        if token.endswith(e) and len(token) - len(e) >= 3:
            return token[: -len(e)].translate(_FINALS)
    return token.translate(_FINALS)


def group_key(name: str) -> str:
    """Same thing at different chains: 'עגבניה', 'עגבנייה ישראל' and 'עגבניות' all give 'עגבנ'."""
    return " ".join(_stem(t) for t in name_key(name).split())


MIN_PRICE = 0.30


def _index(market: Market) -> list[tuple[str, tuple[str, ...], tuple[str, ...], Listing]]:
    idx = market.memo.get("search_index")
    if idx is None:
        idx = []
        for key in market.stores:
            for l in market.listings[key].values():
                # Coupons, bags and till codes are listed at a few agorot, without a barcode
                if l.name and not market.is_suspect(l) and (l.gtin or l.regular >= MIN_PRICE):
                    toks = shopping._tokens(l.name.translate(_SPLIT), same=False)
                    stems = tuple(_stem(t) for t in toks)
                    idx.append((" ".join(toks + stems), toks, stems, l))
        market.memo["search_index"] = idx
    return idx


def _query_words(q: str) -> list[str]:
    return [w for w in shopping._tokens(shopping._tidy(q).translate(_SPLIT), same=False) if len(w) >= 2 or w.isdigit()][:6]


def _score(tokens: tuple[str, ...], stems: tuple[str, ...], words: list[str], wstems: list[str]) -> int:
    """0: no match. Each word must start a word of the name, as you type ("במב" finds "במבה"), or
    the same after plural/singular endings ("עגבניות" finds "עגבניה"). 2 when the name starts
    with the first word: it is that thing, not just mentions it; 3 when that is the whole word
    ("תפוחים" is apples before potatoes, "חלב" is milk before halva)."""
    def hit(i: int, j: int) -> bool:
        return tokens[j].startswith(words[i]) or stems[j].startswith(wstems[i])
    if not all(any(hit(i, j) for j in range(len(tokens))) for i in range(len(words))):
        return 0
    if not tokens or not hit(0, 0):
        return 1
    return 3 if tokens[0] == words[0] or stems[0] == wstems[0] else 2


@lru_cache(maxsize=100_000)
def _name_parts(name: str) -> tuple[str, tuple[str, ...], tuple[str, ...]]:
    toks = tuple(shopping._tokens(name.translate(_SPLIT), same=False))
    return shopping._tidy(name).lower(), toks, tuple(_stem(t) for t in toks)


def name_filter(q: str | None):
    """Narrowing a list by typing: accepts names that have every typed word, anywhere in the name, or
    in its other form ("עגבניות" also finds "עגבניה"). None when nothing was typed."""
    typed = shopping._tidy(q or "").lower().split()
    if not typed:
        return None
    words = [(w, [(x, _stem(x)) for x in _query_words(w)]) for w in typed]

    def accepts(name: str) -> bool:
        text, toks, stems = _name_parts(name)
        return all(w in text or (forms and all(
            any(t.startswith(x) or s.startswith(xs) for t, s in zip(toks, stems)) for x, xs in forms))
            for w, forms in words)
    return accepts


def _size_label(market: Market, l: Listing) -> str | None:
    if l.is_weighted:
        return "לק\"ג"
    qty, unit = market.size_of(l)
    if not qty or not unit or (qty == 1 and unit.startswith("יח")):
        return None
    return f"{qty:g} {unit}"


def search(market: Market, q: str, usual: list | None = None, limit: int = 30) -> list[dict]:
    """`usual`: personal.UsualProduct list of the household (bought / marked first, with what they paid).
    A misspelled word is put right only when nothing matches it as typed."""
    words = _query_words(q)
    found = _search(market, words, usual, limit) if words else []
    if not found and (fixed := shopping._look_for(market, q)) and fixed != words:
        found = _search(market, fixed, usual, limit)
    return found


def _search(market: Market, words: list[str], usual: list | None, limit: int) -> list[dict]:
    by_gtin: dict[str, list[tuple[int, Listing]]] = defaultdict(list)
    by_name: dict[tuple[str, bool], list[tuple[int, Listing]]] = defaultdict(list)
    wstems = [_stem(w) for w in words]
    for text, tokens, stems, l in _index(market):
        # Cheap pre-filter: any match contains each word's stem somewhere.
        if not all(w in text for w in wstems):
            continue
        s = _score(tokens, stems, words, wstems)
        if not s:
            continue
        # Produce with a chain's own barcode is still "the same tomatoes" as elsewhere: group by name.
        if l.gtin and not (l.is_weighted and len({o.chain for o in market.by_gtin.get(l.gtin, [])}) == 1):
            by_gtin[l.gtin].append((s, l))
        else:
            by_name[(group_key(l.name), l.is_weighted)].append((s, l))

    paid_gtin = {u.code: u for u in usual or [] if u.chain is None}
    paid_local = {(u.chain, u.code): u for u in usual or [] if u.chain is not None}

    def result(kind: str, key: str, hits: list[tuple[int, Listing]], name: str, mine) -> dict:
        ls = [l for _, l in hits]
        best = min(ls, key=lambda l: l.effective)
        offer = best.best_offer
        stores = {(l.chain, l.store_id) for l in ls}
        return {
            "kind": kind, "key": key, "name": name,
            "size": _size_label(market, best), "is_weighted": best.is_weighted,
            "price": best.effective, "regular_price": best.regular,
            "offer": offer.to_dict() if offer and offer.unit_price < best.regular else None,
            "store": market.labels.get((best.chain, best.store_id)), "chain": best.chain, "store_id": best.store_id,
            "stores": len(stores), "of_stores": len(market.stores),
            "bought": mine.times if mine else 0,
            "paid": mine.last_paid if mine else None,
            "_score": max(s for s, _ in hits),
            "_exact": len(shopping._tokens(name)) <= len(words) + (1 if kind == "product" else 0)
                      and not shopping._other_form(name, words),
            "_loose": best.is_weighted and category(name, True) == "produce",
        }

    out = []
    for gtin, hits in by_gtin.items():
        names = Counter(l.name for _, l in hits)
        out.append(result("product", gtin, hits, names.most_common(1)[0][0], paid_gtin.get(gtin)))
    for (_, weighted), hits in by_name.items():
        mine = next((paid_local[(l.chain, l.item_code)] for _, l in hits if (l.chain, l.item_code) in paid_local), None)
        shown = Counter(name_key(l.name) for _, l in hits).most_common(1)[0][0]
        out.append(result("name", f"{shown}|{int(weighted)}", hits, shown, mine))
    # What they bought comes first, unless it only starts like the word when other things are the word
    # (potatoes they bought, for "תפוחים")
    whole = any(r["_score"] == 3 for r in out)
    out.sort(key=lambda r: (-(r["bought"] > 0 and not (whole and r["_score"] == 2)), -r["_score"], -(r["_exact"] and r["stores"] >= 2), -r["_loose"], -r["stores"],
                            len(r["name"]), r["price"]))
    for r in out:
        r.pop("_score"), r.pop("_exact"), r.pop("_loose")
    return out[:limit]


def lookup_name(market: Market, key: str) -> dict:
    """The product page for a name result ("עגבניות", per kg): at each store, the item with that name,
    or else the closest one by the shopping-list matching (marked "similar")."""
    text, _, weighted_s = key.rpartition("|")
    if not text:
        text, weighted_s = key, ""
    weighted = weighted_s == "1" if weighted_s else None
    words = shopping._look_for(market, text)
    gk = group_key(text)
    ref_size, measure = shopping._reference(market, words) if words else (None, None)
    picks: list[tuple[Listing, str]] = []
    for store in market.stores:
        same = [l for l in market.listings[store].values()
                if l.name and (not l.gtin or l.is_weighted) and (weighted is None or l.is_weighted == weighted)
                and group_key(l.name) == gk and not market.is_suspect(l)]
        if same:
            picks.append((min(same, key=lambda l: l.effective), "same"))
            continue
        cands = shopping._candidates(market, store, words) if words else []
        ref_q = frozenset()   # the plain thing: a similar pick may not add a defining word ("עגבניות תמר")
        cands = [l for l in cands if shopping._kind_of_listing(market, l, words) <= ref_q]
        if weighted is not None:
            cands = [l for l in cands if l.is_weighted == weighted] or ([] if weighted else cands)
        chosen = shopping._pick(market, cands, ref_size, measure) if cands else None
        if chosen:
            picks.append((chosen, "similar"))
    stores = []
    for l, how in picks:
        d = market.describe(l)
        d["match"] = how
        stores.append(d)
    stores.sort(key=lambda s: (s["match"] != "same", s["effective_price"]))
    carried = {(l.chain, l.store_id) for l, _ in picks}
    return {
        "barcode": {"kind": "name", "digits": "", "gtin": None},
        "found": bool(picks),
        "product": {"name": text, "manufacturer": None, "quantity": None, "unit": None,
                    "is_weighted": bool(weighted)} if picks else None,
        "cheapest": min(stores, key=lambda s: (s["match"] != "same", s["effective_price"]), default=None),
        "stores": sorted(stores, key=lambda s: s["effective_price"]),
        "not_carried_at": [{"chain": c, "store_id": s, "store": market.labels.get((c, s))}
                           for c, s in market.stores if (c, s) not in carried],
        "stale_stores": market.not_compared(),
        "note": None,
    }


def named_store(conn: sqlite3.Connection, owner: str) -> StoreKey | None:
    row = conn.execute("SELECT chain, store_id FROM usual_stores WHERE owner = ?", (owner,)).fetchone()
    return (row["chain"], norm_store(row["store_id"])) if row else None


def name_store(conn: sqlite3.Connection, owner: str, store: StoreKey | None) -> None:
    """None: back to reading it off the receipts."""
    with conn:
        conn.execute("DELETE FROM usual_stores WHERE owner = ?", (owner,))
        if store:
            conn.execute("INSERT INTO usual_stores VALUES (?,?,?)", (owner, store[0], norm_store(store[1])))


def usual_store(conn: sqlite3.Connection, owner: str) -> StoreKey | None:
    """Where the household shops by habit: the store they named, else the one with the most receipts in
    90 days: two at least, and more than any other. One receipt from each of three stores is no habit."""
    if named := named_store(conn, owner):
        return named
    row = conn.execute(
        """SELECT chain, store_id, COUNT(*) n FROM receipts
           WHERE device_id = ? AND COALESCE(purchased_at, uploaded_at) >= date('now', '-90 day')
             AND chain IS NOT NULL
           GROUP BY chain, store_id ORDER BY n DESC LIMIT 2""",
        (owner,)).fetchall()
    if not row or row[0]["n"] < 2 or len(row) > 1 and row[1]["n"] == row[0]["n"]:
        return None
    return row[0]["chain"], norm_store(row[0]["store_id"])
