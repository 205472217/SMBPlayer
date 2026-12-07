package com.example.smbtv

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One tile in the browser's grid mode; [path] is relative to the share root. */
data class GridItem(
    val path: String,
    val title: String,
    val subtitle: String?,
    val isDir: Boolean,
    val isVideo: Boolean,
    val isImage: Boolean,
    val size: Long,
    val modified: Long,
)

/** Grid tiles with a lazily loaded thumbnail, a title and an optional subtitle. */
class GridAdapter(
    private val onClick: (Int) -> Unit,
    private val onLongClick: ((Int) -> Unit)? = null,
    private val loader: ThumbnailLoader,
    private val scope: CoroutineScope,
) : RecyclerView.Adapter<GridAdapter.Holder>() {

    private val items = mutableListOf<GridItem>()

    /** In-flight tile loads, so leaving the screen can stop them touching SMB/disk. */
    private val jobs = ConcurrentHashMap.newKeySet<Job>()

    fun submit(newItems: List<GridItem>) {
        cancelLoads()
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    /** Cancels every in-flight tile load (called when the browser is hidden, e.g. during playback). */
    fun cancelLoads() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.thumb)
        val folderIcon: ImageView = view.findViewById(R.id.folderIcon)
        val title: TextView = view.findViewById(R.id.title)
        val subtitle: TextView = view.findViewById(R.id.subtitle)
        var job: Job? = null
        var boundPath: String? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_grid, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.job?.cancel()
        holder.job = null
        holder.boundPath = item.path

        holder.title.text = item.title
        holder.subtitle.setTextOrHide(item.subtitle)
        holder.thumb.setImageDrawable(null)
        holder.thumb.scaleType = if (item.isDir) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
        holder.folderIcon.setImageResource(
            when {
                item.isDir -> R.drawable.ic_folder
                item.isVideo -> R.drawable.ic_movie
                else -> R.drawable.ic_photo
            }
        )
        holder.folderIcon.visibility = View.VISIBLE

        holder.itemView.setOnClickListener { onClick(holder.bindingAdapterPosition) }
        holder.itemView.setOnLongClickListener {
            onLongClick?.invoke(holder.bindingAdapterPosition)
            onLongClick != null
        }

        val path = item.path
        val job = scope.launch {
            val bitmap = loader.load(item, THUMBNAIL_PX)
            if (holder.boundPath == path) {
                if (bitmap != null) {
                    holder.thumb.setImageBitmap(bitmap)
                    holder.folderIcon.visibility = View.GONE
                } else {
                    holder.thumb.setImageDrawable(null)
                    holder.folderIcon.visibility = View.VISIBLE
                }
            }
        }
        jobs += job
        job.invokeOnCompletion { jobs.remove(job) }
        holder.job = job
    }

    override fun onViewRecycled(holder: Holder) {
        holder.job?.cancel()
        holder.job = null
        holder.boundPath = null
        holder.thumb.setImageDrawable(null)
        super.onViewRecycled(holder)
    }

    override fun getItemCount() = items.size

    private fun TextView.setTextOrHide(value: String?) {
        text = value
        visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
    }
}
