param(
    [Parameter(Position = 0)]
    [string]$Mode = "help",
    [Parameter(Position = 1)]
    [string]$Arg1 = "MyChampionshipBot",
    [Parameter(Position = 2)]
    [string]$Arg2 = "champ_random",
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$OutDir = Join-Path $Root "out"
$LibJar = Join-Path $Root "lib\circus-arena.jar"
$Cp = "$OutDir;$LibJar"

function Ensure-Built {
    & (Join-Path $Root "build.ps1")
}

function Resolve-DuelSpec([string]$spec) {
    if ($spec -match '^([^@]+)@(.+)$') {
        $team = $Matches[1]
        $bot = $Matches[2].Trim()
        switch ($bot.ToLowerInvariant()) {
            "weak"   { return "$team@search" }
            "mid"    { return "$team@adaptive_stochastic" }
            "strong" { return "$team@Astra_bot" }
            "random" { return "$team@random" }
            default  { return $spec }
        }
    }
    return $spec
}

switch ($Mode.ToLowerInvariant()) {
    "list" {
        Write-Host "=== 官方陪练 Bot（非冠军赛战斗 AI，无 BP、无预设阵容，0.25s 预算）==="
        Write-Host "  搭配自建 team/*.json 使用: .\match.bat duel team_a@MyChampionshipBot team_b@<陪练>"
        Write-Host "  @random                          - 随机陪练（RandomBot，随机出招）"
        Write-Host "  @weak   (或 @search)             - 弱档陪练（CircusSearchBot，经典 Alpha-Beta 搜索）"
        Write-Host "  @mid    (或 @adaptive_stochastic)- 中档陪练（AdaptiveStochasticBot，自适应随机博弈搜索）"
        Write-Host "  @strong (或 @Astra_bot)          - 强档陪练（AstraBot，同场景采样与多回合推演）"
        Write-Host ""
        Write-Host "=== 冠军赛 BO3 冒烟 / 自博弈（无官方 BP 陪练，需自行探索 BP 与阵容）==="
        Write-Host "  champ_random (别名: random)      - 纯随机 BP/配装/出招（用于 check 验证合法性）"
        Write-Host "  自博弈 / 多版本互打              - .\match.bat champ MyChampionshipBot MyChampionshipBot"
    }
    "check" {
        Ensure-Built
        $bot = $Arg1
        Write-Host "`n[1/1] 冠军赛接口与超时检查: $bot vs champ_random (1 BO3, 0.25s 硬超时)..."
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --championship --bots "$bot,champ_random" --matches 1 --workers 1 --replays 1 @ExtraArgs
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        Write-Host "`n[OK] 检查完成。请确认以上输出中 TO (超时次数) 为 0。"
    }
    "champ" {
        Ensure-Built
        $bots = "$Arg1,$Arg2"
        Write-Host "=== 冠军赛 BO3 对战 (0.25s 硬超时): $bots ==="
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --championship --bots $bots @ExtraArgs
        exit $LASTEXITCODE
    }
    "duel" {
        Ensure-Built
        $s1 = Resolve-DuelSpec $Arg1
        $s2 = Resolve-DuelSpec $Arg2
        $bots = "$s1,$s2"
        Write-Host "=== 自建双阵容 / 陪练对打 (0.25s 预算): $bots ==="
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --bots $bots --budget 0.25 @ExtraArgs
        exit $LASTEXITCODE
    }
    default {
        Write-Host "用法:"
        Write-Host "  .\match.bat list"
        Write-Host "  .\match.bat check [BotClass]                           (默认 MyChampionshipBot vs champ_random)"
        Write-Host "  .\match.bat champ <BotA> <BotB> [参数]                 (BO3 自博弈 / 多版本对打)"
        Write-Host "  .\match.bat duel <teamA[@botA]> <teamB[@botB]> [参数]  (自建 team/*.json 对打或打 3 档陪练, 0.25s)"
        Write-Host ""
        Write-Host "常用参数: --matches 10 --workers 4 --replays 2 --seed 42"
        Write-Host "示例:"
        Write-Host "  .\match.bat check MyChampionshipBot"
        Write-Host "  .\match.bat champ MyChampionshipBot MyChampionshipBot --matches 5 --workers 4"
        Write-Host "  .\match.bat duel team_a team_b --matches 20 --workers 4"
        Write-Host "  .\match.bat duel team_a@MyChampionshipBot team_b@strong --matches 20 --workers 4"
    }
}
