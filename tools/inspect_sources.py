"""Read-only inspector for SaGEKI APK metadata/DEX bridges and rainbow-mu3io.dll."""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import struct
import zipfile


def inspect_apk(apk_path: Path) -> None:
    """Inspect a SaGEKI APK in read-only mode."""
    print(f"=== Inspecting APK (read-only): {apk_path} ===")
    with apk_path.open("rb") as fh, zipfile.ZipFile(fh, "r") as zf:
        names = zf.namelist()
        print(f"Total archive entries: {len(names)}")
        native_libs = sorted(n for n in names if n.startswith("lib/") and n.endswith(".so"))
        print("Native libraries:")
        for lib in native_libs:
            print(f"  - {lib} ({zf.getinfo(lib).file_size} bytes)")

        if "AndroidManifest.xml" in names:
            manifest_raw = zf.read("AndroidManifest.xml")
            utf16 = manifest_raw.decode("utf-16le", errors="ignore")
            features = sorted(
                set(re.findall(r"android\.(?:hardware|permission)\.[A-Za-z0-9_.]+", utf16))
            )
            print("Manifest features/permissions (UTF-16 strings):")
            for item in features:
                print(f"  - {item}")

        dex_entries = sorted(n for n in names if n.endswith(".dex"))
        for dex_name in dex_entries:
            dex_bytes = zf.read(dex_name)
            dex_ascii = dex_bytes.decode("ascii", errors="ignore")
            bridges = sorted(
                set(re.findall(r"Ljp/anontokyo/[A-Za-z0-9_/$]+;", dex_ascii))
            )
            print(f"{dex_name} jp.anontokyo classes ({len(bridges)}):")
            for cls in bridges:
                print(f"  - {cls}")

        meta_name = "assets/bin/Data/Managed/Metadata/global-metadata.dat"
        if meta_name in names:
            gm = zf.read(meta_name)
            parts = [
                p.decode("utf-8", errors="ignore")
                for p in gm.split(b"\x00")
                if p
            ]
            mageki_syms = sorted(
                set(
                    p
                    for p in parts
                    if 3 <= len(p) <= 90 and "mageki" in p.lower()
                )
            )
            print(f"IL2CPP metadata Mageki symbols ({len(mageki_syms)}):")
            for sym in mageki_syms[:60]:
                print(f"  - {sym}")


def _rva_to_offset(rva: int, sections: list[tuple[str, int, int, int, int]]) -> int | None:
    for _, va, vsz, roff, rsz in sections:
        if va <= rva < va + max(vsz, rsz):
            return roff + (rva - va)
    return None


def inspect_dll(dll_path: Path) -> None:
    """Inspect rainbow-mu3io.dll PE exports and VID 0x0CA3 references in read-only mode."""
    print(f"=== Inspecting DLL (read-only): {dll_path} ===")
    with dll_path.open("rb") as fh:
        data = fh.read()

    if data[:2] != b"MZ":
        raise ValueError("Not a valid PE/MZ binary")

    e_lfanew = struct.unpack_from("<I", data, 0x3C)[0]
    sig, machine, num_sec = struct.unpack_from("<IHH", data, e_lfanew)
    if sig != 0x00004550:
        raise ValueError("Missing PE signature")

    opt_size = struct.unpack_from("<H", data, e_lfanew + 20)[0]
    opt_off = e_lfanew + 24
    magic = struct.unpack_from("<H", data, opt_off)[0]
    print(f"PE magic=0x{magic:04X}, machine=0x{machine:04X}, sections={num_sec}")

    sec_off = opt_off + opt_size
    sections: list[tuple[str, int, int, int, int]] = []
    for i in range(num_sec):
        entry = data[sec_off + i * 40 : sec_off + (i + 1) * 40]
        name = entry[:8].rstrip(b"\x00").decode("ascii", errors="ignore")
        vsz, va, rsz, roff = struct.unpack_from("<IIII", entry, 8)
        sections.append((name, va, vsz, roff, rsz))

    data_dir_off = opt_off + (112 if magic == 0x20B else 96)
    exp_rva, _ = struct.unpack_from("<II", data, data_dir_off)
    if exp_rva:
        eo = _rva_to_offset(exp_rva, sections)
        if eo is not None:
            _, num_names, addr_funcs, addr_names, addr_ords = struct.unpack_from(
                "<IIIII", data, eo + 20
            )
            print(f"Exports ({num_names}):")
            for i in range(num_names):
                nrva = struct.unpack_from("<I", data, _rva_to_offset(addr_names, sections) + i * 4)[0]
                no = _rva_to_offset(nrva, sections)
                name = data[no : data.find(b"\x00", no)].decode("ascii", errors="ignore")
                ord_idx = struct.unpack_from("<H", data, _rva_to_offset(addr_ords, sections) + i * 2)[0]
                frva = struct.unpack_from("<I", data, _rva_to_offset(addr_funcs, sections) + ord_idx * 4)[0]
                print(f"  - {name} (RVA 0x{frva:04X})")

    vid_offsets = []
    pos = 0
    while True:
        idx = data.find(b"\xa3\x0c", pos)
        if idx == -1:
            break
        vid_offsets.append(f"0x{idx:04X}")
        pos = idx + 1
    print(f"0x0CA3 (VID 3235) little-endian offsets: {vid_offsets}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read-only inspector for SaGEKI APK and rainbow-mu3io.dll")
    parser.add_argument("--apk", type=Path, help="Path to SaGEKI APK file (opened read-only)")
    parser.add_argument("--dll", type=Path, help="Path to rainbow-mu3io.dll (opened read-only)")
    args = parser.parse_args(argv)

    if not args.apk and not args.dll:
        parser.error("Provide at least one of --apk or --dll")

    if args.apk:
        inspect_apk(args.apk)
    if args.dll:
        inspect_dll(args.dll)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
