@echo off
rem 拉取 podman 栈基础镜像（环境无关 item 9：镜像 ref 可环境覆盖，缺省官方发布镜像）
cd /d "%~dp0"
if not defined SUPERSONIC_IMAGE set "SUPERSONIC_IMAGE=supersonicbi/supersonic:latest"
if not defined SUPERSONIC_WEBAPP_IMAGE set "SUPERSONIC_WEBAPP_IMAGE=supersonicbi/supersonic-webapp:latest"
echo START %DATE% %TIME% > pull.log
podman pull "%SUPERSONIC_IMAGE%" >> pull.log 2>&1
echo PULL1_EXIT=%ERRORLEVEL% >> pull.log
podman pull "%SUPERSONIC_WEBAPP_IMAGE%" >> pull.log 2>&1
echo PULL2_EXIT=%ERRORLEVEL% >> pull.log
echo DONE %DATE% %TIME% >> pull.log
