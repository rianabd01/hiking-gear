package com.hikinggear.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.hikinggear.App
import com.hikinggear.platform.initHikingGearAndroid

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initHikingGearAndroid(this)
        enableEdgeToEdge()
        setContent {
            App()
        }
    }
}
