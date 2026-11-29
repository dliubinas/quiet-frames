package com.cy01.protocol;

/**
 * Risk labels for CY01 command and replay metadata. The session derives risk from the complete
 * frame using {@link Cy01CommandCatalog} because different requests can share an opcode.
 */
public enum Cy01CommandRisk {
    /** Queries state or reads a thumbnail fragment. */
    READ_ONLY,

    /** Legacy fixture metadata retained for replay compatibility. */
    CAPTURES_FILE,

    /** Changes transfer state. Each supported frame requires the issuing session's capability. */
    CHANGES_MODE
}
