package com.akinachan.mipayhce.xposed.adapter

import com.akinachan.mipayhce.xposed.adapter.hyperos3.HyperOs3SystemAdapter
import com.akinachan.mipayhce.xposed.adapter.hyperos4.HyperOs4SystemAdapter
import com.akinachan.mipayhce.xposed.core.port.SystemAdapter

object SystemAdapterRegistry {

    private val registeredAdapters: List<SystemAdapter> by lazy {
        listOf(
            HyperOs4SystemAdapter(),
            HyperOs3SystemAdapter()
        )
    }

    private val resolvedAdapter: SystemAdapter? by lazy {
        registeredAdapters
            .sortedByDescending { it.priority }
            .firstOrNull { adapter ->
                try {
                    adapter.matches()
                } catch (_: Throwable) {
                    false
                }
            }
    }

    fun allAdapters(): List<SystemAdapter> = registeredAdapters

    fun resolve(): SystemAdapter? = resolvedAdapter

    fun currentRequiredPackages(): Set<String> {
        val adapter = resolve() ?: return emptySet()
        return LinkedHashSet<String>().apply {
            addAll(adapter.nfcPackages)
            addAll(adapter.walletPackages)
        }
    }

    fun allKnownPackages(): Set<String> {
        return LinkedHashSet<String>().apply {
            for (adapter in allAdapters()) {
                addAll(adapter.nfcPackages)
                addAll(adapter.walletPackages)
            }
        }
    }
}
