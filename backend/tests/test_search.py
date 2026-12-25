import pytest

from sales_finder import db, search
from sales_finder.config import TargetStore
from sales_finder.deals import Market
from sales_finder.personal import UsualProduct
from tests.test_deals import TODAY, add_item, add_price, add_snapshots


@pytest.fixture
def market(tmp_path):
    conn = db.connect(tmp_path / "t.db")
    for chain in ("A", "B"):
        add_snapshots(conn, chain, "1", [0])
    add_item(conn, "A", "1", "חטיף במבה 80 גרם", gtin="7290000001012")
    add_item(conn, "B", "1", "במבה אסם 80 גרם", gtin="7290000001012")
    add_item(conn, "A", "2", "ביסלי גריל", gtin="7290000001029")
    add_price(conn, "A", "1", "1", 4.9, 1, 0)
    add_price(conn, "B", "1", "1", 3.9, 1, 0)
    add_price(conn, "A", "1", "2", 5.0, 1, 0)
    # produce: each chain its own code and spelling, sold by weight
    for chain, code, name, price in (("A", "285", "עגבניה", 7.9), ("B", "77", "עגבניות ישראל שקיל", 9.9)):
        add_item(conn, chain, code, name)
        conn.execute("UPDATE items SET is_weighted = 1 WHERE chain = ? AND item_code = ?", (chain, code))
        add_price(conn, chain, "1", code, price, 1, 0)
    conn.commit()
    m = Market(conn, stores=[TargetStore("A", "1", "A"), TargetStore("B", "1", "B")], at=TODAY)
    yield m
    conn.close()


def test_as_you_type_finds_a_product_with_its_cheapest_store(market):
    r = search.search(market, "במב")
    assert r[0]["kind"] == "product" and r[0]["key"] == "7290000001012"
    assert (r[0]["price"], r[0]["store"], r[0]["stores"]) == (3.9, "B", 2)
    assert all("ביסלי" not in x["name"] for x in r)


def test_produce_is_one_result_across_spellings_and_chains(market):
    r = search.search(market, "עגבניות")
    assert len(r) == 1 and r[0]["kind"] == "name" and r[0]["is_weighted"]
    assert (r[0]["price"], r[0]["stores"]) == (7.9, 2)
    page = search.lookup_name(market, r[0]["key"])
    assert [(s["store"], s["effective_price"], s["match"]) for s in page["stores"]] == [("A", 7.9, "same"), ("B", 9.9, "same")]


def test_what_the_household_bought_comes_first_with_what_it_paid(market):
    usual = [UsualProduct("7290000001029", name="ביסלי גריל", times=3, last_paid=5.5)]
    r = search.search(market, "ב", usual)   # one letter is too short: no results
    assert r == []
    r = search.search(market, "בי", usual)
    assert r[0]["name"] == "ביסלי גריל" and r[0]["bought"] == 3 and r[0]["paid"] == 5.5


def test_the_whole_word_comes_before_longer_ones(tmp_path):
    conn = db.connect(tmp_path / "t.db")
    add_snapshots(conn, "A", "1", [0])
    for code, name, price, weighted in (("1", "תפוח אדמה לבן", 4.9, 1), ("2", "תפוח עץ גלה", 12.9, 1),
                                        ("3", "תפוחי אדמה חתוכים לצ'יפס", 15.0, 0), ("4", "מקסימה ג'ל כביסה", 27.5, 0)):
        add_item(conn, "A", code, name, gtin=f"729000000200{code}")
        conn.execute("UPDATE items SET is_weighted = ? WHERE item_code = ?", (weighted, code))
        add_price(conn, "A", "1", code, price, 1, 0)
    conn.commit()
    m = Market(conn, stores=[TargetStore("A", "1", "A")], at=TODAY)
    names = lambda q: [r["name"] for r in search.search(m, q)]
    assert names("תפוחים")[0] == "תפוח עץ גלה"
    assert names("תפוחי אדמה")[0] == "תפוח אדמה לבן" and "תפוח עץ גלה" not in names("תפוחי אדמה")
    assert names("ג'ל כביסה") == ["מקסימה ג'ל כביסה"]
    bought = [UsualProduct("7290000002001", name="תפוח אדמה לבן", times=5, last_paid=4.9)]
    assert search.search(m, "תפוחים", bought)[0]["name"] == "תפוח עץ גלה"
    conn.close()
