"""CLI: python -m sales_finder <command>

  collect                 download new raw files for the stores in stores.toml + added in the app
  load                    parse raw files not yet loaded into data/prices.db
  run                     collect, then load (what the scheduler calls)
  scan <barcode>          what the app shows after scanning a product barcode
  deals <chain> <store>   notable deals at one store
  serve                   start the HTTP API for the app
"""

from __future__ import annotations

import argparse
import json
import logging
import sys

from .config import DATA_DIR


def _full_speed() -> None:
    """Task Scheduler starts us below normal priority, and Windows 11 slows windowless programs down
    ("efficiency mode"): together that made rebuilding prices take ~33 s instead of ~5."""
    if sys.platform != "win32":
        return
    import ctypes
    from ctypes import wintypes

    class PowerThrottling(ctypes.Structure):
        _fields_ = [("version", wintypes.ULONG), ("control", wintypes.ULONG), ("state", wintypes.ULONG)]

    k = ctypes.WinDLL("kernel32")
    k.GetCurrentProcess.restype = wintypes.HANDLE
    k.SetPriorityClass.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    k.SetProcessInformation.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
    me = k.GetCurrentProcess()
    k.SetPriorityClass(me, 0x20)                                # NORMAL_PRIORITY_CLASS
    off = PowerThrottling(1, 1, 0)                              # execution-speed throttling: controlled by us, off
    k.SetProcessInformation(me, 4, ctypes.byref(off), ctypes.sizeof(off))    # ProcessPowerThrottling


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="sales_finder")
    p.add_argument("command", choices=["collect", "load", "run", "scan", "deals", "serve"])
    p.add_argument("args", nargs="*")
    p.add_argument("-n", "--limit", type=int, default=20)
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=8000)
    p.add_argument("-v", "--verbose", action="store_true")
    args = p.parse_args(argv)

    DATA_DIR.mkdir(parents=True, exist_ok=True)
    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
        handlers=[
            logging.FileHandler(DATA_DIR / "sales_finder.log", encoding="utf-8"),
            # pythonw (used by the scheduled task) has no console: sys.stderr is None
            *([logging.StreamHandler()] if sys.stderr else []),
        ],
    )
    logging.getLogger("httpx").setLevel(logging.WARNING)
    log = logging.getLogger("sales_finder")

    if args.command in ("scan", "deals"):
        from .db import connect
        from .deals import Market, lookup_barcode
        from .load import norm_store

        market = Market(connect())
        if args.command == "scan":
            if len(args.args) != 1:
                p.error("scan needs one barcode")
            result = lookup_barcode(market, args.args[0])
        else:
            if len(args.args) != 2:
                p.error("deals needs <chain> <store_id>")
            result = market.cheaper((args.args[0], norm_store(args.args[1])), limit=args.limit)
        print(json.dumps(result, ensure_ascii=False, indent=1, default=str))
        return 0

    if args.command == "serve":
        import uvicorn

        if sys.stderr is None:   # started windowless (pythonw from Task Scheduler): uvicorn logs to stderr
            sys.stdout = sys.stderr = open(DATA_DIR / "server.log", "a", encoding="utf-8", buffering=1)
        _full_speed()
        # Keep idle connections longer than Tailscale's relay does, so it never reuses one just closed (502)
        uvicorn.run("sales_finder.api:app", host=args.host, port=args.port, timeout_keep_alive=120)
        return 0

    failed = 0
    if args.command in ("collect", "run"):
        from .collect import collect

        stats = collect()
        log.info("collect: %s", stats)
        failed += stats["failed"]
        if args.command == "run":
            from .catalog import refresh

            try:   # branch lists for "add a store" in the app; once a day
                refresh()
            except Exception as e:  # noqa: BLE001 - never fail the price run over it
                log.warning("catalog refresh failed: %s: %s", type(e).__name__, e)
    if args.command in ("load", "run"):
        from .load import load_all, verify_targets

        stats = load_all()
        log.info("load: %s", stats)
        failed += stats["failed"] + len(verify_targets())
        if args.command == "run":
            from .db import backup

            try:
                log.info("backup: %s", backup().name)
            except Exception as e:  # noqa: BLE001
                log.warning("backup failed: %s: %s", type(e).__name__, e)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
