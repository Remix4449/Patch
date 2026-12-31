@echo off
chcp 65001 > nul
cd /d "%~dp0"
title Patch
"runtime\bin\java.exe" -Dpatch.www=app\www -Dstdout.encoding=UTF-8 -jar app\patch.jar %*
if errorlevel 1 pause
