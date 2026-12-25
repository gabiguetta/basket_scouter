from datetime import datetime

from sales_finder import api, db
from tests.test_deals import add_promo, add_snapshots


def test_prices_refresh_when_an_offer_ends(tmp_path, monkeypatch):
    path = tmp_path / "t.db"
    conn = db.connect(path)
    add_snapshots(conn, "a", "1", [0]); add_promo(conn, "a", "1", "p", "1", 5.0)
    conn.execute("UPDATE promotions SET start_time='2026-12-20 00:00:00', end_time='2026-12-24 14:59:59'"); conn.commit()
    monkeypatch.setattr(api, "connect", lambda *a, **k: db.connect(path))
    v = lambda *t: api._data_version(datetime(2026, 12, 24, *t))
    assert v(9, 0) == v(14, 59) != v(15, 0) == v(23, 0)
    assert v(23, 59) != api._data_version(datetime(2026, 12, 25, 0, 0))      # a new day: "until the 24th" is over
    conn.close()


def test_backup_is_a_readable_copy_and_old_ones_go(tmp_path):
    path = tmp_path / "prices.db"
    conn = db.connect(path)
    conn.execute("INSERT INTO shopping_items (owner, text, created_at, updated_at) VALUES ('hh', 'חלב', 'x', 'x')") if conn.execute(
        "SELECT 1 FROM sqlite_master WHERE name='shopping_items'").fetchone() else add_snapshots(conn, "a", "1", [0])
    conn.commit()
    folder = tmp_path / "backups"; folder.mkdir()
    for d in range(10, 20):
        (folder / f"prices-2026-11-{d}.db").write_bytes(b"old")
    out = db.backup(path, folder)          # taken while the server has the database open
    copy = db.connect(out)
    assert copy.execute("SELECT COUNT(*) FROM snapshots").fetchone() == conn.execute("SELECT COUNT(*) FROM snapshots").fetchone()
    copy.close(); conn.close()
    names = sorted(p.name for p in folder.glob("*.db"))
    assert len(names) == db.KEEP_BACKUPS and out.name in names and "prices-2026-11-10.db" not in names
