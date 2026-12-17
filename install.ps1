# Galaxy DeX per-user installer. Compatible with Windows PowerShell 5.1.
#   irm https://raw.githubusercontent.com/sans-script/dex-script/main/install.ps1 | iex
# Runs inside a script block so preferences don't leak into the caller's session (iex),
# and reports failure with throw instead of exit (exit would close the user's window).
& {
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version 2.0
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
try {
    $repo = if ($env:DEX_REPO) { $env:DEX_REPO } else { 'sans-script/dex-script' }
    $version = if ($env:DEX_SCRCPY_VERSION) { $env:DEX_SCRCPY_VERSION } else { '5.0.1' }
    $root = if ($env:DEX_HOME) { $env:DEX_HOME } else { Join-Path $env:LOCALAPPDATA 'dex' }
    $bin = Join-Path $root 'bin'
    $scrcpy = Join-Path $root 'scrcpy'
    $raw = "https://raw.githubusercontent.com/$repo/main"
    New-Item -ItemType Directory -Force -Path $bin | Out-Null
    $versionFile = Join-Path $scrcpy 'VERSION'
    if (!(Test-Path $versionFile) -or (Get-Content $versionFile -Raw).Trim() -ne $version) {
        $arch = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
        switch ($arch) {
            'ARM64' { $platform = 'winarm64' }
            'AMD64' { $platform = 'win64' }
            default { throw "Unsupported Windows architecture: $arch. Use x64 or ARM64 Windows." }
        }
        $asset = "scrcpy-$platform-v$version.zip"
        $release = "https://github.com/Genymobile/scrcpy/releases/download/v$version"
        $temp = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
        New-Item -ItemType Directory -Path $temp | Out-Null
        try {
            $zip = Join-Path $temp $asset
            Invoke-WebRequest -UseBasicParsing "$release/$asset" -OutFile $zip
            # Saved to a file: GitHub serves it as octet-stream, so .Content would be a byte[].
            $sumsFile = Join-Path $temp 'SHA256SUMS.txt'
            Invoke-WebRequest -UseBasicParsing "$release/SHA256SUMS.txt" -OutFile $sumsFile
            $sums = Get-Content -LiteralPath $sumsFile -Raw
            $expected = $null
            foreach ($line in ($sums -split "`n")) {
                if ($line.Trim() -match '^([a-fA-F0-9]{64})\s+\*?(.+)$' -and $Matches[2] -eq $asset) { $expected = $Matches[1] }
            }
            if (!$expected -or (Get-FileHash $zip -Algorithm SHA256).Hash -ne $expected) { throw 'SHA256 verification failed. Installation stopped.' }
            $expanded = Join-Path $temp 'expanded'
            Expand-Archive -LiteralPath $zip -DestinationPath $expanded
            $payload = Join-Path $expanded "scrcpy-$platform-v$version"
            if (!(Test-Path (Join-Path $payload 'scrcpy.exe'))) { throw 'The archive does not contain scrcpy.exe.' }
            # A running adb server locks adb.exe; stop it before replacing the folder.
            $oldAdb = Join-Path $scrcpy 'adb.exe'
            if (Test-Path $oldAdb) { $ErrorActionPreference = 'Continue'; & $oldAdb kill-server 2>&1 | Out-Null; $ErrorActionPreference = 'Stop' }
            if (Test-Path $scrcpy) { Remove-Item -LiteralPath $scrcpy -Recurse -Force }
            Move-Item -LiteralPath $payload -Destination $scrcpy
            Set-Content -LiteralPath $versionFile -Value $version -Encoding ASCII
        } finally { Remove-Item -LiteralPath $temp -Recurse -Force }
    }
    # Optional patched server: missing releases must not prevent installing the CLI.
    $serverTag = if ($env:DEX_SERVER_TAG) { $env:DEX_SERVER_TAG } else { "server-v$version-dex2" }
    $serverBase = "https://github.com/$repo/releases/download/$serverTag"
    $serverDestination = Join-Path $scrcpy 'scrcpy-server-dex'
    $serverMarker = Join-Path $scrcpy 'SERVER_TAG'
    if ((Test-Path -LiteralPath $serverDestination -PathType Leaf) -and (Test-Path -LiteralPath $serverMarker) -and
        ([string](Get-Content -LiteralPath $serverMarker -Raw)).Trim() -eq $serverTag) {
        Write-Host "Patched scrcpy server ($serverTag) already installed"
    } else {
        $serverTemp = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
        try {
            New-Item -ItemType Directory -Path $serverTemp | Out-Null
            $serverFile = Join-Path $serverTemp 'scrcpy-server'
            $serverSum = Join-Path $serverTemp 'scrcpy-server.sha256'
            Invoke-WebRequest -UseBasicParsing "$serverBase/scrcpy-server" -OutFile $serverFile
            Invoke-WebRequest -UseBasicParsing "$serverBase/scrcpy-server.sha256" -OutFile $serverSum
            $serverExpected = (([string](Get-Content -LiteralPath $serverSum -Raw)).Trim() -split '\s+')[0]
            if ($serverExpected -match '^[a-fA-F0-9]{64}$' -and (Get-FileHash -LiteralPath $serverFile -Algorithm SHA256).Hash -eq $serverExpected) {
                Move-Item -LiteralPath $serverFile -Destination $serverDestination -Force
                Set-Content -LiteralPath $serverMarker -Value $serverTag -Encoding ASCII
                Write-Host "Installed the patched scrcpy server ($serverTag): real DeX windows on the resizable virtual display (Android 17+)"
            } else {
                Write-Warning 'Patched scrcpy server: SHA256 mismatch, not installed (dex uses the stock server / overlay display).'
            }
        } catch {
            Write-Warning "Patched scrcpy server ($serverTag) not available yet; dex uses the stock server (overlay display on One UI 8.5+/9)."
        } finally { if (Test-Path -LiteralPath $serverTemp) { Remove-Item -LiteralPath $serverTemp -Recurse -Force } }
    }
    # Optional patched client (x64 only): scrcpy.exe with the client/*.patch fixes (ABNT2 "/ ?" key on
    # the UHID keyboard). Same DLLs as the official release; the original is kept as scrcpy.exe.orig.
    $clientTag = if ($env:DEX_CLIENT_TAG) { $env:DEX_CLIENT_TAG } else { "client-v$version-dex1" }
    $clientMarker = Join-Path $scrcpy 'CLIENT_TAG'
    $arch = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
    if ($arch -ne 'AMD64') {
        Write-Host 'Patched scrcpy client: x64 only, keeping the official one'
    } elseif ((Test-Path -LiteralPath $clientMarker) -and ([string](Get-Content -LiteralPath $clientMarker -Raw)).Trim() -eq $clientTag) {
        Write-Host "Patched scrcpy client ($clientTag) already installed"
    } else {
        $clientTemp = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
        try {
            New-Item -ItemType Directory -Path $clientTemp | Out-Null
            $clientBase = "https://github.com/$repo/releases/download/$clientTag"
            $clientFile = Join-Path $clientTemp 'scrcpy.exe'
            $clientSum = Join-Path $clientTemp 'scrcpy.exe.sha256'
            Invoke-WebRequest -UseBasicParsing "$clientBase/scrcpy.exe" -OutFile $clientFile
            Invoke-WebRequest -UseBasicParsing "$clientBase/scrcpy.exe.sha256" -OutFile $clientSum
            $clientExpected = (([string](Get-Content -LiteralPath $clientSum -Raw)).Trim() -split '\s+')[0]
            if ($clientExpected -match '^[a-fA-F0-9]{64}$' -and (Get-FileHash -LiteralPath $clientFile -Algorithm SHA256).Hash -eq $clientExpected) {
                $exe = Join-Path $scrcpy 'scrcpy.exe'
                if (!(Test-Path -LiteralPath "$exe.orig")) { Copy-Item -LiteralPath $exe -Destination "$exe.orig" }
                Move-Item -LiteralPath $clientFile -Destination $exe -Force
                Set-Content -LiteralPath $clientMarker -Value $clientTag -Encoding ASCII
                Write-Host "Installed the patched scrcpy client ($clientTag): ABNT2 / ? key on the physical keyboard"
            } else {
                Write-Warning 'Patched scrcpy client: SHA256 mismatch, keeping the official one.'
            }
        } catch {
            Write-Warning "Patched scrcpy client ($clientTag) not available yet; keeping the official one."
        } finally { if (Test-Path -LiteralPath $clientTemp) { Remove-Item -LiteralPath $clientTemp -Recurse -Force } }
    }
    # Optional loopback Wireless DeX server (ScrcpyDex by Aureliano021, Apache-2.0), pinned by commit
    # and SHA256: on Samsung it gives a real DeX display where the mouse works like a physical one.
    $wirelessUrl = 'https://raw.githubusercontent.com/Aureliano021/ScrcpyDex/0bee9b24b9c45d3a40b3d7fb29531d57a8945469/server/scrcpydex-server.jar'
    $wirelessSha = 'C57D704AB4116FC43E0370D746455C6C80170391F17082561D80CC926AB0C15C'
    $wirelessDestination = Join-Path $scrcpy 'scrcpydex-server.jar'
    if ((Test-Path -LiteralPath $wirelessDestination -PathType Leaf) -and (Get-FileHash -LiteralPath $wirelessDestination -Algorithm SHA256).Hash -eq $wirelessSha) {
        Write-Host 'Loopback Wireless DeX server already installed'
    } else {
        $wirelessTemp = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString() + '.jar')
        try {
            Invoke-WebRequest -UseBasicParsing $wirelessUrl -OutFile $wirelessTemp
            if ((Get-FileHash -LiteralPath $wirelessTemp -Algorithm SHA256).Hash -eq $wirelessSha) {
                Move-Item -LiteralPath $wirelessTemp -Destination $wirelessDestination -Force
                Write-Host 'Installed the loopback Wireless DeX server (ScrcpyDex): real DeX display with a working mouse on Samsung'
            } else {
                Write-Warning 'Loopback Wireless DeX server: SHA256 mismatch, not installed (dex uses the virtual display).'
            }
        } catch {
            Write-Warning 'Loopback Wireless DeX server not downloaded; dex uses the virtual display.'
        } finally { if (Test-Path -LiteralPath $wirelessTemp) { Remove-Item -LiteralPath $wirelessTemp -Force } }
    }
    foreach ($name in @('dex.ps1', 'dex.cmd')) {
        $target = Join-Path $bin $name
        if ($env:DEX_SOURCE_DIR) {
            $source = Join-Path $env:DEX_SOURCE_DIR "bin/$name"
            if ([IO.Path]::GetFullPath($source) -ne [IO.Path]::GetFullPath($target)) { Copy-Item -LiteralPath $source -Destination $target -Force }
        } else { Invoke-WebRequest -UseBasicParsing "$raw/bin/$name" -OutFile $target }
    }
    $userPath = [string][Environment]::GetEnvironmentVariable('Path', 'User')
    if (@($userPath -split ';' | Where-Object { $_.TrimEnd('\') -ieq $bin.TrimEnd('\') }).Count -eq 0) {
        [Environment]::SetEnvironmentVariable('Path', (($userPath.TrimEnd(';') + ';' + $bin).TrimStart(';')), 'User')
    }
    if (@($env:PATH -split ';' | Where-Object { $_.TrimEnd('\') -ieq $bin.TrimEnd('\') }).Count -eq 0) { $env:PATH += ";$bin" }
    if ($env:DEX_NO_SHORTCUT -ne '1') {
        $shell = New-Object -ComObject WScript.Shell
        foreach ($folder in @([Environment]::GetFolderPath('Desktop'), (Join-Path ([Environment]::GetFolderPath('StartMenu')) 'Programs'))) {
            $shortcut = $shell.CreateShortcut((Join-Path $folder 'Galaxy DeX.lnk'))
            # Keep the console open when dex fails (e.g. no phone found) so the message can be read.
            $shortcut.TargetPath = Join-Path $env:SystemRoot 'System32\cmd.exe'
            $shortcut.Arguments = '/c ""' + (Join-Path $bin 'dex.cmd') + '" || pause"'
            $shortcut.WorkingDirectory = $root
            $shortcut.IconLocation = (Join-Path $scrcpy 'scrcpy.exe') + ',0'
            $shortcut.Save()
        }
    }
    Write-Host "Galaxy DeX installed (scrcpy $version). Start with: dex"
    Write-Host '1. Settings > About phone > Software information > tap Build number 7 times.'
    Write-Host '2. Developer options > USB debugging ON (cable) and/or Wireless debugging ON (Wi-Fi).'
    Write-Host '3. Plug USB and accept "Allow USB debugging", or run: dex pair'
    Write-Host '4. Run: dex keyboard > choose your layout, e.g. Portuguese (Brazil) (once).'
    Write-Host '5. Run: dex. Resize freely; F11 = fullscreen.'
} catch { throw "Galaxy DeX install failed: $($_.Exception.Message)" }
}
