@echo off
rem Compile the Java code into target\classes (needs a JDK, version 17 or newer).
setlocal
pushd "%~dp0"
if exist target\classes rmdir /s /q target\classes
if exist target\test-classes rmdir /s /q target\test-classes
mkdir target\classes\zenmis target\test-classes
javac --release 17 -encoding UTF-8 -d target\classes -cp "lib\*" src\main\java\zenmis\*.java || goto fail
copy /y src\main\resources\zenmis\dashboard.html target\classes\zenmis\ >nul || goto fail
javac --release 17 -encoding UTF-8 -d target\test-classes -cp "target\classes;lib\*" src\test\java\zenmis\*.java || goto fail
popd
exit /b 0
:fail
popd
exit /b 1
