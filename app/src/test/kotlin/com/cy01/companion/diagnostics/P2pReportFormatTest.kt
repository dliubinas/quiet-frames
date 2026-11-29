package com.cy01.companion.diagnostics

import com.cy01.link.media.P2pDiagnosticOutcome
import com.cy01.link.media.P2pDiagnosticReport
import com.cy01.link.media.P2pGroupSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that the diagnostic report distinguishes success, refusal, and failure.
 */
class P2pReportFormatTest {
    @Test fun `missing and ambiguous IPv4 measurements show explicit negative results`() {
        for (reason in listOf("Interface p2p0 has no IPv4 address", "Interface p2p0 has multiple IPv4 addresses")) {
            val report = P2pDiagnosticReport(
                outcome = P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK,
                interfaceName = "p2p0", interfaceAddressFailure = reason,
                bindProbe = "refused — $reason; source-address bind skipped",
            )
            val lines = formatP2pDiagnosticReport(report)
            assertTrue(lines.contains("Interface addresses unreadable: $reason"))
            assertTrue(lines.contains("Socket bind probe: refused — $reason; source-address bind skipped"))
        }
    }

    @Test
    fun `each outcome is labelled with its letter`() {
        assertTrue(p2pOutcomeLabel(P2pDiagnosticOutcome.NETWORK_AVAILABLE).startsWith("A —"))
        assertTrue(p2pOutcomeLabel(P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK).startsWith("B —"))
        assertTrue(p2pOutcomeLabel(P2pDiagnosticOutcome.GROUP_NOT_FORMED).startsWith("C —"))
        assertTrue(p2pOutcomeLabel(P2pDiagnosticOutcome.REFUSED_GROUP_EXISTS)
            .startsWith("Refused"))
        assertTrue(p2pOutcomeLabel(P2pDiagnosticOutcome.PERMISSION_DENIED)
            .startsWith("Refused"))
        assertTrue(p2pOutcomeLabel(P2pDiagnosticOutcome.FAILED).startsWith("Failed"))
    }

    @Test
    fun `outcome B says plainly that the import design is wrong`() {
        assertTrue(
            p2pOutcomeLabel(P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK)
                .contains("import design is wrong"),
        )
    }

    @Test
    fun `a full report renders every piece of evidence`() {
        val report = P2pDiagnosticReport(
            outcome = P2pDiagnosticOutcome.NETWORK_AVAILABLE,
            group = P2pGroupSnapshot("p2p-wlan0-0", true, "DIRECT-xy", 1),
            interfaceName = "p2p-wlan0-0",
            groupOwnerAddress = "192.168.49.1",
            network = "123:NetworkAgentInfo",
            linkAddresses = listOf("192.168.49.1/24"),
            routes = listOf("-> 192.168.49.0/24 via direct dev p2p-wlan0-0"),
            dwellMs = 60_000,
            groupCreated = true,
            groupRemoved = true,
        )

        assertEquals(
            listOf(
                "Outcome: A — Android exposes the group as a bindable Network",
                "Group: interface=p2p-wlan0-0, owner=true, name=DIRECT-xy, clients=1",
                "Interface: p2p-wlan0-0",
                "Group owner address: 192.168.49.1",
                "Network: 123:NetworkAgentInfo",
                "Link addresses: 192.168.49.1/24",
                "Routes: -> 192.168.49.0/24 via direct dev p2p-wlan0-0",
                "Held for ADB: 60 s",
                "Group created: yes",
                "Group removed: yes",
            ),
            formatP2pDiagnosticReport(report),
        )
    }

    @Test
    fun `a group without an Android network still reports source address binding`() {
        // Keep the outcome label comparable across live runs and report source
        // address binding on its own lines.
        val report = P2pDiagnosticReport(
            outcome = P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK,
            interfaceName = "p2p0",
            networkFailure = "No Android Network matches Wi-Fi Direct interface p2p0",
            interfaceAddresses = listOf("192.168.49.1/24"),
            bindProbe = "bound to 192.168.49.1:41234; nothing sent",
            groupCreated = true,
            groupRemoved = true,
        )

        val lines = formatP2pDiagnosticReport(report)
        assertTrue(lines.contains("Interface addresses: 192.168.49.1/24"))
        assertTrue(lines.contains("Socket bind probe: bound to 192.168.49.1:41234; nothing sent"))
        assertTrue(lines.contains("Network not usable: No Android Network matches Wi-Fi Direct interface p2p0"))
    }

    @Test
    fun `an unreadable interface is stated rather than shown as no addresses`() {
        val report = P2pDiagnosticReport(
            outcome = P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK,
            interfaceName = "p2p0",
            interfaceAddressFailure = "SocketException",
            bindProbe = "refused — Cannot assign requested address",
            groupCreated = true,
        )

        val lines = formatP2pDiagnosticReport(report)
        assertTrue(lines.contains("Interface addresses unreadable: SocketException"))
        assertTrue(lines.none { it.startsWith("Interface addresses:") })
        assertTrue(lines.contains("Socket bind probe: refused — Cannot assign requested address"))
    }

    @Test
    fun `a refusal and a failed removal are both stated`() {
        val report = P2pDiagnosticReport(
            outcome = P2pDiagnosticOutcome.REFUSED_GROUP_EXISTS,
            existingGroup = P2pGroupSnapshot("p2p-wlan0-0", false, "DIRECT-other", 2),
            failure = "Refused: a Wi-Fi Direct group already exists that this check did not create.",
        )

        val lines = formatP2pDiagnosticReport(report)
        assertTrue(lines.any { it.startsWith("Pre-existing group:") })
        assertTrue(lines.any { it.startsWith("Detail: Refused") })
        assertTrue(lines.any { it == "Group created: no" })
        assertTrue("no removal was attempted, so none is claimed",
            lines.none { it.startsWith("Group removed") })
    }

    @Test
    fun `a failed removal is reported as attempted and failed`() {
        val report = P2pDiagnosticReport(
            outcome = P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK,
            groupCreated = true,
            groupRemoved = false,
            removalFailure = "Wi-Fi Direct request failed (reason 3)",
        )

        val lines = formatP2pDiagnosticReport(report)
        assertTrue(lines.contains("Group removed: no"))
        assertTrue(lines.contains("Removal failure: Wi-Fi Direct request failed (reason 3)"))
    }
}
