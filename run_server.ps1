param(
    [string]$BindHost = "127.0.0.1",
    [int]$Port = 8765,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs
)
$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$OutDir = Join-Path $Root "java\out"

$MainClass = Join-Path $OutDir "com\circus\Main.class"
$NeedBuild = -not (Test-Path $MainClass)
if (-not $NeedBuild) {
    $MainTime = (Get-Item $MainClass).LastWriteTimeUtc
    foreach ($SrcDir in @("java\src", "bot", "championship_bot")) {
        $FullSrc = Join-Path $Root $SrcDir
        if (Test-Path $FullSrc) {
            $Newer = Get-ChildItem -Path $FullSrc -Filter "*.java" -Recurse -File | Where-Object { $_.LastWriteTimeUtc -gt $MainTime } | Select-Object -First 1
            if ($Newer) {
                $NeedBuild = $true
                break
            }
        }
    }
}
if ($NeedBuild) {
    & (Join-Path $Root "build.ps1")
}

java --enable-native-access=ALL-UNNAMED -cp $OutDir com.circus.Main --host $BindHost --port $Port @ExtraArgs
