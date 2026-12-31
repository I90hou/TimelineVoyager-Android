#!/usr/bin/env bash
# TimelineVoyager GPS Debug 持续日志收集脚本
# 安全约束：每条 adb 设备命令都显式使用 -s "$SERIAL"，且先校验 ro.serialno == "$HW_SERIAL"。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PKG="${PKG:-com.timelinevoyager.app.gpsdev}"
# 目标手机的硬件序列号必须由调用方通过 TV_DEVICE_SERIAL 显式提供，不写入仓库。
HW_SERIAL="${TV_DEVICE_SERIAL:-}"
OUT_ROOT="${TV_DEBUG_LOG_DIR:-$HOME/Documents/TimelineVoyager-backups/gps-debug-logs}"
LATEST_FILE="$OUT_ROOT/latest-run"
SERIAL=""

usage() {
  cat <<EOF
用法: $0 <command> [参数]

命令:
  status              查看目标设备、包版本、设备端持久日志文件
  run                 前台持续收集：实时 logcat（TVLog）+ 每 10 秒同步设备端持久日志
  start               后台启动持续收集，日志写入 $OUT_ROOT/run-时间戳/
  stop                停止最近一次后台持续收集
  pull [目录]         从手机拉取 AppLog 持久日志、prefs 和尽力而为的数据库快照

说明:
  - 出门拔线后设备端仍会写入 files/logs/tv-YYYY-MM-DD.log，回来后执行 pull 即可取回。
  - 若电脑仍能通过无线 ADB 连接，start/run 会持续收集。
  - 运行前必须设置目标设备硬件序列号 TV_DEVICE_SERIAL；传输序列号与硬件序列号不同（如无线 mDNS）时再设置 ADB_SERIAL。
  - 脚本只操作 ro.serialno == TV_DEVICE_SERIAL 的设备。
EOF
}

try_serial() {
  local candidate="$1"
  [ -n "$candidate" ] || return 1
  local actual
  actual="$("$ADB" -s "$candidate" shell getprop ro.serialno 2>/dev/null | tr -d '\r\n' || true)"
  if [ "$actual" = "$HW_SERIAL" ]; then
    SERIAL="$candidate"
    return 0
  fi
  return 1
}

resolve_serial() {
  if [ -z "$HW_SERIAL" ]; then
    echo "错误：请先设置 TV_DEVICE_SERIAL 为目标设备硬件序列号（ro.serialno）。" >&2
    echo "示例：TV_DEVICE_SERIAL='<ro.serialno>' ADB_SERIAL='<adb devices 显示的序列号>' $0 status" >&2
    return 1
  fi
  if [ -n "${ADB_SERIAL:-}" ] && try_serial "$ADB_SERIAL"; then return 0; fi
  if try_serial "$HW_SERIAL"; then return 0; fi
  echo "错误：未找到可用的目标设备（硬件序列号必须为 $HW_SERIAL）。" >&2
  echo "请确认 USB 或无线 ADB 已连接；如无线传输序列号不同，设置 ADB_SERIAL='<adb devices 显示的序列号>' 后重试。" >&2
  return 1
}

adbs() {
  "$ADB" -s "$SERIAL" "$@"
}

pkg_version() {
  adbs shell dumpsys package "$PKG" 2>/dev/null | tr -d '\r' | grep -E "versionName=|versionCode=" | head -2 || true
}

device_log_listing() {
  adbs shell run-as "$PKG" ls -l files/logs 2>/dev/null | tr -d '\r' || true
}

cmd_status() {
  resolve_serial
  echo "transport_serial=$SERIAL"
  echo "hardware_serial=$(adbs shell getprop ro.serialno | tr -d '\r\n')"
  echo "android=$(adbs shell getprop ro.build.version.release | tr -d '\r\n') sdk=$(adbs shell getprop ro.build.version.sdk | tr -d '\r\n')"
  echo "package=$PKG"
  pkg_version
  echo "--- device logs (files/logs) ---"
  device_log_listing
  if [ -f "$LATEST_FILE" ]; then
    local latest
    latest="$(cat "$LATEST_FILE" 2>/dev/null || true)"
    echo "--- last collector dir ---"
    echo "$latest"
    if [ -n "$latest" ] && [ -f "$latest/collector.pid" ]; then
      local pid
      pid="$(cat "$latest/collector.pid" 2>/dev/null || true)"
      if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
        echo "collector_pid=$pid (running)"
      else
        echo "collector_pid=$pid (not running)"
      fi
    fi
  fi
}

sync_device_logs() {
  local outdir="$1"
  local tmp="$outdir/device-applog.txt.tmp"
  local names f
  names="$(adbs shell run-as "$PKG" ls files/logs 2>/dev/null | tr -d '\r' || true)"
  : > "$tmp"
  for f in $names; do
    case "$f" in
      tv-*.log)
        adbs exec-out run-as "$PKG" cat "files/logs/$f" >> "$tmp" 2>/dev/null || true
        ;;
    esac
  done
  if [ -s "$tmp" ]; then
    mv "$tmp" "$outdir/device-applog.txt"
  else
    rm -f "$tmp"
  fi
}

worker_loop() {
  local outdir="$1"
  resolve_serial
  mkdir -p "$outdir"
  echo "$$" > "$outdir/collector.pid"
  local lpid=""
  cleanup_worker() {
    if [ -n "$lpid" ]; then
      kill "$lpid" 2>/dev/null || true
      kill -9 "$lpid" 2>/dev/null || true
    fi
    rm -f "$outdir/collector.pid" "$outdir/logcat.pid"
  }
  trap 'cleanup_worker; exit 0' TERM INT
  echo "[collector] $(date '+%F %T') started transport=$SERIAL package=$PKG output=$outdir" >> "$outdir/collector.log"
  while [ ! -f "$outdir/STOP" ]; do
    if adbs get-state >/dev/null 2>&1; then
      echo "[collector] $(date '+%F %T') device connected transport=$SERIAL" >> "$outdir/collector.log"
      sync_device_logs "$outdir" || true
      "$ADB" -s "$SERIAL" logcat -v threadtime -s TVLog:V AndroidRuntime:E >> "$outdir/host-logcat.log" 2>> "$outdir/collector.log" &
      lpid=$!
      echo "$lpid" > "$outdir/logcat.pid"
      local tick=0
      while kill -0 "$lpid" 2>/dev/null; do
        if [ -f "$outdir/STOP" ]; then
          kill "$lpid" 2>/dev/null || true
          sleep 0.2
          kill -9 "$lpid" 2>/dev/null || true
          break
        fi
        if [ $((tick % 5)) -eq 0 ]; then
          sync_device_logs "$outdir" || true
        fi
        tick=$((tick + 1))
        sleep 2
      done
      wait "$lpid" 2>/dev/null || true
      rm -f "$outdir/logcat.pid"
      lpid=""
    else
      echo "[collector] $(date '+%F %T') device unavailable; waiting..." >> "$outdir/collector.log"
    fi
    [ -f "$outdir/STOP" ] && break
    sleep 5
  done
  sync_device_logs "$outdir" || true
  echo "[collector] $(date '+%F %T') stopped" >> "$outdir/collector.log"
  rm -f "$outdir/collector.pid" "$outdir/logcat.pid"
}

cmd_run() {
  resolve_serial
  local outdir="$OUT_ROOT/run-$(date '+%Y%m%d-%H%M%S')"
  mkdir -p "$outdir"
  printf '%s\n' "$outdir" > "$LATEST_FILE"
  echo "持续收集目录: $outdir"
  echo "transport=$SERIAL package=$PKG；Ctrl-C 结束"
  worker_loop "$outdir"
}

cmd_start() {
  resolve_serial
  local outdir="$OUT_ROOT/run-$(date '+%Y%m%d-%H%M%S')"
  mkdir -p "$outdir"
  printf '%s\n' "$outdir" > "$LATEST_FILE"
  ADB_SERIAL="$SERIAL" TV_DEBUG_LOG_DIR="$OUT_ROOT" nohup "$0" __worker "$outdir" >/dev/null 2>&1 &
  local pid=$!
  echo "后台持续收集已启动 pid=$pid"
  echo "输出目录: $outdir"
  echo "停止: $0 stop"
}

cmd_stop() {
  local outdir=""
  if [ -f "$LATEST_FILE" ]; then outdir="$(cat "$LATEST_FILE" 2>/dev/null || true)"; fi
  if [ -z "$outdir" ] || [ ! -d "$outdir" ]; then
    echo "没有找到正在运行的收集目录（$LATEST_FILE）。" >&2
    return 1
  fi
  touch "$outdir/STOP"
  if [ -f "$outdir/logcat.pid" ]; then
    local lp i
    lp="$(cat "$outdir/logcat.pid" 2>/dev/null || true)"
    if [ -n "$lp" ]; then
      kill "$lp" 2>/dev/null || true
      i=0
      while kill -0 "$lp" 2>/dev/null && [ "$i" -lt 10 ]; do
        sleep 0.1
        i=$((i + 1))
      done
      kill -9 "$lp" 2>/dev/null || true
    fi
  fi
  if [ -f "$outdir/collector.pid" ]; then
    local cp i
    cp="$(cat "$outdir/collector.pid" 2>/dev/null || true)"
    if [ -n "$cp" ]; then
      kill "$cp" 2>/dev/null || true
      i=0
      while kill -0 "$cp" 2>/dev/null && [ "$i" -lt 15 ]; do
        sleep 0.2
        i=$((i + 1))
      done
      kill -9 "$cp" 2>/dev/null || true
    fi
  fi
  rm -f "$outdir/collector.pid" "$outdir/logcat.pid"
  echo "已请求停止: $outdir"
}

cmd_pull() {
  resolve_serial
  local target="${1:-$OUT_ROOT/pull-$(date '+%Y%m%d-%H%M%S')}"
  mkdir -p "$target"
  {
    echo "pulled_at=$(date '+%F %T %z')"
    echo "transport_serial=$SERIAL"
    echo "hardware_serial=$(adbs shell getprop ro.serialno | tr -d '\r\n')"
    echo "android=$(adbs shell getprop ro.build.version.release | tr -d '\r\n') sdk=$(adbs shell getprop ro.build.version.sdk | tr -d '\r\n')"
    echo "package=$PKG"
    pkg_version
  } > "$target/device-info.txt"

  local files
  files="$(adbs shell run-as "$PKG" ls files/logs 2>/dev/null | tr -d '\r' || true)"
  local count=0
  for f in $files; do
    case "$f" in
      tv-*.log)
        if adbs exec-out run-as "$PKG" cat "files/logs/$f" > "$target/$f" 2>/dev/null; then
          count=$((count + 1))
        fi
        ;;
    esac
  done
  if [ "$count" -gt 0 ]; then
    cat "$target"/tv-*.log > "$target/applog-combined.log"
  fi

  local pref
  for pref in gps_tracker_state.xml tv_native_prefs.xml MapboxSharedPreferences.xml; do
    if adbs shell run-as "$PKG" test -f "shared_prefs/$pref" >/dev/null 2>&1; then
      adbs exec-out run-as "$PKG" cat "shared_prefs/$pref" > "$target/$pref" 2>/dev/null || true
    fi
  done

  # 尽力而为的数据库快照；服务运行时可能仍在变化，仅用于分析辅助。
  mkdir -p "$target/db"
  local dbname
  for dbname in tv_native.db tv_native.db-wal tv_native.db-shm; do
    if adbs shell run-as "$PKG" test -f "databases/$dbname" >/dev/null 2>&1; then
      adbs exec-out run-as "$PKG" cat "databases/$dbname" > "$target/db/$dbname" 2>/dev/null || true
    fi
  done

  echo "已拉取 $count 个设备日志文件"
  echo "目录: $target"
  if [ -f "$target/applog-combined.log" ]; then
    echo "合并日志: $target/applog-combined.log"
    wc -l "$target/applog-combined.log"
  fi
}

if [ "$#" -lt 1 ]; then
  usage
  exit 1
fi

case "$1" in
  status) cmd_status ;;
  run) cmd_run ;;
  start) cmd_start ;;
  stop) cmd_stop ;;
  pull) shift; cmd_pull "${1:-}" ;;
  __worker) shift; worker_loop "$1" ;;
  -h|--help|help) usage ;;
  *) usage; exit 1 ;;
esac
