from datetime import date, datetime, timedelta

import pytest

from sales_finder import db
from sales_finder.config import TargetStore
from sales_finder.deals import Market, lookup_barcode

TODAY = datetime(2026, 12, 23, 12, 0)
GTIN13 = "7290100687109"
STORES = [TargetStore("a", "1", "Store A"), TargetStore("b", "2", "Store B")]


@pytest.fixture
def conn(tmp_path):
    c = db.connect(tmp_path / "t.db")
    yield c
    c.close()


def day(n_ago: int) -> str:
    return (TODAY - timedelta(days=n_ago)).replace(hour=4).isoformat(sep=" ")


def add_item(conn, chain, code, name, gtin=None):
    conn.execute("INSERT OR REPLACE INTO items (chain, item_code, gtin, name, quantity, unit_qty, is_weighted, updated_at)"
                 " VALUES (?,?,?,?,60,'גרם',0,'x')", (chain, code, gtin, name))


def add_snapshots(conn, chain, store, days_ago):
    for n in days_ago:
        conn.execute("INSERT INTO snapshots VALUES (?,?,?,?)", (chain, store, "price", day(n)))
    conn.execute("INSERT INTO snapshots VALUES (?,?,?,?)", (chain, store, "promo", day(min(days_ago))))


def add_price(conn, chain, store, code, price, first_ago, last_ago):
    conn.execute("INSERT INTO price_history (chain, store_id, item_code, price, first_seen, last_seen) VALUES (?,?,?,?,?,?)",
                 (chain, store, code, price, day(first_ago), day(last_ago)))


def add_promo(conn, chain, store, pid, code, price, qty=1, club="0", first_ago=0, last_ago=0, desc="promo"):
    conn.execute("INSERT INTO promotions (chain, store_id, promotion_id, description, start_time, end_time, club_id,"
                 " is_coupon, first_seen, last_seen) VALUES (?,?,?,?,?,?,?,0,?,?)",
                 (chain, store, pid, desc, day(first_ago + 1), (TODAY + timedelta(days=5)).isoformat(sep=" "),
                  club, day(first_ago), day(last_ago)))
    conn.execute("INSERT INTO promotion_items (chain, store_id, promotion_id, item_code, min_qty, discounted_price)"
                 " VALUES (?,?,?,?,?,?)", (chain, store, pid, code, qty, price))


def build(conn, *, a_history_days=20, a_promo=None, b_price=10.0, b_name="במבה נוגט אסם"):
    add_item(conn, "a", GTIN13, "במבה במילוי נוגט", "0" + GTIN13)
    add_item(conn, "b", GTIN13, b_name, "0" + GTIN13)
    add_snapshots(conn, "a", "1", range(a_history_days))
    add_snapshots(conn, "b", "2", [0])
    add_price(conn, "a", "1", GTIN13, 10.0, a_history_days - 1, 0)
    add_price(conn, "b", "2", GTIN13, b_price, 0, 0)
    if a_promo is not None:
        add_promo(conn, "a", "1", "p1", GTIN13, a_promo)
    conn.commit()
    return Market(conn, stores=STORES, at=TODAY)


def test_history_rule_10pct_below_median(conn):
    m = build(conn, a_promo=8.9)
    d = m.describe(m.listings[("a", "1")][GTIN13])
    assert d["history"]["median"] == 10.0 and d["history"]["is_deal"]
    assert d["effective_price"] == 8.9


def test_history_rule_not_triggered_by_small_drop(conn):
    m = build(conn, a_promo=9.5, b_price=9.0)
    d = m.describe(m.listings[("a", "1")][GTIN13])
    assert not d["history"]["is_deal"] and not d["nearby"]["is_deal"]
    assert not d["is_notable_deal"]


def test_history_needs_enough_days(conn):
    m = build(conn, a_history_days=5, a_promo=5.0, b_price=4.0)
    d = m.describe(m.listings[("a", "1")][GTIN13])
    assert d["history"]["median"] is None and not d["history"]["is_deal"]


def test_recurring_promo_is_not_a_deal(conn):
    # On "sale" every day for 20 days: the median is the sale price, so no deal.
    add_promo(conn, "a", "1", "always", GTIN13, 7.0, first_ago=19, last_ago=0)
    m = build(conn, b_price=7.0)
    d = m.describe(m.listings[("a", "1")][GTIN13])
    assert d["history"]["median"] == 7.0 and not d["history"]["is_deal"]


def test_nearby_rule_needs_10pct_and_ignores_members_only(conn):
    add_promo(conn, "b", "2", "club", GTIN13, 5.0, club="2=מועדון")
    m = build(conn, a_promo=8.5, b_price=9.8)          # 13% below the cheapest other
    a = m.describe(m.listings[("a", "1")][GTIN13])
    b = m.describe(m.listings[("b", "2")][GTIN13])
    assert a["nearby"]["is_deal"] and a["nearby"]["cheapest_other"]["price"] == 9.8
    assert b["effective_price"] == 9.8 and b["members_offer"]["unit_price"] == 5.0


def test_nearby_rule_ignores_small_wins(conn):
    m = build(conn, a_history_days=1, a_promo=9.5, b_price=9.8)   # only 3% below
    a = m.describe(m.listings[("a", "1")][GTIN13])
    assert a["nearby"]["pct_below"] == 3.1 and not a["nearby"]["is_deal"]


def three_stores(conn, prices):
    stores = [TargetStore(c, "1", c.upper()) for c in prices]
    for c, price in prices.items():
        add_item(conn, c, GTIN13, "במבה נוגט", "0" + GTIN13)
        add_snapshots(conn, c, "1", [0])
        add_price(conn, c, "1", GTIN13, price, 0, 0)
    conn.commit()
    return Market(conn, stores=stores, at=TODAY)


def test_cheapest_here_needs_clear_lead_over_enough_chains(conn):
    m = three_stores(conn, {"a": 8.0, "b": 10.0, "c": 12.0})
    picks = m.best_value(("a", "1"))
    assert [p["chain"] for p in picks] == ["a"]
    assert picks[0]["lead"]["saving"] == 2.0 and picks[0]["lead"]["pct_below"] == 20.0
    assert picks[0]["lead"]["cheapest_other"]["chain"] == "b" and picks[0]["lead"]["other_chains"] == 2
    assert m.best_value(("b", "1")) == []                  # not the cheapest
    assert m.store_deals(("a", "1")) == []                 # no promotion -> not "on sale"


def test_cheapest_here_skips_small_leads_ties_and_rare_products(conn):
    m = three_stores(conn, {"a": 9.5, "b": 10.0, "c": 12.0})
    assert m.cheaper(("a", "1")) == []                     # ₪0.50 less: under the ₪1 bar


def test_one_shekel_less_is_enough_whatever_the_percentage(conn):
    m = three_stores(conn, {"a": 99.0, "b": 100.0, "c": 120.0})
    assert [p["lead"]["saving"] for p in m.cheaper(("a", "1"))] == [1.0]
    assert m.cheaper(("b", "1")) == [] and m.cheaper(("c", "1")) == []


def test_one_list_with_and_without_a_sale(conn):
    m = three_stores(conn, {"a": 8.0, "b": 10.0, "c": 12.0})
    assert [p["offer"] for p in m.cheaper(("a", "1"))] == [None]
    add_promo(conn, "a", "1", "p", GTIN13, 6.0)
    conn.commit()
    m = Market(conn, stores=[TargetStore(c, "1", c.upper()) for c in "abc"], at=TODAY)
    only, = m.cheaper(("a", "1"))
    assert only["effective_price"] == 6.0 and only["offer"] and only["lead"]["saving"] == 4.0


def test_beating_the_cheapest_store_ranks_first(conn):
    stores = [TargetStore(c, "1", c.upper()) for c in "abc"]
    for code, prices in {"7290000000017": {"a": 8.0, "b": 10.0, "c": 12.0},     # beats b by ₪2
                         "7290000000024": {"a": 30.0, "b": 50.0},               # one other chain only
                         "7290000000031": {"a": 20.0, "c": 30.0, "x": 0}}.items():
        for c, price in prices.items():
            if c == "x":
                continue
            add_item(conn, c, code, "p" + code[-2:], "0" + code)
            add_price(conn, c, "1", code, price, 0, 0)
    for c in "abc":
        add_snapshots(conn, c, "1", [0])
    # b is the cheapest store overall: many products where it undercuts c
    for i in range(5):
        code = f"72900001000{i}{i}"
        for c, price in {"a": 10.0, "b": 9.0, "c": 11.0}.items():
            add_item(conn, c, code, "q" + code, "0" + code)
            add_price(conn, c, "1", code, price, 0, 0)
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    assert m.cheapest_store() == ("b", "1")
    picks = m.best_value(("a", "1"))
    assert picks[0]["lead"]["beats_cheapest_store"] == "B"


@pytest.mark.parametrize("on_sale", [False, True])
def test_store_lists_weigh_saving_and_how_many_chains_sell_it(conn, on_sale):
    stores = [TargetStore(c, "1", c.upper()) for c in "abcd"]
    for code, prices in {"7290000000017": {"a": 10.0, "b": 12.0, "c": 12.0, "d": 12.0},  # saves 2.00, 3 chains
                         "7290000000024": {"a": 10.0, "b": 15.4, "c": 15.4},             # saves 5.40, 2 chains
                         "7290000000031": {"a": 10.0, "b": 15.0, "c": 15.0, "d": 15.0},  # saves 5.00, 3 chains
                         "7290000000048": {"a": 10.0, "b": 19.0, "c": 19.0}}.items():    # saves 9.00, 2 chains
        for c, price in prices.items():
            add_item(conn, c, code, "p" + code[-2:], "0" + code)
            add_price(conn, c, "1", code, 30.0 if on_sale and c == "a" else price, 0, 0)
        if on_sale:
            add_promo(conn, "a", "1", "p" + code[-2:], code, prices["a"])
    for c in "abcd":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    picks = m.store_deals(("a", "1")) if on_sale else m.best_value(("a", "1"))
    # popular beats a bigger saving on a niche item (5.00 at 3 chains over 9.00 at 2), up to a point
    assert [p["lead"]["saving"] for p in picks] == [5.0, 9.0, 5.4, 2.0]


def test_products_the_cheapest_store_also_sells_rank_a_bit_higher():
    def ld(saving, chains, anchor=None):
        return {"saving": saving, "other_chains": chains, "beats_cheapest_store": anchor}
    assert Market._rank(ld(5, 3, "B")) > Market._rank(ld(5, 3))
    assert Market._rank(ld(5, 3, "B")) < Market._rank(ld(5, 4))          # only a bit
    assert Market._rank(ld(20, 5)) > Market._rank(ld(110, 2))


def test_cheapest_here_needs_two_other_chains(conn):
    m = three_stores(conn, {"a": 5.0, "b": 10.0})
    assert m.best_value(("a", "1")) == []                  # only one other chain sells it


def test_on_sale_needs_promo_that_makes_it_cheapest(conn):
    m = three_stores(conn, {"a": 10.0, "b": 9.0, "c": 12.0})
    assert m.store_deals(("a", "1")) == []
    add_promo(conn, "a", "1", "p", GTIN13, 7.5)
    conn.commit()
    m = Market(conn, stores=[TargetStore(c, "1", c.upper()) for c in "abc"], at=TODAY)
    deals = m.store_deals(("a", "1"))
    assert [d["effective_price"] for d in deals] == [7.5] and deals[0]["lead"]["saving"] == 1.5
    assert m.best_value(("a", "1")) == []                  # on sale -> listed under sales only


def test_promo_that_does_not_beat_the_next_store_is_not_listed(conn):
    m = three_stores(conn, {"a": 10.0, "b": 9.0, "c": 12.0})
    add_promo(conn, "a", "1", "p", GTIN13, 8.8)             # ₪0.20 below b: not worth a trip
    conn.commit()
    m = Market(conn, stores=[TargetStore(c, "1", c.upper()) for c in "abc"], at=TODAY)
    assert m.store_deals(("a", "1")) == []


def test_price_index(conn):
    m = three_stores(conn, {"a": 8.0, "b": 10.0, "c": 12.0})
    idx = {r["chain"]: r["index"] for r in m.price_index()["stores"]}
    assert idx == {"a": 80.0, "b": 100.0, "c": 120.0}


def test_code_collision_excluded_from_comparison(conn):
    m = build(conn, b_price=45.0, b_name="תאורת חירום ניידת")
    d = m.describe(m.listings[("a", "1")][GTIN13])
    assert d["possible_code_collision"] and d["nearby"] is None


def test_scan_accepts_scanner_formats(conn):
    m = build(conn, a_promo=8.9, b_price=9.5)
    for raw in (GTIN13, "0" + GTIN13, f" {GTIN13} "):
        r = lookup_barcode(m, raw)
        assert r["found"] and r["cheapest"]["chain"] == "a" and len(r["stores"]) == 2
    bad = lookup_barcode(m, GTIN13[:-1] + "0")
    assert not bad["found"] and bad["barcode"]["kind"] == "invalid"
    missing = lookup_barcode(m, "7290000000411")
    assert not missing["found"] and len(missing["not_carried_at"]) == 2


def test_price_index_with_two_favorite_stores(conn):
    m = three_stores(conn, {"a": 8.0, "b": 10.0})
    idx = {r["chain"]: r["index"] for r in m.price_index()["stores"]}
    assert idx == {"a": 88.9, "b": 111.1}


def test_a_sale_ending_at_midnight_runs_through_that_day(tmp_path):
    from sales_finder import db
    from sales_finder.config import TargetStore
    conn = db.connect(tmp_path / "last_day.db")
    add_item(conn, "a", "1", "במבה")
    add_price(conn, "a", "1", "1", 10.0, 0, 0)
    add_snapshots(conn, "a", "1", [0])
    add_promo(conn, "a", "1", "p", "1", 6.0)
    def price(end):
        conn.execute("UPDATE promotions SET end_time = ?", (end,))
        conn.commit()
        return Market(conn, stores=[TargetStore("a", "1", "A")], at=TODAY).listings[("a", "1")]["1"].effective
    today, yesterday = TODAY.date().isoformat(), (TODAY - timedelta(days=1)).date().isoformat()
    assert price(today + " 00:00:00") == 6.0 and price(yesterday + " 00:00:00") == 10.0
    assert TODAY.hour == 0 or price(today + " 00:00:01") == 10.0
    conn.close()


def test_a_store_whose_prices_stopped_is_named(conn):
    add_item(conn, "a", "1", "חלב", "07290000000001")
    for c, ago in (("a", 0), ("b", 5)):
        add_price(conn, c, "1", "1", 5.0, 5, 0)
        add_snapshots(conn, c, "1", [ago])
    conn.commit()
    m = Market(conn, stores=[TargetStore("a", "1", "A"), TargetStore("b", "1", "B"), TargetStore("new", "1", "NEW")], at=TODAY)
    assert [(s["store"], s["since"][:10]) for s in m.not_compared()] == [("B", day(5)[:10])]      # NEW has no prices yet at all


def test_item_dropped_from_a_promotion_costs_the_shelf_price(conn):
    m = build(conn, a_promo=7.0)
    assert m.listings[("a", "1")][GTIN13].effective == 7.0
    conn.execute("UPDATE promotion_items SET last_seen = ?", (day(1),))
    assert Market(conn, stores=STORES, at=TODAY).listings[("a", "1")][GTIN13].effective == 10.0


def test_offers_from_an_old_file_are_ignored(conn):
    build(conn, a_promo=7.0)
    conn.execute("UPDATE snapshots SET taken_at = ? WHERE kind = 'promo'", (day(20),))
    conn.execute("UPDATE promotions SET last_seen = ?", (day(20),))
    assert Market(conn, stores=STORES, at=TODAY).listings[("a", "1")][GTIN13].effective == 10.0


def test_an_absurd_price_is_not_the_cheapest(conn):
    stores = STORES + [TargetStore("c", "3", "Store C")]
    build(conn)
    add_item(conn, "c", GTIN13, "במבה נוגט אסם", "0" + GTIN13)
    add_snapshots(conn, "c", "3", [0])
    add_price(conn, "c", "3", GTIN13, 0.01, 0, 0)
    m = Market(conn, stores=stores, at=TODAY)
    assert m.is_suspect(m.listings[("c", "3")][GTIN13])
    assert [o.chain for o in m.comparable(m.listings[("a", "1")][GTIN13])] == ["b"]
