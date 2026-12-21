package io.github.johnnycube.kubekmp.models

import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Instant

/**
 * No public class is a data class (docs/decisions/0004-api-that-can-grow.md), so `equals`, `hashCode` and `toString` are
 * written by hand, and a property can be forgotten in one of them. The root build adds this test to every module and names
 * the module's JVM dump. Every public class there that declares `equals` and has a public constructor is built from sample
 * values; then each constructor parameter is changed on its own, and the change has to show in `equals` and `hashCode`, and
 * in `toString` when that names the property. A parameter that no second sample value builds the class with fails the
 * test unless [UNCHANGED] names it.
 */
class PublicModelsTest {
    private val dump = File(System.getProperty("kubekmp.models.dump") ?: fail("kubekmp.models.dump is not set"))

    @Test
    fun everyParameterTakesPartInEqualsHashCodeAndToString() {
        val problems = modelsOf(dump.readLines()).flatMap { check(Class.forName(it.replace('/', '.'))) }
        assertEquals(emptyList(), problems, dump.name)
    }

    private fun check(type: Class<*>): List<String> {
        val constructor = constructorOf(type) ?: return listOf("${type.name}: no public constructor")
        val parameters = parametersOf(constructor)
        val bases = Samples.working(constructor, parameters).take(BASES).toList()
        val first = bases.firstOrNull() ?: return listOf("${type.name}: no sample values build it")
        val problems = mutableListOf<String>()
        val instance = build(constructor, first)!!
        val same = build(constructor, first)!!
        if (instance != same || instance.hashCode() != same.hashCode()) problems += "${type.simpleName}: equal values, unequal instances"
        if (instance.equals(Any())) problems += "${type.simpleName}: equals an instance of another class"
        val getters = type.methods.filter {
            it.parameterCount == 0 && (it.name.startsWith("get") || it.name.startsWith("is")) &&
                it.declaringClass != Any::class.java && !Modifier.isStatic(it.modifiers) && it.name != "getClass"
        }
        for (index in parameters.indices) {
            // The first values that build it with this parameter changed alone: parameters can depend on each other.
            val change = bases.firstNotNullOfOrNull { base -> changeOf(constructor, parameters, base, index) }
            val property = change?.let { propertyChanged(getters, it.before, it.after) }
            val label = "${type.simpleName}.${property ?: "#$index"}"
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
        return problems
    }

    private class Change(val before: Any, val after: Any, val from: Any?, val to: Any?)

    private fun changeOf(constructor: Constructor<*>, parameters: List<Type>, base: List<Any?>, index: Int): Change? {
        val before = build(constructor, base) ?: return null
        return Samples.of(parameters[index]).filter { !Samples.same(it, base[index]) }.firstNotNullOfOrNull { value ->
            build(constructor, base.toMutableList().also { it[index] = value })?.let { Change(before, it, base[index], value) }
        }
    }

    /** The name of the property whose value differs between the two instances, if one does. */
    private fun propertyChanged(getters: List<Method>, a: Any, b: Any): String? = getters.firstOrNull {
        !Samples.same(runCatching { it.invoke(a) }.getOrNull(), runCatching { it.invoke(b) }.getOrNull())
    }?.name?.let { name -> if (name.startsWith("is")) name else name.removePrefix("get").replaceFirstChar { it.lowercase() } }

    private companion object {
        val MARKER: Class<*> = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        const val BASES = 300
        val CLASS = Regex("""^public (final |abstract |open |sealed )*class (\S+) """)

        /** Parameters that no second sample value builds the class with, and why. None so far. */
        val UNCHANGED = emptySet<String>()

        /** Properties that toString leaves out or sums up on purpose, and why. */
        val SUMMARIZED = mapOf(
            "Success.tokens" to "TokenSet prints no token",
            "ServerAllowList.identityKey" to "prints the number of servers only",
            "Allowed.updatedList" to "ServerAllowList prints the number of servers only",
            "LogLine.text" to "a log line can hold anything; its length only",
            "ClusterEntry.server" to "may carry user info; printed only when it parses as a URL, without it",
            "ClusterEntry.certificateAuthorityData" to "printed as present or not",
            "ClusterEntry.certificateAuthorityFile" to "printed as present or not",
            "Object.obj" to "KubeObject prints its kind and name only",
            "TableRow.obj" to "KubeObject prints its kind and name only",
            "Apply.body" to "a patch body can hold a Secret's data; its length only",
            "Json.body" to "a patch body can hold a Secret's data; its length only",
            "Merge.body" to "a patch body can hold a Secret's data; its length only",
            "StrategicMerge.body" to "a patch body can hold a Secret's data; its length only",
            "FakeCall.body" to "a request body can hold a Secret's data; its length only",
            "KubeWarning.agent" to "the server's text: the code and the length of the text only",
            "KubeWarning.text" to "the server's text: the code and the length of the text only",
            "ManagedFieldsEntry.apiVersion" to "the manager, the operation, the subresource and the size of the fields only",
            "ManagedFieldsEntry.time" to "the manager, the operation, the subresource and the size of the fields only",
            "ManagedFieldsEntry.fieldsType" to "the manager, the operation, the subresource and the size of the fields only",
            "ManagedFieldsEntry.fields" to "the manager, the operation, the subresource and the size of the fields only",
            "ManagedFieldsEntry.fieldsUnreadable" to "the manager, the operation, the subresource and the size of the fields only",
            "ExecOptions.command" to "a command line can hold a password; the number of words only",
            "Secret.#0" to "the value is never printed",
        ).keys

        /** Properties that hashCode leaves out on purpose, and why. */
        val UNHASHED = mapOf(
            "Secret.#0" to "every Secret hashes to 0, so that a hash tells nothing about the value",
        ).keys

        /** The classes of the dump that declare `equals` and have a public constructor. */
        fun modelsOf(lines: List<String>): List<String> {
            val models = mutableListOf<String>()
            var name: String? = null
            var equals = false
            var constructor = false
            for (line in lines) {
                val header = CLASS.find(line)
                when {
                    header != null -> {
                        name = header.groupValues[2]
                        equals = false
                        constructor = false
                    }
                    "public fun equals (Ljava/lang/Object;)Z" in line -> equals = true
                    "fun <init> (" in line -> constructor = true
                    line == "}" -> {
                        if (name != null && equals && constructor) models += name
                        name = null
                    }
                }
            }
            return models
        }

        /**
         * The public constructor with the most parameters. A class with a value class parameter, such as a Duration, has a
         * private one and a synthetic bridge that ends with the marker; without default values the bridge is the shorter.
         */
        fun constructorOf(type: Class<*>): Constructor<*>? {
            if (Modifier.isAbstract(type.modifiers)) return null
            val public = type.constructors.filter { !it.isSynthetic && MARKER !in it.parameterTypes }
            return public.maxByOrNull { it.parameterCount }
                ?: type.constructors.filter { it.isSynthetic && it.parameterTypes.lastOrNull() == MARKER }.minByOrNull { it.parameterCount }
        }

        fun parametersOf(constructor: Constructor<*>): List<Type> =
            constructor.genericParameterTypes.toList().let { if (constructor.isSynthetic) it.dropLast(1) else it }

        fun build(constructor: Constructor<*>, values: List<Any?>): Any? =
            runCatching { constructor.newInstance(*Samples.arguments(constructor, values)) }.getOrNull()
    }
}

/** Sample values per type. A list is made once, so the same index gives the same instance: some types compare by identity. */
private object Samples {
    private const val TRIES = 3000
    private const val SHA256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private const val PEM = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"
    private const val VARIANTS = 5

    /** Names, URLs, SHA-256 digests in hex and PEM bundles: what the models validate. */
    private val STRINGS =
        listOf("a1", "b2", "https://a1.example:6443", "v1", "c-3", SHA256, SHA256.reversed(), "https://b2.example", PEM, PEM + PEM)
    private const val ELEMENTS = 8
    private val marker: Class<*> = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
    private val cache = HashMap<String, List<Any?>>()
    private val making = HashSet<String>()

    fun same(a: Any?, b: Any?): Boolean = a === b || a == b

    /** A type whose value toString hides. */
    fun hidden(type: Type): Boolean = raw(type).name == "io.github.johnnycube.kubekmp.core.Secret"

    fun arguments(constructor: Constructor<*>, values: List<Any?>): Array<Any?> =
        (if (constructor.isSynthetic) values + null else values).toTypedArray()

    /** Values that build an instance: the first of every list, then one other at a time, then random combinations. */
    fun working(constructor: Constructor<*>, parameters: List<Type>): Sequence<List<Any?>> {
        val lists = parameters.map { of(it).ifEmpty { return emptySequence() } }
        val random = Random(lists.size)
        val choices = sequence {
            yield(lists.map { 0 })
            for (index in lists.indices) for (choice in lists[index].indices) yield(List(lists.size) { if (it == index) choice else 0 })
            repeat(TRIES) { yield(lists.map { random.nextInt(it.size) }) }
        }
        return choices.distinct().map { choice -> choice.mapIndexed { index, it -> lists[index][it] } }
            .filter { runCatching { constructor.newInstance(*arguments(constructor, it)) }.isSuccess }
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
            raw == IntRange::class.java -> listOf(1..2, 3..4)
            raw == Instant::class.java -> listOf(Instant.fromEpochSeconds(1), Instant.fromEpochSeconds(2))
            raw.isEnum -> raw.enumConstants.toList()
            raw.isAssignableFrom(RuntimeException::class.java) -> listOf(RuntimeException("t1"), RuntimeException("t2"))
            raw == List::class.java || raw == Collection::class.java || raw == Iterable::class.java ->
                listOf(emptyList<Any?>()) + elements(argument(type, 0)).map { listOf(it) }
            raw == Set::class.java -> listOf(emptySet<Any?>()) + elements(argument(type, 0)).map { setOf(it) }
            raw == Map::class.java -> listOf(emptyMap<String, Any?>()) + elements(argument(type, 1)).map { mapOf("k1" to it) }
            raw.name == "kotlinx.serialization.json.JsonObject" || raw.name == "kotlinx.serialization.json.JsonElement" -> json()
            raw.isInterface || Modifier.isAbstract(raw.modifiers) -> subclasses(raw).ifEmpty {
                if (raw.isInterface) proxies(raw) else emptyList()
            }
            else -> instances(raw)
        }
    }

    private fun elements(type: Type): List<Any> = of(type).filterNotNull().take(ELEMENTS)

    private fun json(): List<Any?> {
        val jsonObject = Class.forName("kotlinx.serialization.json.JsonObject").getConstructor(Map::class.java)
        val primitive = Class.forName("kotlinx.serialization.json.JsonElementKt").getMethod("JsonPrimitive", String::class.java)
        return listOf(jsonObject.newInstance(emptyMap<String, Any>()), jsonObject.newInstance(mapOf("a" to primitive.invoke(null, "b"))))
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

    /** An object, or up to [VARIANTS] instances built with sample values, or those of the companion's factories. */
    private fun instances(raw: Class<*>): List<Any?> {
        raw.declaredFields.firstOrNull { it.name == "INSTANCE" && Modifier.isStatic(it.modifiers) && it.type == raw }
            ?.let { return listOf(it.get(null)) }
        val built = mutableListOf<Any?>()
        fun add(value: Any?) {
            if (value != null && built.none { same(it, value) }) built += value
        }
        for (constructor in raw.constructors.sortedByDescending { it.parameterCount }) {
            val types = constructor.genericParameterTypes.toList()
            // The bridge of default values ends with a mask and the marker; the constructors without them cover it.
            if (constructor.isSynthetic && types.dropLast(1).lastOrNull() == Int::class.javaPrimitiveType) continue
            val parameters = if (constructor.isSynthetic) types.dropLast(1) else types
            if (marker in parameters) continue
            val base = working(constructor, parameters).firstOrNull() ?: continue
            add(runCatching { constructor.newInstance(*arguments(constructor, base)) }.getOrNull())
            for (index in parameters.indices) {
                val other = of(parameters[index]).firstOrNull { !same(it, base[index]) } ?: continue
                add(
                    runCatching {
                        constructor.newInstance(*arguments(constructor, base.toMutableList().also { it[index] = other }))
                    }.getOrNull(),
                )
                if (built.size >= VARIANTS) return built
            }
            if (built.size >= 2) return built
        }
        val companion = raw.declaredFields
            .firstOrNull { it.name == "Companion" && Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }?.get(null)
        companion?.javaClass?.methods?.filter { it.returnType == raw && it.parameterCount == 1 }?.forEach { method ->
            of(method.genericParameterTypes.first()).forEach { add(runCatching { method.invoke(companion, it) }.getOrNull()) }
        }
        return built
    }
}
