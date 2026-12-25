"""Every branch the price-transparency chains publish, searchable, so users can add stores.

Branch lists come from each chain's Stores file, cached as data/stores/<chain>.json
and refreshed once a day by the collector (some chains, e.g. Rami Levy, publish it
only some days: the last good copy is kept). Most chains give the city as a
government locality code; data/cities.json (from data.gov.il) turns it into a name.

A store a user adds goes into the added_stores table; load_targets() merges it with
stores.toml, so the collector picks it up from then on. add_store() also fetches and
loads its current files at once, so it can be compared within a minute or two.
"""

from __future__ import annotations

import json
import logging
import re
import threading
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass
from datetime import datetime
from functools import lru_cache
from pathlib import Path

import israeli_prices as ilp

from .config import DATA_DIR, TargetStore

log = logging.getLogger(__name__)

STORES_DIR = DATA_DIR / "stores"
CITIES = DATA_DIR / "cities.json"
_NOISE = re.compile(r"[\"'״׳`\-–,.()/|]+")
_INTERNAL_NO = re.compile(r"\s*\(\d+\)")   # Carrefour: "קרפור סיטי בר אילן (3174)"


def _norm(s: str) -> str:
    return " ".join(_NOISE.sub(" ", s or "").split()).lower()


def _store_key(chain: str, store_id: str) -> tuple[str, str]:
    from .load import norm_store
    return chain, norm_store(store_id)


@dataclass(frozen=True)
class Branch:
    chain: str
    chain_name: str
    store_id: str          # as the chain publishes it (what the portal expects)
    name: str
    address: str | None
    city: str | None
    online: bool

    @property
    def label(self) -> str:
        """e.g. "שופרסל שלי באר יעקב (יצחק שמיר 17)"."""
        name = " ".join(_INTERNAL_NO.sub("", self.name).split())
        if _norm(self.chain_name) not in _norm(name) and _norm(self.chain_name).split()[0] not in _norm(name):
            name = f"{self.chain_name} {name}"
        if self.city and _norm(self.city) not in _norm(name):
            name = f"{name} {self.city}"
        if self.address and _norm(self.address) not in _norm(name):
            name = f"{name} ({self.address})"
        return name

    def haystack(self) -> str:
        return _norm(f"{self.chain_name} {self.chain} {self.name} {self.address or ''} {self.city or ''}")


@lru_cache(maxsize=1)
def _cities() -> dict[str, str]:
    return json.loads(CITIES.read_text(encoding="utf-8")) if CITIES.exists() else {}


def _city(raw: str | None) -> str | None:
    raw = (raw or "").strip()
    if not raw or raw in ("0", "unknown"):
        return None
    if raw.isdigit():
        return _cities().get(str(int(raw)))
    return raw


def _address(raw: str | None) -> str | None:
    raw = (raw or "").strip()
    if not raw or raw.lower() in ("unknown", "none") or raw == "0":
        return None
    if re.search(r"https?:|www\.|\.co(\.il)?\b|\.com\b", raw, re.I):   # a website, not a street
        return None
    return raw


_branches_cache: tuple[float, list[Branch]] | None = None
_cache_lock = threading.Lock()


def branches() -> list[Branch]:
    """All published branches; re-read when a Stores file changes."""
    global _branches_cache
    stamp = max((p.stat().st_mtime for p in STORES_DIR.glob("*.json")), default=0.0)
    with _cache_lock:
        if _branches_cache and _branches_cache[0] == stamp:
            return _branches_cache[1]
        names = {c.slug: c.name_he for c in ilp.list_chains(implemented_only=True)}
        out = []
        for path in sorted(STORES_DIR.glob("*.json")):
            chain = path.stem
            if chain not in names:
                continue
            for s in json.loads(path.read_text(encoding="utf-8")).get("stores", []):
                if not s.get("store_id") or not (s.get("name") or "").strip():
                    continue
                out.append(Branch(chain, names[chain], str(s["store_id"]), s["name"].strip(),
                                  _address(s.get("address")), _city(s.get("city")), s.get("store_type") == 2))
        _branches_cache = (stamp, out)
        return out


def find(chain: str, store_id: str) -> Branch | None:
    key = _store_key(chain, store_id)
    return next((b for b in branches() if _store_key(b.chain, b.store_id) == key), None)


def search(q: str, collected: set[tuple[str, str]], limit: int = 50) -> list[dict]:
    words = _norm(q).split()
    if not words:
        return []
    hits = [b for b in branches() if all(w in b.haystack() for w in words)]
    # A branch in the city the user typed first, then by chain and name.
    qn = _norm(q)
    hits.sort(key=lambda b: (not (b.city and _norm(b.city) in qn), b.chain_name, b.name))
    return [{**asdict(b), "label": b.label, "added": _store_key(b.chain, b.store_id) in collected}
            for b in hits[:limit]]


# --- refreshing the branch lists ----------------------------------------------------

def refresh(force: bool = False) -> dict[str, int]:
    """Re-download every chain's Stores file, at most once a day unless forced."""
    STORES_DIR.mkdir(parents=True, exist_ok=True)
    marker = STORES_DIR / ".refreshed"
    today = datetime.now().strftime("%Y-%m-%d")
    if not force and marker.exists() and marker.read_text().strip() == today:
        return {}

    def fetch(slug: str) -> tuple[str, int]:
        try:
            sf = ilp.get_stores(slug)
        except Exception as e:  # noqa: BLE001 - one portal down must not stop the others
            log.info("catalog: %s: %s", slug, type(e).__name__)
            return slug, 0
        if sf.stores:  # keep the last good copy when a chain publishes an empty list
            (STORES_DIR / f"{slug}.json").write_text(sf.model_dump_json(indent=1), encoding="utf-8")
        return slug, len(sf.stores)

    with ThreadPoolExecutor(max_workers=6) as ex:
        counts = dict(ex.map(fetch, [c.slug for c in ilp.list_chains(implemented_only=True)]))
    marker.write_text(today)
    log.info("catalog refreshed: %d chains, %d branches", sum(1 for n in counts.values() if n), sum(counts.values()))
    return counts


# --- adding a store -------------------------------------------------------------------

_ingest_lock = threading.Lock()
status: dict[tuple[str, str], str] = {}   # (chain, norm store) -> loading | ready | failed


def added_targets(conn) -> list[TargetStore]:
    return [TargetStore(r["chain"], r["store_id"], r["label"])
            for r in conn.execute("SELECT chain, store_id, label FROM added_stores ORDER BY added_at")]


def remove_store(conn, chain: str, store_id: str, device: str | None) -> bool:
    """Stop collecting a store this device added. Stores others added, or stores.toml's, stay."""
    key = _store_key(chain, store_id)
    for r in conn.execute("SELECT store_id FROM added_stores WHERE chain=? AND added_by IS ?", (chain, device)).fetchall():
        if _store_key(chain, r["store_id"]) == key:
            conn.execute("DELETE FROM added_stores WHERE chain=? AND store_id=?", (chain, r["store_id"]))
            conn.commit()
            return True
    return False


def add_store(conn, branch: Branch, device: str | None) -> TargetStore:
    conn.execute(
        "INSERT OR IGNORE INTO added_stores (chain, store_id, label, added_by, added_at) VALUES (?,?,?,?,?)",
        (branch.chain, branch.store_id, branch.label, device, datetime.now().isoformat(sep=" ", timespec="seconds")),
    )
    conn.commit()
    return TargetStore(branch.chain, branch.store_id, branch.label)


def ingest_async(target: TargetStore) -> None:
    """Download and load the store's current price and promo files in the background."""
    key = _store_key(target.chain, target.store_id)
    if status.get(key) == "loading":
        return
    status[key] = "loading"

    def run():
        from .collect import collect
        from .load import load_all
        try:
            with _ingest_lock:   # one at a time; the files are large for big chains
                stats = collect([target])
                load_all()
            status[key] = "ready" if stats["failed"] == 0 else "failed"
            log.info("added store %s/%s: %s", target.chain, target.store_id, stats)
        except Exception as e:  # noqa: BLE001
            status[key] = "failed"
            log.error("adding %s/%s failed: %s: %s", target.chain, target.store_id, type(e).__name__, e)

    threading.Thread(target=run, name=f"ingest-{target.chain}-{target.store_id}", daemon=True).start()
