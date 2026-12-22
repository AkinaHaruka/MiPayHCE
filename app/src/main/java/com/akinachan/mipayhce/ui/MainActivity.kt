package com.akinachan.mipayhce.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.akinachan.mipayhce.ui.screens.MainScreen
import com.akinachan.mipayhce.ui.theme.MiPayHceTheme
import com.akinachan.mipayhce.ui.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MiPayHceTheme {
                MainScreen(viewModel = viewModel)
            }
        }
    }
}
