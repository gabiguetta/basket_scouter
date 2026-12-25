import json
from datetime import datetime
from pathlib import Path

import pytest

from sales_finder import db
from sales_finder.config import TargetStore
from sales_finder.deals import Market
from sales_finder.receipt import Box, Line, ParsedReceipt, analyze, compare, identify_store, parse_boxes, save

from private_samples import RECEIPTS as FIXTURES, receipt_sample


def ocr_fixture(stem):
    return [Box(**b) for b in receipt_sample(f"{stem}.ocr.json")]


@pytest.mark.parametrize("stem", [p.name.removesuffix(".ocr.json") for p in FIXTURES.glob("*.ocr.json")])
def test_parser_matches_ground_truth(stem):
    """Real OCR output of the photo (saved by RapidOCR) parses to the hand transcription."""
    want = json.loads((FIXTURES / f"{stem}.json").read_text(encoding="utf-8"))
    got = parse_boxes(ocr_fixture(stem))
    assert got.purchased_at == want["header"]["purchased_at"] + ":00"
    assert got.total == want["total"]
    assert [(l.code, l.total) for l in got.lines] == [(l["code"], l["total"]) for l in want["lines"]]
    for g, w in zip(got.lines, want["lines"]):
        assert g.weight_kg == w.get("weight_kg")
        assert g.unit_price == w["unit_price"]


@pytest.mark.parametrize("stem", [p.name.removesuffix(".vision.json") for p in FIXTURES.glob("*.vision.json")])
def test_google_vision_output_matches_ground_truth(stem):
    """Real Google Vision response for the photo (with "7,90 % 1.285" on the carrot row)."""
    from sales_finder.vision import tokens
    resp = json.loads((FIXTURES / f"{stem}.vision.json").read_text(encoding="utf-8"))
    want = json.loads((FIXTURES / f"{stem}.json").read_text(encoding="utf-8"))
    got = parse_boxes([Box(*t) for t in tokens(resp)])
    assert got.purchased_at == want["header"]["purchased_at"] + ":00"
    assert got.total == want["total"] and got.complete
    keys = ("code", "weight_kg", "unit_price", "total")
    assert [tuple(getattr(l, k) for k in keys) for l in got.lines] == \
           [tuple(l.get(k) for k in keys) for l in want["lines"]]


def test_ocr_digit_lookalikes_and_misread_total():
    boxes = [
        Box("7.35 n1W 3% 7290C04131074", 500, 1390, 900, 940),      # C read instead of 0
        Box("6", 1380, 1420, 1000, 1040),
        Box("9.63", 560, 680, 1060, 1100),                          # really 9.69
        Box("1\"2 0.65 X 14.90", 1020, 1430, 1062, 1102),
        Box("17.04", 560, 680, 1200, 1240),
    ]
    r = parse_boxes(boxes)
    assert [(l.code, l.total) for l in r.lines] == [("7290004131074", 7.35), ("6", 9.69)]
    assert r.lines[1].flags == ["total_misread:9.63"]
    assert r.total == 17.04 and r.flags == []


# --- matching & comparison on a synthetic market ----------------------------------

TODAY = datetime(2026, 12, 23, 12, 0)
MILK = "7290004131074"


def put(conn, chain, store, code, name, price, gtin=None, weighted=False):
    conn.execute("INSERT OR REPLACE INTO items (chain, item_code, gtin, name, is_weighted, updated_at) VALUES (?,?,?,?,?,'x')",
                 (chain, code, gtin, name, int(weighted)))
    conn.execute("INSERT INTO price_history (chain, store_id, item_code, price, first_seen, last_seen) VALUES (?,?,?,?,?,?)",
                 (chain, store, code, price, "2026-12-23 04:00:00", "2026-12-23 04:00:00"))
    conn.execute("INSERT OR IGNORE INTO snapshots VALUES (?,?,'price','2026-12-23 04:00:00')", (chain, store))


@pytest.fixture
def market(tmp_path):
    conn = db.connect(tmp_path / "t.db")
    g = "0" + MILK
    put(conn, "bar", "9", MILK, "חלב 3%", 7.35, g)
    put(conn, "bar", "9", "285", "פלפל אדום", 12.90, weighted=True)
    put(conn, "bar", "9", "215", "עגבניות", 9.90, weighted=True)
    put(conn, "bar", "65", MILK, "חלב 3%", 7.35, g)
    put(conn, "bar", "65", "285", "פלפל אדום", 7.90, weighted=True)            # same chain: same code
    put(conn, "rl", "34", MILK, "חלב בקרטון 3%", 6.90, g)
    put(conn, "rl", "34", "4001", "פלפל אדום", 7.90, weighted=True)            # other chain: other code
    put(conn, "rl", "34", "4002", "בצל אדום", 3.90, weighted=True)
    put(conn, "rl", "34", "4003", "עגבניות שרי פרימיום", 24.90, weighted=True)  # not "עגבניות"
    conn.commit()
    stores = [TargetStore("bar", "9", "Barkat"), TargetStore("bar", "65", "Barkat 65"), TargetStore("rl", "34", "Rami")]
    yield Market(conn, stores=stores, at=TODAY), conn
    conn.close()


def receipt():
    return ParsedReceipt(
        lines=[Line(MILK, qty=1, unit_price=7.35, total=7.35), Line(MILK, qty=1, unit_price=7.35, total=7.35),
               Line("285", weight_kg=1.0, unit_price=12.90, total=12.90),
               Line("215", weight_kg=0.5, unit_price=9.90, total=4.95)],
        purchased_at="2026-12-10 10:00:00", total=32.55)


def test_store_identified_by_printed_prices(market):
    m, _ = market
    key, scores = identify_store(m, receipt())
    assert key == ("bar", "9") and scores[("bar", "65")] < scores[("bar", "9")]


def test_comparison_and_biggest_gap(market):
    m, _ = market
    res = analyze(m, receipt())
    by = {s["chain"] + s["store_id"]: s for s in res["comparisons"]}
    rami = by["rl34"]
    # milk x2 exact by barcode, pepper approximate by name; tomatoes must NOT match cherry tomatoes
    assert rami["items_matched"] == 2 and rami["items_total"] == 3
    assert rami["cost_there"] == round(2 * 6.90 + 7.90, 2)
    assert rami["biggest_gap"]["name"] == "פלפל אדום" and rami["biggest_gap"]["gap"] == 5.0
    assert {i["name"]: i["match"] for i in rami["items"]} == {"פלפל אדום": "approximate", "חלב 3%": "exact"}
    assert by["bar65"]["biggest_gap"]["match"] == "exact"


def test_save_is_idempotent(market):
    m, conn = market
    rid, earlier = save(conn, receipt(), ("bar", "9"))
    rid2, earlier2 = save(conn, receipt(), ("bar", "9"))
    assert earlier is None and earlier2["receipt_id"] == rid and rid == rid2
    assert conn.execute("SELECT COUNT(*) FROM receipt_lines").fetchone()[0] == 4


# --- long receipts: several photos -------------------------------------------------

def part(codes_totals, trailing=(), date=None):
    return ParsedReceipt([Line(c, qty=1, unit_price=t, total=t) for c, t in codes_totals], date, None,
                         trailing_amounts=list(trailing))


def test_merge_drops_overlapping_lines():
    a = part([("A", 1.0), ("B", 2.0), ("C", 3.0)], date="2026-12-10 10:00:00")
    b = part([("B", 2.0), ("C", 3.0), ("D", 4.0)], trailing=[10.0])
    from sales_finder.receipt import merge_parts
    m = merge_parts([a, b])
    assert [l.code for l in m.lines] == ["A", "B", "C", "D"]
    assert m.total == 10.0 and m.complete and m.purchased_at == "2026-12-10 10:00:00"


def test_merge_keeps_real_duplicate_at_boundary_when_total_says_so():
    # Two cottage cheeses: the 2nd photo starts with the 2nd one, no overlap.
    from sales_finder.receipt import merge_parts
    a = part([("A", 1.0), ("Q", 6.7)])
    b = part([("Q", 6.7), ("D", 4.0)], trailing=[18.4])
    m = merge_parts([a, b])
    assert [l.code for l in m.lines] == ["A", "Q", "Q", "D"] and m.complete


def test_missing_lines_are_reported():
    from sales_finder.receipt import merge_parts
    m = merge_parts([part([("A", 1.0), ("B", 2.0)], trailing=[10.0])])
    c = m.completeness()
    assert not c["complete"] and c["missing_amount"] == 7.0


def test_real_receipt_split_into_two_overlapping_photos():
    """Cut the real OCR output into two 'photos' that share three rows."""
    from sales_finder.receipt import merge_parts
    boxes = ocr_fixture("super-bareket-009-2026-12-20")
    top = [b for b in boxes if b.yc < 1500]            # through the cucumber row
    bottom = [b for b in boxes if b.yc > 1230]          # from the red pepper row on
    m = merge_parts([parse_boxes(top), parse_boxes(bottom)])
    want = receipt_sample("super-bareket-009-2026-12-20.json")
    assert [(l.code, l.total) for l in m.lines] == [(l["code"], l["total"]) for l in want["lines"]]
    assert m.total == want["total"] and m.complete


def test_reupload_of_same_receipt_keeps_one_copy(market):
    """A partial upload (no total read) and the full one are the same receipt."""
    _, conn = market
    full = receipt()
    partial = ParsedReceipt(full.lines[:3], full.purchased_at, None)
    rid, earlier = save(conn, partial, ("bar", "9"), "dev-1")
    assert earlier is None
    rid2, earlier2 = save(conn, full, ("bar", "9"), "dev-1")
    assert rid2 == rid and earlier2["replaced"] and earlier2["saved_complete"]
    assert conn.execute("SELECT COUNT(*) FROM receipt_lines WHERE receipt_id = ?", (rid,)).fetchone()[0] == len(full.lines)
    rid3, _ = save(conn, partial, ("bar", "9"), "dev-1")          # a worse copy doesn't replace it
    assert rid3 == rid and conn.execute(
        "SELECT COUNT(*) FROM receipt_lines WHERE receipt_id = ?", (rid,)).fetchone()[0] == len(full.lines)
    _, other = save(conn, full, ("bar", "9"), "dev-2")            # another user's receipt is theirs
    assert other is None


def test_duplicate_found_by_receipt_number_or_same_day_and_total(market):
    _, conn = market
    full = receipt()
    full.receipt_no = "1234567890"
    rid, _ = save(conn, full, ("bar", "9"), "dev-1")
    misread_time = ParsedReceipt(full.lines, full.purchased_at[:11] + "11:00:00", full.total)
    assert save(conn, misread_time, ("bar", "9"), "dev-1")[0] == rid          # same day, same total
    other_no = ParsedReceipt(full.lines, full.purchased_at, full.total, receipt_no="1234567999")
    assert save(conn, other_no, ("bar", "9"), "dev-1")[1] is None             # a different receipt number wins
    same_no = ParsedReceipt(full.lines[:2], None, None, receipt_no="1234567890")
    assert save(conn, same_no, ("bar", "9"), "dev-1")[0] == rid


# --- Google Vision adapter ---------------------------------------------------------

def _sym(t, x, brk=None):
    s = {"text": t, "boundingBox": {"vertices": [{"x": x, "y": 10}, {"x": x + 8, "y": 10},
                                                 {"x": x + 8, "y": 30}, {"x": x, "y": 30}]}}
    if brk:
        s["property"] = {"detectedBreak": {"type": brk}}
    return s


def test_vision_tokens_rejoin_split_numbers():
    from sales_finder.vision import tokens
    # "7290000041452 7.35" where Vision splits the price into words "7" "." "35".
    code = [_sym(c, i * 10) for i, c in enumerate("7290000041452")]
    code[-1]["property"] = {"detectedBreak": {"type": "SPACE"}}
    words = [{"symbols": code}, {"symbols": [_sym("7", 200)]}, {"symbols": [_sym(".", 210)]},
             {"symbols": [_sym("3", 220), _sym("5", 230, "LINE_BREAK")]}]
    resp = {"fullTextAnnotation": {"pages": [{"blocks": [{"paragraphs": [{"words": words}]}]}]}}
    toks = tokens(resp)
    assert [t[0] for t in toks] == ["7290000041452", "7.35"]
    assert toks[1][1:] == (200, 238, 10, 30)


def _vision_receipt():
    from sales_finder.vision import tokens
    resp = receipt_sample("super-bareket-009-2026-12-20.vision.json")
    return [Box(*t) for t in tokens(resp)]


def test_vision_reads_receipt_number_and_item_count():
    r = parse_boxes(_vision_receipt())
    assert len(r.receipt_no) == 10 and r.printed_items == 13 and r.total_label_seen
    c = r.completeness()
    assert c["complete"] and c["suggest"] is None and c["header_seen"] and c["footer_seen"]


def test_whole_receipt_with_a_misread_line_suggests_retaking_not_adding():
    boxes = [b for b in _vision_receipt() if b.text != "6.70"]      # one cottage cheese price unreadable
    c = parse_boxes(boxes).completeness()
    assert not c["complete"] and c["footer_seen"] and c["suggest"] == "retake"


def test_top_of_receipt_only_suggests_photographing_the_rest():
    boxes = _vision_receipt()
    cut = next(b.yc for b in boxes if b.text == "285")
    c = parse_boxes([b for b in boxes if b.yc < cut]).completeness()
    assert not c["footer_seen"] and c["suggest"] == "add_rest"


def test_when_google_vision_fails_the_receipt_is_read_locally(monkeypatch):
    import httpx
    from sales_finder import receipt, vision
    monkeypatch.setattr(vision, "api_key", lambda: "k")
    monkeypatch.setattr(receipt, "ocr_local", lambda image: ["read locally"])
    for error in (vision.VisionError("quota"), httpx.ConnectTimeout("down")):
        def fail(*a, error=error, **k):
            raise error
        monkeypatch.setattr(vision, "annotate", fail)
        assert receipt.ocr_image(b"photo") == ["read locally"]


def test_a_broken_photo_is_reported_as_unreadable():
    import pytest
    from sales_finder import receipt
    with pytest.raises(receipt.UnreadableImage):
        receipt.ocr_local(b"not an image")


def test_the_cost_elsewhere_counts_offers_only_as_far_as_they_go():
    from sales_finder.deals import Listing
    from sales_finder.pricing import Offer, offer_limits
    from sales_finder.receipt import _cost
    def lst(regular, *offers, weighted=False):
        return Listing("a", "1", "1", None, "x", None, None, None, weighted, regular,
                       [Offer("1", d, u, n, False, None, None, (), *offer_limits(d, n)) for u, n, d in offers])
    assert _cost(lst(4.0, (3.33, 3, "3 ב10")), 4, 0) == 14.0            # not four at 3.33
    assert _cost(lst(4.0, (3.33, 3, "3 ב10"), (3.5, 1, "ב3.50")), 1, 0) == 3.5
    assert _cost(lst(10.0, (5.0, 1, "ב5 מעל 75")), 1, 60) == 10.0 and _cost(lst(10.0, (5.0, 1, "ב5 מעל 75")), 1, 90) == 5.0
    kg = lst(10.0, (6.0, 1, "ב6 מוגבל 2 קג"), weighted=True)
    assert (_cost(kg, 0.5, 0), _cost(kg, 3.0, 0)) == (3.0, 22.0)


# --- Rami Levy: code in the middle, quantities / discounts / packaging on rows of their own ---------

def rami_parts():
    raw = receipt_sample("rami-levy-34-2026-12-24.parts.json")
    return {n: parse_boxes([Box(*t) for t in toks]) for n, toks in raw.items()}


@pytest.mark.parametrize("order", [("top", "mid", "bot"), ("bot", "mid", "top"), ("mid", "top", "bot")])
def test_long_rami_levy_receipt_in_three_tilted_photos(order):
    from sales_finder.receipt import merge_parts
    p = rami_parts()
    m = merge_parts([p[n] for n in order])
    want = receipt_sample("rami-levy-34-2026-12-24.transcript.json")      # transcribed from the paper by hand
    assert [[l.code, l.weight_kg or l.qty, l.total] for l in m.lines] == want["lines"]
    assert m.total == want["total"] and m.complete
    assert m.purchased_at == want["purchased_at"] and m.receipt_no == want["receipt_no"]
    assert m.lines[3].name == "פלפל אדום"


def test_without_the_last_photo_the_rest_is_asked_for():
    from sales_finder.receipt import merge_parts
    p = rami_parts()
    assert merge_parts([p["top"], p["mid"]]).completeness()["suggest"] == "add_rest"


def test_a_misread_line_in_the_overlap_is_not_counted_twice():
    from sales_finder.receipt import merge_parts
    a = part([("A", 1.0), ("B", 2.0), ("C", 3.0), ("D", 4.0), ("E", 9.0)])      # E's discount is below the photo
    b = part([("B", 2.0), ("C", 3.5), ("D", 4.0), ("E", 5.0), ("F", 6.0)], trailing=[21.0])
    m = merge_parts([a, b])
    assert [l.code for l in m.lines] == ["A", "B", "C", "D", "E", "F"]
    assert m.lines[4].total == 5.0 and m.complete


def test_a_shortened_code_finds_the_price_file_item(tmp_path):
    from sales_finder.receipt import use_file_codes
    conn = db.connect(tmp_path / "t.db")
    put(conn, "rl", "34", "7290000000104", "פלפל אדום", 7.90, weighted=True)
    conn.commit()
    m = Market(conn, stores=[TargetStore("rl", "34", "Rami")], at=TODAY)
    r = ParsedReceipt([Line("104", weight_kg=0.7, unit_price=7.9, total=5.56), Line("999", qty=1, total=1.0)], None, 6.56)
    use_file_codes(m, r, ("rl", "34"))
    assert [l.code for l in r.lines] == ["7290000000104", "999"]


# --- odd rows (made up, no real sample yet) ---------------------------------------------

BAMBA = "7290000066318"


def read(*rows):
    return parse_boxes([Box(t, x, x + len(t) * 10, i * 30, i * 30 + 20) for i, r in enumerate(rows) for t, x in r])


def item(code, price):
    return [(price, 20), ("חלב", 300), (code, 600)]


def total(t):
    return [(t, 20), ('סה"כ', 300)]


def when(days_ago):
    from datetime import timedelta
    return datetime.now() - timedelta(days=days_ago)


@pytest.mark.parametrize("fmt", ["%d/%m/%Y", "%d.%m.%Y", "%d/%m/%y"])
def test_date_formats(fmt):
    d = when(3)
    r = read([(d.strftime(fmt), 300)], item(MILK, "7.10"), total("7.10"))
    assert r.purchased_at[:10] == f"{d:%Y-%m-%d}"


def test_a_date_no_purchase_could_have_is_skipped():
    d = when(3)
    r = read([("תוקף", 400), (when(-900).strftime("%d/%m/%Y"), 300)], [(d.strftime("%d/%m/%Y"), 300)], item(MILK, "7.10"), total("7.10"))
    assert r.purchased_at[:10] == f"{d:%Y-%m-%d}"


def test_total_with_a_thousands_comma():
    r = read(item(MILK, "600.00"), item(BAMBA, "650.50"), total("1,250.50"), [("190.75", 20), ('מע"מ', 300)])
    assert r.total == 1250.50 and r.complete


def test_a_coupon_comes_off_the_receipt_not_off_the_last_item():
    r = read(item(MILK, "7.10"), item(BAMBA, "12.90"), [("-10.00", 20), ("קופון", 300)], total("10.00"))
    assert [l.total for l in r.lines] == [7.10, 12.90] and r.complete
    r = read(item(MILK, "17.10"), item(BAMBA, "2.90"), [("-10.00", 20), ("הנחה", 300)], total("10.00"))
    assert [l.total for l in r.lines] == [17.10, 2.90] and r.complete       # more than the item costs
    r = read(item(MILK, "7.10"), item(BAMBA, "12.90"), [("-3.00", 20), ("הנחה", 300)], total("17.00"))
    assert [l.total for l in r.lines] == [7.10, 9.90] and r.complete


def test_two_undated_receipts_with_the_same_total_are_both_kept(market):
    _, conn = market
    key = ("super-bareket", "9")
    a = read(item(MILK, "7.10"), item(BAMBA, "12.90"), total("20.00"))
    b = read(item("7290000072623", "10.00"), item("7290100687109", "10.00"), total("20.00"))
    first, second = save(conn, a, key, "d")[0], save(conn, b, key, "d")[0]
    assert first != second
    assert save(conn, a, key, "d")[0] == first


def test_a_multibuy_discount_after_separate_rows_comes_off_that_item():
    four = [item(BAMBA, "5.90")] * 4
    r = read(item(MILK, "7.10"), *four, [("-13.60", 20), ("מבצע", 300)], total("17.10"))
    assert r.complete and r.charges == 0
    assert round(sum(l.total for l in r.lines if l.code == BAMBA), 2) == 10.00
    assert min(l.total for l in r.lines) > 0


def test_a_basket_coupon_lowers_what_was_paid_for_everything(market):
    m, conn = market
    key = ("super-bareket", "9")
    plain = read(item(MILK, "10.00"), item(BAMBA, "10.00"), total("20.00"))
    coupon = read(item(MILK, "10.00"), item(BAMBA, "10.00"), [("-12.00", 20), ("קופון", 300)], total("8.00"))
    assert coupon.charges == -12.00 and coupon.complete
    a, b = (compare(m, r, key)["comparisons"] for r in (plain, coupon))
    for x, y in zip(sorted(a, key=lambda s: s["store_id"]), sorted(b, key=lambda s: s["store_id"])):
        assert y["paid_for_matched"] == pytest.approx(0.4 * x["paid_for_matched"], abs=0.02)


@pytest.mark.parametrize("text, found", [("22.12.26", False), ("on 22/12/2026.", True), ("22/12/26", True), ("1.22.12.2026", False),
                                         ("22.12.2026", True)])
def test_what_looks_like_a_date(text, found):
    from sales_finder.receipt import _DATE
    assert bool(_DATE.search(text)) == found


def test_equal_coupons_in_two_photos_are_counted_as_the_total_says():
    from sales_finder.receipt import merge_parts
    def photos(t):
        return [read(item(MILK, "17.10"), [("-5.00", 20), ("קופון", 300)]),
                read(item(BAMBA, "12.90"), [("-5.00", 20), ("קופון", 300)], total(t))]
    for t, off in (("20.00", -10.0), ("25.00", -5.0)):
        r = merge_parts(photos(t))
        assert r.complete and r.charges == off
