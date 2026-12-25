"""Google Cloud Vision OCR (DOCUMENT_TEXT_DETECTION): reads Hebrew as well as digits.

Used for receipts when an API key is configured: the GOOGLE_VISION_API_KEY
environment variable, or the file data/google_vision.key (one line). Without a
key, receipts fall back to the local RapidOCR engine, which reads digits only.

Vision returns words made of symbols, with a "detected break" after a symbol
when a space or line break follows. We rebuild space-separated tokens from that,
so "7.35" or "20/12/2026" stay one token even if Vision splits them into symbols,
and return one Box per token in image pixels.
"""

from __future__ import annotations

import base64
import os

import httpx

from .config import DATA_DIR

ENDPOINT = "https://vision.googleapis.com/v1/images:annotate"
KEY_FILE = DATA_DIR / "google_vision.key"
_ENDS_TOKEN = {"SPACE", "SURE_SPACE", "EOL_SURE_SPACE", "LINE_BREAK", "HYPHEN"}


class VisionError(RuntimeError):
    pass


def api_key() -> str | None:
    key = os.environ.get("GOOGLE_VISION_API_KEY")
    if not key and KEY_FILE.exists():
        key = KEY_FILE.read_text(encoding="utf-8").strip()
    return key or None


def annotate(image: bytes, key: str, timeout: float = 30) -> dict:
    body = {"requests": [{
        "image": {"content": base64.b64encode(image).decode("ascii")},
        "features": [{"type": "DOCUMENT_TEXT_DETECTION"}],
        "imageContext": {"languageHints": ["he", "en"]},
    }]}
    r = httpx.post(ENDPOINT, params={"key": key}, json=body, timeout=timeout)
    if r.status_code != 200:
        # The error body names the problem (bad key, API not enabled, billing); never includes the key.
        raise VisionError(f"Vision HTTP {r.status_code}: {r.text[:300]}")
    resp = r.json()["responses"][0]
    if "error" in resp:
        raise VisionError(f"Vision: {resp['error'].get('message')}")
    return resp


def _corners(poly: dict) -> tuple[float, float, float, float]:
    vs = poly.get("vertices") or []
    xs = [v.get("x", 0) for v in vs] or [0]
    ys = [v.get("y", 0) for v in vs] or [0]
    return min(xs), max(xs), min(ys), max(ys)


def tokens(resp: dict) -> list[tuple[str, float, float, float, float]]:
    """(text, x0, x1, y0, y1) per space-separated token, in reading order of Vision's layout."""
    out = []
    for page in (resp.get("fullTextAnnotation") or {}).get("pages", []):
        for block in page.get("blocks", []):
            for para in block.get("paragraphs", []):
                text, box = "", None
                for word in para.get("words", []):
                    for sym in word.get("symbols", []):
                        x0, x1, y0, y1 = _corners(sym.get("boundingBox", {}))
                        text += sym.get("text", "")
                        box = (x0, x1, y0, y1) if box is None else (
                            min(box[0], x0), max(box[1], x1), min(box[2], y0), max(box[3], y1))
                        brk = ((sym.get("property") or {}).get("detectedBreak") or {}).get("type")
                        if brk in _ENDS_TOKEN and text:
                            out.append((text, *box))
                            text, box = "", None
                    # A word with no break after it runs into the next one ("7" "." "35").
                if text:
                    out.append((text, *box))
    return out
