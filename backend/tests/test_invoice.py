"""PDF invoices (online shops). The real invoice has personal details, so it stays in
data/private (not in the repo); the table logic is also tested on a synthetic one."""

import json

import pytest

from sales_finder.invoice import parse_table
from sales_finder.receipt import Box

from private_samples import PRIVATE as PRIVATE_DIR

PRIVATE = PRIVATE_DIR / "victory-online-2026-11-11.pdf"


def row(y, *cells):
    return [Box(t, x, x + 8 * len(t) / 2, y, y + 8) for t, x in cells]


def synthetic():
    boxes = []
    boxes += row(100, ("2026/123456789", 240), ("חשבונית", 400))
    boxes += row(130, ("10/12/2026", 55))
    boxes += row(142, ("10:00", 77))
    boxes += row(250, ('סה"כ', 49), ('סה"כ', 160))
    boxes += row(256, ("הנחה", 95), ("מחיר", 132), ("קוד", 502), ("מס", 545))
    boxes += row(262, ("כולל", 63), ("כמות", 161))
    boxes += row(275, ("2.88", 62), ("38.00", 94), ("7.90", 135), ("0.587", 166), ('ק"ג', 205), ("1", 219),
                 ("מלפפון", 433), ("2028", 522), ("1", 554))
    boxes += row(288, ("12.20", 59), ("0.00", 98), ("6.10", 131), ("2.000", 167), ("יח`", 213),
                 ("קוטג", 431), ("7290004127336", 479), ("2", 553))
    boxes += row(301, ("14.90", 59), ("25.13", 94), ("19.90", 131), ("1.000", 167), ("יח`", 213),
                 ("קג", 380), ("ציפס", 431), ("5425027890888", 479), ("3", 553))
    boxes += row(314, ("35.90", 59), ("0.00", 98), ("35.90", 131), ("1.000", 167), ("יח`", 213),
                 ("משלוח", 431), ("91", 522), ("4", 553))
    boxes += row(330, ("30.00", 160))                       # total quantity row
    boxes += row(900, ("65.88", 60), ('סה"כ', 120))
    return boxes


def test_invoice_table_columns_by_header():
    r = parse_table(synthetic())
    assert [(l.code, l.qty, l.weight_kg, l.total) for l in r.lines] == [
        ("2028", None, 0.587, 2.88), ("7290004127336", 2.0, None, 12.2), ("5425027890888", 1.0, None, 14.9)]
    assert r.charges == 35.9 and r.total == 65.88 and r.complete
    assert r.receipt_no == "123456789" and r.purchased_at == "2026-12-10 10:00:00"


def test_no_table_header_means_not_an_invoice():
    assert parse_table(row(100, ("7.35", 60), ("7290004131074", 400))) is None


@pytest.mark.skipif(not PRIVATE.exists(), reason="private sample invoice not present")
def test_real_victory_invoice():
    from sales_finder.invoice import pdf_boxes
    r = parse_table(pdf_boxes(PRIVATE.read_bytes()))
    want = json.loads(PRIVATE.with_suffix(".json").read_text(encoding="utf-8"))
    assert {"lines": len(r.lines), "lines_sum": r.lines_sum, "charges": r.charges, "total": r.total} == want and r.complete
