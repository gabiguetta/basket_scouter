"""Real receipts and invoices are personal: they live in data/private, outside git. Tests that need one are
skipped where it's absent. SF_PRIVATE points another checkout at the folder."""
import json
import os
from pathlib import Path

import pytest

PRIVATE = Path(os.environ.get("SF_PRIVATE") or Path(__file__).resolve().parents[2] / "data" / "private")
RECEIPTS = PRIVATE / "receipts"


def receipt_sample(name: str):
    path = RECEIPTS / name
    if not path.exists():
        pytest.skip("private sample not present")
    return json.loads(path.read_text(encoding="utf-8"))
