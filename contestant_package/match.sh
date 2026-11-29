#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CP="$ROOT/out:$ROOT/lib/circus-arena.jar"

MODE="${1:-help}"
shift || true

case "$MODE" in
  list)
    echo "=== 官方陪练 Bot 列表 (Championship Sparring Bots, 0.6s) ==="
    echo "  champ_random    (别名: random) - 随机陪练（随机 BP / 随机配装 / 随机出招）"
    echo "  champ_b_counter (别名: weak)   - [B+ 弱档] 挑战者·锐锋（经典树搜索 + 体系反制 BP）"
    echo "  champ_b_denial                 - [B+ 弱档] 挑战者·壁垒（经典树搜索 + 稳健封锁 BP）"
    echo "  champ_a_counter (别名: mid)    - [A  中档] 大师·神经裂阵（DeepSets 神经搜索 + 体系反制 BP）"
    echo "  champ_a_denial                 - [A  中档] 大师·神经铁幕（DeepSets 神经搜索 + 稳健封锁 BP）"
    echo "  champ_s_counter (别名: strong) - [S  强档] 宗师·反制裂阵（随机博弈搜索 + 体系反制 BP）"
    echo "  champ_s_denial                 - [S  强档] 宗师·铁幕封锁（随机博弈搜索 + 稳健封锁 BP）"
    ;;
  check)
    "$ROOT/build.sh"
    BOT="${1:-MyChampionshipBot}"
    shift || true
    echo "[1/2] 冒烟检查: $BOT vs champ_random (1 BO3)..."
    java -Dcircus.root="$ROOT" -cp "$CP" com.circus.Main --tournament --championship --bots "$BOT,champ_random" --matches 1 --workers 1 --replays 1 "$@"
    echo "[2/2] 计时与规则检查: $BOT vs weak (champ_b_counter, 1 BO3)..."
    java -Dcircus.root="$ROOT" -cp "$CP" com.circus.Main --tournament --championship --bots "$BOT,champ_b_counter" --matches 1 --workers 1 --replays 1 "$@"
    echo "[OK] 检查完成。请确认以上输出中 TO (超时次数) 为 0。"
    ;;
  champ)
    "$ROOT/build.sh"
    BOT_A="${1:?Missing BotA}"
    BOT_B="${2:?Missing BotB}"
    shift 2
    java -Dcircus.root="$ROOT" -cp "$CP" com.circus.Main --tournament --championship --bots "$BOT_A,$BOT_B" "$@"
    ;;
  duel)
    "$ROOT/build.sh"
    TEAM_A="${1:?Missing teamA}"
    TEAM_B="${2:?Missing teamB}"
    shift 2
    java -Dcircus.root="$ROOT" -cp "$CP" com.circus.Main --tournament --bots "$TEAM_A,$TEAM_B" --budget 0.6 "$@"
    ;;
  *)
    echo "用法:"
    echo "  ./match.sh list"
    echo "  ./match.sh check [BotClass]"
    echo "  ./match.sh champ <BotA> <BotB> [参数]"
    echo "  ./match.sh duel <teamA> <teamB> [参数]"
    ;;
esac
