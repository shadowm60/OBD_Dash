#!/bin/sh
# Build / flash for one board. Each board has its own build folder and sdkconfig:
#   lcd5: build/       + sdkconfig             (sdkconfig.defaults)
#   lcd7: build-lcd7/  + build-lcd7/sdkconfig  (sdkconfig.defaults + sdkconfig.defaults.lcd7)
#
#   tools/build.sh lcd7                       # build
#   tools/build.sh lcd7 -p /dev/ttyACM0 flash monitor
#   tools/build.sh lcd5 menuconfig
#
# Needs the ESP-IDF environment: . ~/.espressif/tools/activate_idf_v6.1.sh
set -e
cd "$(dirname "$0")/.."
board=$1
[ -n "$board" ] && shift
[ $# -eq 0 ] && set -- build
case "$board" in
lcd5)
    exec idf.py -B build "$@" ;;
lcd7)
    exec idf.py -B build-lcd7 -D SDKCONFIG=build-lcd7/sdkconfig \
        -D SDKCONFIG_DEFAULTS="sdkconfig.defaults;sdkconfig.defaults.lcd7" "$@" ;;
*)
    echo "usage: $0 lcd5|lcd7 [idf.py arguments, default: build]" >&2
    exit 2 ;;
esac
