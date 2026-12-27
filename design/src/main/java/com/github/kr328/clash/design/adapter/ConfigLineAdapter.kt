package com.github.kr328.clash.design.adapter

import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.R

/**
 * 将大型运行时 YAML 文本按固定行数分块，交由 RecyclerView 懒加载测量与渲染，
 * 避免单个超长 TextView 在主线程触发全量排版卡顿。
 */
object ConfigLineChunker {
    const val DEFAULT_LINES_PER_CHUNK = 40

    fun chunk(content: String, linesPerChunk: Int = DEFAULT_LINES_PER_CHUNK): List<String> {
        if (content.isEmpty()) return emptyList()
        val size = linesPerChunk.coerceAtLeast(1)
        val lines = content.split('\n')
        val out = ArrayList<String>((lines.size + size - 1) / size)
        var i = 0
        while (i < lines.size) {
            val end = minOf(i + size, lines.size)
            out.add(lines.subList(i, end).joinToString("\n"))
            i = end
        }
        return out
    }
}

class ConfigLineAdapter : RecyclerView.Adapter<ConfigLineAdapter.Holder>() {
    class Holder(val textView: TextView) : RecyclerView.ViewHolder(textView)

    var chunks: List<String> = emptyList()

    fun replaceChunks(newChunks: List<String>) {
        chunks = newChunks
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val res = parent.resources
        val padH = res.getDimensionPixelSize(R.dimen.logcat_padding_horizontal)
        val view = TextView(parent.context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setTextAppearance(com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2)
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.35f)
            setPadding(padH, 0, padH, 0)
            setTextIsSelectable(true)
        }
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val res = holder.itemView.resources
        val padV = res.getDimensionPixelSize(R.dimen.logcat_padding_vertical)
        val padH = res.getDimensionPixelSize(R.dimen.logcat_padding_horizontal)
        val topPad = if (position == 0) padV else 0
        val bottomPad = if (position == chunks.lastIndex) padV else 0
        holder.textView.setPadding(padH, topPad, padH, bottomPad)
        holder.textView.text = chunks[position]
    }

    override fun getItemCount(): Int = chunks.size
}
