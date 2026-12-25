from decimal import Decimal

import pytest
from israeli_prices import PriceFile, PriceItem

from sales_finder import db
from sales_finder.load import _load_prices


@pytest.fixture
def conn(tmp_path):
    c = db.connect(tmp_path / "t.db")
    yield c
    c.close()


def snap(conn, taken, prices):
    pf = PriceFile(items=[PriceItem(item_code=k, price=Decimal(str(v))) for k, v in prices.items()])
    with conn:
        _load_prices(conn, "c", "1", pf, taken)


def history(conn, code):
    return [
        tuple(r)
        for r in conn.execute(
            "SELECT price, first_seen, last_seen FROM price_history WHERE item_code=? ORDER BY id", (code,)
        )
    ]


def test_intervals(conn):
    snap(conn, "2026-01-01", {"A": 10, "B": 5})
    snap(conn, "2026-01-02", {"A": 10, "B": 6, "C": 3})
    snap(conn, "2026-01-03", {"B": 6, "C": 3})            # A missing
    snap(conn, "2026-01-04", {"A": 10, "B": 6, "C": 3})   # A back, same price

    assert history(conn, "A") == [(10.0, "2026-01-01", "2026-01-02"), (10.0, "2026-01-04", "2026-01-04")]
    assert history(conn, "B") == [(5.0, "2026-01-01", "2026-01-01"), (6.0, "2026-01-02", "2026-01-04")]
    assert history(conn, "C") == [(3.0, "2026-01-02", "2026-01-04")]


def test_older_snapshot_does_not_touch_intervals(conn):
    snap(conn, "2026-01-02", {"A": 10})
    snap(conn, "2026-01-01", {"A": 99})
    assert history(conn, "A") == [(10.0, "2026-01-02", "2026-01-02")]
