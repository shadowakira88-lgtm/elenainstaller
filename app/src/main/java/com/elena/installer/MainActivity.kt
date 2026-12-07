package com.elena.installer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Store.init(this)
        setContent { ElenaTheme { Root() } }
        Store.refresh()
    }

    override fun onResume() {
        super.onResume()
        Store.onResume()
    }
}
