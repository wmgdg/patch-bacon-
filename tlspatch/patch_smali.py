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

[画像ホスト]
- "imgur.com" の文字列定数を持つメソッド内の String 比較
  (contains / startsWith / endsWith / indexOf / equals / equalsIgnoreCase)を MediaHost 経由にし、
  i.redd.it / preview.redd.it の URL も imgur と同じ分岐に入るようにする
- MEDIA_REPLACE(例 "qkme.me,livememe.com")を指定すると、そのドメインを含む文字列定数の
  ドメイン部分を i.redd.it に書き換える(既定は空 = 書き換えない)
- 古い画像ホストの文字列がどこにあるかをログに一覧表示する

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

MH = "Ltlscompat/MediaHost;"
OBJ = "Ljava/lang/Object;"
CS = "Ljava/lang/CharSequence;"
STRCLS = "Ljava/lang/String;"
MEDIA_REPL = {
    STRCLS + "->contains(" + CS + ")Z": MH + "->contains(" + STRCLS + CS + ")Z",
    STRCLS + "->startsWith(" + STR + ")Z": MH + "->startsWith(" + STRCLS + STR + ")Z",
    STRCLS + "->endsWith(" + STR + ")Z": MH + "->endsWith(" + STRCLS + STR + ")Z",
    STRCLS + "->indexOf(" + STR + ")I": MH + "->indexOf(" + STRCLS + STR + ")I",
    STRCLS + "->equals(" + OBJ + ")Z": MH + "->equals(" + STRCLS + OBJ + ")Z",
    STRCLS + "->equalsIgnoreCase(" + STR + ")Z": MH + "->equalsIgnoreCase(" + STRCLS + STR + ")Z",
}
CONST_STR = re.compile(r'^(\s*const-string(?:/jumbo)?\s+\w+,\s*)"(.*)"\s*$')
IMGUR = re.compile(r"imgur\.com", re.I)
OLD_HOSTS = re.compile(r"imgur\.com|qkme\.me|quickmeme|livememe|memecrunch|minus\.com|tinypic|photobucket", re.I)
MEDIA_REPLACE = [h.strip() for h in os.environ.get("MEDIA_REPLACE", "").split(",") if h.strip()]
host_report = []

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

    # "imgur.com" を含むメソッドの開始行を先に調べる
    imgur_methods = set()
    start = None
    for i, l in enumerate(lines):
        t = l.strip()
        if t.startswith(".method"):
            start = i
        elif t.startswith(".end method"):
            start = None
        else:
            m = CONST_STR.match(l)
            if m and start is not None:
                if IMGUR.search(m.group(2)):
                    imgur_methods.add(start)
                if OLD_HOSTS.search(m.group(2)):
                    host_report.append("%s %s  \"%s\"" % (cls, lines[start].strip().split()[-1], m.group(2)))

    out = []
    helpers = {}        # (kind, ref) -> helper method name
    method = ""
    in_imgur = False
    want_init = False
    ann_depth = 0
    pending_indent = None
    dirty = False

    for idx, line in enumerate(lines):
        s = line.strip()
        if s.startswith(".method"):
            method = s
            in_imgur = idx in imgur_methods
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

        # ---- 古い画像ホストの文字列を i.redd.it に書き換え(MEDIA_REPLACE 指定時のみ) ----
        if MEDIA_REPLACE:
            m = CONST_STR.match(line)
            if m:
                val = m.group(2)
                for h in MEDIA_REPLACE:
                    if h.lower() in val.lower():
                        val = re.sub(r"(?:[\w-]+\.)*" + re.escape(h), "i.redd.it", val, flags=re.I)
                if val != m.group(2):
                    out.append('%s"%s"' % (m.group(1), val))
                    dirty = True
                    bump("const-string -> i.redd.it")
                    continue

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

            if in_imgur and ref in MEDIA_REPL and kind == "virtual":
                out.append("%sinvoke-static%s {%s}, %s" % (indent, rng or "", regs, MEDIA_REPL[ref]))
                dirty = True
                bump("imgur check String." + ref.split("->")[1].split("(")[0])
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
print("---- 古い画像ホストの文字列 (%d) ----" % len(host_report))
for r in host_report:
    print("  " + r)
if not any(k.startswith("imgur check") for k in stats):
    print("::warning::imgur.com の判定に使われる String 比較が見つかりませんでした(正規表現やUri比較の可能性)")
for k in sorted(stats):
    print("patched %-50s x%d" % (k, stats[k]))
