@echo off
title Allow My Restaurant Wi-Fi Sync Port 8080
echo Adding Windows Firewall rule for TCP Port 8080 (Hotel Wi-Fi / LAN)...
netsh advfirewall firewall delete rule name="My Restaurant Master Sync (8080)" >nul 2>&1
netsh advfirewall firewall add rule name="My Restaurant Master Sync (8080)" dir=in action=allow protocol=TCP localport=8080 profile=private,domain,public
if %ERRORLEVEL%==0 (
    echo.
    echo SUCCESS! Phones on your hotel Wi-Fi (YourWiFi) can now sync on port 8080.
) else (
    echo.
    echo Right-click this file and choose "Run as administrator" to add the firewall rule.
)
pause
