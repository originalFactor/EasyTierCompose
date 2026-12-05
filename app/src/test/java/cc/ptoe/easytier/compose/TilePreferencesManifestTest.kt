package cc.ptoe.easytier.compose

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node

class TilePreferencesManifestTest {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"
    private val preferencesAction = "android.service.quicksettings.action.QS_TILE_PREFERENCES"

    @Test fun `tile preferences resolve to exported MainActivity rather than app info fallback`() {
        val application = manifestApplication()
        val preferenceTargets = application.children().filter { component ->
            component.children("intent-filter").any { filter ->
                filter.children("action").any { it.androidAttribute("name") == preferencesAction }
            }
        }

        assertEquals("System UI must find exactly one tile preferences activity", 1, preferenceTargets.size)
        val target = preferenceTargets.single()
        assertEquals("activity", target.tagName)
        assertEquals(".MainActivity", target.androidAttribute("name"))
        assertEquals("true", target.androidAttribute("exported"))
        val preferenceFilter = target.children("intent-filter").single { filter ->
            filter.children("action").any { it.androidAttribute("name") == preferencesAction }
        }
        assertTrue("Implicit activity starts also require CATEGORY_DEFAULT",
            preferenceFilter.children("category").any {
                it.androidAttribute("name") == "android.intent.category.DEFAULT"
            })
        assertFalse("Tile preferences must not share the launcher filter",
            preferenceFilter.children("category").any {
                it.androidAttribute("name") == "android.intent.category.LAUNCHER"
            })
        assertTrue("The existing launcher entry must remain available",
            target.children("intent-filter").any { filter ->
                filter.children("action").any { it.androidAttribute("name") == "android.intent.action.MAIN" } &&
                    filter.children("category").any {
                        it.androidAttribute("name") == "android.intent.category.LAUNCHER"
                    }
            })
    }

    @Test fun `explicit tile command alias remains inaccessible to external preferences intents`() {
        val alias = manifestApplication().children("activity-alias").single {
            it.androidAttribute("name") == ".TileActionActivity"
        }
        assertEquals("false", alias.androidAttribute("exported"))
        assertEquals(".MainActivity", alias.androidAttribute("targetActivity"))
        assertTrue(alias.children("intent-filter").isEmpty())
    }

    private fun manifestApplication(): Element {
        // Gradle's unit-test working directory is app; direct JVM runs use the repo root.
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        return document.documentElement.children("application").single()
    }

    private fun Element.androidAttribute(name: String): String = getAttributeNS(androidNamespace, name)

    private fun Element.children(tag: String? = null): List<Element> = buildList {
        for (index in 0 until childNodes.length) {
            val child = childNodes.item(index)
            if (child.nodeType == Node.ELEMENT_NODE && (tag == null || child.nodeName == tag)) {
                add(child as Element)
            }
        }
    }
}
