# -*- coding: utf-8 -*-
"""从 App 的入口类出发做一次「可达性」扫描，找出真正会被加载、但 APK 里没有的类。

refcheck.py 只回答「缺了哪些类」；缺的类可能根本走不到（比如 media3 的离线下载通知，
我们根本不下载）。本脚本回答的是更要命的问题：从我们的入口出发，能不能走到一个
不存在的类 —— 走得到，就是下一个 NoClassDefFoundError。

用法：
    python tools/reachcheck.py <根类,逗号分隔> <jar/dex 里的 class 目录或 jar...>
"""
import os
import sys
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import refcheck


def load(jars):
    """返回 (定义表 dict: 类名 -> refs, 存在的类名集合)。"""
    defs = {}
    exists = set()
    for p in jars:
        if p.endswith(".jar") or p.endswith(".zip"):
            with zipfile.ZipFile(p) as z:
                for n in z.namelist():
                    if not n.endswith(".class"):
                        continue
                    cn = n[:-6].replace("/", ".")
                    exists.add(cn)
                    try:
                        refs = [x for x in (refcheck.norm_class(c)
                                            for c in refcheck.parse_constant_pool(z.read(n), 0)) if x]
                    except Exception:
                        refs = []
                    defs[cn] = refs
        elif os.path.isdir(p):
            for root, _, files in os.walk(p):
                for f in files:
                    if not f.endswith(".class"):
                        continue
                    full = os.path.join(root, f)
                    cn = os.path.relpath(full, p)[:-6].replace(os.sep, ".")
                    exists.add(cn)
                    try:
                        refs = [x for x in (refcheck.norm_class(c)
                                            for c in refcheck.parse_constant_pool(
                                                open(full, "rb").read(), 0)) if x]
                    except Exception:
                        refs = []
                    defs[cn] = refs
    return defs, exists


def main(argv):
    roots = [r for r in argv[1].split(",") if r]
    defs, exists = load(argv[2:])
    seen = set()
    queue = list(roots)
    missing = {}
    via = {}
    while queue:
        c = queue.pop()
        if c in seen:
            continue
        seen.add(c)
        if c not in exists:
            # 只有 android.*/java.* 之外的「我们自己该打的」才算真缺件
            if not c.startswith(("android.", "java.", "javax.", "dalvik.", "sun.", "libcore.")):
                missing.setdefault(c, via.get(c, "?"))
            continue
        for r in defs.get(c, ()):
            if r not in seen:
                via.setdefault(r, c)
                queue.append(r)

    print("入口：%s" % ", ".join(roots))
    print("可达类：%d（其中定义在工程/依赖里的 %d）" % (len(seen), len(seen) - len(missing)))
    if not missing:
        print("== 没有可达的缺失类 ==")
        return 0
    print("== 可达但缺失（会 NoClassDefFoundError）==")
    for c in sorted(missing):
        print("  %-70s ← %s" % (c, missing[c]))
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
