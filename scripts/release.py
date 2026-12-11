#!/usr/bin/env python3
"""Build and publish a release of Audio Preamp.

Adapted from the Forge monorepo's scripts/bin/android-release for this
standalone repo. The flow:

  1. Version assignment: the new versionCode is the highest version
     already published + 1, where "published" means both Connor's APK
     store (GET /agent/apk) and this app's GitHub Releases, whichever
     is higher. --version overrides.
  2. Build phase (ThinkPad build host, in the dedicated builds clone
     ~/builds/android-audio-preamp): stamp version.properties and the
     changelog's top entry, build the debug APK with the source-hash
     stale-output guard, and run the release gates:
       - the APK's manifest package is the app's applicationId and its
         versionCode is the assigned one;
       - the APK's signing certificate SHA-256 matches the certificate
         of the APK currently deployed in the APK store. A mismatch
         stops the release: an APK signed with a different key cannot
         install over the deployed app.
     Then commit the release metadata (version.properties,
     changelog.org) as Connor Rhodes and push.
  3. Publish phase (the invoking host, where gh is authenticated):
     create the GitHub Release on the public repo with the built APK
     as its single asset, named "audio_preamp-v<N>.apk" (a dash:
     GitHub rewrites spaces in asset names), with the changelog
     entry as the release notes.

Run it from a checkout of this repo on any host; it delegates the
build phase to the build host over ssh and re-runs itself there.

Auth for the APK store API: ANDROID_RELEASE_TOKEN env, else the
scoped token from a Forge checkout's sops secrets.yaml
(--forge, default ~/code/forge), else API_SERVER_KEY / the sops
master key, mirroring android-release.
"""

import argparse
import fcntl
import glob
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from urllib.parse import urlencode

APP = "audio_preamp"
REPO_ROOT = Path(__file__).resolve().parents[1]
API_URL = "https://api.example.com"
PUBLIC_REPO = os.environ.get("GH_RELEASE_REPO", "0xConnorRhodes/android-audio-preamp")
BUILD_HOST = "tp"  # ssh alias for the ThinkPad build host
BUILDS_CLONE = Path.home() / "builds" / "android-audio-preamp"
APK_REL = Path("app/build/outputs/apk/debug/app-debug.apk")
VERSION_PROPS_REL = Path("version.properties")
CHANGELOG_REL = Path("changelog.org")

SOURCE_HASH_RE = re.compile(rb"SRCHASH:([0-9a-f]{8,128})")
HASH_EXCLUDE_DIRS = {"build", ".gradle", ".kotlin", ".idea", ".git", "signing", "external"}
HASH_EXCLUDE_FILES = {"version.properties"}
_CHANGELOG_VERSION_RE = re.compile(r"\(v(\d+)\)\s*$")

# Repo-relative file paths mentioned in a changelog entry, e.g.
# apps/api-connorrhodes-com/modules/music_delete.py. A release entry
# that names a path which does not exist in this repo is almost
# certainly another project's entry pasted into the wrong changelog
# (the v26 release shipped the Music app's API-service entry exactly
# that way), so the release refuses to stamp or publish it.
_ENTRY_PATH_RE = re.compile(r"(?<![\w/.-])([A-Za-z0-9_.\-]+(?:/[A-Za-z0-9_.\-]+)+)")


def _repo_files(root: Path) -> list[str]:
    out = []
    for dirpath, dirnames, filenames in os.walk(root):
        if ".git" in dirnames:
            dirnames.remove(".git")
        for name in filenames:
            out.append(str((Path(dirpath) / name).relative_to(root)))
    return out


def foreign_entry_paths(root: Path, entry: str) -> list[str]:
    """Repo-relative file paths the entry names that are not in this
    repo. A reference is satisfied by a repo file at that path or
    below it: entries routinely name a file by a suffix of its full
    path (values-night/themes.xml for
    app/src/main/res/values-night/themes.xml)."""
    files = _repo_files(root)
    foreign = []
    for m in _ENTRY_PATH_RE.finditer(entry):
        rel = m.group(1).strip(".,;:)")
        if "." not in Path(rel).name:
            continue  # not a file reference (a version, a fraction)
        if any(f == rel or f.endswith("/" + rel) for f in files):
            continue
        if rel not in foreign:
            foreign.append(rel)
    return foreign


def check_entry_paths(root: Path, entry: str) -> None:
    foreign = foreign_entry_paths(root, entry)
    if foreign:
        sys.exit(
            "error: the changelog entry names paths that do not exist "
            "in this repo, so it is probably another project's entry:\n  "
            + "\n  ".join(foreign)
            + "\nFix changelog.org before releasing."
        )


def check_top_entry_paths(root: Path) -> None:
    check_entry_paths(root, top_changelog_entry(root))


def run(cmd, cwd=None, env=None, check=True, capture=False):
    res = subprocess.run(
        cmd, cwd=cwd, env=env, check=False,
        capture_output=capture, text=True,
    )
    if check and res.returncode != 0:
        if capture:
            print(res.stdout)
            print(res.stderr, file=sys.stderr)
        sys.exit(f"error: command failed ({res.returncode}): {' '.join(map(str, cmd))}")
    return res


# ---------- APK store API ----------

def _sops_extract(secrets_file: Path, extract: str):
    try:
        result = subprocess.run(
            ["sops", "-d", "--extract", extract, str(secrets_file)],
            capture_output=True, text=True, check=False,
        )
    except OSError:
        return None
    if result.returncode != 0:
        return None
    return result.stdout.strip() or None


def load_api_auth(forge: Path):
    """(header, token) for the /agent/apk endpoints; exits when none."""
    token = os.environ.get("ANDROID_RELEASE_TOKEN", "").strip()
    if token:
        return ("x-android-release-token", token)
    token = _sops_extract(forge / "secrets.yaml", '["api"]["androidReleaseToken"]')
    if token:
        return ("x-android-release-token", token)
    key = os.environ.get("API_SERVER_KEY", "").strip()
    if key:
        return ("x-api-key", key)
    key = _sops_extract(forge / "secrets.yaml", '["api"]["serverKey"]')
    if key:
        return ("x-api-key", key)
    sys.exit(
        "error: no API auth for /agent/apk — set ANDROID_RELEASE_TOKEN "
        f"or make sops able to read {forge / 'secrets.yaml'}"
    )


def api_get(auth, path: str, raw: bool = False):
    req = urllib.request.Request(
        f"{API_URL}{path}",
        headers={auth[0]: auth[1], "User-Agent": "android-audio-preamp-release"},
        method="GET",
    )
    try:
        with urllib.request.urlopen(req) as resp:
            body = resp.read()
    except urllib.error.HTTPError as e:
        sys.exit(f"error: API returned {e.code} for {path}: {e.read().decode().strip()}")
    except urllib.error.URLError as e:
        sys.exit(f"error: could not reach API at {API_URL}: {e}")
    return body if raw else json.loads(body.decode())


def store_versions(auth) -> list[int]:
    body = api_get(auth, f"/agent/apk?{urlencode({'app': APP})}")
    versions = []
    for entry in body.get("apks", []):
        if isinstance(entry.get("version"), int):
            versions.append(entry["version"])
        elif m := re.match(rf"^{APP} v(\d+)\.apk$", entry.get("name", "")):
            versions.append(int(m.group(1)))
    return versions


def download_store_apk(auth, version: int) -> Path:
    body = api_get(
        auth, f"/agent/apk/download?{urlencode({'app': APP, 'version': version})}", raw=True
    )
    fd, name = tempfile.mkstemp(prefix=f"{APP}-store-v{version}-", suffix=".apk")
    with os.fdopen(fd, "wb") as f:
        f.write(body)
    return Path(name)


# ---------- APK inspection ----------

def find_tool(name: str) -> str:
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if sdk:
        for version in sorted(
            (d.name for d in (Path(sdk) / "build-tools").iterdir() if d.is_dir()),
            reverse=True,
        ):
            candidate = Path(sdk) / "build-tools" / version / name
            if candidate.is_file():
                return str(candidate)
    sys.exit(f"error: {name} not found under ANDROID_HOME build-tools")


def _normalized_cert_fp(fingerprint: str) -> str:
    return re.sub(r"[^0-9a-fA-F]", "", fingerprint).lower()


def apk_signing_cert_sha256(apk: Path):
    apksigner = find_tool("apksigner")
    out = subprocess.run(
        [apksigner, "verify", "--print-certs", str(apk)],
        capture_output=True, text=True, check=False,
    )
    for line in out.stdout.splitlines():
        if "certificate SHA-256 digest" in line:
            return _normalized_cert_fp(line.split(":", 1)[1])
    return None


def apk_badging(apk: Path) -> tuple[str, int]:
    aapt = find_tool("aapt")
    out = subprocess.run(
        [aapt, "dump", "badging", str(apk)], capture_output=True, text=True, check=False
    )
    pkg = re.search(r"^package: name='([^']+)'", out.stdout, re.M)
    ver = re.search(r"versionCode='(\d+)'", out.stdout)
    if not pkg or not ver:
        sys.exit(f"error: could not parse aapt badging for {apk}")
    return pkg.group(1), int(ver.group(1))


def compute_source_hash(root: Path) -> str:
    h = hashlib.sha256()
    files = []
    for p in root.rglob("*"):
        if not p.is_file():
            continue
        rel = p.relative_to(root)
        if any(part in HASH_EXCLUDE_DIRS for part in rel.parts):
            continue
        if rel.as_posix() in HASH_EXCLUDE_FILES:
            continue
        files.append(p)
    for p in sorted(files):
        rel = p.relative_to(root).as_posix()
        h.update(rel.encode())
        h.update(b"\0")
        h.update(p.read_bytes())
        h.update(b"\0")
    return h.hexdigest()


def read_apk_source_hash(apk: Path):
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if name.startswith("classes") and name.endswith(".dex"):
                m = SOURCE_HASH_RE.search(z.read(name))
                if m:
                    return m.group(1).decode("ascii")
    return None


# ---------- Version + changelog stamping ----------

def stamp_version_properties(root: Path, new_version: int) -> None:
    (root / VERSION_PROPS_REL).write_text(
        f"versionCode={new_version}\nversionName={new_version}\n"
    )


def stamp_changelog(root: Path, new_version: int, deployed_max: int) -> bool:
    """Put the assigned version on the changelog's top entry, following
    the monorepo convention: an unversioned top heading is this
    release's entry; a (vN) suffix with N <= deployed_max means the top
    entry belongs to an older release and is left alone."""
    path = root / CHANGELOG_REL
    if not path.is_file():
        return False
    lines = path.read_text().splitlines(keepends=True)
    for i, line in enumerate(lines):
        if line.startswith("* "):
            heading = line.rstrip("\n")
            m = _CHANGELOG_VERSION_RE.search(heading)
            if m and int(m.group(1)) <= deployed_max:
                return False
            if m:
                if int(m.group(1)) == new_version:
                    return False
                heading = heading[: m.start()].rstrip()
            lines[i] = f"{heading} (v{new_version})\n"
            path.write_text("".join(lines))
            return True
    return False


def top_changelog_entry(root: Path) -> str:
    """The top changelog entry (heading + body), for release notes."""
    text = (root / CHANGELOG_REL).read_text()
    lines = text.splitlines()
    start = next(i for i, l in enumerate(lines) if l.startswith("* "))
    end = next(
        (i for i in range(start + 1, len(lines)) if lines[i].startswith("* ")),
        len(lines),
    )
    return "\n".join(lines[start:end]).strip() + "\n"


# ---------- Build phase (build host) ----------

def build_phase(args) -> int:
    root = REPO_ROOT
    lock_dir = Path.home() / ".cache" / "android-release"
    lock_dir.mkdir(parents=True, exist_ok=True)
    fd = os.open(lock_dir / f"{APP}.lock", os.O_CREAT | os.O_RDWR, 0o644)
    fcntl.flock(fd, fcntl.LOCK_EX)

    auth = load_api_auth(Path(args.forge).expanduser())
    versions = store_versions(auth)
    deployed = max(versions, default=0)
    base = max(deployed, args.github_max)
    new_version = args.version if args.version is not None else base + 1
    if new_version <= deployed:
        sys.exit(
            f"error: version {new_version} is not above the store's deployed "
            f"v{deployed} — refusing to release"
        )
    print(f"==> store deployed max: v{deployed}; github max: v{args.github_max}; "
          f"releasing v{new_version}")

    store_apk = download_store_apk(auth, deployed) if deployed else None
    store_cert = apk_signing_cert_sha256(store_apk) if store_apk else None
    if store_apk:
        pkg, ver = apk_badging(store_apk)
        print(f"==> store APK: package {pkg} versionCode {ver} cert {store_cert}")

    check_top_entry_paths(root)

    stamped = False
    try:
        stamp_version_properties(root, new_version)
        stamp_changelog(root, new_version, deployed)
        stamped = True

        source_hash = compute_source_hash(root)
        apk = root / APK_REL
        for attempt in (1, 2):
            run(
                ["./gradlew", ":app:assembleDebug", "--console=plain", "-q",
                 f"-Papp.sourceHash={source_hash}"],
                cwd=root,
            )
            got = read_apk_source_hash(apk) if apk.is_file() else None
            if got == source_hash:
                break
            if attempt == 1:
                print("==> source hash mismatch; clean rebuild")
                run(["./gradlew", "clean", "--console=plain", "-q"], cwd=root)
            else:
                sys.exit("error: built APK source hash still mismatches the tree")

        expected_pkg = re.search(
            r'applicationId\s*=\s*"([^"]+)"',
            (root / "app/build.gradle.kts").read_text(),
        ).group(1)
        pkg, ver = apk_badging(apk)
        if pkg != expected_pkg:
            sys.exit(f"error: built APK package is {pkg}, expected {expected_pkg}")
        if ver != new_version:
            sys.exit(f"error: built APK versionCode is {ver}, expected {new_version}")
        cert = apk_signing_cert_sha256(apk)
        print(f"==> built APK: package {pkg} versionCode {ver} cert {cert}")
        if store_cert and cert != store_cert:
            sys.exit(
                "error: SIGNING CERTIFICATE MISMATCH — the built APK is not "
                "signed with the deployed app's key; installing it would "
                "force an uninstall and lose the app's settings. Stopping."
            )
        print("==> signing certificate matches the deployed APK ✓")

        env = dict(
            os.environ,
            GIT_AUTHOR_NAME="Connor Rhodes",
            GIT_AUTHOR_EMAIL="connor@rhodes.contact",
            GIT_COMMITTER_NAME="Connor Rhodes",
            GIT_COMMITTER_EMAIL="connor@rhodes.contact",
        )
        run(["git", "add", "--", str(VERSION_PROPS_REL), str(CHANGELOG_REL)], cwd=root, env=env)
        changed = run(
            ["git", "diff", "--cached", "--quiet"], cwd=root, env=env, check=False
        ).returncode != 0
        if changed:
            run(
                ["git", "commit", "-q", "-m", f"android-release: {APP} v{new_version}"],
                cwd=root, env=env,
            )
            branch = run(
                ["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=root, capture=True
            ).stdout.strip()
            run(["git", "push", "-q", "origin", f"HEAD:refs/heads/{branch}"], cwd=root, env=env)
            print(f"==> release metadata committed and pushed to {branch}")
        print(f"RELEASE_BUILT version={new_version} apk={apk}")
        return 0
    except SystemExit:
        if stamped:
            run(
                ["git", "checkout", "--", str(VERSION_PROPS_REL), str(CHANGELOG_REL)],
                cwd=root, check=False,
            )
        raise
    finally:
        os.close(fd)


# ---------- Delegation + publish phase (invoking host) ----------

def github_max_version() -> int:
    res = subprocess.run(
        ["gh", "release", "list", "--repo", PUBLIC_REPO, "--json", "tagName"],
        capture_output=True, text=True, check=False,
    )
    if res.returncode != 0:
        return 0
    best = 0
    for entry in json.loads(res.stdout or "[]"):
        if m := re.fullmatch(r"v(\d+)", entry.get("tagName", "")):
            best = max(best, int(m.group(1)))
    return best


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", type=int, default=None,
                        help="explicit versionCode override")
    parser.add_argument("--forge", default="~/code/forge",
                        help="Forge checkout used for sops API auth")
    parser.add_argument("--github-max", type=int, default=0,
                        help="(internal) highest GitHub Release version")
    parser.add_argument("--build-host", action="store_true",
                        help="(internal) run the build phase here")
    args = parser.parse_args()

    if args.build_host:
        return build_phase(args)

    # Delegating/publishing invocation.
    gh_max = github_max_version()
    branch = run(
        ["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=REPO_ROOT, capture=True
    ).stdout.strip()
    dirty = run(["git", "status", "--porcelain"], cwd=REPO_ROOT, capture=True).stdout.strip()
    if dirty:
        sys.exit("error: working tree is dirty — commit before releasing")
    run(["git", "push", "-q", "origin", f"HEAD:refs/heads/{branch}"], cwd=REPO_ROOT)

    remote = (
        f"cd {BUILDS_CLONE} && git fetch -q origin && "
        f"git checkout -q -B {branch} origin/{branch} && "
        f"python3 scripts/release.py --build-host --github-max {gh_max} "
        f"--forge {args.forge}"
        + (f" --version {args.version}" if args.version else "")
    )
    print(f"==> delegating build to {BUILD_HOST}:{BUILDS_CLONE} (branch {branch})")
    res = subprocess.run(["ssh", BUILD_HOST, remote], capture_output=True, text=True)
    print(res.stdout)
    if res.returncode != 0:
        print(res.stderr, file=sys.stderr)
        sys.exit("error: build phase failed on the build host")
    m = re.search(r"RELEASE_BUILT version=(\d+) apk=(\S+)", res.stdout)
    if not m:
        sys.exit("error: build phase did not report a built APK")
    new_version, remote_apk = int(m.group(1)), m.group(2)

    # The metadata commit is pushed; refresh this checkout for the notes.
    run(["git", "pull", "-q", "--ff-only", "origin", branch], cwd=REPO_ROOT)
    notes = top_changelog_entry(REPO_ROOT)
    check_entry_paths(REPO_ROOT, notes)

    with tempfile.TemporaryDirectory() as td:
        asset = Path(td) / f"{APP}-v{new_version}.apk"
        run(["scp", "-q", f"{BUILD_HOST}:{remote_apk}", str(asset)])
        notes_file = Path(td) / "notes.md"
        notes_file.write_text(notes)
        out = run(
            ["gh", "release", "create", f"v{new_version}", "--repo", PUBLIC_REPO,
             "--title", f"Audio Preamp v{new_version}",
             "--notes-file", str(notes_file), str(asset)],
            capture=True,
        )
        print(f"==> GitHub Release v{new_version} created: {out.stdout.strip()}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
