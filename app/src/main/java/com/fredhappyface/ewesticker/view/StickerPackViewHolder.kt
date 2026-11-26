package com.fredhappyface.ewesticker.view

import android.view.View
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import coil.request.Disposable
import com.fredhappyface.ewesticker.R

class StickerPackViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
	val stickerThumbnail: ImageView = itemView.findViewById(R.id.stickerButton)
	// In-flight thumbnail load; cancelled when the view is recycled.
	var request: Disposable? = null
}
