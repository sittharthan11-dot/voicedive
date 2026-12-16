package com.voicedive.app

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast

/**
 * Entry point for NFC tags and automation apps:
 *   voicedive://run?cmd=turn%20on%20the%20projector
 *   voicedive://run?cmd=my%20setup
 * Projector commands, scenes and instant shortcuts run straight away; anything else
 * (which could act on your screen) asks you first, so a random link can't control your phone.
 */
class RunActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cmd = intent?.data?.getQueryParameter("cmd")?.trim().orEmpty()
        if (cmd.isEmpty()) {
            finish()
            return
        }
        if (Router.isSafeForLinks(this, cmd)) {
            run(cmd)
        } else {
            AlertDialog.Builder(this)
                .setTitle("Run this in VoiceDive?")
                .setMessage("\"$cmd\"")
                .setPositiveButton("Run") { _, _ -> run(cmd) }
                .setNegativeButton("Cancel") { _, _ -> finish() }
                .setOnCancelListener { finish() }
                .show()
        }
    }

    private fun run(cmd: String) {
        val app = applicationContext
        Router.handle(this, cmd) { msg -> Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
        finish()
    }
}
