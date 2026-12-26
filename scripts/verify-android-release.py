#!/usr/bin/env python3
"""Проверка состава релизного APK Lipton без Android SDK и распаковки на диск."""

import argparse
import re
import struct
import zipfile
import zlib


ABI = "arm64-v8a"
LIBS = {"liblipton_native.so", "libtun2socks.so", "libxray.so"}
ASSETS = {"assets/xray/geoip.dat", "assets/xray/geosite.dat"}
PAGE = 16 * 1024
ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<II6Q")
EM_AARCH64 = 183
PT_LOAD = 1

# Проверяем имена записей, а не содержимое DEX. DebugProbesKt.bin входит в Kotlin.
QA_NAME = re.compile(
    r"(?:^|[/_.-])(?:lib)?(?:qa|debug|x86|emulator|mock|stub)(?:[/_.-]|$)"
    r"|qaX86|DesignPreviewActivity|(?:^|/)wrap\.sh$",
    re.IGNORECASE,
)


def check_elf(name, data):
    if len(data) < ELF_HEADER.size:
        raise ValueError(f"{name}: неполный заголовок ELF")
    ident, kind, machine, version, _, phoff, _, _, ehsize, stride, count, *_ = ELF_HEADER.unpack_from(data)
    if (ident[:7] != b"\x7fELF\x02\x01\x01" or machine != EM_AARCH64
            or kind not in (2, 3) or version != 1):
        raise ValueError(f"{name}: ожидается ELF64 little-endian для {ABI}")
    if (ehsize != ELF_HEADER.size or phoff < ehsize or stride != PROGRAM_HEADER.size
            or phoff + count * stride > len(data)):
        raise ValueError(f"{name}: повреждена таблица программных заголовков ELF")

    loads = 0
    for i in range(count):
        tag, _, offset, vaddr, _, filesz, memsz, align = PROGRAM_HEADER.unpack_from(data, phoff + i * stride)
        if tag != PT_LOAD:
            continue
        loads += 1
        if filesz > memsz or offset + filesz > len(data):
            raise ValueError(f"{name}: неверный размер PT_LOAD #{i}")
        if align < PAGE or align & (align - 1) or (vaddr - offset) % align:
            raise ValueError(
                f"{name}: PT_LOAD #{i} несовместим со страницами 16 КиБ "
                f"(align={align:#x}, offset={offset:#x}, vaddr={vaddr:#x})"
            )
    if not loads:
        raise ValueError(f"{name}: нет сегментов PT_LOAD")


def verify(apk):
    names = set()
    native = set()
    for entry in apk.infolist():
        name = entry.filename
        if entry.is_dir():
            continue
        if name in names:
            raise ValueError(f"Дубликат в APK: {name}")
        names.add(name)
        if QA_NAME.search(name):
            raise ValueError(f"Файл QA или отладки в релизе: {name}")
        if name.startswith("lib/") or name.lower().endswith(".so"):
            if not re.fullmatch(rf"lib/{ABI}/lib[^/]+\.so", name):
                raise ValueError(f"Недопустимый путь или ABI библиотеки: {name}")
            native.add(name)

    required = ASSETS | {f"lib/{ABI}/{lib}" for lib in LIBS}
    missing = required - names
    if missing:
        raise ValueError("В APK отсутствуют " + ", ".join(sorted(missing)))
    for name in sorted(ASSETS):
        if not apk.read(name):
            raise ValueError(f"Пустой файл: {name}")
    for name in sorted(native):
        check_elf(name, apk.read(name))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", help="путь к релизному APK")
    args = parser.parse_args()
    try:
        with zipfile.ZipFile(args.apk) as apk:
            verify(apk)
    except (OSError, ValueError, RuntimeError, EOFError, zipfile.BadZipFile, zlib.error) as exc:
        parser.exit(1, f"Ошибка проверки APK: {exc}\n")
    print(f"APK проверен: {ABI}, PT_LOAD 16 КиБ, базы Xray, без QA-файлов по именам.")


if __name__ == "__main__":
    main()
