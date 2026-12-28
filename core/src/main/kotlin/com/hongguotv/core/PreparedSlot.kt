// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.Closeable

/** One cancellable speculative result. Claim transfers ownership; stale completions close themselves. */
class PreparedSlot<T: Closeable>(private val clock: ()->Long,private val ttl: Long=120_000) {
    private var revision=0L
    private var key=""
    private var readyAt=0L
    private var value: T?=null
    @Synchronized fun begin(next: String): Long { clear(); key=next; return revision }
    @Synchronized fun complete(ticket: Long,next: String,result: T): Boolean {
        if(ticket!=revision || key!=next || value!=null) { result.close(); return false }
        value=result; readyAt=clock(); return true
    }
    @Synchronized fun take(next: String): T? {
        val result=value?.takeIf { key==next && clock()-readyAt in 0..ttl }
        if(result!=null) value=null
        clear()
        return result
    }
    /** Transfer ownership without closing the value (e.g. handed to a player timeline). */
    @Synchronized fun detach(next: String): T? {
        val result=value?.takeIf { key==next && clock()-readyAt in 0..ttl }
        value=null; clear()
        return result
    }
    @Synchronized fun isFresh(next: String): Boolean = value!=null && key==next && clock()-readyAt in 0..ttl
    @Synchronized fun clear() { revision++; value?.close(); value=null; key="" }
}

/** Bounded LRU of speculative results (e.g. neighbouring free-look sources); claim transfers ownership. */
class PreparedSlots<T: Closeable>(private val clock: ()->Long, private val max: Int=4, private val ttl: Long=90_000) {
    private class Entry<T: Closeable>(val value: T, val readyAt: Long)
    private val entries = LinkedHashMap<String, Entry<T>>()
    @Synchronized fun has(key: String): Boolean {
        val e = entries[key] ?: return false
        if (clock() - e.readyAt !in 0..ttl) { entries.remove(key)?.value?.close(); return false }
        return true
    }
    @Synchronized fun put(key: String, value: T) {
        entries.remove(key)?.value?.close()
        entries[key] = Entry(value, clock())
        while (entries.size > max) entries.remove(entries.keys.first())?.value?.close()
    }
    @Synchronized fun take(key: String): T? {
        val e = entries.remove(key) ?: return null
        return if (clock() - e.readyAt in 0..ttl) e.value else { e.value.close(); null }
    }
    @Synchronized fun clear() { entries.values.forEach { it.value.close() }; entries.clear() }
}
