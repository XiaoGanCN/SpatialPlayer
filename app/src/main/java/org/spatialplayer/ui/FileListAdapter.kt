package org.spatialplayer.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import org.spatialplayer.R
import org.spatialplayer.media.FileEntry


/** Flat media rows with rounded thumbnails, readable filenames, and available duration/artist data. */
class FileListAdapter(
    private val onClick: (FileEntry) -> Unit,
    private val thumbnails: ThumbnailLoader? = null,
) : RecyclerView.Adapter<FileListAdapter.Holder>() {

    private val items = ArrayList<FileEntry>()

    fun submit(list: List<FileEntry>) {
        if (list == items) return
        val previous = items.size
        items.clear()
        items.addAll(list)
        // The list is rebuilt wholesale on refresh, so a diff would cost more than it saves; but
        // notifyDataSetChanged on every refresh also throws away scroll position, so only do it when
        // the shape actually changed.
        if (previous != items.size) notifyDataSetChanged() else notifyItemRangeChanged(0, items.size)
    }

    fun pausePreviews() { thumbnails?.pause() }
    fun resumePreviews() {
        thumbnails?.resume()
        if (items.isNotEmpty()) notifyItemRangeChanged(0, items.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_file, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], onClick, thumbnails)
    }

    override fun getItemCount(): Int = items.size

    /**
     * Releases queued thumbnail work once the list is detached.
     *
     * Without this the loader's pool and cache outlive the screen, and a fast back-and-forth would
     * leave several pools decoding at once.
     */
    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        thumbnails?.shutdown()
    }

    class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val density = itemView.resources.displayMetrics.density
        private val icon: ImageView = itemView.findViewById(R.id.rowIcon)
        private val title: TextView = itemView.findViewById(R.id.rowTitle)
        private val meta: TextView = itemView.findViewById(R.id.rowMeta)
        private val tags: TextView = itemView.findViewById(R.id.rowTags)
        private var boundEntry: FileEntry? = null
        private var boundClick: ((FileEntry) -> Unit)? = null

        init {
            icon.clipToOutline = true
            itemView.setOnClickListener {
                val entry = boundEntry ?: return@setOnClickListener
                Haptics.release(itemView)
                boundClick?.invoke(entry)
            }
        }

        fun bind(entry: FileEntry, onClick: (FileEntry) -> Unit, thumbnails: ThumbnailLoader?) {
            boundEntry = entry
            boundClick = onClick
            if (title.text != entry.displayName) title.text = entry.displayName

            val metaText = if (!entry.artist.isNullOrBlank()) {
                if (!entry.album.isNullOrBlank()) "${entry.artist} · ${entry.album}" else entry.artist
            } else if (entry.durationMs > 0) {
                TextSpans.timecode(entry.durationMs)
            } else {
                null
            }
            if (metaText == null) {
                if (meta.visibility != View.GONE) meta.visibility = View.GONE
            } else {
                if (meta.visibility != View.VISIBLE) meta.visibility = View.VISIBLE
                if (meta.text != metaText) meta.text = metaText
            }

            val isAudio = entry.mimeType?.startsWith("audio/") == true ||
                entry.extension in AUDIO_EXTENSIONS

            if (tags.visibility != View.GONE) tags.visibility = View.GONE

            val placeholder = if (isAudio) {
                ThumbnailLoader.PLACEHOLDER_AUDIO
            } else {
                ThumbnailLoader.PLACEHOLDER_VIDEO
            }

            if (thumbnails != null) {
                if (icon.paddingLeft != 0 || icon.paddingTop != 0 || icon.paddingRight != 0 || icon.paddingBottom != 0) {
                    icon.setPadding(0, 0, 0, 0)
                }
                val targetW = ((if (isAudio) AUDIO_ART_DP else VIDEO_SLOT_DP) * density).toInt()
                val targetH = ((if (isAudio) AUDIO_ART_DP else VIDEO_SLOT_HEIGHT_DP) * density).toInt()
                val params = icon.layoutParams
                val marginParams = params as? ViewGroup.MarginLayoutParams
                if (params.width != targetW || params.height != targetH || (marginParams != null && marginParams.marginEnd != 0)) {
                    params.width = targetW
                    params.height = targetH
                    marginParams?.marginEnd = 0
                    icon.layoutParams = params
                }
                if (icon.scaleType != ImageView.ScaleType.CENTER_CROP) {
                    icon.scaleType = ImageView.ScaleType.CENTER_CROP
                }
                thumbnails.load(entry.uri, entry.mimeType, isAudio, icon, placeholder)
            } else {
                val inset = (7 * density).toInt()
                icon.setPadding(inset, inset, inset, inset)
                icon.scaleType = ImageView.ScaleType.CENTER_INSIDE
                icon.tag = null
                icon.setImageResource(placeholder)
            }
        }

        private companion object {
            /**
             * Extensions used only when the source supplies no mime type.
             *
             * The list decides whether a row gets the square cover slot or the 16:9 frame slot, so a
             * missing entry is visible: `.aiff` was absent, so an AIFF with no mime type was laid out
             * as a video and its cover was cropped into a 58x34 rectangle. The audio-only containers
             * are all here now, including the ones that are rare on phones but common in a music
             * library.
             */
            val AUDIO_EXTENSIONS = setOf(
                "flac", "opus", "mp3", "m4a", "m4b", "aac", "ac3", "eac3", "dts", "thd",
                "mka", "aiff", "aif", "aifc", "wav", "wave", "ogg", "oga", "ape", "wv",
                "dsf", "dff", "amr", "aa", "aax", "mpc", "wma", "caf", "au", "snd", "tak",
            )

            /** Width of a video row's 16:9 thumbnail slot, in dp. Matches `item_file.xml`. */
            const val VIDEO_SLOT_DP = 88

            /** Height of a video row's thumbnail slot, in dp. */
            const val VIDEO_SLOT_HEIGHT_DP = 50

            /** Cover art is square; this is also the height of an audio row's art. */
            const val AUDIO_ART_DP = 50
        }
    }
}
