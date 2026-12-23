package dev.localphpshell

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

class ProcessTextActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (intent?.action == Intent.ACTION_PROCESS_TEXT) {
            val selectedText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()

            if (!selectedText.isNullOrEmpty()) {
                val mainIntent = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_LPS_PROCESS_TEXT, selectedText)
                }
                startActivity(mainIntent)
            }
        }

        finish()
    }

    companion object {
        const val EXTRA_LPS_PROCESS_TEXT = "dev.localphpshell.EXTRA_LPS_PROCESS_TEXT"
    }
}
