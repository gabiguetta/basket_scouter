"""Sanity checks on the hand-transcribed receipt fixtures, so the OCR parser
(step 4) is tested against ground truth that is itself consistent."""

import json

import pytest

from sales_finder.deals import normalize_barcode

from private_samples import RECEIPTS

FIXTURES = sorted(p for p in RECEIPTS.glob("*.json")
                  if not p.name.endswith((".ocr.json", ".vision.json", ".parts.json")))  # raw OCR output, not ground truth


@pytest.mark.parametrize("path", FIXTURES, ids=lambda p: p.stem)
def test_receipt_fixture_is_consistent(path):
    r = json.loads(path.read_text(encoding="utf-8"))
    assert path.with_suffix(".jpg").exists()
    assert len(r["lines"]) == r["item_count"]
    assert round(sum(line["total"] for line in r["lines"]), 2) == r["total"]
    for line in r["lines"]:
        amount = line.get("weight_kg", line.get("qty"))
        assert abs(amount * line["unit_price"] - line["total"]) < 0.01, line
        if len(line["code"]) >= 8:  # barcoded lines must carry a valid GTIN
            assert normalize_barcode(line["code"])["kind"] == "gtin", line
