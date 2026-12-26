@echo off
cd /d "%~dp0"
echo START %DATE% %TIME% > pull.log
podman pull supersonicbi/supersonic:latest >> pull.log 2>&1
echo PULL1_EXIT=%ERRORLEVEL% >> pull.log
podman pull supersonicbi/supersonic-webapp:latest >> pull.log 2>&1
echo PULL2_EXIT=%ERRORLEVEL% >> pull.log
echo DONE %DATE% %TIME% >> pull.log
