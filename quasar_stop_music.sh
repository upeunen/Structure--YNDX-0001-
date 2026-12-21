#!/system/bin/sh
PIPE="/data/local/tmp/clipipe_$$"
rm -f "$PIPE"
/system/bin/busybox-smp mkfifo "$PIPE"
(echo c; echo o; /system/bin/busybox-smp sleep 0.3; echo q; /system/bin/busybox-smp sleep 0.15; echo стоп; /system/bin/busybox-smp sleep 0.3; echo x) > "$PIPE" &
LD_LIBRARY_PATH=/system/vendor/quasar/libs /system/vendor/quasar/maind --cli < "$PIPE" >/dev/null 2>&1
rm -f "$PIPE"
