package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.ProvidersDesign
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.util.scheduleCriticalWork
import com.github.kr328.clash.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R

class ProvidersActivity : BaseActivity<ProvidersDesign>() {
    override suspend fun main() {
        val providers = withClash { queryProviders().sorted() }
        val design = ProvidersDesign(this, providers)

        setContentDesign(design)

        val ticker = ticker(TimeUnit.MINUTES.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ProfileLoaded -> {
                            val newList = withClash { queryProviders().sorted() }

                            if (newList != providers) {
                                startActivity(ProvidersActivity::class.intent)

                                finish()
                            }
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        is ProvidersDesign.Request.Update -> {
                            val index = it.index
                            val provider = it.provider
                            val startedText = getString(R.string.provider_update_started, provider.name)
                            val doneText = getString(R.string.provider_update_done, provider.name)
                            val appContext = applicationContext
                            val activityRef = WeakReference(this@ProvidersActivity)
                            val designRef = WeakReference(design)
                            scheduleCriticalWork("订阅更新") {
                                try {
                                    withContext(Dispatchers.Main) {
                                        val act = activityRef.get()
                                        val d = designRef.get()
                                        if (act != null && !act.isDestroyed && !act.isFinishing && d != null) {
                                            d.showNativeToast(startedText)
                                        }
                                    }
                                    Remote.service.withTemporaryBind {
                                        withClash {
                                            updateProvider(provider.type, provider.name)
                                        }
                                    }

                                    withContext(Dispatchers.Main) {
                                        val act = activityRef.get()
                                        val d = designRef.get()
                                        if (act != null && !act.isDestroyed && !act.isFinishing && d != null) {
                                            d.showNativeToast(doneText)
                                            d.notifyChanged(index)
                                        }
                                    }
                                } catch (e: Exception) {
                                    val failureText = appContext.getString(
                                        R.string.format_update_provider_failure,
                                        provider.name,
                                        e.message
                                    )
                                    withContext(Dispatchers.Main) {
                                        val act = activityRef.get()
                                        val d = designRef.get()
                                        if (act != null && !act.isDestroyed && !act.isFinishing && d != null) {
                                            d.showExceptionToast(failureText)
                                            d.notifyUpdated(index)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (activityStarted) {
                    ticker.onReceive {
                        design.updateElapsed()
                    }
                }
            }
        }
    }
}