#!/usr/bin/env python3
"""apktool で展開したディレクトリの smali を書き換える。

[TLS]
- URL.openConnection(...)                     -> TlsCompat.openConnection(url, ...)
- HttpsURLConnection#setSSLSocketFactory 等   -> TlsCompat の同名 static (アプリ側の設定は無視)
- SchemeRegistry#register(Scheme)             -> TlsCompat.register(reg, scheme) (https を差し替え)
- new DefaultHttpClient(...) (サブクラス含む) -> 直後に TlsCompat.install(client)
- AndroidHttpClient.newInstance(...)          -> 直後に TlsCompat.install(client)
- Application#onCreate / 全Activity#onCreate  -> 先頭で TlsCompat.initDefaults()
  (HttpsURLConnection のデフォルトを TLS1.2+SNI に。画像ローダー等もまとめて対象)

[StoryDetail]
- クラス名が STORY_CLASS(既定 StoryDetail)を含むクラスの is_self 読み出し
  (isSelf() 等のgetter / is_self 等のbooleanフィールド / JSONObject.optBoolean("is_self"))を
  StoryFix.showBody(isSelf, obj) 経由にし、「is_self || selftext が空でない」にする

使い方: patch_smali.py <apktool出力ディレクトリ>
"""
import os
import re
import sys

ROOT = sys.argv[1]
STORY_RE = re.compile(os.environ.get("STORY_CLASS", "StoryDetail"), re.I)

H = "Ltlscompat/TlsCompat;"
SF = "Ltlscompat/StoryFix;"
DHC = "Lorg/apache/http/impl/client/DefaultHttpClient;"
INSTALL = H + "->install(Lorg/apache/http/client/HttpClient;)V"
INIT_DEFAULTS = H + "->initDefaults()V"
AHC_NEW = "Landroid/net/http/AndroidHttpClient;->newInstance("
APP = "Landroid/app/Application;"
ACT = "Landroid/app/Activity;"

HUC = "Ljavax/net/ssl/HttpsURLConnection;"
SSF = "Ljavax/net/ssl/SSLSocketFactory;"
HV = "Ljavax/net/ssl/HostnameVerifier;"
SCH = "Lorg/apache/http/conn/scheme/Scheme;"
REG = "Lorg/apache/http/conn/scheme/SchemeRegistry;"
JSON = "Lorg/json/JSONObject;"
STR = "Ljava/lang/String;"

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

# StoryDetail 内だけで置き換える JSONObject の boolean 取得
JSON_REPL = {
    JSON + "->optBoolean(" + STR + ")Z": SF + "->optBoolean(" + JSON + STR + ")Z",
    JSON + "->optBoolean(" + STR + "Z)Z": SF + "->optBoolean(" + JSON + STR + "Z)Z",
    JSON + "->getBoolean(" + STR + ")Z": SF + "->getBoolean(" + JSON + STR + ")Z",
}

SELF_NAME = re.compile(r"^(?:m_?)?(?:get_?)?_?is_?self$", re.I)   # is_self, isSelf, getIsSelf, mIsSelf ...

INV = re.compile(r"^(\s*)invoke-(virtual|static|direct|interface|super)(/range)?\s*\{([^}]*)\},\s*(\S+)\s*$")
IGET_BOOL = re.compile(r"^(\s*)iget-boolean\s+(\w+),\s*(\w+),\s*(L[^;]+;)->([\w$]+):Z\s*$")
MOVE_OBJ = re.compile(r"^move-result-object\s+(\S+)$")


def smali_files():
    for d in sorted(os.listdir(ROOT)):
        if d == "smali" or d.startswith("smali_"):
            for dp, _, fs in os.walk(os.path.join(ROOT, d)):
                for f in fs:
                    if f.endswith(".smali"):
                        yield os.path.join(dp, f)


def regs_of(regs):
    regs = regs.strip()
    if not regs:
        return []
    return [r for r in re.split(r"\s*(?:,|\.\.)\s*", regs) if r]


def install_line(indent, reg):
    return "%sinvoke-static/range {%s .. %s}, %s" % (indent, reg, reg, INSTALL)


files = list(smali_files())
if not files:
    sys.exit("no smali found under %s" % ROOT)

# クラス階層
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


def subclasses_of(base):
    out = {base}
    grown = True
    while grown:
        grown = False
        for c, s in supers.items():
            if s in out and c not in out:
                out.add(c)
                grown = True
    return out - {base}


http_targets = subclasses_of(DHC) | {DHC}
apps = subclasses_of(APP)
acts = subclasses_of(ACT)

stats = {}


def bump(key):
    stats[key] = stats.get(key, 0) + 1


def is_code_line(s):
    return s and not s.startswith(".") and not s.startswith("#") and not s.startswith(":")


for p in files:
    if "/tlscompat/" in p.replace(os.sep, "/"):
        continue
    with open(p, encoding="utf-8") as fh:
        lines = fh.read().split("\n")

    cls = next((l.split()[-1] for l in lines if l.startswith(".class")), "")
    story = bool(STORY_RE.search(cls))
    oncreate_sig = None
    if cls in apps:
        oncreate_sig = "onCreate()V"
    elif cls in acts:
        oncreate_sig = "onCreate(Landroid/os/Bundle;)V"

    out = []
    helpers = {}        # (kind, ref) -> helper method name
    method = ""
    want_init = False
    ann_depth = 0
    pending_indent = None
    dirty = False

    for line in lines:
        s = line.strip()
        if s.startswith(".method"):
            method = s
            want_init = bool(oncreate_sig) and s.endswith(" " + oncreate_sig) \
                and " abstract " not in s + " " and " native " not in s + " "
            ann_depth = 0
        elif s.startswith(".annotation"):
            ann_depth += 1
        elif s.startswith(".end annotation"):
            ann_depth -= 1
        elif s.startswith(".end method"):
            want_init = False

        # onCreate の最初の命令の前に initDefaults() を入れる
        if want_init and ann_depth == 0 and is_code_line(s):
            indent = line[:len(line) - len(line.lstrip())]
            out.append("%sinvoke-static {}, %s" % (indent, INIT_DEFAULTS))
            want_init = False
            dirty = True
            bump("initDefaults in " + ("Application" if cls in apps else "Activity") + ".onCreate")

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

        # ---- StoryDetail: is_self のフィールド読み出し ----
        if story:
            m = IGET_BOOL.match(line)
            if m and SELF_NAME.match(m.group(5)):
                indent, dst, obj, owner, field = m.groups()
                key = ("iget", owner + "->" + field + ":Z")
                name = helpers.setdefault(key, "tlsfix$self%d" % len(helpers))
                out.append("%sinvoke-static/range {%s .. %s}, %s->%s(%s)Z" % (indent, obj, obj, cls, name, owner))
                out.append("%smove-result %s" % (indent, dst))
                dirty = True
                bump("StoryDetail is_self field " + field)
                continue

        m = INV.match(line)
        if m:
            indent, kind, rng, regs, ref = m.groups()
            if ref in REPL and kind in ("virtual", "static"):
                out.append("%sinvoke-static%s {%s}, %s" % (indent, rng or "", regs, REPL[ref]))
                dirty = True
                bump(ref.split("->")[1].split("(")[0])
                continue

            if story:
                if ref in JSON_REPL and kind == "virtual":
                    out.append("%sinvoke-static%s {%s}, %s" % (indent, rng or "", regs, JSON_REPL[ref]))
                    dirty = True
                    bump("StoryDetail JSONObject." + ref.split("->")[1].split("(")[0])
                    continue
                owner, _, rest = ref.partition("->")
                mname = rest.split("(")[0]
                rl = regs_of(regs)
                if kind in ("virtual", "interface") and rest.endswith("()Z") and SELF_NAME.match(mname) \
                        and len(rl) == 1:
                    key = (kind, ref)
                    name = helpers.setdefault(key, "tlsfix$self%d" % len(helpers))
                    out.append("%sinvoke-static/range {%s .. %s}, %s->%s(%s)Z" % (indent, rl[0], rl[0], cls, name, owner))
                    dirty = True
                    bump("StoryDetail is_self getter " + mname)
                    continue

            if kind == "direct":
                owner, _, name = ref.partition("->")
                if owner in http_targets and name.startswith("<init>("):
                    rl = regs_of(regs)
                    r = rl[0] if rl else None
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

    # is_self 用の補助メソッドを同じクラスに追加(元と同じアクセス権で読める)
    for (kind, ref), name in helpers.items():
        owner = ref.split("->")[0]
        if kind == "iget":
            read = "    iget-boolean v0, p0, %s" % ref
        else:
            read = "    invoke-%s {p0}, %s\n\n    move-result v0" % (kind, ref)
        out.append("""
.method private static %s(%s)Z
    .registers 2

%s

    invoke-static {v0, p0}, %s->showBody(ZLjava/lang/Object;)Z

    move-result v0

    return v0
.end method
""" % (name, owner, read, SF))

    if dirty:
        with open(p, "w", encoding="utf-8") as fh:
            fh.write("\n".join(out))

print("DefaultHttpClient subclasses:", sorted(http_targets - {DHC}) or "none")
print("Application subclasses:", sorted(apps) or "none")
print("Activities:", len(acts))
story_classes = sorted(c for c in supers if STORY_RE.search(c))
print("StoryDetail classes:", story_classes or "none")
if not stats:
    print("::warning::フック対象の呼び出しが1つも見つかりませんでした")
if not any(k.startswith("StoryDetail") for k in stats):
    print("::warning::StoryDetail の is_self 判定が見つかりませんでした(難読化されている可能性)")
for k in sorted(stats):
    print("patched %-50s x%d" % (k, stats[k]))
