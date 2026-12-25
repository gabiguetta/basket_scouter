import pytest

from sales_finder import db, shopping
from sales_finder.config import TargetStore
from sales_finder.deals import Market
from tests.test_deals import TODAY, add_item, add_price, add_snapshots


@pytest.fixture
def conn(tmp_path):
    c = db.connect(tmp_path / "t.db")
    yield c
    c.close()


def test_free_text_items_and_keep_paste(conn):
    added = shopping.add(conn, "hh", ["☐ שיבולת שועל", "[ ] 2 חלב", "", "משהו לעוגה"])
    assert [(i["text"], i["qty"]) for i in added] == [("שיבולת שועל", 1), ("חלב", 2), ("משהו לעוגה", 1)]
    shopping.update(conn, "hh", added[0]["id"], checked=True)
    assert [i["text"] for i in shopping.items(conn, "hh")][-1] == "שיבולת שועל"     # checked go last
    assert shopping.delete(conn, "hh", checked_only=True) == 1
    assert [s["text"] for s in shopping.suggest(conn, "hh", "חל", [("חלב 3% תנובה", "07290004131074")])] == ["חלב", "חלב 3% תנובה"]


def test_quantity():
    assert shopping.parse_qty("2 חלב") == (2, "חלב")
    assert shopping.parse_qty("חלב x3") == (3, "חלב")
    assert shopping.parse_qty("חלב 3%") == (1, "חלב 3%")


def test_plan_matches_text(conn):
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, name, price in [
        ("a", "1001", "שיבולת שועל דקה 500", 6.0), ("b", "1002", "שיבולת שועל דקה 500 גרם", 20.0),
        ("a", "1003", "שוקולד חלב", 5.0),                          # not "milk"
        ("a", "1004", "חלב 3% 1 ליטר", 40.0), ("b", "1005", "חלב 1% 1 ליטר", 6.0)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "ab":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["שיבולת שועל", "חלב", "מברשת לבקבוקים"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    by = {i["text"]: i for i in p["items"]}
    assert by["שיבולת שועל"]["cheapest"]["store"] == "A" and by["שיבולת שועל"]["cheapest"]["match"] == "similar"
    assert by["חלב"]["cheapest"]["name"] == "חלב 1% 1 ליטר"
    assert {pr["name"] for pr in by["חלב"]["prices"]} == {"חלב 3% 1 ליטר", "חלב 1% 1 ליטר"}   # not chocolate
    assert p["unmatched"] == ["מברשת לבקבוקים"]
    assert p["best"]["store"] == "B" and "split" not in p    # one store per trip: no split


def test_a_product_chosen_once_is_remembered_for_the_same_words(conn):
    item = shopping.add(conn, "hh", ["נייר טואלט"])[0]
    shopping.update(conn, "hh", item["id"], product="07290103704155", product_name="לילי 32")
    shopping.delete(conn, "hh", item["id"])
    again = shopping.add(conn, "hh", ["נייר טואלט"])[0]
    assert again["product"] == "07290103704155" and again["product_name"] == "לילי 32"


def test_a_store_without_a_clear_match_does_not_offer_a_different_kind(conn):
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    add_item(conn, "a", "7290000001012", "חלב 3% 1 ליטר", gtin="7290000001012"); add_price(conn, "a", "1", "7290000001012", 6.0, 0, 0)
    add_item(conn, "b", "2002", "קיט קט שוקולד חלב"); add_price(conn, "b", "1", "2002", 4.0, 0, 0)
    add_item(conn, "b", "7290000001012", "תנובה חלב 3% 1 ליטר", gtin="7290000001012"); add_price(conn, "b", "1", "7290000001012", 7.0, 0, 0)   # brand first, same barcode
    add_item(conn, "b", "2004", "נודלס ביצים"); add_price(conn, "b", "1", "2004", 3.0, 0, 0)
    for c in "ab":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["חלב"])
    by_store = {pr["store"]: pr["name"] for pr in shopping.plan(m, shopping.items(conn, "hh"), [])["items"][0]["prices"]}
    assert by_store == {"A": "חלב 3% 1 ליטר", "B": "תנובה חלב 3% 1 ליטר"}


def test_far_pricier_similar_pick_is_left_out():
    found = {("a", "1"): {"price": 25.0, "match": "similar", "_per_unit": (3.9, "100 גרם")},
             ("b", "1"): {"price": 27.5, "match": "similar", "_per_unit": (4.3, "100 גרם")},
             ("c", "1"): {"price": 47.9, "match": "similar", "_per_unit": (4.8, "100 גרם")},
             ("d", "1"): {"price": 119.0, "match": "similar", "_per_unit": (11.9, "100 גרם")},   # smoked tuna
             ("e", "1"): {"price": 33.5, "match": "similar", "_per_unit": None}}
    assert set(shopping._drop_outliers(found)) == {("a", "1"), ("b", "1"), ("c", "1"), ("e", "1")}


def test_items_ticked_in_keep_arrive_checked(conn):
    out = shopping.add(conn, "o", ["☐ חלב", "☑ קפה", "[x] סוכר", "[ ] מלח"])
    assert [(i["text"], i["checked"]) for i in out] == [("חלב", False), ("קפה", True), ("סוכר", True), ("מלח", False)]


def test_a_different_kind_is_not_compared_as_the_same_product(conn):
    """"סוכר": white sugar at two stores; demerara / brown at the others is not "sugar" for comparing."""
    stores = [TargetStore(c, "1", c.upper()) for c in "abcd"]
    for c, code, name, price in [
        ("a", "1", "סוכר ארוז 1 ק\"ג", 5.5), ("b", "2", "סוכר 1 קג", 5.9),
        ("c", "3", "סוכר דמררה שקית 1קג", 9.9), ("d", "4", "סוכר חום בהיר 1 ק\"ג", 14.9),
        ("d", "5", "סוכר 1 ק\"ג", 6.4)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "abcd":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["סוכר"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    got = {pr["store"]: pr["name"] for pr in p["items"][0]["prices"]}
    assert got == {"A": "סוכר ארוז 1 ק\"ג", "B": "סוכר 1 קג", "D": "סוכר 1 ק\"ג"}      # D: its white sugar, C: none


def test_best_store_is_compared_like_for_like_not_by_item_count(conn):
    """A has every item but is expensive; B lacks one cheap item and is far cheaper overall."""
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, name, price in [
        ("a", "1", "קפה טורקי", 30.0), ("a", "2", "שמן קנולה", 20.0), ("a", "3", "מלח", 3.0),
        ("b", "4", "קפה טורקי", 15.0), ("b", "5", "שמן קנולה", 10.0)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "ab":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["קפה", "שמן", "מלח"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    assert p["best"]["store"] == "B" and p["best"]["items_found"] == 2
    assert (p["best"]["missing"], p["best"]["missing_cost"], p["best"]["estimated"]) == (["מלח"], 3.0, 28.0)


def test_a_store_with_the_whole_list_wins_over_a_tiny_saving(conn):
    """B lacks salt and is only 1 shekel cheaper like for like: not worth a second stop."""
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, name, price in [
        ("a", "1", "קפה טורקי", 16.0), ("a", "2", "שמן קנולה", 11.0), ("a", "3", "מלח", 3.0),
        ("b", "4", "קפה טורקי", 15.0), ("b", "5", "שמן קנולה", 10.0)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "ab":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["קפה", "שמן", "מלח"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    assert p["best"]["store"] == "A" and p["best"]["items_found"] == 3


def test_eggs_are_compared_by_size_class(conn):
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, name, price in [
        ("a", "1", "ביצים 12 יח גדול L", 14.2),
        ("b", "2", "ביצים M 12 יח", 13.4), ("b", "3", "ביצים L 12 יח*", 14.54)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "ab":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["ביצים L"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    names = {x["store"]: x["name"] for x in p["items"][0]["prices"]}
    assert names == {"A": "ביצים 12 יח גדול L", "B": "ביצים L 12 יח*"}


def test_trip_summary_usual_vs_cheapest_vs_online_and_pass_by_sales(conn):
    """C (usual), A (usually cheapest), V (online, + delivery), B (pass-by store with a shampoo sale)."""
    from sales_finder.deals import Offer
    stores = [TargetStore(c, "1", c.upper()) for c in "acvb"]
    for c, code, name, price in [
        ("a", "1", "חלב 3% 1 ליטר", 6.0), ("a", "2", "שמפו הד אנד שולדרס", 25.0),
        ("c", "3", "חלב 3% 1 ליטר", 7.0), ("c", "4", "שמפו הד אנד שולדרס", 30.0),
        ("v", "5", "חלב 3% 1 ליטר", 6.5), ("v", "6", "שמפו הד אנד שולדרס", 28.0),
        ("b", "7", "שמפו הד אנד שולדרס", 32.0)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "acvb":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    m.memo["cheapest_store"] = ("a", "1")
    shopping.add(conn, "hh", ["חלב", "שמפו"])
    items = shopping.items(conn, "hh")
    import sales_finder.shopping as sh
    real = sh._price_item
    def fake(market, key, item, *a, **k):       # B runs a sale on the shampoo: 20 instead of 32
        r = real(market, key, item, *a, **k)
        if r and key == ("b", "1"):
            r.update(price=20.0, offer="שמפו ב-20")
        return r
    sh._price_item = fake
    try:
        p = shopping.plan(m, items, [], usual_store=("c", "1"), online=frozenset({("v", "1")}))
    finally:
        sh._price_item = real
    t = p["trip"]
    # A saves ₪6 on a ₪37 list: under ₪15, not worth the trip; V with delivery costs far more: not an option
    assert t["priced_items"] == 2 and t["cheapest"] is None and t["online"] is None and t["usual"] is None
    assert [(d["store"], [x["text"] for x in d["items"]]) for d in t["drop_in"]] == [("B", ["שמפו"])]
    assert t["drop_in"][0]["items"][0]["instead"] == 30.0


def test_trip_options_appear_when_they_change_the_decision(conn):
    stores = [TargetStore(c, "1", c.upper()) for c in "acv"]
    for c, code, name, price in [
        ("a", "1", "נוזל כביסה 3 ליטר", 20.0), ("a", "2", "קפה טורקי 500 גרם", 20.0),
        ("c", "3", "נוזל כביסה 3 ליטר", 45.0), ("c", "4", "קפה טורקי 500 גרם", 40.0),
        ("v", "5", "נוזל כביסה 3 ליטר", 25.0), ("v", "6", "קפה טורקי 500 גרם", 25.0)]:
        add_item(conn, c, code, name)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "acv":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    m.memo["cheapest_store"] = ("a", "1")
    shopping.add(conn, "hh", ["נוזל כביסה", "קפה"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [], usual_store=("c", "1"), online=frozenset({("v", "1")}))
    t = p["trip"]
    assert (t["usual"]["estimated"], t["cheapest"]["estimated"]) == (85.0, 40.0)       # saves ₪45: worth the trip
    assert t["online"]["with_delivery"] == 85.9      # ₪85.90 against ₪85 at the usual store: an option
    # the bottom line counts delivery: V's goods are far cheaper than C's, but not once delivered; A wins
    assert [(st["store"], st["final"]) for st in p["stores"]] == [("A", 40.0), ("C", 85.0), ("V", 85.9)]
    # at a ₪20 fee V costs less than C
    fee, shopping.DEFAULT_DELIVERY = shopping.DEFAULT_DELIVERY, 20.0
    try:
        p = shopping.plan(m, shopping.items(conn, "hh"), [], usual_store=("c", "1"), online=frozenset({("v", "1")}))
    finally:
        shopping.DEFAULT_DELIVERY = fee
    assert [(st["store"], st["final"]) for st in p["stores"]] == [("A", 40.0), ("V", 70.0), ("C", 85.0)]
    # an online shop that takes no order this small is no option and never the bottom line
    shopping.ONLINE_MIN_ORDER["v"] = 60.0
    try:
        p = shopping.plan(m, shopping.items(conn, "hh"), [], usual_store=("c", "1"), online=frozenset({("v", "1")}))
    finally:
        del shopping.ONLINE_MIN_ORDER["v"]
    v = next(st for st in p["stores"] if st["store"] == "V")
    assert p["trip"]["online"] is None and (v["enough"], v["min_order"]) == (False, 60.0)


def test_quantities_are_read_and_kept_apart_from_the_text():
    for text, want in [("2 חלב", (2, "חלב")), ("חלב 2", (2, "חלב")), ("חלב x3", (3, "חלב")), ("שני חלב", (2, "חלב")),
                       ("חלב 3%", (1, "חלב 3%")), ("במבה 80", (1, "במבה 80")), ("פמפרס מידה 5", (1, "פמפרס מידה 5"))]:
        assert shopping.parse_qty(text) == want, text


def test_adding_an_item_already_on_the_list_adds_to_its_quantity(conn):
    shopping.add(conn, "hh", ["2 חלב"])
    again = shopping.add(conn, "hh", ["חלב"])
    items = shopping.items(conn, "hh")
    assert [(i["text"], i["qty"]) for i in items] == [("חלב", 3)] and again[0]["merged"]
    shopping.update(conn, "hh", items[0]["id"], qty=1)
    assert shopping.items(conn, "hh")[0]["qty"] == 1


def test_my_products_groups_variants_into_one_product(conn):
    """Cottage of two brands/kashrut is one product; 9% and 5% stay apart."""
    from sales_finder import history
    from sales_finder.personal import UsualProduct, families
    stores = [TargetStore("a", "1", "A")]
    for code, name, gtin in [("1", "קוטג' מהדרין 9% 250 גרם", "7290000001012"), ("2", "קוטג' 9% שומן 250ג", "7290000001029"),
                             ("3", "קוטג' 5% 250 גרם", "7290000001036")]:
        add_item(conn, "a", code, name, gtin)
        add_price(conn, "a", "1", code, 5.0, 0, 0)
    add_snapshots(conn, "a", "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    ps = [UsualProduct("07290000001012", name="קוטג' מהדרין 9% 250 גרם", times=2),
          UsualProduct("07290000001029", name="קוטג' 9% שומן 250ג", times=1),
          UsualProduct("07290000001036", name="קוטג' 5% 250 גרם", times=1),
          UsualProduct("33", "a", name="שקית", times=3)]
    fams = families(m, ps)
    assert [[p.name for p in f.members] for f in fams] == [
        ["קוטג' מהדרין 9% 250 גרם", "קוטג' 9% שומן 250ג"], ["קוטג' 5% 250 גרם"]]


def test_the_chosen_product_leads_over_similar_ones(conn):
    """Whatever plain chicken breast costs, the item is about the product they chose; a store without
    it is listed last with what it does sell."""
    stores = [TargetStore(c, "1", c.upper()) for c in "abc"]
    for c, code, name, price, gtin in [
        ("a", "1", "חזה עוף פרימיום", 49.9, "111"), ("b", "2", "חזה עוף טרי", 49.9, None),
        ("c", "3", "חזה עוף טרי ארוז", 34.9, None), ("c", "4", "חזה עוף פרימיום", 52.9, "111")]:
        add_item(conn, c, code, name, gtin)
        add_price(conn, c, "1", code, price, 0, 0)
    conn.execute("UPDATE items SET is_weighted = 1")
    for c in "abc":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    item = shopping.add(conn, "hh", ["חזה עוף"])[0]
    shopping.update(conn, "hh", item["id"], product="111", product_name="חזה עוף פרימיום")
    row = shopping.plan(m, shopping.items(conn, "hh"), [])["items"][0]
    assert (row["cheapest"]["store"], row["cheapest"]["price"], row["cheapest"]["match"]) == ("A", 49.9, "exact")
    assert [(x["store"], x["price"], x["match"]) for x in row["prices"]] == [
        ("A", 49.9, "exact"), ("C", 52.9, "exact"), ("B", 49.9, "similar")]
    assert row["tied"] == []        # B's is another product
    conn.execute("UPDATE price_history SET price = 49.9 WHERE chain = 'c'")
    row = shopping.plan(Market(conn, stores=stores, at=TODAY), shopping.items(conn, "hh"), [])["items"][0]
    assert (row["cheapest"]["match"], row["tied"]) == ("exact", ["C"])


def test_construct_plural_and_abbreviation_match_potatoes():
    words = shopping._words("תפוחי אדמה")
    assert shopping._matches('תפו"א לבן', words) == 2 and shopping._matches("תפוח אדמה אדום ארוז", words) == 2
    assert shopping._matches("תפוזים", shopping._words("תפוח")) == 0


def _plan(conn, rows, text, **item):
    """Plan one item; rows: (chain, name, price, weighted, grams, gtin)."""
    chains = sorted({r[0] for r in rows})
    for n, (c, name, price, weighted, grams, gtin) in enumerate(rows):
        add_item(conn, c, str(n), name, gtin)
        conn.execute("UPDATE items SET is_weighted = ?, quantity = ? WHERE chain = ? AND item_code = ?", (weighted, grams, c, str(n)))
        add_price(conn, c, "1", str(n), price, 0, 0)
    for c in chains:
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=[TargetStore(c, "1", c.upper()) for c in chains], at=TODAY)
    it = {"id": 1, "text": text, "product": None, "product_name": None, "checked": False, "qty": 1, **item}
    return shopping.plan(m, [it], [])["items"][0]


def test_apples_are_not_potatoes(conn):
    row = _plan(conn, [("a", "תפוח אדמה לבן", 4.9, 1, 1000, None), ("a", "תפוח עץ גלה", 12.9, 1, 1000, None),
                       ("b", "תפו\"א", 5.9, 1, 1000, None), ("b", "תפוח סמיט", 11.9, 1, 1000, None)], "תפוחים")
    assert {p["name"] for p in row["prices"]} <= {"תפוח עץ גלה", "תפוח סמיט"} and row["prices"]


def test_words_with_an_apostrophe_are_one_word():
    w = shopping._words
    assert shopping._matches("צ'יפס קפוא", w("ציפס")) and shopping._matches("ציפס", w("צ'יפס"))
    assert shopping._matches("מקסימה ג'ל כביסה", w("ג'ל כביסה")) and not shopping._matches("יין לבן", w("ג'ין"))


def test_plural_with_a_final_letter_finds_the_singular():
    assert shopping._matches("מלפפון", shopping._words("מלפפונים")) == 2
    assert shopping._matches("סוכריות", shopping._words("סוכר")) == 0 and shopping._matches("חלבה", shopping._words("חלב")) == 0


def test_another_form_stands_in_only_when_no_store_has_the_thing(conn):
    row = _plan(conn, [("a", "קפה קר שיבולת שועל", 5.0, 0, 200, None), ("a", "קפה טורקי", 12.0, 0, 200, None),
                       ("b", "משקה קפה קר", 4.0, 0, 200, None)], "קפה")
    assert [p["name"] for p in row["prices"]] == ["קפה טורקי"]


def test_only_the_same_pack_stands_in_for_a_chosen_product(conn):
    rows = [("a", "צ'יפס קלאסי קפוא 1.5 קג", 19.9, 0, None, "111"), ("b", "צ'יפס קפוא קלאסי", 12.9, 0, 1000, "222"),
            ("c", "צ'יפס קפוא 1.5 ק\"ג", 18.9, 0, None, "333"), ("d", "צ'יפס קפוא", 9.9, 0, None, "444")]
    row = _plan(conn, rows, "צ'יפס", product="111", product_name="צ'יפס קלאסי קפוא 1.5 קג")
    assert [(p["store"], p["price"]) for p in row["prices"]] == [("A", 19.9), ("C", 18.9)]
    assert row["cheapest"]["store"] == "A"


def test_a_smaller_pack_is_not_a_cheaper_alternative(conn):
    rows = [("a", "מים נביעות שישייה", 15.9, 0, 9000, "111"), ("b", "מים נביעות בקבוק", 2.9, 0, 500, "222"),
            ("b", "מים נביעות שישייה זוג", 15.9, 0, 9000, "111")]
    row = _plan(conn, rows, "מים נביעות", product="111", product_name="מים נביעות שישייה")
    assert row["cheapest"]["price"] == 15.9


def test_price_per_kilo_is_not_compared_with_a_box(conn):
    rows = [("a", "עגבניות שרי לובלו", 18.9, 1, 1000, "111"), ("b", "עגבניות שרי ארוז", 9.9, 0, 1000, "222")]
    row = _plan(conn, rows, "עגבניות שרי", product="111", product_name="עגבניות שרי לובלו")
    assert [p["price"] for p in row["prices"]] == [18.9]
    assert shopping._kilo_pack("תמר 1 ק\"ג") and not shopping._kilo_pack("עגבניות שרי ארוז") and not shopping._kilo_pack("אורז 5 ק\"ג")


def test_diaper_size_typed_is_the_size_priced(conn):
    row = _plan(conn, [("a", "פמפרס פרימיום מידה 5 24 יח", 60.0, 0, 24, None), ("a", "פמפרס פרימיום מידה 1 44 יח", 50.0, 0, 44, None),
                       ("b", "פמפרס פרימיום מידה 3 33 יח", 40.0, 0, 33, None)], "פמפרס מידה 5")
    assert [p["name"] for p in row["prices"]] == ["פמפרס פרימיום מידה 5 24 יח"]


def test_amounts_that_are_not_amounts():
    for text in ("12 ביצים", "פמפרס 5", "7 אפ"):
        assert shopping.parse_qty(text) == (1, text)
    assert shopping._words("2 קילו עגבניות") == ["עגבניות"] and shopping._words("קילו") == ["קילו"]


def test_editing_and_unlinking_an_item(conn):
    i = shopping.add(conn, "hh", ["סוכר"], product="1", product_name="סוכר סוגת")[0]["id"]
    assert shopping.update(conn, "hh", i, text="סוכר", qty=2)["product"] == "1"        # same words: still that product
    assert shopping.update(conn, "hh", i, text="3 מלח") | {"updated_at": 0} == {
        **shopping.items(conn, "hh")[0], "text": "מלח", "qty": 3, "product": None, "product_name": None, "updated_at": 0}
    with pytest.raises(ValueError):
        shopping.update(conn, "hh", i, text="  ")
    j = shopping.add(conn, "hh", ["קפה"], product="2", product_name="קפה עלית")[0]["id"]
    shopping.update(conn, "hh", j, unlink=True)
    shopping.delete(conn, "hh", j)
    again = shopping.add(conn, "hh", ["קפה"])[0]
    assert again["product"] is None and again["id"] != j


def test_an_id_is_never_used_twice(conn, monkeypatch):
    monkeypatch.setattr(shopping.time, "time", lambda: 1_800_000_000.0)      # all in the same millisecond
    seen = []
    for _ in range(5):
        seen.append(shopping.add(conn, "hh", ["קפה"])[0]["id"])
        shopping.delete(conn, "hh", seen[-1])
    assert len(set(seen)) == 5


def test_a_product_added_under_words_already_listed(conn):
    shopping.add(conn, "hh", ["חלב"])
    assert shopping.add(conn, "hh", ["חלב"], product="1", product_name="חלב 3%")[0]["product"] == "1"
    shopping.add(conn, "hh", ["חלב"], product="2", product_name="חלב סויה")
    assert [(i["product"], i["qty"]) for i in shopping.items(conn, "hh")] == [("1", 2), ("2", 1)]


def test_every_change_changes_the_version(conn):
    i = shopping.add(conn, "hh", ["א"])[0]["id"]
    seen = {shopping.version(conn, "hh")}
    for q in range(2, 8):
        shopping.update(conn, "hh", i, qty=q)
        seen.add(shopping.version(conn, "hh"))
    assert len(seen) == 7


def _listing(regular, *offers):
    from sales_finder.deals import Listing
    from sales_finder.pricing import Offer
    return Listing("a", "1", "1", None, "קמח", None, None, None, False, regular,
                   [Offer(str(i), f"{int(n)} ב-{round(u * n)}", u, n, False, None, None) for i, (n, u) in enumerate(offers)])


@pytest.mark.parametrize("regular, offer, qty, price, buy, pay, tip", [
    (4.0, (3, 3.33), 1, 4.0, 1, 4.0, True),         # one flour costs ₪4, not ₪3.33
    (4.0, (3, 3.33), 2, 8.0, 2, 8.0, True),         # a third would save ₪2: not worth it
    (4.0, (3, 3.33), 3, 10.0, 3, 10.0, False),      # the offer as it is
    (4.0, (3, 3.33), 4, 14.0, 4, 14.0, False),    # three at the offer, one at the shelf price
    (12.0, (3, 8.0), 2, 16.0, 3, 24.0, False),      # a third for nothing: take three
    (3.0, (3, 1.67), 2, 3.33, 3, 5.0, False),       # three cost less than two
    (20.0, (3, 6.0), 1, 18.0, 3, 18.0, False),      # three cost less than one: that's what one costs
    (19.9, (3, 6.63), 1, 19.9, 1, 19.9, True),      # three for the price of one, when one is wanted: only a tip
    (15.0, (3, 12.0), 2, 24.0, 3, 36.0, False),     # saves ₪9 of ₪45
    (15.0, (6, 7.0), 1, 15.0, 1, 15.0, True),       # six when one is needed: no
    (15.0, (2, 10.0), 1, 10.0, 2, 20.0, False),     # two for 20 instead of 30
    (10.0, (1, 7.0), 2, 14.0, 2, 14.0, False),      # a plain sale
])
def test_multi_buy_offers_count_only_for_what_is_worth_buying(regular, offer, qty, price, buy, pay, tip):
    b = shopping.pay_for(_listing(regular, offer), qty)
    assert (b["price"], b["buy"], b["pay"], b["tip"] is not None) == (price, buy, pay, tip)


def test_plan_totals_are_what_is_paid_and_stores_compare_the_same_amount(conn):
    from tests.test_deals import add_promo
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, price in [("a", "1", 15.0), ("b", "2", 14.0)]:
        add_item(conn, c, code, "שמפו קרמי")
        add_price(conn, c, "1", code, price, 0, 0)
        add_snapshots(conn, c, "1", [0])
    add_promo(conn, "a", "1", "p", "1", 30.0, qty=3, desc="3 ב-30")
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["2 שמפו"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    a = next(st for st in p["stores"] if st["store"] == "A")
    assert (a["total"], a["extra"], a["estimated"]) == (30.0, 10.0, 20.0)       # pays 30 for 3; 2 of them are 20
    assert p["items"][0]["cheapest"]["store"] == "A" and p["items"][0]["cheapest"]["buy"] == 3
    shopping.update(conn, "hh", shopping.items(conn, "hh")[0]["id"], qty=1)
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    assert p["items"][0]["cheapest"]["store"] == "B"        # one unit is ₪14 there and ₪15 at A


def test_buying_more_must_beat_the_planned_amount_elsewhere(conn):
    """2 for 30 looks good next to a 25 shelf price, but one costs 16 at the other store."""
    from tests.test_deals import add_promo
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, price in [("a", "1", 25.0), ("b", "2", 16.0)]:
        add_item(conn, c, code, "שמפו קרמי")
        add_price(conn, c, "1", code, price, 0, 0)
        add_snapshots(conn, c, "1", [0])
    add_promo(conn, "a", "1", "p", "1", 30.0, qty=2, desc="2 ב-30")
    conn.commit()
    shopping.add(conn, "hh", ["שמפו"])
    row = shopping.plan(Market(conn, stores=stores, at=TODAY), shopping.items(conn, "hh"), [])["items"][0]
    assert (row["cheapest"]["store"], row["cheapest"]["price"], row["as_planned"]) == ("B", 16.0, None)
    a = next(x for x in row["prices"] if x["store"] == "A")
    assert (a["price"], a["buy"], a["tip"]) == (25.0, 1, {"unit_price": 15.0, "buy": 2, "condition": None})
    conn.execute("UPDATE promotion_items SET discounted_price = 20"); conn.commit()      # 10 each: worth taking two
    row = shopping.plan(Market(conn, stores=stores, at=TODAY), shopping.items(conn, "hh"), [])["items"][0]
    assert (row["cheapest"]["store"], row["cheapest"]["buy"], row["cheapest"]["pay"]) == ("A", 2, 20.0)
    assert row["as_planned"] == {"store": "B", "price": 16.0}
    assert not [f for f in row["cheapest"] if f.startswith("_")]


def test_limits_and_minimum_purchases():
    from sales_finder.deals import Listing
    from sales_finder.pricing import Offer, offer_limits
    def lst(regular, unit, n, desc):
        return Listing("a", "1", "1", None, "פסטה", None, None, None, False, regular,
                       [Offer("1", desc, unit, n, False, None, None, (), *offer_limits(desc, n))])
    pay = lambda l, q, spend=0.0: shopping.pay_for(l, q, spend=spend)["pay"]
    three = lst(10.0, 5.0, 1, "פסטה ב5 מו3")
    assert [pay(three, q) for q in (1, 3, 5)] == [5.0, 15.0, 35.0]          # the 4th and 5th at full price
    basket = lst(10.0, 5.0, 1, "פסטה ב5 מעל 75")
    assert (pay(basket, 1), pay(basket, 1, 74.9), pay(basket, 1, 75)) == (10.0, 10.0, 5.0)
    assert pay(lst(10.0, 5.0, 1, "פסטה ב5 בקניה מעל"), 1, 500) == 10.0       # the amount is cut off: don't promise it
    rounds = lst(10.0, 5.0, 2, "2ב10 מוגבל 2 מנות")
    assert [pay(rounds, q) for q in (4, 6)] == [20.0, 40.0]
    assert pay(lst(10.0, 2.5, 4, "4ב10 מעל 75 מו8"), 12, 80) == 60.0


def test_an_offer_with_a_minimum_purchase_counts_once_the_list_reaches_it(conn):
    from tests.test_deals import add_promo
    add_item(conn, "a", "1", "פסטה פנה"); add_price(conn, "a", "1", "1", 6.0, 0, 0)
    add_item(conn, "a", "2", "מטרנה שלב 1"); add_price(conn, "a", "1", "2", 80.0, 0, 0)
    add_snapshots(conn, "a", "1", [0])
    add_promo(conn, "a", "1", "p", "1", 2.8, desc="פסטה ב2.80 מעל 75 מו3")
    conn.commit()
    m = Market(conn, stores=[TargetStore("a", "1", "A")], at=TODAY)
    shopping.add(conn, "hh", ["פסטה"])
    c = shopping.plan(m, shopping.items(conn, "hh"), [])["items"][0]["cheapest"]
    assert (c["price"], c["offer"], c["tip"]) == (6.0, None, {"unit_price": 2.8, "buy": 1, "condition": 'בקנייה מעל 75 ש"ח'})
    shopping.add(conn, "hh", ["מטרנה"])
    p = shopping.plan(m, shopping.items(conn, "hh"), [])
    assert next(i for i in p["items"] if i["text"] == "פסטה")["cheapest"]["price"] == 2.8


@pytest.fixture
def typed(conn):
    from sales_finder import search
    add_item(conn, "a", "1", "חלב 3% תנובה"); add_price(conn, "a", "1", "1", 6.0, 0, 0)
    add_item(conn, "a", "2", "חלב 1% תנובה"); add_price(conn, "a", "1", "2", 5.0, 0, 0)
    for i in range(3):
        add_item(conn, "a", f"3{i}", f"נייר טואלט לילי {i}"); add_price(conn, "a", "1", f"3{i}", 30.0 + i, 0, 0)
    add_item(conn, "a", "4", "קוטג' 5%"); add_price(conn, "a", "1", "4", 6.0, 0, 0)
    add_item(conn, "a", "5", "סבון כלים פיירי"); add_price(conn, "a", "1", "5", 9.0, 0, 0)
    add_snapshots(conn, "a", "1", [0]); conn.commit()
    m = Market(conn, stores=[TargetStore("a", "1", "A")], at=TODAY)
    def find(text):
        c = shopping.plan(m, [{"id": 1, "text": text, "product": None, "product_name": None, "checked": False, "qty": 1}], [])["items"][0]["cheapest"]
        return c and c["name"]
    find.search = lambda q: [r["name"] for r in search.search(m, q)]
    return find


@pytest.mark.parametrize("text, name", [
    ("3% חלב", "חלב 3% תנובה"), ("חלב 3 %", "חלב 3% תנובה"), ("חָלָב 3%", "חלב 3% תנובה"), ("חלב 3%!", "חלב 3% תנובה"),
    ("קוטג\u2019", "קוטג' 5%"), ("קוטג\u05f3 (הקטן)", "קוטג' 5%"), ("קוטג'/גבינה", "קוטג' 5%"),
    ("ניר טואלט", "נייר טואלט לילי 0"), ("טואלט נייר", "נייר טואלט לילי 0"), ("נוזל לשטיפת כלים", "סבון כלים פיירי"),
    ("משהו לשבת", None), ("הפתעה ליוסי", None), ("!!!", None),
])
def test_the_way_people_type(typed, text, name):
    assert typed(text) == name


def test_search_forgives_a_typo_only_when_nothing_matches(typed):
    assert typed.search("ניר טואלט") == ["נייר טואלט לילי"]
    assert typed.search("סבון כל") == ["סבון כלים פיירי"] and typed.search("בלהבלה") == []


def test_a_products_name_and_barcode_are_kept_as_they_are(conn):
    """Added from a product page: 13 digits, and "4*56" is the pack."""
    name = "מגב.האגיס ללא בישום 4*56"
    a = shopping.add(conn, "hh", [name], "7290004131074", name)[0]
    assert (a["text"], a["qty"], a["product"]) == (name, 1, "07290004131074")
    b = shopping.add(conn, "hh", ["חלב"])[0]
    assert shopping.update(conn, "hh", b["id"], product="7290004131074")["product"] == "07290004131074"
    # rows saved before that are put right when the server starts
    conn.execute("UPDATE shopping_items SET product = '7290004131074'")
    shopping.migrate(conn)
    assert {i["product"] for i in shopping.items(conn, "hh")} == {"07290004131074"}


def test_loose_vegetables_are_counted_by_the_piece(conn):
    stores = [TargetStore(c, "1", c.upper()) for c in "ab"]
    for c, code, name, price in [("a", "1", "מלפפון", 9.9), ("b", "2", "מלפפון", 5.0), ("a", "3", "אבטיח", 4.0), ("b", "4", "אבטיח", 5.0)]:
        add_item(conn, c, code, name)
        conn.execute("UPDATE items SET is_weighted = 1, quantity = 1, unit_qty = 'קילו'")
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "ab":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["4 מלפפון", "2 אבטיח", "3 קילו מלפפון"])
    def plan(pieces):
        return [(i["text"], i["cheapest"]["price"], i["cheapest"].get("kg")) for i in
                shopping.plan(m, shopping.items(conn, "hh"), [], pieces=pieces)["items"]]
    assert plan(True) == [("מלפפון", 2.0, 0.4), ("אבטיח", 8.0, None), ("קילו מלפפון", 15.0, None)]
    assert plan(False)[0] == ("מלפפון", 20.0, None)      # an older app would call it a price per kilo


def test_white_is_not_dairy():
    from sales_finder.categories import category
    assert [category(n) for n in ("סוכר לבן 1 קג", "קמח לבן", "פלפל לבן טחון", "לבנה 5%")] == ["pantry", "pantry", "pantry", "dairy"]



def test_a_store_without_the_chosen_brand_shows_the_one_they_buy_there(conn):
    """Chosen: one brand's sugar, which A calls plain and B calls white. C sells it only in a pricey jar,
    and its own brand, which they've bought there, stands in. Another size of eggs never does."""
    stores = [TargetStore(c, "1", c.upper()) for c in "abc"]
    sugar, own, eggs_l, eggs_m = "07290000000017", "07290000000024", "07290000000031", "07290000000048"
    for c, code, gtin, name, price in [
        ("a", "1", sugar, "סוכר 1 ק\"ג", 5.5), ("b", "1", sugar, "סוכר לבן 1 ק\"ג", 5.9),
        ("c", "2", own, "סוכר לבן 1 ק\"ג זול", 4.9), ("c", "3", "07290000000055", "סוכר דמררה 1 ק\"ג", 3.0),
        ("a", "4", eggs_l, "ביצים L 12 יח", 14.0), ("c", "5", eggs_m, "ביצים M 12 יח", 10.0),
        ("c", "6", "07290000000062", "ביצים L 12 יח", 15.0)]:
        add_item(conn, c, code, name, gtin=gtin)
        add_price(conn, c, "1", code, price, 0, 0)
    for c in "abc":
        add_snapshots(conn, c, "1", [0])
    conn.commit()
    m = Market(conn, stores=stores, at=TODAY)
    shopping.add(conn, "hh", ["סוכר"], product=sugar, product_name="סוכר 1 ק\"ג")
    shopping.add(conn, "hh", ["ביצים L"], product=eggs_l, product_name="ביצים L 12 יח")
    p = shopping.plan(m, shopping.items(conn, "hh"), [("סוכר זול", own, 1), ("ביצים M", eggs_m, 1)])
    at_c = [next(x["price"] for x in i["prices"] if x["store"] == "C") for i in p["items"]]
    assert at_c == [4.9, 15.0]
