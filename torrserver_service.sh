#!/system/bin/sh
while true; do
    if ! /system/bin/busybox-smp pidof torrserver >/dev/null 2>&1; then
        cd /data/torrserver && /system/bin/busybox-smp setsid /data/local/bin/torrserver -c /data/torrserver/config.yaml </dev/null >>/data/torrserver/torr.log 2>&1 &
    fi
    if ! pgrep -f 'tcpsvd.*8090' >/dev/null 2>&1; then
        /system/bin/busybox-smp setsid /system/bin/busybox-smp tcpsvd -vE 0.0.0.0 8090 /data/local/bin/torrproxy.sh </dev/null >/dev/null 2>&1 &
    fi
    sleep 3
done
