package cc.ptoe.easytier.compose

import cc.ptoe.easytier.compose.boot.BootStartOutcome
import cc.ptoe.easytier.compose.boot.BootStartPolicy
import cc.ptoe.easytier.compose.data.ConfigServerSettings
import cc.ptoe.easytier.compose.data.EasyTierProfile
import cc.ptoe.easytier.compose.data.GlobalSettings
import cc.ptoe.easytier.compose.data.RuntimeState
import cc.ptoe.easytier.compose.data.RuntimeStatus
import cc.ptoe.easytier.compose.data.TunMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

class BootStartPolicyTest {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    private fun sampleProfile(
        id: String = "p1",
        startOnBoot: Boolean = true,
        configServer: ConfigServerSettings? = ConfigServerSettings("udp://1.2.3.4:22020/admin"),
    ) = EasyTierProfile(
        id = id,
        name = "test",
        networkName = "",
        networkSecret = "",
        virtualIpv4 = null,
        dhcp = false,
        enableMagicDns = false,
        tunMode = TunMode.ROOT_TUN,
        startOnBoot = startOnBoot,
        configServer = configServer,
    )

    @Test fun `selectBootProfile picks selected profile only when startOnBoot is enabled`() {
        val disabled = sampleProfile(id = "p1", startOnBoot = false)
        val enabled = sampleProfile(id = "p2", startOnBoot = true)
        assertNull(BootStartPolicy.selectBootProfile(listOf(disabled, enabled), "p1", GlobalSettings()))
        assertEquals("p2", BootStartPolicy.selectBootProfile(listOf(disabled, enabled), "p2", GlobalSettings())?.id)
        assertNull(BootStartPolicy.selectBootProfile(emptyList(), null, GlobalSettings()))
    }

    @Test fun `managed configServer is settled once connected even while awaiting network assignment`() {
        val connectedStarting = RuntimeStatus(
            state = RuntimeState.STARTING,
            profileId = "p1",
            tunMode = TunMode.ROOT_TUN,
            virtualIpv4 = null,
            tunDevice = null,
            error = null,
            configServerConnected = true,
        )
        assertTrue(BootStartPolicy.isSettledSuccess(connectedStarting, hasConfigServer = true))
        assertEquals(BootStartOutcome.COMPLETE, BootStartPolicy.evaluate(connectedStarting, hasConfigServer = true, attempt = 1))
    }

    @Test fun `managed configServer stuck disconnected at boot stops and retries`() {
        val wedgedStarting = RuntimeStatus(
            state = RuntimeState.STARTING,
            profileId = "p1",
            tunMode = TunMode.ROOT_TUN,
            virtualIpv4 = null,
            tunDevice = null,
            error = null,
            configServerConnected = false,
        )
        assertFalse(BootStartPolicy.isSettledSuccess(wedgedStarting, hasConfigServer = true))
        assertEquals(BootStartOutcome.STOP_AND_RETRY, BootStartPolicy.evaluate(wedgedStarting, hasConfigServer = true, attempt = 1))
        assertEquals(BootStartOutcome.COMPLETE, BootStartPolicy.evaluate(wedgedStarting, hasConfigServer = true, attempt = BootStartPolicy.MAX_ATTEMPTS))
    }

    @Test fun `transient error retries until max attempts while non-retryable error completes immediately`() {
        val err = RuntimeStatus(RuntimeState.ERROR, "p1", TunMode.ROOT_TUN, null, null, "network unreachable")
        assertEquals(BootStartOutcome.RETRY, BootStartPolicy.evaluate(err, hasConfigServer = true, attempt = 1))
        assertEquals(BootStartOutcome.COMPLETE, BootStartPolicy.evaluate(err, hasConfigServer = true, attempt = 1, nonRetryableError = true))
        assertEquals(BootStartOutcome.COMPLETE, BootStartPolicy.evaluate(err, hasConfigServer = true, attempt = BootStartPolicy.MAX_ATTEMPTS))
    }

    @Test fun `manifest declares BootStartJobService with BIND_JOB_SERVICE and ACCESS_NETWORK_STATE`() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(manifest)
        val root = doc.documentElement
        val permissions = root.children("uses-permission").map { it.androidAttribute("name") }
        assertTrue(permissions.contains("android.permission.ACCESS_NETWORK_STATE"))

        val app = root.children("application").single()
        val jobService = app.children("service").single { it.androidAttribute("name") == ".boot.BootStartJobService" }
        assertEquals("false", jobService.androidAttribute("exported"))
        assertEquals("android.permission.BIND_JOB_SERVICE", jobService.androidAttribute("permission"))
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
