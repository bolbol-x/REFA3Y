; REFA3Y Windows installer (NSIS). Build on any OS with makensis:
;   makensis -DVERSION=1.2.0 -DSTAGE=/abs/path/to/stage/windows packaging/windows/REFA3Y.nsi
;   (STAGE must be an absolute path: NSIS resolves File paths relative to this script folder)
; STAGE must contain bin\CloudStreamPC.bat and lib\ (the output of gradlew installDist).
Unicode true
!ifndef VERSION
  !define VERSION "1.2.0"
!endif
!ifndef STAGE
  !define STAGE "stage/windows"
!endif
!define APPNAME "REFA3Y"
!define PUBLISHER "REFA3Y"
!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\REFA3Y"

Name "${APPNAME} ${VERSION}"
OutFile "REFA3Y-setup-${VERSION}.exe"
InstallDir "$PROGRAMFILES64\REFA3Y"
InstallDirRegKey HKLM "${UNINST_KEY}" "InstallLocation"
RequestExecutionLevel admin
SetCompressor /SOLID lzma
ShowInstDetails show

!include "MUI2.nsh"
!define MUI_ABORTWARNING
!define MUI_ICON "${NSISDIR}\Contrib\Graphics\Icons\modern-install.ico"
!define MUI_UNICON "${NSISDIR}\Contrib\Graphics\Icons\modern-uninstall.ico"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\bin\CloudStreamPC.bat"
!define MUI_FINISHPAGE_RUN_TEXT "Start REFA3Y now"
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

Section "REFA3Y (required)" SEC_MAIN
  SetOutPath "$INSTDIR"
  File /r "${STAGE}\*.*"

  ; Java 17+ is needed to run the server. Check it and offer the download if it is missing.
  nsExec::ExecToStack 'cmd /c java -version'
  Pop $0
  ${If} $0 != 0
    MessageBox MB_YESNO|MB_ICONEXCLAMATION "REFA3Y needs Java 17 or newer, and it was not found.$\r$\n$\r$\nOpen the Java download page now? (Install Temurin 17, then run REFA3Y again.)" IDNO +2
    ExecShell "open" "https://adoptium.net/temurin/releases/?version=17"
  ${EndIf}

  CreateDirectory "$SMPROGRAMS\REFA3Y"
  CreateShortcut "$SMPROGRAMS\REFA3Y\REFA3Y.lnk" "$INSTDIR\bin\CloudStreamPC.bat" "" "$INSTDIR\bin\CloudStreamPC.bat" 0
  CreateShortcut "$SMPROGRAMS\REFA3Y\Uninstall REFA3Y.lnk" "$INSTDIR\uninstall.exe"
  CreateShortcut "$DESKTOP\REFA3Y.lnk" "$INSTDIR\bin\CloudStreamPC.bat"

  WriteUninstaller "$INSTDIR\uninstall.exe"
  WriteRegStr HKLM "${UNINST_KEY}" "DisplayName" "${APPNAME} ${VERSION}"
  WriteRegStr HKLM "${UNINST_KEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKLM "${UNINST_KEY}" "Publisher" "${PUBLISHER}"
  WriteRegStr HKLM "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKLM "${UNINST_KEY}" "UninstallString" "$\"$INSTDIR\uninstall.exe$\""
  WriteRegDWORD HKLM "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKLM "${UNINST_KEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  Delete "$DESKTOP\REFA3Y.lnk"
  RMDir /r "$SMPROGRAMS\REFA3Y"
  RMDir /r "$INSTDIR"
  DeleteRegKey HKLM "${UNINST_KEY}"
SectionEnd
