#!/system/bin/sh
ts() { date +%H:%M:%S.%N | cut -c1-12; }
inv() { settings get secure accessibility_display_inversion_enabled | tr -d '\r'; }
r=1
while [ $r -le 3 ]; do
  am force-stop com.qinlin.edoor; sleep 1
  echo "$(ts) R$r launch"
  monkey -p com.qinlin.edoor -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  i=0
  while [ $i -lt 12 ]; do echo "$(ts) R$r open[$i]=$(inv)"; i=$((i+1)); sleep 0.3; done
  echo "$(ts) R$r kill"
  am force-stop com.qinlin.edoor
  i=0
  while [ $i -lt 10 ]; do echo "$(ts) R$r close[$i]=$(inv)"; i=$((i+1)); sleep 0.3; done
  r=$((r+1))
done
