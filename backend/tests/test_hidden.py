"""Hiding products from the deal lists: exact, literal and reversible."""
import pytest

from sales_finder import db, hidden, household, personal
from sales_finder.config import TargetStore
from sales_finder.deals import Market
from sales_finder.receipt import Line, ParsedReceipt, save
from test_deals import TODAY, add_item, add_price, add_snapshots

DEV = "his"
STORES = [TargetStore(c, "1", c.upper()) for c in "abc"]
WHISKY, WHISKY2, COCONUT, CREAM = "7290000000015", "7290000000022", "7290000000039", "7290000000046"


@pytest.fixture
def conn(tmp_path):
    c = db.connect(tmp_path / "t.db")
    for code, name in ((WHISKY, "וויסקי מקאלן 12 שנה 700 מ\"ל"), (WHISKY2, "וויסקי גלן 700 מ\"ל"),
                       (COCONUT, "קרם קוקוס 400 מ\"ל"), (CREAM, "קרם ידיים 100 מ\"ל")):
        for s, price in zip("abc", (10.0, 15.0, 16.0)):
            add_item(c, s, code, name, "0" + code)
            add_price(c, s, "1", code, price, 0, 0)
    for s in "abc":
        add_snapshots(c, s, "1", [0])
    c.commit()
    yield c
    c.close()


def listed(conn, dev=DEV):
    m = Market(conn, stores=STORES, at=TODAY)
    return {r["name"].split(" ")[0] + " " + r["name"].split(" ")[1]
            for r in m.cheaper(("a", "1"), hidden=hidden.load(conn, dev))}


ALL = {"וויסקי מקאלן", "וויסקי גלן", "קרם קוקוס", "קרם ידיים"}


def test_words_of_a_name():
    assert hidden.words_of("וויסקי מקאלן 12 שנה 700 מ\"ל") == ("וויסקי", "מקאלן", "שנה")
    assert hidden.words_of("צ'יפס דק 1.5 ק\"ג") == ("צ'יפס", "דק")
    assert hidden.words_of("מיץ תפוזים,2ליטר") == ("מיץ", "תפוזים")
    assert hidden.words_of("500 גרם") == hidden.words_of(None) == ()


def test_one_product_and_back(conn):
    assert listed(conn) == ALL
    hidden.hide(conn, DEV, "product", "0" + WHISKY, "וויסקי מקאלן 12 שנה 700 מ\"ל")
    assert listed(conn) == ALL - {"וויסקי מקאלן"}
    assert listed(conn, "someone else") == ALL
    assert hidden.restore(conn, DEV, "product", "0" + WHISKY) == 1
    assert listed(conn) == ALL


def test_a_word_is_literal_and_whole(conn):
    hidden.hide(conn, DEV, "words", "וויסקי", None)
    assert listed(conn) == {"קרם קוקוס", "קרם ידיים"}
    hidden.restore(conn, DEV)
    hidden.hide(conn, DEV, "words", "ידיים קרם", None)       # all the words, any order
    assert listed(conn) == ALL - {"קרם ידיים"}               # the coconut cream stays
    hidden.restore(conn, DEV)
    hidden.hide(conn, DEV, "words", "קר", None)              # not part of a word
    assert listed(conn) == ALL
    with pytest.raises(ValueError):
        hidden.hide(conn, DEV, "words", "700 גרם", None)     # would match everything


def test_a_word_never_hides_what_they_buy_but_hiding_it_does(conn):
    save(conn, ParsedReceipt([Line(WHISKY2, qty=1, unit_price=10, total=10)], "2026-12-20 10:00:00", 10), ("a", "1"), DEV)
    hidden.hide(conn, DEV, "words", "וויסקי", None)
    assert listed(conn) == ALL - {"וויסקי מקאלן"}
    m = Market(conn, stores=STORES, at=TODAY)
    mine = lambda: [a["name"] for s in personal.alerts(conn, m, m, DEV)["stores"] for a in s["alerts"]]
    assert len(mine()) == 1
    hidden.hide(conn, DEV, "product", "0" + WHISKY2, None)
    assert mine() == [] and listed(conn) == {"קרם קוקוס", "קרם ידיים"}


def test_shared_in_the_household_and_copied_on_leaving(conn):
    hidden.hide(conn, "hers", "words", "וויסקי", None)
    code = household.invite(conn, DEV)["code"]
    household.join(conn, "hers", code, ["a:1"])
    hh = household.owner(conn, DEV)
    assert listed(conn, hh) == {"קרם קוקוס", "קרם ידיים"}
    household.leave(conn, "hers")
    assert listed(conn, "hers") == listed(conn, hh) == {"קרם קוקוס", "קרם ידיים"}


def test_alert_cache_notices_a_change(conn):
    from sales_finder import history
    before = history.personal_version(conn, DEV)
    hidden.hide(conn, DEV, "words", "וויסקי", None)
    assert history.personal_version(conn, DEV) != before
