package com.chinai3.android.agent

import dev.langchain4j.agent.tool.Tool
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards an Android-specific landmine in LangChain4j.
 *
 * `ToolSpecifications` → `JsonSchemaElementUtils` calls `Utils.generateUUIDFrom()`
 * whenever it has to emit a `$ref` for a CUSTOM (non-primitive) type. That method
 * is implemented with `java.util.HexFormat`, which Android only has from **API 34**.
 * `desugar_jdk_libs` up to 2.1.5 does NOT backport HexFormat, and `java.*` cannot
 * be shimmed from app code, so on Android 13 and older such a call is an immediate
 * NoClassDefFoundError.
 *
 * (An earlier version of this test also covered Class.isSealed(); that hazard is
 * gone now that we are pinned to LangChain4j 1.13.1, which predates
 * internal/PolymorphicTypes. See the version pin in app/build.gradle.kts.)
 *
 * Scalar parameters never take the $ref path — they produce
 * JsonStringSchema/JsonIntegerSchema directly.
 *
 * So: keep every tool parameter a simple scalar. If you need to pass structured
 * data, pass a JSON string and parse it in the tool.
 */
class DeviceToolsSchemaSafetyTest {

    /** Types that map straight onto a Json*Schema with no $ref generation. */
    private val safe = setOf(
        String::class.java,
        Int::class.javaPrimitiveType, Int::class.javaObjectType,
        Long::class.javaPrimitiveType, Long::class.javaObjectType,
        Double::class.javaPrimitiveType, Double::class.javaObjectType,
        Float::class.javaPrimitiveType, Float::class.javaObjectType,
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType,
    )

    @Test
    fun `no tool takes a structured parameter type`() {
        val offenders = ArrayList<String>()

        for (m in DeviceTools::class.java.declaredMethods) {
            if (m.getAnnotation(Tool::class.java) == null) continue
            for (p in m.parameterTypes) {
                if (p !in safe) {
                    offenders += "${m.name}(${p.name})"
                }
            }
        }

        assertTrue(
            "These tool parameters are structured types. LangChain4j will try to " +
                "build a \$ref for them using java.util.HexFormat, which does not " +
                "exist below Android 14 — the app will crash.\n" +
                "Pass a JSON string instead.\nOffenders: $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `tool names are unique`() {
        val names = DeviceTools::class.java.declaredMethods
            .filter { it.getAnnotation(Tool::class.java) != null }
            .map { it.name }
        assertTrue("duplicate tool names: $names", names.size == names.distinct().size)
    }
}
