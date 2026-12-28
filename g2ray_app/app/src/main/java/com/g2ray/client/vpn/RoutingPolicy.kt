package com.g2ray.client.vpn

data class RoutingPolicy(
    val bypassIranianDomains: Boolean = false,
    val bypassDomains: List<String> = emptyList(),
    val excludedPackages: Set<String> = emptySet(),
    val customRulesEnabled: Boolean = false,
    val customRules: List<RoutingRule> = emptyList()
) {
    val hasDomainBypass: Boolean get() = bypassIranianDomains || bypassDomains.isNotEmpty()
    /** Some traffic leaves outside the tunnel, so its receivers see the phone's own address. */
    val showsOwnAddress: Boolean get() = hasDomainBypass || excludedPackages.isNotEmpty() ||
        activeRules.any { it.action == RoutingAction.Direct }
    val activeRules: List<RoutingRule> get() = if (customRulesEnabled) customRules.filter { it.enabled } else emptyList()

    companion object {
        fun parseDomains(text: String): List<String> = RoutingRules.plainDomains(text)
    }
}
