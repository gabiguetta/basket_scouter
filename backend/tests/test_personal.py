from sales_finder.personal import alerts, claim_orphan_receipts, usual_products
from sales_finder.receipt import save

from test_receipt import MILK, market, put, receipt  # noqa: F401  (pytest fixture)

DEV = "dev-1"


def by_store(result):
    return {(s["chain"], s["store_id"]): s["alerts"] for s in result["stores"]}


def test_usual_products_from_receipts(market):
    _, conn = market
    save(conn, receipt(), ("bar", "9"), DEV)
    got = {p.key: p for p in usual_products(conn, DEV)}
    assert set(got) == {"0" + MILK, "bar:285", "bar:215"}
    assert got["0" + MILK].last_paid == 7.35 and got["0" + MILK].times == 1
    assert got["bar:285"].last_paid == 12.90          # per kg, as printed
    assert usual_products(conn, "someone-else") == []


def test_alerts_for_products_the_user_buys(market):
    m, conn = market
    save(conn, receipt(), ("bar", "9"), DEV)
    got = by_store(alerts(conn, m, m, DEV))
    # Red pepper cost 12.90, and is 7.90/kg at both Barkat 65 and Rami: cheaper than what was
    # paid, but no store is cheaper than the others. Milk at Rami is only ₪0.45 cheaper.
    assert got == {("bar", "9"): [], ("bar", "65"): [], ("rl", "34"): []}


def test_a_shekel_less_is_enough_and_anything_under_it_is_not(market):
    m, conn = market
    save(conn, receipt(), ("bar", "9"), DEV)
    def rami_pepper(price):
        conn.execute("UPDATE price_history SET price = ? WHERE chain = 'rl' AND item_code = '4001'", (price,))
        conn.commit()
        m2 = type(m)(conn, stores=_targets(m), at=m.at)
        return [a["saving"] for a in by_store(alerts(conn, m2, m2, DEV))[("rl", "34")]]
    assert rami_pepper(6.90) == [1.0]      # 7.90 elsewhere
    assert rami_pepper(6.95) == []         # 12% less, but under a shekel


def test_produce_is_compared_by_name_with_the_other_stores(market):
    m, conn = market
    save(conn, receipt(), ("bar", "9"), DEV)
    conn.execute("UPDATE price_history SET price = 5.90 WHERE chain = 'rl' AND item_code = '4001'")
    conn.commit()
    m2 = type(m)(conn, stores=_targets(m), at=m.at)
    got = by_store(alerts(conn, m2, m2, DEV))
    pepper, = got[("rl", "34")]
    assert pepper["match"] == "approximate" and pepper["name"] == "פלפל אדום" and pepper["reasons"] == ["deal"]
    assert pepper["saving"] == 2.0 and pepper["nearby"]["cheapest_other"]["price"] == 7.90     # not the 12.90 paid
    assert got[("bar", "65")] == [] and got[("bar", "9")] == []


def test_a_namesake_at_a_very_different_price_is_another_product(tmp_path):
    from sales_finder import db
    from sales_finder.config import TargetStore
    from sales_finder.deals import Market
    from sales_finder.personal import UsualProduct, personal_alerts
    from test_deals import TODAY

    conn = db.connect(tmp_path / "h.db")
    pack, bar = "7290011378769", "7290016246209"
    put(conn, "a", "1", pack, "חטיף חלבה וניל 126 גרם", 11.9, "0" + pack)
    put(conn, "a", "1", bar, "חטיף חלבה וניל 100 גרם", 4.5, "0" + bar)
    put(conn, "b", "2", pack, "חטיף חלבה וניל 126 גרם", 15.9, "0" + pack)
    conn.commit()
    m = Market(conn, stores=[TargetStore("a", "1", "A"), TargetStore("b", "2", "B")], at=TODAY)
    got = personal_alerts(m, m, [UsualProduct("0" + pack, name="חטיף חלבה וניל 126 גרם", times=1)])
    only, = got[0]["alerts"]
    assert only["effective_price"] == 11.9 and only["saving"] == 4.0


def test_a_comparison_with_another_barcode_says_so(tmp_path):
    from sales_finder import db
    from sales_finder.config import TargetStore
    from sales_finder.deals import Market
    from sales_finder.personal import UsualProduct, personal_alerts
    from test_deals import TODAY

    conn = db.connect(tmp_path / "s.db")
    mine, variant = "7290011378769", "7290016246209"
    put(conn, "a", "1", mine, "חטיף חלבה וניל 126 גרם", 11.9, "0" + mine)
    put(conn, "b", "2", variant, "חטיף חלבה וניל 120 גרם", 15.9, "0" + variant)
    conn.commit()
    stores = [TargetStore("a", "1", "A"), TargetStore("b", "2", "B"), TargetStore("c", "3", "C")]
    def other():
        m = Market(conn, stores=stores, at=TODAY)
        got = personal_alerts(m, m, [UsualProduct("0" + mine, name="חטיף חלבה וניל 126 גרם", times=1)])
        return got[0]["alerts"][0]["nearby"]["cheapest_other"]
    assert other()["similar"] == "חטיף חלבה וניל 120 גרם"
    # The very same product at the same price elsewhere is the better reference.
    put(conn, "c", "3", mine, "חטיף חלבה וניל 126 גרם", 15.9, "0" + mine)
    conn.commit()
    assert other()["chain"] == "c" and other()["similar"] is None


def test_carrier_bags_are_not_a_product(market):
    from sales_finder.personal import UsualProduct, families
    m, _ = market
    names = ["שקיות ידני", "שקית", "שקיות אשפה 50 יח", "פלפל אדום"]
    got = families(m, [UsualProduct(str(i), "bar", "9", name=n, times=1) for i, n in enumerate(names)])
    assert {f.main.name for f in got} == {"שקיות אשפה 50 יח", "פלפל אדום"}


def test_watchlist_product_without_receipts(market):
    m, conn = market
    conn.execute("INSERT INTO watchlist VALUES (?,?,?,?)", (DEV, "0" + MILK, "חלב", "2026-12-23"))
    conn.execute("UPDATE price_history SET price = 5.90 WHERE chain = 'rl' AND item_code = ?", (MILK,))
    conn.commit()                                       # Rami now >= 10% below the other chain
    m2 = type(m)(conn, stores=_targets(m), at=m.at)
    result = alerts(conn, m2, m2, DEV)
    assert result["personal"]
    rami = by_store(result)[("rl", "34")]
    assert [a["reasons"] for a in rami] == [["deal"]] and rami[0]["watched"]


def test_generic_mode_without_history(market):
    m, conn = market
    result = alerts(conn, m, m, "new-user")
    assert result["personal"] is False and result["products"] == 0


def test_orphan_receipts_go_to_the_first_device_only(market):
    _, conn = market
    save(conn, receipt(), ("bar", "9"), None)
    claim_orphan_receipts(conn, "first")
    claim_orphan_receipts(conn, "second")
    assert [r[0] for r in conn.execute("SELECT device_id FROM receipts")] == ["first"]


def _targets(m):
    from sales_finder.config import TargetStore
    return [TargetStore(c, s, label) for (c, s), label in m.labels.items()]


def test_stock_up_all_keeps_cheapest_long_lasting_deals(tmp_path):
    from sales_finder import db
    from sales_finder.config import TargetStore
    from sales_finder.deals import Market
    from sales_finder.personal import stock_up_all
    from test_deals import TODAY, add_promo, day

    conn = db.connect(tmp_path / "s.db")
    caps, oreo = "7290000000017", "7290000000024"
    for chain, store in (("a", "1"), ("b", "2"), ("c", "3")):
        put(conn, chain, store, caps, "פיניש קפסולות 40", 50.0, "0" + caps)
        put(conn, chain, store, oreo, "אוראו עוגיות קרם", 10.0, "0" + oreo)  # snacks: not long-lasting
    add_promo(conn, "a", "1", "p1", caps, 30.0)     # 40% off and cheapest: listed
    add_promo(conn, "b", "2", "p2", caps, 33.0)     # 34% off but pricier than store a: left out
    put(conn, "c", "3", "7290000000031", "טונה בשמן 4 יח", 30.0, "07290000000031")   # shelf ₪30 here...
    put(conn, "a", "1", "7290000000031", "טונה בשמן 4 יח", 22.0, "07290000000031")   # ...but ₪22 normally at a
    put(conn, "b", "2", "7290000000031", "טונה בשמן 4 יח", 24.0, "07290000000031")
    add_promo(conn, "c", "3", "p4", "7290000000031", 18.0)  # "-40%" on its own shelf, only 18% below ₪22: left out
    add_promo(conn, "a", "1", "p3", oreo, 5.0)
    for chain, store in (("a", "1"), ("b", "2"), ("c", "3")):
        conn.execute("INSERT OR IGNORE INTO snapshots VALUES (?,?,'promo',?)", (chain, store, day(0)))
    conn.commit()
    m = Market(conn, stores=[TargetStore("a", "1", "A"), TargetStore("b", "2", "B"), TargetStore("c", "3", "C")], at=TODAY)
    rows = stock_up_all(m)
    assert [(r["chain"], r["price"], r["category"]) for r in rows] == [("a", 30.0, "cleaning")]
    assert rows[0]["off_pct"] == 40.0 and rows[0]["chains"] == 3
