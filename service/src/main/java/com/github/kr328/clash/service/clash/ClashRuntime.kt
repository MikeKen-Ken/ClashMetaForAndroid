package com.github.kr328.clash.service.clash

import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.clash.module.Module
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val globalLock = Mutex()

interface ClashRuntimeScope {
    fun <E, T : Module<E>> install(module: T): T
}

interface ClashRuntime {
    fun launch()
    fun requestGc()
}

fun CoroutineScope.clashRuntime(block: suspend ClashRuntimeScope.() -> Unit): ClashRuntime {
    return object : ClashRuntime {
        override fun launch() {
            launch(Dispatchers.IO) {
                globalLock.withLock {
                    Log.d("ClashRuntime: initialize")

                    try {
                        Clash.reset()
                        Clash.clearOverride(Clash.OverrideSlot.Session)

                        coroutineScope {
                            val moduleJobs = mutableListOf<Job>()
                            val scope = object : ClashRuntimeScope {
                                override fun <E, T : Module<E>> install(module: T): T {
                                    val job = launch {
                                        module.execute()
                                    }
                                    synchronized(moduleJobs) {
                                        moduleJobs.add(job)
                                    }

                                    return module
                                }
                            }

                            try {
                                scope.block()
                            } finally {
                                withContext(NonCancellable) {
                                    val jobs = synchronized(moduleJobs) { moduleJobs.toList() }
                                    jobs.forEach { it.cancel() }
                                    jobs.joinAll()
                                }
                            }
                        }

                        cancel()
                    } finally {
                        withContext(NonCancellable) {
                            Clash.reset()
                            Clash.clearOverride(Clash.OverrideSlot.Session)

                            Log.d("ClashRuntime: destroyed")
                        }
                    }
                }
            }
        }

        override fun requestGc() {
            Clash.forceGc()
        }
    }
}