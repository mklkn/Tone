#!/system/bin/sh
# Tone Server boot-time autostart & Tailscale VPN bring-up (runs as root via Magisk/KernelSU/APatch)

(
  umask 077
  LOG="/data/adb/tone-boot.log"
  BOOT_ID="$(cat /proc/sys/kernel/random/boot_id 2>/dev/null || echo boot)"
  mkdir "/dev/.tone-boot-$BOOT_ID.lock" 2>/dev/null || exit 0

  [ -L "$LOG" ] && rm -f "$LOG"
  log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S' 2>/dev/null || echo boot) $1" >> "$LOG" 2>/dev/null || true
  }

  : > "$LOG" 2>/dev/null || true
  log "start boot_id=$BOOT_ID uid=$(id -u)"

  i=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 90 ]; do
    sleep 2
    i=$((i + 1))
  done
  log "boot_completed=$(getprop sys.boot_completed) wait=${i}x2s"

  pm path ru.gsmbridge.app >/dev/null 2>&1 || exit 0

  PREFS="/data/user/0/ru.gsmbridge.app/shared_prefs/gsm_bridge_prefs.xml"
  j=0
  while [ ! -f "$PREFS" ] && [ "$j" -lt 90 ]; do
    sleep 2
    j=$((j + 1))
  done
  if [ ! -f "$PREFS" ]; then
    log "prefs missing after ${j}x2s (device likely locked with PIN/pattern)"
    exit 0
  fi
  log "prefs ready after ${j}x2s"

  if ! grep -q 'name="service_enabled" value="true"' "$PREFS" 2>/dev/null; then
    log "service_enabled!=true, skipping autostart"
    exit 0
  fi

  for pkg in ru.gsmbridge.app com.tailscale.ipn; do
    dumpsys deviceidle whitelist "+$pkg" >/dev/null 2>&1 || true
    cmd appops set "$pkg" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set "$pkg" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
    am set-standby-bucket "$pkg" active >/dev/null 2>&1 || true
  done

  OUT="$(am start-foreground-service --user 0 -n ru.gsmbridge.app/.BridgeService 2>&1 || am startservice --user 0 -n ru.gsmbridge.app/.BridgeService 2>&1 || true)"
  log "start BridgeService: $OUT"
  sleep 3
  if ! pidof ru.gsmbridge.app >/dev/null 2>&1; then
    OUT2="$(am start-foreground-service --user 0 -n ru.gsmbridge.app/.BridgeService 2>&1 || true)"
    log "retry BridgeService: $OUT2"
  fi

  if grep -qE 'name="mode">p2p<|&quot;type&quot;:&quot;p2p&quot;[^}]*&quot;enabled&quot;:true|&quot;enabled&quot;:true[^}]*&quot;type&quot;:&quot;p2p&quot;|"type":"p2p"[^}]*"enabled":true|"enabled":true[^}]*"type":"p2p"' "$PREFS" 2>/dev/null; then
    settings put secure always_on_vpn_app com.tailscale.ipn >/dev/null 2>&1 || true
    settings put secure always_on_vpn_lockdown 0 >/dev/null 2>&1 || true
    k=0
    while [ "$k" -lt 6 ]; do
      sleep 5
      if ip -4 -o addr show 2>/dev/null | grep -qE ' (tun|tailscale)[0-9]* .* inet 100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.'; then
        log "tailscale ip ready on check $k"
        break
      fi
      am broadcast --user 0 --include-stopped-packages -n com.tailscale.ipn/.IPNReceiver -a com.tailscale.ipn.CONNECT_VPN >/dev/null 2>&1 || true
      k=$((k + 1))
    done
    log "tailscale final pid=$(pidof com.tailscale.ipn 2>/dev/null || echo none)"
  fi
  log "done"
) &
