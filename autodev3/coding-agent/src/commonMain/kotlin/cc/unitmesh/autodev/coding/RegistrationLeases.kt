package cc.unitmesh.autodev.coding

/**
 * Generations sharing one runtime can close out of order. Keep at most one
 * registration per generation per key. A host write supersedes the whole stack.
 */
internal class RegistrationLeases<K, P : Any>(private val same: (P, P) -> Boolean) {
    private class Entry<P>(val generation: Any, val payload: P)
    private class Stack<P>(val host: P?, val entries: MutableList<Entry<P>> = mutableListOf())
    class Outcome<P>(val restore: Boolean, val payload: P?)

    private val stacks = linkedMapOf<K, Stack<P>>()

    fun install(key: K, generation: Any, payload: P, previous: P?) {
        val stack = stacks[key]?.takeIf {
            previous != null && same(it.entries.last().payload, previous)
        } ?: Stack(previous)
        stack.entries.removeAll { it.generation === generation }
        stack.entries.add(Entry(generation, payload))
        stacks[key] = stack
    }

    fun holds(key: K, generation: Any): Boolean =
        stacks[key]?.entries?.any { it.generation === generation } == true

    fun release(generation: Any, current: (K) -> P?): List<Pair<K, Outcome<P>>> =
        stacks.keys.filter { holds(it, generation) }.map { it to releaseKey(it, generation, current(it)) }

    fun releaseKey(key: K, generation: Any, current: P?): Outcome<P> {
        val stack = stacks[key] ?: return Outcome(false, null)
        val top = stack.entries.last()
        if (current == null || !same(current, top.payload)) {
            stacks.remove(key)
            return Outcome(false, null)
        }
        stack.entries.removeAll { it.generation === generation }
        if (stack.entries.isEmpty()) stacks.remove(key)
        if (top.generation !== generation) return Outcome(false, null)
        return Outcome(true, stack.entries.lastOrNull()?.payload ?: stack.host)
    }

    fun clear() = stacks.clear()
}
