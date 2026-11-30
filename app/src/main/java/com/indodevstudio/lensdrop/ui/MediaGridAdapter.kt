package com.indodevstudio.lensdrop.ui

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.decode.VideoFrameDecoder
import coil.load
import com.indodevstudio.lensdrop.R
import com.indodevstudio.lensdrop.databinding.ItemMediaCardBinding
import com.indodevstudio.lensdrop.models.CameraMediaItem
import java.io.File

class MediaGridAdapter(
    private val items: List<CameraMediaItem>,
    private val onSelectionChanged: () -> Unit,
    private val onEditClicked: (CameraMediaItem, Int) -> Unit
) : RecyclerView.Adapter<MediaGridAdapter.MediaViewHolder>() {

    inner class MediaViewHolder(val binding: ItemMediaCardBinding) :
        RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaViewHolder {
        val binding = ItemMediaCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return MediaViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MediaViewHolder, position: Int) {
        val item = items[position]
        val b = holder.binding
        val ctx = holder.itemView.context
        val isVideo = item.mediaType.equals("Video", ignoreCase = true)

        val localizedStatus = if (item.status == "Siap Export" || item.status == "Ready to Export") {
            ctx.getString(R.string.media_status_ready)
        } else {
            item.status
        }

        b.txtFileName.text = item.fileName
        b.txtFileMeta.text = "${item.formattedSize} • $localizedStatus"
        b.txtBadgeExt.text = item.extension.removePrefix(".")

        b.txtBadgeEdited.visibility =
            if (!isVideo && item.hasPendingEdits) View.VISIBLE else View.GONE

        b.imgVideoPlayIcon.visibility = if (isVideo) View.VISIBLE else View.GONE
        b.btnEditItem.visibility = if (isVideo || item.isEditableImage) View.VISIBLE else View.GONE
        b.btnEditItem.text = ctx.getString(if (isVideo) R.string.btn_play else R.string.btn_edit)

        val previewSource: Any? = when {
            item.localCachedPath != null -> File(item.localCachedPath!!)
            item.id.startsWith("content://") -> Uri.parse(item.id)
            else -> null
        }

        // Jangan pakai VideoFrameDecoder jika previewSource berupa file thumbnail .jpg dari Wi-Fi
        val isActualVideoStream = isVideo &&
                !(item.localCachedPath?.endsWith(".jpg", ignoreCase = true) == true)

        if (previewSource != null) {
            b.imgThumbnail.load(previewSource) {
                crossfade(true)
                if (isActualVideoStream) {
                    decoderFactory { result, options, _ ->
                        VideoFrameDecoder(result.source, options)
                    }
                }
                placeholder(R.drawable.ic_camera)
                error(R.drawable.ic_camera)
            }
        } else {
            b.imgThumbnail.setImageResource(
                if (isVideo) R.drawable.ic_play_circle else R.drawable.ic_camera
            )
        }

        b.chkSelect.setOnCheckedChangeListener(null)
        b.chkSelect.isChecked = item.isSelected
        b.chkSelect.setOnCheckedChangeListener { _, isChecked ->
            item.isSelected = isChecked
            onSelectionChanged()
        }

        b.btnEditItem.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION) {
                onEditClicked(item, adapterPos)
            }
        }

        b.imgThumbnail.setOnClickListener {
            if (isVideo) {
                val adapterPos = holder.bindingAdapterPosition
                if (adapterPos != RecyclerView.NO_POSITION) {
                    onEditClicked(item, adapterPos)
                }
            } else {
                b.chkSelect.isChecked = !b.chkSelect.isChecked
            }
        }
    }

    override fun getItemCount(): Int = items.size
}