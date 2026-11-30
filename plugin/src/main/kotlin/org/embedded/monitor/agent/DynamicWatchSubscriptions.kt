package org.embedded.monitor.agent

import org.embedded.monitor.agent.AgentService.DynamicWatchTarget

/** A panel owns only its own targets. The sampler reads the largest requested view of each address. */
internal class DynamicWatchSubscriptions {
    private val subscriptions = LinkedHashMap<Any, List<DynamicWatchTarget>>()

    /** Call under the service's dynamic-target lock. Null means the owner has no subscription change. */
    fun replace(owner: Any, targets: Collection<DynamicWatchTarget>): Map<String, DynamicWatchTarget>? {
        val valid = targets.filter { it.address >= 0x1000L }
        if (subscriptions[owner].orEmpty() == valid) return null
        if (valid.isEmpty()) subscriptions.remove(owner) else subscriptions[owner] = valid
        return buildMap {
            for (subscription in subscriptions.values) {
                for (target in subscription) {
                    val previous = get(target.id)
                    put(target.id, if (previous == null) target else target.copy(
                        size = maxOf(target.size, previous.size),
                        autoRefresh = target.autoRefresh || previous.autoRefresh,
                    ))
                }
            }
        }
    }

    fun clear() = subscriptions.clear()
}
