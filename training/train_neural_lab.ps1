<#
.SYNOPSIS
    Pure-Java CPU Neural Training & Multi-Teacher Comparison Lab for Butcher's Circus.
    Zero GPU / Zero Python dependency. Strict 0.25s real-time CPU combat benchmark.

.EXAMPLE
    .\training\train_neural_lab.ps1 -GamesPerTeacher 200 -ValidGames 60 -EvalGames 24
#>
param(
    [string]$RunDir = ".cache/neural_lab",
    [int]$GamesPerTeacher = 240,
    [int]$ValidGames = 64,
    [int]$TeacherSteps = 1200,
    [int]$CollectWorkers = 24,
    [int]$TrainWorkers = 8,
    [int]$BenchWorkers = 8,
    [int]$EvalGames = 24,
    [int]$Epochs = 28,
    [int]$H1 = 32,
    [int]$H2 = 32,
    [double]$CombatBudgetSec = 0.25,
    [string[]]$Teachers = @("astra", "adaptive", "mixed_s")
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Push-Location $Root
try {
    & ./build.ps1
    if ($LASTEXITCODE -ne 0) { throw "Build failed" }

    $OutDir = (New-Item -Force -ItemType Directory $RunDir).FullName
    $CP = "java/out"

    Write-Host "`n=== Step 1: CPU Correctness & Microbenchmark ===" -ForegroundColor Cyan
    & java -Xmx4g -cp $CP com.circus.bot.neural.TeacherArenaBenchmark --microbench
    if ($LASTEXITCODE -ne 0) { throw "Microbenchmark failed" }

    Write-Host "`n=== Step 2: Shared Held-Out Validation Set ($ValidGames games, mixed_s) ===" -ForegroundColor Cyan
    $ValidDir = Join-Path $OutDir "valid_mixed_s"
    & java -Xmx8g -cp $CP com.circus.bot.neural.NeuralDataCollector `
        --out $ValidDir --teacher mixed_s --split valid --games $ValidGames `
        --workers $CollectWorkers --steps $TeacherSteps --stride 3
    if ($LASTEXITCODE -ne 0) { throw "Validation collection failed" }

    $Models = @{}
    foreach ($t in $Teachers) {
        Write-Host "`n=== Step 3[$t]: Collecting $GamesPerTeacher teacher games ($t, $TeacherSteps steps/move) ===" -ForegroundColor Cyan
        $TrainDir = Join-Path $OutDir "train_$t"
        & java -Xmx8g -cp $CP com.circus.bot.neural.NeuralDataCollector `
            --out $TrainDir --teacher $t --split train --games $GamesPerTeacher `
            --workers $CollectWorkers --steps $TeacherSteps --stride 3
        if ($LASTEXITCODE -ne 0) { throw "Data collection failed for teacher $t" }

        Write-Host "`n=== Step 4[$t]: Training RichDeepSetsNet (CPU pure-Java, H1=$H1, H2=$H2) ===" -ForegroundColor Cyan
        $ModelPath = Join-Path $OutDir "model_$t.bin"
        & java -Xmx6g -cp $CP com.circus.bot.neural.NeuralLabTrainer `
            --train $TrainDir --valid $ValidDir --output $ModelPath `
            --h1 $H1 --h2 $H2 --epochs $Epochs --workers $TrainWorkers `
            --teacher-blend 0.35 --td-lambda 0.85
        if ($LASTEXITCODE -ne 0) { throw "Training failed for teacher $t" }
        $Models[$t] = $ModelPath
    }

    Write-Host "`n=== Step 5: Paired 0.25s Real-Time CPU Combat Benchmarks ===" -ForegroundColor Cyan
    foreach ($t in $Teachers) {
        $m = $Models[$t]
        & java -Xmx6g "-Dcircus.budget.mode=time" -cp $CP com.circus.bot.neural.TeacherArenaBenchmark `
            --label "Neural($t)[rollout] vs Adaptive(S)" `
            --botA neural_rich --modelA $m --modeA rollout `
            --botB adaptive_stochastic `
            --games $EvalGames --workers $BenchWorkers --budget $CombatBudgetSec --steps 0
        & java -Xmx6g "-Dcircus.budget.mode=time" -cp $CP com.circus.bot.neural.TeacherArenaBenchmark `
            --label "Neural($t)[rollout] vs Astra(S)" `
            --botA neural_rich --modelA $m --modeA rollout `
            --botB Astra_bot `
            --games $EvalGames --workers $BenchWorkers --budget $CombatBudgetSec --steps 0
    }
} finally {
    Pop-Location
}
