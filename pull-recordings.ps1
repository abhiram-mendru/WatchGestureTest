# Copies the watch app's recordings (CSV + JSON) into .\recordings on this laptop.
# Usage (from the project folder):   .\pull-recordings.ps1
# Options:  -Serial <adb serial>   pick a device explicitly (see `adb devices`)
#           -Dest <folder>         where to save (default .\recordings)
#           -Clear                 delete the recordings on the watch after copying
param(
    [string]$Serial = "",
    [string]$Dest = ".\recordings",
    [switch]$Clear
)

$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) { $adb = "adb" }
$remote = "/sdcard/Android/data/com.abroom.gesturetest/files/recordings"

if (-not $Serial) {
    # Find the connected device that reports itself as a watch.
    $serials = & $adb devices | Select-Object -Skip 1 | Where-Object { $_ -match "\tdevice$" } | ForEach-Object { ($_ -split "\t")[0] }
    foreach ($s in $serials) {
        $chars = (& $adb -s $s shell getprop ro.build.characteristics) -join ""
        if ($chars -match "watch") { $Serial = $s; break }
    }
    if (-not $Serial) { Write-Error "No connected watch found. Run 'adb devices' and pass -Serial."; exit 1 }
}

Write-Host "Pulling from $Serial ..."
New-Item -ItemType Directory -Force -Path $Dest | Out-Null
& $adb -s $Serial pull "$remote/." $Dest
if ($LASTEXITCODE -ne 0) { Write-Error "adb pull failed (no recordings yet?)"; exit 1 }

if ($Clear) {
    & $adb -s $Serial shell "rm -f $remote/*"
    Write-Host "Cleared recordings on the watch."
}
Get-ChildItem $Dest | Sort-Object LastWriteTime | Select-Object Name, Length, LastWriteTime | Format-Table -AutoSize
