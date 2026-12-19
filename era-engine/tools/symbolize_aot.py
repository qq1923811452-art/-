#!/usr/bin/env python3
"""把 tombstone 里的「文件偏移」反解成 AOT .so 里的方法符号。

用法：
    symbolize_aot.py <libaot-XXX.so> <offset-hex> [<offset-hex> ...]

原理：
- tombstone 的 rel_pc 是「相对该 .so 被 mmap 的起始地址」的偏移，等价于 .so 文件内的偏移；
- ELF 里符号表给的是虚拟地址（vaddr），需要先按 PT_LOAD 把文件偏移换算成 vaddr；
- 取 vaddr <= 目标 的最后一个符号，输出「符号名 + 差值」。
"""
import struct
import sys


def read_elf(path):
    d = open(path, "rb").read()
    if d[:4] != b"\x7fELF" or d[4] != 2:
        raise SystemExit("not ELF64: " + path)
    e_phoff, e_shoff = struct.unpack_from("<QQ", d, 0x20)[0], struct.unpack_from("<Q", d, 0x28)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", d, 0x36)
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", d, 0x3A)

    loads = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz = struct.unpack_from("<IIQQQQ", d, off)
        if p_type == 1:  # PT_LOAD
            loads.append((p_offset, p_filesz, p_vaddr))

    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        f = struct.unpack_from("<IIQQQQIIQQ", d, off)
        sections.append(f)

    shstr = sections[e_shstrndx]

    def sec_name(no):
        start = shstr[4] + no
        end = d.index(b"\x00", start)
        return d[start:end].decode("ascii", "replace")

    syms = []
    for sec in sections:
        name, typ, flags, addr, offset, size, link, info, align, entsize = sec
        if typ in (2, 11) and entsize:  # SHT_SYMTAB / SHT_DYNSYM
            strsec = sections[link]
            strtab_off = strsec[4]
            n = size // entsize
            for i in range(n):
                base = offset + i * entsize
                st_name, st_info, st_other, st_shndx, st_value, st_size = struct.unpack_from("<IBBHQQ", d, base)
                if st_value == 0 or st_name == 0:
                    continue
                s = strtab_off + st_name
                e = d.index(b"\x00", s)
                syms.append((st_value, d[s:e].decode("utf-8", "replace"), sec_name(name)))
    syms.sort()
    return loads, syms, [sec_name(s[0]) for s in sections]


def file_off_to_vaddr(loads, fo):
    for p_offset, p_filesz, p_vaddr in loads:
        if p_offset <= fo < p_offset + p_filesz:
            return p_vaddr + (fo - p_offset)
    return None


def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    path = sys.argv[1]
    loads, syms, secnames = read_elf(path)
    has_symtab = ".symtab" in secnames
    print(f"file={path}")
    print(f"  sections={len(secnames)} has_symtab={has_symtab} symbols={len(syms)}")
    if not syms:
        print("  (no symbols: stripped build, 需要未 strip 的 AOT 产物)")
        return
    for arg in sys.argv[2:]:
        fo = int(arg, 16)
        va = file_off_to_vaddr(loads, fo) or fo
        best = None
        for v, name, sec in syms:
            if v <= va:
                best = (v, name, sec)
            else:
                break
        if best:
            print(f"  0x{fo:x} (vaddr 0x{va:x}) -> {best[1]} + 0x{va - best[0]:x}   [{best[2]}]")
        else:
            print(f"  0x{fo:x} (vaddr 0x{va:x}) -> <no symbol before this address>")


if __name__ == "__main__":
    main()
