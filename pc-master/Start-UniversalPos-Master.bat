@echo off
title My Restaurant — Master POS & Wi-Fi Sync Server (Port 8080)
cd /d "%~dp0"
set PORT=8080

if not exist "publish\UniversalPos.exe" (
    echo Building My Restaurant Master Server...
    dotnet publish -c Release -o publish
)

:: Open in standalone app-style window using Edge or Chrome if available
where msedge >nul 2>&1
if %ERRORLEVEL%==0 (
    start "" msedge --app=http://localhost:8080
) else (
    where chrome >nul 2>&1
    if %ERRORLEVEL%==0 (
        start "" chrome --app=http://localhost:8080
    ) else (
        start "" "http://localhost:8080"
    )
)

"publish\UniversalPos.exe"
pause
