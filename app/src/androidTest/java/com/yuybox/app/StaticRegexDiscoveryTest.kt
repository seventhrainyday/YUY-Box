package com.yuybox.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dalvik.system.DexFile
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType
import java.util.regex.Pattern
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Discover real static production patterns from the target APK, rather than copying source strings.
 * This covers Regex/Pattern fields and typed collections, pairs and Lazy<Regex> fields. Local
 * expressions and patterns derived from user input are not static fields and remain separate tests.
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
                // Loading without initialization avoids starting unrelated singletons. Only fields
                // whose exact declared type contains Regex/Pattern are read below.
                val owner = Class.forName(name, false, context.classLoader)
                owner.declaredFields.filter { Modifier.isStatic(it.modifiers) && containsPatternType(it.genericType) }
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
        println("Production static ICU patterns: fields=${discovered.size}, patterns=${discovered.values.sum()}, ownersScanned=${names.size}")
    }

    private fun containsPatternType(type: Type): Boolean = when (type) {
        Regex::class.java, Pattern::class.java -> true
        is ParameterizedType -> type.actualTypeArguments.any(::containsPatternType)
        is GenericArrayType -> containsPatternType(type.genericComponentType)
        is WildcardType -> (type.upperBounds + type.lowerBounds).any(::containsPatternType)
        is Class<*> -> type.isArray && containsPatternType(type.componentType)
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
        else -> 0
    }
}
