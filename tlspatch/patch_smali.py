#!/usr/bin/env python3
"""apktool で展開したディレクトリの smali を書き換え、通信を tlscompat.TlsCompat 経由にする。

- URL.openConnection(...)                     -> TlsCompat.openConnection(url, ...)
- HttpsURLConnection#setSSLSocketFactory 等   -> TlsCompat の同名 static (アプリ側の設定は無視)
- SchemeRegistry#register(Scheme)             -> TlsCompat.register(reg, scheme) (https を差し替え)
- new DefaultHttpClient(...) (サブクラス含む) -> 直後に TlsCompat.install(client)
- AndroidHttpClient.newInstance(...)          -> 直後に TlsCompat.install(client)

使い方: patch_smali.py <apktool出力ディレクトリ>
"""
import os
import re
import sys

ROOT = sys.argv[1]
H = "Ltlscompat/TlsCompat;"
DHC = "Lorg/apache/http/impl/client/DefaultHttpClient;"
INSTALL = H + "->install(Lorg/apache/http/client/HttpClient;)V"
AHC_NEW = "Landroid/net/http/AndroidHttpClient;->newInstance("

HUC = "Ljavax/net/ssl/HttpsURLConnection;"
SSF = "Ljavax/net/ssl/SSLSocketFactory;"
HV = "Ljavax/net/ssl/HostnameVerifier;"
SCH = "Lorg/apache/http/conn/scheme/Scheme;"
REG = "Lorg/apache/http/conn/scheme/SchemeRegistry;"

# 元の呼び出し -> 置き換え先の static メソッド(引数の並びはレシーバ + 元の引数)
REPL = {
    "Ljava/net/URL;->openConnection()Ljava/net/URLConnection;":
        H + "->openConnection(Ljava/net/URL;)Ljava/net/URLConnection;",
    "Ljava/net/URL;->openConnection(Ljava/net/Proxy;)Ljava/net/URLConnection;":
        H + "->openConnection(Ljava/net/URL;Ljava/net/Proxy;)Ljava/net/URLConnection;",
    HUC + "->setSSLSocketFactory(" + SSF + ")V":
        H + "->setSSLSocketFactory(" + HUC + SSF + ")V",
    HUC + "->setHostnameVerifier(" + HV + ")V":
        H + "->setHostnameVerifier(" + HUC + HV + ")V",
    HUC + "->setDefaultSSLSocketFactory(" + SSF + ")V":
        H + "->setDefaultSSLSocketFactory(" + SSF + ")V",
    HUC + "->setDefaultHostnameVerifier(" + HV + ")V":
        H + "->setDefaultHostnameVerifier(" + HV + ")V",
    REG + "->register(" + SCH + ")" + SCH:
        H + "->register(" + REG + SCH + ")" + SCH,
}

INV = re.compile(r"^(\s*)invoke-(virtual|static|direct|interface|super)(/range)?\s*\{([^}]*)\},\s*(\S+)\s*$")
MOVE_OBJ = re.compile(r"^move-result-object\s+(\S+)$")


def smali_files():
    for d in sorted(os.listdir(ROOT)):
        if d == "smali" or d.startswith("smali_"):
            for dp, _, fs in os.walk(os.path.join(ROOT, d)):
                for f in fs:
                    if f.endswith(".smali"):
                        yield os.path.join(dp, f)


def first_reg(regs):
    regs = regs.strip()
    return re.split(r"\s*(?:,|\.\.)\s*", regs)[0] if regs else None


def install_line(indent, reg):
    return "%sinvoke-static/range {%s .. %s}, %s" % (indent, reg, reg, INSTALL)


files = list(smali_files())
if not files:
    sys.exit("no smali found under %s" % ROOT)

# DefaultHttpClient のサブクラスを集める
supers = {}
for p in files:
    cls = None
    with open(p, encoding="utf-8") as fh:
        for line in fh:
            if line.startswith(".class"):
                cls = line.split()[-1]
            elif line.startswith(".super"):
                if cls:
                    supers[cls] = line.split()[-1]
                break
targets = {DHC}
grown = True
while grown:
    grown = False
    for c, s in supers.items():
        if s in targets and c not in targets:
            targets.add(c)
            grown = True

stats = {}


def bump(key):
    stats[key] = stats.get(key, 0) + 1


for p in files:
    if "/tlscompat/" in p.replace(os.sep, "/"):
        continue
    with open(p, encoding="utf-8") as fh:
        lines = fh.read().split("\n")
    out = []
    method = ""
    pending_indent = None
    dirty = False
    for line in lines:
        s = line.strip()
        if s.startswith(".method"):
            method = s

        if pending_indent is not None:
            m = MOVE_OBJ.match(s)
            if m:
                out.append(line)
                out.append(install_line(pending_indent, m.group(1)))
                pending_indent = None
                dirty = True
                bump("AndroidHttpClient.newInstance")
                continue
            if s and not s.startswith(".line") and not s.startswith("#"):
                pending_indent = None

        m = INV.match(line)
        if m:
            indent, kind, rng, regs, ref = m.groups()
            if ref in REPL and kind in ("virtual", "static"):
                out.append("%sinvoke-static%s {%s}, %s" % (indent, rng or "", regs, REPL[ref]))
                dirty = True
                bump(ref.split("->")[1].split("(")[0])
                continue
            if kind == "direct":
                owner, _, name = ref.partition("->")
                if owner in targets and name.startswith("<init>("):
                    r = first_reg(regs)
                    # コンストラクタ内の super()/this() 呼び出し(p0)はフックしない
                    if r and not ("constructor <init>(" in method and r == "p0"):
                        out.append(line)
                        out.append(install_line(indent, r))
                        dirty = True
                        bump("new " + owner)
                        continue
            if kind == "static" and ref.startswith(AHC_NEW):
                out.append(line)
                pending_indent = indent
                continue
        out.append(line)

    if dirty:
        with open(p, "w", encoding="utf-8") as fh:
            fh.write("\n".join(out))

print("DefaultHttpClient subclasses:", sorted(targets - {DHC}) or "none")
if not stats:
    print("::warning::フック対象の呼び出しが1つも見つかりませんでした")
for k in sorted(stats):
    print("patched %-45s x%d" % (k, stats[k]))
