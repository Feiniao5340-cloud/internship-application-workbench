"""Check an export or repository for accidental runtime data, local paths, and secret patterns; no network.

Personal identifiers belong in a private, untracked JSON pattern file, never here.
This lightweight check does not replace archive/history and manual review.
"""
import argparse, json, re, zipfile
from pathlib import Path

TEXT = {
    '.java', '.html', '.yaml', '.yml', '.md', '.properties', '.ps1', '.cmd', '.bat',
    '.json', '.kts', '.gradle', '.xml', '.py', '.txt', '.sql', '.cjs', '.mjs', '.js',
    '.ts', '.tsx', '.sh', '.command',
}
PATTERNS = [
    r'sk-[A-Za-z0-9_-]{28,}',
    r'AIza[0-9A-Za-z_-]{35}',
    r'ghp_[A-Za-z0-9]{36}',
    r'github_pat_[A-Za-z0-9_]{20,}',
    r'-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----',
    r'C:[\\/]Users[\\/](?!demo|example|user|runner)[^\\/\s"\']+[\\/]\.cache[\\/]codex-runtimes',
]
FORBIDDEN_PREFIXES = (
    'config/', 'logs/', 'data/', 'db/', 'work/', 'app/data/', 'app/db/', 'app/target/',
    'get_jobs/data/', 'get_jobs/db/', 'get_jobs/cookies/', 'get_jobs/browser-data/',
    'get_jobs/target/', 'outputs/private/', 'reports/',
)
FORBIDDEN_SUFFIXES = {'.db', '.db-wal', '.db-shm', '.sqlite', '.pid', '.log', '.har', '.trace'}
FORBIDDEN_NAMES = {'auth.json', 'launcher.json', 'process.json', 'dev-process.json', 'api.key', 'manual-stop.flag', '.env'}
ARCHIVE_FORBIDDEN_NAMES = {'workbench.db', 'getjobs.db', 'launcher.json', 'api.key', 'auth.json', 'resume.jpg', 'resume.png', 'resume.gif'}


def inspect_archive(archive_path: Path, rel: str) -> list:
    issues = []
    try:
        with zipfile.ZipFile(archive_path, 'r') as zf:
            for member in zf.namelist():
                base = Path(member).name.lower()
                if base in ARCHIVE_FORBIDDEN_NAMES or member.startswith(('BOOT-INF/classes/dist/', 'dist/')):
                    issues.append({'file': f'{rel}!/{member}', 'reason': 'Forbidden runtime or legacy file embedded inside archive'})
    except (zipfile.BadZipFile, OSError):
        pass
    return issues


def inspect(root: Path, private_patterns=()):
    issues = []
    count = 0
    for f in root.rglob('*'):
        rel_parts = f.relative_to(root).parts
        if not f.is_file() or any(p in {'.git', '.work', '.gradle', 'build', 'dist', '__pycache__', 'node_modules'} for p in rel_parts):
            continue
        rel = f.relative_to(root).as_posix()
        count += 1
        if (any(rel.startswith(prefix) for prefix in FORBIDDEN_PREFIXES)
                or f.suffix.lower() in FORBIDDEN_SUFFIXES
                or f.name in FORBIDDEN_NAMES):
            issues.append({'file': rel, 'reason': 'Runtime data or credentials must not be distributed'})
            continue
        if f.suffix.lower() in {'.jar', '.zip'}:
            issues.extend(inspect_archive(f, rel))
        if f.suffix.lower() in TEXT:
            text = f.read_text(encoding='utf-8-sig', errors='replace')
            if any(re.search(pattern, text, re.I) for pattern in [*PATTERNS, *private_patterns]):
                issues.append({'file': rel, 'reason': 'Possible secret or local private path; review privately'})
    return {'passed': not issues, 'filesChecked': count, 'issues': issues, 'scope': 'Pattern/path/archive check, not a guarantee against every kind of secret'}


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('root', type=Path)
    p.add_argument('--private-patterns', type=Path, help='Private JSON list of regex strings; keep outside the export')
    a = p.parse_args()
    patterns = json.loads(a.private_patterns.read_text(encoding='utf-8-sig')) if a.private_patterns else []
    if not isinstance(patterns, list) or not all(isinstance(x, str) for x in patterns):
        p.error('Private patterns must be a JSON list of strings')
    report = inspect(a.root, patterns)
    print(json.dumps(report, ensure_ascii=False))
    raise SystemExit(0 if report['passed'] else 1)
