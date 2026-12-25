from sales_finder.load import maker
from sales_finder import history
from sales_finder.personal import usual_products
from sales_finder.receipt import ParsedReceipt, save

from test_receipt import MILK, market, receipt  # noqa: F401  (pytest fixture)

DEV = "dev-1"
G = "0" + MILK


def saved(conn):
    rid, _ = save(conn, receipt(), ("bar", "9"), DEV)
    return rid


def test_detail_names_lines_and_compares(market):
    m, conn = market
    rid = saved(conn)
    d = history.receipt_detail(conn, DEV, rid, m, m)
    assert [(l["code"], l["name"], l["recognized"]) for l in d["lines"]] == [
        (MILK, "חלב 3%", True), (MILK, "חלב 3%", True), ("285", "פלפל אדום", True), ("215", "עגבניות", True)]
    assert {c["store_id"] for c in d["comparisons"]} == {"65", "34"}


def test_dropping_a_line_leaves_comparison_and_my_products(market):
    m, conn = market
    rid = saved(conn)
    history.set_line_excluded(conn, DEV, rid, 2, True)            # the red pepper line
    d = history.receipt_detail(conn, DEV, rid, m, m)
    assert d["lines"][2]["excluded"]
    assert all(i["item_code"] != "285" for c in d["comparisons"] for i in c["items"])
    assert "bar:285" not in {p.key for p in usual_products(conn, DEV)}
    history.set_line_excluded(conn, DEV, rid, 2, False)
    assert "bar:285" in {p.key for p in usual_products(conn, DEV)}


def test_dropped_line_stays_dropped_when_receipt_is_reuploaded_more_completely(market):
    _, conn = market
    full = receipt()
    partial = ParsedReceipt(full.lines[:3], full.purchased_at, None)
    rid, _ = save(conn, partial, ("bar", "9"), DEV)
    history.set_line_excluded(conn, DEV, rid, 2, True)
    save(conn, full, ("bar", "9"), DEV)                           # the complete copy replaces it
    assert "bar:285" not in {p.key for p in usual_products(conn, DEV)}


def test_other_devices_cannot_see_or_change_a_receipt(market):
    m, conn = market
    rid = saved(conn)
    for call in (lambda: history.receipt_detail(conn, "other", rid, m, m),
                 lambda: history.set_line_excluded(conn, "other", rid, 0, True),
                 lambda: history.delete_receipt(conn, "other", rid)):
        try:
            call()
            raise AssertionError("expected NotFound")
        except history.NotFound:
            pass
    assert history.list_receipts(conn, "other", m.labels) == []
    assert [r["receipt_id"] for r in history.list_receipts(conn, DEV, m.labels)] == [rid]


def test_remove_product_and_bring_it_back_by_marking(market):
    m, conn = market
    saved(conn)
    assert G in {p["product"] for p in history.my_products(conn, DEV, m.labels)}
    history.remove_product(conn, DEV, G)
    assert G not in {p["product"] for p in history.my_products(conn, DEV, m.labels)}
    history.unhide(conn, DEV, G)
    mine = {p["product"]: p for p in history.my_products(conn, DEV, m.labels)}
    assert mine[G]["from_receipts"] and mine[G]["times_bought"] == 1 and mine[G]["barcode"] == G
    assert mine["bar:285"]["per_kg"] and mine["bar:285"]["last_store"] == "Barkat"


def test_personal_version_changes_with_edits(market):
    _, conn = market
    rid = saved(conn)
    v1 = history.personal_version(conn, DEV)
    history.set_line_excluded(conn, DEV, rid, 0, True)
    v2 = history.personal_version(conn, DEV)
    history.remove_product(conn, DEV, "bar:285")
    assert len({v1, v2, history.personal_version(conn, DEV)}) == 3


def test_search_needs_every_word(market):
    _, conn = market
    assert [r["barcode"] for r in history.search_products(conn, "חלב 3%")] == [G]
    assert history.search_products(conn, "חלב סויה") == []
    assert history.search_products(conn, "פלפל") == []                # produce has no barcode


def test_a_placeholder_is_not_a_maker(market):
    _, conn = market
    conn.execute("UPDATE items SET manufacturer = 'לא ידוע' WHERE gtin = ?", (G,))
    assert history.search_products(conn, "חלב 3%")[0]["manufacturer"] is None
    first = conn.execute("SELECT rowid FROM items WHERE gtin = ? LIMIT 1", (G,)).fetchone()[0]
    conn.execute("UPDATE items SET manufacturer = 'תנובה' WHERE rowid = ?", (first,))
    assert history.search_products(conn, "חלב 3%")[0]["manufacturer"] == "תנובה"
    assert maker("לא ידוע", None, " ", "אסם") == "אסם" and maker("כללי", ",") is None
