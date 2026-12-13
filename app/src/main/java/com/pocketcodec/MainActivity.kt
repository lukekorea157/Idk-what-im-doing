package com.pocketcodec

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private var input: Uri? = null
    private var output: Uri? = null
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var bytes: TextView
    private lateinit var convert: Button
    private lateinit var cancel: Button
    private lateinit var share: Button

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ConvertService.ACTION_PROGRESS -> {
                    val percent = intent.getIntExtra("percent", 0)
                    progress.progress = percent
                    bytes.text = "${intent.getLongExtra("bytes", 0L)} bytes written"
                    status.text = "Converting… $percent%"
                }
                ConvertService.ACTION_DONE -> {
                    output = intent.data
                    status.text = "Conversion complete"
                    convert.isEnabled = true; cancel.isEnabled = false; share.isEnabled = output != null
                }
                ConvertService.ACTION_ERROR -> {
                    status.text = intent.getStringExtra("message") ?: "Conversion failed"
                    convert.isEnabled = true; cancel.isEnabled = false
                    Toast.makeText(this@MainActivity, status.text, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24); gravity = Gravity.CENTER_HORIZONTAL }
        status = TextView(this).apply { text = "Choose a WebM audio file"; textSize = 17f; contentDescription = "Conversion status" }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = 0 }
        bytes = TextView(this).apply { text = "0 bytes written" }
        val open = Button(this).apply { text = "Open WebM"; contentDescription = "Choose a WebM file"; setOnClickListener { openInput() } }
        convert = Button(this).apply { text = "Convert to MP3"; isEnabled = false; setOnClickListener { createOutput() } }
        cancel = Button(this).apply { text = "Cancel"; isEnabled = false; setOnClickListener { startService(Intent(this@MainActivity, ConvertService::class.java).setAction(ConvertService.ACTION_CANCEL)); status.text = "Cancelling…"; convert.isEnabled = true; cancel.isEnabled = false } }
        share = Button(this).apply { text = "Share MP3"; isEnabled = false; setOnClickListener { shareOutput() } }
        val bitrateInfo = TextView(this).apply { text = "Automatic bitrate: 128 kbps stereo / 64 kbps mono for sources below 96 kbps"; contentDescription = text }
        root.addView(status); root.addView(open); root.addView(bitrateInfo); root.addView(convert); root.addView(progress, LinearLayout.LayoutParams(-1, 48)); root.addView(bytes); root.addView(cancel); root.addView(share)
        setContentView(root)
        val filter = IntentFilter().apply { addAction(ConvertService.ACTION_PROGRESS); addAction(ConvertService.ACTION_DONE); addAction(ConvertService.ACTION_ERROR) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
    }

    private fun openInput() { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"; putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/webm", "video/webm", "application/octet-stream")); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, 10) }
    private fun createOutput() { startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "audio/mpeg"; putExtra(Intent.EXTRA_TITLE, "converted.mp3"); addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }, 11) }

    @Deprecated("Activity result API kept to avoid AndroidX dependency")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        if (requestCode == 10) {
            input = data.data
            runCatching { contentResolver.takePersistableUriPermission(input!!, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            status.text = "Selected: ${input!!.lastPathSegment ?: "WebM"}"
            convert.isEnabled = true
        } else if (requestCode == 11) {
            output = data.data
            val inUri = input ?: return
            val outUri = output ?: return
            contentResolver.takePersistableUriPermission(outUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            convert.isEnabled = false; cancel.isEnabled = true; share.isEnabled = false; progress.progress = 0
            val service = Intent(this, ConvertService::class.java).apply { putExtra("input", inUri.toString()); putExtra("output", outUri.toString()); putExtra("bitrate", 128) }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        }
    }

    private fun shareOutput() {
        val uri = output ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "audio/mpeg"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "Share MP3"))
    }

    override fun onDestroy() { runCatching { unregisterReceiver(receiver) }; super.onDestroy() }
}
