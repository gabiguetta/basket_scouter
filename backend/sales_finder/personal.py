"""Personal alerts: products this user buys that are on a notable deal at their stores.

"Products this user buys" come from their receipts and from products they
marked "I buy this" (watchlist). Without either, alerts fall back to generic
mode: notable deals on staples, i.e. barcodes most of the stores sell.

An alert at a store has one or both reasons:
  deal         at least LEAD_MIN_SAVING (₪1; per kg for produce) cheaper than at the user's other
               chains, the same rule as a store's "cheaper here" list (user, 2026-12-24)
  stock_up     a long-lasting product on a big promotion
What the user last paid is not a reason (user, 2026-12-24): sometimes one pays a lot for lack
of choice, so "cheaper than you paid" may still be more than at the next store.
"""

from __future__ import annotations

import re
import sqlite3
from dataclasses import dataclass, field
from datetime import datetime, timedelta

from . import categories
from .deals import LEAD_MIN_SAVING, Listing, Market, StoreKey, daily_effective_prices
from .load import norm_store
from israeli_prices import to_gtin14

USUAL_WINDOW_DAYS = 180       # receipts older than this don't make a product "usual"
STAPLE_MIN_CHAINS = 4         # generic mode: sold by at least this many chains
GENERIC_PER_STORE = 10
STOCK_UP_MIN_OFF = 0.30       # long-lasting product on a promotion >= 30% below the cheapest normal price
                              # (no promotion) at any of the user's stores (user, 2026-12-24)
STOCK_UP_HISTORY_DAYS = 60    # before that, a sale that simply runs for weeks looks like the usual price
STOCK_UP_TOP = 5
VARIANT_PRICE_RATIO = 2.0     # a "variant" at over twice or under half the shelf price is another product:
                              # a ₪4.50 halva bar and an ₪11.90 pack of halva snacks share name and weight
_CARRIER_BAG = re.compile(r"^שקי(ת|ות)( (ידני|גופיה|נשיאה|קניות))?$")      # the checkout's bag line, not a product


@dataclass
class UsualProduct:
    """A product the user buys. `code` is a GTIN-14, or an in-store code of `chain`."""

    code: str
    chain: str | None = None          # set for in-store codes (produce): valid only in that chain
    store_id: str | None = None       # where it was last bought, for in-store codes
    name: str | None = None
    times: int = 0                    # receipts it appears on
    last_bought: str | None = None
    last_paid: float | None = None    # per unit, or per kg for weighted items
    watched: bool = False

    @property
    def key(self) -> str:
        return self.code if self.chain is None else f"{self.chain}:{self.code}"


def claim_orphan_receipts(conn: sqlite3.Connection, device: str) -> None:
    """Receipts saved before the app sent device ids belong to the first device
    that asks, provided no device has receipts yet (the single-user era)."""
    with conn:
        if conn.execute("SELECT 1 FROM receipts WHERE device_id IS NOT NULL LIMIT 1").fetchone():
            return
        conn.execute("UPDATE receipts SET device_id = ? WHERE device_id IS NULL", (device,))


def usual_products(conn: sqlite3.Connection, device: str, at: datetime | None = None) -> list[UsualProduct]:
    at = at or datetime.now()
    since = (at - timedelta(days=USUAL_WINDOW_DAYS)).isoformat(sep=" ")
    rows = conn.execute(
        """SELECT r.id, r.chain, r.store_id, COALESCE(r.purchased_at, r.uploaded_at) AS bought,
                  l.item_code, l.gtin, l.qty, l.weight_kg, l.unit_price, l.total, l.name
           FROM receipts r JOIN receipt_lines l ON l.receipt_id = r.id
           WHERE r.device_id = ? AND COALESCE(r.purchased_at, r.uploaded_at) >= ? AND l.excluded = 0
           ORDER BY bought""",
        (device, since),
    ).fetchall()
    out: dict[str, UsualProduct] = {}
    printed: dict[str, str] = {}
    receipts_of: dict[str, set[int]] = {}
    for r in rows:
        p = UsualProduct(r["gtin"]) if r["gtin"] else UsualProduct(r["item_code"], r["chain"], r["store_id"])
        p = out.setdefault(p.key, p)
        receipts_of.setdefault(p.key, set()).add(r["id"])
        if p.chain:
            p.store_id = r["store_id"]
        p.last_bought = r["bought"]
        printed[p.key] = r["name"] or printed.get(p.key)
        if r["weight_kg"] and r["unit_price"]:
            p.last_paid = r["unit_price"]                        # printed price per kg...
            if r["total"] and r["total"] < r["weight_kg"] * r["unit_price"] - 0.05:
                p.last_paid = round(r["total"] / r["weight_kg"], 2)   # ...less any discount
        elif r["total"]:
            p.last_paid = round(r["total"] / (r["qty"] or 1), 2)  # after any line discount
    for key, ids in receipts_of.items():
        out[key].times = len(ids)
    hidden = {r[0] for r in conn.execute("SELECT product FROM hidden_products WHERE device_id = ?", (device,))}
    out = {k: p for k, p in out.items() if k not in hidden}

    for w in conn.execute("SELECT product, name FROM watchlist WHERE device_id = ?", (device,)):
        chain, _, code = w["product"].rpartition(":")
        p = UsualProduct(code, chain or None)
        p = out.setdefault(p.key, p)
        p.watched = True
        p.name = p.name or w["name"]

    for p in out.values():
        if p.name is None:
            q = ("SELECT name FROM items WHERE chain = ? AND item_code = ?", (p.chain, p.code)) if p.chain else \
                ("SELECT name FROM items WHERE gtin = ? AND name IS NOT NULL LIMIT 1", (p.code,))
            row = conn.execute(*q).fetchone()
            p.name = row[0] if row else printed.get(p.key)
    return sorted(out.values(), key=lambda p: (-p.times, p.name or ""))


def listing_of(everywhere: Market, p: UsualProduct) -> Listing | None:
    """Any listing of the product, for its name and pack size."""
    if p.chain is None:
        return next(iter(everywhere.by_gtin.get(p.code, [])), None)
    return next((ls[p.code] for (c, _), ls in everywhere.listings.items() if c == p.chain and p.code in ls), None)


@dataclass
class Family:
    """Products that are the same thing to the buyer (brand / kashrut / origin variants)."""

    members: list[UsualProduct]
    key: tuple[str, ...]
    listing: Listing | None

    @property
    def main(self) -> UsualProduct:
        return self.members[0]


def families(everywhere: Market, products: list[UsualProduct]) -> list[Family]:
    """Group the user's products into families, most bought first. Products that are nothing but
    packaging words (a bag line, "שקית") are left out."""
    from .shopping import family_key, same_family
    out: list[Family] = []
    for p in sorted(products, key=lambda p: (-p.times, -p.watched, p.name or "")):
        lst = listing_of(everywhere, p)
        key = family_key(everywhere, p.name, p.code if p.chain is None else None)
        if not key or _CARRIER_BAG.match((p.name or "").strip()):
            continue
        fam = next((f for f in out if f.key == key and (
            f.listing is None or lst is None or same_family(everywhere, f.listing, lst))), None)
        if fam:
            fam.members.append(p)
            fam.listing = fam.listing or lst
        else:
            out.append(Family([p], key, lst))
    return out


def _listing_for(everywhere: Market, market: Market, p: UsualProduct, key: StoreKey) -> tuple[Listing | None, str]:
    """The user's product as sold at `key`: exact by barcode or same-chain code,
    approximate by name for produce bought at another chain."""
    from .receipt import _match_elsewhere

    if p.chain is None:
        hit = next((l for l in market.by_gtin.get(p.code, [])
                    if (l.chain, l.store_id) == key and not market.is_suspect(l)), None)
        return hit, ("exact" if hit else "none")
    if p.chain == key[0]:
        hit = market.listings.get(key, {}).get(p.code)
        return hit, ("exact" if hit else "none")
    src = everywhere.listings.get((p.chain, norm_store(p.store_id or "")), {}).get(p.code)
    if src is None:   # bought at a store we no longer follow: any store of that chain will do
        src = next((ls[p.code] for (c, _), ls in everywhere.listings.items() if c == p.chain and p.code in ls), None)
    return _match_elsewhere(market, src, key) if src else (None, "none")


def normal_price(market: Market, lst: Listing) -> float:
    """The cheapest shelf price (no promotion) for this barcode at any of the market's stores.
    A store's own shelf price can be inflated, so "-40%" on it alone says little."""
    if not lst.gtin:
        return lst.regular
    prices = [o.regular for o in market.by_gtin.get(lst.gtin, [])
              if (o.chain, o.store_id) in market.listings and o.regular and not market.is_suspect(o)]
    return min(prices + [lst.regular])


def _stock_up(market: Market, lst: Listing, d: dict) -> dict | None:
    """Worth buying several now: a long-lasting product on a real promotion, well below the
    cheapest normal price at the user's stores, and (once there is enough history) not a price it always has."""
    offer = lst.best_offer
    if offer is None or categories.category(lst.name, lst.is_weighted) not in categories.LONG_LASTING:
        return None
    normal = normal_price(market, lst)
    off = 1 - lst.effective / normal if normal else 0
    hist = d["history"]
    if off < STOCK_UP_MIN_OFF or (hist.get("days", 0) >= STOCK_UP_HISTORY_DAYS and hist.get("median") and lst.effective > hist["median"] * (1 - STOCK_UP_MIN_OFF / 2)):
        return None
    return {"off_pct": round(100 * off, 1), "normal": normal, "ends": offer.ends, "buy_qty": offer.buy_qty}


def _against(market: Market, lst: Listing, others: list[Listing]) -> dict | None:
    """Market.nearby_verdict, against what the user would buy instead at their other chains:
    the same product, its variants, or for produce (no barcode) the item of the same name."""
    others = [o for o in others if o.chain != lst.chain and o.is_weighted == lst.is_weighted]
    if not others:
        return None
    def same(o: Listing) -> bool:      # the same barcode, or loose produce, which has none
        return o.gtin == lst.gtin
    cheapest = min(others, key=lambda o: (o.effective, not same(o)))
    return {
        "is_deal": round(cheapest.effective - lst.effective, 2) >= LEAD_MIN_SAVING,
        "cheapest_other": {"chain": cheapest.chain, "store_id": cheapest.store_id,
                           "store": market.labels.get((cheapest.chain, cheapest.store_id)),
                           "price": cheapest.effective,
                           # set when it's a variant matched by name, so the app can say so
                           "similar": None if same(cheapest) else cheapest.name},
        "stores_compared": len(others),
        "pct_below": round(100 * (1 - lst.effective / cheapest.effective), 1),
    }


def _alert(market: Market, lst: Listing, p: UsualProduct | None, match: str, history,
           others: list[Listing]) -> dict | None:
    """others: the same product at the user's other stores."""
    d = market.describe(lst, history)
    d["nearby"] = _against(market, lst, others)
    d["is_notable_deal"] = bool(d["nearby"] and d["nearby"]["is_deal"])
    near, price = d["nearby"], lst.effective
    stock_up = _stock_up(market, lst, d)
    if near and near["cheapest_other"]["price"] < price - 1e-9:
        stock_up = None      # on sale here, but still cheaper at another store
    reasons = [r for r, on in (("deal", d["is_notable_deal"]), ("stock_up", stock_up)) if on]
    if not reasons:
        return None
    # What one unit (or kg) saves, against the reference behind the reason: the cheapest other
    # chain, else the normal price of a stock-up product.
    ref = near["cheapest_other"]["price"] if d["is_notable_deal"] else stock_up["normal"]
    return {
        **d,
        "product": p.key if p else lst.gtin,
        "your_name": p.name if p else None,
        "times_bought": p.times if p else 0,
        "last_bought": p.last_bought if p else None,
        "watched": p.watched if p else False,
        "match": match,
        "reasons": reasons,
        "stock_up": stock_up,
        "category": categories.category(lst.name, lst.is_weighted),
        "saving": round(ref - price, 2),
    }


def personal_alerts(everywhere: Market, market: Market, products: list[UsualProduct]) -> list[dict]:
    """One alert per product family and store: the cheapest of the user's own products there,
    or of their variants ("קוטג' מהדרין" for "קוטג' תנובה")."""
    from .shopping import family_index, same_family
    fams = families(everywhere, products)
    sold: list[dict[StoreKey, tuple[Listing, str]]] = [{} for _ in fams]     # per family: what each store sells it as
    for key in market.stores:
        index = family_index(market, key)
        for f, at in zip(fams, sold):
            hits = [(lst, match) for p in f.members for lst, match in [_listing_for(everywhere, market, p, key)] if lst]
            if f.listing is not None:
                usual = min((l.regular for l, _ in hits), default=f.listing.regular)
                hits += [(l, "family") for l in index.get(f.key, []) if same_family(market, f.listing, l)
                         and usual / VARIANT_PRICE_RATIO <= l.regular <= usual * VARIANT_PRICE_RATIO]
            if hits:
                at[key] = min(hits, key=lambda h: (h[0].effective, h[1] == "family"))
    out = []
    for key in market.stores:
        with market._db_lock:
            history = daily_effective_prices(market.conn, *key, None, market.at)
        alerts = []
        for f, at in zip(fams, sold):
            if key not in at:
                continue
            lst, match = at[key]
            if (a := _alert(market, lst, f.main, match, history, [o for k, (o, _) in at.items() if k != key])):
                a["times_bought"] = sum(m.times for m in f.members)
                alerts.append(a)
        # Products bought often first, then the bigger saving.
        alerts.sort(key=lambda a: (-a["times_bought"], -a["watched"], -a["saving"]))
        out.append({"chain": key[0], "store_id": key[1], "store": market.labels.get(key), "alerts": alerts})
    return out


def generic_alerts(market: Market, per_store: int = GENERIC_PER_STORE, hidden=None) -> list[dict]:
    """No purchase history: notable deals on staples (barcodes most chains sell)."""
    staples = {g for g, ls in market.by_gtin.items() if len({l.chain for l in ls}) >= STAPLE_MIN_CHAINS}
    out = []
    for key in market.stores:
        with market._db_lock:
            history = daily_effective_prices(market.conn, *key, None, market.at)
        alerts = [a for lst in market.listings.get(key, {}).values()
                  if lst.gtin in staples and not market.is_suspect(lst) and not (hidden and hidden.listing(lst))
                  and (a := _alert(market, lst, None, "exact", history, market.comparable(lst)))]
        alerts.sort(key=lambda a: -(a["saving"] / a["regular_price"] if a["regular_price"] else 0))
        out.append({"chain": key[0], "store_id": key[1], "store": market.labels.get(key), "alerts": alerts[:per_store]})
    return out


def alerts(conn: sqlite3.Connection, everywhere: Market, market: Market, device: str | None) -> dict:
    from . import hidden as hidden_rules
    products = []
    hidden = hidden_rules.load(conn, device)
    if device:
        claim_orphan_receipts(conn, device)
        products = usual_products(conn, device, market.at)
    if not products:
        stores = generic_alerts(market, hidden=hidden)
        return {"personal": False, "products": 0, "stores": stores, "stock_up": stock_up_picks(stores),
                "stale_stores": market.not_compared()}
    stores = [{**s, "alerts": [a for a in s["alerts"] if not hidden.alert(a)]}
              for s in personal_alerts(everywhere, market, products)]
    return {"personal": True, "products": len(products), "stores": stores, "stock_up": stock_up_picks(stores),
            "stale_stores": market.not_compared()}


def stock_up_picks(stores: list[dict], top: int = STOCK_UP_TOP) -> list[dict]:
    """Long-lasting products to buy several of now: the cheapest store for each, biggest saving first."""
    best: dict[str, dict] = {}
    for s in stores:
        for a in s["alerts"]:
            if a.get("stock_up") and (a["product"] not in best or a["effective_price"] < best[a["product"]]["effective_price"]):
                best[a["product"]] = a
    picks = sorted(best.values(), key=lambda a: -(a["regular_price"] - a["effective_price"]))
    return [{"product": a["product"], "name": a["your_name"] or a["name"], "gtin": a["gtin"], "item_code": a["item_code"],
             "chain": a["chain"], "store_id": a["store_id"], "store": a["store"],
             "price": a["effective_price"], "regular": a["stock_up"]["normal"], "shelf": a["regular_price"],
             "offer": a["offer"],
             "category": a["category"], **a["stock_up"]}
            for a in picks[:top]]


def product_key(code: str) -> str:
    """Watchlist key for a scanned barcode: GTIN-14 when it is one."""
    return to_gtin14(code) or code


STOCK_UP_MIN_CHAINS = 3       # full stock-up list: sold by this store and at least 2 other chains


def stock_up_all(market: Market) -> list[dict]:
    """Every long-lasting product on a real promotion (>= 20% off) at one of the user's
    stores that leaves it no pricier than at their other stores; one row per barcode
    (its cheapest store), and identical rows of one store (sizes of the same diapers)
    folded into one. Widely sold products first, then the bigger saving."""
    best: dict[str, tuple[Listing, str, int]] = {}
    for key in market.stores:
        for lst in market.listings.get(key, {}).values():
            offer = lst.best_offer
            if offer is None or not lst.gtin or not lst.regular or market.is_suspect(lst):
                continue
            if 1 - lst.effective / normal_price(market, lst) < STOCK_UP_MIN_OFF:
                continue
            cat = categories.category(lst.name, lst.is_weighted)
            if cat not in categories.LONG_LASTING:
                continue
            others = [o for o in market.by_gtin.get(lst.gtin, [])
                      if o.chain != lst.chain and not market.is_suspect(o)]
            chains = len({o.chain for o in others}) + 1
            if chains < STOCK_UP_MIN_CHAINS or lst.effective > min(o.effective for o in others) + 0.005:
                continue
            if lst.gtin not in best or lst.effective < best[lst.gtin][0].effective:
                best[lst.gtin] = (lst, cat, chains)
    rows: dict[tuple, dict] = {}
    for lst, cat, chains in best.values():
        fold = (lst.chain, lst.store_id, lst.name, round(lst.effective, 2))
        if fold in rows:
            rows[fold]["variants"] += 1
            continue
        o = lst.best_offer
        rows[fold] = {"product": lst.gtin, "name": lst.name, "gtin": lst.gtin, "item_code": lst.item_code,
                      "chain": lst.chain, "store_id": lst.store_id, "store": market.labels.get((lst.chain, lst.store_id)),
                      "price": lst.effective, "regular": normal_price(market, lst), "shelf": lst.regular,
                      "offer": o.to_dict(),
                      "off_pct": round(100 * (1 - lst.effective / normal_price(market, lst)), 1), "ends": o.ends,
                      "buy_qty": o.buy_qty, "category": cat, "chains": chains, "variants": 1}
    return sorted(rows.values(), key=lambda r: (-min(r["chains"], 5), -(r["regular"] - r["price"])))

