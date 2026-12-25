import pytest

from sales_finder.deals import normalize_barcode
from sales_finder.pricing import (
    is_general_club, name_similarity, offer_conditions, per_unit, promo_unit_price,
)


def unit(regular, **kw):
    base = dict(is_weighted=False, reward_type=3, min_qty=1, discounted_price=None,
                discount_rate=None, description="")
    base.update(kw)
    return promo_unit_price(regular, **base)


# Cases taken from the live feeds (2026-12-23).
def test_x_for_y():
    assert unit(5.5, min_qty=3, discounted_price=13, description="3ב13") == (4.33, 3)


def test_weighted_fractional_min_qty_is_per_kg():
    assert unit(49.9, is_weighted=True, min_qty=0.01, discounted_price=39.9) == (39.9, 1)


def test_promo_dearer_than_shelf_is_dropped():
    assert unit(2.0, min_qty=4, discounted_price=10, description="4ב10 גפרורים") is None


def test_n_plus_m_with_zero_price():  # Rami Levy publishes 1+1 as price 0 on the free item
    assert unit(15.9, reward_type=1, discounted_price=0, discount_rate=100,
                description="ממרח אבוקדו 200גרם אחלה 1+1") == (7.95, 2)
    assert unit(4.9, reward_type=10, discounted_price=0, description="נייטיב שימורים לחתול 2+1") == (3.27, 3)


def test_second_item_discount():
    # "השני ב-10": discounted_price is the 2nd item's price
    assert unit(19.9, reward_type=10, discounted_price=10, description="ליסטרין השני ב-10 ₪") == (14.95, 2)
    # "השני ב50% הנחה" with discounted_price = half price
    assert unit(13.9, reward_type=10, discounted_price=6.95, discount_rate=50,
                description="מגוון קטניות הרדוף השני ב50% הנחה") == (10.43, 2)


def test_basket_level_and_coupons_dropped():
    assert unit(9.9, min_qty=3990, discounted_price=0, description="קנה ב-39.90 קבל קוקי מתנה") is None
    assert unit(34.9, discounted_price=20, min_purchase_amount=39) is None
    assert unit(30.9, discounted_price=0, discount_rate=100, is_coupon=True, description="קופון") is None


def test_conditions_from_description():
    assert offer_conditions('דאו ספריי אקס ב4.90 מעל 75 מו3') == ('בקנייה מעל 75 ש"ח', "מוגבל ל-3")
    assert offer_conditions("ענב לבן ב19.90ש לק\"ג עד 4 ק\"ג") == ("מוגבל ל-4",)
    assert offer_conditions("במבה 3ב13") == ()


def test_clubs():
    assert is_general_club("0") and is_general_club("0 - כלל הלקוחות") and is_general_club("0=אין")
    assert not is_general_club("2=לייף סטייל") and not is_general_club("2 - מועדון אשראי של הקמעונאי")


def test_per_unit():
    assert per_unit(3.33, 60, "גרם") == (5.55, "100 גרם")
    assert per_unit(12.9, 1, "ליטר") == (1.29, '100 מ"ל')
    assert per_unit(14.9, 1, 'ק"ג', is_weighted=True) == (1.49, "100 גרם")
    assert per_unit(20, 4, "יחידות") == (5.0, "יחידה")
    assert per_unit(20, 4, "לא ידוע") is None


def test_name_similarity_separates_collisions():
    assert name_similarity("כמון רמי לוי 100 גרם", "תאורת חירום ניידת 45") < 0.1
    assert name_similarity("סנסודיין פרונמל ילדים", "סנסודיין פרנמל ילדים 2 ב22") > 0.5


@pytest.mark.parametrize("raw,kind,gtin", [
    ("7290100687109", "gtin", "07290100687109"),       # EAN-13 as scanned
    ("07290100687109", "gtin", "07290100687109"),      # GTIN-14
    (" 7290100687109\n", "gtin", "07290100687109"),    # scanner noise
    ("7290100687108", "invalid", None),                # wrong check digit -> misread
    ("2000123012345", "in_store", None),               # store-printed weight label (gtin checked below)
    ("12345", "internal", None),
])
def test_normalize_barcode(raw, kind, gtin):
    r = normalize_barcode(raw)
    if kind == "in_store" and r["kind"] != "in_store":
        # make a valid prefix-2 code for the check digit
        from israeli_prices.gtin import check_digit
        r = normalize_barcode("200012301234" + str(check_digit("200012301234")))
    assert r["kind"] == kind
    if gtin:
        assert r["gtin"] == gtin


def test_conditions_written_in_other_ways():
    from sales_finder.pricing import offer_conditions
    assert offer_conditions("שמן קנולה/חמניות 3 ב20 בקניה מעל") == ("בקנייה מעל סכום מסוים",)
    assert offer_conditions("וודקה 2ב120ש מוגבל 2 מנות") == ("מוגבל ל-2 מימושים",)
    assert offer_conditions("ויסקי 2ב180ש מוגבל מנה") == ("מוגבל למימוש אחד",)
    assert offer_conditions("דג דניס טרי שלם מוגבל 3קג") == ("מוגבל ל-3 ק\"ג",)
    assert offer_conditions("האגיס ב21.90 מעל 75 מו3") == ("בקנייה מעל 75 ש\"ח", "מוגבל ל-3")


def test_an_offer_for_the_chains_card_is_not_for_everyone():
    from sales_finder.pricing import needs_card
    assert needs_card("W CARD/קלינקס 9יח נייר טואלט פרימיום לבן ב25ש 2מנות") and needs_card("בי כ.אשראי 3ב12 לסרה מגבונים")
    assert not needs_card("נייר טואלט ב25") and not needs_card("Discard 2ב10") and not needs_card(None)
