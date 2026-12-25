# sales_finder

Grocery deals app for Givat Shmuel and the area, built on Israel's price-transparency files.

## Backend (`backend/`)

```
.venv\Scripts\python -m sales_finder run              # collect + load (Task Scheduler runs this 08:00 / 20:00)
.venv\Scripts\python -m sales_finder scan 7290100687109
.venv\Scripts\python -m sales_finder deals rami-levy 034
.venv\Scripts\python -m sales_finder serve             # API on http://127.0.0.1:8000
.venv\Scripts\python -m pytest backend                 # tests (run from backend/)
```

Stores are listed in `backend/stores.toml`. Raw files go to `data/raw/` and the database to `data/prices.db`.
A copy is kept in `data/backups/` after each load (last 7 days). To restore one: stop the "SalesFinder API server" task,
delete `data/prices.db-wal` and `data/prices.db-shm`, copy the backup over `data/prices.db`, start the task.

## Android app (`android/`)

```
cd android
gradlew.bat assembleDebug testDebugUnitTest
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

How the phone reaches the server (no cable needed):

- The API runs on this PC as the logon task "SalesFinder API server" (`pythonw -m sales_finder serve`,
  output in `data/server.log`), listening on 127.0.0.1:8000 only.
- `tailscale serve --bg --https=443 http://127.0.0.1:8000` publishes it to the user's tailnet only,
  under the PC's Tailscale name. The app is built with it: put `salesfinder.server=https://<pc>.<tailnet>.ts.net`
  and `salesfinder.serverIp=<the PC's 100.x address>` in `android/local.properties`, or pass `-Psalesfinder.server=...`.
- The phone needs the Tailscale app connected, and the PC must be on.
