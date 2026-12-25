"""Download the latest raw transparency files for every target store.

Raw files are the source of truth: they are archived as published under
data/raw/<chain>/<store_id|_stores>/<YYYY-MM-DD>/<filename> and never
modified. The database is derived from them (see load.py) and can be
rebuilt at any time. A file already on disk is never fetched again, so
running this often is cheap.
"""

from __future__ import annotations

import logging
from collections import defaultdict
from datetime import datetime
from pathlib import Path

import israeli_prices as ilp
from israeli_prices import FileNotFound, FileRef, FileType

from .config import RAW_DIR, TargetStore, load_targets

log = logging.getLogger(__name__)

PER_STORE_TYPES = (FileType.PRICE_FULL, FileType.PROMO_FULL)


def _dest(ref: FileRef, store_dir: str) -> Path:
    day = (ref.published_at or datetime.now()).strftime("%Y-%m-%d")
    return RAW_DIR / ref.chain / store_dir / day / ref.name


def _save(adapter, ref: FileRef, store_dir: str) -> Path | None:
    path = _dest(ref, store_dir)
    if path.exists():
        return None
    payload = adapter.download(ref)
    if not payload:
        raise ValueError(f"empty payload for {ref.name}")
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".part")
    tmp.write_bytes(payload)
    tmp.replace(path)
    return path


def collect(targets: list[TargetStore] | None = None) -> dict[str, int]:
    """Fetch new files. Returns counts: downloaded / skipped / failed."""
    targets = targets if targets is not None else load_targets()
    by_chain: dict[str, list[str]] = defaultdict(list)
    for t in targets:
        by_chain[t.chain].append(t.store_id)

    stats = {"downloaded": 0, "skipped": 0, "failed": 0}
    for chain, store_ids in by_chain.items():
        adapter = ilp.get_adapter(chain)  # one adapter (and session) per chain

        jobs: list[tuple[FileType, str | None, str]] = [(FileType.STORES, None, "_stores")]
        jobs += [(ft, sid, sid) for sid in store_ids for ft in PER_STORE_TYPES]

        for file_type, store_id, store_dir in jobs:
            try:
                ref = adapter.latest(file_type, store_id=store_id)
                # list -> download immediately: some portals sign URLs with a short expiry
                path = _save(adapter, ref, store_dir)
            except FileNotFound as e:
                if file_type is FileType.STORES:  # some chains (Rami Levy) publish it only sometimes
                    log.info("%s: no Stores file today", chain)
                    continue
                stats["failed"] += 1
                log.warning("%s %s %s: %s", chain, store_id or "", file_type.value, e)
                continue
            except Exception as e:  # noqa: BLE001 - one bad portal must not stop the run
                stats["failed"] += 1
                log.warning("%s %s %s: %s: %s", chain, store_id or "", file_type.value, type(e).__name__, e)
                continue
            if path is None:
                stats["skipped"] += 1
            else:
                stats["downloaded"] += 1
                log.info("saved %s", path.relative_to(RAW_DIR))
    return stats
