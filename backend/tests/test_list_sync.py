"""The list's offline sync: phones send their changes with ids of their own, maybe twice, maybe late."""
import json
import random
import sqlite3
from pathlib import Path

import pytest

from sales_finder import db, shopping


@pytest.fixture
def conn(tmp_path):
    c = db.connect(tmp_path / "t.db")
    yield c
    c.close()


def texts(r):
    return [(i["text"], i["qty"], i["checked"]) for i in r["items"]]


def test_offline_changes_apply_in_order_and_once(conn):
    ops = [{"op": "a", "do": "add", "text": "2 חלב"}, {"op": "b", "do": "add", "text": "לחם"},
           {"op": "c", "do": "set", "item": "a", "qty": 3}, {"op": "d", "do": "set", "item": "b", "checked": True}]
    r = shopping.sync(conn, "hh", ops)
    assert texts(r) == [("חלב", 3, False), ("לחם", 1, True)]
    again = shopping.sync(conn, "hh", ops)             # the answer was lost, the phone sends it all again
    assert texts(again) == texts(r) and again["ids"] == r["ids"] and again["version"] == r["version"]


def test_change_to_a_line_the_other_phone_deleted_is_dropped(conn):
    r = shopping.sync(conn, "hh", [{"op": "a", "do": "add", "text": "חלב"}])
    shopping.sync(conn, "hh", [{"op": "x", "do": "delete", "item": r["ids"]["a"]}])
    r = shopping.sync(conn, "hh", [{"op": "b", "do": "set", "item": "a", "checked": True},
                                   {"op": "c", "do": "set", "item": 5, "qty": 2},
                                   {"op": "d", "do": "add", "text": "קפה"}])
    assert texts(r) == [("קפה", 1, False)]


def test_clear_only_what_that_phone_showed_as_bought(conn):
    r = shopping.sync(conn, "hh", [{"op": k, "do": "add", "text": t} for k, t in (("a", "חלב"), ("b", "לחם"), ("c", "קפה"))])
    for k in "abc":
        shopping.update(conn, "hh", r["ids"][k], checked=True)
    shopping.update(conn, "hh", r["ids"]["b"], checked=False)       # the other phone put it back meanwhile
    r = shopping.sync(conn, "hh", [{"op": "z", "do": "clear", "items": ["a", "b", 77]}])   # c was ticked after its last look
    assert texts(r) == [("לחם", 1, False), ("קפה", 1, True)]


def test_same_item_added_on_both_phones_is_one_line(conn):
    shopping.add(conn, "hh", ["חלב"])
    r = shopping.sync(conn, "hh", [{"op": "a", "do": "add", "text": "חלב"}, {"op": "b", "do": "set", "item": "a", "checked": True}])
    assert texts(r) == [("חלב", 2, True)]


def test_another_household_is_out_of_reach(conn):
    r = shopping.sync(conn, "one", [{"op": "a", "do": "add", "text": "חלב"}])
    shopping.sync(conn, "two", [{"op": "b", "do": "delete", "item": r["ids"]["a"]}, {"op": "c", "do": "set", "item": "a", "text": "x"},
                                {"op": "d", "do": "clear", "items": ["a"]}])
    assert [i["text"] for i in shopping.items(conn, "one")] == ["חלב"]


def test_nonsense_never_holds_up_the_rest(conn):
    bad = [{}, {"op": "1"}, {"op": "2", "do": "add"}, {"op": "3", "do": "add", "text": "  "}, {"op": "4", "do": "set", "item": None},
           {"op": "5", "do": "set", "item": "nope", "qty": 2}, {"op": "6", "do": "clear"}, {"op": "7", "do": "delete", "item": 2 ** 70},
           {"op": "8", "do": "set", "item": [1], "qty": "x"}, {"op": "9", "do": "clear", "items": 5}, {"op": 10, "do": "add", "text": 7}]
    r = shopping.sync(conn, "hh", bad + [{"op": "ok", "do": "add", "text": "לחם"}])
    assert "לחם" in [i["text"] for i in r["items"]]


def test_a_failing_database_is_not_taken_for_done(conn, monkeypatch):
    def broken(*a, **k):
        raise sqlite3.OperationalError("database is locked")
    monkeypatch.setattr(shopping, "_new_id", broken)
    with pytest.raises(sqlite3.OperationalError):
        shopping.sync(conn, "hh", [{"op": "a", "do": "add", "text": "חלב"}])
    monkeypatch.undo()
    assert texts(shopping.sync(conn, "hh", [{"op": "a", "do": "add", "text": "חלב"}])) == [("חלב", 1, False)]


def test_leaving_household_keeps_a_phone_from_using_old_ids(conn):
    # same text, new ids: the phone re-reads the whole list after leaving (versions alone look equal)
    from sales_finder import household
    shopping.add(conn, "a", ["חלב"])
    before = shopping.items(conn, "a")
    household._copy(conn, "a", "b")
    assert shopping.items(conn, "b")[0]["id"] != before[0]["id"]


def test_parse_cases_shared_with_the_app():
    """The app shows "חלב ×2" before the server has seen it: both read the same cases."""
    cases = json.loads((Path(__file__).parents[2] / "android/app/src/test/resources/list_text.json").read_text(encoding="utf-8"))
    for c in cases:
        assert list(shopping.parse_qty(c["text"])) == [c["qty"], c["name"]], c


def test_two_phones_converge(conn):
    for seed in range(60):
        rnd, owner, n = random.Random(seed), f"hh{seed}", 0
        for _ in range(12):
            known = [i["id"] for i in shopping.items(conn, owner)]
            ops = []
            for _ in range(rnd.randint(1, 5)):
                n += 1
                k = rnd.choice(["add", "add", "set", "delete", "clear"])
                o = {"op": f"{seed}-{n}", "do": k}
                if k == "add":
                    o["text"] = rnd.choice(["חלב", "2 חלב", "לחם", "קפה"])
                elif k == "clear":
                    o["items"] = known
                else:
                    o["item"] = rnd.choice(known) if known else "none"
                    if k == "set":
                        o.update(rnd.choice([{"checked": True}, {"checked": False}, {"qty": 4}, {"text": "תה"}]))
                ops.append(o)
            first = shopping.sync(conn, owner, ops)
            assert shopping.sync(conn, owner, ops)["items"] == first["items"]


def test_asks_for_the_receipt_right_after_shopping(conn):
    from datetime import datetime, timedelta
    now = datetime(2026, 12, 24, 14, 0)
    ids = [i["id"] for i in shopping.add(conn, "hh", ["חלב", "לחם", "קפה", "סוכר", "אורז", "שמן"])]

    def tick(n, at):
        conn.execute("UPDATE shopping_items SET checked = 1, updated_at = ? WHERE id = ?", (at.isoformat(sep=" "), ids[n]))
    for n in range(4):
        tick(n, now - timedelta(minutes=30 - n))
    tick(4, now - timedelta(hours=9))                              # ticked this morning, at home
    assert not shopping.ask_receipt(conn, "hh", now)
    tick(4, now)
    assert shopping.ask_receipt(conn, "hh", now) and not shopping.ask_receipt(conn, "other", now)
    assert not shopping.ask_receipt(conn, "hh", now + timedelta(hours=13))
    conn.execute("INSERT INTO receipts (device_id, chain, store_id, uploaded_at) VALUES ('hh', 'bar', '9', ?)",
                 ((now + timedelta(minutes=5)).isoformat(sep=" "),))
    assert not shopping.ask_receipt(conn, "hh", now + timedelta(minutes=6))
