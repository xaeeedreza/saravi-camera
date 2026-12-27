package com.saravi.camera.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.saravi.camera.R
import com.saravi.camera.media.SaraviMediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-screen built-in media viewer for BOTH photos and recorded videos inside DCIM/Saravi.
 */
class GalleryActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var videoView: VideoView
    private lateinit var tvEmpty: TextView
    private lateinit var tvInfo: TextView
    private lateinit var tvCounter: TextView

    private val items = mutableListOf<SaraviMediaStore.SaraviMediaItem>()
    private var currentIndex = 0
    private var mediaController: MediaController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_gallery)

        imageView = findViewById(R.id.galleryImageView)
        videoView = findViewById(R.id.galleryVideoView)
        tvEmpty = findViewById(R.id.tvGalleryEmpty)
        tvInfo = findViewById(R.id.tvGalleryInfo)
        tvCounter = findViewById(R.id.tvGalleryCounter)

        val topBar = findViewById<View>(R.id.galleryTopBar)
        val bottomBar = findViewById<View>(R.id.galleryBottomBar)
        val baseTop = topBar.paddingTop
        val baseBot = bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.galleryRoot)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            topBar.setPadding(topBar.paddingLeft, baseTop + bars.top, topBar.paddingRight, topBar.paddingBottom)
            bottomBar.setPadding(bottomBar.paddingLeft, bottomBar.paddingTop, bottomBar.paddingRight, baseBot + bars.bottom + 8)
            insets
        }

        mediaController = MediaController(this).also {
            it.setAnchorView(videoView)
            videoView.setMediaController(it)
        }

        findViewById<View>(R.id.btnGalleryClose).setOnClickListener { finish() }
        findViewById<View>(R.id.btnGalleryPrev).setOnClickListener {
            if (items.isNotEmpty()) {
                currentIndex = (currentIndex - 1 + items.size) % items.size
                displayCurrent()
            }
        }
        findViewById<View>(R.id.btnGalleryNext).setOnClickListener {
            if (items.isNotEmpty()) {
                currentIndex = (currentIndex + 1) % items.size
                displayCurrent()
            }
        }
        findViewById<View>(R.id.btnGalleryShare).setOnClickListener { shareCurrent() }
        findViewById<View>(R.id.btnGalleryDelete).setOnClickListener { confirmDeleteCurrent() }

        reloadMedia()
    }

    override fun onPause() {
        super.onPause()
        try { if (videoView.isPlaying) videoView.pause() } catch (_: Throwable) {}
    }

    private fun reloadMedia() {
        items.clear()
        items.addAll(SaraviMediaStore.listRecentMedia(this, limit = 120))
        if (currentIndex >= items.size) currentIndex = (items.size - 1).coerceAtLeast(0)
        displayCurrent()
    }

    private fun displayCurrent() {
        try { videoView.stopPlayback() } catch (_: Throwable) {}

        if (items.isEmpty()) {
            imageView.visibility = View.GONE
            videoView.visibility = View.GONE
            tvEmpty.visibility = View.VISIBLE
            tvInfo.text = getString(R.string.gallery_title)
            tvCounter.text = "0/0"
            return
        }

        tvEmpty.visibility = View.GONE
        val item = items[currentIndex]
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(item.dateAddedMs))
        val mb = String.format(Locale.US, "%.1f MB", item.sizeBytes / (1024.0 * 1024.0))
        val typeTag = if (item.isVideo) "VIDEO" else "PHOTO"
        tvInfo.text = "$typeTag • ${item.displayName} • $mb • $dateStr"
        tvCounter.text = "${currentIndex + 1}/${items.size}"

        if (item.isVideo) {
            imageView.visibility = View.GONE
            videoView.visibility = View.VISIBLE
            try {
                videoView.setVideoURI(item.uri)
                videoView.setOnPreparedListener { mp ->
                    mp.isLooping = true
                    videoView.start()
                }
                videoView.setOnErrorListener { _, _, _ ->
                    Toast.makeText(this, "Cannot play video", Toast.LENGTH_SHORT).show()
                    true
                }
            } catch (t: Throwable) {
                Toast.makeText(this, "Video error: ${t.message}", Toast.LENGTH_SHORT).show()
            }
        } else {
            videoView.visibility = View.GONE
            imageView.visibility = View.VISIBLE
            try {
                imageView.setImageURI(null)
                imageView.setImageURI(item.uri)
            } catch (t: Throwable) {
                val fallback = SaraviMediaStore.loadThumbnail(this, item, maxDim = 1024)
                imageView.setImageBitmap(fallback)
            }
        }
    }

    private fun shareCurrent() {
        val item = items.getOrNull(currentIndex) ?: return
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = if (item.isVideo) "video/mp4" else "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, item.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.gallery_share)))
        } catch (t: Throwable) {
            Toast.makeText(this, "Share failed: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteCurrent() {
        val item = items.getOrNull(currentIndex) ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.gallery_delete)
            .setMessage(item.displayName)
            .setPositiveButton(R.string.gallery_delete) { _, _ ->
                if (SaraviMediaStore.deleteMedia(this, item)) {
                    items.removeAt(currentIndex)
                    if (currentIndex >= items.size) currentIndex = (items.size - 1).coerceAtLeast(0)
                    displayCurrent()
                } else {
                    Toast.makeText(this, "Delete failed", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
