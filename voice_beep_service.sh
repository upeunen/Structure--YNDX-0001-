#!/system/bin/sh
export CLASSPATH=/data/local/tmp/station_media.dex
export ANDROID_ROOT=/system
export ANDROID_DATA=/data

if [ ! -f /data/local/tmp/station_media.dex ] && [ -f /data/torrserver/station_media.dex ]; then
    cp /data/torrserver/station_media.dex /data/local/tmp/station_media.dex
    chmod 777 /data/local/tmp/station_media.dex
fi

if [ ! -f /data/local/tmp/chipl.html ] && [ -f /data/torrserver/chipl.html ]; then
    cp /data/torrserver/chipl.html /data/local/tmp/chipl.html
    chmod 777 /data/local/tmp/chipl.html
fi

if [ ! -f /data/local/tmp/quasar_stop_music.sh ] && [ -f /data/torrserver/quasar_stop_music.sh ]; then
    cp /data/torrserver/quasar_stop_music.sh /data/local/tmp/quasar_stop_music.sh
    chmod 777 /data/local/tmp/quasar_stop_music.sh
fi

echo "$$ started at $(date)" >> /data/torrserver/voice_service.log

while true; do
    if [ -f /data/local/tmp/station_media.dex ]; then
        /system/bin/app_process /data/local/tmp ru.yandex.station.media.StationMediaTool monitor >>/data/torrserver/voice_monitor.log 2>&1
    fi
    sleep 3
done
