#!/usr/bin/env python3
"""Build unified runnable Fabric + NeoForge Gluon JAR for Minecraft 26.4.1+."""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import platform
import re
import shutil
import subprocess
import time
import urllib.error
import urllib.request
import zipfile

USER_AGENT = "Gluon-CI/0.1.0"
FABRIC_LOADER_VERSION = "0.20.1"
MOJANG_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
FABRIC_MAVEN = "https://maven.fabricmc.net"
FABRIC_API_META_URL = f"{FABRIC_MAVEN}/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml"
SPONGE_MIXIN_META_URL = f"{FABRIC_MAVEN}/net/fabricmc/sponge-mixin/maven-metadata.xml"

NEOFORGE_UNIVERSAL_URL = (
    "https://maven.neoforged.net/releases/net/neoforged/neoforge/"
    "26.4.1.7-beta/neoforge-26.4.1.7-beta-universal.jar"
)
NEOFORGE_LOADER_URL = (
    "https://maven.neoforged.net/releases/net/neoforged/fancymodloader/loader/"
    "13.0.5/loader-13.0.5.jar"
)
NEOFORGE_BUS_URL = (
    "https://maven.neoforged.net/releases/net/neoforged/bus/"
    "8.0.5/bus-8.0.5.jar"
)
NEOFORGE_MERGETOOL_API_URL = (
    "https://maven.neoforged.net/releases/net/neoforged/mergetool/"
    "2.0.0/mergetool-2.0.0-api.jar"
)
JETBRAINS_ANNOTATIONS_URL = "https://repo1.maven.org/maven2/org/jetbrains/annotations/26.0.2/annotations-26.0.2.jar"


def detect_platform_id() -> str:
    sys_name = platform.system().lower()
    machine = platform.machine().lower()
    if sys_name.startswith("win"):
        os_part = "windows"
    elif sys_name == "darwin":
        os_part = "macos"
    else:
        os_part = "linux"
    arch_part = "aarch64" if machine in ("arm64", "aarch64") else "x86_64"
    return f"{os_part}-{arch_part}"


def fetch_text(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=60) as resp:
        return resp.read().decode("utf-8")


def fetch_json(url: str) -> object:
    return json.loads(fetch_text(url))


def download_file(url: str, dest: pathlib.Path) -> pathlib.Path:
    if dest.exists() and dest.stat().st_size > 0:
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    for attempt in range(4):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=120) as resp, tmp.open("wb") as f:
                shutil.copyfileobj(resp, f)
            tmp.replace(dest)
            return dest
        except (urllib.error.HTTPError, urllib.error.URLError) as e:
            if attempt < 3:
                wait = 2 ** (attempt + 1)
                print(f"[deps] retry {url} in {wait}s ({e})")
                time.sleep(wait)
                continue
            raise
    return dest


def resolve_fabric_api_version(mc_version: str) -> str:
    xml = fetch_text(FABRIC_API_META_URL)
    versions = re.findall(r"<version>([^<]+)</version>", xml)
    matching = [v for v in versions if v.endswith(f"+{mc_version}")]
    if not matching:
        mm = ".".join(mc_version.split(".")[:2])
        matching = [v for v in versions if v.endswith(f"+{mm}")]
    if not matching:
        raise RuntimeError(f"Could not find Fabric API version for Minecraft {mc_version}")
    return matching[-1]


def fetch_sponge_mixin(cache_dir: pathlib.Path) -> pathlib.Path:
    mixin_dir = cache_dir / "mixin"
    existing = sorted(mixin_dir.glob("sponge-mixin-*.jar")) if mixin_dir.exists() else []
    if existing:
        return existing[-1]
    xml = fetch_text(SPONGE_MIXIN_META_URL)
    m = re.search(r"<release>([^<]+)</release>", xml)
    if m:
        ver = m.group(1).strip()
    else:
        versions = re.findall(r"<version>([^<]+)</version>", xml)
        if not versions:
            raise RuntimeError("Could not resolve sponge-mixin version from Fabric Maven")
        ver = versions[-1].strip()
    url = f"{FABRIC_MAVEN}/net/fabricmc/sponge-mixin/{ver}/sponge-mixin-{ver}.jar"
    print(f"[deps] sponge-mixin={ver}")
    return download_file(url, mixin_dir / f"sponge-mixin-{ver}.jar")


def fetch_minecraft_and_libs(mc_version: str, cache_dir: pathlib.Path) -> tuple[pathlib.Path, list[pathlib.Path]]:
    manifest = fetch_json(MOJANG_MANIFEST)
    assert isinstance(manifest, dict)
    entry = next((v for v in manifest["versions"] if v["id"] == mc_version), None)
    if entry is None:
        raise RuntimeError(f"Minecraft version '{mc_version}' not found in Mojang manifest")

    meta_path = cache_dir / "mojang" / f"{mc_version}.json"
    if not meta_path.exists():
        meta_path.parent.mkdir(parents=True, exist_ok=True)
        meta_path.write_text(json.dumps(fetch_json(entry["url"])), encoding="utf-8")
    meta = json.loads(meta_path.read_text(encoding="utf-8"))

    client_jar = download_file(
        meta["downloads"]["client"]["url"],
        cache_dir / "mojang" / f"minecraft-{mc_version}-client.jar",
    )

    lib_jars: list[pathlib.Path] = []
    for lib in meta.get("libraries", []):
        artifact = (lib.get("downloads") or {}).get("artifact")
        if not artifact or not artifact.get("url") or not artifact.get("path"):
            continue
        path_str = artifact["path"]
        if "-natives-" in path_str:
            continue
        lib_jars.append(download_file(artifact["url"], cache_dir / "libraries" / path_str))
    return client_jar, lib_jars


def fetch_fabric_deps(fabric_api_version: str, cache_dir: pathlib.Path) -> tuple[pathlib.Path, list[pathlib.Path]]:
    loader_jar = download_file(
        f"{FABRIC_MAVEN}/net/fabricmc/fabric-loader/{FABRIC_LOADER_VERSION}/fabric-loader-{FABRIC_LOADER_VERSION}.jar",
        cache_dir / "fabric" / f"fabric-loader-{FABRIC_LOADER_VERSION}.jar",
    )
    fapi_jar = download_file(
        f"{FABRIC_MAVEN}/net/fabricmc/fabric-api/fabric-api/{fabric_api_version}/fabric-api-{fabric_api_version}.jar",
        cache_dir / "fabric" / f"fabric-api-{fabric_api_version}.jar",
    )
    nested_dir = cache_dir / "fabric" / f"fapi-nested-{fabric_api_version}"
    nested_jars: list[pathlib.Path] = []
    if nested_dir.exists() and any(nested_dir.glob("*.jar")):
        nested_jars = sorted(nested_dir.glob("*.jar"))
    else:
        nested_dir.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(fapi_jar, "r") as zf:
            for name in zf.namelist():
                if name.startswith("META-INF/jars/") and name.endswith(".jar"):
                    out_file = nested_dir / pathlib.PurePosixPath(name).name
                    with zf.open(name) as src, out_file.open("wb") as dst:
                        shutil.copyfileobj(src, dst)
                    nested_jars.append(out_file)
    return loader_jar, [fapi_jar, *nested_jars]


def fetch_neoforge_deps(cache_dir: pathlib.Path) -> list[pathlib.Path]:
    srv = cache_dir / "neoforge"
    return [
        download_file(NEOFORGE_UNIVERSAL_URL, srv / "neoforge-26.4.1.7-beta-universal.jar"),
        download_file(NEOFORGE_LOADER_URL, srv / "fml-loader-13.0.5.jar"),
        download_file(NEOFORGE_BUS_URL, srv / "neoforge-bus-8.0.5.jar"),
        download_file(NEOFORGE_MERGETOOL_API_URL, srv / "mergetool-2.0.0-api.jar"),
        download_file(JETBRAINS_ANNOTATIONS_URL, srv / "annotations-26.0.2.jar"),
    ]


def run_javac(
    label: str,
    sources: list[pathlib.Path],
    out_dir: pathlib.Path,
    classpath: list[pathlib.Path],
    work_dir: pathlib.Path,
) -> None:
    if not sources:
        raise RuntimeError(f"No Java sources found for {label}")
    out_dir.mkdir(parents=True, exist_ok=True)
    args_file = work_dir / f"javac-{label}.args"
    lines = ["--release", "25", "-encoding", "UTF-8"]
    if classpath:
        cp_str = os.pathsep.join(str(p).replace("\\", "/") for p in classpath)
        lines.extend(["-cp", f'"{cp_str}"'])
    lines.extend(["-d", f'"{str(out_dir).replace(chr(92), "/")}"'])
    lines.extend(f'"{str(s).replace(chr(92), "/")}"' for s in sorted(sources))
    args_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
    subprocess.run(["javac", f"@{args_file}"], check=True)


def copy_tree(src: pathlib.Path, dst: pathlib.Path) -> None:
    for root, _, files in os.walk(src):
        rel = pathlib.Path(root).relative_to(src)
        target_dir = dst / rel
        target_dir.mkdir(parents=True, exist_ok=True)
        for fname in files:
            shutil.copy2(pathlib.Path(root) / fname, target_dir / fname)


def package_jar(stage_dir: pathlib.Path, jar_path: pathlib.Path) -> None:
    jar_path.parent.mkdir(parents=True, exist_ok=True)
    if jar_path.exists():
        jar_path.unlink()
    subprocess.run(["jar", "cf", str(jar_path), "-C", str(stage_dir), "."], check=True)


def stamp_manifests(stage_dir: pathlib.Path, full_version: str) -> None:
    fmj = stage_dir / "fabric.mod.json"
    data = json.loads(fmj.read_text(encoding="utf-8"))
    data["version"] = full_version
    fmj.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")

    toml_path = stage_dir / "META-INF" / "neoforge.mods.toml"
    text = toml_path.read_text(encoding="utf-8")
    updated, count = re.subn(r'(?m)^version\s*=\s*"[^"]*"', f'version = "{full_version}"', text, count=1)
    if count != 1:
        raise RuntimeError(f"Failed to stamp version in {toml_path}")
    toml_path.write_text(updated, encoding="utf-8")


def main() -> None:
    parser = argparse.ArgumentParser(description="Build unified runnable Gluon Fabric + NeoForge JAR")
    parser.add_argument("--version", required=True)
    parser.add_argument("--mc-version", default="26.4.1")
    parser.add_argument("--fabric-api", default="")
    parser.add_argument("--native-lib", default="", help="Optional path to compiled gluon_ffi library to embed")
    parser.add_argument("--native-platform", default="", help="Platform id for embedded native (e.g. windows-x86_64)")
    parser.add_argument("--native-dir", default="", help="Optional directory containing <platform>/<libfile> natives")
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--cache-dir", default=str(pathlib.Path(".cache") / "gluon-java-deps"))
    args = parser.parse_args()

    repo = pathlib.Path(__file__).resolve().parent.parent
    out_dir = pathlib.Path(args.out_dir).resolve()
    cache_dir = pathlib.Path(args.cache_dir).resolve()
    work_dir = repo / "mod" / "build" / f"work-{args.mc_version}"
    if work_dir.exists():
        shutil.rmtree(work_dir)
    work_dir.mkdir(parents=True, exist_ok=True)
    out_dir.mkdir(parents=True, exist_ok=True)

    fabric_api_ver = args.fabric_api or resolve_fabric_api_version(args.mc_version)
    print(f"[build] MC={args.mc_version}, Fabric API={fabric_api_ver}")

    mc_jar, lib_jars = fetch_minecraft_and_libs(args.mc_version, cache_dir)
    loader_jar, fapi_jars = fetch_fabric_deps(fabric_api_ver, cache_dir)
    mixin_jar = fetch_sponge_mixin(cache_dir)
    neoforge_jars = fetch_neoforge_deps(cache_dir)

    common_classes = work_dir / "common-classes"
    mixin_classes = work_dir / "mixin-classes"
    fabric_classes = work_dir / "fabric-classes"
    neoforge_classes = work_dir / "neoforge-classes"

    common_src = list((repo / "mod" / "common" / "src" / "main" / "java").rglob("*.java"))
    print(f"[javac] mod/common ({len(common_src)} files)...")
    run_javac("common", common_src, common_classes, [], work_dir)

    mixin_src = list((repo / "mod" / "mixins" / "src" / "main" / "java").rglob("*.java"))
    print(f"[javac] mod/mixins ({len(mixin_src)} files)...")
    run_javac("mixins", mixin_src, mixin_classes, [common_classes, mc_jar, *lib_jars, mixin_jar], work_dir)

    fabric_src = list((repo / "mod" / "fabric" / "src" / "main" / "java").rglob("*.java"))
    print(f"[javac] mod/fabric ({len(fabric_src)} files)...")
    run_javac("fabric", fabric_src, fabric_classes, [common_classes, mc_jar, *lib_jars, loader_jar, *fapi_jars], work_dir)

    neoforge_src = list((repo / "mod" / "neoforge" / "src" / "main" / "java").rglob("*.java"))
    print(f"[javac] mod/neoforge ({len(neoforge_src)} files)...")
    run_javac("neoforge", neoforge_src, neoforge_classes, [common_classes, mc_jar, *neoforge_jars, *lib_jars], work_dir)

    stage = work_dir / "stage"
    copy_tree(common_classes, stage)
    copy_tree(mixin_classes, stage)
    copy_tree(fabric_classes, stage)
    copy_tree(neoforge_classes, stage)
    copy_tree(repo / "mod" / "mixins" / "src" / "main" / "resources", stage)
    copy_tree(repo / "mod" / "fabric" / "src" / "main" / "resources", stage)
    copy_tree(repo / "mod" / "neoforge" / "src" / "main" / "resources", stage)
    full_version = f"{args.version}+mc{args.mc_version}"
    stamp_manifests(stage, full_version)

    required = [
        "fabric.mod.json",
        "META-INF/neoforge.mods.toml",
        "gluon.mixins.json",
        "dev/gluon/opt/GluonRuntime.class",
        "dev/gluon/opt/compat/GluonCompatDetector.class",
        "dev/gluon/opt/io/GluonZlibOutputStream.class",
        "dev/gluon/opt/nativeapi/GluonNative.class",
        "dev/gluon/opt/nativeapi/MemorySegmentDataInput.class",
        "dev/gluon/opt/section/GluonBitStorageDedup.class",
        "dev/gluon/opt/section/GluonSectionSweeper.class",
        "dev/gluon/opt/net/GluonCipherRegistry.class",
        "dev/gluon/opt/mixin/RegionFileStorageMixin.class",
        "dev/gluon/opt/mixin/RegionFileVersionMixin.class",
        "dev/gluon/opt/mixin/PalettedContainerMixin.class",
        "dev/gluon/opt/mixin/DataLayerMixin.class",
        "dev/gluon/opt/mixin/CompressionDecoderMixin.class",
        "dev/gluon/opt/mixin/CompressionEncoderMixin.class",
        "dev/gluon/opt/mixin/StreamCryptoUtilsMixin.class",
        "dev/gluon/opt/mixin/CipherBaseMixin.class",
        "dev/gluon/opt/fabric/GluonFabricMod.class",
        "dev/gluon/opt/fabric/GluonFabricClientMod.class",
        "dev/gluon/opt/neoforge/GluonNeoForgeMod.class",
        "dev/gluon/opt/neoforge/GluonNeoForgeClient.class",
    ]

    if args.native_dir:
        native_root = pathlib.Path(args.native_dir).resolve()
        if not native_root.is_dir():
            raise RuntimeError(f"Native directory not found: {native_root}")
        bundled_count = 0
        for plat_dir in sorted(p for p in native_root.iterdir() if p.is_dir()):
            for lib_file in sorted(p for p in plat_dir.iterdir() if p.is_file()):
                dest_rel = f"META-INF/natives/{plat_dir.name}/{lib_file.name}"
                dest = stage / dest_rel
                dest.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(lib_file, dest)
                required.append(dest_rel)
                print(f"[native] bundled {dest_rel} ({lib_file.stat().st_size:,} bytes)")
                bundled_count += 1
        if bundled_count == 0:
            raise RuntimeError(f"No native libraries found under: {native_root}")

    if args.native_lib:
        native_src = pathlib.Path(args.native_lib).resolve()
        if not native_src.is_file():
            raise RuntimeError(f"Native library not found: {native_src}")
        plat = args.native_platform or detect_platform_id()
        dest_rel = f"META-INF/natives/{plat}/{native_src.name}"
        dest = stage / dest_rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(native_src, dest)
        required.append(dest_rel)
        print(f"[native] bundled {dest_rel} ({native_src.stat().st_size:,} bytes)")

    out_jar = out_dir / f"gluon-{full_version}.jar"
    package_jar(stage, out_jar)

    with zipfile.ZipFile(out_jar, "r") as zf:
        names = set(zf.namelist())
        missing = [r for r in required if r not in names]
        if missing:
            raise RuntimeError(f"Unified JAR missing entries: {missing}")

    print(f"[ok] {out_jar.name} ({out_jar.stat().st_size:,} bytes) — unified Fabric + NeoForge runnable JAR!")
    shutil.rmtree(work_dir, ignore_errors=True)


if __name__ == "__main__":
    main()
