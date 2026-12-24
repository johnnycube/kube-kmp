"""Self-test of api_baseline.py: what each rule of the README's "What 1.x will keep" refuses and allows."""

import contextlib
import io
import subprocess
import tempfile
import time
import unittest
from pathlib import Path

import api_baseline as api

P = api.PACKAGE
MARK = api.MARKER
CLIENT = f"""\
public abstract interface class {P}client/KubeClient : java/lang/AutoCloseable {{
	public abstract fun version (Ljava/lang/String;)Ljava/lang/Object;
	public static synthetic fun version$default (L{P}client/KubeClient;Ljava/lang/String;ILjava/lang/Object;)Ljava/lang/Object;
}}

public final class {P}client/KubeClients {{
	public static final field INSTANCE L{P}client/KubeClients;
	public final fun create (Ljava/util/List;)L{P}client/KubeClient;
}}

public final class {P}client/Disk {{
	public fun <init> (Ljava/lang/String;J)V
	public synthetic fun <init> (Ljava/lang/String;JI{MARK})V
	public final fun getId ()Ljava/lang/String;
	public final fun getSize ()J
}}

public abstract interface class {P}client/Check {{
	public abstract fun allows (I)Z
}}

public abstract class {P}core/KubeException : java/lang/Exception {{
}}

public class {P}core/KubeException$Unavailable : {P}core/KubeException {{
	public fun <init> (Ljava/lang/String;)V
	public fun advice ()Ljava/lang/String;
}}

public final class {P}core/KubeException$ClientClosed : {P}core/KubeException$Unavailable {{
	public fun <init> (Ljava/lang/String;)V
}}
"""
WRITES = f"""\
public abstract interface class {P}writes/SendCheck {{
	public abstract fun allows (L{P}writes/OutgoingWrite;)Z
}}

public final class {P}writes/WriteAction : java/lang/Enum {{
	public static final field REBOOT L{P}writes/WriteAction;
	public static final field SHUTDOWN L{P}writes/WriteAction;
	public static fun valueOf (Ljava/lang/String;)L{P}writes/WriteAction;
}}
"""
OLD_CONSTRUCTOR = "\tpublic fun <init> (Ljava/lang/String;J)V\n"
NEW_CONSTRUCTOR = (
    "\tpublic fun <init> (Ljava/lang/String;JZ)V\n"
    f"\tpublic synthetic fun <init> (Ljava/lang/String;JZI{MARK})V\n"
)
HIDDEN = OLD_CONSTRUCTOR.replace("public fun", "public synthetic fun")


K = "io.github.johnnycube.kubekmp."
# What the iOS targets share with CLIENT, as the klib dump has it.
KLIB = f"""\
// Klib ABI Dump
// Library unique name: <x>
final class {K}client/Disk {{ // {K}client/Disk|null[0]
    constructor <init>(kotlin/String, kotlin/Long = ...) // {K}client/Disk.<init>|<init>(kotlin.String;kotlin.Long){{}}[0]

    final val names // {K}client/Disk.names|{{}}names[0]
        final fun <get-names>(): kotlin.collections/List<kotlin/String> // {K}client/Disk.names.<get-names>|<get-names>(){{}}[0]
    final fun each(kotlin/Function1<kotlin/String, kotlin/Unit> = ..., kotlin/Int = ...) // {K}client/Disk.each|each(kotlin.Function1<kotlin.String,kotlin.Unit>;kotlin.Int){{}}[0]
}}

abstract interface {K}client/KubeClient : kotlin/AutoCloseable {{ // {K}client/KubeClient|null[0]
    abstract fun logs(kotlin/String): kotlinx.coroutines.flow/Flow<kotlin/String> // {K}client/KubeClient.logs|logs(kotlin.String){{}}[0]
    abstract suspend fun version(kotlin/String? = ...): kotlin/String // {K}client/KubeClient.version|version(kotlin.String?){{}}[0]

    final object Companion {{ // {K}client/KubeClient.Companion|null[0]
        final const val PORT // {K}client/KubeClient.Companion.PORT|{{}}PORT[0]
    }}
}}

abstract fun interface {K}client/Check {{ // {K}client/Check|null[0]
    abstract fun allows(kotlin/Int): kotlin/Boolean // {K}client/Check.allows|allows(kotlin.Int){{}}[0]
}}

final fun ({K}client/KubeClient).{K}client/writer(): kotlin/Any // {K}client/writer|writer@{K}client.KubeClient(){{}}[0]
final fun {K}client/take(kotlin/UInt): kotlin/Any // {K}client/take|take(kotlin.UInt){{}}[0]
"""


class CommonCodeTest(unittest.TestCase):
    """What only the klib dumps show of the code that iOS shares with the JVM."""

    def problems(self, *edits):
        klib = KLIB
        for before, after in edits:
            self.assertEqual(1, klib.count(before), before)
            klib = klib.replace(before, after)
        return api.compare_common({"c": api.parse_klib(KLIB, "k")}, {"c": api.parse_klib(klib, "k")})

    def refused(self, expected, *edits):
        problems = self.problems(*edits)
        self.assertEqual(1, len(problems), problems)
        self.assertIn(expected, problems[0])

    def test_results_and_type_arguments(self):
        self.assertEqual([], self.problems())
        self.refused("KubeClient.version: now suspend fun version", ("kotlin/String? = ...): kotlin/String //", "kotlin/String? = ...): kotlin/Int //"))
        self.refused("Disk.names.<get-names>: now fun", ("List<kotlin/String>", "List<kotlin/Int>"))
        self.refused("KubeClient.logs: now fun", ("Flow<kotlin/String>", "Flow<kotlin/Int>"))
        self.refused("now suspend fun version", ("= ...): kotlin/String //", "= ...): kotlin/String? //"))

    def test_type_arguments_of_a_parameter(self):
        self.refused("Disk.each: gone or with other types", ("Function1<kotlin/String, ", "Function1<kotlin/Int, "), ("Function1<kotlin.String,", "Function1<kotlin.Int,"))

    def test_a_lost_default_is_refused_and_a_new_one_passes(self):
        self.refused("Disk.<init>: a parameter has lost its default", ("kotlin/Long = ...", "kotlin/Long"))
        self.refused("Disk.each: a parameter has lost its default", ("kotlin/Unit> = ...", "kotlin/Unit>"))
        self.assertEqual([], self.problems(("constructor <init>(kotlin/String,", "constructor <init>(kotlin/String = ...,")))

    def test_const_and_fun_interface(self):
        self.refused("no longer const", ("const val PORT", "val PORT"))
        self.refused("Check: now interface", ("abstract fun interface", "abstract interface"))

    def test_a_type_that_turns_sealed_is_refused_and_one_that_opens_passes(self):
        # The JVM dump prints a sealed interface like an open one, and the JVM refuses who implements it.
        self.refused("KubeClient: now sealed", (f"abstract interface {K}client/KubeClient", f"sealed interface {K}client/KubeClient"))
        opened = api.parse_klib(KLIB, "k")
        closed = api.parse_klib(KLIB.replace(f"abstract interface {K}client/KubeClient", f"sealed interface {K}client/KubeClient"), "k")
        self.assertEqual([], api.compare_common({"c": closed}, {"c": opened}))

    def test_a_member_may_move_up_and_a_constructor_may_not(self):
        names = KLIB[KLIB.index("    final val names"):KLIB.index("    final fun each")]
        named = f"open class {K}client/Named {{ // {K}client/Named|null[0]\n{names.replace('client/Disk.', 'client/Named.')}}}\n\n"
        disk = f"final class {K}client/Disk {{"
        self.assertEqual([], self.problems((names, ""), (disk, named + disk.replace(" {", f" : {K}client/Named {{"))))
        constructor = KLIB[KLIB.index("    constructor"):KLIB.index("    final val names")]
        self.refused("<init>: gone", (constructor, ""))

    def test_nothing_is_skipped_for_its_name_on_the_jvm(self):
        # `take-s-VKNKU` there for the unsigned parameter, and any file name for the functions: @file:JvmName.
        self.refused("client/take: now fun", ("take(kotlin/UInt): kotlin/Any", "take(kotlin/UInt): kotlin/Int"))
        self.refused("client/writer: now", ("writer(): kotlin/Any", "writer(): kotlin/Int"))
        self.refused("client/take: gone", (f"final fun {K}client/take(kotlin/UInt): kotlin/Any // {K}client/take|take(kotlin.UInt){{}}[0]\n", ""))

    def test_a_property_may_get_a_setter_and_not_lose_it(self):
        setter = f"        final fun <set-names>(kotlin.collections/List<kotlin/String>) // {K}client/Disk.names.<set-names>|<set-names>(){{}}[0]\n"
        self.assertEqual([], self.problems(("final val names", "final var names"), ("    final fun each", setter + "    final fun each")))
        with_setter = KLIB.replace("final val names", "final var names")
        problems = api.compare_common({"c": api.parse_klib(with_setter, "k")}, {"c": api.parse_klib(KLIB, "k")})
        self.assertEqual(1, len(problems), problems)
        self.assertIn("Disk.names: now val names", problems[0])

    def test_a_line_that_is_no_dump_is_an_error(self):
        with self.assertRaises(api.BaselineError):
            api.parse_klib(KLIB + "something else\n", "k")


class RulesTest(unittest.TestCase):
    def problems(self, *edits):
        """What the check says when each (before, after) of [edits] is made in the dumps of a release."""
        client, writes = CLIENT, WRITES
        for before, after in edits:
            self.assertEqual(1, (client + writes).count(before), before)
            client, writes = client.replace(before, after), writes.replace(before, after)
        old = {"client": api.parse(CLIENT, "c"), "writes": api.parse(WRITES, "w")}
        return api.compare(old, {"client": api.parse(client, "c"), "writes": api.parse(writes, "w")})

    def allowed(self, *edits):
        self.assertEqual([], self.problems(*edits))

    def refused(self, expected, *edits):
        problems = self.problems(*edits)
        self.assertEqual(1, len(problems), problems)
        self.assertIn(expected, problems[0])

    def test_the_same_api_passes(self):
        self.allowed()

    def test_what_is_gone_is_refused(self):
        self.refused("gone: public final fun getSize ()J", ("\tpublic final fun getSize ()J\n", ""))
        self.refused("gone: public static final field INSTANCE", (f"\tpublic static final field INSTANCE L{P}client/KubeClients;\n", ""))
        start = CLIENT.index(f"public final class {P}client/KubeClients")
        end = CLIENT.index(f"public final class {P}client/Disk")
        self.refused("KubeClients: the class is gone", (CLIENT[start:end], ""))

    def test_a_member_belongs_to_its_class(self):
        # Every line is still there, in the wrong class.
        line = "\tpublic final fun getSize ()J\n"
        create = f"\tpublic final fun create (Ljava/util/List;)L{P}client/KubeClient;\n"
        self.refused("Disk: gone: public final fun getSize ()J", (line, ""), (create, create + line))

    def test_another_result_type_is_refused(self):
        self.refused("gone: public final fun getSize ()J", ("getSize ()J", "getSize ()Ljava/lang/Long;"))

    # Rule 1

    def test_1_a_last_property_with_the_old_constructor_hidden_passes(self):
        getter = "\tpublic final fun getSize ()J\n"
        self.allowed((OLD_CONSTRUCTOR, HIDDEN + NEW_CONSTRUCTOR), (getter, getter + "\tpublic final fun getCdrom ()Z\n"))

    def test_1_without_the_old_constructor_is_refused(self):
        self.refused("gone: public fun <init>", (OLD_CONSTRUCTOR, NEW_CONSTRUCTOR))

    def test_1_the_hidden_constructor_keeps_its_defaults(self):
        twin = f"\tpublic synthetic fun <init> (Ljava/lang/String;JI{MARK})V\n"
        self.refused("gone: public synthetic fun <init>", (OLD_CONSTRUCTOR, HIDDEN + NEW_CONSTRUCTOR), (twin, ""))

    def test_1_a_constructor_hidden_without_a_wider_one_is_refused(self):
        not_last = NEW_CONSTRUCTOR.replace("(Ljava/lang/String;JZ", "(ZLjava/lang/String;J")
        for constructors in (HIDDEN, HIDDEN + not_last, HIDDEN + NEW_CONSTRUCTOR.splitlines(keepends=True)[0]):
            self.refused("now hidden, and no public constructor", (OLD_CONSTRUCTOR, constructors))

    def test_1_more_than_32_parameters_have_two_masks(self):
        wide = "Ljava/lang/String;J" + "Z" * 31
        new = f"\tpublic fun <init> ({wide})V\n\tpublic synthetic fun <init> ({wide}II{MARK})V\n"
        self.allowed((OLD_CONSTRUCTOR, HIDDEN + new))

    # Rule 2

    def test_2_a_member_of_a_library_only_interface_passes(self):
        line = "\tpublic abstract fun version (Ljava/lang/String;)Ljava/lang/Object;\n"
        self.allowed((line, line + "\tpublic abstract fun containers (Ljava/lang/String;)Ljava/lang/Object;\n"))

    def test_2_a_member_callers_would_have_to_implement_is_refused(self):
        line = f"\tpublic abstract fun allows (L{P}writes/OutgoingWrite;)Z\n"
        self.refused("a new abstract member", (line, line + "\tpublic abstract fun name ()Ljava/lang/String;\n"))
        self.allowed((line, line + "\tpublic fun name ()Ljava/lang/String;\n"))
        self.refused("a new supertype", ("writes/SendCheck {", "writes/SendCheck : java/lang/AutoCloseable {"))

    # Rule 3

    def test_3_a_new_constant_passes_and_a_missing_one_is_refused(self):
        line = f"\tpublic static final field SHUTDOWN L{P}writes/WriteAction;\n"
        self.allowed((line, line + line.replace("SHUTDOWN", "UPGRADE")))
        self.refused("gone: public static final field SHUTDOWN", (line, ""))

    # Rule 4

    def test_4_a_failure_below_a_kind_passes_and_a_new_direct_kind_is_refused(self):
        def added(parent):
            closed = f"public final class {P}core/KubeException$ClientClosed"
            return closed, f"public final class {P}core/KubeException$New : {P}core/{parent} {{\n}}\n\n{closed}"

        self.allowed(added("KubeException$Unavailable"))
        self.refused("a new direct kind of KubeException", added("KubeException"))

    def test_4_a_failure_stays_below_its_kind(self):
        header = f"KubeException$ClientClosed : {P}core/KubeException"
        self.refused("ClientClosed: no longer a", (header + "$Unavailable", header))

    # Rule 5

    def test_5_an_overload_passes_and_a_further_parameter_is_refused(self):
        old = f"\tpublic final fun create (Ljava/util/List;)L{P}client/KubeClient;\n"
        new = old.replace("List;)", "List;I)")
        self.allowed((old, old + new))
        self.refused("gone: public final fun create", (old, new))
        self.refused("now hidden: public final fun create", (old, old.replace("final fun", "final synthetic fun") + new))

    # Class headers

    def test_a_header_grows_only_compatibly(self):
        disk = f"public final class {P}client/Disk {{"
        self.allowed((disk, f"public class {P}client/Disk : java/lang/Comparable {{"))
        self.refused("Disk: now abstract", (disk, f"public abstract class {P}client/Disk {{"))
        self.refused("Disk: no longer public", (disk, disk.replace("public", "protected")))
        unavailable = f"public class {P}core/KubeException$Unavailable"
        self.refused("Unavailable: now final", (unavailable, unavailable.replace("class", "final class")))
        self.refused("KubeClient: no longer a java/lang/AutoCloseable", ("KubeClient : java/lang/AutoCloseable {", "KubeClient {"))
        self.refused("KubeClient: interface or not", (f"abstract interface class {P}client/KubeClient ", f"abstract class {P}client/KubeClient "))

    def test_a_supertype_may_move_up(self):
        closed = f"public final class {P}core/KubeException$ClientClosed : {P}core/KubeException$Unavailable {{"
        middle = f"public class {P}core/Middle : {P}core/KubeException$Unavailable {{\n}}\n\n"
        self.allowed((closed, middle + closed.replace("KubeException$Unavailable", "Middle")))

    def test_member_modifiers(self):
        advice = "\tpublic fun advice ()Ljava/lang/String;\n"
        self.refused("now final", (advice, advice.replace("public", "public final")))
        self.refused("now abstract", (advice, advice.replace("public", "public abstract")))
        self.refused("static or not", (advice, advice.replace("public", "public static")))
        self.refused("no longer public", (advice, advice.replace("public", "protected")))
        size = "public final fun getSize ()J"
        self.allowed((size, size.replace("final ", "")))

    def test_a_member_may_move_up_to_a_supertype(self):
        disk = f"public final class {P}client/Disk {{"
        size = "\tpublic final fun getSize ()J\n"
        sized = f"public abstract class {P}client/Sized {{\n{size}}}\n\n"
        self.allowed((size, ""), (disk, sized + disk.replace("Disk {", f"Disk : {P}client/Sized {{")))

    def test_a_line_that_is_no_dump_is_an_error(self):
        for text in ("", "\tpublic fun a ()V\n", CLIENT + "something else\n"):
            with self.assertRaises(api.BaselineError):
                api.parse(text, "c")


SOURCES = {
    "kube-kmp-client/src/commonMain/kotlin/A.kt": """\
package io.github.johnnycube.kubekmp.client
@SubclassOptInRequired(KubeClientImplementation::class)
public interface KubeClient : AutoCloseable
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface LocalPortForward
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface DiscoveryCache
@RequiresOptIn(
    message = "x",
)
@Retention(AnnotationRetention.BINARY)
public annotation class KubeClientImplementation
@RequiresOptIn
internal annotation class KubeExceptionSubclass
""",
    "kube-kmp-writes/src/commonMain/kotlin/B.kt": """\
package io.github.johnnycube.kubekmp.writes
@RequiresOptIn
public annotation class KubeWriteApi
@SubclassOptInRequired(KubeHandleImplementation::class)
@KubeWriteApi
public interface KubeWriter
""",
    "kube-kmp-stream/src/commonMain/kotlin/C.kt": """\
package io.github.johnnycube.kubekmp.stream
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface ExecSession
@SubclassOptInRequired(KubeHandleImplementation::class)
public interface PortForwardConnection
""",
    "kube-kmp-core/src/commonMain/kotlin/D.kt": """\
package io.github.johnnycube.kubekmp.core
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
public annotation class KubeHandleImplementation
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
public annotation class InternalKubeKmpApi
""",
    "kube-kmp-transport/src/commonMain/kotlin/E.kt": """\
package io.github.johnnycube.kubekmp.transport
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "x")
@Retention(AnnotationRetention.BINARY)
public annotation class InsecureTlsApi
""",
}


class RepositoryTest(unittest.TestCase):
    """A repository of its own, with the dumps, the sources' markers and no baseline."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.baselines = self.root / "compatibility/api-baseline"
        self.baselines.mkdir(parents=True)
        self.experimental("# none\n")
        self.internal("# none\n")
        for path, text in SOURCES.items():
            self.write(path, text)
        for module in api.MODULES:
            self.dump(module, CLIENT if module == "kube-kmp-client" else WRITES)
            self.klib(module, KLIB if module == "kube-kmp-client" else "")
        self.version("0.5.0")

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)

    def version(self, version):
        self.write("build.gradle.kts", f'allprojects {{\n    version = "{version}"\n}}\n')

    def dump(self, module, text):
        self.write(f"{module}/api/{module}.api", text)

    def klib(self, module, text):
        self.write(f"{module}/api/{module}.klib.api", text)

    def grow(self, name):
        """The client's dump with one function more in Disk."""
        self.dump("kube-kmp-client", CLIENT.replace("\tpublic final fun getId", f"\tpublic final fun {name} ()I\n\tpublic final fun getId"))

    def release(self, *versions):
        """Takes the baseline of each x.y.0, and leaves the build at the last."""
        for version in versions:
            self.version(version)
            self.passes("take", version)

    def experimental(self, text):
        self.write("compatibility/api-baseline/experimental.txt", text)

    def internal(self, text):
        self.write("compatibility/api-baseline/internal.txt", text)

    def run_it(self, *arguments):
        errors = io.StringIO()
        with contextlib.redirect_stderr(errors), contextlib.redirect_stdout(io.StringIO()):
            code = api.main(list(arguments), self.root)
        return code, errors.getvalue()

    def passes(self, *arguments):
        self.assertEqual((0, ""), self.run_it(*arguments))

    def fails(self, expected, *arguments):
        code, errors = self.run_it(*arguments)
        self.assertEqual(1, code)
        self.assertIn(expected, errors)

    def test_a_break_fails_until_a_0_x_takes_a_new_baseline(self):
        self.fails("there is no baseline", "check")
        self.release("0.5.0")
        self.passes("check")
        self.grow("getNew")
        self.passes("check")
        self.dump("kube-kmp-client", CLIENT.replace("\tpublic final fun getSize ()J\n", ""))
        self.fails("0.5.0: kube-kmp-client: " + P + "client/Disk: gone: public final fun getSize ()J", "check")
        self.release("0.6.0")
        self.passes("check")
        self.assertEqual(["0.6.0"], [p.name for p in self.baselines.iterdir() if p.is_dir()])

    def test_a_common_declaration_is_held(self):
        self.release("0.5.0")
        self.klib("kube-kmp-client", KLIB.replace("Long = ...", "Long"))
        self.fails("client/Disk.<init>: a parameter has lost its default", "check")

    def test_1_0_0_is_held_to_0_5_0_until_it_has_its_own(self):
        self.release("0.5.0")
        self.version("1.0.0")
        self.passes("check")
        self.fails("1.0.0 has no baseline", "check", "--release")
        self.dump("kube-kmp-client", CLIENT.replace("\tpublic final fun getSize ()J\n", ""))
        self.fails("0.5.0: kube-kmp-client", "check")
        self.passes("take", "1.0.0")
        self.passes("check", "--release")
        self.assertFalse((self.baselines / "0.5.0").exists())
        self.fails("never overwritten", "take", "1.0.0")

    def test_take_takes_only_the_builds_own(self):
        self.release("1.0.0")
        for version in ("1.7.0", "2.0.0", "1.0.1", "0.6.0", "1.1.0-rc.1"):
            self.fails("that is 1.0.0, not " + version, "take", version)
        for version in ("1.0.1", "1.1.0-rc.1"):
            self.version(version)
            self.fails("a baseline is taken for the x.y.0", "take", version)

    def test_what_a_release_ships_is_its_baseline(self):
        # Taken too early, or grown on main after the release.
        self.release("1.0.0")
        self.grow("getLate")
        self.fails("+\tpublic final fun getLate ()I", "check")
        self.version("1.1.0")
        self.passes("check")
        self.fails("1.1.0 has no baseline", "check", "--release")
        self.passes("take", "1.1.0")
        self.grow("getNew")
        self.fails("1.1.0: kube-kmp-client.api is not what its baseline has", "check")

    def test_a_patch_adds_nothing(self):
        self.release("1.0.0")
        self.version("1.0.1")
        self.passes("check", "--release")
        self.grow("getPatch")
        self.fails("1.0.0: kube-kmp-client.api is not what its baseline has", "check")
        self.version("1.1.1")
        self.fails("1.1.0 has no baseline", "check")

    def test_every_minor_of_1_x_is_held(self):
        self.release("1.0.0")
        self.version("1.1.0")
        constant = f"\tpublic static final field UPGRADE L{P}writes/WriteAction;\n"
        grown = WRITES.replace("\tpublic static fun valueOf", constant + "\tpublic static fun valueOf")
        self.dump("kube-kmp-writes", grown)
        self.passes("take", "1.1.0")
        self.version("1.2.0")
        self.passes("check")
        self.dump("kube-kmp-writes", WRITES)
        self.fails("1.1.0: kube-kmp-writes: " + P + "writes/WriteAction: gone: public static final field UPGRADE", "check")
        self.dump("kube-kmp-writes", grown.replace("REBOOT", "RESTART"))
        self.fails("1.0.0: kube-kmp-writes", "check")

    def test_a_folder_that_is_gone_or_of_a_later_version(self):
        self.release("1.0.0", "1.1.0")
        self.version("1.2.0")
        (self.baselines / "1.1.0").rename(self.baselines / "1.7.0")
        self.fails("1.1.0: the folder of its baseline is gone", "check")
        self.fails("1.7.0: a baseline later than the build", "check")

    def test_2_0_0_may_break(self):
        self.release("1.0.0")
        self.version("2.0.0")
        self.dump("kube-kmp-writes", WRITES.replace("REBOOT", "RESTART"))
        self.passes("check")
        self.fails("2.0.0 has no baseline", "check", "--release")

    def test_a_released_baseline_is_not_taken_again_when_its_folder_is_gone(self):
        git = ["git", "-C", str(self.root), "-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false",
               "-c", "tag.gpgsign=false", "-c", "core.hooksPath=/dev/null"]
        for command in (["init", "-q"], ["commit", "-q", "--allow-empty", "-m", "x"], ["tag", "v1.0.0"]):
            subprocess.run(git + command, check=True)
        self.version("1.0.0")
        self.fails("1.0.0 is released", "take", "1.0.0")

    def test_a_folder_that_is_no_module_is_not_read(self):
        self.release("0.5.0")
        self.dump("consumer-check", "anything")
        self.klib("consumer-check", "anything")
        self.passes("check")
        dumps = {f"{m}{kind}" for m in api.MODULES for kind in api.KINDS}
        self.assertEqual(dumps | {api.OPT_INS}, {p.name for p in (self.baselines / "0.5.0").iterdir()})

    def test_a_module_without_its_dump_fails(self):
        self.passes("take", "0.5.0")
        (self.root / "kube-kmp-config/api/kube-kmp-config.api").unlink()
        self.fails("kube-kmp-config.api is missing", "check")

    def test_what_is_experimental_is_left_out_when_taken(self):
        version = f"{P}client/KubeClient.version (Ljava/lang/String;)Ljava/lang/Object;"
        self.experimental(f"# three\n{P}client/Disk\n{version}\n{K}client/KubeClient.version|version(kotlin.String?){{}}[0]\n")
        self.release("1.0.0")
        taken = (self.baselines / "1.0.0/kube-kmp-client.api").read_text()
        common = (self.baselines / "1.0.0/kube-kmp-client.klib.api").read_text()
        for text in (taken, common):
            self.assertNotIn("client/Disk", text)
            self.assertIn("client/KubeClient", text)
        self.assertNotIn("abstract fun version", taken)
        self.assertNotIn("suspend fun version", common)
        self.assertIn("suspend fun version", KLIB)
        self.passes("check", "--release")
        # A patch may change what is experimental.
        start, end = CLIENT.index(f"public final class {P}client/Disk"), CLIENT.index(f"public abstract interface class {P}client/Check")
        self.dump("kube-kmp-client", CLIENT[:start] + CLIENT[end:])
        self.version("1.0.1")
        self.passes("check")

    def test_what_only_ios_has_goes_into_experimental_and_never_into_a_baseline(self):
        darwin = f"final class {K}client/Darwin {{ // {K}client/Darwin|null[0]\n    constructor <init>() // {K}client/Darwin.<init>|<init>(){{}}[0]\n}}\n"
        self.klib("kube-kmp-client", KLIB + darwin)
        self.fails(f"kube-kmp-client: {P}client/Darwin is in no JVM dump", "take", "0.5.0")
        self.experimental(f"{P}client/Darwin\n")
        self.passes("take", "0.5.0")
        self.assertNotIn("Darwin", (self.baselines / "0.5.0/kube-kmp-client.klib.api").read_text())
        self.passes("check")
        # A later one, and one that goes, are no matter of the promise.
        self.klib("kube-kmp-client", KLIB)
        self.experimental("")
        self.passes("check")
        self.klib("kube-kmp-client", KLIB + darwin)
        self.fails(f"kube-kmp-client: {P}client/Darwin is in no JVM dump", "check")

    def test_a_kind_nested_in_an_internal_class_is_no_promise_by_accident(self):
        kind = f"\npublic final class {P}client/Frame$Kind {{\n\tpublic fun <init> ()V\n}}\n"
        self.dump("kube-kmp-client", CLIENT + kind)
        self.fails(f"kube-kmp-client: {P}client/Frame$Kind is there without the class around it", "take", "0.5.0")
        self.dump("kube-kmp-client", CLIENT)
        self.passes("take", "0.5.0")
        self.dump("kube-kmp-client", CLIENT + kind)
        self.fails(f"kube-kmp-client: {P}client/Frame$Kind is there without the class around it", "check")

    def test_experimental_later_frees_nothing(self):
        self.release("1.0.0")
        self.experimental(f"{P}client/Disk\n")
        self.fails("1.0.0: kube-kmp-client.api is not what its baseline has", "check")
        self.version("1.1.0")
        self.fails("1.0.0: kube-kmp-client: " + P + "client/Disk: the class is gone", "check")
        self.experimental("# none\n")
        self.dump("kube-kmp-client", CLIENT.replace("\tpublic final fun getSize ()J\n", ""))
        self.fails("gone: public final fun getSize ()J", "check")

    def test_experimental_names_what_there_is(self):
        self.experimental(f"{P}client/Gone\n")
        self.fails("names what no dump has", "take", "0.5.0")

    def test_a_new_marker_or_library_only_interface_has_to_be_classified(self):
        self.passes("take", "0.5.0")
        self.write("kube-kmp-client/src/jvmMain/kotlin/C.kt", "package x\n@RequiresOptIn\npublic annotation class ExperimentalX\n")
        self.fails("ExperimentalX", "check")
        self.write("kube-kmp-client/src/jvmMain/kotlin/C.kt", "package x\n@SubclassOptInRequired(Y::class)\npublic fun interface Z\n")
        self.fails("x/Z", "check")

    def test_a_long_line_of_annotations_is_read_in_linear_time(self):
        self.write("kube-kmp-client/src/jvmMain/kotlin/C.kt", "@SubclassOptInRequired() @" + " @" * 100_000 + "\n")
        started = time.monotonic()
        problems = api.check_markers(self.root)
        self.assertLess(time.monotonic() - started, 2)
        self.assertEqual(1, len(problems))
        self.assertIn("@SubclassOptInRequired on no class or interface", problems[0])

    def test_a_library_only_interface_is_found_on_one_line_and_nested(self):
        self.passes("take", "0.5.0")
        path = "kube-kmp-client/src/commonMain/kotlin/C.kt"
        one_line = "package x\n@SubclassOptInRequired(KubeHandleImplementation::class) public interface DiscoveryFetcher\n"
        self.write(path, one_line)
        self.fails("x/DiscoveryFetcher", "check")
        nested = (
            "package x\n"
            "/** @SubclassOptInRequired in a comment is none. */\n"
            "public class Outer {\n"
            "    @Suppress(\"x\")\n"
            "    @kotlin.SubclassOptInRequired(KubeHandleImplementation::class)\n"
            "    @Deprecated(\"y\")\n"
            "    public sealed interface Inner\n"
            "}\n"
        )
        self.write(path, nested)
        self.fails("x/Outer$Inner", "check")
        self.write(path, nested.replace("    @kotlin.Sub", "    // @kotlin.Sub"))
        self.passes("check")
        self.write(path, "package x\n@SubclassOptInRequired(KubeHandleImplementation::class)\npublic fun handle(): Int = 0\n")
        self.fails("@SubclassOptInRequired on no class or interface", "check")


    # Opt-ins

    def test_a_promised_declaration_needs_no_new_opt_in(self):
        source = "package io.github.johnnycube.kubekmp.client\npublic class Disk(id: String) {\n    public val names: List<String>\n}\n"
        path = "kube-kmp-client/src/commonMain/kotlin/Disk.kt"
        self.write(path, source.replace("public class", "@KubeWriteApi\npublic class"))
        self.release("1.0.0")
        self.assertIn(f"KubeWriteApi {K}client/Disk\n", (self.baselines / f"1.0.0/{api.OPT_INS}").read_text())
        self.version("1.1.0")
        self.passes("check")
        # Dropping an opt-in is allowed, adding one to what 1.0.0 had is not.
        self.write(path, source)
        self.passes("check")
        self.write(path, source.replace("    public val", "    @InsecureTlsApi public val"))
        self.fails(f"1.0.0: {K}client/Disk.names now needs the opt-in InsecureTlsApi", "check")
        # A declaration 1.0.0 did not have may need one.
        self.write(path, source.replace("    public val", "    @InsecureTlsApi\n    public fun later(): Int\n    public val"))
        self.passes("check")
        # What only the JVM has, and the constructor.
        jvm = "package io.github.johnnycube.kubekmp.client\npublic object KubeClients {\n    @KubeWriteApi\n    public fun create(): Int\n}\n"
        self.write("kube-kmp-client/src/jvmMain/kotlin/Clients.kt", jvm)
        self.fails(f"{K}client/KubeClients.create now needs the opt-in KubeWriteApi", "check")
        self.write("kube-kmp-client/src/jvmMain/kotlin/Clients.kt", "")
        self.write(path, source.replace("Disk(", "Disk @InsecureTlsApi constructor("))
        self.fails(f"{K}client/Disk.<init> now needs the opt-in InsecureTlsApi", "check")

    def test_an_overload_that_gets_the_mark_of_its_namesake_is_refused(self):
        path = "kube-kmp-client/src/commonMain/kotlin/Apply.kt"
        source = (
            "package io.github.johnnycube.kubekmp.client\n"
            "public class Disk(id: String) {\n"
            "    @KubeWriteApi\n"
            "    public fun apply(target: String): Int = 0\n"
            "    public fun apply(target: String, extra: Int): Int = 0\n"
            "}\n"
        )
        jvm = CLIENT.replace("\tpublic final fun getId", "\tpublic final fun apply (Ljava/lang/String;)I\n"
                             "\tpublic final fun apply (Ljava/lang/String;I)I\n\tpublic final fun getId")
        self.dump("kube-kmp-client", jvm)
        self.write(path, source)
        self.release("1.0.0")
        self.version("1.1.0")
        self.passes("check")
        # The overload 1.0.0 had without the mark gets it: callers of 1.0.0 stop compiling.
        self.write(path, source.replace("    public fun apply(target: String, extra", "    @KubeWriteApi\n    public fun apply(target: String, extra"))
        self.fails(f"{K}client/Disk.apply is marked KubeWriteApi 2 times, 1 in 1.0.0", "check")
        # Dropping the mark of the other leaves their number, which is left to the review.
        self.write(path, source.replace("    @KubeWriteApi\n    public fun apply(target: String): Int", "    public fun apply(target: String): Int")
                   .replace("    public fun apply(target: String, extra", "    @KubeWriteApi\n    public fun apply(target: String, extra"))
        self.passes("check")

    def test_a_name_marked_twice_is_listed_twice(self):
        path = "kube-kmp-client/src/commonMain/kotlin/Apply.kt"
        source = "package x\n@KubeWriteApi\npublic fun apply(): Int = 0\n@KubeWriteApi\npublic fun apply(a: Int): Int = 0\n"
        self.write(path, source)
        self.passes("take", "1.0.0")
        self.assertEqual(2, (self.baselines / f"1.0.0/{api.OPT_INS}").read_text().count("KubeWriteApi x/apply\n"))
        self.passes("check")
        self.write(path, source.replace("@KubeWriteApi\npublic fun apply(a", "public fun apply(a"))
        self.fails("-KubeWriteApi x/apply", "check")

    def test_the_opt_ins_of_the_sources(self):
        source = (
            "package x.y\n"
            "/** Needs [KubeWriteApi]: @KubeWriteApi in a comment is none. */\n"
            "public sealed interface Trust {\n"
            "    public class Insecure @InsecureTlsApi constructor() : Trust\n"
            "    @KubeWriteApi @InsecureTlsApi\n"
            "    @Throws(Exception::class)\n"
            "    public fun both(): Int\n"
            "    @KubeWriteApi\n"
            "    private class Hidden\n"
            "}\n"
            "@OptIn(KubeWriteApi::class)\n"
            "public fun opted(): Int = 0\n"
            "@KubeWriteApi public val KubeClient.top: Int get() = 0\n"
            "@io.github.johnnycube.kubekmp.transport.InsecureTlsApi\n"
            "public class Named\n"
        )
        self.write("kube-kmp-core/src/commonMain/kotlin/T.kt", source)
        self.assertEqual(
            {"InsecureTlsApi x.y/Trust.Insecure.<init>", "KubeWriteApi x.y/Trust.both", "InsecureTlsApi x.y/Trust.both",
             "KubeWriteApi x.y/top", "InsecureTlsApi x.y/Named", "KubeWriteApi io.github.johnnycube.kubekmp.writes/KubeWriter"},
            set(api.opt_ins_in_sources(self.root)),
        )

    def test_the_opt_ins_after_a_parenthesis_with_a_target_and_on_a_type_alias(self):
        source = (
            "package x.y\n"
            "public class Options(@KubeWriteApi public val first: Int, public val second: Int)\n"
            "public class Settings(\n"
            "    @property:KubeWriteApi public val third: Int,\n"
            ")\n"
            "@InsecureTlsApi public class Marked(public val plain: Int) {\n"
            "    @InsecureTlsApi public constructor() : this(0)\n"
            "    @KubeWriteApi\n"
            "    public val inner: Int = 0\n"
            "}\n"
            "@KubeWriteApi\n"
            "public typealias Alias = Options\n"
        )
        self.write("kube-kmp-core/src/commonMain/kotlin/T.kt", source)
        self.assertEqual(
            {"KubeWriteApi x.y/Options.first", "KubeWriteApi x.y/Settings.third", "InsecureTlsApi x.y/Marked",
             "InsecureTlsApi x.y/Marked.<init>", "KubeWriteApi x.y/Marked.inner", "KubeWriteApi x.y/Alias",
             "KubeWriteApi io.github.johnnycube.kubekmp.writes/KubeWriter"},
            set(api.opt_ins_in_sources(self.root)),
        )

    def test_a_parameter_of_a_promised_constructor_needs_no_new_opt_in(self):
        path = "kube-kmp-client/src/commonMain/kotlin/Disk.kt"
        source = "package io.github.johnnycube.kubekmp.client\npublic class Disk(public val names: List<String>)\n"
        self.write(path, source)
        self.release("1.0.0")
        self.version("1.1.0")
        self.write(path, source.replace("(public", "(@KubeWriteApi public"))
        self.fails(f"1.0.0: {K}client/Disk.names now needs the opt-in KubeWriteApi", "check")
        self.write(path, source.replace("(public", "(@property:KubeWriteApi public"))
        self.fails(f"1.0.0: {K}client/Disk.names now needs the opt-in KubeWriteApi", "check")
        # A new type alias may need one.
        self.write(path, source + "@KubeWriteApi\npublic typealias Disks = List<Disk>\n")
        self.passes("check")

    def test_the_opt_ins_of_its_own_baseline_are_the_sources(self):
        path = "kube-kmp-client/src/commonMain/kotlin/Disk.kt"
        source = "package io.github.johnnycube.kubekmp.client\n@KubeWriteApi\npublic class Disk(id: String)\n"
        self.write(path, source)
        self.passes("take", "1.0.0")
        self.passes("check")
        # Dropped before the tag: the baseline would still list it, and a later 1.x could put it back unseen.
        self.write(path, source.replace("@KubeWriteApi\n", ""))
        self.fails(f"1.0.0: {api.OPT_INS} is not what the sources mark", "check")
        self.version("1.0.0")
        self.fails(f"-KubeWriteApi {K}client/Disk", "check", "--release")
        self.write(path, source.replace("public class Disk", "public class Disk @InsecureTlsApi constructor"))
        self.fails(f"+InsecureTlsApi {K}client/Disk.<init>", "check")

    def test_a_1_x_baseline_without_its_opt_ins_fails(self):
        self.release("1.0.0")
        (self.baselines / f"1.0.0/{api.OPT_INS}").unlink()
        self.fails(f"1.0.0: {api.OPT_INS} is missing", "check")

    # The freeze before 1.0.0

    def test_a_0_x_build_is_held_to_the_frozen_1_0_0(self):
        self.passes("take", "1.0.0")
        self.passes("check")
        self.grow("getLate")
        self.fails("1.0.0: kube-kmp-client.api is not what its baseline has", "check")
        self.fails("never overwritten", "take", "1.0.0")
        self.dump("kube-kmp-client", CLIENT)
        self.version("1.0.0")
        self.passes("check", "--release")

    def test_the_freeze_takes_1_0_0_alone(self):
        for version in ("1.1.0", "2.0.0", "1.0.1"):
            self.fails("that is 0.5.0, not " + version, "take", version)
        self.passes("take", "1.0.0")
        (self.baselines / "1.0.0").rename(self.baselines / "1.1.0")
        self.fails("1.1.0: a baseline later than the build", "check")

    def test_the_freeze_replaces_a_0_x_baseline(self):
        self.release("0.5.0")
        self.passes("take", "1.0.0")
        self.assertEqual(["1.0.0"], [p.name for p in self.baselines.iterdir() if p.is_dir()])

    # InternalKubeKmpApi

    def test_internal_plumbing_is_left_out_and_held_to_the_sources(self):
        marked = "package io.github.johnnycube.kubekmp.client\n@InternalKubeKmpApi\npublic class Disk(id: String)\n"
        self.write("kube-kmp-client/src/commonMain/kotlin/Disk.kt", marked)
        self.fails("internal.txt lacks the class Disk", "take", "1.0.0")
        self.internal(f"# the plumbing\n{P}client/Disk\n")
        self.passes("take", "1.0.0")
        for kind in api.KINDS:
            self.assertNotIn("client/Disk", (self.baselines / f"1.0.0/kube-kmp-client{kind}").read_text())
        # Plumbing may change in any release.
        self.dump("kube-kmp-client", CLIENT.replace("\tpublic final fun getSize ()J\n", ""))
        self.version("1.0.0")
        self.passes("check", "--release")
        self.write("kube-kmp-client/src/commonMain/kotlin/Disk.kt", marked.replace("@InternalKubeKmpApi\n", ""))
        self.fails("internal.txt names Disk, which the sources", "check")

    def test_what_a_release_promised_does_not_turn_internal(self):
        self.release("1.0.0")
        self.version("1.1.0")
        marked = "package io.github.johnnycube.kubekmp.client\n@InternalKubeKmpApi\npublic class Disk(id: String)\n"
        self.write("kube-kmp-client/src/commonMain/kotlin/Disk.kt", marked)
        self.internal(f"{P}client/Disk\n")
        self.fails("1.0.0: kube-kmp-client: " + P + "client/Disk: the class is gone", "check")
        self.fails("1.0.0: kube-kmp-client: " + K + "client/Disk: gone or with other types", "check")
        # Nor experimental.
        self.write("kube-kmp-client/src/commonMain/kotlin/Disk.kt", marked.replace("@InternalKubeKmpApi\n", ""))
        self.internal("# none\n")
        self.experimental(f"{P}client/Disk.getSize ()J\n")
        self.fails("1.0.0: kube-kmp-client: " + P + "client/Disk: gone: public final fun getSize ()J", "check")

    def test_an_internal_member_is_listed_in_both_dumps(self):
        version = f"{P}client/KubeClient.version (Ljava/lang/String;)Ljava/lang/Object;"
        common = f"{K}client/KubeClient.version|version(kotlin.String?){{}}[0]"
        source = (
            "package io.github.johnnycube.kubekmp.client\n"
            "@SubclassOptInRequired(KubeClientImplementation::class)\n"
            "public interface KubeClient : AutoCloseable {\n"
            "    /** Not for callers. */\n"
            "    @InternalKubeKmpApi\n"
            "    @Throws(Exception::class)\n"
            "    public suspend fun version(node: String? = null): String\n"
            "}\n"
        )
        self.write("kube-kmp-client/src/commonMain/kotlin/A.kt", SOURCES["kube-kmp-client/src/commonMain/kotlin/A.kt"].replace(
            "public interface KubeClient : AutoCloseable\n", ""))
        self.write("kube-kmp-client/src/commonMain/kotlin/K.kt", source)
        self.internal(version + "\n")
        self.fails("internal.txt lacks KubeClient.version in the .klib.api dump", "take", "1.0.0")
        self.internal(f"{version}\n{common}\n")
        self.passes("take", "1.0.0")
        self.assertNotIn("abstract fun version", (self.baselines / "1.0.0/kube-kmp-client.api").read_text())
        self.assertNotIn("suspend fun version", (self.baselines / "1.0.0/kube-kmp-client.klib.api").read_text())
        # Only for the JVM: the JVM dump alone.
        self.write("kube-kmp-client/src/jvmMain/kotlin/K.kt", source)
        (self.root / "kube-kmp-client/src/commonMain/kotlin/K.kt").unlink()
        self.fails("internal.txt names KubeClient.version", "check")

    def test_the_names_of_internal_entries(self):
        self.assertEqual(("Disk", True, ".api"), api.internal_key(f"{P}client/Disk"))
        self.assertEqual(("Disk.Part", True, ".api"), api.internal_key(f"{P}client/Disk$Part"))
        self.assertEqual(("Disk.size", False, ".api"), api.internal_key(f"{P}client/Disk.getSize ()J"))
        self.assertEqual(("Disk.each", False, ".api"), api.internal_key(f"{P}client/Disk.each$default (I)V"))
        self.assertEqual(("forward", False, ".api"), api.internal_key(f"{P}client/LocalPortForward_jvmKt.forward ()V"))
        self.assertEqual(("Disk.names", False, ".klib.api"), api.internal_key(f"{K}client/Disk.names.<get-names>|<get-names>(){{}}[0]"))
        self.assertEqual(("writer", False, ".klib.api"), api.internal_key(f"{K}client/writer|writer@{K}client.KubeClient(){{}}[0]"))

    def test_internal_names_what_there_is(self):
        self.write("kube-kmp-client/src/commonMain/kotlin/Gone.kt", "package x\n@InternalKubeKmpApi\npublic object Gone\n")
        self.internal(f"{P}client/Gone\n")
        self.fails("names what no dump has", "take", "1.0.0")
        self.fails("names what no dump has", "check")

    def test_a_nested_class_and_a_companion_are_named_with_their_owner(self):
        source = (
            "package x\n"
            "public class Outer(\n"
            "    val a: Int,\n"
            ") {\n"
            "    @InternalKubeKmpApi\n"
            "    public class Inner\n"
            "\n"
            "    public companion object {\n"
            "        @InternalKubeKmpApi\n"
            "        public fun parse(text: String): Outer = TODO()\n"
            "    }\n"
            "}\n"
            "\n"
            "public class Bodiless(val b: Int)\n"
            "\n"
            "@InternalKubeKmpApi\n"
            "public val JsonObject.size: Int get() = 0\n"
        )
        self.write("kube-kmp-writes/src/jvmMain/kotlin/O.kt", source)
        found = api.internal_in_sources(self.root)
        self.assertEqual({"Outer.Inner": ("class", {".api"}), "Outer.Companion.parse": ("member", {".api"}), "size": ("member", {".api"})}, found)


if __name__ == "__main__":
    unittest.main()
