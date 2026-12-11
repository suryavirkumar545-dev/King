@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.utils

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock as jvmWithLock

open class AtomicList<T>(
    protected val backingList: MutableList<T> = mutableListOf(),
    @PublishedApi
    internal val lock: ReentrantLock = ReentrantLock()
) : List<T> {

    inline fun <R> withLock(block: () -> R): R = lock.jvmWithLock(block)

    override val size: Int
        get() = lock.jvmWithLock { backingList.size }

    override fun contains(element: T): Boolean = lock.jvmWithLock { backingList.contains(element) }

    override fun containsAll(elements: Collection<T>): Boolean =
        lock.jvmWithLock { backingList.containsAll(elements) }

    override fun get(index: Int): T = lock.jvmWithLock { backingList[index] }

    override fun indexOf(element: T): Int = lock.jvmWithLock { backingList.indexOf(element) }

    override fun isEmpty(): Boolean = lock.jvmWithLock { backingList.isEmpty() }

    override fun iterator(): Iterator<T> = lock.jvmWithLock { backingList.toList().iterator() }

    override fun lastIndexOf(element: T): Int = lock.jvmWithLock { backingList.lastIndexOf(element) }

    override fun listIterator(): ListIterator<T> = lock.jvmWithLock { backingList.toList().listIterator() }

    override fun listIterator(index: Int): ListIterator<T> =
        lock.jvmWithLock { backingList.toList().listIterator(index) }

    override fun subList(fromIndex: Int, toIndex: Int): List<T> =
        lock.jvmWithLock { backingList.toList().subList(fromIndex, toIndex) }

    operator fun plus(element: T): AtomicList<T> = lock.jvmWithLock {
        val next = backingList.toMutableList()
        next.add(element)
        AtomicList(next)
    }

    fun filter(predicate: (T) -> Boolean): AtomicList<T> = lock.jvmWithLock {
        AtomicList(backingList.filter(predicate).toMutableList())
    }

    fun <K> distinctBy(selector: (T) -> K): AtomicList<T> = lock.jvmWithLock {
        AtomicList(backingList.distinctBy(selector).toMutableList())
    }
}

class AtomicMutableList<T>(
    backingList: MutableList<T> = mutableListOf()
) : AtomicList<T>(backingList), MutableList<T> {

    override fun add(element: T): Boolean = lock.jvmWithLock { backingList.add(element) }

    override fun add(index: Int, element: T) = lock.jvmWithLock { backingList.add(index, element) }

    override fun addAll(index: Int, elements: Collection<T>): Boolean =
        lock.jvmWithLock { backingList.addAll(index, elements) }

    override fun addAll(elements: Collection<T>): Boolean =
        lock.jvmWithLock { backingList.addAll(elements) }

    override fun clear() = lock.jvmWithLock { backingList.clear() }

    override fun iterator(): MutableIterator<T> = lock.jvmWithLock { backingList.toMutableList().iterator() }

    override fun listIterator(): MutableListIterator<T> =
        lock.jvmWithLock { backingList.toMutableList().listIterator() }

    override fun listIterator(index: Int): MutableListIterator<T> =
        lock.jvmWithLock { backingList.toMutableList().listIterator(index) }

    override fun remove(element: T): Boolean = lock.jvmWithLock { backingList.remove(element) }

    override fun removeAll(elements: Collection<T>): Boolean =
        lock.jvmWithLock { backingList.removeAll(elements) }

    fun removeAll(predicate: (T) -> Boolean): Boolean =
        lock.jvmWithLock { backingList.removeAll(predicate) }

    override fun removeAt(index: Int): T = lock.jvmWithLock { backingList.removeAt(index) }

    override fun retainAll(elements: Collection<T>): Boolean =
        lock.jvmWithLock { backingList.retainAll(elements) }

    override fun set(index: Int, element: T): T = lock.jvmWithLock { backingList.set(index, element) }

    override fun subList(fromIndex: Int, toIndex: Int): MutableList<T> =
        lock.jvmWithLock { backingList.toMutableList().subList(fromIndex, toIndex) }
}
