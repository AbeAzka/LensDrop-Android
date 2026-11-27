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
        val isVideo = item.mediaType.equals("Video", ignoreCase = true)

        b.txtFileName.text = item.fileName
        b.txtFileMeta.text = "${item.formattedSize} • ${item.status}"
        b.txtBadgeExt.text = item.extension.removePrefix(".")

        // Badge "Edited" hanya untuk gambar yang sudah diedit
        b.txtBadgeEdited.visibility =
            if (!isVideo && item.hasPendingEdits) View.VISIBLE else View.GONE

        // Ikon Play & label tombol aksi sesuai tipe media
        b.imgVideoPlayIcon.visibility = if (isVideo) View.VISIBLE else View.GONE
        b.btnEditItem.visibility = if (isVideo || item.isEditableImage) View.VISIBLE else View.GONE
        b.btnEditItem.text = if (isVideo) "Putar" else "Edit"

        // Tentukan sumber gambar/video (file lokal hasil cache atau content:// URI)
        val previewSource: Any? = when {
            item.localCachedPath != null -> File(item.localCachedPath!!)
            item.id.startsWith("content://") -> Uri.parse(item.id)
            else -> null
        }

        if (previewSource != null) {
            b.imgThumbnail.load(previewSource) {
                crossfade(true)
                if (isVideo) {
                    decoderFactory { result, options, _ ->
                        VideoFrameDecoder(result.source, options)
                    }
                }
                placeholder(R.drawable.ic_camera)
                error(R.drawable.ic_camera)
            }
        } else {
            // Kamera USB/Wi-Fi yang belum di-cache tampilkan ikon placeholder
            b.imgThumbnail.setImageResource(
                if (isVideo) R.drawable.ic_play_circle else R.drawable.ic_camera
            )
        }

        // Hindari trigger listener berulang saat RecyclerView melakukan recycling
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

        // Ketuk thumbnail video juga langsung membuka pratinjau video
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