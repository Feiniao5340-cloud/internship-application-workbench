"""Assemble a fresh Windows or macOS portable package from code and explicitly supplied runtimes, never user data."""
import argparse, hashlib, json, os, shutil, stat, subprocess, tarfile, urllib.request, zipfile
from pathlib import Path

VERSION = '2.3.0'
ROOT = Path(__file__).resolve().parents[1]
WIN_SCRIPTS = ['配置模型.ps1', '启动工作台.ps1', '停止工作台.ps1', '每日唤醒设置.ps1', '显示投递异常通知.ps1', '服务在线守护.ps1', '生成投递日报.ps1']
MAC_SCRIPTS = ['打开工作台.command', '停止工作台.command', '启用每日唤醒.command', '取消每日唤醒.command', '服务在线守护.sh', '生成投递日报.command']
DOCS = ['README.md', '使用说明.md', 'PRIVACY.md', 'THIRD_PARTY.md', 'RELEASE_CHECKLIST.md', 'get_jobs/LICENSE']


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def ensure_executable(path: Path) -> None:
    try:
        mode = path.stat().st_mode
        path.chmod(mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
    except OSError:
        pass


def fetch_node_license(node_version: str, dest: Path) -> None:
    try:
        with urllib.request.urlopen(f'https://raw.githubusercontent.com/nodejs/node/{node_version}/LICENSE', timeout=30) as response:
            dest.write_bytes(response.read())
    except Exception:
        dest.write_text(f'Node.js {node_version} is distributed under the MIT License (https://github.com/nodejs/node/blob/{node_version}/LICENSE).\n', encoding='utf-8')


def build(java_home: Path, node: Path, driver: Path, output: Path, platform: str = 'windows-x64', version: str = VERSION) -> dict:
    if platform not in {'windows-x64', 'macos-arm64', 'macos-x64'}:
        raise ValueError(f'Unsupported platform: {platform}')
    is_windows = platform.startswith('windows')
    java_home = java_home.resolve()
    node = node.resolve()
    driver = driver.resolve()
    output = output.resolve()
    if output.exists():
        raise ValueError('Output already exists; use a new directory. No files were overwritten.')

    jar = ROOT / f'get_jobs/build/libs/get_jobs-{version}.jar'
    jlink = java_home / ('bin/jlink.exe' if is_windows else 'bin/jlink')
    for item in [jlink, node, driver / 'package/cli.js', jar]:
        if not item.is_file():
            raise ValueError('Missing dependency: ' + str(item))

    output.mkdir(parents=True)
    (output / 'app').mkdir()
    (output / 'runtime').mkdir()
    (output / 'scripts').mkdir()
    shutil.copy2(ROOT / 'scripts/daily_report.py', output / 'scripts/daily_report.py')
    shutil.copy2(jar, output / 'app/workbench.jar')

    if is_windows:
        (output / 'runtime/node').mkdir()
        shutil.copy2(node, output / 'runtime/node/node.exe')
    else:
        (output / 'runtime/node/bin').mkdir(parents=True)
        target_node = output / 'runtime/node/bin/node'
        shutil.copy2(node, target_node)
        ensure_executable(target_node)

    subprocess.run([
        str(jlink),
        '--module-path', str(java_home / 'jmods'),
        '--add-modules', 'ALL-MODULE-PATH',
        '--strip-debug', '--no-header-files', '--no-man-pages',
        '--output', str(output / 'runtime/java')
    ], check=True)
    if (java_home / 'NOTICE').is_file():
        shutil.copy2(java_home / 'NOTICE', output / 'runtime/java/NOTICE')

    # Generated package-manager shims can embed the build machine's absolute paths.
    shutil.copytree(driver / 'package', output / 'driver/package', ignore=shutil.ignore_patterns('.bin'))
    node_version = subprocess.check_output([str(node), '--version'], text=True).strip()
    fetch_node_license(node_version, output / 'runtime/node/LICENSE')

    for name in DOCS:
        target = output / ('LICENSE' if name == 'get_jobs/LICENSE' else name)
        shutil.copy2(ROOT / name, target)
    shutil.copytree(ROOT / 'get_jobs/third-party', output / 'third-party')

    if is_windows:
        for name in WIN_SCRIPTS:
            # Windows PowerShell 5.1 requires a UTF-8 BOM for these Chinese scripts.
            (output / name).write_text((ROOT / name).read_text(encoding='utf-8-sig'), encoding='utf-8-sig')
        commands = {
            '打开工作台.cmd': '启动工作台.ps1',
            '配置模型.cmd': '配置模型.ps1',
            '停止工作台.cmd': '停止工作台.ps1',
            '启用每日唤醒.cmd': '每日唤醒设置.ps1',
            '取消每日唤醒.cmd': '每日唤醒设置.ps1 -Remove',
            '生成投递日报.cmd': '生成投递日报.ps1'
        }
        for name, target in commands.items():
            script, _, arguments = target.partition(' ')
            body = f'@echo off\r\nchcp 65001 >nul\r\npowershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0{script}" {arguments}\r\nif errorlevel 1 pause\r\n'
            # Write exact CRLF bytes so Windows never turns \r\n into \r\r\n.
            (output / name).write_bytes(body.encode('utf-8'))
    else:
        for name in MAC_SCRIPTS:
            src = ROOT / 'scripts/macos' / name
            content = src.read_text(encoding='utf-8-sig').replace('\r\n', '\n')
            dst = output / name
            dst.write_bytes(content.encode('utf-8'))
            ensure_executable(dst)

    manifest = {
        'version': version,
        'platform': platform,
        'jarSha256': digest(output / 'app/workbench.jar'),
        'nodeVersion': node_version,
        'includesUserData': False,
        'initialScheduleEnabled': False,
        'initialPlatformSendingEnabled': False
    }
    (output / 'release-manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding='utf-8')

    subprocess.run([__import__('sys').executable, str(ROOT / 'tools/audit_release.py'), str(output)], check=True)

    if is_windows:
        archive = Path(str(output) + '.zip')
        if archive.exists():
            raise ValueError('Archive already exists, not overwritten')
        with zipfile.ZipFile(archive, 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as z:
            for file in sorted(output.rglob('*')):
                if file.is_file():
                    z.write(file, Path(output.name) / file.relative_to(output))
    else:
        archive = Path(str(output) + '.tar.gz')
        if archive.exists():
            raise ValueError('Archive already exists, not overwritten')
        with tarfile.open(archive, 'w:gz', compresslevel=6) as tar:
            for file in sorted(output.rglob('*')):
                if not (file.is_file() or file.is_symlink()):
                    continue
                arcname = (Path(output.name) / file.relative_to(output)).as_posix()
                info = tar.gettarinfo(str(file), arcname=arcname)
                if info.issym():
                    tar.addfile(info)
                    continue
                rel = file.relative_to(output).as_posix()
                if rel.endswith(('.command', '.sh')) or rel.startswith('runtime/java/bin/') or rel in {'runtime/node/bin/node', 'runtime/java/lib/jspawnhelper'}:
                    info.mode = 0o755
                with file.open('rb') as fh:
                    tar.addfile(info, fh)

    checksum = digest(archive)
    Path(str(archive) + '.sha256').write_text(checksum + '  ' + archive.name + '\n', encoding='ascii')
    return {'archive': str(archive), 'sha256': checksum, 'bytes': archive.stat().st_size, 'version': version, 'platform': platform}


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('--java-home', type=Path, required=True)
    p.add_argument('--node', type=Path, required=True)
    p.add_argument('--driver', type=Path, required=True)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--platform', default='windows-x64', choices=['windows-x64', 'macos-arm64', 'macos-x64'])
    p.add_argument('--version', default=VERSION)
    a = p.parse_args()
    print(json.dumps(build(a.java_home, a.node, a.driver, a.output, a.platform, a.version), ensure_ascii=False))
