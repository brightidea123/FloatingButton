package com.example.floatingbutton

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity

/**
 * Set or remove the glove-mode unlock pattern. The pattern gates the
 * automatic keyguard unlock and is stored only as a SHA-256 hash.
 */
class PatternSetupActivity : AppCompatActivity() {

    private enum class Stage { FIRST, CONFIRM }

    private var stage = Stage.FIRST
    private var firstPattern: List<Int> = emptyList()

    private lateinit var hintText: TextView
    private lateinit var patternView: PatternLockView

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pattern_setup)

        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        val hasPattern = !prefs.getString(FloatingButtonApp.KEY_PATTERN_HASH, null).isNullOrEmpty()

        hintText = findViewById(R.id.patternHintText)
        hintText.setText(
            if (hasPattern) R.string.pattern_change_hint else R.string.pattern_setup_hint
        )
        findViewById<View>(R.id.patternRemoveButton).visibility =
            if (hasPattern) View.VISIBLE else View.GONE

        patternView = findViewById(R.id.patternLockView)
        patternView.onPattern = { pattern ->
            when (stage) {
                Stage.FIRST -> {
                    firstPattern = pattern
                    stage = Stage.CONFIRM
                    hintText.setText(R.string.pattern_repeat_hint)
                }

                Stage.CONFIRM -> {
                    if (pattern == firstPattern) {
                        prefs.edit()
                            .putString(
                                FloatingButtonApp.KEY_PATTERN_HASH,
                                PatternLockView.hash(pattern)
                            )
                            .apply()
                        Toast.makeText(this, R.string.pattern_saved, Toast.LENGTH_SHORT).show()
                        finish()
                    } else {
                        stage = Stage.FIRST
                        patternView.flashError()
                        hintText.setText(R.string.pattern_mismatch)
                    }
                }
            }
        }

        findViewById<View>(R.id.patternRemoveButton).setOnClickListener {
            prefs.edit().remove(FloatingButtonApp.KEY_PATTERN_HASH).apply()
            Toast.makeText(this, R.string.pattern_removed, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
