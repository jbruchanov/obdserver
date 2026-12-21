@file:OptIn(ExperimentalMaterial3Api::class)

package com.jibru.obdserver

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeGesturesPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jibru.obdserver.ui.theme.ObdServerTheme
import org.apache.commons.lang.StringEscapeUtils
import org.apache.commons.lang.StringUtils

class UiState {
    var service by mutableStateOf<ObdServerService?>(null)
    var selectedTab by mutableStateOf(0)

    var responseDelay by mutableStateOf(0L)
}

class MainActivity : ComponentActivity(), ObdServerEventHandler {

    private val uiState = UiState()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            uiState.service = (service as ObdServerBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            uiState.service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bindService(Intent(this, ObdServerService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent {
            ObdServerTheme {
                // A surface container using the 'background' color from the theme
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    ObdServer(uiState, this@MainActivity)
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        unbindService(connection)
    }

    private val permissionsRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        if (results.values.all { it }) {
            startServer()
        } else {
            Toast.makeText(this, "Bluetooth permissions are needed to start the server", Toast.LENGTH_LONG).show()
        }
    }

    private val enableBluetoothRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            // Not startServer(): the adapter may still be turning on, which would ask again; the service waits for it.
            uiState.service?.startServer()
        } else {
            Toast.makeText(this, "Bluetooth is needed to start the server", Toast.LENGTH_LONG).show()
        }
    }

    override fun onStartStopClicked() {
        if (ObdServerService.serverState.value == ServerState.Stopped) {
            startServer()
        } else {
            uiState.service?.stopServer()
        }
    }

    /** Asks for missing permissions, then for BT to be turned on; each granted answer comes back here. */
    private fun startServer() {
        val service = uiState.service ?: return
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        when {
            missing.isNotEmpty() -> permissionsRequest.launch(missing.toTypedArray())
            getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled != true ->
                enableBluetoothRequest.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))

            else -> service.startServer()
        }
    }

    override fun updateSettings() {
        val service = uiState.service ?: return
        service.responseDelay = uiState.responseDelay
    }

    companion object {
        val permissions = buildSet {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
}

interface ObdServerEventHandler {
    fun onStartStopClicked()
    fun updateSettings()
}

@Composable
fun ObdServer(uiState: UiState, eventHandler: ObdServerEventHandler) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(8.dp)
    ) {

        val service = uiState.service
        if (service == null) {
            Text(text = "Waiting for service...")
        } else {
            TabRow(
                selectedTabIndex = uiState.selectedTab, modifier = Modifier.fillMaxWidth()
            ) {
                val tabs = remember { listOf("Server", "Responses") }
                tabs.forEachIndexed { index, s ->
                    Tab(selected = uiState.selectedTab == index, onClick = { uiState.selectedTab = index }, modifier = Modifier.height(48.dp)) {
                        Text(text = s)
                    }
                }
            }

            when (uiState.selectedTab) {
                0 -> ServerTab(uiState, eventHandler)
                1 -> Responses(uiState, eventHandler)
            }
        }
    }
}

@Composable
private fun ServerTab(uiState: UiState, eventHandler: ObdServerEventHandler) {
    val state by ObdServerService.serverState.collectAsState()
    val logs by ObdServerService.serverLogs.collectAsState()
    Column(modifier = Modifier.fillMaxSize()) {
        Text("Log:")
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(logs) { item ->
                Text(
                    text = item,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                )
            }
        }
        Row {
            Button(onClick = eventHandler::onStartStopClicked) {
                Text(
                    when (state) {
                        ServerState.Stopped -> "Start"
                        ServerState.Starting -> "Stop (starting…)"
                        ServerState.WaitingForBluetooth -> "Stop (Bluetooth off)"
                        ServerState.Running -> "Stop"
                    }
                )
            }

            Button(onClick = { ObdServerService.serverLogs.value = emptyList() }) {
                Text("Clear Log")
            }
        }
    }
}

@Composable
private fun Responses(uiState: UiState, eventHandler: ObdServerEventHandler) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeGesturesPadding()
            .verticalScroll(rememberScrollState())
    ) {
        Text("Delay:${uiState.responseDelay}ms")
        Slider(
            value = uiState.responseDelay.toFloat(),
            valueRange = 0f.rangeTo(5000f),
            onValueChange = { uiState.responseDelay = it.toLong() },
            onValueChangeFinished = eventHandler::updateSettings
        )

        Defaults.defaults
            .keys
            .sorted()
            .forEach { key ->
                val items = Defaults.defaults[key]
                items?.forEachIndexed { index, value ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val label = if (items.size > 1) "$key#$index" else key
                        Text(label, modifier = Modifier.width(64.dp))
                        var text by remember(key, index) { mutableStateOf(StringEscapeUtils.escapeJava(value)) }
                        TextField(
                            value = text,
                            onValueChange = { t ->
                                text = t
                                items[index] = StringEscapeUtils.unescapeJava(t)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

            }
    }
}
