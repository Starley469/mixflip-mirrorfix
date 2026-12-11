from pathlib import Path
import hashlib
import shutil
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parent
TC = ROOT / 'toolchain'
APP = ROOT / 'controller'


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

    # v1.4 全部补丁均由 DynamicPatcher 在手机端动态解析生成，APK 资产仅需打包纯 LF 的 backend.sh
    backend_sh = APP / 'assets/backend.sh'
    raw_sh = backend_sh.read_bytes()
    if b'\r\n' in raw_sh:
        backend_sh.write_bytes(raw_sh.replace(b'\r\n', b'\n'))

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
        dst.write(backend_sh, 'assets/backend.sh')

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
