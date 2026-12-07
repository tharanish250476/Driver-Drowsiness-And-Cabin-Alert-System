@echo off
REM Driver Drowsiness Monitor - Windows launcher (no Maven needed)
REM One-time: download jSerialComm (jar) from https://github.com/Fazecast/jSerialComm/releases
REM           and save it as  backend\lib\jSerialComm.jar
cd /d "%~dp0"
if not exist lib\jSerialComm.jar (
  echo.
  echo  Missing lib\jSerialComm.jar - download it from
  echo  https://github.com/Fazecast/jSerialComm/releases  and save it in the lib folder.
  echo.
  pause
  exit /b 1
)
if not exist out mkdir out
javac -cp "lib\*" -d out src\main\java\drowsiness\DrowsinessServer.java
if errorlevel 1 (
  echo Compile failed - check that the JDK, not just the JRE, is installed.
  pause
  exit /b 1
)
start "" http://localhost:8080
java -cp "out;lib\*" drowsiness.DrowsinessServer %*
pause
