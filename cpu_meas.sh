#!/system/bin/sh
PID=$(pidof com.example.apptrigger)
echo "pid=$PID"
set -- $(cat /proc/$PID/stat)
# fields after comm: state=3rd. utime=14 stime=15 overall
U1=$14; S1=$15
T0=$(date +%s)
sleep 60
set -- $(cat /proc/$PID/stat 2>/dev/null)
U2=$14; S2=$15
T1=$(date +%s)
DT=$((T1-T0))
DJ=$(( (U2+S2) - (U1+S1) ))
echo "elapsed=${DT}s ticks=$DJ"
echo "cpu_pct=$(( DJ * 100 / (DT * 100) )).$(( (DJ*100/(DT*100)) % 100 ))"
