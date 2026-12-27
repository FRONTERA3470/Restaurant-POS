; My Restaurant Master POS — Standalone Windows Setup Installer Script
; Builds a single self-contained installer EXE bundling:
;   - UniversalPos-Master.exe (Desktop POS + Kestrel Master Sync Server + WebView2 + System Tray + USB Printing)
;   - cloudflared.exe v2026.12.2 (4G/5G Mobile Data Remote Sync HTTPS Tunnel)
;   - Allow-WiFi-Port-8080.bat (Manual firewall helper)
;   - data\db.json (Initial database, preserved on upgrades & uninstalls)
;   - Android-APK\UniversalPos-Staff.apk (Staff phone companion app v1.5.2, no master login)

#define AppName "My Restaurant Master POS"
#define AppVersion "2.4.2"
#define AppPublisher "My Restaurant"
#define AppExeName "UniversalPos-Master.exe"
#define LiveDir ".\publish"
#define SrcDir "."
#define ApkFile "..\android-pos\app\build\outputs\apk\release\app-release.apk"

[Setup]
AppId={{9A3E5C21-7D4F-4E2B-B60A-5840E210C0FE}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher={#AppPublisher}
DefaultDirName={sd}\UniversalPos-Master
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
OutputDir=.\dist
OutputBaseFilename=UniversalPos-Master-Setup
SetupIconFile={#SrcDir}\app.ico
UninstallDisplayIcon={app}\{#AppExeName}
Compression=lzma2/normal
SolidCompression=no
WizardStyle=modern
PrivilegesRequired=admin
CloseApplications=yes
RestartApplications=no
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
VersionInfoVersion=2.4.2.0
VersionInfoDescription=My Restaurant Master POS & Multi-Device Sync Server Installer

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a &Desktop shortcut"; GroupDescription: "Shortcuts:"
Name: "firewall"; Description: "Allow Hotel Wi-Fi Sync (TCP Port 8080) in Windows Firewall"; GroupDescription: "Network & Sync:"
Name: "autostart"; Description: "Start My Restaurant Master POS automatically when Windows starts"; GroupDescription: "Startup:"; Flags: unchecked

[Dirs]
Name: "{app}\data"; Permissions: users-modify
Name: "{app}\data\backups"; Permissions: users-modify
Name: "{app}\Android-APK"

[Files]
Source: "{#LiveDir}\{#AppExeName}"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#LiveDir}\cloudflared.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#LiveDir}\Allow-WiFi-Port-8080.bat"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#LiveDir}\data\db.json"; DestDir: "{app}\data"; Flags: onlyifdoesntexist uninsneveruninstall
Source: "{#ApkFile}"; DestDir: "{app}\Android-APK"; Flags: ignoreversion

[Icons]
Name: "{group}\{#AppName}"; Filename: "{app}\{#AppExeName}"
Name: "{group}\Android Staff App Folder (APK)"; Filename: "{app}\Android-APK"
Name: "{group}\Allow Wi-Fi Port 8080"; Filename: "{app}\Allow-WiFi-Port-8080.bat"
Name: "{group}\Uninstall {#AppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExeName}"; Tasks: desktopicon
Name: "{commonstartup}\{#AppName}"; Filename: "{app}\{#AppExeName}"; Tasks: autostart

[Run]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""My Restaurant Master Sync (8080)"""; Flags: runhidden; Tasks: firewall
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""My Restaurant Master Sync (8080)"" dir=in action=allow protocol=TCP localport=8080 profile=private,domain,public"; Flags: runhidden; Tasks: firewall
Filename: "{app}\{#AppExeName}"; Description: "Launch {#AppName} now"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""My Restaurant Master Sync (8080)"""; Flags: runhidden; RunOnceId: "RemoveUniversalPosFirewallRule"
