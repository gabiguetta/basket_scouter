"""Receipt photo -> what the same basket would cost at the user's other stores.

Pipeline:
  ocr_image      photo -> text boxes (Google Vision when a key is set, else local RapidOCR)
  parse_boxes    boxes -> rows -> receipt lines (code, qty or kg, unit price, total)
  identify_store which of our stores printed it, by matching printed prices
  compare        cost of the same items at every other store + the biggest gap

Two layouts are known: the code at the right edge with everything on one row
(Super Bareket), and the code in the middle with quantity x price, discounts and
packaging credits on rows of their own (Rami Levy).

With RapidOCR, Hebrew comes out as gibberish, and that is fine: everything
we need is digits. Google Vision also reads the Hebrew. Barcoded lines carry a GTIN; produce lines carry the chain's own
short code, which is the item_code in that chain's price files (verified on
a Super Bareket receipt). Each read is double-checked: GTIN check digit,
weight x price/kg = line total, and printed price = the store's published price.
"""

from __future__ import annotations

import itertools
import logging
import re
import statistics
from dataclasses import asdict, dataclass, field
from datetime import datetime, timedelta
from difflib import SequenceMatcher
from functools import lru_cache

from israeli_prices import to_gtin14

from .deals import Listing, Market, StoreKey
from .pricing import produce_similarity

log = logging.getLogger(__name__)

# --- OCR ---------------------------------------------------------------------------


@dataclass
class Box:
    text: str
    x0: float
    x1: float
    y0: float
    y1: float

    @property
    def yc(self) -> float:
        return (self.y0 + self.y1) / 2

    @property
    def h(self) -> float:
        return self.y1 - self.y0


@lru_cache(maxsize=1)
def _engine():
    from rapidocr import RapidOCR  # heavy import; only when a receipt arrives

    return RapidOCR()


class UnreadableImage(ValueError):
    pass


def ocr_image(image: bytes | str) -> list[Box]:
    from . import vision

    key = vision.api_key() if isinstance(image, (bytes, bytearray)) else None
    if key:
        try:
            return [Box(t, x0, x1, y0, y1) for t, x0, x1, y0, y1 in vision.tokens(vision.annotate(bytes(image), key))]
        except (vision.VisionError, vision.httpx.HTTPError) as e:      # down, over quota, or it can't read the file
            log.warning("Google Vision failed (%s), reading locally", type(e).__name__)
    return ocr_local(image)


def ocr_local(image: bytes | str) -> list[Box]:
    try:
        res = _engine()(image)
    except Exception as e:  # noqa: BLE001 - the engine has its own error types for broken images
        raise UnreadableImage("cannot read the image") from e
    boxes = []
    for quad, text in zip(res.boxes if res.boxes is not None else [], res.txts or []):
        xs = [p[0] for p in quad]
        ys = [p[1] for p in quad]
        boxes.append(Box(text, float(min(xs)), float(max(xs)), float(min(ys)), float(max(ys))))
    return boxes


# --- parsing -----------------------------------------------------------------------

# Letters OCR confuses with digits, applied only inside mostly-numeric tokens.
_DIGIT_LOOKALIKES = str.maketrans({"O": "0", "o": "0", "C": "0", "D": "0", "Q": "0", "U": "0",
                                   "I": "1", "l": "1", "|": "1", "i": "1", "S": "5", "s": "5",
                                   "B": "8", "Z": "2", "z": "2", "G": "6"})
_AMOUNT = re.compile(r"^-?\d{1,4}\.\d{2}-?$")
# "%" too: Google Vision read the faded "X" of one weighted row as "%" (Super Bareket, 2026-12-20).
# The "x" may be read twice ("2 x × 6.90").
_WEIGHT = re.compile(r"(\d{1,3}\.\d{1,3})\s*(?:[xX×*%]\s*)+(\d{1,4}\.\d{2})")
_UNITS = re.compile(r"(?<![\d.])(\d{1,3})\s+(?:[xX×*%]\s+)+(\d{1,4}\.\d{2})")     # "2 x 14.50"
_THOUSANDS = re.compile(r"^(-?\d),(\d{3}\.\d{2}-?)$")          # "1,250.50"
_COMMA_DECIMAL = re.compile(r"^(-?\d{1,4}),(\d{2}-?)$")   # "7,90" read for "7.90"
# Dots only with a full year: "10.12.26" may be a version or a branch number
_DATE = re.compile(r"(?<![\d/.])(\d{1,2})(?:/(\d{1,2})/(\d{4}|\d{2})|\.(\d{1,2})\.(\d{4}))(?!\d|[/.]\d)")
_TIME = re.compile(r"(\d{1,2}):(\d{2})")
_SHORT_CODE = re.compile(r"^\d{1,6}$")
_INNER_CODE = re.compile(r"^\d{2,7}$")       # a short code in the middle column, left of the name
_HEBREW = re.compile(r"[א-ת]")
_GTIN_LENGTHS = {8, 12, 13, 14}


def _fix_digits(tok: str) -> str:
    tok = _COMMA_DECIMAL.sub(r"\1.\2", _THOUSANDS.sub(r"\1\2", tok))
    digits = sum(c.isdigit() for c in tok)
    if len(tok) >= 4 and digits / len(tok) >= 0.7:
        return tok.translate(_DIGIT_LOOKALIKES)
    return tok


MAX_AGE = timedelta(days=3 * 365)


def parse_when(date: re.Match, time: re.Match | None) -> str | None:
    """A _DATE match (day/month/year, the year in 2 or 4 digits) and a _TIME match as an ISO string.
    None for a date no purchase could have: a card's expiry, a misread year."""
    day, month, year = (int(g) for g in date.groups() if g)
    try:
        when = datetime(year + 2000 if year < 100 else year, month, day,
                        int(time.group(1)) if time else 0, int(time.group(2)) if time else 0)
    except ValueError:
        return None
    now = datetime.now()
    return when.isoformat(sep=" ") if now - MAX_AGE <= when <= now + timedelta(days=1) else None


@dataclass
class Line:
    code: str
    qty: float | None = None          # items (barcoded / unit lines)
    weight_kg: float | None = None    # weighted lines
    unit_price: float | None = None   # per item or per kg, as printed
    total: float | None = None        # as printed (after fixes, see flags)
    flags: list[str] = field(default_factory=list)
    name: str | None = None           # as printed (Google Vision only)

    @property
    def is_gtin(self) -> bool:
        return len(self.code) in _GTIN_LENGTHS and to_gtin14(self.code) is not None


@dataclass
class ParsedReceipt:
    lines: list[Line]
    purchased_at: str | None
    total: float | None
    flags: list[str] = field(default_factory=list)
    trailing_amounts: list[float] = field(default_factory=list)  # amounts after the last item
    # Read from the Hebrew text (Google Vision only):
    receipt_no: str | None = None       # "חשבונית מס/קבלה 1234567890": identifies a receipt for duplicates
    printed_items: int | None = None    # "13 פריטים", printed near the end
    total_label_seen: bool = False      # a "לתשלום" / "סה"כ" row: the end of the receipt is in the photo
    charges: float = 0.0                # delivery and other fees (online orders): in the total, not products

    @property
    def lines_sum(self) -> float:
        return round(sum(l.total or 0 for l in self.lines), 2)

    @property
    def complete(self) -> bool:
        """The printed total equals the sum of the lines we read."""
        return self.total is not None and abs(self.total - self.lines_sum - self.charges) <= 0.05

    @property
    def header_seen(self) -> bool:
        """The top of the receipt (date, receipt number) is in the photos."""
        return self.purchased_at is not None or self.receipt_no is not None

    @property
    def footer_seen(self) -> bool:
        """The end of the receipt (the total) is in the photos."""
        if any(l.name for l in self.lines):     # Hebrew was read, so the total's own label would be too
            return self.total_label_seen or self.printed_items is not None
        return self.total is not None or self.total_label_seen or self.printed_items is not None

    def completeness(self) -> dict:
        if self.complete:
            suggest = None
        elif not self.footer_seen:
            suggest = "add_rest"    # the end is not in the photos: photograph the rest
        else:
            suggest = "retake"      # the end is there, so lines were misread, not missing: retake it
        return {
            "lines_sum": self.lines_sum,
            "printed_total": self.total,
            "complete": self.complete,
            # > 0: lines worth this much were not read (cut off, or outside the photos)
            "missing_amount": round(self.total - self.lines_sum - self.charges, 2) if self.total is not None else None,
            "charges": self.charges,
            "header_seen": self.header_seen,
            "footer_seen": self.footer_seen,
            "printed_items": self.printed_items,
            "lines_read": len(self.lines),
            "suggest": suggest,
        }

    def to_dict(self) -> dict:
        return asdict(self)


def deskew(boxes: list[Box]) -> list[Box]:
    """Straighten the rows of a tilted photo: at 1600 px wide, a 2 degree tilt puts the two ends
    of a row more than a row apart. The tilt may change down the page (a photo taken at an angle).
    Picks the tilt that packs the boxes into the tightest rows."""
    if len(boxes) < 10:
        return boxes
    import numpy as np

    x = np.array([(b.x0 + b.x1) / 2 for b in boxes])
    y = np.array([b.yc for b in boxes])
    h = statistics.median(b.h for b in boxes)
    x = x - (x.min() + x.max()) / 2
    down = (y - y.min()) / max(float(y.max() - y.min()), 1.0)

    def tightness(top: float, change: float) -> float:
        bins = np.floor((y - (top + change * down) * x) / (0.2 * h)).astype(int)
        n = np.bincount(bins - bins.min())
        return float((n * n).sum() + 2 * (n[1:] * n[:-1]).sum())

    straight = tightness(0, 0)
    best, top, change = max((tightness(t, c), t, c) for t in np.linspace(-0.12, 0.12, 49)
                            for c in np.linspace(-0.06, 0.06, 13))
    if best < 1.1 * straight:
        return boxes
    shift = (top + change * down) * x
    return [Box(b.text, b.x0, b.x1, b.y0 - float(d), b.y1 - float(d)) for b, d in zip(boxes, shift)]


def group_rows(boxes: list[Box]) -> list[list[Box]]:
    """Cluster boxes into printed rows by vertical center."""
    if not boxes:
        return []
    # Boxes in a row sit within ~0.2 h of each other; rows are ~0.75 h apart.
    tol = 0.4 * statistics.median(b.h for b in boxes)
    rows: list[list[Box]] = []
    for b in sorted(boxes, key=lambda b: b.yc):
        if rows and abs(statistics.fmean(x.yc for x in rows[-1]) - b.yc) <= tol:
            rows[-1].append(b)
        else:
            rows.append([b])
    return [sorted(r, key=lambda b: b.x0) for r in rows]


def _tokens(row: list[Box]) -> list[tuple[str, float, float]]:
    """(token, x0, x1) left to right; x spread evenly inside a box."""
    out = []
    for b in row:
        parts = b.text.split()
        w = (b.x1 - b.x0) / max(len(parts), 1)
        for i, p in enumerate(parts):
            out.append((_fix_digits(p), b.x0 + i * w, b.x0 + (i + 1) * w))
    return out


_MISREAD = ("no_amount", "total_misread", "total_from_weight")     # flags of lines that don't add up


def _name(toks: list[tuple[str, float, float]], code: str) -> str | None:
    """The product name on an item's row. Tokens are in x order, so Hebrew is joined from the right."""
    name = " ".join(t for t, _, _ in reversed(toks) if t != code and not _AMOUNT.match(t))
    return name if _HEBREW.search(name) else None


def parse_boxes(boxes: list[Box]) -> ParsedReceipt:
    """Read the photo as it is and straightened, and keep the reading that adds up better: lines
    whose amounts agree (weight x price = printed amount), and the printed total."""
    straightened = deskew(boxes)
    readings = [_parse(boxes)] + ([_parse(straightened)] if straightened is not boxes else [])

    def sense(r: ParsedReceipt) -> tuple[bool, int]:
        bad = sum(any(f.startswith(_MISREAD) for f in l.flags) for l in r.lines)
        return r.complete, len(r.lines) - 2 * bad

    return max(readings, key=sense)       # the photo as it is, when both are as good


def _parse(boxes: list[Box]) -> ParsedReceipt:
    rows = group_rows(boxes)
    right_edge = max((b.x1 for b in boxes), default=0)
    lines: list[Line] = []
    pending: Line | None = None      # short-code line waiting for its weight / quantity row
    waiting: Line | None = None      # barcoded line (already in lines) waiting for its quantity row
    tare: tuple[float, float] | None = None    # (kg, price per kg) of packaging, credited on the next row
    purchased_at = None
    amounts_after_items: list[float] = []
    receipt_no, lone_number, printed_items, total_label = None, None, None, False
    charges = 0.0                    # discounts on the whole receipt (negative)
    ended = False                    # past the total: card and tax numbers, no more items

    for row in rows:
        toks = _tokens(row)
        text = " ".join(t for t, _, _ in toks)
        words = {t for t, _, _ in toks}
        rtl = "".join(t for t, _, _ in reversed(toks))     # Hebrew in reading order, without spaces
        # Column titles ("שם פריט / קוד פריט / לתשלום"): the items start here.
        if "קוד" in words and "פריט" in words:
            lines.clear()
            pending = waiting = tare = None
            receipt_no = receipt_no or lone_number
            amounts_after_items = []
            continue
        if len(toks) == 1 and toks[0][0].isdigit() and 10 <= len(toks[0][0]) <= 14:
            lone_number = toks[0][0]
        # Hebrew rows (Vision); tokens are in x order, so Hebrew reads reversed: match by token.
        if receipt_no is None and any(("קבלה" in w or "חשבונית" in w) for w in words):
            receipt_no = next((t for t in words if t.isdigit() and 6 <= len(t) <= 12), None)
        if printed_items is None and "פריטים" in words:
            printed_items = next((int(t) for t in words if t.isdigit() and 0 < int(t) <= 300), None)
        # "לתשלום", also spaced out "ל ת ש ל ו ם" (Vision read it "לחשלום" on the fixture), or "סה"כ"
        to_pay = "לתשלום" in rtl or any(w.startswith("ל") and w.endswith("שלום") for w in words)
        if to_pay or any(w in ('סה"כ', "סהכ") for w in words):
            total_label = True
        if lines and (to_pay or "סוףהזמנה" in rtl):
            ended = True
        if purchased_at is None:
            purchased_at = next((w for d in _DATE.finditer(text) if (w := parse_when(d, _TIME.search(text)))), None)

        amounts = [float(t.strip("-")) * (-1 if "-" in t else 1) for t, _, _ in toks if _AMOUNT.match(t)]
        gtins = [t for t, _, _ in toks if len(t) in _GTIN_LENGTHS and t.isdigit() and to_gtin14(t)]

        # "0.884 x 9.90 ... 8.75" / "2 x 14.50 ... 29.00": belongs to the code above it.
        measure = None if gtins or ended or min(amounts, default=0) < 0 else _WEIGHT.search(text) or _UNITS.search(text)
        if measure:
            amount, price = float(measure.group(1)), float(measure.group(2))
            by_weight = "." in measure.group(1)
            target, waiting = pending or waiting, None
            if target is None:
                if by_weight and lines:
                    tare = (amount, price)
                continue
            rest = [float(t) for t in text.replace(measure.group(0), " ").split() if _AMOUNT.match(t)]
            target.weight_kg, target.qty = (amount, None) if by_weight else (None, amount)
            target.unit_price = price
            target.flags = [f for f in target.flags if f != "no_amount"]
            computed = round(amount * price + 1e-9, 2)
            printed = rest[0] if rest else None
            if printed is None or abs(printed - computed) > 0.02:
                target.flags.append("total_from_weight" if printed is None else f"total_misread:{printed}")
                target.total = computed
            else:
                target.total = printed
            if target is pending:
                lines.append(pending)
                pending = None
            continue

        if pending is not None:  # a short code with no weight row: a unit item priced on its own row
            if pending.total is not None:
                lines.append(pending)
            pending = None

        if ended:
            amounts_after_items += amounts
            continue

        if gtins:
            line = Line(gtins[0], qty=1, name=_name(toks, gtins[0]))
            if amounts:
                line.total = line.unit_price = amounts[0]   # leftmost amount column
                waiting = None
            else:
                line.flags.append("no_amount")
                waiting = line
            lines.append(line)
            amounts_after_items, tare = [], None
            continue

        # Discount or packaging credit: applies to the item above. Its text may start on the row before.
        if lines and (off := next((a for a in amounts if a < 0), None)) is not None:
            last = lines[-1]
            if any(w.startswith("קופון") for w in words) or -off > (last.total or 0) + 0.02 and not last.flags:
                if not any(w.startswith("קופון") for w in words) and _off_the_group(lines, off):
                    tare = None
                    continue
                charges = round(charges + off, 2)       # off the whole receipt, not off the item above
                tare = None
                continue
            last.total = round((last.total or 0) + off, 2)
            last.flags.append(f"discount:{off}")
            if tare and last.weight_kg and abs(-off - tare[0] * tare[1]) <= 0.02:
                last.weight_kg = round(last.weight_kg - tare[0], 3)      # the packaging isn't product
            tare = None
            continue

        # Short internal code: rightmost token, in the code column at the right edge...
        last_tok, _, x1 = toks[-1] if toks else ("", 0, 0)
        if _SHORT_CODE.match(last_tok) and x1 >= 0.85 * right_edge:
            code = last_tok
        else:   # ...or the first thing after the amount, with the name to its right
            k = next((i for i, (t, _, _) in enumerate(toks) if not _AMOUNT.match(t)), len(toks))
            code = toks[k][0] if k < len(toks) and _INNER_CODE.match(toks[k][0]) \
                and any(_HEBREW.search(t) for t, _, _ in toks[k + 1:]) and (not amounts or len(toks[k][0]) >= 3) else None
        if code:
            pending = Line(code, name=_name(toks, code))
            if amounts:
                pending.qty, pending.total, pending.unit_price = 1, amounts[0], amounts[0]
            amounts_after_items, tare = [], None
            continue
        amounts_after_items += amounts

    if pending is not None and pending.total is not None:
        lines.append(pending)

    receipt = ParsedReceipt(lines, purchased_at, None, trailing_amounts=amounts_after_items,
                            receipt_no=receipt_no, printed_items=printed_items, total_label_seen=total_label, charges=charges)
    _settle_total(receipt)
    return receipt


def _off_the_group(lines: list[Line], off: float) -> bool:
    """"4 ב-10" after four rows of the same item: a discount larger than the last row, off all of them."""
    same = list(itertools.takewhile(lambda l: l.code == lines[-1].code, reversed(lines)))
    whole = sum(l.total or 0 for l in same)
    if len(same) < 2 or -off > whole + 0.02:
        return False
    left = off
    for i, l in enumerate(same):
        part = left if i == len(same) - 1 else round(off * (l.total or 0) / whole, 2)
        l.total = round((l.total or 0) + part, 2)
        l.flags.append(f"discount:{part}")
        left = round(left - part, 2)
    return True


def _settle_total(r: ParsedReceipt) -> None:
    """Pick the printed total among the amounts after the last item: the one
    equal to the lines' sum if any, else the largest (a total, then change/VAT)."""
    r.total = next((a for a in r.trailing_amounts if abs(a - r.lines_sum - r.charges) <= 0.05), None)
    r.flags = [f for f in r.flags if not f.startswith("total_mismatch")]
    if r.total is None:
        r.total = max(r.trailing_amounts, default=None)
        r.flags.append(f"total_mismatch:lines={r.lines_sum}")


def _better(a: Line, b: Line, a_cut: bool, b_cut: bool) -> Line:
    """The same printed line in two photos: the reading to keep. A line at the edge of a photo
    (*_cut) may be missing the rows below it (its discount) or above it."""
    bad_a, bad_b = (sum(f.startswith(_MISREAD) for f in l.flags) for l in (a, b))
    if bad_a != bad_b:
        return a if bad_a < bad_b else b
    return b if a_cut else a


@dataclass
class Overlap:
    matches: int                 # lines found in both photos
    drop: int                    # lines at the end of the first photo that `lines` replaces
    skip: int                    # lines at the start of the second photo that `lines` replaces
    lines: list[Line]


def _overlaps(a: list[Line], b: list[Line], top: int = 6) -> list[Overlap]:
    """The ways the end of photo a can be the start of photo b, most shared lines first; always
    ends with "no overlap". A line misread (or missed) in one of the photos doesn't break it."""
    ca, cb = [l.code for l in a], [l.code for l in b]
    found: list[Overlap] = []
    for ka in range(1, len(a) + 1):
        for kb in range(max(1, ka - 2), min(len(b), ka + 2) + 1):
            if ca[-ka] != cb[0] and ca[-1] != cb[kb - 1]:
                continue
            tail, head = a[-ka:], b[:kb]
            sm = SequenceMatcher(None, ca[-ka:], cb[:kb], autojunk=False)
            matches = sum(m.size for m in sm.get_matching_blocks())
            if matches < 0.7 * max(ka, kb):
                continue
            lines: list[Line] = []
            for op, i1, i2, j1, j2 in sm.get_opcodes():
                if op == "equal":
                    lines += [_better(tail[i], head[j], i == ka - 1, j == 0) for i, j in zip(range(i1, i2), range(j1, j2))]
                else:
                    lines += tail[i1:i2] + head[j1:j2]
            found.append(Overlap(matches, ka, kb, lines))
    found.sort(key=lambda o: (-o.matches, len(o.lines)))
    return found[:top] + [Overlap(0, 0, 0, [])]


def _in_order(parts: list[ParsedReceipt]) -> list[ParsedReceipt]:
    """The photos top to bottom. They are normally sent that way; another order is used
    only when the photos clearly continue each other better in it."""
    n = len(parts)
    shared = {(i, j): _overlaps(parts[i].lines, parts[j].lines)[0].matches for i, j in itertools.permutations(range(n), 2)}
    score = lambda order: sum(shared[p] for p in zip(order, order[1:]))  # noqa: E731
    given = tuple(range(n))
    best = max(itertools.permutations(given), key=score)
    return [parts[i] for i in best] if score(best) >= score(given) + 2 else parts


def merge_parts(parts: list[ParsedReceipt]) -> ParsedReceipt:
    """Join photos of one long receipt.

    Users are told to overlap photos by a few lines, so the end of one photo
    repeats at the start of the next. Repeated rows are dropped. A real
    duplicate purchase at the boundary (two of the same item) looks exactly
    like overlap, so when the printed total is readable we try the possible
    overlaps and keep the combination whose sum matches it.
    """
    parts = [p for p in parts if p.lines or p.trailing_amounts or p.purchased_at]
    if not parts:
        return ParsedReceipt([], None, None, ["no_lines"])
    if len(parts) == 1:
        _settle_total(parts[0])
        return parts[0]
    parts = _in_order(parts)

    def build(choice: tuple[Overlap, ...]) -> list[Line]:
        merged = list(parts[0].lines)
        for o, part in zip(choice, parts[1:]):
            merged = merged[:len(merged) - o.drop] + o.lines + part.lines[o.skip:]
        return merged

    # Overlap candidates per boundary, computed against the previous part only
    # (photos overlap their neighbour, not earlier ones).
    candidates = [_overlaps(prev.lines, nxt.lines) for prev, nxt in zip(parts, parts[1:])]
    trailing = parts[-1].trailing_amounts
    # Photos overlap, so the same discount may be in two of them, or two of the same size may be real:
    # the total tells.
    each = [p.charges for p in parts if p.charges]
    ways = list(dict.fromkeys(round(c, 2) for c in (sum(set(each)), sum(each), min(each, default=0.0))))
    charges = ways[0]
    best = tuple(c[0] for c in candidates)                 # largest overlap everywhere
    for choice in itertools.islice(itertools.product(*candidates), 256):
        lines_total = sum(l.total or 0 for l in build(choice))
        fits = next((c for c in ways if any(abs(a - lines_total - c) <= 0.05 for a in trailing)), None)
        if fits is not None:
            best, charges = choice, fits
            break

    merged = ParsedReceipt(
        lines=build(best),
        purchased_at=next((p.purchased_at for p in parts if p.purchased_at), None),
        total=None,
        trailing_amounts=trailing,
        flags=[f"overlap:{o.matches}" for o in best],
        receipt_no=next((p.receipt_no for p in parts if p.receipt_no), None),
        printed_items=next((p.printed_items for p in reversed(parts) if p.printed_items), None),
        total_label_seen=any(p.total_label_seen for p in parts),
        charges=charges,
    )
    _settle_total(merged)
    return merged


# --- matching ------------------------------------------------------------------------

def _listing_at(market: Market, key: StoreKey, code: str) -> Listing | None:
    listings = market.listings.get(key, {})
    if hit := listings.get(code) or listings.get(code.lstrip("0")):
        return hit
    if g := to_gtin14(code) if len(code) in _GTIN_LENGTHS else None:
        return next((l for l in market.by_gtin.get(g, []) if (l.chain, l.store_id) == key), None)
    # Rami Levy prints 104 for the price file's 7290000000104 (red pepper).
    return listings.get("729" + code.zfill(10)) if len(code) <= 7 else None


def use_file_codes(market: Market, receipt: ParsedReceipt, key: StoreKey) -> None:
    """Replace shortened printed codes with the store's own item codes, which purchase history uses."""
    for line in receipt.lines:
        if len(line.code) <= 7 and (lst := _listing_at(market, key, line.code)):
            line.code = lst.item_code


def identify_store(market: Market, receipt: ParsedReceipt) -> tuple[StoreKey | None, dict]:
    """The store whose published shelf prices best match the printed ones."""
    scores = {}
    for key in market.stores:
        hits = 0
        for line in receipt.lines:
            lst = _listing_at(market, key, line.code)
            if lst and line.unit_price is not None and abs(lst.regular - line.unit_price) <= 0.011:
                hits += 1
        scores[key] = hits
    best = max(scores, key=scores.get, default=None)
    if best is None or scores[best] < max(2, len(receipt.lines) // 3):
        return None, scores
    return best, scores


PRODUCE_MIN_SIMILARITY = 0.65   # "פלפל אדום" vs "בצל אדום" scores 0.59
PRODUCE_PRICE_RATIO = 3.0


def _match_elsewhere(market: Market, src: Listing, key: StoreKey) -> tuple[Listing | None, str]:
    """Same product at another store: exact by barcode or same-chain code,
    approximate by name for produce (each chain has its own produce codes)."""
    if key[0] == src.chain and (hit := market.listings.get(key, {}).get(src.item_code)):
        return hit, "exact"
    if src.gtin:
        if market.is_suspect(src):
            return None, "none"
        hit = next((l for l in market.by_gtin.get(src.gtin, [])
                    if (l.chain, l.store_id) == key and not market.is_suspect(l)), None)
        return hit, ("exact" if hit else "none")
    if src.is_weighted:
        best, best_sim = None, 0.0
        for cand in market.listings.get(key, {}).values():
            if not cand.is_weighted:
                continue
            if not (1 / PRODUCE_PRICE_RATIO <= cand.regular / src.regular <= PRODUCE_PRICE_RATIO):
                continue
            sim = produce_similarity(src.name, cand.name)
            if sim > best_sim or (sim == best_sim and best and len(cand.name or "") < len(best.name or "")):
                best, best_sim = cand, sim
        if best is not None and best_sim >= PRODUCE_MIN_SIMILARITY:
            return best, "approximate"
    return None, "none"


def _cost(lst: Listing, amount: float, spend: float) -> float:
    """What this amount costs there: a multi-buy offer only for the units bought at it, within the
    offer's limit, and one with a minimum purchase only when the whole basket reaches it."""
    if not lst.is_weighted and amount == int(amount):
        from .shopping import pay_for
        return pay_for(lst, int(amount), more=False, spend=spend)["pay"]
    best = amount * lst.regular
    for o in lst.offers:
        if not o.members_only and (o.min_basket or 0) <= spend and (o.buy_qty <= 1 or amount + 1e-9 >= o.buy_qty):
            at_offer = min(amount, o.max_units or amount)
            best = min(best, at_offer * o.unit_price + (amount - at_offer) * lst.regular)
    return round(best, 2)


def compare(market: Market, receipt: ParsedReceipt, store: StoreKey) -> dict:
    # Aggregate duplicate lines (two cottage cheeses print as two lines).
    items: dict[str, dict] = {}
    unknown = []
    for line in receipt.lines:
        src = _listing_at(market, store, line.code)
        if src is None:
            unknown.append(asdict(line))
            continue
        it = items.setdefault(src.item_code, {"src": src, "amount": 0.0, "paid": 0.0, "weighted": line.weight_kg is not None})
        it["amount"] += line.weight_kg if line.weight_kg is not None else (line.qty or 1)
        it["paid"] += line.total or 0
    if receipt.charges < 0 and receipt.lines_sum > 0:      # a coupon on the whole receipt: everything cost less
        share = max(0.0, 1 + receipt.charges / receipt.lines_sum)
        for it in items.values():
            it["paid"] *= share

    stores = []
    for key in market.stores:
        if key == store:
            continue
        rows = []
        there = [(it, *_match_elsewhere(market, it["src"], key)) for it in items.values()]
        spend = sum(it["amount"] * o.regular for it, o, _ in there if o)
        for it, other, how in there:
            if other is None:
                continue
            cost = _cost(other, it["amount"], spend)
            rows.append({
                "name": it["src"].name, "item_code": it["src"].item_code,
                "amount": round(it["amount"], 3), "unit": "kg" if it["weighted"] else "units",
                "paid": round(it["paid"], 2), "cost_there": cost, "gap": round(it["paid"] - cost, 2),
                "name_there": other.name, "match": how,
                "offer_there": other.best_offer.description if other.best_offer and cost < it["amount"] * other.regular else None,
            })
        if not rows:
            continue
        paid = round(sum(r["paid"] for r in rows), 2)
        cost = round(sum(r["cost_there"] for r in rows), 2)
        rows.sort(key=lambda r: r["gap"], reverse=True)
        stores.append({
            "chain": key[0], "store_id": key[1], "store": market.labels.get(key),
            "items_matched": len(rows), "items_total": len(items),
            "paid_for_matched": paid, "cost_there": cost,
            "saving": round(paid - cost, 2),
            "saving_pct": round(100 * (paid - cost) / paid, 1) if paid else 0.0,
            "biggest_gap": rows[0] if rows[0]["gap"] > 0 else None,
            "items": rows,
        })
    stores.sort(key=lambda s: s["saving"], reverse=True)
    return {
        "store": {"chain": store[0], "store_id": store[1], "label": market.labels.get(store)},
        "purchased_at": receipt.purchased_at,
        "total": receipt.total,
        "items": [
            {"item_code": c, "name": it["src"].name, "amount": round(it["amount"], 3),
             "unit": "kg" if it["weighted"] else "units", "paid": round(it["paid"], 2)}
            for c, it in items.items()
        ],
        "unrecognized_lines": unknown,
        "comparisons": stores,
        "prices_as_of": {f"{c}/{s}": t for (c, s), t in market.price_snapshot.items()},
    }


def analyze(market: Market, receipt: ParsedReceipt, store: StoreKey | None = None) -> dict:
    """Identify the store (unless given) and compare the basket."""
    scores = {}
    if store is None:
        store, scores = identify_store(market, receipt)
    if store is None:
        return {"error": "store_not_identified", "parsed": receipt.to_dict(),
                "store_scores": {f"{c}/{s}": n for (c, s), n in scores.items()}}
    result = compare(market, receipt, store)
    result["parsed"] = receipt.to_dict()
    result["completeness"] = receipt.completeness()
    return result


def _same_receipt(r: ParsedReceipt, row, saved_codes) -> bool:
    """Is a saved receipt (same device and store) this one, photographed again?
    The receipt number decides when both have one. Otherwise the purchase minute;
    or, same day and same total (the time may be misread); or, with no date, the total
    and most of the products (`saved_codes`: the saved receipt's item codes, read when needed)."""
    if r.receipt_no and row["receipt_no"]:
        return r.receipt_no == row["receipt_no"]
    same_total = r.total is not None and row["total"] is not None and abs(r.total - row["total"]) <= 0.01
    if r.purchased_at and row["purchased_at"]:
        return r.purchased_at == row["purchased_at"] or (r.purchased_at[:10] == row["purchased_at"][:10] and same_total)
    if not same_total:
        return False
    mine, saved = {l.code for l in r.lines}, saved_codes(row["id"])
    return not mine or not saved or len(mine & saved) >= 0.5 * min(len(mine), len(saved))


def save(conn, receipt: ParsedReceipt, store: StoreKey, device_id: str | None = None) -> tuple[int, dict | None]:
    """Store a parsed receipt. Returns (receipt id, None when new, else the earlier copy).

    The same receipt is often uploaded again: retaken, or completed with a photo of
    its end (see _same_receipt). The saved copy is replaced only by a more complete
    one. A receipt saved before devices had ids is claimed by the first device that
    uploads it again.
    """
    now = datetime.now().isoformat(sep=" ", timespec="seconds")
    with conn:
        rows = conn.execute(
            """SELECT id, device_id, n_lines, complete, purchased_at, total, receipt_no, uploaded_at FROM receipts
               WHERE chain = ? AND store_id = ? AND (device_id IS ? OR device_id IS NULL)
               ORDER BY device_id IS NULL, id DESC""",
            (*store, device_id),
        ).fetchall()
        def codes(rid: int) -> set[str]:
            return {r[0] for r in conn.execute("SELECT item_code FROM receipt_lines WHERE receipt_id = ?", (rid,))}

        row = next((r for r in rows if _same_receipt(receipt, r, codes)), None)
        if row is not None:
            better = (receipt.complete and not row["complete"]) or (
                bool(receipt.complete) == bool(row["complete"]) and len(receipt.lines) > (row["n_lines"] or 0))
            if better:
                # Lines the user removed stay removed in the better copy.
                removed = {r[0] for r in conn.execute(
                    "SELECT item_code FROM receipt_lines WHERE receipt_id = ? AND excluded = 1", (row["id"],))}
                conn.execute("DELETE FROM receipt_lines WHERE receipt_id = ?", (row["id"],))
                _insert_lines(conn, row["id"], receipt)
                conn.executemany("UPDATE receipt_lines SET excluded = 1 WHERE receipt_id = ? AND item_code = ?",
                                 [(row["id"], c) for c in removed])
                conn.execute(
                    """UPDATE receipts SET total = ?, n_lines = ?, complete = ?, uploaded_at = ?,
                       purchased_at = COALESCE(?, purchased_at), receipt_no = COALESCE(?, receipt_no) WHERE id = ?""",
                    (receipt.total, len(receipt.lines), int(receipt.complete), now,
                     receipt.purchased_at, receipt.receipt_no, row["id"]))
            if row["device_id"] is None and device_id:
                conn.execute("UPDATE receipts SET device_id = ? WHERE id = ?", (device_id, row["id"]))
            return row["id"], {"receipt_id": row["id"], "first_uploaded_at": row["uploaded_at"], "replaced": bool(better),
                            # the copy that is now saved is complete (nothing left to fix)
                            "saved_complete": bool(receipt.complete if better else row["complete"])}
        rid = conn.execute(
            """INSERT INTO receipts (device_id, chain, store_id, purchased_at, total, n_lines, complete, uploaded_at, receipt_no)
               VALUES (?,?,?,?,?,?,?,?,?)""",
            (device_id, *store, receipt.purchased_at, receipt.total, len(receipt.lines), int(receipt.complete), now,
             receipt.receipt_no),
        ).lastrowid
        _insert_lines(conn, rid, receipt)
        return rid, None


def _insert_lines(conn, rid: int, receipt: ParsedReceipt) -> None:
    conn.executemany(
        """INSERT INTO receipt_lines (receipt_id, line_no, item_code, gtin, qty, weight_kg, unit_price, total, name)
           VALUES (?,?,?,?,?,?,?,?,?)""",
        [(rid, i, l.code, to_gtin14(l.code) if l.is_gtin else None, l.qty, l.weight_kg, l.unit_price, l.total, l.name)
         for i, l in enumerate(receipt.lines)],
    )
