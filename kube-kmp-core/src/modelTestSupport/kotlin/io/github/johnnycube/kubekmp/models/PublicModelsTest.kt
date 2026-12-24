package io.github.johnnycube.kubekmp.models

import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.util.IdentityHashMap
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Instant

/**
 * No public class is a data class (docs/decisions/0004-api-that-can-grow.md), so `equals`, `hashCode` and `toString` are
 * written by hand, and a property can be forgotten in one of them. The root build adds this test to every module and names
 * the module's JVM dump. Every public class there that declares `equals` is built from sample values:
 * - with a public constructor, each constructor parameter is changed on its own, and the change has to show in `equals` and
 *   `hashCode`, and in `toString` unless [SUMMARIZED] gives the reason. A parameter that no second sample value builds the
 *   class with fails the test unless [UNCHANGED] names it.
 * - without one (ServerOrigin, WebUrl and the like), its factories build a few, and two of them have to be equal exactly when
 *   their public properties are.
 *
 * Every instance also has to equal one built from structurally equal copies of its values (new strings, lists and maps), so
 * an `equals` that compares by identity fails; and every [Samples.SECRET] holds [Samples.SENTINEL], which no `toString` may
 * show. Exceptions are keyed by the class's binary name and the property.
 */
class PublicModelsTest {
    private val dump = File(System.getProperty("kubekmp.models.dump") ?: fail("kubekmp.models.dump is not set"))

    init {
        Samples.published = constructorsOf(dump.parentFile.parentFile.parentFile)
    }

    @Test
    fun everyParameterTakesPartInEqualsHashCodeAndToString() {
        val problems = classesOf(dump.readLines()).filter { it.second }.flatMap { check(load(it.first)) }
        assertEquals(emptyList(), problems, dump.name)
    }

    @Test
    fun classesFromFactoriesAreEqualExactlyWhenTheirPropertiesAre() {
        val problems = classesOf(dump.readLines()).filter { !it.second }.flatMap { checkByProperties(load(it.first)) }
        assertEquals(emptyList(), problems, dump.name)
    }

    private fun load(name: String): Class<*> = Class.forName(name.replace('/', '.'))

    private fun check(type: Class<*>): List<String> {
        val constructor = constructorOf(type) ?: return listOf("${type.name}: no public constructor")
        val parameters = parametersOf(constructor)
        val bases = Samples.working(constructor, parameters).take(BASES).toList()
        val first = bases.firstOrNull() ?: return listOf("${type.name}: no sample values build it")
        val problems = mutableListOf<String>()
        val instance = build(constructor, first)!!
        val same = build(constructor, first.map(Samples::copyOf)) ?: return listOf("${type.name}: copies of its values do not build it")
        if (instance != same || instance.hashCode() != same.hashCode()) problems += "${type.name}: equal values, unequal instances"
        if (instance.equals(Any())) problems += "${type.name}: equals an instance of another class"
        val getters = gettersOf(type)
        val shown = mutableListOf(instance)
        for (index in parameters.indices) {
            // The first values that build it with this parameter changed alone: parameters can depend on each other.
            val change = bases.firstNotNullOfOrNull { base -> changeOf(constructor, parameters, base, index) }
            val property = change?.let { propertyChanged(getters, it.before, it.after) }
            val label = "${type.name}.${property ?: "#$index"}"
            if (change != null) shown.addAll(listOf(change.before, change.after))
            when {
                change == null -> if (label !in UNCHANGED) problems += "$label: no other sample value builds it"
                change.before == change.after || change.after == change.before -> problems += "$label: not in equals"
                // Only values that hash apart can be asked to: a Secret hashes to 0.
                change.before.hashCode() == change.after.hashCode() && change.from.hashCode() != change.to.hashCode() &&
                    label !in UNHASHED -> problems += "$label: not in hashCode"
                change.before.toString() == change.after.toString() && label !in SUMMARIZED &&
                    !Samples.hidden(parameters[index]) -> problems += "$label: not in toString"
            }
        }
        if (shown.any { Samples.SENTINEL in it.toString() }) problems += "${type.name}: toString shows the value of a Secret"
        return problems
    }

    private fun checkByProperties(type: Class<*>): List<String> {
        val pool = Samples.of(type).filterNotNull()
        if (pool.size < 2) return if (type.name in NOT_BUILT) emptyList() else listOf("${type.name}: its factories build fewer than two")
        val getters = gettersOf(type)
        val problems = mutableListOf<String>()
        for (a in pool) {
            val copy = Samples.copyOf(a)
            if (copy === a) problems += "${type.name}: no copy of its values"
            if (a != copy || a.hashCode() != copy.hashCode()) problems += "${type.name}: equal values, unequal instances"
            if (Samples.SENTINEL in a.toString()) problems += "${type.name}: toString shows the value of a Secret"
            for (b in pool) {
                if (a === b) continue
                val differing = getters.filter { !Samples.same(value(it, a), value(it, b)) }
                if (differing.isEmpty()) {
                    if (a != b || a.hashCode() != b.hashCode()) problems += "${type.name}: equal properties, unequal instances"
                    continue
                }
                val label = "${type.name}.${propertyName(differing.first())}"
                when {
                    a == b -> problems += "$label: not in equals"
                    a.hashCode() == b.hashCode() && differing.any { value(it, a).hashCode() != value(it, b).hashCode() } &&
                        label !in UNHASHED -> problems += "$label: not in hashCode"
                    a.toString() == b.toString() && label !in SUMMARIZED -> problems += "$label: not in toString"
                }
            }
        }
        return problems.distinct()
    }

    private class Change(val before: Any, val after: Any, val from: Any?, val to: Any?)

    private fun changeOf(constructor: Constructor<*>, parameters: List<Type>, base: List<Any?>, index: Int): Change? {
        val before = build(constructor, base) ?: return null
        return Samples.of(parameters[index]).filter { !Samples.same(it, base[index]) }.firstNotNullOfOrNull { value ->
            build(constructor, base.toMutableList().also { it[index] = value })?.let { Change(before, it, base[index], value) }
        }
    }

    private fun gettersOf(type: Class<*>): List<Method> = type.methods.filter {
        it.parameterCount == 0 && (it.name.startsWith("get") || it.name.startsWith("is")) &&
            it.declaringClass != Any::class.java && !Modifier.isStatic(it.modifiers) && it.name != "getClass"
    }

    private fun value(getter: Method, of: Any): Any? = runCatching { getter.invoke(of) }.getOrNull()

    private fun propertyName(getter: Method): String =
        if (getter.name.startsWith("is")) getter.name else getter.name.removePrefix("get").replaceFirstChar { it.lowercase() }

    /** The name of the property whose value differs between the two instances, if one does. */
    private fun propertyChanged(getters: List<Method>, a: Any, b: Any): String? =
        getters.firstOrNull { !Samples.same(value(it, a), value(it, b)) }?.let(::propertyName)

    private companion object {
        val MARKER: Class<*> = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        const val BASES = 300
        val CLASS = Regex("""^public (final |abstract |open |sealed )*class (\S+) """)
        const val CORE = "io.github.johnnycube.kubekmp.core"
        const val MANAGED_FIELDS = "the manager, the operation, the subresource and the size of the fields only"
        const val PATCH_BODY = "a patch body can hold a Secret's data; its length only"

        /** Parameters that no second sample value builds the class with, and why. None so far. */
        val UNCHANGED = emptySet<String>()

        /** Classes whose factories the samples cannot call twice, and why. */
        val NOT_BUILT = mapOf(
            "$CORE.FieldSet" to "built only from the managedFields of an object, which the samples do not make",
        ).keys

        /** Properties that toString leaves out or sums up on purpose, and why. */
        val SUMMARIZED = mapOf(
            "io.github.johnnycube.kubekmp.auth.oidc.RefreshResult\$Success.tokens" to
                "TokenResponse prints its tokens masked: two that differ in a token only print the same",
            "io.github.johnnycube.kubekmp.auth.oidc.ServerAllowList.identityKey" to "prints the number of servers only",
            "io.github.johnnycube.kubekmp.auth.oidc.ServerBinding\$Allowed.updatedList" to
                "ServerAllowList prints the number of servers only",
            "io.github.johnnycube.kubekmp.client.LogLine.text" to "a log line can hold anything; its length only",
            "io.github.johnnycube.kubekmp.config.ClusterEntry.server" to
                "may carry user info; printed only when it parses as a URL, without it",
            "io.github.johnnycube.kubekmp.config.ClusterEntry.certificateAuthorityData" to "printed as present or not",
            "io.github.johnnycube.kubekmp.config.ClusterEntry.certificateAuthorityFile" to "printed as present or not",
            "io.github.johnnycube.kubekmp.client.DeleteResult\$Object.obj" to "KubeObject prints its kind and name only",
            "$CORE.TableRow.obj" to "KubeObject prints its kind and name only",
            "io.github.johnnycube.kubekmp.client.Patch\$Apply.body" to PATCH_BODY,
            "io.github.johnnycube.kubekmp.client.Patch\$Json.body" to PATCH_BODY,
            "io.github.johnnycube.kubekmp.client.Patch\$Merge.body" to PATCH_BODY,
            "io.github.johnnycube.kubekmp.client.Patch\$StrategicMerge.body" to PATCH_BODY,
            "io.github.johnnycube.kubekmp.testing.FakeCall.body" to "a request body can hold a Secret's data; its length only",
            "$CORE.KubeWarning.agent" to "the server's text: the code and the length of the text only",
            "$CORE.KubeWarning.text" to "the server's text: the code and the length of the text only",
            "$CORE.ManagedFieldsEntry.apiVersion" to MANAGED_FIELDS,
            "$CORE.ManagedFieldsEntry.time" to MANAGED_FIELDS,
            "$CORE.ManagedFieldsEntry.fieldsType" to MANAGED_FIELDS,
            "$CORE.ManagedFieldsEntry.fields" to MANAGED_FIELDS,
            "$CORE.ManagedFieldsEntry.fieldsUnreadable" to MANAGED_FIELDS,
            "io.github.johnnycube.kubekmp.stream.ExecOptions.command" to "a command line can hold a password; the number of words only",
            "$CORE.Secret.#0" to "the value is never printed",
        ).keys

        /** Properties that hashCode leaves out on purpose, and why. */
        val UNHASHED = mapOf(
            "$CORE.Secret.#0" to "every Secret hashes to 0, so that a hash tells nothing about the value",
        ).keys

        /** The constructors in the JVM dumps of all modules under [root], by the binary name of their class. */
        fun constructorsOf(root: File): Map<String, Set<String>> {
            val found = HashMap<String, MutableSet<String>>()
            val dumps = root.listFiles().orEmpty().mapNotNull { File(it, "api/${it.name}.api").takeIf(File::isFile) }
            for (file in dumps) {
                var name: String? = null
                for (line in file.readLines()) {
                    CLASS.find(line)?.let { name = it.groupValues[2].replace('/', '.') }
                    val init = line.substringAfter("fun <init> ", "")
                    if (init.isNotEmpty() && name != null) found.getOrPut(name!!) { HashSet() } += init.trim()
                }
            }
            return found
        }

        /** The classes of the dump that declare `equals` and are no object, with whether they have a public constructor. */
        fun classesOf(lines: List<String>): List<Pair<String, Boolean>> {
            val found = mutableListOf<Pair<String, Boolean>>()
            var name: String? = null
            var equals = false
            var constructor = false
            var single = false
            for (line in lines) {
                val header = CLASS.find(line)
                when {
                    header != null -> {
                        name = header.groupValues[2]
                        equals = false
                        constructor = false
                        single = false
                    }
                    "public fun equals (Ljava/lang/Object;)Z" in line -> equals = true
                    "fun <init> (" in line -> constructor = true
                    "static final field INSTANCE L$name;" in line -> single = true
                    line == "}" -> {
                        if (name != null && equals && !single) found += name to constructor
                        name = null
                    }
                }
            }
            return found
        }

        /**
         * The public constructor with the most parameters. A class with a value class parameter, such as a Duration, has a
         * private one and a synthetic bridge that ends with the marker; without default values the bridge is the shorter.
         */
        fun constructorOf(type: Class<*>): Constructor<*>? {
            if (Modifier.isAbstract(type.modifiers)) return null
            val listed = type.constructors.filter(Samples::isPublished)
            val public = listed.filter { !it.isSynthetic && MARKER !in it.parameterTypes }
            return public.maxByOrNull { it.parameterCount }
                ?: listed.filter { it.isSynthetic && it.parameterTypes.lastOrNull() == MARKER }.minByOrNull { it.parameterCount }
        }

        fun parametersOf(constructor: Constructor<*>): List<Type> =
            constructor.genericParameterTypes.toList().let { if (constructor.isSynthetic) it.dropLast(1) else it }

        fun build(constructor: Constructor<*>, values: List<Any?>): Any? =
            runCatching { constructor.newInstance(*Samples.arguments(constructor, values)) }.getOrNull()
    }
}

/** Sample values per type. A list is made once, so the same index gives the same instance: some types compare by identity. */
private object Samples {
    /** What every sample Secret holds; no toString may show it. */
    const val SENTINEL = "s3ntinel"
    const val SECRET = "io.github.johnnycube.kubekmp.core.Secret"
    private const val KUBE_OBJECT = "io.github.johnnycube.kubekmp.core.KubeObject"
    private const val OBJECT_REF = "io.github.johnnycube.kubekmp.core.ObjectRef"
    private const val RESOURCE_REF = "io.github.johnnycube.kubekmp.core.ResourceRef"
    private const val LIBRARY = "io.github.johnnycube.kubekmp."

    /**
     * The constructors of the library's classes as the JVM dumps list them, by class: a private constructor that the
     * companion calls has a public synthetic accessor, which skips the checks and must not build samples.
     */
    var published: Map<String, Set<String>> = emptyMap()
    private const val TRIES = 3000
    private const val SHA256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private const val PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
    private const val VARIANTS = 5
    private const val FACTORY_VARIANTS = 8
    private const val FACTORY_TRIES = 3000

    /** Names, URLs, SHA-256 digests in hex and PEM bundles: what the models validate. */
    private val STRINGS = listOf(
        "a1", "b2", "https://a1.example:6443", "v1", "c-3", SHA256, SHA256.reversed(), "https://b2.example", PEM, PEM + PEM,
        "https", "https://b2.example/p?q=1#f",
    )
    private const val ELEMENTS = 8
    private val marker: Class<*> = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
    private val cache = HashMap<String, List<Any?>>()
    private val making = HashSet<String>()

    /** How to build a structurally equal copy of a sample, by the sample. */
    private val recipes = IdentityHashMap<Any, () -> Any?>()

    fun same(a: Any?, b: Any?): Boolean = a === b || a == b

    /** A type whose value toString hides. */
    fun hidden(type: Type): Boolean = raw(type).name == SECRET

    /** A value equal to [value] that shares no string, collection or model with it, where it can be built again. */
    fun copyOf(value: Any?): Any? {
        // Equal to themselves only, on purpose: an exception, and a KubeObject (its KDoc: "Equality is identity").
        if (value == null || value is Throwable || value.javaClass.name == KUBE_OBJECT) return value
        recipes[value]?.let { return it() }
        return when (value) {
            is String -> String(value.toCharArray())
            is ByteArray -> value.copyOf()
            is List<*> -> value.map(::copyOf)
            is Set<*> -> value.mapTo(LinkedHashSet(), ::copyOf)
            is Map<*, *> -> value.entries.associateTo(LinkedHashMap()) { copyOf(it.key) to copyOf(it.value) }
            else -> value
        }
    }

    fun arguments(constructor: Constructor<*>, values: List<Any?>): Array<Any?> =
        (if (constructor.isSynthetic) values + null else values).toTypedArray()

    /** Values that build an instance: the first of every list, then one other at a time, then random combinations. */
    fun working(constructor: Constructor<*>, parameters: List<Type>): Sequence<List<Any?>> =
        combinations(parameters).filter { runCatching { constructor.newInstance(*arguments(constructor, it)) }.isSuccess }

    private fun combinations(parameters: List<Type>): Sequence<List<Any?>> {
        val lists = parameters.map { of(it).ifEmpty { return emptySequence() } }
        val random = Random(lists.size)
        val choices = sequence {
            yield(lists.map { 0 })
            for (index in lists.indices) for (choice in lists[index].indices) yield(List(lists.size) { if (it == index) choice else 0 })
            repeat(TRIES) { yield(lists.map { random.nextInt(it.size) }) }
        }
        return choices.distinct().map { choice -> choice.mapIndexed { index, it -> lists[index][it] } }
    }

    /** The values of a type, and null last: reflection cannot tell a nullable parameter, a null for another fails to build. */
    fun of(type: Type): List<Any?> {
        val key = type.typeName
        cache[key]?.let { return it }
        if (!making.add(key)) return emptyList()
        try {
            val values = make(type)
            return (if (raw(type).isPrimitive) values else values + null).also { cache[key] = it }
        } finally {
            making.remove(key)
        }
    }

    private fun raw(type: Type): Class<*> = when (type) {
        is Class<*> -> type
        is ParameterizedType -> type.rawType as Class<*>
        is WildcardType -> raw(type.upperBounds.first())
        else -> Any::class.java
    }

    private fun argument(type: Type, index: Int): Type =
        ((type as? ParameterizedType)?.actualTypeArguments?.getOrNull(index) ?: Any::class.java)
            .let { if (it is WildcardType) it.upperBounds.first() else it }

    private fun make(type: Type): List<Any?> {
        val raw = raw(type)
        return when {
            raw == String::class.java -> STRINGS
            raw == Int::class.javaPrimitiveType || raw == Int::class.javaObjectType -> listOf(1, 2, 3, 443)
            raw == Long::class.javaPrimitiveType || raw == Long::class.javaObjectType -> listOf(2L, 4L, 6L, 2_000_000_000L)
            raw == Boolean::class.javaPrimitiveType || raw == Boolean::class.javaObjectType -> listOf(false, true)
            raw == Double::class.javaPrimitiveType || raw == Double::class.javaObjectType -> listOf(0.1, 0.2, 0.5, 2.0)
            raw == Any::class.java -> listOf("o1", "o2")
            raw == ByteArray::class.java -> listOf(ByteArray(32) { it.toByte() }, ByteArray(32) { (31 - it).toByte() })
            raw == IntRange::class.java -> listOf(1..2, 3..4)
            raw == Instant::class.java -> listOf(Instant.fromEpochSeconds(1), Instant.fromEpochSeconds(2))
            raw.isEnum -> raw.enumConstants.toList()
            raw.isAssignableFrom(RuntimeException::class.java) -> listOf(RuntimeException("t1"), RuntimeException("t2"))
            raw == List::class.java || raw == Collection::class.java || raw == Iterable::class.java ->
                listOf(emptyList<Any?>()) + elements(argument(type, 0)).map { listOf(it) }
            raw == Set::class.java -> listOf(emptySet<Any?>()) + elements(argument(type, 0)).map { setOf(it) }
            raw == Map::class.java -> listOf(emptyMap<String, Any?>()) + elements(argument(type, 1)).map { mapOf("k1" to it) }
            raw.name == "kotlinx.serialization.json.JsonObject" || raw.name == "kotlinx.serialization.json.JsonElement" -> json()
            raw.name == SECRET -> secrets(raw)
            raw.name == OBJECT_REF -> objectRefs(raw)
            raw.isInterface || Modifier.isAbstract(raw.modifiers) -> subclasses(raw).ifEmpty {
                if (raw.isInterface) proxies(raw) else emptyList()
            }
            else -> instances(raw)
        }
    }

    private fun elements(type: Type): List<Any> = of(type).filterNotNull().take(ELEMENTS)

    /** An ObjectRef is built by a ResourceRef: objects of a namespaced resource first, and one that differs in each property. */
    private fun objectRefs(raw: Class<*>): List<Any?> {
        val resource = Class.forName(RESOURCE_REF)
        val obj = resource.getMethod("obj", String::class.java, String::class.java)
        val subresource = raw.getMethod("subresource", String::class.java)
        val (namespaced, clusterWide) = of(resource).filterNotNull().partition { resource.getMethod("getNamespaced").invoke(it) == true }
        fun text(value: String) = copyOf(value)
        val makers: List<() -> Any?> = listOf(
            { obj.invoke(copyOf(namespaced.first()), text("a1"), text("b2")) },
            { obj.invoke(copyOf(namespaced.first()), text("a2"), text("b2")) },
            { obj.invoke(copyOf(namespaced.first()), text("a1"), text("b3")) },
            { subresource.invoke(obj.invoke(copyOf(namespaced.first()), text("a1"), text("b2")), text("status")) },
            { obj.invoke(copyOf(clusterWide.first()), text("a1"), null) },
        ) + namespaced.drop(1).take(1).map { other -> { obj.invoke(copyOf(other), text("a1"), text("b2")) } }
        return makers.map { make -> make().also { recipes[it] = make } }
    }

    private fun secrets(raw: Class<*>): List<Any?> {
        val constructor = raw.getConstructor(String::class.java)
        return (1..2).map { number ->
            constructor.newInstance("$SENTINEL-$number").also { recipes[it] = { constructor.newInstance("$SENTINEL-$number") } }
        }
    }

    private fun json(): List<Any?> {
        val jsonObject = Class.forName("kotlinx.serialization.json.JsonObject").getConstructor(Map::class.java)
        val primitive = Class.forName("kotlinx.serialization.json.JsonElementKt").getMethod("JsonPrimitive", String::class.java)
        val contents = listOf(
            { emptyMap<String, Any>() },
            { mapOf(String("a".toCharArray()) to primitive.invoke(null, String("b".toCharArray()))) },
        )
        return contents.map { content -> jsonObject.newInstance(content()).also { recipes[it] = { jsonObject.newInstance(content()) } } }
    }

    /** Two implementations of an interface that the library has none of, such as ClientIdentity: equal to themselves only. */
    private fun proxies(raw: Class<*>): List<Any?> = (1..2).map { number ->
        lateinit var proxy: Any
        proxy = Proxy.newProxyInstance(raw.classLoader, arrayOf(raw)) { _, method, arguments ->
            when (method.name) {
                "equals" -> proxy === arguments?.first()
                "hashCode" -> number
                "toString" -> "${raw.simpleName}$number"
                else -> of(method.genericReturnType).firstOrNull()
            }
        }
        proxy
    }

    /** The objects and instances of the public nested subclasses of a sealed type or interface. */
    private fun subclasses(raw: Class<*>): List<Any?> = raw.declaredClasses
        .filter { it != raw && raw.isAssignableFrom(it) && Modifier.isPublic(it.modifiers) }
        .flatMap { of(it).filterNotNull().take(2) }

    /** An object, or up to [VARIANTS] instances built with sample values, or those of the class's factories. */
    private fun instances(raw: Class<*>): List<Any?> {
        raw.declaredFields.firstOrNull { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) && it.type == raw }
            ?.let { return listOf(it.get(null)) }
        val built = mutableListOf<Any?>()
        fun add(value: Any?, again: () -> Any?) {
            if (value != null && built.none { same(it, value) }) {
                built += value
                recipes[value] = again
            }
        }
        for (constructor in raw.constructors.filter(::isPublished).sortedByDescending { it.parameterCount }) {
            val types = constructor.genericParameterTypes.toList()
            // The bridge of default values ends with a mask and the marker; the constructors without them cover it.
            if (constructor.isSynthetic && types.dropLast(1).lastOrNull() == Int::class.javaPrimitiveType) continue
            val parameters = if (constructor.isSynthetic) types.dropLast(1) else types
            if (marker in parameters) continue
            val base = working(constructor, parameters).firstOrNull() ?: continue
            val variants = listOf(base) + parameters.indices.mapNotNull { index ->
                val other = of(parameters[index]).firstOrNull { !same(it, base[index]) }
                if (other == null) null else base.toMutableList().also { it[index] = other }
            }
            for (values in variants) {
                val made = runCatching { constructor.newInstance(*arguments(constructor, values)) }.getOrNull()
                add(made) { constructor.newInstance(*arguments(constructor, values.map(::copyOf))) }
                if (built.size >= VARIANTS) return built
            }
            if (built.size >= 2) return built
        }
        if (built.isEmpty()) factories(raw).forEach { (method, receiver) -> fromFactory(method, receiver, built, ::add) }
        return built
    }

    fun isPublished(constructor: Constructor<*>): Boolean {
        val owner = constructor.declaringClass.name
        if (!owner.startsWith(LIBRARY)) return !constructor.isSynthetic
        return descriptor(constructor) in published[owner].orEmpty()
    }

    private fun descriptor(constructor: Constructor<*>): String =
        constructor.parameterTypes.joinToString("", "(", ")V") { it.descriptorString() }

    /** The factories of a class without a public constructor: of its public companion, or static. */
    private fun factories(raw: Class<*>): List<Pair<Method, Any?>> {
        val companion = raw.declaredFields
            .firstOrNull { it.name == "Companion" && Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }?.get(null)
        val ofCompanion = companion?.javaClass?.methods.orEmpty()
            .filter { it.returnType == raw && !it.isSynthetic && !Modifier.isStatic(it.modifiers) }.map { it to companion }
        val static = raw.methods.filter { it.returnType == raw && !it.isSynthetic && Modifier.isStatic(it.modifiers) }.map { it to null }
        return ofCompanion + static
    }

    private fun fromFactory(method: Method, receiver: Any?, built: MutableList<Any?>, add: (Any?, () -> Any?) -> Unit) {
        for (values in combinations(method.genericParameterTypes.toList()).take(FACTORY_TRIES)) {
            if (built.size >= FACTORY_VARIANTS) return
            val made = runCatching { method.invoke(receiver, *values.toTypedArray()) }.getOrNull()
            add(made) { method.invoke(receiver, *values.map(::copyOf).toTypedArray()) }
        }
    }
}
