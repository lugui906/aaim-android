#!/usr/bin/env python3
"""
Fail the build if the APK calls a java.*/javax.* API that does not exist at minSdk.

WHY THIS EXISTS
---------------
Android does not implement the whole JDK, and it adds classes/methods over time.
A dependency compiled for Java 17 can therefore contain a call that is perfectly
valid at compile time and an immediate NoSuchMethodError at runtime. Neither the
Kotlin compiler nor dexing complains.

Two real crashes in this project, both found this way:
  * NoSuchMethodError: No virtual method isSealed()Z in class Ljava/lang/Class;
        -> LangChain4j >= 1.14.0 internal/PolymorphicTypes calls Class.isSealed()
           (API 34) while generating a tool JSON schema.
  * ExceptionInInitializerError: dev.langchain4j.agent.tool.ToolSpecifications
        -> 1.19.0 gave that class a java.lang.ClassValue field (API 34).

A CLASS-ONLY CHECK IS NOT ENOUGH. Class.isSealed() lives on java.lang.Class, which
has existed since API 1 — only the METHOD is new. Hence the method-level diff.

Usage:
    python3 tools/check-android-api.py <apk> [minSdk]
Exit code 0 = only allowlisted findings, 1 = something new must be dealt with.
"""
import re, subprocess, sys, os, glob, tempfile, collections

apk = sys.argv[1] if len(sys.argv) > 1 else "app/build/outputs/apk/release/app-release.apk"
MIN = int(sys.argv[2]) if len(sys.argv) > 2 else 26
sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
if not sdk:
    sys.exit("set ANDROID_HOME / ANDROID_SDK_ROOT")
TMP = tempfile.mkdtemp(prefix="apiscan")

# ---------------------------------------------------------------------------
# Findings we have investigated and accepted. Everything else fails the build.
# Keep the reason: a bare allowlist rots.
# ---------------------------------------------------------------------------
ALLOWED = {
    # Jackson probes for java.beans and falls back if absent; Typesafe Config
    # (pulled in by Ktor) only touches it in ConfigBeanFactory. Never loaded.
    r"^java/beans/": "optional code path, probed and skipped when absent",
    # kotlinx.coroutines' debug agent — only activated by a JVM -javaagent.
    r"^java/lang/instrument/": "coroutines debug agent, never activated",
    r"^java/lang/management/": "ktor IntellijIdeaDebugDetector, dev-only",
    r"^sun/misc/Signal": "coroutines debug agent, never activated",
    r"^sun/misc/Unsafe": "actually present on Android",
    # Packaged from the javax.inject artifact; Dagger only.
    r"^javax/inject/": "javax.inject classes are packaged in the APK",
    r"^javax/lang/model/": "errorprone compile-time annotations",

    # NOTE: java/lang/String#formatted used to be allowlisted here as "unused".
    # It was not: dev.langchain4j.internal.Exceptions calls it on EVERY error
    # path, so every real error surfaced as
    #   NoSuchMethodError: No virtual method formatted(...) in class Ljava/lang/String;
    # The build now retargets it (see patchStringFormatted in app/build.gradle.kts)
    # and this check fails loudly if that ever stops working.

    # --- LangChain4j code paths this app never executes -----------------------
    r"^java/io/InputStream#readAllBytes": "TextDocumentParser / embedding-store codecs, unused",
    r"^java/util/ServiceLoader#stream": "ClassMetadataProvider, only reachable via guardrails",
    r"^java/util/ServiceLoader#findFirst": "ClassMetadataProvider, only reachable via guardrails",
    # D8 API-modeling outline 类：新 API 的调用被抽进 Utils$$ExternalSyntheticApiModelOutline0，
    # 只在 SDK_INT 判断成立时才进入。这一条覆盖 HexFormat(API 34) 和
    # ServiceLoader$Provider.type(API 35) 两个入口，来自 lc4j 的 generateUUIDFrom /
    # 自定义 schema 分支（见 build.gradle.kts 里 1.13.1 的版本说明）。
    r"^java/util/HexFormat": "inside D8 API-outline class, reached only when SDK_INT >= 34",
    r"^java/util/ServiceLoader\$Provider#type":
        "inside D8 API-outline class, reached only when SDK_INT >= 35",

    # java.lang.ClassValue 是 API 34。三个调用方都是「有就用、没有就回退」的探测式代码，
    # 本项目从 1.0.0 起在 Android 12(API 31) 上长期运行，未触发过；保留监测，
    # 万一真的崩了这里会变成新的 stack trace 而不是静默。
    r"^java/lang/ClassValue":
        "kotlinx coroutines/serialization/reflect 的探测式快速路径，API 31 实机未触发",
    r"^java/nio/file/Path#of": "document loaders + ContentUtil(Path) overloads, unused",
    r"^java/lang/reflect/Type#getTypeName": "output parsers (POJO), unused; API 28 anyway",
    # HttpRequest.encodeQueryParam, reached only when queryParams is non-empty.
    # Nothing in the open-ai client or the transports ever adds one.
    r"^java/net/URLEncoder#encode": "query params are never set by the OpenAI client",
    # OkHttp's Jdk9Platform (Android selects AndroidPlatform/Conscrypt instead).
    r"^javax/net/ssl/": "OkHttp Jdk9Platform, not selected on Android; API 29 anyway",
    # ML Kit's own bundled code.
    r"^java/lang/ArrayIndexOutOfBoundsException": "mlkit bundled common, API 33 only for the (int) ctor",
}


def allowed(owner, sig):
    key = f"{owner}#{sig.split('(')[0]}"
    for pat, _ in ALLOWED.items():
        if re.search(pat, key):
            return True
    return False


# ---------------------------------------------------------------- api database
xml = open(f"{sdk}/platforms/android-35/data/api-versions.xml",
           encoding="utf-8", errors="replace").read()


def unesc(s):
    return s.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")


classes, parents = {}, {}
for m in re.finditer(r'<class name="([^"]+)"(?: since="(\d+)")?>(.*?)</class>', xml, re.S):
    name = m.group(1)
    body = m.group(3)
    class_since = int(m.group(2)) if m.group(2) else 1
    par = set()
    sup = re.search(r'<extends name="([^"]+)"', body)
    if sup:
        par.add(sup.group(1))
    # 接口也要跟：CharSequence.isEmpty() 就声明在接口上，StringBuilder 只是继承。
    # 只看 extends 链的话永远找不到它，于是「类存在、方法很新」被当成可用。
    par.update(re.findall(r'<implements name="([^"]+)"', body))
    parents[name] = par

    methods = {}
    # 没有 since 属性 == 跟着类一起出现（即 class since）。旧版这里只收带 since
    # 的方法，落下了「方法没有 since」这种情况 —— StringBuilder.isEmpty() 就是
    # 因为它，在 Android 12 上崩了两个版本才被发现。
    for mm in re.finditer(r'<method name="([^"]+)"([^/>]*)', body):
        sv = re.search(r'since="(\d+)"', mm.group(2))
        methods[unesc(mm.group(1))] = int(sv.group(1)) if sv else class_since
    classes[name] = methods


def since_of(cls, sig):
    """类 → 父类 → 接口 找声明处的 API 级别；找不到返回 None。"""
    seen, q = set(), collections.deque([cls])
    while q:
        cur = q.popleft()
        if cur in seen or cur not in classes:
            continue
        seen.add(cur)
        if sig in classes[cur]:
            return classes[cur][sig]
        q.extend(p for p in parents.get(cur, ()) if p not in seen)
    return None


# ------------------------------------------------------------------- dex scan
subprocess.run(["unzip", "-o", "-q", apk, "classes*.dex", "-d", TMP], check=True)

METHOD_REF = re.compile(r'L([A-Za-z0-9_/$]+);\.([A-Za-z0-9_$<>]+):\(([^)]*)\)(\S*)')
callers = collections.defaultdict(set)
refs = collections.defaultdict(set)

for d in sorted(glob.glob(TMP + "/classes*.dex")):
    out = subprocess.run([f"{sdk}/build-tools/35.0.0/dexdump", "-d", d],
                         capture_output=True, text=True, errors="replace").stdout
    cur = None
    for line in out.split("\n"):
        m = re.match(r"\s*Class descriptor\s*:\s*'L([^;]+);'", line)
        if m:
            cur = m.group(1)
            continue
        for owner, name, params, ret in METHOD_REF.findall(line):
            if not owner.startswith(("java/", "javax/", "jdk/", "sun/")):
                continue
            sig = f"{name}({params}){ret}"
            refs[owner].add(sig)
            # R8/D8 deduplicates API-modeling outline classes, so the immediate
            # owner is often a synthetic bucket. Record all callers regardless.
            if cur:
                callers[(owner, name)].add(cur)

unknown, accepted = [], []
for owner, sigs in refs.items():
    for sig in sigs:
        if owner not in classes:
            why, tag = "class absent from the Android API", "missing"
        else:
            s = since_of(owner, sig)
            if s is None or s <= MIN:
                continue
            why, tag = f"API {s}", "api"
        (accepted if allowed(owner, sig) else unknown).append((owner, sig, why, tag))

print(f"APK      : {apk}")
print(f"minSdk   : {MIN}")
print(f"methods  : {sum(len(v) for v in refs.values())} java refs / {len(refs)} classes")
print(f"findings : {len(unknown)} unaccepted / {len(accepted)} allowlisted\n")

if unknown:
    print("=== UNACCEPTED — these will crash on old devices ===")
    for owner, sig, why, _ in sorted(set(unknown)):
        print(f"  {why:<12} {owner}.{sig}")
        for c in sorted(callers.get((owner, sig.split("(")[0]), []))[:4]:
            print(f"        <- {c}")
    print("\nIf a path is genuinely unreachable, add it to ALLOWED with a reason.")

if accepted and "--all" in sys.argv:
    print("\n=== allowlisted ===")
    for owner, sig, why, _ in sorted(set(accepted)):
        print(f"  {why:<12} {owner}.{sig}")

subprocess.run(["rm", "-rf", TMP])
sys.exit(1 if unknown else 0)
