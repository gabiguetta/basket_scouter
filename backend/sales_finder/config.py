from __future__ import annotations

import tomllib
from dataclasses import dataclass
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA_DIR = ROOT / "data"
RAW_DIR = DATA_DIR / "raw"
DB_PATH = DATA_DIR / "prices.db"
STORES_TOML = ROOT / "backend" / "stores.toml"


@dataclass(frozen=True)
class TargetStore:
    chain: str
    store_id: str
    label: str
    expect_city: tuple[str, ...] = ()  # city names/codes the Stores file should show
    address: str | None = None         # only where the chain's Stores file lacks it
    city: str | None = None


def load_targets(path: Path = STORES_TOML, include_added: bool = True) -> list[TargetStore]:
    """stores.toml, then the stores users added in the app (added_stores table)."""
    with path.open("rb") as f:
        cfg = tomllib.load(f)
    targets = [
        TargetStore(s["chain"], s["store_id"], s.get("label", ""), tuple(s.get("expect_city", ())),
                    s.get("address"), s.get("city"))
        for s in cfg.get("store", [])
    ]
    if include_added and DB_PATH.exists():
        from .catalog import added_targets
        from .db import connect
        from .load import norm_store

        have = {(t.chain, norm_store(t.store_id)) for t in targets}
        conn = connect()
        try:
            targets += [t for t in added_targets(conn) if (t.chain, norm_store(t.store_id)) not in have]
        finally:
            conn.close()
    return targets
