package com.example.telegrambackup

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity

class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)

        Handler(Looper.getMainLooper()).postDelayed({
            val destination = if (LicenseManager.isActivated(this)) {
                LockActivity::class.java
            } else {
                ActivationActivity::class.java
            }
            startActivity(Intent(this, destination))
            finish()
        }, 1200)
    }
}
