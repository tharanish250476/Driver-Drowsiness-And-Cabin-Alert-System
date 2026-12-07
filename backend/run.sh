#!/usr/bin/env bash
# Driver Drowsiness Monitor - Linux/macOS launcher (no Maven needed)
# One-time: download jSerialComm from https://github.com/Fazecast/jSerialComm/releases
#           and save it as  backend/lib/jSerialComm.jar
cd "$(dirname "$0")"
if [ ! -f lib/jSerialComm.jar ]; then
  echo "Missing lib/jSerialComm.jar - download it from https://github.com/Fazecast/jSerialComm/releases"; exit 1
fi
mkdir -p out
javac -cp "lib/*" -d out src/main/java/drowsiness/DrowsinessServer.java || exit 1
echo "Open http://localhost:8080"
exec java -cp "out:lib/*" drowsiness.DrowsinessServer "$@"
