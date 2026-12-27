#!/system/bin/sh
# 可选 root 一次性恢复；只处理羊跳跳组件，绝不替换其它无障碍服务。
# 新主服务已经是 SelectToSpeakService，不再补回退役的 SkipService/旧附加服务。
PKG=com.sheepskip.app
PREFS=/data/user/0/$PKG/shared_prefs/a11y_recovery_ledger.xml
PRIV_PREFS=/data/user/0/$PKG/shared_prefs/priv_auto_grant.xml

[ "$1" = "once" ] || exit 0
# 凭据存储在首次解锁前不可读；有限等候解锁，而不是开机立即退出。
i=0
while [ ! -r "$PREFS" ] && [ "$i" -lt 90 ]; do
  sleep 2
  i=$((i + 1))
done
[ -r "$PREFS" ] || exit 0
# 尊重应用内明确关闭，未曾授权过也不主动开启。
grep -q 'name="explicit_off" value="true"' "$PREFS" && exit 0
[ -r "$PRIV_PREFS" ] && grep -q 'name="service_stopped" value="true"' "$PRIV_PREFS" && exit 0
grep -q 'name="last_known_on" value="true"' "$PREFS" || exit 0
# Only the owner user is supported by this root bootstrap.
pm grant --user 0 "$PKG" android.permission.WRITE_SECURE_SETTINGS || exit 0
cmd deviceidle whitelist +"$PKG" >/dev/null 2>&1

# 复用历史 settings 就绪等待，最多 60 秒，随后退出而非常驻。
i=0
while [ "$i" -lt 60 ]; do
  out=$(settings get secure accessibility_enabled 2>&1)
  case "$out" in
    0|1|null) break ;;
    *) sleep 1; i=$((i + 1)) ;;
  esac
done
[ "$i" -lt 60 ] || exit 0

# Recheck user intent after waiting. The owner alone applies budget/mode/scope policy.
grep -q 'name="explicit_off" value="true"' "$PREFS" && exit 0
[ -r "$PRIV_PREFS" ] && grep -q 'name="service_stopped" value="true"' "$PRIV_PREFS" && exit 0
am start-foreground-service --user 0 -n "$PKG/.KeepAliveService" >/dev/null 2>&1
exit 0
