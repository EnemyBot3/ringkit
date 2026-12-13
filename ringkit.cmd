@echo off
rem ringkit laptop tool: ringkit login | cameras | snapshot | listen
"C:\Program Files\Android\Android Studio\jbr\bin\java.exe" -cp "%~dp0out;%~dp0lib\json-20240303.jar" dev.ringkit.cli.Main %*
