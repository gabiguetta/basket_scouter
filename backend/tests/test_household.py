import pytest

from sales_finder import household
from sales_finder.db import connect
from sales_finder.receipt import Line, ParsedReceipt, save


@pytest.fixture
def conn(tmp_path):
    c = connect(tmp_path / "t.db")
    yield c
    c.close()


def receipt(no):
    return ParsedReceipt([Line("7290004131074", qty=1, unit_price=7.35, total=7.35)], "2026-12-10 10:00:00", 7.35,
                         receipt_no=no)


def receipts_of(conn, owner):
    return conn.execute("SELECT COUNT(*) FROM receipts WHERE device_id = ?", (owner,)).fetchone()[0]


def test_join_shares_both_phones_data_and_leave_keeps_a_copy(conn):
    save(conn, receipt("1"), ("bar", "9"), "his")
    save(conn, receipt("2"), ("bar", "9"), "hers")
    conn.execute("INSERT INTO watchlist VALUES ('hers', '07290000066196', 'ביסלי', '2026-12-23')")
    code = household.invite(conn, "his")["code"]
    assert household.join(conn, "hers", code, ["bar:9"])["members"] == 2
    hh = household.owner(conn, "his")
    assert hh == household.owner(conn, "hers") and hh.startswith("hh-")
    assert receipts_of(conn, hh) == 2 and receipts_of(conn, "his") == receipts_of(conn, "hers") == 0
    assert household.status(conn, "his")["stores"] == ["bar:9"]

    with pytest.raises(household.HouseholdError):           # a code works once
        household.join(conn, "third", code)

    left = household.leave(conn, "hers")                     # she gets her own copy of everything
    assert not left["in_household"] and left["stores"] == ["bar:9"]
    assert receipts_of(conn, "hers") == 2 and receipts_of(conn, hh) == 2
    assert conn.execute("SELECT COUNT(*) FROM watchlist WHERE device_id = 'hers'").fetchone()[0] == 1
    assert conn.execute("SELECT COUNT(*) FROM receipt_lines").fetchone()[0] == 4

    household.leave(conn, "his")                             # the last one out takes the data back
    assert receipts_of(conn, "his") == 2 and receipts_of(conn, hh) == 0


def test_expired_or_wrong_code(conn):
    with pytest.raises(household.HouseholdError):
        household.join(conn, "hers", "000000")


def test_stock_up_only_for_long_lasting_on_a_real_promotion():
    from types import SimpleNamespace
    from sales_finder.personal import _stock_up
    offer = SimpleNamespace(ends="2027-01-02", buy_qty=2)
    lst = lambda name, eff: SimpleNamespace(name=name, is_weighted=False, regular=10.0, effective=eff, best_offer=offer, gtin=None)
    m = SimpleNamespace()
    no_history = {"history": {"median": None}}
    assert _stock_up(m, lst("אבקת כביסה אריאל", 6.5), no_history)["off_pct"] == 35.0
    assert _stock_up(m, lst("אבקת כביסה אריאל", 7.5), no_history) is None        # only 25% off
    assert _stock_up(m, lst("יוגורט דנונה", 5.0), no_history) is None            # fresh: don't stock up
    assert _stock_up(m, lst("אבקת כביסה אריאל", 6.5), {"history": {"days": 80, "median": 6.6}}) is None   # its usual price anyway
    assert _stock_up(m, lst("אבקת כביסה אריאל", 6.5), {"history": {"days": 20, "median": 6.6}}) is not None      # a sale that runs for weeks isn't its usual price yet


def test_shopping_list_is_shared_on_join_and_copied_on_leave(conn):
    from sales_finder import shopping
    shopping.add(conn, "his", ["חלב"])
    shopping.add(conn, "hers", ["לחם"])
    code = household.invite(conn, "his")["code"]
    household.join(conn, "hers", code)
    hh = household.owner(conn, "his")
    assert sorted(i["text"] for i in shopping.items(conn, hh)) == ["חלב", "לחם"]
    assert [s["text"] for s in shopping.suggest(conn, hh, "חל", [])] == ["חלב"]    # his history came along
    household.leave(conn, "hers")
    assert sorted(i["text"] for i in shopping.items(conn, "hers")) == ["חלב", "לחם"]
    assert len(shopping.items(conn, hh)) == 2


def test_guessing_invite_codes_is_stopped(tmp_path, monkeypatch):
    import pytest
    from sales_finder import db, household
    monkeypatch.setattr(household, "_wrong_codes", [])
    c = db.connect(tmp_path / "t.db")
    for n in range(household.MAX_WRONG_CODES):
        with pytest.raises(household.HouseholdError):
            household.join(c, "guesser", f"x{n}")
    code = household.invite(c, "owner")["code"]
    with pytest.raises(household.TooManyTries):
        household.join(c, "guesser", code)


def test_a_household_id_is_not_accepted_as_a_phone():
    import pytest
    from fastapi import HTTPException
    from sales_finder import api
    with pytest.raises(HTTPException):
        api._phone("hh-1234")
    assert api._phone("a-phone") == "a-phone"


def test_the_named_usual_store_beats_the_receipts_and_is_shared(conn):
    from sales_finder import search
    save(conn, receipt("1"), ("bar", "9"), "his")
    save(conn, receipt("2"), ("rami", "34"), "his")
    conn.execute("UPDATE receipts SET purchased_at = datetime('now')")
    assert search.usual_store(conn, "his") is None        # one receipt each: no habit to go by
    save(conn, receipt("3"), ("bar", "9"), "his")
    conn.execute("UPDATE receipts SET purchased_at = datetime('now')")
    assert search.usual_store(conn, "his") == ("bar", "9") and search.named_store(conn, "his") is None
    search.name_store(conn, "his", ("rami", "034"))
    assert search.usual_store(conn, "his") == ("rami", "34")
    household.join(conn, "hers", household.invite(conn, "his")["code"])
    hh = household.owner(conn, "hers")
    assert search.usual_store(conn, hh) == ("rami", "34")
    household.leave(conn, "hers")
    assert search.usual_store(conn, "hers") == search.usual_store(conn, hh) == ("rami", "34")
    search.name_store(conn, hh, None)
    assert search.usual_store(conn, hh) == ("bar", "9")
