package com.sonovel.android.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.sonovel.android.R
import com.sonovel.android.databinding.ItemBookResultBinding
import com.sonovel.android.databinding.ItemLocalBookBinding
import com.sonovel.android.model.BookSearchItem
import com.sonovel.android.model.LocalBook
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SearchResultAdapter(
    private val onDownloadClick: (BookSearchItem) -> Unit,
) : RecyclerView.Adapter<SearchResultAdapter.ViewHolder>() {

    private val items = mutableListOf<BookSearchItem>()
    private var busy = false

    fun submitList(newItems: List<BookSearchItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun setBusy(isBusy: Boolean) {
        busy = isBusy
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBookResultBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], busy, onDownloadClick)
    }

    class ViewHolder(
        private val binding: ItemBookResultBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(
            item: BookSearchItem,
            busy: Boolean,
            onDownloadClick: (BookSearchItem) -> Unit,
        ) {
            val ctx = binding.root.context
            val isLncrawl = item.engine == "lncrawl"
            binding.tvEngine.text = when (item.engine) {
                "lncrawl" -> "lncrawl"
                "native" -> "内置"
                else -> "SoNovel"
            }
            binding.tvEngine.setBackgroundColor(
                ContextCompat.getColor(ctx, if (isLncrawl) R.color.lncrawl_bg else R.color.sonovel_bg)
            )
            binding.tvEngine.setTextColor(
                ContextCompat.getColor(ctx, if (isLncrawl) R.color.lncrawl_fg else R.color.sonovel_fg)
            )

            binding.tvBookName.text = item.bookName
            binding.tvMeta.text = "${item.author} · ${item.sourceName}"
            binding.tvLatest.text = item.latestChapter
            binding.btnDownload.isEnabled = !busy
            binding.btnDownload.setOnClickListener { onDownloadClick(item) }
        }
    }
}

class LocalBookAdapter(
    private val onUploadDav: (LocalBook) -> Unit,
    private val onOpenFile: (LocalBook) -> Unit,
    private val onDeleteFile: (LocalBook) -> Unit,
) : RecyclerView.Adapter<LocalBookAdapter.ViewHolder>() {

    private val items = mutableListOf<LocalBook>()

    fun submitList(newItems: List<LocalBook>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemLocalBookBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], onUploadDav, onOpenFile, onDeleteFile)
    }

    class ViewHolder(
        private val binding: ItemLocalBookBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)

        fun bind(
            book: LocalBook,
            onUploadDav: (LocalBook) -> Unit,
            onOpenFile: (LocalBook) -> Unit,
            onDeleteFile: (LocalBook) -> Unit,
        ) {
            binding.tvLocalName.text = book.name
            val sizeStr = formatSize(book.sizeBytes)
            val timeStr = dateFmt.format(Date(book.modifiedMs))
            binding.tvLocalMeta.text = "$sizeStr · $timeStr"

            binding.btnUploadDav.setOnClickListener { onUploadDav(book) }
            binding.btnOpenFile.setOnClickListener { onOpenFile(book) }
            binding.btnDeleteLocal.setOnClickListener { onDeleteFile(book) }
        }

        private fun formatSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
            return String.format(Locale.US, "%.2f MB", kb / 1024.0)
        }
    }
}
