#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
生成 RAR4（存储模式，method=0x30）漫画样本，用于验证墨阅的 RAR/CBR 链路。

本机没有 WinRAR / 7z，也不便依赖网络下载大样本，所以按 RAR4 规格手工拼字节。
只实现「存储 + 分卷」这一条子集，足够覆盖：单卷 CBR、旧式分卷（.rar/.r00）、
数字分卷（.000.rar/.001.rar）。

结构参考 RAR 4.x technote：
  MARK_HEAD  7 B   52 61 72 21 1A 07 00
  MAIN_HEAD 13 B   CRC16(2) TYPE=0x73 FLAGS(2) SIZE(2) RESERVED1(2) RESERVED2(4)
  FILE_HEAD 32 B   CRC16(2) TYPE=0x74 FLAGS(2) SIZE(2) PACK(4) UNP(4) HOSTOS(1)
                   FILECRC(4) FTIME(4) UNPVER(1) METHOD(1) NAMESIZE(2) ATTR(4)
  [name] [data]
  头部 CRC = crc32(从 TYPE 到头部末尾) & 0xFFFF
"""
import os
import struct
import sys
import zlib

MARK = b"Rar!\x1a\x07\x00"

# MAIN_HEAD flags
MHD_VOLUME = 0x0001
MHD_NEWNUMBERING = 0x0010
MHD_FIRSTVOLUME = 0x0100

# FILE_HEAD flags（RAR 4.x 规格：BEFORE=0x01 / AFTER=0x02 / PASSWORD=0x04）
LHD_SPLIT_BEFORE = 0x0001
LHD_SPLIT_AFTER = 0x0002

HOST_WIN32 = 2
UNP_VER = 20
METHOD_STORE = 0x30


def _crc16(header_body: bytes) -> int:
    return zlib.crc32(header_body) & 0xFFFF


def main_head(volume: bool, first: bool, new_numbering: bool = False) -> bytes:
    flags = 0
    if volume:
        flags |= MHD_VOLUME
    if new_numbering:
        flags |= MHD_NEWNUMBERING
    if first:
        flags |= MHD_FIRSTVOLUME
    body = struct.pack("<BHH", 0x73, flags, 13) + b"\x00" * 6
    return struct.pack("<H", _crc16(body)) + body


def dos_time(y=2026, mo=12, d=2, h=12, mi=0, s=0) -> int:
    return ((y - 1980) << 25) | (mo << 21) | (d << 16) | (h << 11) | (mi << 5) | (s // 2)


def file_head(name: str, pack_len: int, unp_len: int, file_crc: int,
              split_before=False, split_after=False) -> bytes:
    """pack_len 是「本卷内的字节数」，unp_len 是「整个文件大小」——分卷时两者不同。

    file_crc 同样分两种：中间段（split_after）是本段数据的 CRC，
    末段才是整包 CRC。unrar 切卷时会校验 packedCRC == ~fileCRC，
    所以这个值写错就会在拼卷时报 CrcError。
    """
    nb = name.encode("utf-8")
    flags = 0
    if split_before:
        flags |= LHD_SPLIT_BEFORE
    if split_after:
        flags |= LHD_SPLIT_AFTER
    size = 32 + len(nb)
    body = struct.pack(
        "<BHHIIBIIBBHI",
        0x74,               # HEAD_TYPE
        flags,
        size,
        pack_len,
        unp_len,
        HOST_WIN32,
        file_crc,
        dos_time(),
        UNP_VER,
        METHOD_STORE,
        len(nb),
        0x20,               # ATTR: archive
    ) + nb
    return struct.pack("<H", _crc16(body)) + body


def png(w: int, h: int, rgb=(40, 40, 40)) -> bytes:
    """最小合法 PNG（纯色），用于当漫画页"""
    def chunk(tag, payload):
        return (struct.pack(">I", len(payload)) + tag + payload
                + struct.pack(">I", zlib.crc32(tag + payload) & 0xFFFFFFFF))

    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    raw = b"".join(b"\x00" + bytes(rgb) * w for _ in range(h))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


def build_single(path, entries):
    """单卷：entries = [(name, bytes)]"""
    out = [MARK, main_head(volume=False, first=False)]
    for name, data in entries:
        out.append(file_head(name, len(data), len(data), zlib.crc32(data) & 0xFFFFFFFF))
        out.append(data)
    with open(path, "wb") as f:
        f.write(b"".join(out))


def build_split(paths, entries, split_at, new_numbering=False):
    """把第 1 个条目从 split_at 处切开，跨两卷。
    paths = [卷1, 卷2]，entries = [(name, bytes)]

    new_numbering=True 用于 .000.rar/.001.rar 这种数字命名（junrar 靠这个位
    决定下一卷名是「数字递增」还是「.r00 递增」）；.rar/.r00 必须为 False。
    """
    name, data = entries[0]
    a, b = data[:split_at], data[split_at:]
    whole_crc = zlib.crc32(data) & 0xFFFFFFFF
    head_crc = zlib.crc32(a) & 0xFFFFFFFF        # 中间段：本段 CRC

    vol1 = [MARK, main_head(volume=True, first=True, new_numbering=new_numbering),
            file_head(name, len(a), len(data), head_crc, split_after=True), a]
    vol2 = [MARK, main_head(volume=True, first=False, new_numbering=new_numbering),
            file_head(name, len(b), len(data), whole_crc, split_before=True), b]
    # 后续条目都放卷 2
    for n, d in entries[1:]:
        vol2.append(file_head(n, len(d), len(d), zlib.crc32(d) & 0xFFFFFFFF))
        vol2.append(d)

    for p, parts in zip(paths, [vol1, vol2]):
        with open(p, "wb") as f:
            f.write(b"".join(parts))


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "."
    os.makedirs(out, exist_ok=True)

    # 1) 单卷 CBR：12 页，页名故意不补零（p1..p12），用来验证自然排序而非字典序
    def page(i, w=60, h=80):
        return ("p%d.png" % i, png(w, h, (30 + i * 15, 30, 30)))

    build_single(os.path.join(out, "单卷漫画.cbr"),
                 [page(i + 1) for i in range(12)])

    # 2) 旧式分卷 .rar + .r00：第 1 页跨卷切开
    pages = [page(i + 1) for i in range(8)]
    build_split([os.path.join(out, "旧式分卷.rar"), os.path.join(out, "旧式分卷.r00")],
                pages, split_at=len(pages[0][1]) // 2)

    # 3) 数字分卷 .000.rar + .001.rar（junrar 需 MHD_NEWNUMBERING 才会按数字递增找下一卷）
    build_split([os.path.join(out, "数字分卷.000.rar"),
                 os.path.join(out, "数字分卷.001.rar")],
                pages, split_at=len(pages[0][1]) // 2, new_numbering=True)

    for f in sorted(os.listdir(out)):
        p = os.path.join(out, f)
        print("%-28s %6d B  %s" % (f, os.path.getsize(p), open(p, "rb").read(7).hex()))


if __name__ == "__main__":
    main()
