"""Bounded temporary bind-mount trial for Scheme A complete:
1. sensor-fixed.bin (2x mirror + CFA fix)
2. com.qti.chi.override-id0tele.so (ID 0 MultiCamera3Part -> single Tele 2x)
3. libchxlogicalcameratable-role0to20.so (keep role=20 on Tele metadata for MIUI Camera)
Tests: enumeration, Camera2(0, 1.0x), Camera1(0, 1.0x), MIUI Stock Camera (com.android.camera),
and cleanly restores all three files with watchdog safety.
"""
from pathlib import Path
import hashlib
import json
import re
import time
import uuid
from inspect_device import read_remote
from run_temporary_trial import ROOT, adb, root, restart, WORK, PROVIDER
from capture_probe import capture

SENSOR_TARGET = "/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin"
SENSOR_ORIG = "c52a0b93aae8f87281e48b76a54e04818253e42ddebc073631110141720896cf"
SENSOR_CANDIDATE = ROOT / "experimental/ov60a40-3820-xor04-cfa-UNVERIFIED.bin"
SENSOR_FIXED = "f307ec11b8670c76faf8d4b1fed6954ac8e2850f030fcb0664098c33f982079e"

CHI_META = json.loads((ROOT / "experimental/route-chi-candidate.json").read_text(encoding="utf-8"))
CHI_TARGET = CHI_META["target"]
CHI_ORIG = CHI_META["baseline_sha256"]
CHI_CANDIDATE = ROOT / "experimental" / CHI_META["file"]
CHI_FIXED = CHI_META["sha256"]

TBL_META = json.loads((ROOT / "experimental/route-table-candidate.json").read_text(encoding="utf-8"))
TBL_TARGET = TBL_META["target"]
TBL_ORIG = TBL_META["baseline_sha256"]
TBL_CANDIDATE = ROOT / "experimental" / TBL_META["file"]
TBL_FIXED = TBL_META["sha256"]


def sha_remote(path):
    return root("sha256sum " + path).split()[0]


def wait_ready_and_dump():
    for _ in range(30):
        state = root("dumpsys media.camera", check=False)
        if "Number of camera devices: 10" in state:
            return state
        time.sleep(0.5)
    return root("dumpsys media.camera", check=False)


def summarize_cameras(dump_text):
    summary = []
    m_top = re.search(r"Number of camera devices:.*?(?=== Camera service events)", dump_text, re.S)
    header = m_top.group(0).strip() if m_top else ""
    blocks = re.split(r"(?=== Camera HAL device device@1\.1/vendor_qti/\d+ \(v1\.2\) static information: ==)", dump_text)[1:]
    for blk in blocks:
        head = blk.splitlines()[0]
        def find(tag):
            mm = re.search(rf"{re.escape(tag)}.*?\n\s*(.*)", blk)
            return mm.group(1).strip() if mm else "N/A"
        summary.append({
            "device": head,
            "role": find("com.xiaomi.cameraid.role.cameraId"),
            "facing": find("android.lens.facing"),
            "focal": find("android.lens.info.availableFocalLengths"),
            "physIds": find("android.logicalMultiCamera.physicalIds"),
        })
    return header, summary


def main():
    assert hashlib.sha256(SENSOR_CANDIDATE.read_bytes()).hexdigest() == SENSOR_FIXED
    assert hashlib.sha256(CHI_CANDIDATE.read_bytes()).hexdigest() == CHI_FIXED
    assert hashlib.sha256(TBL_CANDIDATE.read_bytes()).hexdigest() == TBL_FIXED

    assert sha_remote(SENSOR_TARGET) == SENSOR_ORIG, "Sensor file not original"
    assert sha_remote(CHI_TARGET) == CHI_ORIG, "chi.override not original"
    assert sha_remote(TBL_TARGET) == TBL_ORIG, "logical table not original"

    dump0 = read_remote("dumpsys media.camera").decode(errors="replace")
    if "Active Camera Clients:\n[]" not in dump0.replace("\r", ""):
        raise RuntimeError("Camera is currently in use; refusing trial")

    token = uuid.uuid4().hex
    root(f"mkdir -p {WORK}; chown 2000:2000 {WORK}; chmod 0755 {WORK}")
    r_sensor = f"{WORK}/sensor-{token}.bin"
    r_chi = f"{WORK}/chi-{token}.so"
    r_tbl = f"{WORK}/tbl-{token}.so"
    adb("push", str(SENSOR_CANDIDATE), r_sensor)
    adb("push", str(CHI_CANDIDATE), r_chi)
    adb("push", str(TBL_CANDIDATE), r_tbl)
    root(
        f"chown root:root {r_sensor} {r_chi} {r_tbl}; "
        f"chmod 0644 {r_sensor} {r_chi} {r_tbl}; "
        f"chcon u:object_r:vendor_file:s0 {r_sensor} {r_chi} {r_tbl}"
    )

    watchdog = ROOT / "experimental/rollback-route-watchdog.sh"
    watchdog.write_text(
        "#!/system/bin/sh\n"
        "for i in $(seq 1 120); do\n"
        "  sleep 1\n"
        f'  [ "$(cat {WORK}/route_trial.active 2>/dev/null)" = "{token}" ] || exit 0\n'
        "done\n"
        f"umount -l {TBL_TARGET} 2>/dev/null || true\n"
        f"umount -l {CHI_TARGET} 2>/dev/null || true\n"
        f"umount -l {SENSOR_TARGET} 2>/dev/null || true\n"
        f"pidof {PROVIDER} | xargs -r kill -TERM\n"
        f"rm -f {WORK}/route_trial.active\n",
        encoding="utf-8",
        newline="\n",
    )
    remote_wd = f"{WORK}/rollback-route-{token}.sh"
    adb("push", str(watchdog), remote_wd)
    root(f"printf %s {token} > {WORK}/route_trial.active")
    root(f"nohup sh {remote_wd} > {WORK}/route-watchdog.log 2>&1 < /dev/null &")

    log = {"token": token, "mounted": [], "restored": False}
    try:
        for src, dst in [(r_sensor, SENSOR_TARGET), (r_chi, CHI_TARGET), (r_tbl, TBL_TARGET)]:
            root(f"mount --bind {src} {dst}")
            log["mounted"].append(dst)

        assert sha_remote(SENSOR_TARGET) == SENSOR_FIXED
        assert sha_remote(CHI_TARGET) == CHI_FIXED
        assert sha_remote(TBL_TARGET) == TBL_FIXED

        log["trialProviderPid"] = restart()
        print(f"Mounted all 3 files; provider restarted PID={log['trialProviderPid']}", flush=True)

        dump_after = wait_ready_and_dump()
        header, cams = summarize_cameras(dump_after)
        log["header"] = header
        log["cameras"] = cams
        print("=== CAMERAS ===", flush=True)
        for c in cams:
            print(f"  {c['device']} | role={c['role']} | facing={c['facing']} | focal={c['focal']} | phys={c['physIds']}", flush=True)

        cam0 = next((c for c in cams if "/vendor_qti/0 " in c["device"]), None)
        cam3 = next((c for c in cams if "/vendor_qti/3 " in c["device"]), None)
        if cam0 and "6.8" in cam0["focal"] and cam3 and cam3["role"] == "[20 ]":
            print("SUCCESS: Device 0 is 6.80mm AND Device 3 keeps role=[20 ]! Testing Camera2, Camera1 & MIUI Camera...", flush=True)
            log["probe_cam2"] = capture(f"chiA3_cam2_{token[:6]}", api="camera2", logical="0", physical="auto", zoom=1.0)
            log["probe_cam1"] = capture(f"chiA3_cam1_{token[:6]}", api="camera1", logical="0", physical="auto", zoom=1.0)

            adb("shell", "am", "force-stop", "com.android.camera", check=False)
            root("input keyevent 224")
            adb("shell", "am", "start", "-W", "-n", "com.android.camera/.Camera", check=False)
            time.sleep(3.5)
            pid_after_miui = root("pidof " + PROVIDER, check=False)
            active_miui = root("dumpsys media.camera | sed -n '/^Active Camera Clients:/,/^Allowed/p'", check=False)
            print("=== MIUI Camera Check ===", flush=True)
            print("Provider PID unchanged:", pid_after_miui == log["trialProviderPid"], f"({log['trialProviderPid']} -> {pid_after_miui})", flush=True)
            print(active_miui, flush=True)
            log["miui_camera_ok"] = (pid_after_miui == log["trialProviderPid"] and "com.android.camera" in active_miui)
            adb("shell", "am", "force-stop", "com.android.camera", check=False)
            time.sleep(0.5)
        else:
            print("Condition not met; skipping probes.", flush=True)
    except Exception as e:
        log["error"] = repr(e)
        print("Trial error:", repr(e), flush=True)
    finally:
        adb("shell", "am", "force-stop", "com.hmx.camerafixprobe", check=False)
        adb("shell", "am", "force-stop", "com.android.camera", check=False)
        for dst in reversed(log["mounted"]):
            root(f"umount -l {dst}", check=False)
        if log["mounted"]:
            log["restoredProviderPid"] = restart()
            wait_ready_and_dump()
        s_h = sha_remote(SENSOR_TARGET)
        c_h = sha_remote(CHI_TARGET)
        t_h = sha_remote(TBL_TARGET)
        log["restored"] = (s_h == SENSOR_ORIG and c_h == CHI_ORIG and t_h == TBL_ORIG)
        if log["restored"]:
            root(f"rm -f {WORK}/route_trial.active {r_sensor} {r_chi} {r_tbl} {remote_wd}", check=False)
        out = ROOT / "experimental" / f"route-chi-trial-{token[:8]}.json"
        out.write_text(json.dumps(log, indent=2, ensure_ascii=False), encoding="utf-8")
        print("Restored:", log["restored"], "Saved:", out, flush=True)
        if not log["restored"]:
            raise RuntimeError("Restoration failed; watchdog remains active")


if __name__ == "__main__":
    main()
