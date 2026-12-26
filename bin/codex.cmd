@echo off
:: codex.cmd -- starts the real codex through the node resolver of the wkappbot-kih checkout beside this repo.
set "WKWRAP=%~dp0..\..\wkappbot-kih\tools\wkjs\delegation\wkwrap.js"
if not exist "%WKWRAP%" goto nowrap
node "%WKWRAP%" codex %*
exit /b %ERRORLEVEL%
:nowrap
echo codex: resolver not found: "%WKWRAP%" 1>&2
exit /b 127
