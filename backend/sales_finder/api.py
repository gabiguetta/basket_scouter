"""HTTP API for the Android app.

  GET /health
  GET /stores                                   stores we have data for, with freshness
  GET /scan/{barcode}?stores=chain:id,...       product scan: prices + deals at each store
  GET /stores/{chain}/{store_id}/deals          notable deals at one store
  GET /stores/{chain}/{store_id}/best-value     generic mode: well below the nearby average
  GET /overview?stores=...                      generic home: price index + top picks per store
  POST /receipts?stores=...  (multipart image)  receipt photo(s) -> same basket at the other stores
  GET /alerts?stores=...                        products this user buys, on a deal at their stores
  PUT|DELETE /watchlist/{barcode}               "I buy this" marks, included in alerts
  GET /my-products, DELETE /my-products/{key}   what alerts cover (receipts + marks)
  GET /receipts, GET|DELETE /receipts/{id}      this user's receipts: lines as read + comparison
  PATCH /receipts/{id}/lines/{n}?excluded=      drop (or restore) a misread line
  GET /products/search?q=                       find a product by name
  GET|POST|DELETE /hidden, GET /hidden/preview  what the user doesn't want in the deal lists

Per-user requests carry X-Device-Id: an anonymous id the app generates.

`stores` lets the app restrict results to the user's favorite stores.
The barcode is taken as the scanner returns it (EAN-13, UPC-A, EAN-8,
GTIN-14, with or without leading zeros).

Run: python -m sales_finder serve [--host 0.0.0.0 --port 8000]
"""

from __future__ import annotations

from datetime import datetime

from collections import Counter

import json
import logging
import threading
import time

from fastapi.responses import JSONResponse
from typing import Literal

from fastapi import Depends, FastAPI, File, Header, HTTPException, Query, UploadFile
from pydantic import BaseModel, Field

from . import catalog, history, household, search, shopping
from .config import DATA_DIR, TargetStore, load_targets
from .db import connect
from .deals import Market, lookup_barcode
from .load import norm_store

app = FastAPI(title="sales_finder", version="0.1.0")


@app.exception_handler(OverflowError)
def _no_such_id(request, exc):      # an id larger than SQLite holds: nothing has it
    return JSONResponse({"detail": "not found"}, status_code=404)

log = logging.getLogger(__name__)

# --- warming ---------------------------------------------------------------------------
# Building a Market and the home-screen answers takes several seconds, and happens again
# whenever new prices load (twice a day). So the app's first request after that doesn't
# wait, a background thread redoes the recently asked home-screen requests as soon as the
# data changes (and at server start).

WARM_FILE = DATA_DIR / "warm.json"
WARM_DAYS = 7
_recent: dict[tuple, float] = {}


def _load_recent() -> None:
    try:
        for kind, stores, extra, ts in json.loads(WARM_FILE.read_text(encoding="utf-8")):
            _recent[(kind, stores, extra)] = ts
    except (OSError, ValueError):
        pass


def _remember(kind: str, stores: str | None, extra) -> None:
    key = (kind, stores, extra)
    new = key not in _recent
    _recent[key] = time.time()
    if new:   # persisted so a restart knows what to warm; rare, only for new combinations
        try:
            WARM_FILE.write_text(json.dumps([[*k, t] for k, t in _recent.items()]), encoding="utf-8")
        except OSError:
            pass


def _warm_once() -> None:
    cutoff = time.time() - WARM_DAYS * 86400
    jobs = [k for k, t in list(_recent.items()) if t >= cutoff] or [("overview", None, 0)]
    for kind, stores, extra in jobs:
        try:
            if kind == "overview":
                overview(stores, per_store=extra)
                search.search(market_for(stores), "חלב", [], 1)   # builds the search index
            elif kind == "alerts":
                get_alerts(stores, device=extra)
        except Exception as e:  # noqa: BLE001 - e.g. a store since removed: skip it
            log.info("warm %s %s: %s", kind, stores, e)


def _warm_loop() -> None:
    seen = None
    while True:
        try:
            version = _data_version()
            if version != seen:
                started = time.time()
                _warm_once()
                seen = version
                log.info("warmed %d requests in %.1fs", len(_recent) or 1, time.time() - started)
        except Exception as e:  # noqa: BLE001
            log.warning("warming failed: %s", e)
        time.sleep(60)


@app.on_event("startup")
def _start_warming() -> None:
    _load_recent()
    threading.Thread(target=_warm_loop, name="warm", daemon=True).start()

# Guards the Market cache and DB writes. Re-entrant: a request holding it may
# build a Market (which takes it too).
_lock = threading.RLock()
_cache: dict[tuple, tuple[str, Market]] = {}


_edge: tuple[str, str, str] = ("", "", "")     # (minute, snapshots, last offer start/end that passed)


def _data_version(now: datetime | None = None) -> str:
    """Changes when prices are loaded and when an offer starts or ends in between (most end at 23:59:
    without this, last night's sales would show until the morning's files)."""
    global _edge
    at = now or datetime.now()
    conn = connect()
    try:
        snaps = conn.execute("SELECT COALESCE(MAX(taken_at), '') || COUNT(*) FROM snapshots").fetchone()[0]
        minute = at.isoformat(sep=" ", timespec="minutes")
        if _edge[:2] != (minute, snaps):
            t = at.isoformat(sep=" ", timespec="seconds")
            last = conn.execute("SELECT COALESCE((SELECT MAX(end_time) FROM promotions WHERE end_time < ?), '') || '|' ||"
                                " COALESCE((SELECT MAX(start_time) FROM promotions WHERE start_time <= ?), '')", (t, t)).fetchone()[0]
            _edge = (minute, snaps, last)
        return f"{snaps}|{at:%Y-%m-%d}|{_edge[2]}"
    finally:
        conn.close()


def _targets(stores: str | None) -> list[TargetStore]:
    targets = load_targets()
    if not stores:
        return targets
    wanted = set()
    for part in stores.split(","):
        chain, _, sid = part.strip().partition(":")
        if not sid:
            raise HTTPException(400, f"bad store {part!r}: expected chain:store_id")
        wanted.add((chain, norm_store(sid)))
    picked = [t for t in targets if (t.chain, norm_store(t.store_id)) in wanted]
    unknown = wanted - {(t.chain, norm_store(t.store_id)) for t in picked}
    if unknown and not picked:
        raise HTTPException(404, f"unknown stores: {sorted(unknown)}")
    return picked


def market_for(stores: str | None) -> Market:
    """A Market per store selection, rebuilt when new snapshots are loaded."""
    targets = _targets(stores)
    key = tuple(sorted((t.chain, norm_store(t.store_id)) for t in targets))
    version = _data_version()
    with _lock:
        hit = _cache.get(key)
        if hit and hit[0] == version:
            return hit[1]
        # A Market is read-only after construction; it keeps its own connection.
        market = Market(connect(check_same_thread=False), stores=targets)
        if len(_cache) > 32:
            _cache.clear()
        _cache[key] = (version, market)
        return market


@app.get("/health")
def health() -> dict:
    return {"ok": True, "data_version": _data_version()}


def _store_row(t: TargetStore, m: Market) -> dict:
    key = (t.chain, norm_store(t.store_id))
    loading = catalog.status.get(key)
    has_prices = key in m.price_snapshot
    branch = catalog.find(t.chain, t.store_id)
    return {
        "chain": t.chain,
        "store_id": key[1],
        "label": t.label,
        # For the app to place the store on the map (it geocodes on the phone).
        "address": t.address or (branch.address if branch else None),
        "city": t.city or (branch.city if branch else None),
        "online": bool(branch and branch.online) or t.chain == "victory",
        "prices_as_of": m.price_snapshot.get(key),
        "promos_as_of": m.promo_snapshot.get(key),
        "stale": key in m.stale and has_prices,
        # loading: prices are being downloaded for a store just added; failed: that download failed
        "status": "ready" if has_prices else ("failed" if loading == "failed" else "loading" if loading else "missing"),
    }


@app.get("/stores")
def stores() -> list[dict]:
    m = market_for(None)
    return [_store_row(t, m) for t in load_targets()]


def _phone(device: str | None = Header(None, alias="X-Device-Id", max_length=64,
                                       description="anonymous id the app generates")) -> str | None:
    """A household's id isn't a phone's: nobody may pass as the household itself."""
    if device and device.startswith("hh-"):
        raise HTTPException(400, "bad device id")
    return device


RawDevice = Depends(_phone)
_owners: dict[str, str] = {}     # phone -> whose data it sees (its household's, or its own)


def _owner_of(device: str | None = RawDevice) -> str | None:
    """Per-user data is stored under the household's id once a phone joins one."""
    if not device:
        return None
    if device not in _owners:
        with _lock:      # read and remembered together, or a join in between would be forgotten
            _owners[device] = owner = _with_conn(lambda c: household.owner(c, device))
        return owner
    return _owners.get(device) or _with_conn(lambda c: household.owner(c, device))


Device = Depends(_owner_of)


@app.get("/household")
def household_status(device: str | None = RawDevice) -> dict:
    """Is this phone sharing with others, and the shared store list."""
    dev = _device(device)
    return _with_conn(lambda c: household.status(c, dev))


@app.post("/household/invite")
def household_invite(device: str | None = RawDevice) -> dict:
    """A 6-digit code, valid 15 minutes, for another phone to join this one's household."""
    dev = _device(device)
    result = _db_write(lambda c: household.invite(c, dev))
    _owners.pop(dev, None)
    return result


class JoinRequest(BaseModel):
    code: str
    stores: list[str] | None = None    # the joining phone's stores, added to the shared list


@app.post("/household/join")
def household_join(req: JoinRequest, device: str | None = RawDevice) -> dict:
    dev = _device(device)
    try:
        result = _db_write(lambda c: household.join(c, dev, req.code.strip(), req.stores))
    except household.TooManyTries as e:
        raise HTTPException(429, str(e)) from e
    except household.HouseholdError as e:
        raise HTTPException(409 if "already" in str(e) else 404, str(e)) from e
    _owners.pop(dev, None)
    return result


@app.post("/household/leave")
def household_leave(device: str | None = RawDevice) -> dict:
    """Stop sharing: this phone keeps a copy of everything shared so far."""
    dev = _device(device)
    result = _db_write(lambda c: household.leave(c, dev))
    _owners.pop(dev, None)
    return result


@app.put("/household/stores")
def household_stores(stores: list[str], device: str | None = RawDevice) -> dict:
    dev = _device(device)
    try:
        return _db_write(lambda c: household.set_stores(c, dev, stores))
    except household.HouseholdError as e:
        raise HTTPException(409, str(e)) from e


def _usual_store_row(c, dev: str) -> dict:
    key = search.usual_store(c, dev)
    return {"store": f"{key[0]}:{key[1]}" if key else None, "chosen": search.named_store(c, dev) is not None}


@app.get("/usual-store")
def get_usual_store(device: str | None = Device) -> dict:
    """The store they usually go to: the one they chose, else the one on most receipts."""
    dev = _device(device)
    return _with_conn(lambda c: _usual_store_row(c, dev))


class UsualStore(BaseModel):
    store: str | None = Field(None, max_length=80)      # "chain:store_id"; null: by the receipts


@app.put("/usual-store")
def set_usual_store(req: UsualStore, device: str | None = Device) -> dict:
    dev = _device(device)
    key = None
    if req.store:
        chain, _, store_id = req.store.partition(":")
        key = (chain, norm_store(store_id))
        if key not in {(t.chain, norm_store(t.store_id)) for t in load_targets()}:
            raise HTTPException(404, "unknown store")
    def put(c):
        search.name_store(c, dev, key)
        return _usual_store_row(c, dev)
    return _db_write(put)


@app.get("/stores/catalog")
def stores_catalog(q: str = Query(..., min_length=2, max_length=60)) -> list[dict]:
    """Branches of every chain that publishes prices, to pick a store to add."""
    collected = {(t.chain, norm_store(t.store_id)) for t in load_targets()}
    return catalog.search(q, collected)


@app.delete("/stores/{chain}/{store_id}")
def remove_store(chain: str, store_id: str, device: str | None = Device) -> dict:
    """The app removes a store from the user's list itself; this also stops collecting
    it if this device is the one that added it."""
    return {"stopped_collecting": _db_write(lambda c: catalog.remove_store(c, chain, store_id, device))}


@app.post("/stores/{chain}/{store_id}")
def add_store(chain: str, store_id: str, device: str | None = Device) -> dict:
    """Start collecting a branch from the catalog; its prices load in the background."""
    branch = catalog.find(chain, store_id)
    if branch is None:
        raise HTTPException(404, "unknown store")
    key = (branch.chain, norm_store(branch.store_id))
    existing = next((t for t in load_targets() if (t.chain, norm_store(t.store_id)) == key), None)
    target = existing or _db_write(lambda c: catalog.add_store(c, branch, device))
    m = market_for(None)
    if key not in m.price_snapshot:
        catalog.ingest_async(target)
    return _store_row(target, m)


def _db_write(fn):
    with _lock:
        conn = connect()
        try:
            return fn(conn)
        finally:
            conn.close()


@app.get("/scan/{barcode}")
def scan(barcode: str, stores: str | None = Query(None, description="chain:store_id,..."),
         device: str | None = Device) -> dict:
    market = market_for(stores)
    result = lookup_barcode(market, barcode)
    code = (result.get("barcode") or {}).get("gtin")
    if device and code:
        result["watched"] = _db_write(lambda c: c.execute(
            "SELECT 1 FROM watchlist WHERE device_id = ? AND product = ?", (device, code)).fetchone() is not None)
    if device:
        _personalize(result, market, device, lambda u: u.chain is None and u.code == code)
    return result


def _personalize(result: dict, market: Market, owner: str, is_this) -> None:
    """Add what the household paid for it last time, and its usual (habit) store."""
    from . import personal

    def read(c):
        usual = next((u for u in personal.usual_products(c, owner) if is_this(u)), None)
        return usual, search.usual_store(c, owner)
    usual, habit = _with_conn(read)
    if usual and usual.last_paid:
        result["paid"] = {"price": usual.last_paid, "date": (usual.last_bought or "")[:10] or None}
    if habit and habit in market.labels:
        result["usual_store"] = {"chain": habit[0], "store_id": habit[1], "store": market.labels[habit]}


@app.get("/search")
def search_prices(q: str = Query(..., min_length=1, max_length=60),
                  stores: str | None = Query(None, description="chain:store_id,..."),
                  limit: int = Query(30, ge=1, le=60), device: str | None = Device) -> list[dict]:
    """As-you-type price lookup by name: each product's cheapest price at the user's stores.
    Looks only; nothing is added to the list or to "my products"."""
    from . import personal
    market = market_for(stores)
    usual = _with_conn(lambda c: personal.usual_products(c, device)) if device else []
    return search.search(market, q, usual, limit)


@app.get("/lookup/name")
def lookup_by_name(key: str = Query(..., min_length=2, max_length=80),
                   stores: str | None = Query(None, description="chain:store_id,..."),
                   device: str | None = Device) -> dict:
    """The product page for a search result sold without a barcode (produce: "עגבניות|1")."""
    market = market_for(stores)
    result = search.lookup_name(market, key)
    if device:
        codes = {(s["chain"], s["item_code"]) for s in result["stores"]}
        _personalize(result, market, device, lambda u: u.chain is not None and (u.chain, u.code) in codes)
    return result


@app.get("/alerts")
def get_alerts(stores: str | None = Query(None, description="chain:store_id,..."),
               device: str | None = Device) -> dict:
    """Products this user buys that are cheaper at one of their stores than at the others, or
    on a big promotion. Without purchase history: deals on staples."""
    from . import personal

    market, everywhere = market_for(stores), market_for(None)
    _remember("alerts", stores, device)
    memo_key = ("alerts", device)
    with _lock:
        conn = connect()
        try:
            version = history.personal_version(conn, device)
            hit = market.memo.get(memo_key)
            if hit and hit[0] == version:
                return hit[1]
            result = personal.alerts(conn, everywhere, market, device)
        finally:
            conn.close()
        market.memo[memo_key] = (version, result)
    return result


@app.get("/home")
def get_home(stores: str | None = Query(None, description="chain:store_id,..."),
             device: str | None = Device) -> dict:
    """Alerts plus the top of the stock-up list and its size, for the home screen."""
    result = get_alerts(stores, device)
    rows = _stock_up_rows(market_for(stores), result, _hidden(device))
    return {**result, "stock_up": rows[:5], "stock_up_total": len(rows)}


def _stock_up_rows(market: Market, alerts_result: dict, hidden=None) -> list[dict]:
    """The user's own stock-up products first, then every other one at their stores."""
    from . import personal

    picks = personal.stock_up_picks(alerts_result["stores"], top=10**6)
    with _lock:
        everything = market.memo.get(("stock_up_all",))
        if everything is None:
            everything = market.memo[("stock_up_all",)] = personal.stock_up_all(market)
    mine = [{**p, "yours": True, "variants": 1, "chains": 0} for p in picks]
    seen = {p["gtin"] for p in mine if p.get("gtin")} | {p["product"] for p in mine}
    return mine + [{**r, "yours": False} for r in everything
                   if r["gtin"] not in seen and not (hidden and hidden.row(r))]


@app.get("/stock-up")
def get_stock_up(stores: str | None = Query(None, description="chain:store_id,..."),
                 category: str | None = None, offset: int = Query(0, ge=0), limit: int = Query(30, ge=1, le=200),
                 device: str | None = Device) -> dict:
    """Everything worth stocking up on now at the user's stores: their own products first,
    then long-lasting products on a big promotion that leaves the store cheapest."""
    from . import categories, personal

    rows = _stock_up_rows(market_for(stores), get_alerts(stores, device), _hidden(device))
    counts = Counter(r["category"] for r in rows)
    chips = [{"id": c, "label": categories.LABELS.get(c, c), "count": n} for c, n in counts.most_common()]
    if category:
        rows = [r for r in rows if r["category"] == category]
    return {"total": len(rows), "categories": chips, "items": rows[offset:offset + limit],
            "stale_stores": market_for(stores).not_compared()}


# --- hiding products from the deal lists -------------------------------------------------

def _hidden(device: str | None):
    """The user's Hidden rules, cached until their rules, receipts or marked products change."""
    from . import hidden

    if not device:
        return None
    def run(c):
        version = history.personal_version(c, device)
        hit = _hidden_cache.get(device)
        if not hit or hit[0] != version:
            hit = _hidden_cache[device] = (version, hidden.load(c, device))
        return hit[1]
    return _with_conn(run)


_hidden_cache: dict[str, tuple[str, object]] = {}


def _listed_now(market: Market) -> dict[str, str]:
    """Everything in the deal lists of these stores, before hiding: product id -> name."""
    from . import hidden, personal

    if ("listed_now",) not in market.memo:
        found = {}
        for key in market.stores:
            for l, _ in market._ranked(key, "cheaper"):
                found.setdefault(hidden.product_id(l.chain, l.item_code, l.gtin), l.name or "")
        for r in personal.stock_up_all(market):
            found.setdefault(r["gtin"], r["name"] or "")
        market.memo[("listed_now",)] = found
    return market.memo[("listed_now",)]


class HideRequest(BaseModel):
    kind: Literal["product", "words"]
    value: str = Field(min_length=1, max_length=200)       # a product id, or words from a name
    name: str | None = Field(None, max_length=200)


@app.get("/hidden")
def get_hidden(device: str | None = Device) -> list[dict]:
    """What the user hid from the deal lists, newest first."""
    from . import hidden

    return [dict(r) for r in _with_conn(lambda c: hidden.rows(c, _device(device)))]


@app.get("/hidden/preview")
def preview_hidden(words: str = Query(min_length=1, max_length=200), stores: str | None = Query(None),
                   device: str | None = Device) -> dict:
    """Which products a word rule would take out of the lists now, and which it leaves in
    because the user buys them. Shown before hiding, so nothing disappears by surprise."""
    from . import hidden, personal

    rule = hidden.words_of(words)
    if not rule:
        return {"words": [], "total": 0, "names": [], "kept": []}
    dev = _device(device)
    now = _hidden(dev)
    bought = {p.key for p in _with_conn(lambda c: personal.usual_products(c, dev))}
    gone, kept = set(), set()
    for pid, name in _listed_now(market_for(stores)).items():
        if set(rule) <= set(hidden.words_of(name)) and not now.product(pid, name=name):
            (kept if pid in bought else gone).add(name)
    return {"words": list(rule), "total": len(gone), "names": sorted(gone), "kept": sorted(kept)}


@app.post("/hidden")
def add_hidden(req: HideRequest, device: str | None = Device) -> dict:
    from . import hidden

    try:
        value = _with_conn(lambda c: hidden.hide(c, _device(device), req.kind, req.value, req.name))
    except ValueError as e:
        raise HTTPException(422, str(e))
    return {"kind": req.kind, "value": value}


@app.delete("/hidden")
def restore_hidden(kind: Literal["product", "words"] | None = None, value: str | None = None,
                   device: str | None = Device) -> dict:
    """Show again: one rule (kind and value), or everything."""
    from . import hidden

    if (kind is None) != (value is None):
        raise HTTPException(422, "give both kind and value, or neither to restore everything")
    return {"restored": _with_conn(lambda c: hidden.restore(c, _device(device), kind, value))}


@app.put("/watchlist/{barcode}")
def watch(barcode: str, device: str | None = Device) -> dict:
    """Mark a product "I buy this": it is then covered by the user's alerts."""
    from datetime import datetime

    from .deals import normalize_barcode

    if not device:
        raise HTTPException(400, "X-Device-Id header required")
    norm = normalize_barcode(barcode)
    code = norm["gtin"] if norm["kind"] == "gtin" else None   # in-store codes differ per store
    if not code:
        raise HTTPException(400, f"not a product barcode: {barcode}")
    def put(conn):
        name = conn.execute("SELECT name FROM items WHERE gtin = ? AND name IS NOT NULL LIMIT 1", (code,)).fetchone()
        with conn:
            conn.execute("INSERT OR IGNORE INTO watchlist VALUES (?,?,?,?)",
                         (device, code, name[0] if name else None, datetime.now().isoformat(sep=" ", timespec="seconds")))
            conn.execute("DELETE FROM hidden_products WHERE device_id = ? AND product = ?", (device, code))
    _db_write(put)
    return {"product": code, "watched": True}


@app.delete("/watchlist/{barcode}")
def unwatch(barcode: str, device: str | None = Device) -> dict:
    from .deals import normalize_barcode

    if not device:
        raise HTTPException(400, "X-Device-Id header required")
    code = normalize_barcode(barcode)["gtin"] or barcode
    def delete(conn):
        with conn:
            conn.execute("DELETE FROM watchlist WHERE device_id = ? AND product = ?", (device, code))
    _db_write(delete)
    return {"product": code, "watched": False}


def _store_market(chain: str, store_id: str, stores: str | None) -> tuple[Market, tuple[str, str]]:
    """The Market of the user's stores (comparisons are against those), including this one."""
    key = (chain, norm_store(store_id))
    if stores and f"{chain}:{key[1]}" not in {p.strip() for p in stores.split(",")}:
        stores = f"{stores},{chain}:{key[1]}"
    m = market_for(stores)
    if key not in m.labels:
        raise HTTPException(404, f"unknown store {chain}:{store_id}")
    return m, key


@app.get("/stores/{chain}/{store_id}/cheaper")
def store_cheaper(
    chain: str,
    store_id: str,
    stores: str | None = Query(None, description="the user's stores, chain:store_id,... (compare against these)"),
    limit: int = Query(30, ge=1, le=500),
    offset: int = Query(0, ge=0),
    category: str | None = Query(None, description="a category id from /categories"),
    q: str | None = Query(None, max_length=100, description="only products with these words in their name"),
    device: str | None = Device,
) -> list[dict]:
    """What this store sells for at least ₪1 less than the user's other stores, on sale or not. Best first."""
    from .search import name_filter

    m, key = _store_market(chain, store_id, stores)
    return m.cheaper(key, limit=limit, offset=offset, category=category, hidden=_hidden(device), named=name_filter(q))


# /deals and /best-value: the same list in two parts, for older app versions with two tabs.
@app.get("/stores/{chain}/{store_id}/deals")
def store_deals(
    chain: str,
    store_id: str,
    stores: str | None = Query(None, description="the user's stores, chain:store_id,... (compare against these)"),
    limit: int = Query(30, ge=1, le=500),
    offset: int = Query(0, ge=0),
    category: str | None = Query(None, description="a category id from /categories"),
    device: str | None = Device,
) -> list[dict]:
    """The part of /cheaper that is on sale."""
    m, key = _store_market(chain, store_id, stores)
    return m.store_deals(key, limit=limit, offset=offset, category=category, hidden=_hidden(device))


@app.get("/stores/{chain}/{store_id}/best-value")
def best_value(
    chain: str,
    store_id: str,
    stores: str | None = Query(None, description="the user's stores, chain:store_id,... (compare against these)"),
    limit: int = Query(30, ge=1, le=500),
    offset: int = Query(0, ge=0),
    category: str | None = Query(None, description="a category id from /categories"),
    device: str | None = Device,
) -> list[dict]:
    """The part of /cheaper that isn't on sale."""
    m, key = _store_market(chain, store_id, stores)
    return m.best_value(key, limit=limit, offset=offset, category=category, hidden=_hidden(device))


@app.get("/stores/{chain}/{store_id}/categories")
def store_categories(chain: str, store_id: str, kind: str = Query("cheaper", pattern="^(cheaper|sale|value)$"),
                     stores: str | None = Query(None), device: str | None = Device) -> list[dict]:
    """Filter chips for a store's list."""
    m, key = _store_market(chain, store_id, stores)
    return m.category_counts(key, kind, _hidden(device))


@app.get("/overview")
def overview(stores: str | None = Query(None, description="chain:store_id,..."),
             per_store: int = Query(10, ge=0, le=100)) -> dict:
    """Generic-mode home screen for the user's stores.

    per_store=0: only the price index and the store list (what the home screen shows)."""
    m = market_for(stores)
    _remember("overview", stores, per_store)
    memo_key = ("overview", per_store)
    if memo_key not in m.memo:
        m.memo[memo_key] = _overview(m, per_store)
    return m.memo[memo_key]


def _overview(m: Market, per_store: int) -> dict:
    return {
        "price_index": m.price_index(),
        "stores": [
            {
                "chain": k[0],
                "store_id": k[1],
                "store": m.labels.get(k),
                "deals": m.store_deals(k, limit=per_store) if per_store else [],
                "best_value": m.best_value(k, limit=per_store) if per_store else [],
            }
            for k in m.stores
        ],
        "stale_stores": [{"chain": c, "store_id": s} for c, s in m.stale],
    }


MAX_RECEIPT_BYTES = 15 * 1024 * 1024
MAX_RECEIPT_PHOTOS = 6


@app.post("/receipts")
def upload_receipt(
    image: list[UploadFile] = File(..., description="one photo, or several of a long receipt, top to bottom; or a PDF"),
    stores: str | None = Query(None, description="stores to compare with: chain:store_id,..."),
    store: str | None = Query(None, description="the receipt's store, if the app already knows it"),
    device: str | None = Device,
) -> dict:
    """OCR a receipt photo, identify the store, and price the same basket elsewhere.

    The receipt's own store is always considered when identifying it, even if
    it is not among the user's favorites.
    """
    from . import receipt as rc

    if len(image) > MAX_RECEIPT_PHOTOS:
        raise HTTPException(413, f"at most {MAX_RECEIPT_PHOTOS} photos per receipt")
    parts = []
    for upload in image:
        data = upload.file.read(MAX_RECEIPT_BYTES + 1)
        if len(data) > MAX_RECEIPT_BYTES:
            raise HTTPException(413, "image too large")
        try:
            parts += _read_receipt_file(data)
        except rc.UnreadableImage as e:
            raise HTTPException(422, str(e)) from e
    parsed = rc.merge_parts(parts)
    if not parsed.lines:
        raise HTTPException(422, "no receipt lines found: retake the photo flat and in focus")

    everywhere = market_for(None)
    key = None
    if store:
        chain, _, sid = store.partition(":")
        key = (chain, norm_store(sid))
        if key not in everywhere.labels:
            raise HTTPException(404, f"unknown store {store}")
    else:
        key, _ = rc.identify_store(everywhere, parsed)
    if key is None:
        return rc.analyze(everywhere, parsed)  # error payload with the parse, so the app can ask
    rc.use_file_codes(everywhere, parsed, key)

    selection = _with_store(stores, key)       # built before taking the DB lock: it is slow
    if not device:   # nothing to save it under: compare only
        result = rc.analyze(selection, parsed, key)
        result["completeness"] = parsed.completeness()
        return result
    with _lock:
        conn = connect()
        try:
            rid, earlier = rc.save(conn, parsed, key, device)
            result = history.receipt_detail(conn, device, rid, everywhere, selection)
        finally:
            conn.close()
    result["new_receipt"] = earlier is None
    # Photographed before: the app says so (and whether this copy replaced the saved one).
    result["duplicate_of"] = earlier
    result["completeness"] = parsed.completeness()
    if earlier and not earlier["replaced"] and earlier["saved_complete"]:
        # A worse copy of a receipt already saved in full: the result shows the saved
        # copy, so there's nothing to retake or add.
        result["completeness"] = None
    return result


def _read_receipt_file(data: bytes) -> list:
    """A photo, or a PDF (an online shop's invoice: its text is read exactly; a scan is OCR'd)."""
    from . import invoice, receipt as rc

    if not invoice.is_pdf(data):
        return [rc.parse_boxes(rc.ocr_image(data))]
    try:
        boxes = invoice.pdf_boxes(data)
    except Exception as e:   # damaged or password-protected
        raise HTTPException(422, f"cannot read the PDF: {e}") from e
    if boxes is None:
        return [rc.parse_boxes(rc.ocr_image(img)) for img in invoice.render_pdf(data)]
    return [invoice.parse_table(boxes) or rc.parse_boxes(boxes)]


def _with_store(stores: str | None, key) -> Market:
    """The user's stores plus the receipt's own (to look its items up)."""
    if not stores:
        return market_for(None)
    return market_for(",".join(sorted(set(stores.split(",")) | {f"{key[0]}:{key[1]}"})))


def _device(device: str | None) -> str:
    if not device:
        raise HTTPException(400, "X-Device-Id header required")
    return device


def _with_conn(fn):
    with _lock:
        conn = connect()
        try:
            return fn(conn)
        except history.NotFound as e:
            raise HTTPException(404, f"not found: {e}")
        finally:
            conn.close()


@app.get("/receipts")
def list_receipts(device: str | None = Device) -> list[dict]:
    """This user's saved receipts, newest first."""
    labels = market_for(None).labels
    return _with_conn(lambda c: history.list_receipts(c, _device(device), labels))


@app.get("/receipts/{rid}")
def get_receipt(rid: int, stores: str | None = Query(None), device: str | None = Device) -> dict:
    """A saved receipt: its lines as read, and the comparison over the lines kept."""
    dev = _device(device)
    everywhere = market_for(None)
    key = _with_conn(lambda c: history.receipt_store(c, dev, rid))
    market = _with_store(stores, key) if key in everywhere.labels else None
    return _with_conn(lambda c: history.receipt_detail(c, dev, rid, everywhere, market))


@app.patch("/receipts/{rid}/lines/{line_no}")
def set_receipt_line(rid: int, line_no: int, excluded: bool = Query(...), device: str | None = Device) -> dict:
    """Remove a misread line (excluded=true) or bring it back: it then leaves (or
    rejoins) the comparison and the user's products."""
    _with_conn(lambda c: history.set_line_excluded(c, _device(device), rid, line_no, excluded))
    return {"receipt_id": rid, "line_no": line_no, "excluded": excluded}


@app.delete("/receipts/{rid}")
def delete_receipt(rid: int, device: str | None = Device) -> dict:
    _with_conn(lambda c: history.delete_receipt(c, _device(device), rid))
    return {"receipt_id": rid, "deleted": True}


@app.get("/summary")
def month_summary(month: str | None = Query(None, pattern=r"^\d{4}-\d{2}$", description="YYYY-MM; default: this month"),
                  stores: str | None = Query(None), device: str | None = Device) -> dict:
    """The month's receipts: spent, and what the same items cost at the user's other stores."""
    from datetime import date
    dev = _device(device)
    everywhere = market_for(None)
    return _with_conn(lambda c: history.month_summary(c, dev, month or date.today().strftime("%Y-%m"), everywhere,
                                                       lambda key: _with_store(stores, key)))


# --- shopping list (shared by the household) -------------------------------------------

class ListAdd(BaseModel):
    texts: list[str]                      # one item each; free text, nothing has to match a product
    product: str | None = None            # a GTIN, when added from a product page or a suggestion
    product_name: str | None = None


class ListSync(BaseModel):
    ops: list[dict] = Field(default=[], max_length=500)     # see shopping.sync


class ListChange(BaseModel):
    text: str | None = None
    checked: bool | None = None
    product: str | None = None
    product_name: str | None = None
    qty: int | None = None
    unlink: bool = False


def _usual(conn, owner: str) -> list[tuple[str, str | None, int]]:
    from . import personal
    return [(p.name, p.code if p.chain is None else None, p.times) for p in personal.usual_products(conn, owner) if p.name]


@app.get("/list")
def shopping_list(device: str | None = Device) -> dict:
    dev = _device(device)
    return _with_conn(lambda c: {"items": shopping.items(c, dev), "version": shopping.version(c, dev)})


@app.get("/list/version")
def shopping_list_version(device: str | None = Device) -> dict:
    """Cheap: the app polls it while the list is open, to show the other phone's changes."""
    dev = _device(device)
    return _with_conn(lambda c: {"version": shopping.version(c, dev)})


@app.post("/list")
def shopping_add(req: ListAdd, device: str | None = Device) -> list[dict]:
    dev = _device(device)
    return _db_write(lambda c: shopping.add(c, dev, req.texts[:100], req.product, req.product_name))


@app.post("/list/sync")
def shopping_sync(req: ListSync, device: str | None = Device) -> dict:
    """The changes a phone made since it last reached the server; answers with the current list."""
    dev = _device(device)
    return _db_write(lambda c: shopping.sync(c, dev, req.ops))


@app.patch("/list/{item_id}")
def shopping_update(item_id: int, req: ListChange, device: str | None = Device) -> dict:
    dev = _device(device)
    try:
        return _db_write(lambda c: shopping.update(c, dev, item_id, **req.model_dump()))
    except KeyError:
        raise HTTPException(404, "no such item")
    except ValueError as e:
        raise HTTPException(422, str(e)) from e


@app.delete("/list/{item_id}")
def shopping_delete(item_id: int, device: str | None = Device) -> dict:
    dev = _device(device)
    return {"deleted": _db_write(lambda c: shopping.delete(c, dev, item_id))}


@app.post("/list/clear-checked")
def shopping_clear_checked(device: str | None = Device) -> dict:
    dev = _device(device)
    return {"deleted": _db_write(lambda c: shopping.delete(c, dev, checked_only=True))}


@app.get("/list/suggest")
def shopping_suggest(q: str = Query(..., min_length=1, max_length=60), device: str | None = Device) -> list[dict]:
    """Autocomplete from what the household typed before and bought. Optional."""
    dev = _device(device)
    return _with_conn(lambda c: shopping.suggest(c, dev, q, [(n, g) for n, g, _ in _usual(c, dev)]))


@app.get("/list/plan")
def shopping_plan(stores: str | None = Query(None), device: str | None = Device,
                  pieces: bool = Query(False, description="this app shows an estimated weight for loose vegetables")) -> dict:
    """Where to buy the unchecked items: each store like for like, the best one, the household's usual
    store and the online ones marked, and what to leave for a stock-up run."""
    dev = _device(device)
    market = market_for(stores)
    list_items, usual, habit = _with_conn(lambda c: (shopping.items(c, dev), _usual(c, dev), search.usual_store(c, dev)))
    online = frozenset(k for k in market.stores
                       if k[0] == "victory" or getattr(catalog.find(k[0], k[1]), "online", False))
    return {**shopping.plan(market, list_items, usual, usual_store=habit, online=online, pieces=pieces),
            "stale_stores": market.not_compared()}


@app.get("/list/{item_id}/candidates")
def shopping_candidates(item_id: int, stores: str | None = Query(None), device: str | None = Device) -> list[dict]:
    """Products this item could mean, to tie it to one (optional)."""
    dev = _device(device)
    market = market_for(stores)
    list_items, usual = _with_conn(lambda c: (shopping.items(c, dev), _usual(c, dev)))
    item = next((i for i in list_items if i["id"] == item_id), None)
    if item is None:
        raise HTTPException(404, "no such item")
    return shopping.candidates(market, item, usual)


@app.get("/my-products")
def my_products(device: str | None = Device) -> list[dict]:
    """What alerts cover: products from this user's receipts and the ones they marked."""
    labels = market_for(None).labels
    dev = _device(device)
    def run(c):
        from . import personal
        personal.claim_orphan_receipts(c, dev)
        return history.my_products(c, dev, labels, everywhere=market_for(None))
    return _with_conn(run)


@app.delete("/my-products/{product}")
def remove_my_product(product: str, device: str | None = Device) -> dict:
    """Take a product off "my products" (also one that came from receipts)."""
    _with_conn(lambda c: history.remove_product(c, _device(device), product))
    return {"product": product, "removed": True}


@app.put("/my-products/{product}")
def restore_my_product(product: str, watch: bool = Query(False), device: str | None = Device) -> dict:
    """Undo a removal; watch=true also marks it "I buy this" (for barcodes)."""
    dev = _device(device)
    def run(c):
        history.unhide(c, dev, product)
        if watch:
            with c:
                c.execute("INSERT OR IGNORE INTO watchlist VALUES (?,?,NULL,datetime('now'))", (dev, product))
    _with_conn(run)
    return {"product": product, "removed": False}


@app.get("/products/search")
def search_products(q: str = Query(..., min_length=2, max_length=60), limit: int = Query(30, ge=1, le=100)) -> list[dict]:
    """Find a product by name, to add it to "my products" without scanning it."""
    return _with_conn(lambda c: history.search_products(c, q, limit))
