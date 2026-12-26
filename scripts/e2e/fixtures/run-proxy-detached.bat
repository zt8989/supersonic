@echo off
cd /d "%~dp0"
python log_proxy.py 18081 > proxy_run.log 2>&1
