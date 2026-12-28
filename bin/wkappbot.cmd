@echo off
setlocal

rem wkappbot.cmd -- bootstrap fallback: auto-builds wkappbot.exe when missing.
rem Lives in wkappbot-sdk/bin/ (committed). Windows prefers .exe over .cmd,
rem so this only fires when wkappbot.exe is absent (first clone / clean env).

set THIS_DIR=%~dp0
if "%THIS_DIR:~-1%"=="\" set THIS_DIR=%THIS_DIR:~0,-1%

set WKEXE=%THIS_DIR%\wkappbot.exe
set WKCORE=%THIS_DIR%\wkappbot-core.exe

if not exist "%WKEXE%" goto :rebuild
if not exist "%WKCORE%" goto :warn_core
goto :run

:rebuild
rem USER-SIDE bootstrap build through the repository's build.cmd. The lock file is
rem held open while the build runs, so concurrent fallbacks (PATH resolves this .cmd
rem only while wkappbot.exe is absent) collapse to ONE build. The handle closes with
rem the process, so a dead build never leaves a stale lock.
echo [wkappbot] wkappbot.exe missing -- running build.cmd...
set "WKRAN="
9>"%TEMP%\wkappbot-bootstrap.lock" (
    set "WKRAN=1"
    call "%THIS_DIR%\..\build.cmd"
)
if not exist "%WKEXE%" (
    if not defined WKRAN (
        echo [wkappbot] launcher build already in progress -- retry shortly.
    ) else (
        echo [wkappbot] build.cmd did not produce wkappbot.exe
    )
    exit /b 1
)
if not exist "%WKCORE%" goto :warn_core
goto :run

:warn_core
echo [wkappbot] WARNING: wkappbot-core.exe missing.
echo             Build or copy core from the WKAppBot core repo.
echo             Launcher-only commands work, core-dependent commands will fail.

:run
if not exist "%WKEXE%" (
    echo [wkappbot] ERROR: wkappbot.exe still missing after build attempt
    exit /b 1
)
"%WKEXE%" %*
exit /b %ERRORLEVEL%
