@echo off
cd /d "%~dp0"
call npm run test:e2e > e2e-run-%RANDOM%.log 2>&1
echo EXIT_CODE=%ERRORLEVEL% >> e2e-run-%RANDOM%.log
