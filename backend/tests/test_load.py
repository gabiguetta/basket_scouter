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


# --- files that must not be believed ---------------------------------------------------

BIG = {f"I{n}": 10 + n % 7 for n in range(600)}


def test_free_items_are_skipped(conn):
    snap(conn, "2026-01-01", {"A": 10, "B": 0})
    assert history(conn, "A") and not history(conn, "B")


def test_a_cut_off_file_is_refused(conn):
    snap(conn, "2026-01-01", BIG)
    with pytest.raises(ValueError, match="only 200"):
        snap(conn, "2026-01-02", dict(list(BIG.items())[:200]))
    snap(conn, "2026-01-03", BIG)                         # the next good file goes on as if nothing happened
    assert history(conn, "I5") == [(15.0, "2026-01-01", "2026-01-03")]


def test_a_file_in_agorot_is_refused(conn):
    snap(conn, "2026-01-01", BIG)
    with pytest.raises(ValueError, match="at once"):
        snap(conn, "2026-01-02", {k: v * 100 for k, v in BIG.items()})
    snap(conn, "2026-01-03", {k: v * 1.1 for k, v in BIG.items()})      # everything 10% up is possible


def test_item_taken_out_of_a_running_promotion(conn):
    from israeli_prices import PromoFile, Promotion, PromotionItem
    from sales_finder.load import _load_promos

    def promo(taken, codes):
        with conn:
            _load_promos(conn, "c", "1", PromoFile(promotions=[Promotion(
                promotion_id="P", items=[PromotionItem(item_code=c) for c in codes])]), taken)

    def current():
        return {r[0] for r in conn.execute(
            "SELECT item_code FROM promotion_items pi JOIN promotions p USING (chain, store_id, promotion_id)"
            " WHERE pi.last_seen = p.last_seen")}

    promo("2026-01-01", "AB")
    promo("2026-01-02", "B")
    assert current() == {"B"}
    promo("2026-01-01", "AB")            # an older file read later changes nothing
    assert current() == {"B"}
    promo("2026-01-03", "AB")
    assert current() == {"A", "B"}


def test_a_change_that_lasts_is_believed(conn):
    snap(conn, "2026-01-01", BIG)
    small = dict(list(BIG.items())[:200])
    with pytest.raises(ValueError):
        snap(conn, "2026-01-03", small)
    snap(conn, "2026-01-05", small)           # still so after days: the store really sells less now
    assert history(conn, "I5")[-1][2] == "2026-01-05"
