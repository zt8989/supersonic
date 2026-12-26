@echo off
cd /d "%~dp0"
call npx playwright test thinking-levels > e2e-think-%RANDOM%.log 2>&1
echo EXIT_CODE=%ERRORLEVEL% >> e2e-think-%RANDOM%.log
