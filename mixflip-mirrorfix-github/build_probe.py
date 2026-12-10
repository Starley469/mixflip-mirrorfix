from pathlib import Path
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parent
TC = ROOT / 'toolchain'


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

    out = ROOT / 'probe' / 'build'
    out.mkdir(exist_ok=True)
    classes = out / 'classes'
    if classes.exists():
        shutil.rmtree(classes)
    classes.mkdir(exist_ok=True)

    run(jdk / 'bin/javac.exe', '-encoding', 'UTF-8', '--release', '8', '-classpath', jar, '-d', classes, *list((ROOT / 'probe/src').rglob('*.java')))
    run(bt / 'aapt2.exe', 'link', '-o', out / 'resources.apk', '--manifest', ROOT / 'probe/AndroidManifest.xml', '-I', jar)
    run(jdk / 'bin/java.exe', '-cp', bt / 'lib/d8.jar', 'com.android.tools.r8.D8', '--min-api', '29', '--lib', jar, '--output', out / 'dex.zip', *list(classes.rglob('*.class')))

    with zipfile.ZipFile(out / 'resources.apk') as src, zipfile.ZipFile(out / 'dex.zip') as dex, zipfile.ZipFile(out / 'unsigned.apk', 'w') as dst:
        for entry in src.infolist():
            dst.writestr(entry, src.read(entry.filename))
        for entry in dex.infolist():
            dst.writestr(entry, dex.read(entry.filename))

    run(bt / 'zipalign.exe', '-f', '4', out / 'unsigned.apk', out / 'aligned.apk')
    key = ROOT / 'probe/local-testing.p12'
    if not key.exists():
        run(jdk / 'bin/keytool.exe', '-genkeypair', '-keystore', key, '-storepass', 'local-probe-only', '-keypass', 'local-probe-only', '-alias', 'probe', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650', '-dname', 'CN=Local Camera Probe', '-storetype', 'PKCS12')
    run(jdk / 'bin/java.exe', '-jar', bt / 'lib/apksigner.jar', 'sign', '--ks', key, '--ks-pass', 'pass:local-probe-only', '--out', ROOT / 'probe/CameraFixProbe.apk', out / 'aligned.apk')
    run(jdk / 'bin/java.exe', '-jar', bt / 'lib/apksigner.jar', 'verify', ROOT / 'probe/CameraFixProbe.apk')
    print('BUILT', ROOT / 'probe/CameraFixProbe.apk')


if __name__ == '__main__':
    main()
