package app.bookscanner

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.bookscanner.databinding.ItemThumbBinding
import app.bookscanner.processing.PageStatus
import java.io.File

/** 底部缩略图列表。点击某页 → 预览 / 删除。处理中、待复核、处理失败的页在页码上标出。 */
class ThumbAdapter(
    private val thumbOf: (File) -> File,
    private val onClick: (index: Int, page: File) -> Unit
) : RecyclerView.Adapter<ThumbAdapter.VH>() {

    private var items: List<File> = emptyList()
    private var statuses: Map<String, PageStatus> = emptyMap()

    class VH(val b: ItemThumbBinding) : RecyclerView.ViewHolder(b.root)

    fun submit(list: List<File>, status: Map<String, PageStatus> = emptyMap()) {
        items = list
        statuses = status
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemThumbBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val page = items[position]
        holder.b.thumbImage.setImageBitmap(BitmapFactory.decodeFile(thumbOf(page).absolutePath))
        val number = (position + 1).toString()
        when (statuses[page.name]) {
            PageStatus.FAILED -> {
                holder.b.thumbLabel.text = "$number 失败"
                holder.b.thumbLabel.setBackgroundColor(0xE6C62828.toInt())
            }
            PageStatus.QUEUED, PageStatus.PROCESSING -> {
                holder.b.thumbLabel.text = "$number 处理中"
                holder.b.thumbLabel.setBackgroundColor(0xE61565C0.toInt())
            }
            PageStatus.REVIEW -> {
                holder.b.thumbLabel.text = "$number 复核"
                holder.b.thumbLabel.setBackgroundColor(0xE6E65100.toInt())
            }
            else -> {
                holder.b.thumbLabel.text = number
                holder.b.thumbLabel.setBackgroundColor(0xB3000000.toInt())
            }
        }
        holder.b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(pos, items[pos])
        }
    }
}
