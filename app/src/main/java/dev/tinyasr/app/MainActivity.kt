package dev.tinyasr.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.tinyasr.app.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: TranscriptionEngine

    private var mode = LangMode.AUTO
    private var granted = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        this.granted = granted
        if (granted) {
            engine.start(mode)
        } else {
            toast(getString(R.string.mic_permission_needed))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        engine = TranscriptionEngine(applicationContext)

        binding.langGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            mode = when (checkedId) {
                R.id.langEn -> LangMode.ENGLISH
                R.id.langAm -> LangMode.AMHARIC
                else -> LangMode.AUTO
            }
        }
        binding.langGroup.check(R.id.langAuto)

        binding.startStopButton.setOnClickListener {
            if (engineListening()) {
                engine.stop()
            } else {
                requestMicAndStart()
            }
        }
        binding.copyButton.setOnClickListener { copyTranscript() }
        binding.shareButton.setOnClickListener { shareTranscript() }
        binding.clearButton.setOnClickListener { engine.clearTranscript() }

        lifecycleScope.launch {
            engine.state.collectLatest { render(it) }
        }
        lifecycleScope.launch {
            engine.level.collectLatest { binding.levelBar.progress = (it * 1000).toInt() }
        }
    }

    private var listening = false

    private fun engineListening() = listening

    private fun render(s: TranscriptState) {
        listening = s.status in setOf("starting", "detecting", "loading_model", "loading_lid", "listening")
        binding.startStopButton.text =
            getString(if (listening) R.string.btn_stop else R.string.btn_start)
        binding.statusText.text = statusText(s)
        binding.transcriptText.text = s.committed
        binding.partialText.text = s.partial
        val hasText = s.hasTranscript
        binding.copyButton.isEnabled = hasText
        binding.shareButton.isEnabled = hasText
        binding.clearButton.isEnabled = hasText
        if (s.status == "error" && s.error != null) {
            toast(getString(R.string.error_prefix, s.error))
        }
    }

    private fun statusText(s: TranscriptState): String {
        val base = when (s.status) {
            "idle" -> getString(R.string.status_idle)
            "starting" -> getString(R.string.status_loading_model)
            "loading_model" -> getString(R.string.status_loading_model)
            "loading_lid" -> getString(R.string.status_loading_lid)
            "detecting" -> {
                val d = s.detectedLang?.let { " ($it)" } ?: ""
                getString(R.string.status_detecting) + d
            }
            "listening" -> {
                val d = s.detectedLang?.let { " · $it" } ?: ""
                getString(R.string.status_listening) + d
            }
            else -> s.status
        }
        return base
    }

    private fun requestMicAndStart() {
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            engine.start(mode)
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun transcript(): String {
        val s = engine.state.value
        return (s.committed + if (s.partial.isNotEmpty()) " $s.partial" else "").trim()
    }

    private fun copyTranscript() {
        val text = transcript()
        if (text.isEmpty()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("transcript", text))
        toast("Copied")
    }

    private fun shareTranscript() {
        val text = transcript()
        if (text.isEmpty()) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(send, "Share transcript"))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        super.onPause()
        // Do not record in the background.
        if (listening) engine.stop()
    }

    override fun onDestroy() {
        engine.release()
        super.onDestroy()
    }
}
