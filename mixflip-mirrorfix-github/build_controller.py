from pathlib import Path
import hashlib
import shutil
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parent
TC = ROOT / 'toolchain'
APP = ROOT / 'controller'
SENSOR_EXPECTED = 'f307ec11b8670c76faf8d4b1fed6954ac8e2850f030fcb0664098c33f982079e'


def find_tool(pattern, label):
    matches = list(TC.glob(pattern))
    if not matches:
        raise RuntimeError(f'缺少构建工具链 ({label})，请先运行: python setup_tools.py')
    return matches[0]


def run(*args):
    subprocess.run([str(a) for a in args], check=True, cwd=ROOT)


def main():
    jdk = find_tool('jdk/*/bin', 'JDK 21').parent
    bt = find_tool('build-tools/*/aapt2.exe', 'Android Build Tools 35').parent
    jar = find_tool('platform/*/android.jar', 'Android Platform 35')

    out = APP / 'build'
    out.mkdir(exist_ok=True)
    classes = out / 'classes'
    if classes.exists():
        shutil.rmtree(classes)
    classes.mkdir(exist_ok=True)

    # 优先复用 controller/assets/sensor-fixed.bin（支持纯净源码包直接重建），缺失时回退 experimental/
    asset_sensor = APP / 'assets/sensor-fixed.bin'
    exp_sensor = ROOT / 'experimental/ov60a40-3820-xor04-cfa-UNVERIFIED.bin'
    if not asset_sensor.exists():
        if exp_sensor.exists():
            shutil.copyfile(exp_sensor, asset_sensor)
        else:
            raise FileNotFoundError(
                '缺少 controller/assets/sensor-fixed.bin 且未找到 experimental/ov60a40-3820-xor04-cfa-UNVERIFIED.bin'
            )
    actual_sha = hashlib.sha256(asset_sensor.read_bytes()).hexdigest()
    if actual_sha != SENSOR_EXPECTED:
        raise RuntimeError(f'sensor-fixed.bin SHA-256 校验失败: {actual_sha}')

    java_files = list((APP / 'src').rglob('*.java'))
    run(jdk / 'bin/javac.exe', '-encoding', 'UTF-8', '--release', '8', '-classpath', str(jar), '-d', classes, *java_files)

    link_args = [bt / 'aapt2.exe', 'link', '-o', out / 'resources.apk', '--manifest', APP / 'AndroidManifest.xml', '-I', jar]
    res_dir = APP / 'res'
    if res_dir.exists():
        res_zip = out / 'compiled-res.zip'
        if res_zip.exists():
            res_zip.unlink()
        run(bt / 'aapt2.exe', 'compile', '--dir', res_dir, '-o', res_zip)
        link_args.append(res_zip)
    run(*link_args)

    run(jdk / 'bin/java.exe', '-cp', bt / 'lib/d8.jar', 'com.android.tools.r8.D8', '--min-api', '29', '--lib', jar, '--output', out / 'dex.zip', *list(classes.rglob('*.class')))

    with zipfile.ZipFile(out / 'resources.apk') as src, zipfile.ZipFile(out / 'dex.zip') as dex, zipfile.ZipFile(out / 'unsigned.apk', 'w') as dst:
        for entry in src.infolist():
            dst.writestr(entry, src.read(entry.filename))
        for entry in dex.infolist():
            dst.writestr(entry, dex.read(entry.filename))
        for p in (APP / 'assets').rglob('*'):
            if p.is_file():
                dst.write(p, 'assets/' + p.relative_to(APP / 'assets').as_posix())

    run(bt / 'zipalign.exe', '-f', '4', out / 'unsigned.apk', out / 'aligned.apk')
    key = APP / 'local-signing.p12'
    if not key.exists():
        print('[提示] 未检测到 controller/local-signing.p12，将生成新的本地测试签名密钥（覆盖安装前需先卸载旧签名版本）', file=sys.stderr)
        run(jdk / 'bin/keytool.exe', '-genkeypair', '-keystore', key, '-storepass', 'local-mirrorfix', '-keypass', 'local-mirrorfix', '-alias', 'mirrorfix', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650', '-dname', 'CN=Local MirrorFix', '-storetype', 'PKCS12')

    apk_out = APP / 'MirrorFix.apk'
    run(jdk / 'bin/java.exe', '-jar', bt / 'lib/apksigner.jar', 'sign', '--ks', key, '--ks-pass', 'pass:local-mirrorfix', '--out', apk_out, out / 'aligned.apk')
    verify = subprocess.run(
        [str(jdk / 'bin/java.exe'), '-jar', str(bt / 'lib/apksigner.jar'), 'verify', '--print-certs', str(apk_out)],
        check=True,
        cwd=ROOT,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding='utf-8',
        errors='replace',
    )
    print('BUILT', apk_out)
    for line in verify.stdout.splitlines():
        if 'DN:' in line or 'SHA-256' in line:
            print(' ', line.strip())


if __name__ == '__main__':
    main()
