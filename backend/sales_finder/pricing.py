"""Pure pricing rules: what one promotion really costs per item, and price
per standard unit. No database access here, so the rules are easy to test.

Promotion semantics were derived from the live feeds (2026-12-23):
- `discounted_price` is the total for `min_qty` items ("3 for 10" -> 10, qty 3).
- Weighted items carry a fractional min_qty (0.01); their discounted_price is per kg.
- Some chains (Rami Levy) publish "N+M" deals as a 0 price on the free item;
  the N and M are only in the description.
- Some promotions cost more than the shelf price ("4 for 10" on a 2.00 item),
  and basket-level ones ("spend 39.90, get X") are not a per-item price.
  Both are dropped.
"""

from __future__ import annotations

import re
from functools import lru_cache
from dataclasses import asdict, dataclass

# Club ids are free text per chain: "0", "0 - כלל הלקוחות", "0=אין" all mean everyone.
_GENERAL_CLUB = re.compile(r"^\s*0(\D|$)")
_N_PLUS_M = re.compile(r"(?<![\d.])(\d{1,2})\s*\+\s*(\d{1,2})(?![\d.])")
# "השני ב-10" / "השני ב50% הנחה" / "והשני בחצי": discounted_price is the price of the 2nd item.
_SECOND_ITEM = re.compile(r"השני(?:יה|ה)?\s")
_MIN_BASKET = re.compile(r"מעל\s*(\d+(?:\.\d+)?)|בקני?יה\s+מעל")      # Haviv's texts are cut before the amount
_LIMIT_WORDS = re.compile(r"מוגבל\s*ל?-?\s*(\d{1,2})?\s*(מנות|מנה|יח|ק\"ג|קג)")
_LIMIT = re.compile(r"(?:מוגבל\s*ל-?\s*|(?<![א-ת])מו)(\d{1,2})(?!\d)|עד\s*(\d{1,2})\s*(?:יח|ק\"ג|קג|מוצרים)")

MAX_MIN_QTY = 50          # above this it is an amount (agorot / shekels), not an item count
MIN_PRICE_RATIO = 0.15    # a "deal" cheaper than 15% of shelf price is a data error


# The chain's own card named in the text, though the file says "everyone" (Mahsanei HaShuk: "W CARD/קלינקס ... ב25ש")
_CARD_ONLY = re.compile(r"\bW\s?CARD\b|כ\.\s?אשראי|כרטיס\s+אשראי", re.I)


def needs_card(description: str | None) -> bool:
    return bool(_CARD_ONLY.search(description or ""))


def is_general_club(club_id: str | None) -> bool:
    return club_id is None or club_id.strip() == "" or bool(_GENERAL_CLUB.match(club_id))


@dataclass(frozen=True)
class Offer:
    promotion_id: str
    description: str | None
    unit_price: float        # effective price per item (per kg for weighted items)
    buy_qty: float           # items you must buy to get unit_price
    members_only: bool
    club: str | None
    ends: str | None
    conditions: tuple[str, ...] = ()
    max_units: float | None = None       # units one customer gets at this price ("מוגבל ל-3")
    min_basket: float | None = None      # only when the whole purchase comes to this much

    def to_dict(self) -> dict:
        return {k: v for k, v in asdict(self).items() if k not in ("max_units", "min_basket")}


def promo_unit_price(
    regular: float | None,
    *,
    is_weighted: bool | None,
    reward_type: int | None,
    min_qty: float | None,
    discounted_price: float | None,
    discount_rate: float | None,
    description: str | None,
    min_purchase_amount: float | None = None,
    is_gift_item: bool | None = None,
    is_coupon: bool | None = None,
) -> tuple[float, float] | None:
    """(effective unit price, qty to buy) for one promotion row, or None if
    the row is not a usable per-item price."""
    if not regular or regular <= 0:
        return None
    if is_coupon or is_gift_item:
        return None
    if min_purchase_amount and min_purchase_amount > 0:
        return None  # basket-level condition, not a price for this item
    qty = min_qty or 1.0
    if qty > MAX_MIN_QTY:
        return None
    if is_weighted or qty < 1:
        qty = 1.0

    if _SECOND_ITEM.search(description or "") and qty <= 1:
        if discounted_price and discounted_price > 0:
            second = discounted_price
        elif discount_rate and 0 < discount_rate <= 100:
            second = regular * (1 - discount_rate / 100)
        else:
            return None
        unit, qty = (regular + second) / 2, 2.0
    elif discounted_price and discounted_price > 0:
        unit = discounted_price / qty
    else:
        m = _N_PLUS_M.search(description or "")
        if m and int(m.group(1)) >= 1 and int(m.group(2)) >= 1:
            n, k = int(m.group(1)), int(m.group(2))
            unit, qty = regular * n / (n + k), float(n + k)
        elif reward_type == 2 and discount_rate and 0 < discount_rate < 100:
            unit = regular * (1 - discount_rate / 100)
        else:
            return None

    if not (MIN_PRICE_RATIO * regular <= unit < regular - 0.005):
        return None
    return round(unit, 2), qty


def offer_conditions(description: str | None) -> tuple[str, ...]:
    """Conditions chains only state in the description text (Rami Levy: 'ב4.90 מעל 75 מו3')."""
    d = description or ""
    out = []
    if m := _MIN_BASKET.search(d):
        out.append(f"בקנייה מעל {m.group(1)} ש\"ח" if m.group(1) else "בקנייה מעל סכום מסוים")
    if m := _LIMIT_WORDS.search(d):
        unit = {"מנה": "מימושים", "מנות": "מימושים", "יח": "יחידות"}.get(m.group(2), "ק\"ג")
        out.append("מוגבל למימוש אחד" if unit == "מימושים" and m.group(1) in (None, "1") else f"מוגבל ל-{m.group(1) or 1} {unit}")
    elif m := _LIMIT.search(d):
        out.append(f"מוגבל ל-{m.group(1) or m.group(2)}")
    return tuple(out)


UNKNOWN_BASKET = 1e9        # "בקניה מעל" with the amount cut off: don't count on it


def offer_limits(description: str | None, buy_qty: float) -> tuple[float | None, float | None]:
    """(most units at this price, minimum purchase) as stated in the description."""
    d = description or ""
    basket = None
    if m := _MIN_BASKET.search(d):
        basket = float(m.group(1)) if m.group(1) else UNKNOWN_BASKET
    units = None
    if m := _LIMIT_WORDS.search(d):
        units = float(m.group(1) or 1) * (buy_qty if m.group(2) in ("מנה", "מנות") else 1)
    elif m := _LIMIT.search(d):
        units = float(m.group(1) or m.group(2))
    # a limit under one round of the offer is a misreading ("4ב10 מו2": two rounds)
    if units is not None and units < buy_qty:
        units *= buy_qty
    return units, basket


# --- price per standard unit -------------------------------------------------

_GRAMS = {"גרם", "גר", "גר'", "ג", "ג'"}
_KG = {"קילוגרם", 'ק"ג', "קג", "קילו", "ק'ג"}
_ML = {"מיליליטר", 'מ"ל', "מל", "מ'ל"}
_LITER = {"ליטר", "ליטרים", "ל", "ל'"}
_UNITS = {"יחידות", "יחידה", "יח", "יח'", "יחידו"}


def per_unit(price: float | None, quantity: float | None, unit_qty: str | None,
             is_weighted: bool | None = False) -> tuple[float, str] | None:
    """Price per 100 g / 100 ml / 1 unit, for comparing different pack sizes.

    Weighted items are priced per kg by law, so price/10 is per 100 g.
    """
    if not price or price <= 0:
        return None
    u = (unit_qty or "").strip()
    if is_weighted and (u in _KG or u in _GRAMS or not u):
        return round(price / 10, 2), "100 גרם"
    if not quantity or quantity <= 0:
        return None
    if u in _GRAMS:
        return round(price * 100 / quantity, 2), "100 גרם"
    if u in _KG:
        return round(price * 100 / (quantity * 1000), 2), "100 גרם"
    if u in _ML:
        return round(price * 100 / quantity, 2), '100 מ"ל'
    if u in _LITER:
        return round(price * 100 / (quantity * 1000), 2), '100 מ"ל'
    if u in _UNITS:
        return round(price / quantity, 2), "יחידה"
    return None


# --- product names -------------------------------------------------------------

@lru_cache(maxsize=100_000)
def _trigrams(name: str | None) -> set[str]:
    s = re.sub(r"[^\w\s]|_|\d+", " ", name or "")
    s = " " + " ".join(w for w in s.split() if len(w) > 1) + " "
    return {s[i:i + 3] for i in range(len(s) - 2)} if s.strip() else set()


def name_similarity(a: str | None, b: str | None) -> float:
    """Share of the shorter name's letter trigrams found in the other (0..1).

    Chains abbreviate freely ('סנסודיין פרונמל' / 'סנסודיין פרנמל'), so this is
    deliberately lenient. Also meant for checking OCR'd receipt lines.
    """
    A, B = _trigrams(a), _trigrams(b)
    if not A or not B:
        return 0.0
    return len(A & B) / min(len(A), len(B))


# Words that describe origin/packing/sale mode, not the produce itself.
_PRODUCE_FILLER = {"ישראל", "שקיל", "במשקל", "אינטרנט", "טרי", "טריים", "טריה", "ארוז", "ארוזה", "בתפזורת", "תפזורת", "מובחר"}


def produce_similarity(a: str | None, b: str | None) -> float:
    """Symmetric (Dice) trigram similarity for loose produce names across chains.

    Unlike name_similarity this does not let a short name fully match a longer,
    different product ('עגבניות' vs 'עגבניות שרי פרימיום').
    """
    def clean(s: str | None) -> str:
        words = re.sub(r"[^\w\s]|_|\d+", " ", s or "").split()
        return " ".join(w for w in words if w not in _PRODUCE_FILLER and len(w) > 1)

    A, B = _trigrams(clean(a)), _trigrams(clean(b))
    if not A or not B:
        return 0.0
    return 2 * len(A & B) / (len(A) + len(B))
