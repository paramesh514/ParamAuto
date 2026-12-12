package com.parampilot.auto

/**
 * THE comma BLE bridge identity rule (review H1). The bridge
 * advertises as exactly "Galaxy" and exposes [GalaxyBle.SERVICE_UUID];
 * a bare contains("Galaxy") also matches Samsung Galaxy Buds/Watch/
 * Tab/phones, which must never count as the comma. Prefer the
 * service UUID; by name accept only the bridge's exact advertised
 * name, a "Galaxy Bridge" prefix, or a comma/StarPilot name.
 */
object CommaDeviceMatcher {

    fun isBridge(name: String?, serviceUuids: Collection<String>? = null): Boolean {
        if (serviceUuids?.any { it.equals(GalaxyBle.SERVICE_UUID, ignoreCase = true) } == true) {
            return true
        }
        val n = name?.trim().orEmpty()
        if (n.isEmpty()) return false
        if (n.equals("Galaxy", ignoreCase = true)) return true
        if (n.startsWith("Galaxy Bridge", ignoreCase = true)) return true
        if (n.startsWith("Galaxy-Bridge", ignoreCase = true)) return true
        // Any other Galaxy-* / Galaxy * name is Samsung gear.
        if (n.contains("galaxy", ignoreCase = true)) return false
        return n.contains("comma", ignoreCase = true) ||
            n.contains("starpilot", ignoreCase = true)
    }
}
