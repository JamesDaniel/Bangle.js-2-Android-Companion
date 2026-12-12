package com.banglejs2.biometrics

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.viewmodel.compose.viewModel
import com.banglejs2.biometrics.ui.DashboardScreen
import com.banglejs2.biometrics.ui.DashboardViewModel
import com.banglejs2.biometrics.ui.theme.BangleBiometricsTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            BangleBiometricsTheme {
                val vm: DashboardViewModel = viewModel()
                DashboardScreen(viewModel = vm)
            }
        }
    }
}
