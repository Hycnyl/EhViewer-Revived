#!/usr/bin/env python3
"""Seed a real 1.17.32 install, then check its data under the signed upgrade."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import zipfile

PACKAGE = "moe.hycnyl.ehviewer"
COMPONENT = "com.ehviewer.upgradefixture/.UpgradeProbe"
TOKEN = "abcdef1234"
PAGE_TOKEN = "0123456789"
PROBE = Path(__file__).with_name("upgrade_fixture")
PNG = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aTXsAAAAASUVORK5CYII=")


def cbor(value):
    def header(kind, size):
        if size < 24:
            return bytes([kind << 5 | size])
        for extra, width in [(24, 1), (25, 2), (26, 4), (27, 8)]:
            if size < 1 << (8 * width):
                return bytes([kind << 5 | extra]) + size.to_bytes(width, "big")
        raise OverflowError(size)

    if isinstance(value, int):
        return header(0, value) if value >= 0 else header(1, -1 - value)
    if isinstance(value, str):
        data = value.encode()
        return header(3, len(data)) + data
    return header(5, len(value)) + b"".join(cbor(k) + cbor(v) for k, v in value.items())


def preference_entry(key, value):
    def varint(number):
        data = bytearray()
        while number >= 128:
            data.append((number & 127) | 128)
            number >>= 7
        return bytes(data) + bytes([number])

    def message(field, data):
        return varint(field << 3 | 2) + varint(len(data)) + data

    item = b"\x08" + bytes([value]) if isinstance(value, bool) else message(5, value.encode())
    return message(1, message(1, key.encode()) + message(2, item))


def fixture(assets):
    def put(path, data):
        out = assets / path
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(data)

    metadata = [
        (420001, "Loose", 600, 3, 0),
        (420002, "Complete CBZ", 2, 3, 0),
        (420003, "Pending CBZ", 4, 0, 2),
        (420004, "Rescued", 0, 0, 0),
        (420005, "Legacy text", 3, 0, 0),
        (420006, "Coil metadata only", 3, 0, 0),
    ]
    sql = ["INSERT INTO DOWNLOAD_LABELS (LABEL,POSITION) VALUES ('Upgrade fixtures',0)"]
    checks = [
        ["PRAGMA user_version", "23"],
        ["SELECT LABEL FROM DOWNLOAD_LABELS WHERE LABEL='Upgrade fixtures'", "Upgrade fixtures"],
        ["SELECT PAGE FROM PROGRESS WHERE GID=420001", "17"],
        ["SELECT TIME FROM LOCAL_FAVORITES WHERE GID=420001", "1550000000"],
        ["SELECT TIME FROM HISTORY WHERE GID=420001", "1550000000"],
    ]
    paths = {}
    for gid, title, pages, state, legacy in metadata:
        dirname = f"{gid}-Fixture"
        paths[gid] = f"tree/{dirname}"
        sql += [
            f"INSERT INTO GALLERIES (GID,TOKEN,TITLE,CATEGORY,RATING,PAGES,FAVORITE_SLOT) VALUES ({gid},'{TOKEN}','{title}',16,0,{pages},-1)",
            f"INSERT INTO DOWNLOADS (GID,STATE,LEGACY,TIME,LABEL) VALUES ({gid},{state},{legacy},1550000000,'Upgrade fixtures')",
            f"INSERT INTO DOWNLOAD_DIRNAME (GID,DIRNAME) VALUES ({gid},'{dirname}')",
        ]
        checks += [
            [f"SELECT TOKEN || ':' || PAGES FROM GALLERIES WHERE GID={gid}", f"{TOKEN}:{pages}"],
            [f"SELECT STATE || ':' || LEGACY || ':' || LABEL FROM DOWNLOADS WHERE GID={gid}", f"{state}:{legacy}:Upgrade fixtures"],
            [f"SELECT DIRNAME FROM DOWNLOAD_DIRNAME WHERE GID={gid}", dirname],
        ]
        put(f"{paths[gid]}/ComicInfo.xml",
            (f"<ComicInfo><Title>{title}</Title><PageCount>{pages}</PageCount>"
             f"<Web>https://e-hentai.org/g/{gid}/{TOKEN}/</Web></ComicInfo>").encode())
    sql += [
        "INSERT INTO PROGRESS (GID,PAGE) VALUES (420001,17)",
        "INSERT INTO LOCAL_FAVORITES (GID,TIME) VALUES (420001,1550000000)",
        "INSERT INTO HISTORY (GID,TIME) VALUES (420001,1550000000)",
    ]

    for gid, pages in [(420001, 600), (420002, 2), (420003, 4), (420004, 0)]:
        info = {"gid": gid, "token": TOKEN, "pages": pages, "pTokenMap": {0: PAGE_TOKEN}}
        if gid == 420004:
            info["cachedPageCount"] = 650
        put(f"{paths[gid]}/.ehviewer", cbor(info))
    put(f"{paths[420005]}/.ehviewer", f"VERSION 2\n0\n420005\n{TOKEN}\n0\n1\n40\n3\n0 {PAGE_TOKEN}\n".encode())
    for gid, names in [(420001, ("00000001.png", "00000018.png")), (420004, ("00000001.png", "00000650.png")), (420005, ("00000001.png",))]:
        for name in names:
            put(f"{paths[gid]}/{name}", PNG)
    with zipfile.ZipFile(assets / paths[420002] / "420002.cbz", "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("00000001.png", PNG)
        archive.writestr("00000002.png", PNG)
        archive.writestr("ComicInfo.xml", (assets / paths[420002] / "ComicInfo.xml").read_bytes())
    put("external-temp/420003/00000002.png", PNG)
    cache_key = hashlib.sha256(b"420006").hexdigest()
    cached = cbor({"gid": 420006, "token": TOKEN, "pages": 3, "pTokenMap": {0: PAGE_TOKEN}})
    put(f"disk-cache/{cache_key}.0", b"")
    put(f"disk-cache/{cache_key}.1", cached)
    put("disk-cache/journal", f"libcore.io.DiskLruCache\n1\n1\n2\n\nCLEAN {cache_key} 0 {len(cached)}\n".encode())
    put("tree/probe.bin", b"\x00")

    prefs = {
        "save_as_cbz": True,
        "show_reading_progress": True,
        "show_jpn_title": True,
        "image_scheme": "content",
        "image_authority": "com.ehviewer.upgradefixture.documents",
        "image_path": "/tree/root/document/root",
    }
    entries = {key: preference_entry(key, value) for key, value in prefs.items()}
    put("settings.pb", b"".join(entries.values()))
    for key, entry in entries.items():
        put(f"setting-entries/{key}", entry)
    saf = [str(f.relative_to(assets / "tree")) for f in sorted((assets / "tree").rglob("*"))
           if f.is_file() and f.name != "probe.bin"]
    private = [f"disk-cache/{cache_key}.0", f"disk-cache/{cache_key}.1", "external-temp/420003/00000002.png"]
    put("fixture.json", json.dumps(dict(seed=sql, queries=checks, saf=saf, private=private)).encode())


def build(vault, output):
    sdk = Path(os.environ["ANDROID_HOME"])
    tools = sdk / "build-tools/36.0.0"
    platform = sdk / "platforms/android-33/android.jar"
    output.mkdir(parents=True, exist_ok=False)
    assets, classes, dex = (output / name for name in ("assets", "classes", "dex"))
    for directory in (assets, classes, dex):
        directory.mkdir()
    fixture(assets)
    unsigned = output / "unsigned.apk"
    subprocess.run([tools / "aapt2", "link", "-I", platform, "--manifest", PROBE / "AndroidManifest.xml",
                    "-o", unsigned], check=True)
    subprocess.run(["javac", "-source", "8", "-target", "8", "-classpath", platform,
                    "-d", classes, PROBE / "UpgradeProbe.java"], check=True)
    subprocess.run([tools / "d8", "--min-api", "26", "--lib", platform, "--output", dex,
                    *sorted(classes.rglob("*.class"))], check=True)
    with zipfile.ZipFile(unsigned, "a") as bundle:
        bundle.write(dex / "classes.dex", "classes.dex")
        for path in sorted(assets.rglob("*")):
            if path.is_file():
                bundle.write(path, "assets/" + path.relative_to(assets).as_posix())
    aligned = output / "aligned.apk"
    subprocess.run([tools / "zipalign", "-f", "4", unsigned, aligned], check=True)
    credentials = json.loads((vault / "credentials.json").read_text())
    env = dict(os.environ, UPGRADE_FIXTURE_STORE=credentials["storePassword"],
               UPGRADE_FIXTURE_KEY=credentials.get("keyPassword", credentials["storePassword"]))
    subprocess.run([tools / "apksigner", "sign", "--ks", vault / "release.p12",
                    "--ks-key-alias", credentials["keyAlias"], "--ks-pass", "env:UPGRADE_FIXTURE_STORE",
                    "--key-pass", "env:UPGRADE_FIXTURE_KEY", "--out", output / "fixture.apk", aligned],
                   env=env, check=True)


def run(old, new, probe, report, new_version):
    report.mkdir(parents=True, exist_ok=True)

    def adb(*args):
        return subprocess.run(["adb", *map(str, args)], check=True, capture_output=True, text=True, timeout=100).stdout

    def inspect(phase, version):
        adb("shell", "am", "force-stop", PACKAGE)
        log = adb("shell", "am", "instrument", "-w", "-e", "phase", phase, "-e", "version", version, COMPONENT)
        (report / f"{version}-{phase}.txt").write_text(log)
        print(log, flush=True)
        assert "fixture_pass=" in log and "fixture_error=" not in log and "INSTRUMENTATION_CODE: -1" in log

    try:
        adb("shell", "svc", "wifi", "disable")
        adb("shell", "svc", "data", "disable")
        assert "Success" in adb("install", "-t", probe)
        assert "Success" in adb("install", old)
        inspect("seed", "1.17.32")
        inspect("verify", "1.17.32")
        assert "Success" in adb("install", "-r", new)
        inspect("verify", new_version)
        print(f"PASS: signed 1.17.32 -> signed {new_version} with actual Room, SAF and download data", flush=True)
    finally:
        (report / "logcat.txt").write_text(adb("logcat", "-d", "-t", "2000"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    package = actions.add_parser("build")
    package.add_argument("--vault", type=Path, required=True)
    package.add_argument("--output", type=Path, required=True)
    verify = actions.add_parser("run")
    for flag in ("old", "new", "probe", "report"):
        verify.add_argument("--" + flag, type=Path, required=True)
    verify.add_argument("--new-version", default="1.17.35")
    args = parser.parse_args()
    if args.action == "build":
        build(args.vault, args.output)
    else:
        run(args.old, args.new, args.probe, args.report, args.new_version)
