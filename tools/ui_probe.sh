#!/bin/bash
# ui_probe.sh <serial> tap <exact-text> | dump | wait
D=$1; shift
CMD=$1; shift
A="adb -s $D shell"
case "$CMD" in
  dump)
    $A "uiautomator dump /sdcard/ui.xml" >/dev/null 2>&1
    $A "cat /sdcard/ui.xml" 2>/dev/null
    ;;
  tap)
    T="$*"
    # Scroll to the very top first: the search below only moves downwards.
    for i in 1 2 3 4 5 6; do $A "input swipe 540 800 540 1800 120" >/dev/null 2>&1; done
    sleep 1
    for i in 0 1 2 3 4 5 6 7 8; do
      XML=$($A "uiautomator dump /sdcard/ui.xml" >/dev/null 2>&1; $A "cat /sdcard/ui.xml" 2>/dev/null)
      LINE=$(echo "$XML" | tr '>' '\n' | grep -F "text=\"$T\"" | head -1)
      if [ -n "$LINE" ]; then
        B=$(echo "$LINE" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | tr -d '"')
        set -- $(echo "$B" | sed -E 's/bounds=\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]/\1 \2 \3 \4/')
        X=$(( ($1+$3)/2 )); Y=$(( ($2+$4)/2 ))
        $A "input tap $X $Y" >/dev/null 2>&1
        echo "TAPPED[$T] $X,$Y"
        exit 0
      fi
      $A "input swipe 540 1700 540 800 250" >/dev/null 2>&1
      sleep 1
    done
    echo "NOT_FOUND[$T]"
    ;;
  tapn)
    # Tap without any scrolling — for dialog items, where a stray swipe dismisses.
    T="$*"
    XML=$($A "uiautomator dump /sdcard/ui.xml" >/dev/null 2>&1; $A "cat /sdcard/ui.xml" 2>/dev/null)
    LINE=$(echo "$XML" | tr '>' '\n' | grep -F "text=\"$T\"" | head -1)
    if [ -z "$LINE" ]; then echo "NOT_FOUND[$T]"; exit 1; fi
    B=$(echo "$LINE" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1 | tr -d '"')
    set -- $(echo "$B" | sed -E 's/bounds=\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]/\1 \2 \3 \4/')
    $A "input tap $(( ($1+$3)/2 )) $(( ($2+$4)/2 ))" >/dev/null 2>&1
    echo "TAPPED[$T] $(( ($1+$3)/2 )),$(( ($2+$4)/2 ))"
    ;;
  state)
    echo -n "night="; $A "settings get secure ui_night_mode"
    echo -n "invert="; $A "settings get secure accessibility_display_inversion_enabled"
    ;;
esac
