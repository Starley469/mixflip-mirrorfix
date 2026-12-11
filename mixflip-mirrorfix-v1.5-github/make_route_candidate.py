"""Generate the three binary HAL/MIVI patches for Scheme A (v1.3.1):
1. com.qti.chi.override-id0tele.so: MultiCamera3Part (ID 0) -> single TelePhysicalCam
2. libchxlogicalcameratable-role0to20.so: map ID 0 role 64 -> 20 so Device 3 keeps role=20 for MIUI Camera
3. com.xiaomi.plugin.swflip-noteleswflip.so: patch 1 instruction (4 bytes) in MiSwFlipPlugin::isEnabled()
   at 0x21f8 (cset w19, ne -> mov w19, wzr) so MIVI skips software horizontal flip on folded-mode
   stock camera 1x/2x captures, preventing mirrored saved photos while keeping sensor output untouched.
"""
from pathlib import Path
import hashlib
import json
import struct
import sys

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / ".tools"))
from capstone import Cs, CS_ARCH_ARM64, CS_MODE_ARM

CHI_SRC = ROOT / "device-backup/odm/lib64/hw/com.qti.chi.override.so"
CHI_ORIG = "b5016110a27ef8a92116f4c22ee8fb2d41a255f6460ebef42d0deffba831b887"
CHI_OUT = ROOT / "experimental/com.qti.chi.override-id0tele.so"
CHI_META = ROOT / "experimental/route-chi-candidate.json"

TBL_SRC = ROOT / "device-backup/odm/lib64/camera/libchxlogicalcameratable.so"
TBL_ORIG = "609a9e733462102e7814a82db54c9f3549bdb70a7b8434fe0fbedf07b8309e4a"
TBL_OUT = ROOT / "experimental/libchxlogicalcameratable-role0to20.so"
TBL_META = ROOT / "experimental/route-table-candidate.json"

SWF_SRC = ROOT / "device-backup/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so"
SWF_ORIG = "07f9be1ce13e63d3a49a2cd37af69a280a8fd75b318f7327d0ad8d0ca2a6afb4"
SWF_OUT = ROOT / "experimental/com.xiaomi.plugin.swflip-noteleswflip.so"
SWF_META = ROOT / "experimental/route-swflip-candidate.json"

CHI_PATCHES = [
    (0x328C84, bytes.fromhex("04000191"), bytes.fromhex("04800091"), "add x4, x0, #0x40 -> add x4, x0, #0x20 (1 physical cam)"),
    (0x328C98, bytes.fromhex("020000ad"), bytes.fromhex("010c00ad"), "stp q2, q0, [x0] -> stp q1, q3, [x0] (element 0 = TelePhysicalCam)"),
    (0x328CB8, bytes.fromhex("6a940a94"), bytes.fromhex("1f2003d5"), "bl alloc(8) -> nop"),
    (0x328CBC, bytes.fromhex("a01a00f9"), bytes.fromhex("1f2003d5"), "str x0, [x21, #0x30] -> nop"),
    (0x328CC4, bytes.fromhex("1b8400f8"), bytes.fromhex("1f2003d5"), "str x27, [x0], #8 -> nop"),
    (0x328CC8, bytes.fromhex("a08203a9"), bytes.fromhex("1f2003d5"), "stp x0, x0, [x21, #0x38] -> nop"),
]


SWF_PATCH_OFF = 0x21F8
SWF_PATCH_OLD = bytes.fromhex("f3079f1a")  # cset w19, ne (from xiaomi.flip.enabled)
SWF_PATCH_NEW = bytes.fromhex("f3031f2a")  # mov w19, wzr (disable software horizontal flip)


def build_swflip(md):
    raw = bytearray(SWF_SRC.read_bytes())
    assert hashlib.sha256(raw).hexdigest() == SWF_ORIG
    assert bytes(raw[SWF_PATCH_OFF:SWF_PATCH_OFF + 4]) == SWF_PATCH_OLD

    ins_old = list(md.disasm(SWF_PATCH_OLD, SWF_PATCH_OFF))[0]
    ins_new = list(md.disasm(SWF_PATCH_NEW, SWF_PATCH_OFF))[0]
    raw[SWF_PATCH_OFF:SWF_PATCH_OFF + 4] = SWF_PATCH_NEW

    disasm_lines = [
        f"{ins.address:#06x}: {ins.mnemonic} {ins.op_str}".strip()
        for ins in md.disasm(bytes(raw[0x21E4:0x2208]), 0x21E4)
    ]
    SWF_OUT.parent.mkdir(parents=True, exist_ok=True)
    SWF_OUT.write_bytes(raw)
    meta = {
        "file": SWF_OUT.name,
        "target": "/odm/lib64/camera/plugins/com.xiaomi.plugin.swflip.so",
        "baseline_sha256": SWF_ORIG,
        "sha256": hashlib.sha256(raw).hexdigest(),
        "size": len(raw),
        "patches": [{
            "offset": hex(SWF_PATCH_OFF),
            "before": f"{ins_old.mnemonic} {ins_old.op_str}".strip(),
            "after": f"{ins_new.mnemonic} {ins_new.op_str}".strip(),
            "desc": "Disable MIVI MiSwFlipPlugin software horizontal flip for stock camera 1x/2x folded captures",
        }],
        "disasm": disasm_lines,
        "description": "Disable MiSwFlipPlugin software horizontal flip (4-byte patch at 0x21f8: cset w19, ne -> mov w19, wzr)",
    }
    SWF_META.write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    return meta


def main():
    CHI_OUT.parent.mkdir(parents=True, exist_ok=True)
    md = Cs(CS_ARCH_ARM64, CS_MODE_ARM)

    # 1. chi.override
    raw = bytearray(CHI_SRC.read_bytes())
    assert hashlib.sha256(raw).hexdigest() == CHI_ORIG
    applied = []
    for off, old_b, new_b, desc in CHI_PATCHES:
        assert bytes(raw[off:off + 4]) == old_b
        ins_old = list(md.disasm(old_b, off))[0]
        ins_new = list(md.disasm(new_b, off))[0]
        raw[off:off + 4] = new_b
        applied.append({
            "offset": hex(off),
            "before": f"{ins_old.mnemonic} {ins_old.op_str}".strip(),
            "after": f"{ins_new.mnemonic} {ins_new.op_str}".strip(),
            "desc": desc,
        })
    CHI_OUT.write_bytes(raw)
    chi_meta = {
        "file": CHI_OUT.name,
        "target": "/odm/lib64/hw/com.qti.chi.override.so",
        "baseline_sha256": CHI_ORIG,
        "sha256": hashlib.sha256(raw).hexdigest(),
        "size": len(raw),
        "patches": applied,
    }
    CHI_META.write_text(json.dumps(chi_meta, indent=2, ensure_ascii=False), encoding="utf-8")

    # 2. libchxlogicalcameratable.so: 0xa10 is (0, 64) -> change to (0, 20)
    traw = bytearray(TBL_SRC.read_bytes())
    assert hashlib.sha256(traw).hexdigest() == TBL_ORIG
    assert struct.unpack_from("<II", traw, 0xA10) == (0, 64)
    struct.pack_into("<II", traw, 0xA10, 0, 20)
    TBL_OUT.write_bytes(traw)
    tbl_meta = {
        "file": TBL_OUT.name,
        "target": "/odm/lib64/camera/libchxlogicalcameratable.so",
        "baseline_sha256": TBL_ORIG,
        "sha256": hashlib.sha256(traw).hexdigest(),
        "size": len(traw),
        "description": "Change ID 0 role from 64 to 20 so shared Tele metadata keeps role=20 for MIUI Camera",
    }
    TBL_META.write_text(json.dumps(tbl_meta, indent=2, ensure_ascii=False), encoding="utf-8")

    # 3. com.xiaomi.plugin.swflip.so
    swf_meta = build_swflip(md)

    print(json.dumps({"chi": chi_meta["sha256"], "table": tbl_meta["sha256"], "swflip": swf_meta["sha256"]}, indent=2))


if __name__ == "__main__":
    main()
