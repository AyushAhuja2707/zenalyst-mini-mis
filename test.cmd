@echo off
rem Run the tests:  test     (set ZENMIS_DATA if the data pack is somewhere else)
setlocal
call "%~dp0build.cmd" || exit /b 1
pushd "%~dp0"
java --enable-native-access=ALL-UNNAMED -cp "target\test-classes;target\classes;lib\*" zenmis.SelfTest
set RC=%ERRORLEVEL%
popd
exit /b %RC%
