"""Package self-contained v1.4 source ZIP and deliverables into outputs/
(excluding signing private keys, real camera photos, logs, and toolchain binaries).
Includes original ODM baseline files needed to independently verify DynamicPatcher & offline scripts.
"""
from pathlib import Path
import hashlib
import json
import shutil
import zipfile

ROOT = Path(__file__).resolve().parent
OUT = ROOT / "outputs"
OUT.mkdir(exist_ok=True)

apk_src = ROOT / "controller/MirrorFix.apk"
shutil.copyfile(apk_src, OUT / "哈基米镜头修复-v1.5.apk")

files = list(ROOT.glob("*.py")) + [ROOT / "README.md"]
for folder in [
    ROOT / "controller/src",
    ROOT / "controller/assets",
    ROOT / "controller/res",
    ROOT / "probe/src",
]:
    if folder.exists():
        files.extend(p for p in folder.rglob("*") if p.is_file())

# 纳入 5 个原厂基线备份与元数据，使源码包可 100% 离线复核全部补丁并自包含重建
extra = [
    ROOT / "controller/AndroidManifest.xml",
    ROOT / "probe/AndroidManifest.xml",
    ROOT / "device-backup/manifest.json",
    ROOT / "device-backup/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin",
    ROOT / "device-backup/odm/lib64/camera/libchxlogicalcameratable.so",
    ROOT / "device-backup/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so",
    ROOT / "device-backup/odm/lib64/hw/com.qti.chi.override.so",
    ROOT / "device-backup/odm/etc/camera/mihal_overlap/proj_overlap_config.json",
    ROOT / "analysis/frame-comparison.json",
    ROOT / "analysis/sensor-registers.json",
    ROOT / "experimental/candidate-cfa.json",
    ROOT / "experimental/route-chi-candidate.json",
    ROOT / "experimental/route-table-candidate.json",
    ROOT / "experimental/route-swflip-candidate.json",
]
files.extend(p for p in extra if p.exists())

excluded_suffixes = {".p12", ".jpg", ".jpeg", ".pgm", ".log", ".apk", ".idsig"}
clean_files = []
for p in sorted(set(files)):
    assert p.is_relative_to(ROOT)
    if p.suffix.lower() in excluded_suffixes:
        continue
    clean_files.append(p)

zip_ver = OUT / "哈基米镜头修复-v1.5-source.zip"
with zipfile.ZipFile(zip_ver, "w", zipfile.ZIP_DEFLATED) as z:
    for p in clean_files:
        z.write(p, p.relative_to(ROOT).as_posix())

shutil.copyfile(zip_ver, OUT / "MirrorFix-source.zip")

manifest = {
    p.name: {
        "size": p.stat().st_size,
        "sha256": hashlib.sha256(p.read_bytes()).hexdigest(),
    }
    for p in sorted(OUT.iterdir())
    if p.is_file() and p.name != "manifest.json"
}
(OUT / "manifest.json").write_text(json.dumps(manifest, indent=2, ensure_ascii=False), encoding="utf-8")
print(f"Packaged {len(clean_files)} files into {zip_ver} ({zip_ver.stat().st_size} bytes)")
