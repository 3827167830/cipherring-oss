#!/usr/bin/env python3
"""电脑端内存扫描/修改器（CE 精简版）—— 仅用于本机自控进程/单机调试。

能力：
  scan   按精确值扫描进程内存，得到候选地址列表
  next   在候选地址里按新值二次筛选（类型切换/变化筛选）
  write  往指定地址写值
  list   列出可读进程（PID/名称）

仅支持 Windows（用 ctypes 调 kernel32 OpenProcess/ReadProcessMemory/WriteProcessMemory）。
Linux 下可用 --demo 跑自测（模拟内存）。

用法：
  python3 mem_scan.py list
  python3 mem_scan.py scan --pid 1234 --value 100 --type int32
  python3 mem_scan.py next --pid 1234 --value 80 --prev addrs.json
  python3 mem_scan.py write --pid 1234 --addr 0x7FF... --value 9999 --type int32
"""
import argparse
import ctypes
import json
import os
import struct
import sys

IS_WIN = sys.platform.startswith("win")

# Windows 常量
PROCESS_VM_READ = 0x0010
PROCESS_VM_WRITE = 0x0020
PROCESS_VM_OPERATION = 0x0008
PROCESS_QUERY_INFORMATION = 0x0400

MEM_COMMIT = 0x1000
PAGE_NOACCESS = 0x01
PAGE_GUARD = 0x100
PAGE_READWRITE = 0x04
PAGE_WRITECOPY = 0x08
PAGE_EXECUTE_READWRITE = 0x40
PAGE_EXECUTE_WRITECOPY = 0x80

TYPES = {"int32": ("<i", 4), "int64": ("<q", 8), "float": ("<f", 4), "double": ("<d", 8)}


class MEMORY_BASIC_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("BaseAddress", ctypes.c_void_p),
        ("AllocationBase", ctypes.c_void_p),
        ("AllocationProtect", ctypes.c_ulong),
        ("PartitionId", ctypes.c_ushort),
        ("RegionSize", ctypes.c_size_t),
        ("State", ctypes.c_ulong),
        ("Protect", ctypes.c_ulong),
        ("Type", ctypes.c_ulong),
    ]


def _win_kernel():
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    k.OpenProcess.restype = ctypes.c_void_p
    k.OpenProcess.argtypes = [ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
    k.ReadProcessMemory.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                                    ctypes.c_size_t, ctypes.POINTER(ctypes.c_size_t)]
    k.WriteProcessMemory.argtypes = [ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                                     ctypes.c_size_t, ctypes.POINTER(ctypes.c_size_t)]
    k.VirtualQueryEx.argtypes = [ctypes.c_void_p, ctypes.c_void_p,
                                 ctypes.POINTER(MEMORY_BASIC_INFORMATION), ctypes.c_size_t]
    k.VirtualQueryEx.restype = ctypes.c_size_t
    k.CloseHandle.argtypes = [ctypes.c_void_p]
    k.Process32First.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    k.Process32Next.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    return k


class PROCESSENTRY32(ctypes.Structure):
    _fields_ = [
        ("dwSize", ctypes.c_ulong), ("cntUsage", ctypes.c_ulong),
        ("th32ProcessID", ctypes.c_ulong), ("th32DefaultHeapID", ctypes.c_void_p),
        ("th32ModuleID", ctypes.c_ulong), ("cntThreads", ctypes.c_ulong),
        ("th32ParentProcessID", ctypes.c_ulong), ("pcPriClassBase", ctypes.c_long),
        ("dwFlags", ctypes.c_ulong), ("szExeFile", ctypes.c_char * 260),
    ]


def list_processes():
    if not IS_WIN:
        print("仅 Windows 支持 list")
        return
    k = _win_kernel()
    TH32CS_SNAPPROCESS = 0x2
    snap = k.CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)
    pe = PROCESSENTRY32()
    pe.dwSize = ctypes.sizeof(pe)
    out = []
    if k.Process32First(snap, ctypes.byref(pe)):
        while True:
            out.append((pe.th32ProcessID, pe.szExeFile.decode("utf-8", "replace")))
            if not k.Process32Next(snap, ctypes.byref(pe)):
                break
    k.CloseHandle(snap)
    for pid, name in out[-80:]:
        print(f"{pid:8d}  {name}")
    print(f"共 {len(out)} 个进程")


def iter_regions(k, h, max_bytes=512 * 1024 * 1024):
    """枚举可读已提交区域（PAGE_READWRITE 等）。"""
    mbi = MEMORY_BASIC_INFORMATION()
    addr = 0
    scanned = 0
    while scanned < max_bytes:
        if not k.VirtualQueryEx(h, ctypes.c_void_p(addr), ctypes.byref(mbi), ctypes.sizeof(mbi)):
            break
        base, size, state, prot = mbi.BaseAddress or 0, mbi.RegionSize, mbi.State, mbi.Protect
        if state == MEM_COMMIT and not (prot & PAGE_GUARD) and not (prot & PAGE_NOACCESS):
            if prot & (PAGE_READWRITE | PAGE_WRITECOPY | PAGE_EXECUTE_READWRITE | PAGE_EXECUTE_WRITECOPY):
                yield base, size
                scanned += size
        addr = base + size
        if addr == 0:
            break


def scan(k, h, value, vtype, prev=None, max_results=5000):
    fmt, sz = TYPES[vtype]
    needle = struct.pack(fmt, value)
    hits = []
    buf = ctypes.create_string_buffer(0)
    for base, size in iter_regions(k, h):
        if size <= 0 or size > 256 * 1024 * 1024:
            continue
        raw = (ctypes.c_char * size)()
        got = ctypes.c_size_t(0)
        if not k.ReadProcessMemory(h, ctypes.c_void_p(base), raw, size, ctypes.byref(got)):
            continue
        data = raw.raw[:got.value]
        pos = 0
        while True:
            i = data.find(needle, pos)
            if i < 0:
                break
            addr = base + i
            if prev is None or addr in prev:
                hits.append(addr)
                if len(hits) >= max_results:
                    return hits
            pos = i + 1
    return hits


def write_val(k, h, addr, value, vtype):
    fmt, sz = TYPES[vtype]
    raw = struct.pack(fmt, value)
    buf = ctypes.create_string_buffer(raw, len(raw))
    got = ctypes.c_size_t(0)
    ok = k.WriteProcessMemory(h, ctypes.c_void_p(addr), buf, len(raw), ctypes.byref(got))
    return bool(ok) and got.value == len(raw)


def open_proc(k, pid):
    h = k.OpenProcess(PROCESS_VM_READ | PROCESS_VM_WRITE | PROCESS_VM_OPERATION | PROCESS_QUERY_INFORMATION,
                      False, pid)
    if not h:
        err = ctypes.get_last_error()
        print(f"OpenProcess 失败 pid={pid} err={err}", file=sys.stderr)
    return h


def demo():
    # 自测：构造假内存扫描逻辑（不依赖 Windows）
    blob = struct.pack("<i", 100) + b"\x00" * 4 + struct.pack("<i", 100) + b"\x00" * 2 + struct.pack("<i", 250)
    needle = struct.pack("<i", 100)
    hits, pos = [], 0
    while True:
        i = blob.find(needle, pos)
        if i < 0:
            break
        hits.append(i)
        pos = i + 1
    print("demo scan int32 100 ->", hits)
    assert hits == [0, 8], hits
    # 二次筛选：只保留第二个（改成 80 后）
    blob = bytearray(blob)
    blob[8:12] = struct.pack("<i", 80)
    hits2 = [a for a in hits if blob[a:a + 4] == struct.pack("<i", 80)]
    print("demo next int32 80 ->", hits2)
    assert hits2 == [8], hits2
    print("DEMO OK (Windows 真机请用 scan/next/write)")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("action", choices=["list", "scan", "next", "write", "demo"])
    ap.add_argument("--pid", type=int)
    ap.add_argument("--value", type=float)
    ap.add_argument("--addr")
    ap.add_argument("--type", default="int32", choices=list(TYPES))
    ap.add_argument("--prev", help="上次结果 json")
    ap.add_argument("--out", default=None, help="结果保存 json")
    args = ap.parse_args()

    if args.action == "demo":
        demo()
        return
    if not IS_WIN:
        print("本平台不支持内存扫描（仅 Windows）。可用 --action demo 看离线自测。", file=sys.stderr)
        sys.exit(2)

    k = _win_kernel()
    if args.action == "list":
        list_processes()
        return
    if args.pid is None:
        print("需要 --pid", file=sys.stderr)
        sys.exit(2)
    h = open_proc(k, args.pid)
    if not h:
        sys.exit(1)

    if args.action == "scan":
        v = args.value if args.type in ("float", "double") else int(args.value)
        hits = scan(k, h, v, args.type)
    elif args.action == "next":
        prev = set()
        if args.prev and os.path.exists(args.prev):
            prev = set(int(x, 16) if isinstance(x, str) else x
                       for x in json.load(open(args.prev)).get("addrs", []))
        v = args.value if args.type in ("float", "double") else int(args.value)
        hits = scan(k, h, v, args.type, prev=prev)
    elif args.action == "write":
        addr = int(args.addr, 16) if isinstance(args.addr, str) else args.addr
        v = args.value if args.type in ("float", "double") else int(args.value)
        ok = write_val(k, h, addr, v, args.type)
        print("write", "OK" if ok else "FAILED", f"addr=0x{addr:X}")
        k.CloseHandle(h)
        return

    print(f"命中 {len(hits)} 个地址（type={args.type} value={args.value}）")
    for a in hits[:20]:
        print(f"  0x{a:X}")
    out = args.out or (os.path.join(os.path.dirname(os.path.abspath(__file__)), "addrs.json"))
    with open(out, "w") as f:
        json.dump({"addrs": [f"0x{a:X}" for a in hits], "type": args.type}, f)
    print("已保存候选到", out)
    k.CloseHandle(h)


if __name__ == "__main__":
    main()
