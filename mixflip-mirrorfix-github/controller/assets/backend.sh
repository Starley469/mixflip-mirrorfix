#!/system/bin/sh
set -eu

FP_EXPECTED='Xiaomi/ruyi/ruyi:16/BP2A.250605.031.A3/OS3.0.306.0.WNICNXM:user/release-keys'

SENSOR_TARGET=/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin
SENSOR_ORIG=c52a0b93aae8f87281e48b76a54e04818253e42ddebc073631110141720896cf
SENSOR_FIXED=f307ec11b8670c76faf8d4b1fed6954ac8e2850f030fcb0664098c33f982079e

SWF_TARGET=/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so
SWF_ORIG=07f9be1ce13e63d3a49a2cd37af69a280a8fd75b318f7327d0ad8d0ca2a6afb4
SWF_FIXED=232daf557fccb3f9e73062db8a101644967d01f34f8a8c922ecc442ad3be25e0

CHI_TARGET=/odm/lib64/hw/com.qti.chi.override.so
CHI_ORIG=b5016110a27ef8a92116f4c22ee8fb2d41a255f6460ebef42d0deffba831b887
CHI_FIXED=39c5aec49dc4486b05cc3f5fbdb92df33b3bc85bb605515e99cc58bc52a32c11

TBL_TARGET=/odm/lib64/camera/libchxlogicalcameratable.so
TBL_ORIG=609a9e733462102e7814a82db54c9f3549bdb70a7b8434fe0fbedf07b8309e4a
TBL_FIXED=db9e7c3a165ba285e685153a17821c7d56a61f3c079e3d10848a29b82af21642

OVL_TARGET=/odm/etc/camera/mihal_overlap/proj_overlap_config.json
OVL_ORIG=e4dd0fd63bd20f8388851cf1de783ed1a9ac7f6e1698129ababeeab5f032e0ea
OVL_FIXED=dae7105adfd62a0646b1032678064f0eb6237dfb1b2435708217573a1fefc5a7

PROVIDER=vendor.qti.camera.provider-service_64
WORK=/data/adb/hmx-mirrorfix
MOD_DIR=/data/adb/modules/hmx_mirrorfix

ACTION=${1:-status}
SOURCE=${2:-}
PERSIST=${3:-1}
OVL_SOURCE=${4:-}

hash_of() { sha256sum "$1" | cut -d ' ' -f 1; }

patch_bytes() {
    /system/bin/printf "$3" | dd of="$1" bs=1 seek="$2" conv=notrunc 2>/dev/null
}

# 循环卸载同一路径的多层叠挂，最多 8 次直至恢复原厂哈希
unmount_until_orig() {
    dst=$1
    orig=$2
    tries=0
    while [ "$(hash_of "$dst")" != "$orig" ] && [ "$tries" -lt 8 ]; do
        umount -l "$dst" 2>/dev/null || break
        tries=$((tries + 1))
    done
}

restart_camera() {
    old=$(pidof "$PROVIDER" || true)
    [ -n "$old" ] || return 1
    kill -TERM $old 2>/dev/null || true
    for n in $(seq 1 48); do
        sleep 0.25
        # 若等待约 5 秒旧进程仍卡死不退出，补发 SIGKILL 防止假死误触发回滚
        if [ "$n" -eq 20 ]; then
            cur_pid=$(pidof "$PROVIDER" || true)
            if [ "$cur_pid" = "$old" ]; then
                kill -KILL $old 2>/dev/null || true
            fi
        fi
        new=$(pidof "$PROVIDER" || true)
        if [ -n "$new" ] && [ "$new" != "$old" ]; then
            for r in $(seq 1 28); do
                if dumpsys media.camera 2>/dev/null | grep -q '^Number of camera devices: 10$'; then
                    return 0
                fi
                sleep 0.25
            done
            return 1
        fi
    done
    return 1
}

# 统一回滚全部 5 路挂载并按需重启相机，防止残留 partial 中间态
rollback_all() {
    need_r=0
    for item in \
        "$OVL_TARGET:$OVL_ORIG" \
        "$TBL_TARGET:$TBL_ORIG" \
        "$CHI_TARGET:$CHI_ORIG" \
        "$SWF_TARGET:$SWF_ORIG" \
        "$SENSOR_TARGET:$SENSOR_ORIG"; do
        dst=${item%:*}
        orig=${item#*:}
        if [ "$(hash_of "$dst")" != "$orig" ]; then
            unmount_until_orig "$dst" "$orig"
            need_r=1
        fi
    done
    if [ "$need_r" = "1" ]; then
        restart_camera || true
    fi
}

# 宽松匹配 Active Camera Clients 区间内的 []（忽略空白字符）
check_idle() {
    block=$(dumpsys media.camera 2>/dev/null | sed -n '/^Active Camera Clients:/,/^Allowed/p')
    if [ -z "$block" ]; then
        return 0
    fi
    if printf '%s\n' "$block" | sed 's/[[:space:]]//g' | grep -qx '\[\]'; then
        return 0
    fi
    echo '相机正在使用中，请先退出扫码或拍照页面再切换'
    exit 7
}

prepare_sensor() {
    mkdir -p "$WORK"
    if [ ! -f "$WORK/sensor-fixed.bin" ] || [ "$(hash_of "$WORK/sensor-fixed.bin")" != "$SENSOR_FIXED" ]; then
        [ -f "$SOURCE" ] && [ "$(hash_of "$SOURCE")" = "$SENSOR_FIXED" ] || { echo '长焦镜像修正文件校验失败'; exit 4; }
        cp "$SOURCE" "$WORK/sensor-fixed.bin.tmp"
        [ "$(hash_of "$WORK/sensor-fixed.bin.tmp")" = "$SENSOR_FIXED" ] || { rm -f "$WORK/sensor-fixed.bin.tmp"; echo '长焦修正文件写入校验失败'; exit 4; }
        mv "$WORK/sensor-fixed.bin.tmp" "$WORK/sensor-fixed.bin"
    fi
    chown 0:0 "$WORK/sensor-fixed.bin"
    chmod 0644 "$WORK/sensor-fixed.bin"
    chcon u:object_r:vendor_file:s0 "$WORK/sensor-fixed.bin"
}

prepare_swflip() {
    mkdir -p "$WORK"
    if [ ! -f "$WORK/swflip-fixed.so" ] || [ "$(hash_of "$WORK/swflip-fixed.so")" != "$SWF_FIXED" ]; then
        if [ "$(hash_of "$SWF_TARGET")" != "$SWF_ORIG" ]; then
            unmount_until_orig "$SWF_TARGET" "$SWF_ORIG"
        fi
        [ "$(hash_of "$SWF_TARGET")" = "$SWF_ORIG" ] || { echo '原厂 swflip 插件校验不匹配，未修改'; exit 3; }
        cp "$SWF_TARGET" "$WORK/swflip-fixed.so.tmp"
        patch_bytes "$WORK/swflip-fixed.so.tmp" 8696 '\363\003\037\052'
        [ "$(hash_of "$WORK/swflip-fixed.so.tmp")" = "$SWF_FIXED" ] || { rm -f "$WORK/swflip-fixed.so.tmp"; echo '生成自带相机防翻转补丁校验失败'; exit 4; }
        mv "$WORK/swflip-fixed.so.tmp" "$WORK/swflip-fixed.so"
    fi
    chown 0:0 "$WORK/swflip-fixed.so"
    chmod 0644 "$WORK/swflip-fixed.so"
    chcon u:object_r:vendor_file:s0 "$WORK/swflip-fixed.so"
}

prepare_route_files() {
    mkdir -p "$WORK"
    # 1. chi-fixed.so
    if [ ! -f "$WORK/chi-fixed.so" ] || [ "$(hash_of "$WORK/chi-fixed.so")" != "$CHI_FIXED" ]; then
        if [ "$(hash_of "$CHI_TARGET")" != "$CHI_ORIG" ]; then
            unmount_until_orig "$CHI_TARGET" "$CHI_ORIG"
        fi
        [ "$(hash_of "$CHI_TARGET")" = "$CHI_ORIG" ] || { echo '原厂 chi.override 校验不匹配，未修改'; exit 3; }
        cp "$CHI_TARGET" "$WORK/chi-fixed.so.tmp"
        patch_bytes "$WORK/chi-fixed.so.tmp" 3312772 '\004\200\000\221'
        patch_bytes "$WORK/chi-fixed.so.tmp" 3312792 '\001\014\000\255'
        patch_bytes "$WORK/chi-fixed.so.tmp" 3312824 '\037\040\003\325'
        patch_bytes "$WORK/chi-fixed.so.tmp" 3312828 '\037\040\003\325'
        patch_bytes "$WORK/chi-fixed.so.tmp" 3312836 '\037\040\003\325'
        patch_bytes "$WORK/chi-fixed.so.tmp" 3312840 '\037\040\003\325'
        [ "$(hash_of "$WORK/chi-fixed.so.tmp")" = "$CHI_FIXED" ] || { rm -f "$WORK/chi-fixed.so.tmp"; echo '生成全局2x路由补丁校验失败'; exit 4; }
        mv "$WORK/chi-fixed.so.tmp" "$WORK/chi-fixed.so"
    fi
    chown 0:0 "$WORK/chi-fixed.so"
    chmod 0644 "$WORK/chi-fixed.so"
    chcon u:object_r:vendor_file:s0 "$WORK/chi-fixed.so"

    # 2. table-fixed.so
    if [ ! -f "$WORK/table-fixed.so" ] || [ "$(hash_of "$WORK/table-fixed.so")" != "$TBL_FIXED" ]; then
        if [ "$(hash_of "$TBL_TARGET")" != "$TBL_ORIG" ]; then
            unmount_until_orig "$TBL_TARGET" "$TBL_ORIG"
        fi
        [ "$(hash_of "$TBL_TARGET")" = "$TBL_ORIG" ] || { echo '原厂 logicalcameratable 校验不匹配，未修改'; exit 3; }
        cp "$TBL_TARGET" "$WORK/table-fixed.so.tmp"
        patch_bytes "$WORK/table-fixed.so.tmp" 2580 '\024'
        [ "$(hash_of "$WORK/table-fixed.so.tmp")" = "$TBL_FIXED" ] || { rm -f "$WORK/table-fixed.so.tmp"; echo '生成角色表补丁校验失败'; exit 4; }
        mv "$WORK/table-fixed.so.tmp" "$WORK/table-fixed.so"
    fi
    chown 0:0 "$WORK/table-fixed.so"
    chmod 0644 "$WORK/table-fixed.so"
    chcon u:object_r:vendor_file:s0 "$WORK/table-fixed.so"

    # 3. proj_overlap_config.json（原子替换）
    if [ ! -f "$WORK/proj_overlap_config.json" ] || [ "$(hash_of "$WORK/proj_overlap_config.json")" != "$OVL_FIXED" ]; then
        [ -n "$OVL_SOURCE" ] && [ -f "$OVL_SOURCE" ] && [ "$(hash_of "$OVL_SOURCE")" = "$OVL_FIXED" ] || { echo '微信扫码兼容配置文件校验失败'; exit 4; }
        cp "$OVL_SOURCE" "$WORK/proj_overlap_config.json.tmp"
        [ "$(hash_of "$WORK/proj_overlap_config.json.tmp")" = "$OVL_FIXED" ] || { rm -f "$WORK/proj_overlap_config.json.tmp"; echo '扫码配置写入校验失败'; exit 4; }
        mv "$WORK/proj_overlap_config.json.tmp" "$WORK/proj_overlap_config.json"
    fi
    chown 0:0 "$WORK/proj_overlap_config.json"
    chmod 0644 "$WORK/proj_overlap_config.json"
    chcon u:object_r:vendor_configs_file:s0 "$WORK/proj_overlap_config.json"
}

sync_boot_module() {
    mode=$1
    if [ "$PERSIST" != "1" ] || [ "$mode" = "disabled" ]; then
        rm -rf "$MOD_DIR"
        rm -f "$WORK/boot.mode"
        return 0
    fi
    mkdir -p "$MOD_DIR"
    printf '%s\n' "$mode" > "$WORK/boot.mode.tmp"
    mv "$WORK/boot.mode.tmp" "$WORK/boot.mode"
    chmod 0644 "$WORK/boot.mode"

    cat > "$MOD_DIR/module.prop" << 'EOF'
id=hmx_mirrorfix
name=哈基米镜头修复
version=v1.3.1
versionCode=6
author=哈基米汉堡
description=系统级修复改装背面2x长焦镜像偏色与自带相机合盖1x/2x成片翻转，全软件默认调用背面2x（保留小米自带相机1x/2x；OTA升级后自动跳过保护）
EOF

    cat > "$MOD_DIR/post-fs-data.sh" << 'EOF'
#!/system/bin/sh
FP_EXPECTED='Xiaomi/ruyi/ruyi:16/BP2A.250605.031.A3/OS3.0.306.0.WNICNXM:user/release-keys'
[ "$(getprop ro.build.fingerprint)" = "$FP_EXPECTED" ] || exit 0
WORK=/data/adb/hmx-mirrorfix
MODE=$(cat "$WORK/boot.mode" 2>/dev/null || true)
[ "$MODE" = "full" ] || [ "$MODE" = "mirror_only" ] || exit 0

hash_of() { sha256sum "$1" | cut -d ' ' -f 1; }
safe_bind() {
    src=$1; dst=$2; orig_h=$3; fix_h=$4; ctx=$5
    [ -f "$src" ] && [ -f "$dst" ] || return 0
    [ "$(hash_of "$dst")" = "$orig_h" ] || return 0
    [ "$(hash_of "$src")" = "$fix_h" ] || return 0
    chcon "$ctx" "$src" 2>/dev/null || true
    mount --bind "$src" "$dst"
}

safe_bind "$WORK/sensor-fixed.bin" \
    "/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin" \
    "c52a0b93aae8f87281e48b76a54e04818253e42ddebc073631110141720896cf" \
    "f307ec11b8670c76faf8d4b1fed6954ac8e2850f030fcb0664098c33f982079e" \
    "u:object_r:vendor_file:s0"

safe_bind "$WORK/swflip-fixed.so" \
    "/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so" \
    "07f9be1ce13e63d3a49a2cd37af69a280a8fd75b318f7327d0ad8d0ca2a6afb4" \
    "232daf557fccb3f9e73062db8a101644967d01f34f8a8c922ecc442ad3be25e0" \
    "u:object_r:vendor_file:s0"

if [ "$MODE" = "full" ]; then
    safe_bind "$WORK/chi-fixed.so" \
        "/odm/lib64/hw/com.qti.chi.override.so" \
        "b5016110a27ef8a92116f4c22ee8fb2d41a255f6460ebef42d0deffba831b887" \
        "39c5aec49dc4486b05cc3f5fbdb92df33b3bc85bb605515e99cc58bc52a32c11" \
        "u:object_r:vendor_file:s0"
    safe_bind "$WORK/table-fixed.so" \
        "/odm/lib64/camera/libchxlogicalcameratable.so" \
        "609a9e733462102e7814a82db54c9f3549bdb70a7b8434fe0fbedf07b8309e4a" \
        "db9e7c3a165ba285e685153a17821c7d56a61f3c079e3d10848a29b82af21642" \
        "u:object_r:vendor_file:s0"
    safe_bind "$WORK/proj_overlap_config.json" \
        "/odm/etc/camera/mihal_overlap/proj_overlap_config.json" \
        "e4dd0fd63bd20f8388851cf1de783ed1a9ac7f6e1698129ababeeab5f032e0ea" \
        "dae7105adfd62a0646b1032678064f0eb6237dfb1b2435708217573a1fefc5a7" \
        "u:object_r:vendor_configs_file:s0"
fi
EOF

    cat > "$MOD_DIR/uninstall.sh" << 'EOF'
#!/system/bin/sh
rm -rf /data/adb/hmx-mirrorfix
EOF

    chmod 0644 "$MOD_DIR/module.prop"
    chmod 0755 "$MOD_DIR/post-fs-data.sh" "$MOD_DIR/uninstall.sh"
    rm -f "$MOD_DIR/disable" "$MOD_DIR/remove"
}

print_status() {
    s_cur=$(hash_of "$SENSOR_TARGET")
    w_cur=$(hash_of "$SWF_TARGET")
    c_cur=$(hash_of "$CHI_TARGET")
    t_cur=$(hash_of "$TBL_TARGET")
    o_cur=$(hash_of "$OVL_TARGET")

    if [ "$s_cur" = "$SENSOR_FIXED" ] && [ "$w_cur" = "$SWF_FIXED" ] && [ "$c_cur" = "$CHI_FIXED" ] && [ "$t_cur" = "$TBL_FIXED" ] && [ "$o_cur" = "$OVL_FIXED" ]; then
        mode=full
    elif [ "$s_cur" = "$SENSOR_FIXED" ] && [ "$w_cur" = "$SWF_FIXED" ] && [ "$c_cur" = "$CHI_ORIG" ] && [ "$t_cur" = "$TBL_ORIG" ] && [ "$o_cur" = "$OVL_ORIG" ]; then
        mode=mirror_only
    elif [ "$s_cur" = "$SENSOR_ORIG" ] && [ "$w_cur" = "$SWF_ORIG" ] && [ "$c_cur" = "$CHI_ORIG" ] && [ "$t_cur" = "$TBL_ORIG" ] && [ "$o_cur" = "$OVL_ORIG" ]; then
        mode=disabled
    else
        mode=partial
    fi

    boot=disabled
    if [ -f "$MOD_DIR/post-fs-data.sh" ] && [ ! -f "$MOD_DIR/disable" ] && [ ! -f "$MOD_DIR/remove" ]; then
        bm=$(cat "$WORK/boot.mode" 2>/dev/null || true)
        [ "$bm" = "full" ] && boot=full
        [ "$bm" = "mirror_only" ] && boot=mirror_only
    fi

    echo "MODE=$mode"
    echo "BOOT=$boot"
}

[ "$(getprop ro.build.fingerprint)" = "$FP_EXPECTED" ] || { echo '当前系统版本与适配固件不一致，为防异常已中止'; exit 2; }

case "$ACTION" in
status)
    print_status
    ;;
enable_full)
    check_idle
    prepare_sensor
    prepare_swflip
    prepare_route_files

    need_restart=0
    for item in \
        "$WORK/sensor-fixed.bin:$SENSOR_TARGET:$SENSOR_ORIG:$SENSOR_FIXED" \
        "$WORK/swflip-fixed.so:$SWF_TARGET:$SWF_ORIG:$SWF_FIXED" \
        "$WORK/chi-fixed.so:$CHI_TARGET:$CHI_ORIG:$CHI_FIXED" \
        "$WORK/table-fixed.so:$TBL_TARGET:$TBL_ORIG:$TBL_FIXED" \
        "$WORK/proj_overlap_config.json:$OVL_TARGET:$OVL_ORIG:$OVL_FIXED"; do
        IFS=: read -r src dst orig_h fix_h << EOF
$item
EOF
        cur=$(hash_of "$dst")
        if [ "$cur" != "$fix_h" ]; then
            if [ "$cur" != "$orig_h" ]; then
                unmount_until_orig "$dst" "$orig_h"
            fi
            if [ "$(hash_of "$dst")" != "$orig_h" ]; then
                rollback_all
                echo "原厂文件校验异常，已撤回全部修改: $dst"
                exit 3
            fi
            if ! mount --bind "$src" "$dst"; then
                rollback_all
                echo "挂载失败，已撤回全部修改: $dst"
                exit 5
            fi
            need_restart=1
        fi
    done

    if [ "$need_restart" = "1" ]; then
        if ! restart_camera; then
            rollback_all
            echo '相机服务初始化失败，已自动撤回全部修改'
            exit 5
        fi
    fi

    if [ "$(hash_of "$SENSOR_TARGET")" != "$SENSOR_FIXED" ] || \
       [ "$(hash_of "$SWF_TARGET")" != "$SWF_FIXED" ] || \
       [ "$(hash_of "$CHI_TARGET")" != "$CHI_FIXED" ] || \
       [ "$(hash_of "$TBL_TARGET")" != "$TBL_FIXED" ] || \
       [ "$(hash_of "$OVL_TARGET")" != "$OVL_FIXED" ]; then
        rollback_all
        echo '生效后哈希校验失败，已自动撤回全部修改'
        exit 6
    fi

    sync_boot_module full
    print_status
    ;;
enable_mirror)
    check_idle
    prepare_sensor
    prepare_swflip

    need_restart=0
    for item in "$OVL_TARGET:$OVL_ORIG" "$TBL_TARGET:$TBL_ORIG" "$CHI_TARGET:$CHI_ORIG"; do
        dst=${item%:*}
        orig=${item#*:}
        if [ "$(hash_of "$dst")" != "$orig" ]; then
            unmount_until_orig "$dst" "$orig"
            need_restart=1
        fi
    done

    for item in \
        "$WORK/sensor-fixed.bin:$SENSOR_TARGET:$SENSOR_ORIG:$SENSOR_FIXED" \
        "$WORK/swflip-fixed.so:$SWF_TARGET:$SWF_ORIG:$SWF_FIXED"; do
        IFS=: read -r src dst orig_h fix_h << EOF
$item
EOF
        cur=$(hash_of "$dst")
        if [ "$cur" != "$fix_h" ]; then
            if [ "$cur" != "$orig_h" ]; then
                unmount_until_orig "$dst" "$orig_h"
            fi
            if [ "$(hash_of "$dst")" != "$orig_h" ]; then
                rollback_all
                echo "原厂文件校验异常，已撤回修改: $dst"
                exit 3
            fi
            if ! mount --bind "$src" "$dst"; then
                rollback_all
                echo "挂载失败，已撤回修改: $dst"
                exit 5
            fi
            need_restart=1
        fi
    done

    if [ "$need_restart" = "1" ]; then
        if ! restart_camera; then
            rollback_all
            echo '相机服务初始化失败，已撤回修改'
            exit 5
        fi
    fi

    if [ "$(hash_of "$SENSOR_TARGET")" != "$SENSOR_FIXED" ] || \
       [ "$(hash_of "$SWF_TARGET")" != "$SWF_FIXED" ] || \
       [ "$(hash_of "$CHI_TARGET")" != "$CHI_ORIG" ] || \
       [ "$(hash_of "$TBL_TARGET")" != "$TBL_ORIG" ] || \
       [ "$(hash_of "$OVL_TARGET")" != "$OVL_ORIG" ]; then
        rollback_all
        echo '状态校验失败，已撤回修改'
        exit 6
    fi

    sync_boot_module mirror_only
    print_status
    ;;
disable)
    # 恢复原厂优先保证可退出；仅当明确非强制且检测到活跃客户端时提示
    if [ "$PERSIST" != "force" ]; then
        check_idle
    fi
    PERSIST=0
    sync_boot_module disabled

    need_restart=0
    for item in \
        "$OVL_TARGET:$OVL_ORIG" \
        "$TBL_TARGET:$TBL_ORIG" \
        "$CHI_TARGET:$CHI_ORIG" \
        "$SWF_TARGET:$SWF_ORIG" \
        "$SENSOR_TARGET:$SENSOR_ORIG"; do
        dst=${item%:*}
        orig=${item#*:}
        if [ "$(hash_of "$dst")" != "$orig" ]; then
            unmount_until_orig "$dst" "$orig"
            need_restart=1
        fi
    done

    if [ "$need_restart" = "1" ]; then
        restart_camera || { echo '已卸载挂载，但相机服务尚未完全恢复'; exit 5; }
    fi

    [ "$(hash_of "$SENSOR_TARGET")" = "$SENSOR_ORIG" ] && \
    [ "$(hash_of "$SWF_TARGET")" = "$SWF_ORIG" ] && \
    [ "$(hash_of "$CHI_TARGET")" = "$CHI_ORIG" ] && \
    [ "$(hash_of "$TBL_TARGET")" = "$TBL_ORIG" ] && \
    [ "$(hash_of "$OVL_TARGET")" = "$OVL_ORIG" ] || { echo '原厂配置恢复校验失败'; exit 6; }

    print_status
    ;;
*)
    echo '无效操作'
    exit 2
    ;;
esac
