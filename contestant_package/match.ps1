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

switch ($Mode.ToLowerInvariant()) {
    "list" {
        Write-Host "=== 官方陪练 Bot 列表 (Championship Sparring Bots, 0.6s) ==="
        Write-Host "  champ_random    (别名: random) - 随机陪练（随机 BP / 随机配装 / 随机出招）"
        Write-Host "  champ_b_counter (别名: weak)   - [B+ 弱档] 挑战者·锐锋（经典树搜索 + 体系反制 BP）"
        Write-Host "  champ_b_denial                 - [B+ 弱档] 挑战者·壁垒（经典树搜索 + 稳健封锁 BP）"
        Write-Host "  champ_a_counter (别名: mid)    - [A  中档] 大师·神经裂阵（DeepSets 神经搜索 + 体系反制 BP）"
        Write-Host "  champ_a_denial                 - [A  中档] 大师·神经铁幕（DeepSets 神经搜索 + 稳健封锁 BP）"
        Write-Host "  champ_s_counter (别名: strong) - [S  强档] 宗师·反制裂阵（随机博弈搜索 + 体系反制 BP）"
        Write-Host "  champ_s_denial                 - [S  强档] 宗师·铁幕封锁（随机博弈搜索 + 稳健封锁 BP）"
    }
    "check" {
        Ensure-Built
        $bot = $Arg1
        Write-Host "`n[1/2] 冒烟检查: $bot vs champ_random (1 BO3)..."
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --championship --bots "$bot,champ_random" --matches 1 --workers 1 --replays 1 @ExtraArgs
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

        Write-Host "`n[2/2] 计时与规则检查: $bot vs weak (champ_b_counter, 1 BO3)..."
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --championship --bots "$bot,champ_b_counter" --matches 1 --workers 1 --replays 1 @ExtraArgs
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        Write-Host "`n[OK] 检查完成。请确认以上输出中 TO (超时次数) 为 0。"
    }
    "champ" {
        Ensure-Built
        $bots = "$Arg1,$Arg2"
        Write-Host "=== 冠军赛 BO3 对战 (0.6s 硬超时): $bots ==="
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --championship --bots $bots @ExtraArgs
        exit $LASTEXITCODE
    }
    "duel" {
        Ensure-Built
        $bots = "$Arg1,$Arg2"
        Write-Host "=== 自建双阵容对打 (0.6s 预算): $bots ==="
        java "-Dcircus.root=$Root" -cp $Cp com.circus.Main --tournament --bots $bots --budget 0.6 @ExtraArgs
        exit $LASTEXITCODE
    }
    default {
        Write-Host "用法:"
        Write-Host "  .\match.bat list"
        Write-Host "  .\match.bat check [BotClass]                 (默认 MyChampionshipBot)"
        Write-Host "  .\match.bat champ <BotA> <BotB> [参数]       (BO3 BP + 配装 + 0.6s 战斗)"
        Write-Host "  .\match.bat duel <teamA> <teamB> [参数]      (自建 team/*.json 双阵容对打, 0.6s)"
        Write-Host ""
        Write-Host "常用参数: --matches 10 --workers 4 --replays 2 --seed 42"
        Write-Host "示例:"
        Write-Host "  .\match.bat check MyChampionshipBot"
        Write-Host "  .\match.bat champ MyChampionshipBot mid --matches 10 --workers 4"
        Write-Host "  .\match.bat duel team_a team_b --matches 20 --workers 4"
    }
}
