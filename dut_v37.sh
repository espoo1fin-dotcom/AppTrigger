#!/system/bin/sh
samp() {   # $1=count  -> 200ms samples
  n=$1; s=""
  i=0
  while [ $i -lt $n ]; do
    v=$(settings get secure accessibility_display_inversion_enabled | tr -d '\r')
    s="$s$v"
    i=$((i+1))
    sleep 0.2
  done
  echo "$s"
}
echo "--- edoor 5 rounds ---"
r=1
while [ $r -le 5 ]; do
  am force-stop com.qinlin.edoor; sleep 1
  monkey -p com.qinlin.edoor -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  on=$(samp 20)
  am force-stop com.qinlin.edoor
  off=$(samp 15)
  echo "ED$r open=$on close=$off"
  r=$((r+1))
done
echo "--- devmanager 4 rounds (Splash->Main churn) ---"
r=1
while [ $r -le 4 ]; do
  am force-stop com.mks.devmanager; sleep 1
  monkey -p com.mks.devmanager -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  on=$(samp 25)
  input keyevent KEYCODE_HOME
  off=$(samp 15)
  echo "DM$r open=$on home=$off"
  r=$((r+1))
done
echo "--- edoor lock/unlock/close 1 round ---"
am force-stop com.qinlin.edoor; sleep 1
monkey -p com.qinlin.edoor -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
sleep 3
echo "prelock=$(settings get secure accessibility_display_inversion_enabled | tr -d '\r')"
input keyevent 26; sleep 2
echo "locked=$(settings get secure accessibility_display_inversion_enabled | tr -d '\r')"
input keyevent 26; sleep 1; input swipe 540 1600 540 600 200; sleep 3
echo "unlocked=$(settings get secure accessibility_display_inversion_enabled | tr -d '\r')"
am force-stop com.qinlin.edoor
echo "afterclose=$(samp 15)"
