@echo off
setlocal

REM Function to execute the build script
:execute_build_script
echo Executing build script: assembly\bin\supersonic-build.bat
call assembly\bin\supersonic-build.bat
if %errorlevel% neq 0 (
    echo Build script failed. Exiting.
    exit /b 1
)
goto :eof

REM Function to build the Docker image
:build_docker_image
set "version=%1"
REM OCI traceability labels (item 39): GIT_COMMIT = source commit, BUILD_DATE = RFC3339 build time.
REM Environment variables win (CI passes GIT_COMMIT directly); otherwise derive from git HEAD / UtcNow.
if not defined GIT_COMMIT (
    for /f "delims=" %%i in ('git rev-parse HEAD 2^>nul') do set "GIT_COMMIT=%%i"
)
if not defined GIT_COMMIT set "GIT_COMMIT=unknown"
if not defined BUILD_DATE (
    for /f "delims=" %%i in ('powershell -NoProfile -Command "[DateTime]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ssZ')"') do set "BUILD_DATE=%%i"
)
echo Building Docker image: supersonic:%version% (revision=%GIT_COMMIT%)
docker build --no-cache --build-arg SUPERSONIC_VERSION=%version% --build-arg GIT_COMMIT=%GIT_COMMIT% --build-arg BUILD_DATE=%BUILD_DATE% -t supersonicbi/supersonic:%version% -f docker\Dockerfile .
if %errorlevel% neq 0 (
    echo Docker build failed. Exiting.
    exit /b 1
)
echo Docker image supersonic:%version% built successfully.
goto :eof

REM Main script execution
set "VERSION=%1"
if "%VERSION%"=="" (
    echo Usage: %0 ^<version^>
    exit /b 1
)

call :execute_build_script
call :build_docker_image %VERSION%

endlocal