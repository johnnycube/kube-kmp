package io.github.johnnycube.kubekmp.client

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ApplyOptions is flat, where the other writes nest a WriteOptions (docs/decisions/0006-field-manager-and-times.md). So a
 * setting that WriteOptions gets has to come to ApplyOptions too, or an apply could not use it.
 */
class ApplyOptionsTest {
    @Test
    fun applyOptionsHasEverySettingOfWriteOptions() {
        val missing = properties(WriteOptions::class.java) - properties(ApplyOptions::class.java)
        assertEquals(emptySet(), missing, "settings of WriteOptions that ApplyOptions lacks")
    }

    @Test
    fun applyOptionsHasNoSettingBeyondThoseOfWriteOptionsAndForce() {
        assertEquals(setOf("force"), properties(ApplyOptions::class.java) - properties(WriteOptions::class.java))
    }

    private fun properties(type: Class<*>): Set<String> = type.declaredMethods
        .filter { Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 }
        .map { it.name }
        .mapNotNull { name ->
            when {
                // A Boolean property named isSomething keeps its name as its getter.
                name.startsWith("is") && name.getOrNull(2)?.isUpperCase() == true -> name
                name.startsWith("get") -> name.removePrefix("get").replaceFirstChar(Char::lowercase)
                else -> null
            }
        }
        .toSet()
}
