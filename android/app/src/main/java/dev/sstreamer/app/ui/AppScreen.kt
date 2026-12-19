package dev.sstreamer.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.sstreamer.app.MainViewModel
import dev.sstreamer.app.RecordingsViewModel

/** Two tabs: Live (stream + transcript) and Recordings (what is stored on the server). */
@Composable
fun AppScreen(vm: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val recordings: RecordingsViewModel = viewModel()
    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0, onClick = { tab = 0 },
                    icon = { Icon(Icons.Rounded.Mic, contentDescription = null) }, label = { Text("Live") },
                )
                NavigationBarItem(
                    selected = tab == 1, onClick = { tab = 1 },
                    icon = { Icon(Icons.Rounded.LibraryMusic, contentDescription = null) }, label = { Text("Recordings") },
                )
            }
        },
    ) { padding ->
        // only the bottom padding: the screens below handle the status bar themselves
        Box(Modifier.padding(bottom = padding.calculateBottomPadding()).fillMaxSize()) {
            if (tab == 0) MainScreen(vm) else RecordingsScreen(vm, recordings)
        }
    }
}
