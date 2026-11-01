package app.bookscanner

import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import app.bookscanner.databinding.ItemThumbBinding
import java.io.File

/** 底部缩略图列表。点击某页 → 预览 / 删除。 */
class ThumbAdapter(
    private val thumbOf: (File) -> File,
    private val onClick: (index: Int, page: File) -> Unit
) : RecyclerView.Adapter<ThumbAdapter.VH>() {

    private var items: List<File> = emptyList()

    class VH(val b: ItemThumbBinding) : RecyclerView.ViewHolder(b.root)

    fun submit(list: List<File>) {
        items = list
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemThumbBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val page = items[position]
        holder.b.thumbImage.setImageBitmap(BitmapFactory.decodeFile(thumbOf(page).absolutePath))
        holder.b.thumbLabel.text = (position + 1).toString()
        holder.b.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(pos, items[pos])
        }
    }
}
