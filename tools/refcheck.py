# -*- coding: utf-8 -*-
"""扫描 jar/dex 里的类引用，报告哪些被引用但没有任何 jar / android.jar 提供。

为什么需要它：这个工程不用 Gradle，依赖是手工摊开的 jar，漏一个传递依赖就会在
运行期炸 NoClassDefFoundError（media3 缺 androidx.collection 就是这样栽的）。
用法：
    python tools/refcheck.py <android.jar> <a.jar> <b.jar> ...
"""
import io
import os
import struct
import sys
import zipfile


def parse_constant_pool(data, pos):
    """返回引用到的 Class 名（含内部数组/分号已清理）。"""
    cp_count = struct.unpack_from(">H", data, 8)[0]   # magic(4)+minor(2)+major(2) 之后
    idx = 10
    names = []            # (cp_index_of_class, name_index)
    utf8 = {}
    i = 1
    while i < cp_count:
        tag = data[idx]
        idx += 1
        if tag == 1:                                  # Utf8
            ln = struct.unpack_from(">H", data, idx)[0]
            idx += 2
            utf8[i] = data[idx:idx + ln].decode("utf-8", "replace")
            idx += ln
        elif tag == 7:                                # Class
            name_idx = struct.unpack_from(">H", data, idx)[0]
            idx += 2
            names.append(name_idx)
        elif tag in (8, 16, 19, 20):                  # String / MethodType / Module / Package
            idx += 2
        elif tag in (15,):                            # MethodHandle
            idx += 3
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):    # 4 byte
            idx += 4
        elif tag in (5, 6):                           # long / double
            idx += 8
            i += 1
        else:
            raise ValueError("unknown cp tag %d at %d" % (tag, idx - 1))
        i += 1
    return [utf8[n] for n in names if n in utf8]


def norm_class(c):
    """常量池里的名字可能是描述符（Lfoo/Bar; 或 [Lfoo/Bar;），统一成点分名。"""
    while c.startswith("["):
        c = c[1:]
    if c.startswith("L") and c.endswith(";"):
        c = c[1:-1]
    if len(c) <= 1 or "/" not in c:
        return None            # 基本类型描述符 / 无包名，忽略
    return c.replace("/", ".")


def jar_classes(path):
    """返回 (定义的类名集合, 引用的类名集合)。"""
    defined = set()
    refs = set()
    with zipfile.ZipFile(path) as z:
        for n in z.namelist():
            if not n.endswith(".class"):
                continue
            defined.add(n[:-6].replace("/", "."))
            data = z.read(n)
            try:
                for c in parse_constant_pool(data, 0):
                    cn = norm_class(c)
                    if cn:
                        refs.add(cn)
            except Exception as e:                     # 解析失败就跳过，不影响整体
                print("  ! 解析失败 %s: %s" % (n, e), file=sys.stderr)
    return defined, refs


def apk_classes(path):
    defined = set()
    with zipfile.ZipFile(path) as z:
        for n in z.namelist():
            if n.endswith(".class"):
                defined.add(n[:-6].replace("/", "."))
    return defined


def main(argv):
    libs = []
    for p in argv[1:]:
        if not os.path.isfile(p):
            continue
        libs.append(p)
    defined = set()
    refs = set()
    for p in libs:
        d, r = jar_classes(p)
        defined |= d
        refs |= r
        print("  %-45s %6d 类" % (os.path.basename(p), len(d)))

    missing = {}
    for c in refs:
        if c in defined or not c or c.startswith("["):
            continue
        missing.setdefault(c.rsplit(".", 1)[0], []).append(c)

    print("\n== 未被提供的引用（按包聚合）==")
    total = 0
    for pkg in sorted(missing):
        cs = sorted(missing[pkg])
        total += len(cs)
        print("%-55s %3d  %s" % (pkg, len(cs), ", ".join(x.rsplit(".", 1)[1] for x in cs[:6])))
    print("\n合计 %d 个类未提供" % total)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
