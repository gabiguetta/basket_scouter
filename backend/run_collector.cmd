@echo off
rem Collect new price/promo files and load them into data\prices.db.
rem Meant for Windows Task Scheduler; logs go to data\sales_finder.log.
set PYTHONUTF8=1
cd /d "%~dp0"
"%~dp0..\.venv\Scripts\python.exe" -m sales_finder run
