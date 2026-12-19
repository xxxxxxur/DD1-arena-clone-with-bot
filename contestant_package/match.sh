#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CP="$ROOT/out:$ROOT/lib/circus-arena.jar"

MODE="${1:-help}"
shift || true

resolve_duel_spec() {
  local spec="$1"
  if [[ "$spec" =~ ^([^@]+)@(.+)$ ]]; then
    local team="${BASH_REMATCH[1]}"
    local bot="${BASH_REMATCH[2],,}"
    case "$bot" in
      weak)   echo "${team}@search" ;;
      mid)    echo "${team}@adaptive_stochastic" ;;
      strong) echo "${team}@Astra_bot" ;;
      random) echo "${team}@random" ;;
      *)      echo "$spec" ;;
    esac
  else
    echo "$spec"
  fi
}

case "$MODE" in
  list)
    echo "=== 官方陪练 Bot（非冠军赛战斗 AI，无 BP、无预设阵容，0.25s 预算）==="
    echo "  搭配自建 team/*.json 使用: ./match.sh duel team_a@MyChampionshipBot team_b@<陪练>"
    echo "  @random                          - 随机陪练（RandomBot，随机出招）"
    echo "  @weak   (或 @search)             - 弱档陪练（CircusSearchBot，经典 Alpha-Beta 搜索）"
    echo "  @mid    (或 @adaptive_stochastic)- 中档陪练（AdaptiveStochasticBot，自适应随机博弈搜索）"
    echo "  @strong (或 @Astra_bot)          - 强档陪练（AstraBot，同场景采样与多回合推演）"
    echo ""
    echo "=== 冠军赛 BO3 冒烟 / 自博弈（无官方 BP 陪练，需自行探索 BP 与阵容）==="
    echo "  champ_random (别名: random)      - 纯随机 BP/配装/出招（用于 check 验证合法性）"
    echo "  自博弈 / 多版本互打              - ./match.sh champ MyChampionshipBot MyChampionshipBot"
    ;;
  check)
    "$ROOT/build.sh"
    BOT="${1:-MyChampionshipBot}"
    shift || true
    echo "[1/1] 冠军赛接口与超时检查: $BOT vs champ_random (1 BO3, 0.25s 硬超时)..."
    java -Dcircus.root="$ROOT" -cp "$CP" com.circus.Main --tournament --championship --bots "$BOT,champ_random" --matches 1 --workers 1 --replays 1 "$@"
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
    S1="$(resolve_duel_spec "${1:?Missing teamA}")"
    S2="$(resolve_duel_spec "${2:?Missing teamB}")"
    shift 2
    java -Dcircus.root="$ROOT" -cp "$CP" com.circus.Main --tournament --bots "$S1,$S2" --budget 0.25 "$@"
    ;;
  *)
    echo "用法:"
    echo "  ./match.sh list"
    echo "  ./match.sh check [BotClass]"
    echo "  ./match.sh champ <BotA> <BotB> [参数]"
    echo "  ./match.sh duel <teamA[@botA]> <teamB[@botB]> [参数]"
    ;;
esac
