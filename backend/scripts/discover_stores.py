"""One-off discovery: pull every chain's Stores file and dump it to JSON,
so we can locate the branches we care about (Givat Shmuel etc.).

Usage: python backend/scripts/discover_stores.py [out_dir]
"""

from __future__ import annotations

import json
import sys
import traceback
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import israeli_prices as ilp

OUT = Path(sys.argv[1] if len(sys.argv) > 1 else "data/stores")
OUT.mkdir(parents=True, exist_ok=True)


def fetch(chain):
    try:
        sf = ilp.get_stores(chain.slug)
        (OUT / f"{chain.slug}.json").write_text(
            sf.model_dump_json(indent=1), encoding="utf-8"
        )
        return chain.slug, len(sf.stores), None
    except Exception as e:  # noqa: BLE001 - discovery script, report and continue
        return chain.slug, 0, f"{type(e).__name__}: {e}"


with ThreadPoolExecutor(max_workers=8) as ex:
    for slug, n, err in ex.map(fetch, ilp.list_chains(implemented_only=True)):
        print(f"{slug:22} {n:5} {err or ''}")
