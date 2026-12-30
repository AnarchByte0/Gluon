#!/usr/bin/env python3
"""Head-to-head live MC 26.4.1 headless server test & benchmark: Vanilla vs Fabric + Gluon."""

from __future__ import annotations

import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import threading
import time
import urllib.request
import zipfile

REPO = pathlib.Path(__file__).resolve().parent.parent
CACHE = REPO / ".cache" / "gluon-java-deps"
BENCH_ROOT = REPO / "mod" / "build" / "bench"
MR_VERSION_JSON = pathlib.Path(
    r"C:\Users\maksi\AppData\Roaming\ModrinthApp\meta\versions\26.4.1-0.20.1\26.4.1-0.20.1.json"
)
FABRIC_META_URL = "https://meta.fabricmc.net/v2/versions/loader/26.4.1/0.20.1"
FABRIC_SERVER_URL = "https://meta.fabricmc.net/v2/versions/loader/26.4.1/0.20.1/1.1.0/server/jar"
USER_AGENT = "Gluon-Bench/0.1.0"


def download(url: str, dest: pathlib.Path) -> pathlib.Path:
    if dest.exists() and dest.stat().st_size > 0:
        return dest
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + ".part")
    print(f"[dl] {dest.name} ...")
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=180) as r, tmp.open("wb") as f:
        shutil.copyfileobj(r, f)
    tmp.replace(dest)
    return dest


def get_heap_used_mb(pid: int) -> float | None:
    try:
        out = subprocess.check_output(
            ["jcmd", str(pid), "GC.heap_info"],
            text=True,
            stderr=subprocess.DEVNULL,
            timeout=10,
        )
        m = re.search(r"garbage-first heap.*?used\s+(\d+)([KM])", out, re.IGNORECASE)
        if not m:
            m = re.search(r"\bused\s+(\d+)([KM])\b", out, re.IGNORECASE)
        if m:
            val = float(m.group(1))
            unit = m.group(2).upper()
            return val / 1024.0 if unit == "K" else val
    except Exception:
        pass
    return None


def get_rss_mb(pid: int) -> float:
    try:
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-Command", f"(Get-Process -Id {pid}).WorkingSet64"],
            text=True,
            stderr=subprocess.DEVNULL,
        ).strip()
        return int(out) / (1024.0 * 1024.0)
    except Exception:
        return 0.0


def write_server_cfg(server_dir: pathlib.Path, port: int, view_distance: int = 12) -> None:
    server_dir.mkdir(parents=True, exist_ok=True)
    (server_dir / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (server_dir / "server.properties").write_text(
        "\n".join([
            "level-name=world",
            "level-seed=123456789",
            "online-mode=false",
            f"view-distance={view_distance}",
            "simulation-distance=8",
            f"server-port={port}",
            "enable-rcon=false",
            "spawn-protection=0",
            "allow-flight=true",
            "motd=GluonBench",
            "",
        ]),
        encoding="utf-8",
    )


def ensure_server_jars() -> tuple[pathlib.Path, pathlib.Path]:
    meta = json.loads(MR_VERSION_JSON.read_text(encoding="utf-8"))
    server_url = meta["downloads"]["server"]["url"]
    vanilla_jar = download(server_url, CACHE / "mojang" / "minecraft-26.4.1-server.jar")

    # Resolve latest Fabric server launcher jar URL cleanly via meta API.
    fabric_jar = CACHE / "fabric" / "fabric-server-launch-26.4.1-0.20.1.jar"
    if not fabric_jar.exists():
        req = urllib.request.Request(
            "https://meta.fabricmc.net/v2/versions/installer",
            headers={"User-Agent": USER_AGENT},
        )
        with urllib.request.urlopen(req, timeout=30) as r:
            installers = json.loads(r.read().decode("utf-8"))
        stable = next((i["version"] for i in installers if i.get("stable")), installers[0]["version"])
        url = f"https://meta.fabricmc.net/v2/versions/loader/26.4.1/0.20.1/{stable}/server/jar"
        download(url, fabric_jar)
    return vanilla_jar, fabric_jar


def run_server(
    label: str,
    cwd: pathlib.Path,
    jar_path: pathlib.Path,
    wait_after_done_s: int,
    commands_after_done: list[tuple[int, str]] | None = None,
    port: int = 25591,
) -> dict:
    cmd = [
        "java",
        "-Xms512M",
        "-Xmx2G",
        "-XX:+UseCompactObjectHeaders",
        "--enable-native-access=ALL-UNNAMED",
        "-jar",
        str(jar_path),
        "nogui",
    ]
    print(f"\n=== [{label}] starting ===")
    t0 = time.perf_counter()
    proc = subprocess.Popen(
        cmd,
        cwd=str(cwd),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )

    lines: list[str] = []
    done_event = threading.Event()
    done_time: list[float] = []
    done_reported: list[str] = []
    mixin_errors: list[str] = []
    gluon_lines: list[str] = []

    def reader() -> None:
        assert proc.stdout is not None
        for line in proc.stdout:
            s = line.rstrip("\r\n")
            lines.append(s)
            if "Done (" in s and not done_event.is_set():
                done_time.append(time.perf_counter() - t0)
                m = re.search(r"Done \(([^)]+)\)", s)
                done_reported.append(m.group(1) if m else "?")
                done_event.set()
            if "[Gluon]" in s:
                gluon_lines.append(s)
                print(f"  {s}")
            if any(k in s for k in ("MixinApplyError", "InvalidInjectionException", "MixinPrepareError", "Critical injection failure", "Exception in thread")):
                mixin_errors.append(s)
                print(f"  [ERR] {s}")

    t = threading.Thread(target=reader, daemon=True)
    t.start()

    ok = done_event.wait(timeout=180)
    if not ok:
        print(f"[{label}] TIMEOUT waiting for Done! Last 25 lines:")
        for l in lines[-25:]:
            print(" ", l)
        proc.kill()
        return {"ok": False, "label": label, "lines": lines[-40:], "mixin_errors": mixin_errors}

    print(f"[{label}] Ready in {done_time[0]:.2f}s (server reported {done_reported[0]})")

    def send(c: str) -> None:
        if proc.stdin and proc.poll() is None:
            try:
                proc.stdin.write(c + "\n")
                proc.stdin.flush()
            except Exception:
                pass

    rss_samples: list[float] = []
    elapsed = 0
    sent_indices: set[int] = set()
    cmds = commands_after_done or []
    while elapsed <= wait_after_done_s and proc.poll() is None:
        for idx, (at_s, c) in enumerate(cmds):
            if idx not in sent_indices and elapsed >= at_s:
                print(f"[{label}] +{elapsed}s > {c}")
                send(c)
                sent_indices.add(idx)
        rss = get_rss_mb(proc.pid)
        if rss > 0:
            rss_samples.append(rss)
        time.sleep(1)
        elapsed += 1

    rss_final = get_rss_mb(proc.pid)
    rss_peak = max(rss_samples, default=rss_final)
    try:
        subprocess.run(["jcmd", str(proc.pid), "GC.run"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        time.sleep(1.5)
    except Exception:
        pass
    heap_used_mb = get_heap_used_mb(proc.pid)
    heap_str = f", live_heap={heap_used_mb:.1f} MB" if heap_used_mb is not None else ""
    print(f"[{label}] RSS final={rss_final:.1f} MB, peak={rss_peak:.1f} MB{heap_str}")

    send("save-all")
    time.sleep(2)
    send("stop")
    try:
        proc.wait(timeout=60)
    except subprocess.TimeoutExpired:
        proc.kill()
    t.join(timeout=5)

    return {
        "ok": True,
        "label": label,
        "wall_to_done_s": done_time[0],
        "server_done": done_reported[0],
        "rss_final_mb": rss_final,
        "rss_peak_mb": rss_peak,
        "heap_used_mb": heap_used_mb,
        "gluon_lines": gluon_lines,
        "mixin_errors": mixin_errors,
    }


def main() -> None:
    large = "--large" in sys.argv
    view_dist = 16 if large else 12
    wait_s = 50 if large else 46
    cold_wait_s = 35 if large else 15
    cold_cmds = (
        [
            (1, "forceload add -160 -160 160 160"),
            (10, "forceload add 176 -160 320 160"),
            (18, "forceload add -160 176 160 320"),
            (25, "forceload add 176 176 320 320"),
        ]
        if large
        else [
            (1, "forceload add -96 -96 96 96"),
            (6, "forceload add 112 -96 208 96"),
        ]
    )
    vanilla_jar, fabric_jar = ensure_server_jars()
    print(f"[jars] vanilla={vanilla_jar.name}, fabric={fabric_jar.name}, mode={'LARGE' if large else 'STANDARD'}")

    vanilla_dir = BENCH_ROOT / "vanilla"
    gluon_dir = BENCH_ROOT / "gluon"
    if BENCH_ROOT.exists():
        shutil.rmtree(BENCH_ROOT)

    write_server_cfg(vanilla_dir, 25591, view_dist)
    # Run 1: Vanilla cold world gen + force load area
    r1 = run_server(
        "Vanilla Cold Gen",
        vanilla_dir,
        vanilla_jar,
        wait_after_done_s=cold_wait_s,
        commands_after_done=cold_cmds,
    )
    if not r1["ok"]:
        raise SystemExit(1)

    # Run 2: Vanilla warm load of the generated world
    r2 = run_server(
        "Vanilla Warm Load",
        vanilla_dir,
        vanilla_jar,
        wait_after_done_s=wait_s,
    )
    if not r2["ok"]:
        raise SystemExit(1)

    # Copy exact generated world to Fabric Only (no Gluon) baseline
    fabric_only_dir = BENCH_ROOT / "fabric_only"
    write_server_cfg(fabric_only_dir, 25593, view_dist)
    shutil.copytree(vanilla_dir / "world", fabric_only_dir / "world")
    fo_mods = fabric_only_dir / "mods"
    fo_mods.mkdir(parents=True, exist_ok=True)
    shutil.copy2(CACHE / "fabric" / "fabric-api-0.170.1+26.4.1.jar", fo_mods)

    r_fo = run_server(
        "Fabric Only Warm Load",
        fabric_only_dir,
        fabric_jar,
        wait_after_done_s=wait_s,
    )
    if not r_fo["ok"]:
        raise SystemExit(1)

    # Copy exact generated world to Fabric + Gluon dir
    write_server_cfg(gluon_dir, 25592, view_dist)
    shutil.copytree(vanilla_dir / "world", gluon_dir / "world")
    mods_dir = gluon_dir / "mods"
    mods_dir.mkdir(parents=True, exist_ok=True)
    gluon_jars = sorted((REPO / "mod" / "build" / "libs").glob("gluon-*.jar"))
    if not gluon_jars:
        raise RuntimeError("No gluon-*.jar found in mod/build/libs")
    shutil.copy2(gluon_jars[-1], mods_dir)
    shutil.copy2(CACHE / "fabric" / "fabric-api-0.170.1+26.4.1.jar", mods_dir)

    # Run 4: Fabric 26.4.1 + Gluon (warm load + sweep + cold promotion verification)
    r3 = run_server(
        "Fabric+Gluon Warm Load",
        gluon_dir,
        fabric_jar,
        wait_after_done_s=wait_s,
        commands_after_done=[
            (1, "gluonstats"),
            (wait_s - 1, "gluonstats"),
        ],
    )

    print("\n================ SUMMARY ================")
    for r in (r1, r2, r_fo, r3):
        hu = r.get("heap_used_mb")
        heap_col = f"{hu:.1f} MB" if hu is not None else "n/a"
        print(
            f"{r['label']:24s} | ok={r['ok']} | wall={r.get('wall_to_done_s', -1):.2f}s "
            f"| done={r.get('server_done', '?')} | rss={r.get('rss_final_mb', 0):.1f} MB "
            f"| peak={r.get('rss_peak_mb', 0):.1f} MB | heap={heap_col} | mixin_errs={len(r.get('mixin_errors', []))}"
        )
    if r3.get("gluon_lines"):
        print("\n[Gluon stats output]")
        for gl in r3["gluon_lines"]:
            print(" ", gl)
    if r3.get("mixin_errors"):
        print("\n[Gluon/Mixin errors]")
        for err in r3["mixin_errors"]:
            print(" ", err)
        raise SystemExit(2)


if __name__ == "__main__":
    main()
