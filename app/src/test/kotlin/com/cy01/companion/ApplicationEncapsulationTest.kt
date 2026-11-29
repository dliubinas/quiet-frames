package com.cy01.companion

import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Pins that [Cy01Application]'s published singletons cannot be replaced from outside.
 *
 * Inserting a declaration between a Kotlin property and its `private set` can
 * attach the accessor restriction to the wrong property and expose a setter.
 * Counting accessor declarations would miss that regression.
 *
 * A reflection check is the right shape here: it asserts the property that matters — no public
 * setter — rather than the formatting that happens to produce it, and it does not need an
 * Application instance.
 */
class ApplicationEncapsulationTest {

    /**
     * Public zero-argument `get*` methods declared directly by this class are the discovery
     * surface. This also includes any future non-singleton getter; a mutable one needs an explicit
     * exemption with a reason. `mediaPeerIpv4` is owner-supplied transfer configuration, not a
     * process singleton, and is the sole current exemption.
     */
    private val publiclyReadableProperties = Cy01Application::class.java.declaredMethods
        .asSequence()
        .filter { it.name.startsWith("get") && it.parameterCount == 0 && Modifier.isPublic(it.modifiers) }
        .map { it.name.removePrefix("get").replaceFirstChar { first -> first.lowercase() } }
        .filterNot { it == "mediaPeerIpv4" }
        .toList()

    @Test
    fun `no published singleton exposes a public setter`() {
        val leaked = publiclyReadableProperties.filter { name ->
            val setter = "set" + name.replaceFirstChar { it.uppercase() }
            Cy01Application::class.java.declaredMethods.any {
                it.name.startsWith(setter) && Modifier.isPublic(it.modifiers)
            }
        }
        assertTrue(
            "These Application singletons are publicly settable and must declare `private set`: " +
                "$leaked. Check that a later declaration was not inserted between an existing " +
                "one and its accessor.",
            leaked.isEmpty(),
        )
    }

    @Test
    fun `published singleton backing fields are not public`() {
        // @JvmField suppresses the getter altogether, so this must scan fields independently
        // of publiclyReadableProperties. Static compiler fields are not Application state.
        val leaked = Cy01Application::class.java.declaredFields.filter { field ->
            Modifier.isPublic(field.modifiers) && !Modifier.isStatic(field.modifiers) &&
                field.name != "mediaPeerIpv4"
        }.map { it.name }
        assertTrue("These Application properties expose public backing fields: $leaked", leaked.isEmpty())
    }

    /**
     * The getters must still be public — otherwise the fix could be "achieved" by making the whole
     * property private, which would break `MainActivity` rather than protect anything.
     */
    @Test
    fun `the published singletons are still publicly readable`() {
        val unreadable = publiclyReadableProperties.filter { name ->
            val getter = "get" + name.replaceFirstChar { it.uppercase() }
            Cy01Application::class.java.declaredMethods.none {
                it.name == getter && Modifier.isPublic(it.modifiers)
            }
        }
        assertTrue("These singletons are no longer publicly readable: $unreadable", unreadable.isEmpty())
    }
}
