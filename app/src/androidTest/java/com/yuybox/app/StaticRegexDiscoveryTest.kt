package com.yuybox.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dalvik.system.DexFile
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.util.regex.Pattern
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Discover real static production patterns from the target APK, rather than copying source strings.
 * Covers typed collections/pairs, raw Kotlin lazy delegates via getter signatures, and holders
 * with direct Regex/Pattern fields. It does not traverse arbitrary object graphs, local expressions
 * or patterns derived from user input. Unknown raw lazy getter shapes fail discovery explicitly.
 */
@Suppress("DEPRECATION")
@RunWith(AndroidJUnit4::class)
class StaticRegexDiscoveryTest {
    @Test
    fun productionStaticPatternsCompileUnderAndroidIcuWithoutOwnerSnapshot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val apkPaths = listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()
        val names = sortedSetOf<String>()
        apkPaths.forEach { path ->
            val dex = DexFile(path)
            try {
                val entries = dex.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement()
                    if (name.startsWith("com.yuybox.")) names += name
                }
            } finally {
                // DexFile exposes close(), but does not implement java.io.Closeable.
                dex.close()
            }
        }
        assertTrue("No production classes found in target APK", names.isNotEmpty())
        val failures = mutableListOf<String>()
        val discovered = linkedMapOf<String, Int>()
        names.forEach { name ->
            try {
                // Inspect declarations without initializing unrelated singleton/lazy values.
                val owner = Class.forName(name, false, context.classLoader)
                owner.declaredFields.filter { Modifier.isStatic(it.modifiers) && isPatternField(owner, it) }
                    .forEach { field ->
                        val label = "$name.${field.name}"
                        try {
                            field.isAccessible = true
                            val count = compileValues(field.get(null))
                            assertTrue("No live pattern in $label", count > 0)
                            discovered[label] = count
                        } catch (failure: Throwable) {
                            // Pattern text or exception messages could include private data.
                            failures += "$label: ${failure.javaClass.simpleName}"
                        }
                    }
            } catch (failure: Throwable) {
                failures += "$name: ${failure.javaClass.simpleName}"
            }
        }
        assertTrue("Static pattern discovery/ICU failures: $failures", failures.isEmpty())
        // These exercise the static Regex field and the List<Pair<Regex, String>> traversal. New
        // owners and fields are automatically included; this is a minimum smoke assertion.
        assertTrue("RuleValues pattern collection was not discovered",
            discovered.any { (field, count) -> field.endsWith("RuleValues.RE2_UNSUPPORTED") && count >= 6 })
        assertTrue("No update-parser production pattern discovered",
            discovered.keys.any { it.startsWith("com.yuybox.app.util.UpdateChecker.") })
        assertTrue("No WebDAV production pattern discovered",
            discovered.keys.any { it.startsWith("com.yuybox.core.backup.WebDavClientKt.") })
        assertTrue("Companion lazy logging holder was not discovered",
            discovered.any { (field, count) ->
                field == "com.yuybox.app.logging.LogReplayDeduplicator.productionPatterns" + DELEGATE_SUFFIX && count >= 2
            })
        println("Production static ICU patterns: fields=${discovered.size}, patterns=${discovered.values.sum()}, ownersScanned=${names.size}")
    }

    @Test fun reflectionShapesFindPrivateDelegatesAndCollectionsWithoutEvaluatingUnrelatedLazy() {
        val owner = ReflectionFixture::class.java
        val fields = owner.declaredFields.filter { Modifier.isStatic(it.modifiers) && isPatternField(owner, it) }
        val counts = fields.associate { field ->
            field.isAccessible = true
            field.name to compileValues(field.get(null))
        }
        assertEquals(1, counts["direct"])
        assertEquals(2, counts["collection"])
        assertEquals(1, counts["delegated" + DELEGATE_SUFFIX])
        assertEquals(2, counts["delegatedCollection" + DELEGATE_SUFFIX])
        assertEquals(1, counts["typedLazy"])
        assertEquals(2, counts["delegatedHolder" + DELEGATE_SUFFIX])
        assertFalse(counts.containsKey("unrelated" + DELEGATE_SUFFIX))
        val unrelated = owner.getDeclaredField("unrelated" + DELEGATE_SUFFIX).apply { isAccessible = true }
        assertFalse((unrelated.get(null) as Lazy<*>).isInitialized())

        val companionOwner = CompanionFixture::class.java
        val companionField = companionOwner.getDeclaredField("hidden" + DELEGATE_SUFFIX)
        assertTrue(isPatternField(companionOwner, companionField))
        companionField.isAccessible = true
        assertEquals(1, compileValues(companionField.get(null)))
    }

    private fun isPatternField(owner: Class<*>, field: Field): Boolean {
        if (containsPatternType(field.genericType)) return true
        if (field.type != Lazy::class.java || !field.name.endsWith(DELEGATE_SUFFIX)) return false
        // Kotlin deliberately erases PROPERTY_DELEGATE field signatures. The property's getter
        // retains its actual return type, including private getters and collection signatures.
        val propertyName = field.name.removeSuffix(DELEGATE_SUFFIX)
        val getterName = "get" + propertyName.replaceFirstChar { it.uppercaseChar() }
        val getters = (listOf(owner) + owner.declaredClasses.filter { it.simpleName == "Companion" })
            .flatMap { it.declaredMethods.toList() }
            .filter { it.parameterTypes.isEmpty() && (it.name == getterName || it.name.startsWith(getterName + "$")) }
        check(getters.isNotEmpty()) { "Raw lazy delegate has no inspectable getter: ${owner.name}.${field.name}" }
        return getters.any { containsPatternType(it.genericReturnType) }
    }

    private fun containsPatternType(type: Type): Boolean = when (type) {
        Regex::class.java, Pattern::class.java -> true
        is ParameterizedType -> type.actualTypeArguments.any(::containsPatternType)
        is GenericArrayType -> containsPatternType(type.genericComponentType)
        is WildcardType -> (type.upperBounds + type.lowerBounds).any(::containsPatternType)
        is Class<*> -> if (type.isArray) containsPatternType(type.componentType) else isDirectPatternHolder(type)
        else -> false
    }

    private fun compileValues(value: Any?): Int = when (value) {
        is Regex -> { Pattern.compile(value.pattern, value.toPattern().flags()); 1 }
        is Pattern -> { Pattern.compile(value.pattern(), value.flags()); 1 }
        is Lazy<*> -> compileValues(value.value)
        is Pair<*, *> -> compileValues(value.first) + compileValues(value.second)
        is Map<*, *> -> value.entries.sumOf { compileValues(it.key) + compileValues(it.value) }
        is Iterable<*> -> value.sumOf(::compileValues)
        is Array<*> -> value.sumOf(::compileValues)
        else -> if (value != null && isDirectPatternHolder(value.javaClass)) {
            directPatternFields(value.javaClass).sumOf { field ->
                field.isAccessible = true
                val count = compileValues(field.get(value))
                check(count > 0) { "Pattern holder field has no live pattern" }
                count
            }
        } else 0
    }

    private fun directPatternFields(owner: Class<*>): List<Field> = owner.declaredFields.filter {
        !Modifier.isStatic(it.modifiers) && (it.type == Regex::class.java || it.type == Pattern::class.java)
    }

    private fun isDirectPatternHolder(owner: Class<*>): Boolean =
        owner.name.startsWith("com.yuybox.") && directPatternFields(owner).isNotEmpty()

    private class FixtureHolder {
        val first = Regex("alpha")
        val second = Pattern.compile("beta")
    }

    private object ReflectionFixture {
        private val direct = Regex("alpha")
        private val collection: List<Pair<Regex, String>> = listOf(Regex("alpha") to "a", Regex("beta") to "b")
        private val delegated: Regex by lazy { Regex("alpha") }
        private val delegatedCollection: List<Pair<Regex, String>> by lazy { collection }
        private val typedLazy: Lazy<Regex> = lazy { Regex("alpha") }
        private val delegatedHolder by lazy { FixtureHolder() }
        private val unrelated: String by lazy { error("Unrelated lazy must never be initialized") }
        fun keepAccessors() = listOf(direct, collection, delegated, delegatedCollection, typedLazy, delegatedHolder, unrelated)
    }

    private class CompanionFixture {
        companion object {
            private val hidden: Regex by lazy { Regex("alpha") }
            fun keepAccessor() = hidden
        }
    }

    private companion object { const val DELEGATE_SUFFIX = "$" + "delegate" }
}
