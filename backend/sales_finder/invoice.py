"""PDF receipts, as online shops send them (Victory, Shufersal online...).

A PDF usually carries its text, so it is read exactly, with no OCR. Its items sit
in a table whose columns are found by their headers: code, quantity, unit price,
discount, total. A scanned PDF (no text) is rendered to images and read like a
photo.
"""
from __future__ import annotations

import io
import re
from datetime import datetime

from .receipt import _DATE, _TIME, Box, Line, ParsedReceipt, _settle_total, group_rows, parse_when

_QTY = re.compile(r"^\d{1,4}\.\d{3}$")          # 0.587 / 2.000: quantity or weight
_MONEY = re.compile(r"^-?\d{1,5}\.\d{2}$")
_INVOICE_NO = re.compile(r"^\d{4}/(\d{6,12})$")    # "2026/979001176"
_CHARGE_WORDS = ("משלוח", "דמי", "ליקוט")            # delivery / picking fees: not products
MIN_TEXT_CHARS = 200                                # fewer: a scanned PDF


def is_pdf(data: bytes) -> bool:
    return data[:5] == b"%PDF-"


def _pdf(data: bytes):
    import pypdfium2 as pdfium
    return pdfium.PdfDocument(io.BytesIO(data))


def pdf_boxes(data: bytes, max_pages: int = 6) -> list[Box] | None:
    """Words with positions from the PDF's text, pages stacked top to bottom.
    None when the PDF has (almost) no text: a scan."""
    pdf = _pdf(data)
    boxes: list[Box] = []
    offset, chars = 0.0, 0
    for i in range(min(len(pdf), max_pages)):
        page = pdf[i]
        _, height = page.get_size()
        tp = page.get_textpage()
        n = tp.count_chars()
        chars += n
        word, box = "", None
        def flush():
            if word:
                boxes.append(Box(word, *box))
        for c in range(n):
            ch = tp.get_text_range(c, 1)
            if not ch.strip():
                flush(); word, box = "", None
                continue
            l, b, r, t = tp.get_charbox(c)
            y0, y1 = offset + height - t, offset + height - b
            # Same word: same line, touching (Hebrew runs right to left, digits left to right)
            if box and y0 <= box[3] and y1 >= box[2] and max(l - box[1], box[0] - r) <= 3:
                word += ch
                box = [min(box[0], l), max(box[1], r), min(box[2], y0), max(box[3], y1)]
            else:
                flush(); word, box = ch, [l, r, y0, y1]
        flush()
        offset += height
    return boxes if chars >= MIN_TEXT_CHARS else None


def render_pdf(data: bytes, max_pages: int = 6) -> list[bytes]:
    """JPEG images of a scanned PDF's pages (~200 dpi), for OCR."""
    pdf = _pdf(data)
    out = []
    for i in range(min(len(pdf), max_pages)):
        img = pdf[i].render(scale=200 / 72).to_pil().convert("RGB")
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=90)
        out.append(buf.getvalue())
    return out


def _center(b: tuple[str, float, float, float]) -> float:
    return (b[1] + b[2]) / 2


def parse_table(boxes: list[Box]) -> ParsedReceipt | None:
    """An invoice table: None if there is no "כמות" + "מחיר" header to go by."""
    words = [(b.text, b.x0, b.x1, b.yc) for b in boxes]
    qty_head = next((w for w in words if w[0] == "כמות"), None)
    if qty_head is None:
        return None
    # Header cells span 2-3 text lines around "כמות"; the first item row starts ~13pt below it.
    head = [w for w in words if -15 <= w[3] - qty_head[3] <= 6]
    def col(pred):
        return next((_center(w) for w in head if pred(w[0])), None)
    qty_x = _center(qty_head)
    price_x = col(lambda t: t.startswith("מחיר"))
    if price_x is None:
        return None
    disc_x = col(lambda t: t.startswith("הנחה"))
    code_x = col(lambda t: t == "קוד")
    index_x = col(lambda t: t in ("מס", "#"))
    # Two "סה"כ" headers: total quantity (next to "כמות") and the line total.
    totals = [_center(w) for w in head if w[0].startswith("סה") or "כולל" in w[0]]
    total_x = max((x for x in totals if abs(x - qty_x) > 25), key=lambda x: abs(x - qty_x), default=None)
    if total_x is None:
        return None
    numeric_cols = sorted([(qty_x, "qty"), (price_x, "price"), (total_x, "total")]
                          + ([(disc_x, "disc")] if disc_x is not None else []))
    head_bottom = max(w[3] for w in head)

    lines: list[Line] = []
    charges = 0.0
    trailing: list[float] = []
    purchased_at = receipt_no = None
    total_label = False
    rows = group_rows(boxes)
    for i, row in enumerate(rows):
        toks = sorted(((b.text, b.x0, b.x1) for b in row), key=lambda t: t[1])
        text = " ".join(t for t, _, _ in toks)
        if receipt_no is None and "חשבונית" in text:
            receipt_no = next((m.group(1) for t, _, _ in toks if (m := _INVOICE_NO.match(t))), None)
        if purchased_at is None and (d := _DATE.search(text)):
            near = " ".join(" ".join(b.text for b in r) for r in rows[i:i + 3])   # the time may sit just below
            t = _TIME.search(text) or _TIME.search(near)
            purchased_at = parse_when(d, t)
        if row[0].yc <= head_bottom:
            continue
        if lines and any(t.startswith("סה") for t, _, _ in toks):
            total_label = True
        nums = [t for t in toks if _QTY.match(t[0]) or _MONEY.match(t[0])]
        if len(nums) == len(numeric_cols) and any(_QTY.match(t[0]) for t in nums) and not total_label:
            got = {name: float(t[0]) for t, (_, name) in zip(nums, numeric_cols)}
            digits = [t for t in toks if t[0].isdigit() and len(t[0]) >= 2
                      and (index_x is None or abs(_center(t) - index_x) > 12)]
            if code_x is not None:
                digits.sort(key=lambda t: abs(_center(t) - code_x))
            if not digits:
                continue
            if any(w in text for w in _CHARGE_WORDS):
                charges += got["total"]
                continue
            qty = got["qty"]
            weighted = qty != int(qty) or any(t[0] in ('ק"ג', "ק''ג") for t in toks)
            line = Line(digits[0][0], total=got["total"], unit_price=got["price"])
            if weighted:
                line.weight_kg = qty
            else:
                line.qty = qty
            if got.get("disc"):
                line.flags.append(f"discount_pct:{got['disc']}")
            lines.append(line)
            trailing = []
            continue
        if lines:
            trailing += [float(t[0]) for t in toks if _MONEY.match(t[0])]

    if not lines:
        return None
    r = ParsedReceipt(lines, purchased_at, None, trailing_amounts=trailing, receipt_no=receipt_no,
                      total_label_seen=total_label, charges=round(charges, 2))
    _settle_total(r)
    return r
