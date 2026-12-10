from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parent / 'toolchain'
ROOT.mkdir(exist_ok=True)


def get(url):
    return urllib.request.urlopen(urllib.request.Request(url, headers={'User-Agent': 'camera-fix-research'}), timeout=60)


def download_to(url, path):
    tmp = path.with_suffix(path.suffix + '.part')
    with get(url) as src, tmp.open('wb') as dst:
        while chunk := src.read(1024 * 1024):
            dst.write(chunk)
    tmp.replace(path)


def install(spec):
    name, url, algorithm, expected = spec
    archive = ROOT / (name + '.zip')
    for attempt in range(2):
        if not archive.exists():
            download_to(url, archive)
        digest = hashlib.new(algorithm, archive.read_bytes()).hexdigest()
        if digest.lower() == expected.lower():
            break
        archive.unlink(missing_ok=True)
        if attempt == 1:
            raise ValueError(f'Checksum mismatch for {name}: {digest}')
    dest = ROOT / name
    if not dest.exists():
        with zipfile.ZipFile(archive) as z:
            for item in z.infolist():
                target = (dest / item.filename).resolve()
                if not target.is_relative_to(dest.resolve()):
                    raise ValueError('Unsafe zip path')
            z.extractall(dest)
    print(name, 'verified and extracted', flush=True)


if __name__ == '__main__':
    with get('https://api.github.com/repos/adoptium/temurin21-binaries/releases/latest') as f:
        release = json.load(f)
    asset = next(a for a in release['assets'] if a['name'].startswith('OpenJDK21U-jdk_x64_windows_hotspot_') and a['name'].endswith('.zip'))
    with get(asset['browser_download_url'] + '.sha256.txt') as f:
        sha = f.read().decode().split()[0]
    specs = [
        ('platform', 'https://dl.google.com/android/repository/platform-35_r02.zip', 'sha1', '0bb560a90a7a2cbd0dd8348224d518b638fe7949'),
        ('build-tools', 'https://dl.google.com/android/repository/build-tools_r35_windows.zip', 'sha1', 'af059bb67cf7786f45ee0db85e2d24985df1b4b6'),
        ('jdk', asset['browser_download_url'], 'sha256', sha),
    ]
    (ROOT / 'sources.json').write_text(json.dumps(specs, indent=2), encoding='utf-8')
    with ThreadPoolExecutor(max_workers=3) as pool:
        list(pool.map(install, specs))
    print('Toolchain setup complete', flush=True)
