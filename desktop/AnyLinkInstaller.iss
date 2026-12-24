#ifndef AppVersion
  #define AppVersion "1.0.3"
#endif

[Setup]
AppId={{8D6B9E17-6C41-4F43-B69C-94E88B5D7C2A}
AppName=AnyLink Universal Downloader
AppVersion={#AppVersion}
AppPublisher=AnyLink
AppPublisherURL=https://github.com/Nullscope12/AnyLink
AppSupportURL=https://github.com/Nullscope12/AnyLink/releases
DefaultDirName={autopf}\AnyLink
DefaultGroupName=AnyLink Universal Downloader
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
OutputDir=..\dist
OutputBaseFilename=AnyLink-Setup-v{#AppVersion}
SetupIconFile=assets\anylink.ico
UninstallDisplayIcon={app}\AnyLink.exe
Compression=lzma2/fast
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
WizardStyle=modern
CloseApplications=force
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "..\dist\AnyLink\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\AnyLink Universal Downloader"; Filename: "{app}\AnyLink.exe"; IconFilename: "{app}\AnyLink.exe"
Name: "{autodesktop}\AnyLink Universal Downloader"; Filename: "{app}\AnyLink.exe"; IconFilename: "{app}\AnyLink.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\AnyLink.exe"; Description: "{cm:LaunchProgram,AnyLink Universal Downloader}"; Flags: nowait postinstall skipifsilent

[Code]
function IsWebView2Installed(): Boolean;
var
  Ver: string;
begin
  Result :=
    (RegQueryStringValue(HKLM, 'SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Ver) and (Ver <> '') and (Ver <> '0.0.0.0')) or
    (RegQueryStringValue(HKLM, 'SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Ver) and (Ver <> '') and (Ver <> '0.0.0.0')) or
    (RegQueryStringValue(HKCU, 'Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}', 'pv', Ver) and (Ver <> '') and (Ver <> '0.0.0.0'));
end;

procedure InstallWebView2IfNeeded();
var
  TempSetup: string;
  ResultCode: Integer;
  DownloadOk: Boolean;
begin
  if IsWebView2Installed() then
    Exit;

  TempSetup := ExpandConstant('{tmp}\MicrosoftEdgeWebView2Setup.exe');
  DownloadOk := False;
  try
    DownloadTemporaryFile(
      'https://go.microsoft.com/fwlink/p/?LinkId=2124703',
      'MicrosoftEdgeWebView2Setup.exe',
      '',
      nil
    );
    DownloadOk := FileExists(TempSetup);
  except
    DownloadOk := False;
  end;

  if DownloadOk then
  begin
    Exec(TempSetup, '/silent /install', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  end
  else
  begin
    MsgBox(
      'Microsoft Edge WebView2 Runtime could not be downloaded automatically.' + #13#10 +
      'AnyLink requires WebView2 on Windows. If the app window fails to open, install WebView2 from Microsoft Edge.',
      mbInformation,
      MB_OK
    );
  end;
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssPostInstall then
    InstallWebView2IfNeeded();
end;
