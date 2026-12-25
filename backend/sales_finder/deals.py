"""Deal scoring and barcode lookup over the loaded price data.

A product at a store is a *notable deal* when its effective price (shelf
price, or the best promotion open to all customers) is:

  1. history: at least 10% below the product's 90-day median effective
     price at that store (needs MIN_HISTORY_DAYS of data), or
  2. nearby:  below the cheapest effective price of the same barcode at
     the other chains' nearby stores.

The median uses effective prices, not shelf prices, so an item that is
"on sale" most days does not count as a deal when it is on sale again.
Members-only offers are reported, but never used for either rule.
"""

from __future__ import annotations

import math
import re
import sqlite3
import statistics
import threading
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta

from israeli_prices import to_gtin14

from . import categories
from .config import TargetStore, load_targets
from .load import maker, norm_store
from .pricing import _trigrams, Offer, is_general_club, name_similarity, needs_card, offer_conditions, offer_limits, per_unit, promo_unit_price

HISTORY_WINDOW_DAYS = 90
HISTORY_DROP = 0.10           # "10% below the 90-day median"
MIN_HISTORY_DAYS = 14         # fewer observed days -> no history verdict
NEARBY_MIN_SAVINGS = 0.10     # nearby deal needs >= 10% below the cheapest other chain (user, 2026-12-23)
STALE_AFTER_DAYS = 3          # a store whose last snapshot is older is left out
BEST_VALUE_MIN_OTHERS = 2       # vs_average (shown on a product, no longer a list rule) needs this many
# A store's "cheaper here" list (user, 2026-12-24): this store is the cheapest of the user's stores
# by at least LEAD_MIN_SAVING, on sale or not, whatever the percentage, among enough chains that
# "cheapest" means something. Ties (price-controlled milk, bread...) are never listed.
LEAD_MIN_SAVING = 1.0
# Order of a store's lists: more of the user's chains selling a product counts more than a
# bigger saving, and a product the usually-cheapest store also sells counts a bit more.
RANK_ANCHOR_BOOST = 1.2
LEAD_MIN_OTHER_CHAINS = 2       # the product is also sold by at least 2 other chains
COLLISION_MAX_NAME_SIM = 0.1  # see Market._find_code_collisions
COLLISION_PRICE_RATIO = 2.5
ABSURD = 0.15                 # under this part of the other chains' median: a data error, not a price


StoreKey = tuple[str, str]    # (chain, normalized store id)


@dataclass
class Listing:
    """One item as currently sold at one store."""

    chain: str
    store_id: str
    item_code: str
    gtin: str | None
    name: str | None
    manufacturer: str | None
    quantity: float | None
    unit_qty: str | None
    is_weighted: bool
    regular: float
    offers: list[Offer] = field(default_factory=list)

    @property
    def best_offer(self) -> Offer | None:
        general = [o for o in self.offers if not o.members_only]
        return min(general, key=lambda o: o.unit_price, default=None)

    @property
    def best_members_offer(self) -> Offer | None:
        club = [o for o in self.offers if o.members_only]
        best = min(club, key=lambda o: o.unit_price, default=None)
        if best and best.unit_price < self.effective:
            return best
        return None

    @property
    def effective(self) -> float:
        o = self.best_offer
        return o.unit_price if o else self.regular


class Market:
    """Current prices and offers at a set of stores, loaded once."""

    def __init__(self, conn: sqlite3.Connection, stores: list[TargetStore] | None = None,
                 at: datetime | None = None):
        self.conn = conn
        self._db_lock = threading.Lock()  # the API shares one Market across request threads
        self.memo: dict = {}              # per-Market response cache (a Market = one data version)
        self.at = at or datetime.now()
        targets = stores if stores is not None else load_targets()
        self.labels: dict[StoreKey, str] = {(t.chain, norm_store(t.store_id)): t.label for t in targets}
        self.price_snapshot = self._latest("price")
        stale_before = (self.at - timedelta(days=STALE_AFTER_DAYS)).isoformat(sep=" ")
        self.promo_snapshot = {k: t for k, t in self._latest("promo").items() if t >= stale_before}
        self.stores: list[StoreKey] = [
            k for k in self.labels if self.price_snapshot.get(k, "") >= stale_before
        ]
        self.stale: list[StoreKey] = [k for k in self.labels if k not in self.stores]
        self.listings: dict[StoreKey, dict[str, Listing]] = {k: {} for k in self.stores}
        self.by_gtin: dict[str, list[Listing]] = defaultdict(list)
        self._load()
        self.unreliable_units = self._find_unreliable_unit_chains()
        self.suspect = self._find_code_collisions()
        _trigrams.cache_clear()      # ~100 MB, needed only while comparing names

    def not_compared(self) -> list[dict]:
        """The user's stores whose price file stopped arriving: out of every comparison, so without
        saying so another store would be called the cheapest. since: the last prices we have."""
        return [{"chain": k[0], "store_id": k[1], "store": self.labels.get(k), "since": self.price_snapshot[k]}
                for k in self.stale if self.price_snapshot.get(k)]

    def _find_code_collisions(self) -> set[tuple[str, str, str]]:
        """Listings whose barcode probably means a different product than at the
        other chains (seen live: 7290022005210 is cumin at Rami Levy and an
        emergency light at Haviv). Flag only when the name shares almost nothing
        with every other chain's name AND the shelf price is far off theirs:
        names alone are too noisy ('לינדט אקסלנס' vs 'שוקולד מריר מעולה').
        """
        out = set()
        for group in self.by_gtin.values():
            for lst in group:
                others = [o for o in group if o.chain != lst.chain]
                if not others:
                    continue
                if len({o.chain for o in others}) >= 2 and lst.regular < ABSURD * statistics.median(o.regular for o in others):
                    out.add((lst.chain, lst.store_id, lst.item_code))
                    continue
                if max(name_similarity(lst.name, n) for n in {o.name for o in others}) >= COLLISION_MAX_NAME_SIM:
                    continue
                ratio = lst.regular / statistics.median(o.regular for o in others)
                if ratio > COLLISION_PRICE_RATIO or ratio < 1 / COLLISION_PRICE_RATIO:
                    out.add((lst.chain, lst.store_id, lst.item_code))
        return out

    def is_suspect(self, lst: Listing) -> bool:
        return (lst.chain, lst.store_id, lst.item_code) in self.suspect

    def comparable(self, lst: Listing) -> list[Listing]:
        """Same barcode at the other chains, minus probable different products."""
        if not lst.gtin or self.is_suspect(lst):
            return []
        return [o for o in self.by_gtin.get(lst.gtin, []) if o.chain != lst.chain and not self.is_suspect(o)]

    def _find_unreliable_unit_chains(self) -> set[str]:
        """Chains that stamp one unit on nearly everything (Victory: all 'קילוגרם')."""
        per_chain: dict[str, Counter] = defaultdict(Counter)
        for listings in self.listings.values():
            for lst in listings.values():
                per_chain[lst.chain][lst.unit_qty] += 1
        return {
            chain for chain, units in per_chain.items()
            if sum(units.values()) >= 500 and units.most_common(1)[0][1] / sum(units.values()) > 0.95
        }

    def size_of(self, lst: Listing) -> tuple[float | None, str | None]:
        """(quantity, unit) for a listing: majority vote across chains for barcoded
        items, else the chain's own fields unless that chain's units are junk."""
        if lst.gtin:
            votes = Counter(
                (o.quantity, o.unit_qty) for o in self.by_gtin.get(lst.gtin, [])
                if o.chain not in self.unreliable_units and o.quantity and o.unit_qty
            )
            if votes:
                return votes.most_common(1)[0][0]
        if lst.chain in self.unreliable_units:
            return None, None
        return lst.quantity, lst.unit_qty

    def _latest(self, kind: str) -> dict[StoreKey, str]:
        rows = self.conn.execute(
            "SELECT chain, store_id, MAX(taken_at) FROM snapshots WHERE kind=? GROUP BY 1, 2", (kind,)
        )
        return {(c, s): t for c, s, t in rows if (c, s) in self.labels}

    def _load(self) -> None:
        for key in self.stores:
            chain, store_id = key
            rows = self.conn.execute(
                """SELECT ph.item_code, ph.price, i.gtin, i.name, i.manufacturer, i.quantity,
                          i.unit_qty, i.is_weighted
                   FROM price_history ph
                   LEFT JOIN items i ON i.chain = ph.chain AND i.item_code = ph.item_code
                   WHERE ph.chain=? AND ph.store_id=? AND ph.last_seen=? AND ph.price > 0""",
                (chain, store_id, self.price_snapshot[key]),
            )
            listings = self.listings[key]
            for r in rows:
                lst = Listing(chain, store_id, r[0], r[2], r[3], r[4], r[5], r[6], bool(r[7]), r[1])
                listings[lst.item_code] = lst
                if lst.gtin:
                    self.by_gtin[lst.gtin].append(lst)
            self._load_offers(key, listings)

    def _load_offers(self, key: StoreKey, listings: dict[str, Listing]) -> None:
        snap = self.promo_snapshot.get(key)
        if snap is None:
            return
        now = self.at.isoformat(sep=" ")
        rows = self.conn.execute(
            """SELECT pi.item_code, p.promotion_id, p.description, p.club_id, p.is_coupon, p.end_time,
                      COALESCE(pi.reward_type, p.reward_type),
                      COALESCE(pi.min_qty, p.min_qty),
                      COALESCE(pi.discounted_price, p.discounted_price),
                      COALESCE(pi.discount_rate, p.discount_rate),
                      COALESCE(pi.min_purchase_amount, p.min_purchase_amount),
                      pi.is_gift_item
               FROM promotion_items pi
               JOIN promotions p USING (chain, store_id, promotion_id)
               WHERE p.chain=? AND p.store_id=? AND p.last_seen=?
                 -- not items the chain has since taken out of a running promotion
                 AND COALESCE(pi.last_seen, p.last_seen) >= p.last_seen
                 AND (p.start_time IS NULL OR p.start_time <= ?)
                 AND (p.end_time IS NULL OR p.end_time >= ? OR p.end_time = ?)""",
            # "until 23/12 00:00" is through the 23rd: the chains still publish those that morning
            (*key, snap, now, now, now[:10] + " 00:00:00"),
        )
        for (code, pid, desc, club, coupon, ends, rtype, qty, dprice, drate, mpa, gift) in rows:
            lst = listings.get(code)
            if lst is None:
                continue
            res = promo_unit_price(
                lst.regular, is_weighted=lst.is_weighted, reward_type=rtype, min_qty=qty,
                discounted_price=dprice, discount_rate=drate, description=desc,
                min_purchase_amount=mpa, is_gift_item=gift, is_coupon=coupon,
            )
            if res is None:
                continue
            unit, buy_qty = res
            lst.offers.append(Offer(pid, desc, unit, buy_qty, not is_general_club(club) or needs_card(desc), club, ends,
                                    offer_conditions(desc), *offer_limits(desc, buy_qty)))

    # -- rules -------------------------------------------------------------

    def nearby_verdict(self, lst: Listing, min_savings: float | None = None) -> dict | None:
        """Compare against the same barcode at the other chains' stores."""
        others = self.comparable(lst)
        if not others:
            return None
        cheapest = min(others, key=lambda o: o.effective)
        threshold = cheapest.effective * (1 - (NEARBY_MIN_SAVINGS if min_savings is None else min_savings))
        return {
            "is_deal": lst.effective < threshold,
            "cheapest_other": {
                "chain": cheapest.chain, "store_id": cheapest.store_id,
                "store": self.labels.get((cheapest.chain, cheapest.store_id)),
                "price": cheapest.effective,
            },
            "stores_compared": len(others),
            "pct_below": round(100 * (1 - lst.effective / cheapest.effective), 1),
        }

    def vs_average(self, lst: Listing) -> dict | None:
        """Generic mode: this store's price against the other chains' average."""
        others = self.comparable(lst)
        if len(others) < BEST_VALUE_MIN_OTHERS:
            return None
        avg = statistics.fmean(o.effective for o in others)
        return {
            "average_other": round(avg, 2),
            "stores_compared": len(others),
            "pct_below": round(100 * (1 - lst.effective / avg), 1),
        }

    def lead(self, lst: Listing) -> dict | None:
        """How far below the cheapest of the other chains this store sells the product.
        None when fewer than LEAD_MIN_OTHER_CHAINS other chains sell it."""
        others = self.comparable(lst)
        if len({o.chain for o in others}) < LEAD_MIN_OTHER_CHAINS:
            return None
        cheapest = min(others, key=lambda o: o.effective)
        saving = round(cheapest.effective - lst.effective, 2)
        return {
            "cheapest_other": {
                "chain": cheapest.chain, "store_id": cheapest.store_id,
                "store": self.labels.get((cheapest.chain, cheapest.store_id)),
                "price": cheapest.effective,
            },
            "other_chains": len({o.chain for o in others}),
            "saving": saving,
            "pct_below": round(100 * saving / cheapest.effective, 1),
        }

    @staticmethod
    def _on_sale(lst: Listing) -> bool:
        return lst.best_offer is not None and lst.effective < lst.regular - 1e-9

    @staticmethod
    def _rank(ld: dict) -> tuple[float, float]:
        """√saving × chains selling it (user, 2026-12-24): everyday products lead, and a big
        saving still counts, but ₪110 off a niche whisky doesn't beat ₪20 off baby formula."""
        score = math.sqrt(ld["saving"]) * ld["other_chains"]
        return (score * (RANK_ANCHOR_BOOST if ld["beats_cheapest_store"] else 1), ld["saving"])

    def _ranked(self, key: StoreKey, kind: str) -> list[tuple[Listing, dict]]:
        """A store's list, best first (see _rank): what it sells for at least LEAD_MIN_SAVING less
        than the cheapest of the user's other chains. kind: "cheaper" = all of it; "sale" / "value"
        = the part that is / isn't on sale (two tabs in app versions before 2026-12-24 evening)."""
        memo_key = ("ranked", kind, key)
        if memo_key in self.memo:
            return self.memo[memo_key]
        picks = []
        anchor = self.cheapest_store()
        anchor = anchor if anchor != key else None
        for lst in self._unique(key):
            ld = self.lead(lst)
            if ld is None or ld["saving"] < LEAD_MIN_SAVING - 1e-9:
                continue
            # Cheaper here than at the store that is usually cheapest (Rami Levy, for the
            # first user): shown on the row, and ranked a bit higher.
            ld["beats_cheapest_store"] = self.labels.get(anchor) if anchor and any(
                (o.chain, o.store_id) == anchor for o in self.comparable(lst)) else None
            picks.append((lst, ld))
        picks.sort(key=lambda t: self._rank(t[1]), reverse=True)
        self.memo[("ranked", "cheaper", key)] = picks
        self.memo[("ranked", "sale", key)] = [t for t in picks if self._on_sale(t[0])]
        self.memo[("ranked", "value", key)] = [t for t in picks if not self._on_sale(t[0])]
        return self.memo[memo_key]

    def _listed(self, key: StoreKey, kind: str, limit: int, offset: int, category: str | None = None,
                hidden=None, named=None) -> list[dict]:
        """hidden: a hidden.Hidden, the user's "don't show me this" rules.
        named: keeps only products whose name it accepts (search.name_filter)."""
        ranked = self._ranked(key, kind)
        if hidden:
            ranked = [(l, ld) for l, ld in ranked if not hidden.listing(l)]
        if category:
            ranked = [(l, ld) for l, ld in ranked if categories.category(l.name, l.is_weighted) == category]
        if named:
            ranked = [(l, ld) for l, ld in ranked if l.name and named(l.name)]
        page = ranked[offset:offset + limit]
        with self._db_lock:
            history = daily_effective_prices(self.conn, *key, [l.item_code for l, _ in page], self.at) if page else {}
        return [{**self.describe(lst, history), "lead": ld, "savings_pct": ld["pct_below"]} for lst, ld in page]

    def history_verdict(self, lst: Listing, history: dict[str, list[float]] | None = None) -> dict:
        """Compare against this store's own 90-day median effective price."""
        if history is None:
            with self._db_lock:
                history = daily_effective_prices(self.conn, lst.chain, lst.store_id, [lst.item_code], self.at)
        days = history.get(lst.item_code, [])
        if len(days) < MIN_HISTORY_DAYS:
            return {"is_deal": False, "days": len(days), "median": None, "pct_below": None,
                    "reason": f"needs {MIN_HISTORY_DAYS} days of history"}
        median = statistics.median(days)
        return {
            "is_deal": lst.effective <= median * (1 - HISTORY_DROP),
            "days": len(days),
            "median": round(median, 2),
            "pct_below": round(100 * (1 - lst.effective / median), 1),
        }

    def describe(self, lst: Listing, history: dict[str, list[float]] | None = None,
                 min_nearby_savings: float | None = None) -> dict:
        near = self.nearby_verdict(lst, min_nearby_savings)
        hist = self.history_verdict(lst, history)
        unit = per_unit(lst.effective, *self.size_of(lst), lst.is_weighted)
        best, members = lst.best_offer, lst.best_members_offer
        return {
            "chain": lst.chain,
            "store_id": lst.store_id,
            "store": self.labels.get((lst.chain, lst.store_id)),
            "item_code": lst.item_code,
            "gtin": lst.gtin,
            "name": lst.name,
            "regular_price": lst.regular,
            "effective_price": lst.effective,
            "is_weighted": lst.is_weighted,
            "unit_price": {"price": unit[0], "per": unit[1]} if unit else None,
            "offer": best.to_dict() if best else None,
            "members_offer": members.to_dict() if members else None,
            "history": hist,
            "nearby": near,
            "vs_average": self.vs_average(lst),
            "is_notable_deal": hist["is_deal"] or bool(near and near["is_deal"]),
            "possible_code_collision": self.is_suspect(lst),
            "category": categories.category(lst.name, lst.is_weighted),
        }

    def category_counts(self, key: StoreKey, kind: str, hidden=None) -> list[dict]:
        """Filter chips for a store list: categories that have items, most first."""
        counts = Counter(categories.category(l.name, l.is_weighted) for l, _ in self._ranked(key, kind)
                         if not (hidden and hidden.listing(l)))
        return [{"id": c, "label": categories.LABELS[c], "count": n}
                for c, n in counts.most_common() if c != "other"]

    def cheaper(self, key: StoreKey, limit: int = 50, offset: int = 0, category: str | None = None, hidden=None,
                named=None) -> list[dict]:
        """"Cheaper here": this store beats the user's other stores by LEAD_MIN_SAVING or more."""
        return self._listed(key, "cheaper", limit, offset, category, hidden, named)

    def store_deals(self, key: StoreKey, limit: int = 50, offset: int = 0, category: str | None = None, hidden=None) -> list[dict]:
        """The part of cheaper() that is on sale."""
        return self._listed(key, "sale", limit, offset, category, hidden)

    def _unique(self, key: StoreKey):
        """A store's listings, cheapest first, one per product (some chains list a
        product under two codes, e.g. old and new barcode)."""
        seen: set = set()
        for lst in sorted(self.listings.get(key, {}).values(), key=lambda x: x.effective):
            keys = {lst.gtin or lst.item_code, (lst.name, lst.effective)}
            if keys & seen:
                continue
            seen |= keys
            yield lst

    def best_value(self, key: StoreKey, limit: int = 50, offset: int = 0, category: str | None = None, hidden=None) -> list[dict]:
        """The part of cheaper() that isn't on sale."""
        return self._listed(key, "value", limit, offset, category, hidden)

    def cheapest_store(self) -> StoreKey | None:
        """The store with the lowest price index among this Market's stores."""
        if "cheapest_store" not in self.memo:
            rows = self.price_index()["stores"]
            self.memo["cheapest_store"] = (rows[0]["chain"], rows[0]["store_id"]) if rows else None
        return self.memo["cheapest_store"]

    def price_index(self, min_stores: int = 3) -> dict:
        """How expensive each store is, as % of the typical price.

        For every barcoded product sold at >= min_stores stores, each store's
        price is divided by that product's median price across those stores.
        A store's index is the geometric mean of its ratios: 100 = typical,
        85 = 15% cheaper. Stores are compared on what they actually sell, so a
        drugstore is not dragged into a supermarket-only basket.
        """
        # With only two favorite stores, compare on what both sell.
        min_stores = max(2, min(min_stores, len(self.stores)))
        groups: dict[str, dict[StoreKey, float]] = defaultdict(dict)
        for k in self.stores:
            for lst in self.listings.get(k, {}).values():
                if lst.gtin and not self.is_suspect(lst):
                    prev = groups[lst.gtin].get(k)
                    groups[lst.gtin][k] = lst.effective if prev is None else min(prev, lst.effective)
        logs: dict[StoreKey, list[float]] = defaultdict(list)
        for prices in groups.values():
            if len(prices) < min_stores:
                continue
            med = statistics.median(prices.values())
            for k, p in prices.items():
                logs[k].append(math.log(p / med))
        rows = [
            {"chain": k[0], "store_id": k[1], "store": self.labels.get(k),
             "index": round(100 * math.exp(statistics.fmean(v)), 1), "products": len(v)}
            for k, v in logs.items() if v
        ]
        return {"min_stores": min_stores, "stores": sorted(rows, key=lambda r: r["index"])}


# -- history ------------------------------------------------------------------

def _day(ts: str | None) -> str:
    return (ts or "")[:10]


def daily_effective_prices(conn: sqlite3.Connection, chain: str, store_id: str,
                           item_codes: list[str] | None, at: datetime) -> dict[str, list[float]]:
    """{item_code: [effective price on each observed day]} over the window.

    A day counts when the store had a price snapshot that day. The effective
    price that day is the shelf price, lowered by the best all-customers
    promotion that was both published (seen in a promo snapshot) and in its
    validity window on that day.
    """
    since = (at.date() - timedelta(days=HISTORY_WINDOW_DAYS)).isoformat()
    until = at.date().isoformat()
    days = [r[0] for r in conn.execute(
        """SELECT DISTINCT substr(taken_at, 1, 10) FROM snapshots
           WHERE chain=? AND store_id=? AND kind='price' AND substr(taken_at, 1, 10) BETWEEN ? AND ?
           ORDER BY 1""",
        (chain, store_id, since, until),
    )]
    if not days:
        return {}

    item_filter, params = "", [chain, store_id, since]
    if item_codes is not None:
        item_filter = f" AND ph.item_code IN ({','.join('?' * len(item_codes))})"
        params += item_codes

    intervals: dict[str, list[tuple[str, str, float]]] = defaultdict(list)
    weighted: dict[str, bool] = {}
    for code, price, first, last, w in conn.execute(
        f"""SELECT ph.item_code, ph.price, ph.first_seen, ph.last_seen, i.is_weighted
            FROM price_history ph LEFT JOIN items i ON i.chain=ph.chain AND i.item_code=ph.item_code
            WHERE ph.chain=? AND ph.store_id=? AND ph.last_seen >= ?{item_filter}
            ORDER BY ph.first_seen""",
        params,
    ):
        intervals[code].append((_day(first), _day(last), price))
        weighted[code] = bool(w)

    promo_filter = item_filter.replace("ph.", "pi.")
    promos: dict[str, list[tuple]] = defaultdict(list)
    for row in conn.execute(
        f"""SELECT pi.item_code, p.first_seen, MIN(p.last_seen, COALESCE(pi.last_seen, p.last_seen)), p.start_time, p.end_time, p.club_id,
                   p.is_coupon, p.description,
                   COALESCE(pi.reward_type, p.reward_type), COALESCE(pi.min_qty, p.min_qty),
                   COALESCE(pi.discounted_price, p.discounted_price),
                   COALESCE(pi.discount_rate, p.discount_rate),
                   COALESCE(pi.min_purchase_amount, p.min_purchase_amount), pi.is_gift_item
            FROM promotion_items pi JOIN promotions p USING (chain, store_id, promotion_id)
            WHERE pi.chain=? AND pi.store_id=? AND p.last_seen >= ?{promo_filter}""",
        params,
    ):
        if is_general_club(row[5]) and not needs_card(row[7]):
            promos[row[0]].append(row)

    out: dict[str, list[float]] = {}
    for code, ivs in intervals.items():
        series = []
        for d in days:
            covering = [p for f, l, p in ivs if f <= d <= l]
            if not covering:
                continue
            regular = covering[-1]
            best = regular
            for (_, p_first, p_last, start, end, _club, coupon, desc, rtype, qty, dprice, drate, mpa, gift) in promos.get(code, ()):
                if not (_day(p_first) <= d <= _day(p_last)):
                    continue
                if (start and _day(start) > d) or (end and _day(end) < d):
                    continue
                res = promo_unit_price(regular, is_weighted=weighted[code], reward_type=rtype, min_qty=qty,
                                       discounted_price=dprice, discount_rate=drate, description=desc,
                                       min_purchase_amount=mpa, is_gift_item=gift, is_coupon=coupon)
                if res and res[0] < best:
                    best = res[0]
            series.append(best)
        if series:
            out[code] = series
    return out


# -- barcode lookup -------------------------------------------------------------

_GTIN_LENGTHS = {8, 12, 13, 14}


def normalize_barcode(raw: str) -> dict:
    """Classify a scanned / OCR'd barcode string.

    kind: gtin | in_store (variable-measure label, prefix 2) | internal | invalid
    """
    digits = re.sub(r"\D", "", raw or "")
    if not digits:
        return {"kind": "invalid", "digits": "", "gtin": None, "error": "no digits"}
    gtin = to_gtin14(digits)
    if gtin is None:
        if len(digits) in _GTIN_LENGTHS:
            return {"kind": "invalid", "digits": digits, "gtin": None,
                    "error": "check digit mismatch (probably a misread)"}
        return {"kind": "internal", "digits": digits, "gtin": None}
    # EAN-13 starting with 2 (GTIN-14 "02...") is a store-printed weight/price label.
    if len(digits.lstrip("0")) == 13 and gtin.startswith("02"):
        return {"kind": "in_store", "digits": digits, "gtin": gtin}
    return {"kind": "gtin", "digits": digits, "gtin": gtin}


def lookup_barcode(market: Market, raw: str) -> dict:
    """Everything the app shows after a barcode scan."""
    code = normalize_barcode(raw)
    if code["kind"] == "invalid":
        return {"barcode": code, "found": False, "stores": []}

    matches: list[Listing] = []
    if code["gtin"]:
        matches = list(market.by_gtin.get(code["gtin"], []))
    if not matches:  # internal / in-store codes only match a chain's own item_code
        d = code["digits"]
        for listings in market.listings.values():
            lst = listings.get(d) or listings.get(d.lstrip("0"))
            if lst:
                matches.append(lst)

    stores = sorted((market.describe(m) for m in matches),
                    key=lambda s: (s["possible_code_collision"], s["effective_price"]))
    names = [m.name for m in matches if m.name and not market.is_suspect(m)] or [m.name for m in matches if m.name]
    product = None
    if matches:
        ref = max(matches, key=lambda m: len(m.name or ""))
        quantity, unit = market.size_of(ref)
        product = {
            "name": max(set(names), key=names.count) if names else None,
            "manufacturer": maker(ref.manufacturer, *(m.manufacturer for m in matches if not market.is_suspect(m))),
            "quantity": quantity,
            "unit": unit,
            "is_weighted": ref.is_weighted,
        }
    carried = {(m.chain, m.store_id) for m in matches}
    note = None
    if code["kind"] == "in_store" and not matches:
        note = "store-printed weight/price label: only the store that printed it knows this code"
    return {
        "barcode": code,
        "found": bool(matches),
        "product": product,
        "cheapest": next((s for s in stores if not s["possible_code_collision"]), None),
        "stores": stores,
        "not_carried_at": [
            {"chain": c, "store_id": s, "store": market.labels.get((c, s))}
            for c, s in market.stores if (c, s) not in carried
        ],
        "stale_stores": market.not_compared(),
        "category": categories.category(product["name"], product["is_weighted"]) if product else None,
        "note": note,
        "as_of": {f"{c}/{s}": t for (c, s), t in market.price_snapshot.items()},
    }
