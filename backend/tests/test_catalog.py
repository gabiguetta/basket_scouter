import json

from sales_finder import catalog
from sales_finder.catalog import Branch


def test_label_adds_chain_city_and_address_once():
    b = Branch("shufersal", "שופרסל", "756", "שלי באר יעקב", "17 יצחק שמיר", "באר יעקב", False)
    assert b.label == "שופרסל שלי באר יעקב (17 יצחק שמיר)"
    b = Branch("super-pharm", "סופר פארם", "247", "סופר-פארם גבעת-שמואל", None, "גבעת שמואל", False)
    assert b.label == "סופר-פארם גבעת-שמואל"          # chain and city already in the name
    b = Branch("carrefour", "קרפור", "443", "קרפור סיטי בר אילן (3174)", "האורנים 1", "גבעת שמואל", False)
    assert b.label == "קרפור סיטי בר אילן גבעת שמואל (האורנים 1)"


def test_city_codes_and_junk_addresses(monkeypatch):
    monkeypatch.setattr(catalog, "_cities", lambda: {"681": "גבעת שמואל"})
    assert catalog._city("0681") == "גבעת שמואל"
    assert catalog._city("0") is None and catalog._city("unknown") is None
    assert catalog._address("https://shop.example/") is None and catalog._address("unknown") is None
    assert catalog._address("victoryonline.co.") is None and catalog._address("הבנים 1") == "הבנים 1"


def test_search_matches_all_words_and_marks_added(tmp_path, monkeypatch):
    monkeypatch.setattr(catalog, "STORES_DIR", tmp_path)
    monkeypatch.setattr(catalog, "_branches_cache", None)
    monkeypatch.setattr(catalog, "_cities", lambda: {"681": "גבעת שמואל", "8600": "רמת גן"})
    (tmp_path / "shufersal.json").write_text(json.dumps({"stores": [
        {"store_id": "645", "name": "BE גבעת שמואל", "address": "ניו פארם", "city": "681", "store_type": 1},
        {"store_id": "100", "name": "דיל רמת גן", "address": "ביאליק 1", "city": "8600", "store_type": 1},
    ]}), encoding="utf-8")
    (tmp_path / "carrefour.json").write_text(json.dumps({"stores": [
        {"store_id": "443", "name": "קרפור סיטי בר אילן", "address": "האורנים 1", "city": "681", "store_type": 1},
    ]}), encoding="utf-8")
    hits = catalog.search("גבעת-שמואל", collected={("shufersal", "645")})
    assert {(h["chain"], h["store_id"]) for h in hits} == {("shufersal", "645"), ("carrefour", "443")}
    assert next(h for h in hits if h["chain"] == "shufersal")["added"] is True
    assert [h["store_id"] for h in catalog.search("שופרסל רמת גן", set())] == ["100"]
    assert catalog.search("x", set()) == []
    assert catalog.find("shufersal", "0645").store_id == "645"


def test_remove_store_only_by_the_device_that_added_it(tmp_path):
    from sales_finder.db import connect
    conn = connect(tmp_path / "t.db")
    b = Branch("carrefour", "קרפור", "0443", "סיטי בר אילן", None, "גבעת שמואל", False)
    catalog.add_store(conn, b, "dev-a")
    assert catalog.remove_store(conn, "carrefour", "443", "dev-b") is False
    assert catalog.remove_store(conn, "carrefour", "443", "dev-a") is True
    assert catalog.added_targets(conn) == []
