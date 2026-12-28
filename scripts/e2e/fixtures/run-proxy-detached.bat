@echo off
rem 脱机拉起日志代理（环境无关 item 9：端口走 E2E_LOG_PROXY_PORT，缺省 18081）
cd /d "%~dp0"
if not defined E2E_LOG_PROXY_PORT set "E2E_LOG_PROXY_PORT=18081"
python log_proxy.py "%E2E_LOG_PROXY_PORT%" > proxy_run.log 2>&1
