$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$OutDir = Join-Path $Root "out"
$LibJar = Join-Path $Root "lib\circus-arena.jar"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$SrcFiles = @(Get-ChildItem -Path $Root -Filter "*.java" | ForEach-Object { $_.FullName })
$SrcDir = Join-Path $Root "src"
if (Test-Path $SrcDir) {
    $SrcFiles += @(Get-ChildItem -Path $SrcDir -Recurse -Filter "*.java" | ForEach-Object { $_.FullName })
}

if ($SrcFiles.Count -eq 0) {
    throw "No .java files found to compile."
}

Write-Host "Compiling $($SrcFiles.Count) Java file(s) against lib/circus-arena.jar..."
javac --release 26 -encoding UTF-8 -cp $LibJar -d $OutDir $SrcFiles
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "Build succeeded -> $OutDir"
