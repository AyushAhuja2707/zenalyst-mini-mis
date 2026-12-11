@echo off
rem One command:  run --input ^<folder^> --output ^<folder^>
rem Needs Java 17+ (a JDK). The only library, the SQLite driver, is already in lib\.
setlocal
where javac >nul 2>nul
if errorlevel 1 (
  echo run: Java JDK 17+ ^(javac^) not found on PATH 1>&2
  exit /b 1
)
call "%~dp0build.cmd" || exit /b 1
java --enable-native-access=ALL-UNNAMED -cp "%~dp0target\classes;%~dp0lib\*" zenmis.Main %*
exit /b %ERRORLEVEL%
