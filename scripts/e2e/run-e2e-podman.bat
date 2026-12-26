@echo off
rem podman 1:1 profile 全量 E2E（E2E_ENV_FILE 指向 podman profile，BASE_URL=19080）
cd /d "%~dp0"
set "E2E_ENV_FILE=%CD%\fixtures\.env.podman"
set "LOG=e2e-podman-%RANDOM%.log"
call npm run test:e2e > "%LOG%" 2>&1
echo EXIT_CODE=%ERRORLEVEL% >> "%LOG%"
echo LOGFILE=%LOG%
