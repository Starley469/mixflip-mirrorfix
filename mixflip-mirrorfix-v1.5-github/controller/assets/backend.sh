#!/system/bin/sh
set -eu
export PATH="/product/bin:/system/bin:/vendor/bin:/apex/com.android.runtime/bin:${PATH:-/system/bin}"

# 1. 自动切入 PID 1 全局挂载命名空间，兼容 Magisk 30/31.1+、SukiSU、KernelSU、APatch
if [ "${HMX_IN_GLOBAL_NS:-0}" != "1" ] && [ -r /proc/1/ns/mnt ] && [ -r "/proc/$$/ns/mnt" ]; then
    NS1=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
    NSC=$(readlink "/proc/$$/ns/mnt" 2>/dev/null || true)
    if [ -n "$NS1" ] && [ -n "$NSC" ] && [ "$NS1" != "$NSC" ] && command -v nsenter >/dev/null 2>&1; then
        export HMX_IN_GLOBAL_NS=1
        exec nsenter -t 1 -m -- sh "$0" "$@"
    fi
fi

SENSOR_TARGET=/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin
SWF_TARGET=/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so
CHI_TARGET=/odm/lib64/hw/com.qti.chi.override.so
TBL_TARGET=/odm/lib64/camera/libchxlogicalcameratable.so
OVL_TARGET=/odm/etc/camera/mihal_overlap/proj_overlap_config.json

PROVIDER=vendor.qti.camera.provider-service_64
WORK=/data/adb/hmx-mirrorfix
MOD_DIR=/data/adb/modules/hmx_mirrorfix
MANIFEST=$WORK/manifest.env

ACTION=${1:-status}
ARG2=${2:-}
ARG3=${3:-}
ARG4=${4:-}

hash_of() { sha256sum "$1" | cut -d ' ' -f 1; }

is_bind_mounted() {
    awk -v t="$1" '$5 == t {found=1} END{exit !found}' /proc/self/mountinfo 2>/dev/null
}

# 循环卸载同一单文件路径的多层叠挂，最多 8 次；绝不触碰 /odm 分区本身
unmount_path_binds() {
    dst=$1
    tries=0
    while is_bind_mounted "$dst" && [ "$tries" -lt 8 ]; do
        umount -l "$dst" 2>/dev/null || break
        tries=$((tries + 1))
    done
}

any_target_mounted() {
    for dst in "$SENSOR_TARGET" "$SWF_TARGET" "$CHI_TARGET" "$TBL_TARGET" "$OVL_TARGET"; do
        if is_bind_mounted "$dst"; then
            return 0
        fi
    done
    return 1
}

detect_root_env() {
    if [ -x /data/adb/ksu/bin/ksud ] || command -v ksud >/dev/null 2>&1; then
        kbin=$(command -v ksud 2>/dev/null || echo /data/adb/ksu/bin/ksud)
        kver=$("$kbin" -V 2>/dev/null | head -n 1 || true)
        if printf '%s' "$kver" | grep -qi 'suki'; then
            echo "SukiSU ($kver)"
        elif [ -d /data/adb/ksu ] && ls /data/adb/ksu 2>/dev/null | grep -qi 'suki'; then
            echo "SukiSU ($kver)"
        else
            echo "KernelSU / SukiSU (${kver:-unknown})"
        fi
        return 0
    fi
    if [ -x /data/adb/ap/bin/apd ] || command -v apd >/dev/null 2>&1; then
        abin=$(command -v apd 2>/dev/null || echo /data/adb/ap/bin/apd)
        aver=$("$abin" -V 2>/dev/null | head -n 1 || true)
        echo "APatch (${aver:-unknown})"
        return 0
    fi
    if command -v magisk >/dev/null 2>&1; then
        mver=$(magisk -v 2>/dev/null | head -n 1 || true)
        echo "Magisk (${mver:-unknown})"
        return 0
    fi
    echo "通用 Root (su)"
}

RESTART_FAIL_DETAIL=''

dump_camera_fail_diag() {
    reason=$1
    old_p=${2:-}
    new_p=${3:-}
    cur_p=$(pidof "$PROVIDER" || true)
    diag_dir=/sdcard/Download/hmx-mirrorfix-diag
    mkdir -p "$diag_dir" 2>/dev/null || true
    err_file="$diag_dir/last-error.txt"
    ds_head=$(dumpsys media.camera 2>&1 | head -n 12 || true)
    avc_lines=$(logcat -d -t 150 2>/dev/null | grep -iE 'avc:.*(camera|hmx-mirrorfix|adb_data|vendor_file)|Fatal signal|dlopen|chi\.override|camera\.provider' | tail -n 18 || true)
    {
        echo "reason=$reason"
        echo "old_pid=$old_p new_pid=$new_p cur_pid=$cur_p"
        echo "root_env=$(detect_root_env)"
        echo "ns_self=$(readlink /proc/$$/ns/mnt 2>/dev/null || true) ns_pid1=$(readlink /proc/1/ns/mnt 2>/dev/null || true)"
        echo "=== work_dir ==="
        ls -laZ "$WORK" 2>&1 || true
        echo "=== mountinfo_odm_data ==="
        grep -E ' /odm| /data ' /proc/self/mountinfo 2>/dev/null | head -n 20 || true
        echo "=== dumpsys_head ==="
        printf '%s\n' "$ds_head"
        echo "=== logcat_tail ==="
        printf '%s\n' "$avc_lines"
    } > "$err_file" 2>/dev/null || true

    short_avc=$(printf '%s\n' "$avc_lines" | tail -n 3 | tr '\n' ' ')
    RESTART_FAIL_DETAIL="reason=$reason, old=$old_p, new=$new_p, cur=$cur_p; 已写入 $err_file${short_avc:+; 日志: $short_avc}"
}

restart_camera() {
    RESTART_FAIL_DETAIL=''
    old=$(pidof "$PROVIDER" || true)
    if [ -n "$old" ]; then
        kill -TERM $old 2>/dev/null || true
    fi

    stable_pid=''
    stable_ticks=0
    for n in $(seq 1 60); do
        sleep 0.25
        if [ -n "$old" ] && [ "$n" -eq 20 ]; then
            cur_pid=$(pidof "$PROVIDER" || true)
            if [ "$cur_pid" = "$old" ]; then
                kill -KILL $old 2>/dev/null || true
            fi
        fi

        cur=$(pidof "$PROVIDER" || true)
        # 只要出现非旧 PID 的新进程即持续跟踪稳定性（允许短暂二次初始化，防止误杀）
        if [ -n "$cur" ] && [ "$cur" != "$old" ]; then
            if [ "$cur" = "$stable_pid" ]; then
                stable_ticks=$((stable_ticks + 1))
            else
                stable_pid=$cur
                stable_ticks=1
            fi

            # 优先标准路径：直接管道匹配，避免 dumpsys 输出过长触发 printf Argument list too long
            if [ "$stable_ticks" -ge 3 ]; then
                if dumpsys media.camera 2>&1 | grep -qE 'Number of camera devices:[[:space:]]*[1-9][0-9]*'; then
                    sleep 0.4
                    chk=$(pidof "$PROVIDER" || true)
                    if [ "$chk" = "$stable_pid" ]; then
                        return 0
                    fi
                fi
            fi

            # 兜底路径：若 Magisk 31.1 环境下 dumpsys 受限，但新 provider 已真实加载补丁库且稳定存活 >= 3s
            if [ "$stable_ticks" -ge 12 ]; then
                if grep -qE 'libchxlogicalcameratable\.so|com\.qti\.chi\.override\.so' "/proc/$stable_pid/maps" 2>/dev/null; then
                    return 0
                fi
            fi
        else
            stable_pid=''
            stable_ticks=0
        fi
    done

    if [ -z "$stable_pid" ]; then
        dump_camera_fail_diag "provider_not_restarted" "$old" ""
    else
        dump_camera_fail_diag "provider_unstable_or_dumpsys_timeout" "$old" "$stable_pid"
    fi
    return 1
}

rollback_all() {
    need_r=0
    for dst in "$OVL_TARGET" "$TBL_TARGET" "$CHI_TARGET" "$SWF_TARGET" "$SENSOR_TARGET"; do
        if is_bind_mounted "$dst"; then
            unmount_path_binds "$dst"
            need_r=1
        fi
    done
    if [ "$need_r" = "1" ]; then
        restart_camera || true
    fi
}

check_idle() {
    block=$(dumpsys media.camera 2>/dev/null | sed -n '/^Active Camera Clients:/,/^Allowed/p')
    if [ -z "$block" ]; then
        return 0
    fi
    if printf '%s\n' "$block" | sed 's/[[:space:]]//g' | grep -qx '\[\]'; then
        return 0
    fi
    echo '相机正在使用中，请先退出扫码或拍照页面再操作'
    exit 7
}

sync_boot_module() {
    mode=$1
    persist=$2
    if [ "$persist" != "1" ] || [ "$mode" = "disabled" ]; then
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
version=v1.5
versionCode=10
author=哈基米汉堡
description=跨系统动态适配版（已支持 HyperOS 3 与 HyperOS 4）：系统级修复 MIX Flip 改装背面 2x 镜像偏色与自带相机合盖 1x/2x 成片翻转，全软件默认背面 2x；兼容 Magisk 30/31.1+、SukiSU、KernelSU、APatch，OTA 后自动跳过保护
EOF

    # 阶段 1：post-fs-data 早期挂载（在 camera.provider 启动前生效）
    cat > "$MOD_DIR/post-fs-data.sh" << 'EOF'
#!/system/bin/sh
if [ "${HMX_IN_GLOBAL_NS:-0}" != "1" ] && [ -r /proc/1/ns/mnt ] && [ -r "/proc/$$/ns/mnt" ]; then
    NS1=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
    NSC=$(readlink "/proc/$$/ns/mnt" 2>/dev/null || true)
    if [ -n "$NS1" ] && [ -n "$NSC" ] && [ "$NS1" != "$NSC" ] && command -v nsenter >/dev/null 2>&1; then
        export HMX_IN_GLOBAL_NS=1
        exec nsenter -t 1 -m -- sh "$0" "$@"
    fi
fi

WORK=/data/adb/hmx-mirrorfix
MANIFEST=$WORK/manifest.env
[ -f "$MANIFEST" ] || exit 0
. "$MANIFEST"

[ "$(getprop ro.product.device 2>/dev/null || true)" = "ruyi" ] || exit 0
[ "$(getprop ro.build.fingerprint 2>/dev/null || true)" = "${FP_EXPECTED:-}" ] || exit 0

MODE=$(cat "$WORK/boot.mode" 2>/dev/null || true)
[ "$MODE" = "full" ] || [ "$MODE" = "mirror_only" ] || exit 0

hash_of() { sha256sum "$1" | cut -d ' ' -f 1; }
safe_bind() {
    src=$1; dst=$2; orig_h=$3; fix_h=$4; ctx=$5
    [ -n "$orig_h" ] && [ -n "$fix_h" ] || return 0
    [ -f "$src" ] && [ -f "$dst" ] || return 0
    [ "$orig_h" = "$fix_h" ] && return 0
    [ "$(hash_of "$dst")" = "$orig_h" ] || return 0
    [ "$(hash_of "$src")" = "$fix_h" ] || return 0
    chcon "$ctx" "$src" 2>/dev/null || true
    mount --bind "$src" "$dst"
}

safe_bind "$WORK/sensor-fixed.bin" \
    "/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin" \
    "${SENSOR_ORIG:-}" "${SENSOR_FIXED:-}" "u:object_r:vendor_file:s0"

safe_bind "$WORK/swflip-fixed.so" \
    "/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so" \
    "${SWF_ORIG:-}" "${SWF_FIXED:-}" "u:object_r:vendor_file:s0"

if [ "$MODE" = "full" ]; then
    safe_bind "$WORK/chi-fixed.so" \
        "/odm/lib64/hw/com.qti.chi.override.so" \
        "${CHI_ORIG:-}" "${CHI_FIXED:-}" "u:object_r:vendor_file:s0"
    safe_bind "$WORK/table-fixed.so" \
        "/odm/lib64/camera/libchxlogicalcameratable.so" \
        "${TBL_ORIG:-}" "${TBL_FIXED:-}" "u:object_r:vendor_file:s0"
    safe_bind "$WORK/proj_overlap_config.json" \
        "/odm/etc/camera/mihal_overlap/proj_overlap_config.json" \
        "${OVL_ORIG:-}" "${OVL_FIXED:-}" "u:object_r:vendor_configs_file:s0"
fi
EOF

    # 阶段 2：service.sh 兜底巡检（防止 Magisk 31+ / SukiSU / KSU OverlayFS 覆盖早期单文件挂载）
    cat > "$MOD_DIR/service.sh" << 'EOF'
#!/system/bin/sh
if [ "${HMX_IN_GLOBAL_NS:-0}" != "1" ] && [ -r /proc/1/ns/mnt ] && [ -r "/proc/$$/ns/mnt" ]; then
    NS1=$(readlink /proc/1/ns/mnt 2>/dev/null || true)
    NSC=$(readlink "/proc/$$/ns/mnt" 2>/dev/null || true)
    if [ -n "$NS1" ] && [ -n "$NSC" ] && [ "$NS1" != "$NSC" ] && command -v nsenter >/dev/null 2>&1; then
        export HMX_IN_GLOBAL_NS=1
        exec nsenter -t 1 -m -- sh "$0" "$@"
    fi
fi

# 等待开机完成，最多 60 秒
for _i in $(seq 1 30); do
    [ "$(getprop sys.boot_completed 2>/dev/null || true)" = "1" ] && break
    sleep 2
done

WORK=/data/adb/hmx-mirrorfix
MANIFEST=$WORK/manifest.env
[ -f "$MANIFEST" ] || exit 0
. "$MANIFEST"

[ "$(getprop ro.product.device 2>/dev/null || true)" = "ruyi" ] || exit 0
[ "$(getprop ro.build.fingerprint 2>/dev/null || true)" = "${FP_EXPECTED:-}" ] || exit 0

MODE=$(cat "$WORK/boot.mode" 2>/dev/null || true)
[ "$MODE" = "full" ] || [ "$MODE" = "mirror_only" ] || exit 0

hash_of() { sha256sum "$1" | cut -d ' ' -f 1; }
REBOUND=0
ensure_bind() {
    src=$1; dst=$2; orig_h=$3; fix_h=$4; ctx=$5
    [ -n "$orig_h" ] && [ -n "$fix_h" ] || return 0
    [ "$orig_h" = "$fix_h" ] && return 0
    [ -f "$src" ] && [ -f "$dst" ] || return 0
    cur=$(hash_of "$dst")
    [ "$cur" = "$fix_h" ] && return 0
    [ "$cur" = "$orig_h" ] || return 0
    [ "$(hash_of "$src")" = "$fix_h" ] || return 0
    chcon "$ctx" "$src" 2>/dev/null || true
    if mount --bind "$src" "$dst"; then
        REBOUND=1
    fi
}

ensure_bind "$WORK/sensor-fixed.bin" \
    "/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin" \
    "${SENSOR_ORIG:-}" "${SENSOR_FIXED:-}" "u:object_r:vendor_file:s0"

ensure_bind "$WORK/swflip-fixed.so" \
    "/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so" \
    "${SWF_ORIG:-}" "${SWF_FIXED:-}" "u:object_r:vendor_file:s0"

if [ "$MODE" = "full" ]; then
    ensure_bind "$WORK/chi-fixed.so" \
        "/odm/lib64/hw/com.qti.chi.override.so" \
        "${CHI_ORIG:-}" "${CHI_FIXED:-}" "u:object_r:vendor_file:s0"
    ensure_bind "$WORK/table-fixed.so" \
        "/odm/lib64/camera/libchxlogicalcameratable.so" \
        "${TBL_ORIG:-}" "${TBL_FIXED:-}" "u:object_r:vendor_file:s0"
    ensure_bind "$WORK/proj_overlap_config.json" \
        "/odm/etc/camera/mihal_overlap/proj_overlap_config.json" \
        "${OVL_ORIG:-}" "${OVL_FIXED:-}" "u:object_r:vendor_configs_file:s0"
fi

if [ "$REBOUND" = "1" ]; then
    old=$(pidof vendor.qti.camera.provider-service_64 || true)
    [ -n "$old" ] && kill -TERM $old 2>/dev/null || true
fi
EOF

    cat > "$MOD_DIR/uninstall.sh" << 'EOF'
#!/system/bin/sh
rm -rf /data/adb/hmx-mirrorfix
EOF

    chmod 0644 "$MOD_DIR/module.prop"
    chmod 0755 "$MOD_DIR/post-fs-data.sh" "$MOD_DIR/service.sh" "$MOD_DIR/uninstall.sh"
    rm -f "$MOD_DIR/disable" "$MOD_DIR/remove"
}

print_status() {
    cur_fp=$(getprop ro.build.fingerprint 2>/dev/null || true)
    cur_rom=$(getprop ro.build.version.incremental 2>/dev/null || true)
    cur_and=$(getprop ro.build.version.release 2>/dev/null || true)
    root_env=$(detect_root_env)

    mode=disabled
    if [ -f "$MANIFEST" ]; then
        FP_EXPECTED=''
        SENSOR_ORIG=''; SENSOR_FIXED=''
        SWF_ORIG=''; SWF_FIXED=''
        CHI_ORIG=''; CHI_FIXED=''
        TBL_ORIG=''; TBL_FIXED=''
        OVL_ORIG=''; OVL_FIXED=''
        . "$MANIFEST"

        if [ "$cur_fp" != "$FP_EXPECTED" ]; then
            if any_target_mounted; then
                mode=partial
            else
                mode=ota_ready
            fi
        else
            s_cur=$(hash_of "$SENSOR_TARGET")
            w_cur=$(hash_of "$SWF_TARGET")
            c_cur=$(hash_of "$CHI_TARGET")
            t_cur=$(hash_of "$TBL_TARGET")
            o_cur=$(hash_of "$OVL_TARGET")

            if [ -n "$SENSOR_FIXED" ] && [ -n "$SWF_FIXED" ] && [ -n "$CHI_FIXED" ] && [ -n "$TBL_FIXED" ] && [ -n "$OVL_FIXED" ] && \
               [ "$s_cur" = "$SENSOR_FIXED" ] && [ "$w_cur" = "$SWF_FIXED" ] && [ "$c_cur" = "$CHI_FIXED" ] && [ "$t_cur" = "$TBL_FIXED" ] && [ "$o_cur" = "$OVL_FIXED" ]; then
                mode=full
            elif [ -n "$SENSOR_FIXED" ] && [ -n "$SWF_FIXED" ] && \
                 [ "$s_cur" = "$SENSOR_FIXED" ] && [ "$w_cur" = "$SWF_FIXED" ] && \
                 [ "$c_cur" = "$CHI_ORIG" ] && [ "$t_cur" = "$TBL_ORIG" ] && [ "$o_cur" = "$OVL_ORIG" ]; then
                mode=mirror_only
            elif [ "$s_cur" = "$SENSOR_ORIG" ] && [ "$w_cur" = "$SWF_ORIG" ] && \
                 [ "$c_cur" = "$CHI_ORIG" ] && [ "$t_cur" = "$TBL_ORIG" ] && [ "$o_cur" = "$OVL_ORIG" ]; then
                mode=disabled
            else
                mode=partial
            fi
        fi
    else
        if any_target_mounted; then
            mode=legacy
        else
            mode=disabled
        fi
    fi

    boot=disabled
    if [ -f "$MOD_DIR/post-fs-data.sh" ] && [ ! -f "$MOD_DIR/disable" ] && [ ! -f "$MOD_DIR/remove" ]; then
        bm=$(cat "$WORK/boot.mode" 2>/dev/null || true)
        [ "$bm" = "full" ] && boot=full
        [ "$bm" = "mirror_only" ] && boot=mirror_only
    fi

    echo "MODE=$mode"
    echo "BOOT=$boot"
    echo "ROOT_ENV=$root_env"
    echo "ROM=$cur_rom"
    echo "ANDROID=$cur_and"
    echo "FP=$cur_fp"
}

# 校验机型为 Xiaomi MIX Flip (ruyi)
DEV=$(getprop ro.product.device 2>/dev/null || true)
[ "$DEV" = "ruyi" ] || { echo "当前机型 ($DEV) 非 Xiaomi MIX Flip (ruyi)，已中止"; exit 2; }

case "$ACTION" in
status)
    print_status
    ;;
stage_orig)
    # 用法：backend.sh stage_orig <out_dir> <app_uid>
    OUT_DIR=$ARG2
    APP_UID=$ARG3
    [ -n "$OUT_DIR" ] && [ -n "$APP_UID" ] || { echo '参数缺失'; exit 2; }
    check_idle

    for dst in "$SENSOR_TARGET" "$SWF_TARGET" "$CHI_TARGET" "$TBL_TARGET" "$OVL_TARGET"; do
        [ -f "$dst" ] || { echo "缺少系统目标文件: $dst"; exit 3; }
    done

    # 若当前存在旧挂载，先完整解挂以读取底层真正原厂文件
    WAS_MOUNTED=0
    if any_target_mounted; then
        WAS_MOUNTED=1
        for dst in "$OVL_TARGET" "$TBL_TARGET" "$CHI_TARGET" "$SWF_TARGET" "$SENSOR_TARGET"; do
            unmount_path_binds "$dst"
        done
    fi

    mkdir -p "$OUT_DIR"
    # 使用重定向写入既有文件以保留 App 创建的 inode 与 SELinux MCS 类别（防止 untrusted_app 报 EACCES）
    cat "$SENSOR_TARGET" > "$OUT_DIR/sensor.bin"
    cat "$SWF_TARGET" > "$OUT_DIR/swflip.so"
    cat "$CHI_TARGET" > "$OUT_DIR/chi.so"
    cat "$TBL_TARGET" > "$OUT_DIR/table.so"
    cat "$OVL_TARGET" > "$OUT_DIR/overlap.json"

    chown -R "$APP_UID:$APP_UID" "$OUT_DIR"
    chmod 0700 "$OUT_DIR"
    chmod 0600 "$OUT_DIR"/*

    # 双保险：显式同步父目录（files/）的完整 SELinux 上下文（含 :cXXX,cYYY MCS 类别）
    PARENT_CTX=$(ls -dZ "$(dirname "$OUT_DIR")" 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i ~ /^u:object_r:/) {print $i; exit}}' || true)
    if [ -n "$PARENT_CTX" ]; then
        chcon "$PARENT_CTX" "$OUT_DIR" "$OUT_DIR/sensor.bin" "$OUT_DIR/swflip.so" "$OUT_DIR/chi.so" "$OUT_DIR/table.so" "$OUT_DIR/overlap.json" 2>/dev/null || true
    fi

    echo "FP=$(getprop ro.build.fingerprint 2>/dev/null || true)"
    echo "WAS_MOUNTED=$WAS_MOUNTED"
    ;;
apply)
    # 用法：backend.sh apply <full|mirror_only> <patched_dir> <persist>
    TARGET_MODE=$ARG2
    PATCH_DIR=$ARG3
    PERSIST=${ARG4:-1}
    [ "$TARGET_MODE" = "full" ] || [ "$TARGET_MODE" = "mirror_only" ] || { echo '无效目标模式'; exit 2; }
    [ -f "$PATCH_DIR/manifest.env" ] || { echo '缺少补丁清单 manifest.env'; exit 4; }

    check_idle

    FP_EXPECTED=''
    SENSOR_ORIG=''; SENSOR_FIXED=''
    SWF_ORIG=''; SWF_FIXED=''
    CHI_ORIG=''; CHI_FIXED=''
    TBL_ORIG=''; TBL_FIXED=''
    OVL_ORIG=''; OVL_FIXED=''
    . "$PATCH_DIR/manifest.env"

    CUR_FP=$(getprop ro.build.fingerprint 2>/dev/null || true)
    [ "$CUR_FP" = "$FP_EXPECTED" ] || { echo '系统指纹与动态补丁清单不一致，已中止'; exit 2; }

    mkdir -p "$WORK"

    install_file() {
        src=$1; dst_work=$2; expected_h=$3; ctx=$4
        [ -n "$expected_h" ] && [ -f "$src" ] || { echo "缺少补丁文件: $src"; exit 4; }
        [ "$(hash_of "$src")" = "$expected_h" ] || { echo "补丁文件校验失败: $src"; exit 4; }
        cp "$src" "$dst_work.tmp"
        [ "$(hash_of "$dst_work.tmp")" = "$expected_h" ] || { rm -f "$dst_work.tmp"; echo "写入校验失败: $dst_work"; exit 4; }
        mv "$dst_work.tmp" "$dst_work"
        chown 0:0 "$dst_work"
        chmod 0644 "$dst_work"
        chcon "$ctx" "$dst_work"
    }

    install_file "$PATCH_DIR/sensor-fixed.bin" "$WORK/sensor-fixed.bin" "$SENSOR_FIXED" "u:object_r:vendor_file:s0"
    install_file "$PATCH_DIR/swflip-fixed.so" "$WORK/swflip-fixed.so" "$SWF_FIXED" "u:object_r:vendor_file:s0"

    if [ "$TARGET_MODE" = "full" ]; then
        install_file "$PATCH_DIR/chi-fixed.so" "$WORK/chi-fixed.so" "$CHI_FIXED" "u:object_r:vendor_file:s0"
        install_file "$PATCH_DIR/table-fixed.so" "$WORK/table-fixed.so" "$TBL_FIXED" "u:object_r:vendor_file:s0"
        install_file "$PATCH_DIR/proj_overlap_config.json" "$WORK/proj_overlap_config.json" "$OVL_FIXED" "u:object_r:vendor_configs_file:s0"
    fi

    cp "$PATCH_DIR/manifest.env" "$MANIFEST.tmp"
    mv "$MANIFEST.tmp" "$MANIFEST"
    chown 0:0 "$MANIFEST"
    chmod 0644 "$MANIFEST"

    # 若切为仅镜像模式，先卸载路由相关的 3 路挂载
    if [ "$TARGET_MODE" = "mirror_only" ]; then
        for dst in "$OVL_TARGET" "$TBL_TARGET" "$CHI_TARGET"; do
            unmount_path_binds "$dst"
        done
    fi

    apply_bind() {
        src=$1; dst=$2; orig_h=$3; fix_h=$4
        # 若该项无需修改（如新系统 overlap 本身已为空），确保不挂旧文件即可
        if [ "$orig_h" = "$fix_h" ]; then
            unmount_path_binds "$dst"
            return 0
        fi
        cur=$(hash_of "$dst")
        if [ "$cur" != "$fix_h" ]; then
            if is_bind_mounted "$dst" || [ "$cur" != "$orig_h" ]; then
                unmount_path_binds "$dst"
            fi
            if [ "$(hash_of "$dst")" != "$orig_h" ]; then
                rollback_all
                echo "原厂文件哈希校验不匹配，已撤回全部修改: $dst"
                exit 3
            fi
            if ! mount --bind "$src" "$dst"; then
                rollback_all
                echo "挂载失败，已撤回全部修改: $dst"
                exit 5
            fi
        fi
    }

    apply_bind "$WORK/sensor-fixed.bin" "$SENSOR_TARGET" "$SENSOR_ORIG" "$SENSOR_FIXED"
    apply_bind "$WORK/swflip-fixed.so" "$SWF_TARGET" "$SWF_ORIG" "$SWF_FIXED"
    if [ "$TARGET_MODE" = "full" ]; then
        apply_bind "$WORK/chi-fixed.so" "$CHI_TARGET" "$CHI_ORIG" "$CHI_FIXED"
        apply_bind "$WORK/table-fixed.so" "$TBL_TARGET" "$TBL_ORIG" "$TBL_FIXED"
        apply_bind "$WORK/proj_overlap_config.json" "$OVL_TARGET" "$OVL_ORIG" "$OVL_FIXED"
    fi

    # 始终重启相机服务确保 provider 加载最新映射（尤其 stage_orig 拆过旧挂载时）
    if ! restart_camera; then
        fail_msg=$RESTART_FAIL_DETAIL
        rollback_all
        echo "相机服务初始化失败，已自动撤回全部修改（${fail_msg}）"
        exit 5
    fi

    # 生效后最终哈希校验
    if [ "$(hash_of "$SENSOR_TARGET")" != "$SENSOR_FIXED" ] || \
       [ "$(hash_of "$SWF_TARGET")" != "$SWF_FIXED" ]; then
        rollback_all
        echo '镜像修复生效校验失败，已自动撤回'
        exit 6
    fi
    if [ "$TARGET_MODE" = "full" ]; then
        if [ "$(hash_of "$CHI_TARGET")" != "$CHI_FIXED" ] || \
           [ "$(hash_of "$TBL_TARGET")" != "$TBL_FIXED" ] || \
           [ "$(hash_of "$OVL_TARGET")" != "$OVL_FIXED" ]; then
            rollback_all
            echo '全局 2x 路由生效校验失败，已自动撤回'
            exit 6
        fi
    else
        if [ "$(hash_of "$CHI_TARGET")" != "$CHI_ORIG" ] || \
           [ "$(hash_of "$TBL_TARGET")" != "$TBL_ORIG" ] || \
           [ "$(hash_of "$OVL_TARGET")" != "$OVL_ORIG" ]; then
            rollback_all
            echo '仅镜像模式校验失败，已自动撤回'
            exit 6
        fi
    fi

    sync_boot_module "$TARGET_MODE" "$PERSIST"
    print_status
    ;;
disable)
    if [ "$ARG2" != "force" ]; then
        check_idle
    fi
    sync_boot_module disabled 0

    need_restart=0
    for dst in "$OVL_TARGET" "$TBL_TARGET" "$CHI_TARGET" "$SWF_TARGET" "$SENSOR_TARGET"; do
        if is_bind_mounted "$dst"; then
            unmount_path_binds "$dst"
            need_restart=1
        fi
    done

    if [ "$need_restart" = "1" ]; then
        restart_camera || { echo '已卸载挂载，但相机服务尚未完全恢复'; exit 5; }
    fi

    if any_target_mounted; then
        echo '仍有残留挂载未能卸载'
        exit 6
    fi

    print_status
    ;;
export_diag)
    # 导出当前系统原厂诊断信息到 /sdcard/Download/hmx-mirrorfix-diag，方便未来新系统适配
    DIAG_DIR=/sdcard/Download/hmx-mirrorfix-diag
    check_idle
    mkdir -p "$DIAG_DIR"

    # 若有挂载则只读取不破坏；优先提示用户原厂导出需先解挂或直接记录信息
    WAS_M=0
    if any_target_mounted; then
        WAS_M=1
    fi
    {
        echo "device=$(getprop ro.product.device 2>/dev/null || true)"
        echo "model=$(getprop ro.product.model 2>/dev/null || true)"
        echo "android=$(getprop ro.build.version.release 2>/dev/null || true)"
        echo "incremental=$(getprop ro.build.version.incremental 2>/dev/null || true)"
        echo "fingerprint=$(getprop ro.build.fingerprint 2>/dev/null || true)"
        echo "root_env=$(detect_root_env)"
        echo "any_mounted=$WAS_M"
        for dst in "$SENSOR_TARGET" "$SWF_TARGET" "$CHI_TARGET" "$TBL_TARGET" "$OVL_TARGET"; do
            if [ -f "$dst" ]; then
                echo "sha256 $(hash_of "$dst") $dst"
            fi
        done
    } > "$DIAG_DIR/device-info.txt"

    if [ "$WAS_M" = "0" ]; then
        cp "$CHI_TARGET" "$DIAG_DIR/com.qti.chi.override.so" 2>/dev/null || true
        cp "$TBL_TARGET" "$DIAG_DIR/libchxlogicalcameratable.so" 2>/dev/null || true
        cp "$SWF_TARGET" "$DIAG_DIR/com.xiaomi.plugin.swflip.so" 2>/dev/null || true
        cp "$OVL_TARGET" "$DIAG_DIR/proj_overlap_config.json" 2>/dev/null || true
    fi
    echo "DIAG_DIR=$DIAG_DIR"
    echo "COPIED_ORIG=$((1 - WAS_M))"
    ;;
*)
    echo '无效操作'
    exit 2
    ;;
esac
