package com.cy01.companion.diagnostics

import com.cy01.link.media.P2pDiagnosticOutcome
import com.cy01.link.media.P2pDiagnosticReport
import com.cy01.link.media.P2pGroupSnapshot

/**
 * Renders one P2P diagnostic report as the operator-readable evidence block.
 *
 * The formatter has no Android dependencies, so a JVM unit test can verify the
 * wording shown on the diagnostics screen.
 */
fun formatP2pDiagnosticReport(report: P2pDiagnosticReport): List<String> = buildList {
    add("Outcome: ${p2pOutcomeLabel(report.outcome)}")
    report.existingGroup?.let { add("Pre-existing group: ${groupLine(it)}") }
    report.group?.let { add("Group: ${groupLine(it)}") }
    report.interfaceName?.let { add("Interface: $it") }
    report.groupOwnerAddress?.let { add("Group owner address: $it") }
    report.network?.let { add("Network: $it") }
    report.networkFailure?.let { add("Network not usable: $it") }
    if (report.linkAddresses.isNotEmpty()) {
        add("Link addresses: ${report.linkAddresses.joinToString(", ")}")
    }
    if (report.routes.isNotEmpty()) {
        add("Routes: ${report.routes.joinToString("; ")}")
    }
    // The import needs a source address on the group interface. Report it even
    // when Android did not expose a matching Network, as observed on one phone.
    if (report.interfaceAddresses.isNotEmpty()) {
        add("Interface addresses: ${report.interfaceAddresses.joinToString(", ")}")
    }
    report.interfaceAddressFailure?.let { add("Interface addresses unreadable: $it") }
    report.bindProbe?.let { add("Socket bind probe: $it") }
    if (report.dwellMs > 0) add("Held for ADB: ${report.dwellMs / 1000} s")
    add("Group created: ${yesNo(report.groupCreated)}")
    report.groupRemoved?.let { add("Group removed: ${yesNo(it)}") }
    report.removalFailure?.let { add("Removal failure: $it") }
    report.failure?.let { add("Detail: $it") }
}

/** Gives each diagnostic outcome a readable label. */
fun p2pOutcomeLabel(outcome: P2pDiagnosticOutcome): String = when (outcome) {
    P2pDiagnosticOutcome.NETWORK_AVAILABLE ->
        "A — Android exposes the group as a bindable Network"
    P2pDiagnosticOutcome.GROUP_FORMED_NO_NETWORK ->
        "B — a group formed but no matching Network exists; the import design is wrong"
    P2pDiagnosticOutcome.GROUP_NOT_FORMED ->
        "C — no group formed"
    P2pDiagnosticOutcome.REFUSED_GROUP_EXISTS ->
        "Refused — a group this check did not create already existed"
    P2pDiagnosticOutcome.PERMISSION_DENIED ->
        "Refused — Wi-Fi Direct permission is not granted"
    P2pDiagnosticOutcome.FAILED ->
        "Failed — see detail"
}

private fun groupLine(group: P2pGroupSnapshot): String =
    "interface=${group.interfaceName ?: "—"}, owner=${group.isGroupOwner}, " +
        "name=${group.networkName ?: "—"}, clients=${group.clientCount}"

private fun yesNo(value: Boolean): String = if (value) "yes" else "no"
