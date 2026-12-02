for r in 1 2 3; do
  echo "--- DM open (8x1s) ---"
  monkey -p com.mks.devmanager -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  for i in $(seq 1 8); do printf "%s " $(settings get secure accessibility_display_inversion_enabled); sleep 1; done; echo
  echo "--- DM home (6x1s) ---"
  input keyevent KEYCODE_HOME
  for i in $(seq 1 6); do printf "%s " $(settings get secure accessibility_display_inversion_enabled); sleep 1; done; echo
done
for r in 1 2; do
  echo "--- ED open (6x1s) ---"
  am start -n com.qinlin.edoor/.MainActivity >/dev/null 2>&1
  for i in $(seq 1 6); do printf "%s " $(settings get secure accessibility_display_inversion_enabled); sleep 1; done; echo
  echo "--- ED kill (6x1s) ---"
  am force-stop com.qinlin.edoor
  for i in $(seq 1 6); do printf "%s " $(settings get secure accessibility_display_inversion_enabled); sleep 1; done; echo
done
