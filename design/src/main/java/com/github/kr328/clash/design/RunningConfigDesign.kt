package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.kr328.clash.design.adapter.ConfigLineAdapter
import com.github.kr328.clash.design.adapter.ConfigLineChunker
import com.github.kr328.clash.design.databinding.DesignRunningConfigBinding
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RunningConfigDesign(context: Context) : Design<RunningConfigDesign.Request>(context) {
    enum class Request {
        ShareByQr,
    }

    private val binding = DesignRunningConfigBinding
        .inflate(context.layoutInflater, context.root, false)

    private val adapter = ConfigLineAdapter()
    private var chunkJob: Job? = null

    override val root: View
        get() = binding.root

    fun setConfigText(content: String) {
        chunkJob?.cancel()
        chunkJob = launch(Dispatchers.Main) {
            val chunks = withContext(Dispatchers.Default) {
                ConfigLineChunker.chunk(content)
            }
            adapter.replaceChunks(chunks)
        }
    }

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.scrollRoot.layoutManager = LinearLayoutManager(context)
        binding.scrollRoot.adapter = adapter
        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)
        binding.activityBarShareView.setOnClickListener {
            requests.trySend(Request.ShareByQr)
        }
    }
}
