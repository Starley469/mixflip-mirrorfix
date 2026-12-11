from pathlib import Path
import hashlib
import json
import re
import subprocess

ROOT = Path(__file__).resolve().parent
ADB = r'C:\Users\hmx\AppData\Local\Android\platform-tools\adb.exe'
SERIAL = '3176fa5d'

def read_remote(command, root=True):
    args = [ADB, '-s', SERIAL, 'exec-out']
    args += ['su', '-c', command] if root else ['sh', '-c', command]
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=90).stdout

def collect():
    paths = [
        '/odm/etc/camera/camxoverridesettings.txt',
        '/odm/etc/camera/misoverridesettings.txt',
        '/odm/lib64/camera/com.qti.sensor.ruyi_ofilm_ov60a40_tele.so',
        '/odm/lib64/camera/com.qti.sensormodule.ruyi_ofilm_ov60a40_tele.bin',
        '/odm/lib64/libcamxsettingsmanager.so',
        '/odm/lib64/hw/camera.qcom.sm8650.so',
        '/odm/lib64/hw/camera.qcom.so',
        '/odm/lib64/hw/camera.xiaomi.so',
        '/odm/lib64/camera/libchxlogicalcameratable.so',
    ]
    manifest = []
    for remote in paths:
        data = read_remote('cat ' + remote)
        dest = ROOT / 'device-backup' / remote.lstrip('/')
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        item = dict(remote=remote, size=len(data), sha256=hashlib.sha256(data).hexdigest())
        manifest.append(item)
        print(json.dumps(item), flush=True)
    (ROOT / 'device-backup' / 'manifest.json').write_text(json.dumps(manifest, indent=2), encoding='utf-8')
    (ROOT / 'device-backup' / 'camera-dump.txt').write_bytes(read_remote('dumpsys media.camera'))

def strings():
    for path in (ROOT / 'device-backup').rglob('*'):
        if path.suffix not in {'.so', '.bin'}:
            continue
        all_strings = re.findall(rb'[ -~]{5,}', path.read_bytes())
        selected = [s.decode('ascii') for s in all_strings if re.search(rb'mirror|flip|orientation|sensormode', s, re.I)]
        out = ROOT / 'analysis' / (path.name + '.strings.txt')
        out.parent.mkdir(exist_ok=True)
        out.write_text('\n'.join(selected), encoding='utf-8')
        print(path.name, 'matches:', len(selected))

if __name__ == '__main__':
    collect()
    strings()
