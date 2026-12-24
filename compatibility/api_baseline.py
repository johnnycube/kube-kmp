#!/usr/bin/env python3
"""Holds the public API to the dumps of a release, so that `updateKotlinAbi` alone cannot hide a break.

Standard library only, like results.py. Ported from talos-kmp, the sibling library, which holds its API the same way.

  api_baseline.py check [--release]   compares api/ of the modules with the baselines; exits with 1 on a break
  api_baseline.py take VERSION        writes today's dumps as the baseline of VERSION, the x.y.0 that the build has

compatibility/api-baseline/<version>/ has the dumps of one release. From 1.0.0 on each x.y.0 adds its own, none is written
again, and the folders of the major version are all held. What a release ships is its baseline:

  x.y.0 without its folder    not released, so the API may still grow; `check` holds it to the baselines before. `check
                              --release`, which the release workflow runs before an upload, refuses it
  x.y.0 with its folder, and  today's dumps are the folder's, line for line. Growth needs the next minor version in the
  every x.y.z                 build first, and what a patch must not add is noticed
  always from 1.0.0 on        the folder of every minor before is there, and none of a later version

The freeze before 1.0.0: while the build still has a 0.x version, `take 1.0.0` writes the baseline of 1.0.0, and from then
on today's dumps are held to it line for line, as if the build had 1.0.0. Any other folder of a later version is refused. A
change of the API before the tag means: delete the folder and take it again, as the message says. A 0.x folder of its own
is still possible (`take` of the build's 0.y.0 replaces it); none is there, as 0.x releases were free to break.

What is held: the dumps of MODULES, as the README's "What 1.x will keep" says, without what api-baseline/experimental.txt
and api-baseline/internal.txt list. checkKotlinAbi ties the dumps in api/ to the compiled code. There are two kinds:

  .api        the JVM dump, what compiled code links to
  .klib.api   the dump of the iOS targets, as evidence for the code they share with the JVM, with no promise for iOS: it has
              what the JVM dump erases, the result of a suspend function, type arguments, nullability and which parameter
              has a default. Every declaration in it is held, whatever the JVM dump has: names there may differ (mangled
              for an inline class, @JvmName). A class that only iOS has is outside the promise and goes into
              experimental.txt before the baseline is taken: `take` and `check` refuse one that is not there. (They
              see classes; a function or a property that only iOS has is left to the review, there is none.)

Plumbing marked InternalKubeKmpApi is outside the promise. The dumps of most modules leave it out (the root build.gradle.kts);
those of INTERNALS_DUMPED have it, because their tests read it there. internal.txt lists it, and check_internal holds the list
to the annotations in the sources of those modules, by name. What a release promised stays promised: every baseline is
compared with today's dumps without what experimental.txt and internal.txt list, so a declaration of a release that is
marked InternalKubeKmpApi or listed later is as gone as one that is deleted.

What counts as a break, beside a class or a member that is gone, by the rules of the README:

  1  A constructor may turn `synthetic` (hidden) only when a public one takes its parameters, further ones after them, and
     has defaults; and it keeps the defaults it had. (checkNoDataClasses and PublicModelsTest refuse data classes.)
  2  An interface gets a new abstract member, or a new supertype, only when it is in LIBRARY_ONLY.
     No type turns sealed, whoever implements it: the JVM refuses a class that implements a sealed interface. The
     klib dump says it, the JVM dump does not, so for the types that only the JVM has it is not seen (below).
  3  An enum may get a constant, none may go.
  4  KubeException gets no new direct kind.
  5  A function with a further parameter is another function: the old one must stay, and stay visible.
  6  A declaration of a release needs no opt-in to KubeWriteApi or InsecureTlsApi that it did not need then. The dumps
     show no annotation: `take` writes opt-ins.txt beside the dumps, the declarations the sources mark so, and `check`
     refuses a mark in today's sources that is not in it, on a declaration the dumps of that release have. A mark is
     found by its name, which leaves out the receiver and the parameters, so opt-ins.txt has a line for each marked
     declaration: a name marked twice is listed twice. More marks of a name than a release had are refused, so an
     unmarked overload that gets the mark of its marked namesake is seen, and so is a new overload with a mark beside an
     old function of that name (give it a name of its own), and an expect declaration that gets
     its actuals. Not seen: a mark that moves from one overload to another of the
     same name, as their number stays; that is left to the review. The opt-ins.txt of the build's own x.y.0, like its dumps, is what today's sources mark, line for line: a mark dropped
     before the tag leaves no stale entry that would let a later release put it back.

A class may get supertypes, lose `final` or `abstract` and move a member up to a supertype; it may not go the other way.

Not seen: what a default or a constant is, the names of parameters, the order of an enum; and of what only the JVM has
(JvmClientIdentity, OkHttpEngineFactory, PlainHttpEngineFactory, LocalBindException, LoopbackPort, LoopbackRedirectReceiver,
KubeEngines.platformDefault, the JVM side of forwardLocalPort) also type arguments, nullability, a type that turns sealed and
which parameter of a hidden constructor has a default. The files PublicApi*.kt of consumer-check use these with explicit types,
and PublicApiTransport.kt implements JvmClientIdentity. Source compatibility (named arguments, the order of parameters) is left to the review, and so is an opt-in
mark that opt_ins_in_sources, which reads the sources a line at a time, cannot see or cannot hold: one in the bracket form
@[KubeWriteApi], and one on a type alias that a release had, as the dumps have no type aliases (there is no public one).
It sees a mark with a use-site target (@property:KubeWriteApi) and one right after the ( of a primary constructor.
"""

import argparse
import collections
import difflib
import re
import shutil
import subprocess
import sys
from pathlib import Path

MODULES = (
    "kube-kmp-core", "kube-kmp-crypto", "kube-kmp-yaml", "kube-kmp-transport", "kube-kmp-stream", "kube-kmp-client",
    "kube-kmp-writes", "kube-kmp-config", "kube-kmp-auth", "kube-kmp-auth-ktor", "kube-kmp-testing",
)
PACKAGE = "io/github/johnnycube/kubekmp/"
# Rule 2. check_markers holds them to the opt-in on the interface (docs/decisions/0008-api-before-the-freeze.md).
LIBRARY_ONLY = {
    PACKAGE + name
    for name in (
        "client/DiscoveryCache", "client/KubeClient", "client/LocalPortForward", "stream/ExecSession", "stream/PortForwardConnection",
        "writes/KubeWriter",
    )
}
# Rule 4.
FIXED_KINDS = PACKAGE + "core/KubeException"
# The public opt-in markers. None says "experimental"; InternalKubeKmpApi marks what internal.txt lists.
MARKERS = {"KubeClientImplementation", "KubeHandleImplementation", "KubeWriteApi", "InsecureTlsApi", "InternalKubeKmpApi"}
INTERNAL = "InternalKubeKmpApi"
# The modules whose dumps have the InternalKubeKmpApi plumbing, as `dumpsPlumbing` in the root build.gradle.kts says.
INTERNALS_DUMPED = ("kube-kmp-client", "kube-kmp-writes")
# The baseline that a 0.x build may have already: that of the first release with a promise.
FROZEN = "1.0.0"

HEADER = re.compile(r"^((?:\w+ )+)class (\S+)(?: : (.+))? \{$")
MEMBER = re.compile(r"^\t((?:\w+ )+)(fun|field) (\S+) (\S+)$")
PARAMETER = re.compile(r"\[*(?:[ZBCSIJFD]|L[^;]+;)")
MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
VERSION = re.compile(r"(\d+)\.(\d+)\.(\d+)(?:-[\w.]+)?")
KINDS = (".api", ".klib.api")

# A line of a klib dump: the declaration, and after // its signature, which has the parameters' types and not the result's.
DECLARATION = re.compile(r"^( *)(\S.*?) // (\S+/[^|]+)\|(.+)$")
KLIB_HEADER = re.compile(r"^((?:\w+ )*(?:class|interface|object)) \S+(?: : (.+))? \{$")
# The JVM dump says the same, and by better rules, but for `sealed`, which Declaration.sealed keeps.
KLIB_MODIFIERS = re.compile(r"^(?:(?:final|open|abstract|sealed) )+")


class BaselineError(Exception):
    pass


class Member:
    def __init__(self, modifiers, kind, name, descriptor):
        self.modifiers, self.name, self.descriptor = set(modifiers.split()), name, descriptor
        self.key = (kind, name, descriptor)
        self.text = f"{modifiers}{kind} {name} {descriptor}"

    @property
    def parameters(self):
        return PARAMETER.findall(self.descriptor[1:self.descriptor.index(")")])


class Type:
    def __init__(self, modifiers, name, supertypes):
        self.modifiers, self.name = set(modifiers.split()), name
        self.supertypes = supertypes.split(", ") if supertypes else []
        self.members = {}

    def constructors(self):
        return [m for m in self.members.values() if m.name == "<init>"]

    def callers_extend(self):
        """Whether code outside the library may implement it and so has to have every abstract member."""
        if "annotation" in self.modifiers:
            return False
        if "interface" in self.modifiers:
            return self.name not in LIBRARY_ONLY
        return "abstract" in self.modifiers and any("synthetic" not in c.modifiers for c in self.constructors())


def parse(text: str, source: str) -> dict:
    """The types of a JVM dump by name. A line it cannot read is an error: it would otherwise be held by nothing."""
    types, current = {}, None
    for number, line in enumerate(text.splitlines(), 1):
        header, member = HEADER.match(line), MEMBER.match(line)
        if header and current is None:
            current = types[header[2]] = Type(*header.groups())
        elif member and current is not None:
            found = Member(*member.groups())
            current.members[found.key] = found
        elif line == "}" and current is not None:
            current = None
        elif line:
            raise BaselineError(f"{source}:{number}: not a line of a JVM dump: {line}")
    if not types:
        raise BaselineError(f"{source}: no class in it")
    return types


def all_supertypes(name: str, world: dict) -> list:
    """Every supertype, nearest first, as far as the dumps know them."""
    found, queue = [], list(world[name].supertypes) if name in world else []
    while queue:
        supertype = queue.pop(0)
        if supertype not in found:
            found.append(supertype)
            queue += world[supertype].supertypes if supertype in world else []
    return found


def hidden_rightly(old: Member, now: Type) -> bool:
    """Rule 1: a public constructor takes what the hidden one took and more, and has defaults."""
    for new in now.constructors():
        count = len(new.parameters)
        if "synthetic" in new.modifiers or count <= len(old.parameters) or new.parameters[:len(old.parameters)] != old.parameters:
            continue
        twin = "(" + "".join(new.parameters) + "I" * ((count + 31) // 32) + MARKER + ")V"
        if ("fun", "<init>", twin) in now.members:
            return True
    return False


def member_problem(old: Member, owner: Type, now: Type, world: dict):
    new = now.members.get(old.key)
    if new is None and old.name != "<init>" and "static" not in old.modifiers:
        above = [world[s] for s in all_supertypes(now.name, world) if s in world]
        new = next((t.members[old.key] for t in above if old.key in t.members), None)
    if new is None:
        return "gone"
    lost, gained = old.modifiers - new.modifiers, new.modifiers - old.modifiers
    if "public" in lost:
        return "no longer public"
    if "static" in lost | gained:
        return "static or not has changed"
    if "abstract" in gained:
        return "now abstract"
    if "final" in gained and (old.key[0] == "field" or "final" not in owner.modifiers):
        return "now final"
    if "synthetic" in gained:
        if old.name != "<init>":
            return "now hidden"
        if not hidden_rightly(old, now):
            return "now hidden, and no public constructor takes its parameters and further ones, with defaults, after them"
    return None


def compare_type(old: Type, now: Type, world: dict) -> list:
    problems = []
    lost, gained = old.modifiers - now.modifiers, now.modifiers - old.modifiers
    if "public" in lost:
        problems.append("no longer public")
    for word in ("interface", "annotation"):
        if word in lost | gained:
            problems.append(f"{word} or not has changed")
    problems += [f"now {word}" for word in ("final", "abstract", "synthetic") if word in gained]
    supertypes = all_supertypes(now.name, world)
    problems += [f"no longer a {s}" for s in old.supertypes if s not in supertypes]
    for member in old.members.values():
        problem = member_problem(member, old, now, world)
        if problem:
            problems.append(f"{problem}: {member.text}")
    if old.callers_extend():
        problems += [f"a new supertype, and callers implement it: {s}" for s in now.supertypes if s not in old.supertypes]
        problems += [
            f"a new abstract member, and callers implement it: {m.text}"
            for key, m in now.members.items() if key not in old.members and "abstract" in m.modifiers
        ]
    return problems


def compare(old_dumps: dict, new_dumps: dict) -> list:
    """What code compiled against [old_dumps] (module to types) loses with [new_dumps]."""
    world = {name: t for types in new_dumps.values() for name, t in types.items()}
    problems = []
    for module, types in old_dumps.items():
        for name, old in types.items():
            now = new_dumps[module].get(name)
            found = ["the class is gone"] if now is None else compare_type(old, now, world)
            problems += [f"{module}: {name}: {p}" for p in found]
    before = {name for types in old_dumps.values() for name in types}
    if FIXED_KINDS in before:
        problems += [
            f"a new direct kind of KubeException, make it a subtype of one there is: {name}"
            for name, t in world.items() if FIXED_KINDS in t.supertypes and name not in before
        ]
    return problems


class Declaration:
    def __init__(self, owner, path, rest, text):
        self.owner, self.path, self.text = owner, path, KLIB_MODIFIERS.sub("", text)
        self.signature = f"{path}|{rest}"
        self.in_owner = self.signature[len(owner):]
        header = KLIB_HEADER.match(text)
        self.kind = KLIB_MODIFIERS.sub("", header[1]) if header else None
        self.sealed = bool(header) and "sealed" in header[1].split()
        self.supertypes = [re.sub("<.*", "", t) for t in split(header[2])] if header and header[2] else []


def split(text: str) -> list:
    """[text] at the commas that stand in no brackets."""
    parts, depth = [""], 0
    for char in text.replace("->", "\0"):
        depth += (char in "<(") - (char in ">)")
        if char == "," and depth == 0:
            parts.append("")
        else:
            parts[-1] += char
    return [part.strip().replace("\0", "->") for part in parts]


def parse_klib(text: str, source: str) -> dict:
    """The declarations of a klib dump by signature. Like parse, an error for a line it cannot read."""
    found, owners = {}, []
    for number, line in enumerate(text.splitlines(), 1):
        declaration = DECLARATION.match(line)
        if line.startswith("//") or not line.strip():
            continue
        if line.strip() == "}" and owners:
            owners.pop()
        elif declaration:
            _, text, path, rest = declaration.groups()
            new = Declaration(owners[-1] if owners else "", path, rest, text)
            found[new.signature] = new
            if text.endswith("{"):
                owners.append(path)
        else:
            raise BaselineError(f"{source}:{number}: not a line of a klib dump: {line}")
    return found


def jvm_name(path: str) -> str:
    """a.b/C.D of a klib dump as the JVM dump has it: a/b/C$D"""
    package, _, name = path.rpartition("/")
    return package.replace(".", "/") + "/" + name.replace(".", "$")


def declaration_problem(old: Declaration, world: dict):
    new = world.get(old.signature)
    if new is None and old.owner and "<init>" not in old.path:
        above, queue = [], [old.owner]
        classes = {d.path: d for d in world.values() if d.kind}
        while queue:
            name = queue.pop(0)
            above.append(name)
            queue += [s for s in (classes[name].supertypes if name in classes else []) if s not in above]
        new = next((d for d in world.values() if d.owner in above and d.in_owner == old.in_owner), None)
    if new is None:
        return "gone or with other types"
    if old.kind and new.sealed and not old.sealed:
        return "now sealed"
    if old.kind or new.kind:
        return None if new.kind in (old.kind, f"fun {old.kind}") else f"now {new.kind}"
    before, after = (d.text.replace(" = ...", "").removeprefix("const ") for d in (old, new))
    # A property may get a setter, and not lose it.
    if after != before and after != re.sub("^val ", "var ", before):
        return f"now {new.text}"
    if old.text.startswith("const ") and not new.text.startswith("const "):
        return "no longer const"
    before, after = ([p.endswith("= ...") for p in split(d.text[d.text.find("(") + 1:d.text.rfind(")")])] for d in (old, new))
    if any(had and not has for had, has in zip(before, after)):
        return "a parameter has lost its default"
    return None


def only_ios(jvm: dict, klibs: dict) -> list:
    """The classes at the top of a file that a klib dump has and no JVM dump: outside the promise, see the header."""
    types = {name for dump in jvm.values() for name in dump}
    return [
        f"{module}: {jvm_name(d.path)} is in no JVM dump, so only iOS has it: list it in experimental.txt"
        for module, declarations in klibs.items() for d in declarations.values()
        if d.kind and not d.owner and jvm_name(d.path) not in types
    ]


def orphans(jvm: dict) -> list:
    """The nested classes of a JVM dump whose outer class it leaves out, because only the outer one is marked internal."""
    return [
        f"{module}: {name} is there without the class around it: mark it {INTERNAL} too"
        for module, classes in jvm.items() for name in classes
        if "$" in name and name.rpartition("$")[0] not in classes
    ]


def compare_common(old_klibs: dict, new_klibs: dict) -> list:
    """What [new_klibs] lack of [old_klibs], each module to its declarations."""
    world = {signature: d for declarations in new_klibs.values() for signature, d in declarations.items()}
    problems = []
    for module, declarations in old_klibs.items():
        for declaration in declarations.values():
            problem = declaration_problem(declaration, world)
            if problem:
                problems.append(f"{module}: {declaration.path}: {problem}: {declaration.text}")
    return problems


# @SubclassOptInRequired wherever a line has it, but not in a comment: alone on its line, or before the declaration, at any
# indentation. Any annotation, to see past the others to the declaration.
SUBCLASS_OPT_IN = re.compile(r"(?<![\w.])@(?:kotlin\.)?SubclassOptInRequired\b")
ANY_ANNOTATION = re.compile(r"@(?:\w+:)?[\w.]+(?:\([^()\n]*\))?[ \t]*")
TYPE_HEADER = re.compile(r"^( *)(?:\w+ )*(?:class|interface|object) (\w+)")


def library_only_in_sources(file: Path, text: str) -> tuple:
    """The types of [text] that @SubclassOptInRequired marks, by their name in the JVM dump (an outer class before `$`), and
    a problem for a mark that is on no type."""
    package = re.search(r"^package (\S+)", text, re.M)
    prefix = package[1].replace(".", "/") + "/" if package else ""
    found, problems, owners, pending = set(), [], [], False
    for line in text.splitlines():
        indent = len(line) - len(line.lstrip(" "))
        stripped = line.strip()
        comment = stripped.startswith(("*", "//", "/*"))
        bare = " " * indent + ANY_ANNOTATION.sub("", stripped)
        header = None if comment else TYPE_HEADER.match(bare)
        if not comment and SUBCLASS_OPT_IN.search(line):
            pending = True
        if pending and not comment and bare.strip():
            if header:
                found.add(prefix + "$".join([name for at, name in owners if at < indent] + [header[2]]))
            else:
                problems.append(f"{file}: @SubclassOptInRequired on no class or interface: {stripped[:80]}")
            pending = False
        if header:
            owners = [(at, name) for at, name in owners if at < indent]
            owners.append((indent, header[2]))
        elif stripped == "}":
            owners = [(at, name) for at, name in owners if at < indent]
    return found, problems


def check_markers(root: Path) -> list:
    """The dumps show no annotation, so the sources have to agree with LIBRARY_ONLY and MARKERS."""
    markers, library_only, problems = set(), set(), []
    for module in MODULES:
        for file in sorted((root / module / "src").glob("*Main/**/*.kt")):
            text = file.read_text()
            markers |= set(re.findall(r"^@(?:kotlin\.)?RequiresOptIn\b[\s\S]*?^(public|internal) annotation class (\w+)", text, re.M))
            found, unplaced = library_only_in_sources(file.relative_to(root), text)
            library_only |= found
            problems += unplaced
    public = {name for visibility, name in markers if visibility == "public"}
    if public != MARKERS:
        problems.append(
            f"the public opt-in markers are {sorted(public)}, MARKERS has {sorted(MARKERS)}: list what an experimental one "
            "marks in experimental.txt, then add it to MARKERS"
        )
    if library_only != LIBRARY_ONLY:
        problems.append(f"@SubclassOptInRequired is on {sorted(library_only)}, LIBRARY_ONLY has {sorted(LIBRARY_ONLY)}")
    return problems


# What follows @InternalKubeKmpApi in a source file: further annotations, then the declaration.
ANNOTATION_LINE = re.compile(r"^\s*@")
CLASS_HEADER = re.compile(r"^( *)(?:(?!fun\b)\w+ )*(?:class|interface|object) (\w+)")
COMPANION = re.compile(r"^( *)(?:\w+ )*companion object\b")
FUN = re.compile(r"\bfun (?:<[^>]*> )?(?:[\w.?<>, *]+\.)?`?(\w+)`?\(")
PROPERTY = re.compile(r"\b(?:val|var) (?:<[^>]*> )?(?:[\w.?<>, *]+\.)?`?(\w+)`?\b")


def internal_in_sources(root: Path) -> dict:
    """What the sources of INTERNALS_DUMPED mark InternalKubeKmpApi: each name, as internal_key gives it, to its kind and
    the dumps it is in. A class is its name with its outer classes; a member, its class and its name; a function or a
    property at the top of a file, its name alone (the dumps put it into a class of the file, the klib dump does not)."""
    found = {}
    for module in INTERNALS_DUMPED:
        for file in sorted((root / module / "src").glob("*Main/**/*.kt")):
            source_set = file.relative_to(root / module / "src").parts[0]
            kinds = {"commonMain": {".api", ".klib.api"}, "jvmMain": {".api"}}.get(source_set, {".klib.api"})
            lines, owners, marked = file.read_text().splitlines(), [], False
            for line in lines:
                indent = len(line) - len(line.lstrip(" "))
                header, companion = CLASS_HEADER.match(line), COMPANION.match(line)
                if marked and not ANNOTATION_LINE.match(line):
                    outer = [name for at, name in owners if at < indent]
                    fun, prop = FUN.search(line), PROPERTY.search(line)
                    if header:
                        key, kind = ".".join(outer + [header[2]]), "class"
                    elif fun or prop:
                        key, kind = ".".join(outer + [(fun or prop)[1]]), "member"
                    else:
                        raise BaselineError(f"{file.relative_to(root)}: no declaration after @{INTERNAL}: {line.strip()}")
                    found.setdefault(key, (kind, set()))[1].update(kinds)
                    marked = False
                if re.match(rf"^\s*@{INTERNAL}\b", line):
                    marked = True
                if header or companion:
                    # A class without a body leaves its entry until the next class at its indentation or further out.
                    owners = [(at, name) for at, name in owners if at < indent]
                    owners.append((indent, header[2] if header else "Companion"))
                elif line.strip() == "}":
                    owners = [(at, name) for at, name in owners if at < indent]
    return found


def internal_key(entry: str) -> tuple:
    """The name of an entry of internal.txt as internal_in_sources writes it, whether it names a class, and its dump."""
    if "|" in entry:
        path = re.sub(r"\.<[gs]et-\w+>$", "", entry.split("|", 1)[0])
        return path.rpartition("/")[2], False, ".klib.api"
    if " " not in entry:
        return entry.rpartition("/")[2].replace("$", "."), True, ".api"
    owner, _, member = entry.split(" ", 1)[0].rpartition("/")[2].partition(".")
    member = member.removesuffix("$default")
    accessor = re.fullmatch(r"(?:get|set|is)([A-Z])(\w*)", member)
    if accessor:
        member = accessor[1].lower() + accessor[2]
    # A class of a file: FooKt, Foo_jvmKt.
    if re.fullmatch(r"\w+Kt", owner) and "$" not in owner:
        return member, False, ".api"
    return f"{owner.replace('$', '.')}.{member}", False, ".api"


def check_internal(root: Path, entries: list) -> list:
    """internal.txt lists what the sources of INTERNALS_DUMPED mark InternalKubeKmpApi, and nothing else."""
    marked, listed = internal_in_sources(root), {}
    for entry in entries:
        key, is_class, dump = internal_key(entry)
        listed.setdefault(key, set()).add(("class" if is_class else "member", dump))
    problems = []
    for key, (kind, dumps) in sorted(marked.items()):
        if kind == "class":
            if ("class", ".api") not in listed.get(key, set()):
                problems.append(f"internal.txt lacks the class {key}, which is marked {INTERNAL}")
        else:
            problems += [
                f"internal.txt lacks {key} in the {dump} dump, which is marked {INTERNAL}"
                for dump in sorted(dumps) if ("member", dump) not in listed.get(key, set())
            ]
    for key in sorted(listed):
        kind, dumps = marked.get(key, (None, set()))
        if any(listed_kind != kind or listed_kind == "member" and dump not in dumps for listed_kind, dump in listed[key]):
            problems.append(f"internal.txt names {key}, which the sources of {', '.join(INTERNALS_DUMPED)} do not mark {INTERNAL} so")
    return problems


# The markers whose opt-in a caller of a promised declaration must not newly need. The other three are held otherwise:
# KubeClientImplementation and KubeHandleImplementation by LIBRARY_ONLY, InternalKubeKmpApi by the dumps and internal.txt.
CALLER_MARKERS = ("KubeWriteApi", "InsecureTlsApi")
OPT_INS = "opt-ins.txt"
OPT_INS_HEADER = (
    "# Written by `api_baseline.py take`: the public declarations that need an opt-in to KubeWriteApi or InsecureTlsApi.\n"
    "# `check` refuses such an opt-in on a declaration of this release that is not listed here. A name has a line for each\n"
    "# declaration so marked, overloads included.\n"
)
# With a use-site target, such as @property:KubeWriteApi, and after the ( of a primary constructor.
MARKER_USE = re.compile(rf"(?<![\w.:])@(?:\w+:)?(?:[\w.]+\.)?({'|'.join(CALLER_MARKERS)})\b")
LEADING_ANNOTATIONS = re.compile(r"^(?:\s*@(?:\w+:)?[\w.]+(?:\([^()]*\))?)*\s*")
TYPEALIAS = re.compile(r"\btypealias (\w+)")
NOT_PUBLIC = re.compile(r"\b(?:private|internal)\s")


def opt_ins_in_sources(root: Path) -> collections.Counter:
    """Each public declaration of the main sources of MODULES marked with one of CALLER_MARKERS, as `Marker
    package/Name`, with the number of declarations so marked. The name is that of internal_in_sources with the package
    before it, and `<init>` for a constructor; overloads share it."""
    found = collections.Counter()
    for module in MODULES:
        for file in sorted((root / module / "src").glob("*Main/**/*.kt")):
            text = file.read_text()
            package = re.search(r"^package (\S+)", text, re.M)
            package = package[1] if package else ""
            owners, pending = [], []
            for line in text.splitlines():
                indent = len(line) - len(line.lstrip(" "))
                stripped = line.strip()
                # A class whose annotations stand on its own line, such as `@KubeWriteApi public class X(`, is an owner too.
                bare = " " * indent + LEADING_ANNOTATIONS.sub("", line)
                header, companion = CLASS_HEADER.match(bare), COMPANION.match(bare)
                comment = stripped.startswith(("*", "//", "/*"))
                use = None if comment else MARKER_USE.search(line)
                declaration = None
                if use:
                    pending += MARKER_USE.findall(line)
                    rest = LEADING_ANNOTATIONS.sub("", line[use.end():])
                    rest = LEADING_ANNOTATIONS.sub("", MARKER_USE.sub("", rest))
                    if rest:
                        declaration = rest
                elif pending and not comment and stripped and not ANNOTATION_LINE.match(line):
                    declaration = line
                if pending and declaration is not None:
                    outer = [name for at, name in owners if at < indent]
                    # A mark after the name of the class on its line is on its constructor or a parameter of it.
                    named = header and re.search(rf"\b(?:class|interface|object) {header[2]}\b", line)
                    if use and named and use.start() > named.end():
                        outer.append(header[2])
                    fun, prop = FUN.search(declaration), PROPERTY.search(declaration)
                    alias = TYPEALIAS.search(declaration)
                    if re.match(r"\s*(?:\w+ )*constructor\b", declaration):
                        name = ".".join(outer + ["<init>"])
                    elif alias:
                        name = ".".join(outer + [alias[1]])
                    elif CLASS_HEADER.match(declaration) or COMPANION.match(declaration):
                        inner = CLASS_HEADER.match(declaration)
                        name = ".".join(outer + [inner[2] if inner else "Companion"])
                    elif fun or prop:
                        name = ".".join(outer + [(fun or prop)[1]])
                    else:
                        raise BaselineError(f"{file.relative_to(root)}: no declaration after @{pending[0]}: {stripped}")
                    if not NOT_PUBLIC.search(declaration.split("(")[0]):
                        found.update(f"{marker} {package}/{name}" for marker in pending)
                    pending = []
                if header or companion:
                    owners = [(at, name) for at, name in owners if at < indent]
                    owners.append((indent, header[2] if header else "Companion"))
                elif stripped == "}":
                    owners = [(at, name) for at, name in owners if at < indent]
    return found


def declared(name: str, jvm: dict, klib: dict) -> bool:
    """Whether the dumps of a release have the declaration that opt_ins_in_sources calls [name]: the klib dump by its
    path, and for what only the JVM has the JVM dump, a class by its name, a member by its name or its accessor."""
    if any(d.path == name for declarations in klib.values() for d in declarations.values()):
        return True
    types = {n: t for dump in jvm.values() for n, t in dump.items()}
    if jvm_name(name) in types:
        return True
    package, _, path = name.rpartition("/")
    owner, _, member = path.rpartition(".")
    if owner:
        candidates = [types.get(jvm_name(f"{package}/{owner}"))]
    else:
        prefix = package.replace(".", "/") + "/"
        candidates = [t for n, t in types.items() if n.startswith(prefix) and "/" not in n[len(prefix):] and n.endswith("Kt")]
    names = {member, member + "$default"} | {f"{verb}{member[:1].upper()}{member[1:]}" for verb in ("get", "set", "is")}
    return any(m.name in names for t in candidates if t for m in t.members.values())


def number(version: str) -> tuple:
    found = VERSION.fullmatch(version)
    if not found:
        raise BaselineError(f"not a version: {version}")
    return tuple(int(part) for part in found.groups())


class Repository:
    def __init__(self, root: Path):
        self.root = root
        self.baselines = root / "compatibility/api-baseline"

    def version(self) -> str:
        found = re.search(r'^    version = "([^"]+)"$', (self.root / "build.gradle.kts").read_text(), re.M)
        if not found:
            raise BaselineError("build.gradle.kts: no version")
        return found[1]

    def taken(self) -> list:
        return sorted((p.name for p in self.baselines.iterdir() if p.is_dir()), key=number)

    def read(self, directory) -> dict:
        """The texts of one set of dumps by file name. [directory] gives the folder of a module."""
        texts = {}
        for module in MODULES:
            for name in (module + kind for kind in KINDS):
                file = directory(module) / name
                if not file.is_file():
                    raise BaselineError(f"{file.relative_to(self.root)} is missing")
                texts[name] = file.read_text()
        return texts

    def today(self) -> dict:
        return self.read(lambda module: self.root / module / "api")

    def baseline(self, version: str) -> dict:
        return self.read(lambda _: self.baselines / version)

    def check(self, release: bool = False) -> list:
        major, minor, patch = number(self.version())
        own, taken, today = f"{major}.{minor}.0", self.taken(), self.today()
        problems = check_markers(self.root) + check_internal(self.root, self.internal())
        unused = without(today, self.unpromised())[1]
        problems += [f"experimental.txt or internal.txt names what no dump has: {entry}" for entry in unused]
        # The freeze before 1.0.0, see the header.
        frozen = major == 0 and FROZEN in taken
        if major == 0 and not taken:
            problems.append("there is no baseline")
        problems += [
            f"{v}: a baseline later than the build, which is {self.version()}"
            for v in taken if number(v) > (major, minor, patch) and not (frozen and v == FROZEN)
        ]
        if frozen:
            problems += self.differences(FROZEN, today)
        if major:
            before = [f"{major}.{m}.0" for m in range(minor)]
            problems += [f"{v}: the folder of its baseline is gone" for v in before if v not in taken]
            if own in taken:
                problems += self.differences(own, today)
            elif patch or release:
                problems.append(f"{own} has no baseline")
            else:
                print(f"api_baseline.py: {own} has no baseline yet. Take it last, right before the release is tagged.")
        # Without what is unpromised today: a declaration that a release promised stays promised, and one that later
        # turns internal or experimental is as gone as one that is deleted. (The dumps of INTERNALS_DUMPED still have it.)
        new = read_dumps(without(today, self.unpromised())[0])
        problems += only_ios(*new) + orphans(new[0])
        opt_ins = opt_ins_in_sources(self.root)
        for version in taken:
            # 0.x: there only until 1.0.0 has its own.
            if number(version)[0] in (major, 0):
                old = read_dumps(self.baseline(version))
                found = compare(old[0], new[0]) + compare_common(old[1], new[1]) + self.new_opt_ins(version, old, opt_ins)
                problems += [f"{version}: {p}" for p in found]
        return problems

    def new_opt_ins(self, version: str, old: tuple, today: set) -> list:
        """What code compiled against [version] calls and that now needs an opt-in it did not need then."""
        then = self.opt_ins(version)
        if then is None:
            return [] if number(version)[0] == 0 else [f"{OPT_INS} is missing: the baseline was taken without it"]
        problems = []
        for entry in sorted(today - then):
            marker, name = entry.split(" ", 1)
            if not declared(name, *old):
                continue
            if then[entry]:
                problems.append(
                    f"{name} is marked {marker} {today[entry]} times, {then[entry]} in {version}: one that callers compiled "
                    f"against {version} call without the opt-in may now need it. A new overload needs a name of its own"
                )
            else:
                problems.append(f"{name} now needs the opt-in {marker}, and callers compiled against {version} do not have it")
        return problems

    def opt_ins(self, version: str):
        """The entries of the opt-ins.txt of [version], each with the number of its lines, or None without one."""
        file = self.baselines / version / OPT_INS
        if not file.is_file():
            return None
        return collections.Counter(line for line in file.read_text().splitlines() if line and not line.startswith("#"))

    def differences(self, version: str, today: dict) -> list:
        """What a release ships is its baseline, without what is experimental or internal, and its opt-ins.txt."""
        taken, problems = self.baseline(version), []
        then = self.opt_ins(version)
        if then is not None:
            now = opt_ins_in_sources(self.root)
            changed = [f"-{entry}" for entry in sorted((then - now).elements())]
            changed += [f"+{entry}" for entry in sorted((now - then).elements())]
            if changed:
                problems.append(
                    f"{version}: {OPT_INS} is not what the sources mark. If {version} is not released, delete its folder and "
                    "take it again:\n    " + "\n    ".join(changed[:10])
                )
        shipped = without(today, self.unpromised())[0]
        for name, text in taken.items():
            before, after = ([line for line in dump.splitlines() if line] for dump in (text, shipped[name]))
            lines = difflib.unified_diff(before, after, lineterm="", n=0)
            changed = [line for line in list(lines)[2:] if not line.startswith("@@")]
            if changed:
                problems.append(
                    f"{version}: {name} is not what its baseline has. An API that grows needs the next minor version in "
                    f"build.gradle.kts first; if {version} is not released, delete its folder and take it again:\n    "
                    + "\n    ".join(changed[:10])
                )
        return problems

    def listed(self, name: str) -> list:
        lines = (self.baselines / name).read_text().splitlines()
        return [line.strip() for line in lines if line.strip() and not line.startswith("#")]

    def experimental(self) -> list:
        return self.listed("experimental.txt")

    def internal(self) -> list:
        return self.listed("internal.txt")

    def unpromised(self) -> list:
        return self.experimental() + self.internal()

    def released(self, version: str) -> bool:
        tag = ["git", "-C", str(self.root), "rev-parse", "--verify", "--quiet", f"refs/tags/v{version}"]
        return subprocess.run(tag, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0

    def take(self, version: str) -> None:
        build = self.version()
        freeze = version == FROZEN and number(build)[0] == 0
        if not freeze and (version != build or number(version)[2] or "-" in version):
            raise BaselineError(f"a baseline is taken for the x.y.0 that the build has, and that is {build}, not {version}")
        directory = self.baselines / version
        if self.released(version):
            raise BaselineError(f"{version} is released: its baseline stays what it is in the tag v{version}")
        if directory.exists() and number(version)[0]:
            raise BaselineError(
                f"{version} has its baseline, which is never overwritten. If {version} was never released, delete "
                f"{directory.relative_to(self.root)} first"
            )
        problems = check_internal(self.root, self.internal())
        if problems:
            raise BaselineError("; ".join(problems))
        texts, unused = without(self.today(), self.unpromised())
        dumps = read_dumps(texts)
        problems = only_ios(*dumps) + orphans(dumps[0])
        if problems:
            raise BaselineError("; ".join(problems))
        if unused:
            raise BaselineError(f"experimental.txt or internal.txt names what no dump has: {unused}")
        for old in self.taken():
            if number(old)[0] == 0:
                shutil.rmtree(self.baselines / old)
        opt_ins = opt_ins_in_sources(self.root)
        directory.mkdir()
        for name, text in texts.items():
            (directory / name).write_text(text)
        (directory / OPT_INS).write_text(OPT_INS_HEADER + "".join(f"{entry}\n" for entry in sorted(opt_ins.elements())))


def read_dumps(texts: dict) -> tuple:
    """The JVM dumps and the klib dumps of [texts], each by module."""
    return ({m: parse(texts[f"{m}.api"], f"{m}.api") for m in MODULES},
            {m: parse_klib(texts[f"{m}.klib.api"], f"{m}.klib.api") for m in MODULES})


def without(texts: dict, entries: list) -> tuple:
    """The dumps without the classes and members that [entries] name, and the entries that name nothing."""
    unused, kept_texts = set(entries), {}
    for name, text in texts.items():
        kept, owner, dropping = [], "", None
        for line in text.splitlines(keepends=True):
            bare = line.rstrip("\n")
            header, member, klib = HEADER.match(bare), MEMBER.match(bare), DECLARATION.match(bare)
            names = []
            if klib:
                path = jvm_name(klib[3])
                names = [e for e in entries if e == f"{klib[3]}|{klib[4]}" or path == e and klib[2].endswith("{")]
            elif header:
                owner = header[2]
                names = [e for e in entries if owner == e or owner.startswith(e + "$")]
            elif member:
                names = [e for e in entries if e == f"{owner}.{member[3]} {member[4]}"]
            unused.difference_update(names)
            if dropping is None and names and (header or klib and klib[2].endswith("{")):
                # Up to the brace that closes it, at its own indentation.
                dropping = (klib[1] if klib else "") + "}"
            elif dropping is None and not names:
                kept.append(line)
            if bare == dropping:
                dropping = None
        kept_texts[name] = "".join(kept)
    return kept_texts, sorted(unused)


def main(arguments: list, root: Path) -> int:
    parser = argparse.ArgumentParser(description="Holds the public API to the dumps of a release.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check").add_argument("--release", action="store_true")
    commands.add_parser("take").add_argument("version")
    options = parser.parse_args(arguments)
    repository = Repository(root)
    try:
        if options.command == "take":
            repository.take(options.version)
            print(f"compatibility/api-baseline/{options.version} has today's dumps. Commit it.")
            return 0
        problems = repository.check(options.release)
    except BaselineError as error:
        print(f"api_baseline.py: {error}", file=sys.stderr)
        return 1
    if problems:
        print("The public API breaks what a release promised (README, \"What 1.x will keep\"):", file=sys.stderr)
        print("\n".join(f"  {p}" for p in problems), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], Path(__file__).resolve().parent.parent))
