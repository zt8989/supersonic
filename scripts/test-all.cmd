@echo off
rem test-all.cmd - Windows/cmd wrapper for scripts/test-all.sh (forwards to bash).
rem Usage: test-all.cmd check^|prepare^|unit^|integration^|smoke^|gate^|backend^|frontend^|all^|e2e-...
rem   (same args as the .sh entry; prepare delegates to the orca worktree hook scripts/orca/setup-worktree.sh)
rem
rem Bash discovery (all env-derived; no machine-specific paths hardcoded):
rem   1. bash.exe on PATH, skipping %SystemRoot%\System32\bash.exe (that one is the WSL launcher
rem      and fails on machines without a WSL distro);
rem   2. derived from git.exe on PATH (portable/vendored Git for Windows: ...\<root>\cmd\git.exe
rem      or ...\<root>\mingw64\bin\git.exe implies ...\<root>\bin or \usr\bin\bash.exe);
rem   3. Git for Windows registry InstallPath (HKLM / HKCU);
rem   4. standard install locations under %ProgramFiles%, %ProgramFiles(x86)%, %LOCALAPPDATA%.
setlocal enabledelayedexpansion
set "SCRIPT_DIR=%~dp0"
set "BASH_EXE="

for /f "delims=" %%i in ('where bash 2^>nul') do (
  if /i not "%%i"=="%SystemRoot%\System32\bash.exe" if not defined BASH_EXE set "BASH_EXE=%%i"
)

if not defined BASH_EXE (
  for /f "delims=" %%i in ('where git 2^>nul') do (
    if not defined BASH_EXE call :try_from_git "%%~fi"
  )
)

if not defined BASH_EXE call :try_reg "HKLM\SOFTWARE\GitForWindows"
if not defined BASH_EXE call :try_reg "HKCU\SOFTWARE\GitForWindows"

if not defined BASH_EXE if exist "%ProgramFiles%\Git\bin\bash.exe" set "BASH_EXE=%ProgramFiles%\Git\bin\bash.exe"
if not defined BASH_EXE if exist "%ProgramFiles(x86)%\Git\bin\bash.exe" set "BASH_EXE=%ProgramFiles(x86)%\Git\bin\bash.exe"
if not defined BASH_EXE if exist "%LOCALAPPDATA%\Programs\Git\bin\bash.exe" set "BASH_EXE=%LOCALAPPDATA%\Programs\Git\bin\bash.exe"

if not defined BASH_EXE (
  echo [test-all] ERROR: no usable bash found ^(Git Bash^). Install Git for Windows ^(https://git-scm.com^),
  echo [test-all] or run scripts/test-all.sh from Git Bash directly.
  exit /b 2
)

"%BASH_EXE%" "%SCRIPT_DIR%test-all.sh" %*
endlocal & exit /b %errorlevel%

:try_from_git
set "G=%~1"
set "CAND="
if /i "!G:~-12!"=="\cmd\git.exe" (
  set "CAND=!G:~0,-12!\bin\bash.exe"
  if not exist "!CAND!" set "CAND=!G:~0,-12!\usr\bin\bash.exe"
)
if /i "!G:~-20!"=="\mingw64\bin\git.exe" (
  set "CAND=!G:~0,-20!\usr\bin\bash.exe"
  if not exist "!CAND!" set "CAND=!G:~0,-20!\bin\bash.exe"
)
if defined CAND if exist "!CAND!" set "BASH_EXE=!CAND!"
goto :eof

:try_reg
for /f "skip=2 tokens=2,*" %%a in ('reg query "%~1" /v InstallPath 2^>nul') do (
  if exist "%%b\bin\bash.exe" set "BASH_EXE=%%b\bin\bash.exe"
)
goto :eof
