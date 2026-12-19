package dev.micam.bench

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import bridge.Bridge

class MainActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 18f
            text = "MiCamTestBench\n${BuildConfig.VERSION_NAME} · #${BuildConfig.VERSION_CODE}\n" +
                "${BuildConfig.GITHUB_REPOSITORY}\n${Bridge.runtimeInfo()}"
        })
    }
}
