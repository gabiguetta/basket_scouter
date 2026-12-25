"""Searching inside a store's "cheaper here" list covers the whole list, page by page."""
from datetime import datetime

import pytest

from sales_finder import db
from sales_finder.deals import Market
from sales_finder.search import name_filter
from test_hidden import STORES, TODAY, add_item, add_price, add_snapshots


@pytest.mark.parametrize("q, name, ok", [
    ("חלב", "חלב טרי 3% 1 ליטר", True),
    ("חלב 3%", "חלב טרי 3% 1 ליטר", True),
    ("3% חלב", "חלב טרי 1% 1 ליטר", False),
    ("עגבניות", "עגבניה שרי", True),                # the other form
    ("קפה נמס", "נמס קפה עלית", True),              # any order
    ("קפה נמס", "קפה טחון עלית", False),
    ("קוטג’", "קוטג' תנובה 5%", True),               # the phone keyboard's curly quote
    ("ariel", "ג'ל כביסה Ariel", True),
    ("קולדה", "מסטיק פינהקולדה", True),              # inside a word
])
def test_matches(q, name, ok):
    assert name_filter(q)(name) is ok


def test_nothing_typed():
    assert name_filter(None) is None and name_filter("  ") is None


def test_searches_the_whole_list(tmp_path):
    c = db.connect(tmp_path / "t.db")
    # 60 products with a bigger saving first, then 40 kinds of coffee far down the list
    for i in range(100):
        code = f"72900000{i:05d}"
        for s, price in zip("abc", (10.0, 30.0 if i < 60 else 15.0, 40.0)):
            add_item(c, s, code, f"אורז מותג{i}" if i < 60 else f"קפה מותג{i}", "0" + code)
            add_price(c, s, "1", code, price, 0, 0)
    for s in "abc":
        add_snapshots(c, s, "1", [0])
    c.commit()
    m, key = Market(c, stores=STORES, at=TODAY), ("a", "1")
    assert not any("קפה" in r["name"] for r in m.cheaper(key, limit=30))
    first = m.cheaper(key, limit=30, named=name_filter("קפה"))
    rest = m.cheaper(key, limit=30, offset=30, named=name_filter("קפה"))
    assert (len(first), len(rest)) == (30, 10)
    names = [r["name"] for r in first + rest]
    assert len(set(names)) == 40 and all(n.startswith("קפה") for n in names)
    c.close()
