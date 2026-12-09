@echo off
rem One-command entry point:  run --input ^<folder^> --output ^<folder^>
setlocal
set "PYTHONPATH=%~dp0;%PYTHONPATH%"
where py >nul 2>nul
if %ERRORLEVEL%==0 (
  py -3 -m zenmis.cli %*
) else (
  python -m zenmis.cli %*
)
exit /b %ERRORLEVEL%
