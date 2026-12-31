package com.tudominio.pcdesk

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import okhttp3.*
import org.json.JSONObject

data class ProcInfo(val pid: Int, val name: String, val mem: Double)
data class PcStats(
    val cpu: Double = 0.0,
    val ram: Double = 0.0,
    val ramDetail: String = "0 / 0 GB",
    val disk: Double = 0.0,
    val cpuTemp: String = "--",
    val gpuTemp: String = "--",
    val procs: List<ProcInfo> = emptyList(),
    val connected: Boolean = false
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Mantiene la pantalla de la tablet encendida como panel de escritorio
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PcDeskScreen()
            }
        }
    }
}

@Composable
fun PcDeskScreen() {
    var host by remember { mutableStateOf("192.168.1.50:8765") }
    var token by remember { mutableStateOf("1234") }
    var stats by remember { mutableStateOf(PcStats()) }
    var webSocket by remember { mutableStateOf<WebSocket?>(null) }

    fun connect() {
        webSocket?.close(1000, "Reconnect")
        val client = OkHttpClient()
        val req = Request.Builder().url("ws://$host/ws?token=$token").build()
        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                stats = stats.copy(connected = true)
            }
            override fun onMessage(ws: WebSocket, text: String) {
                val j = JSONObject(text)
                val pArray = j.getJSONArray("top_processes")
                val list = buildList {
                    for (i in 0 until pArray.length()) {
                        val o = pArray.getJSONObject(i)
                        add(ProcInfo(o.getInt("pid"), o.getString("name"), o.getDouble("mem")))
                    }
                }
                stats = PcStats(
                    cpu = j.getDouble("cpu_percent"),
                    ram = j.getDouble("ram_percent"),
                    ramDetail = "${j.getDouble("ram_used_gb")} / ${j.getDouble("ram_total_gb")} GB",
                    disk = j.getDouble("disk_percent"),
                    cpuTemp = j.getString("cpu_temp"),
                    gpuTemp = j.getString("gpu_temp"),
                    procs = list,
                    connected = true
                )
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                stats = stats.copy(connected = false)
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                stats = stats.copy(connected = false)
            }
        })
    }

    fun sendCmd(json: String) { webSocket?.send(json) }

    val bg = Color(0xFF0A0D12)
    val cardBg = Color(0xFF141A24)
    val accent = Color(0xFF00E5FF)

    Column(
        modifier = Modifier.fillMaxSize().background(bg).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Barra superior de conexión
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = if (stats.connected) "● ONLINE" else "● OFFLINE",
                color = if (stats.connected) Color(0xFF00E676) else Color(0xFFFF5252),
                fontWeight = FontWeight.Bold
            )
            OutlinedTextField(
                value = host, onValueChange = { host = it },
                label = { Text("IP:Puerto") }, singleLine = true,
                modifier = Modifier.width(220.dp)
            )
            OutlinedTextField(
                value = token, onValueChange = { token = it },
                label = { Text("PIN") }, singleLine = true,
                modifier = Modifier.width(110.dp)
            )
            Button(onClick = { connect() }) { Text("Conectar") }
        }

        // Cuerpo principal en 2 columnas (ideal para tablet horizontal)
        Row(modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Columna Izquierda: Telemetría + Control Deck
            Column(modifier = Modifier.weight(1.3f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatCard("CPU", "${stats.cpu.toInt()}%", "Temp: ${stats.cpuTemp}", accent, cardBg, Modifier.weight(1f))
                    StatCard("GPU", stats.gpuTemp, "Sensor LHM", Color(0xFFFFAB40), cardBg, Modifier.weight(1f))
                    StatCard("RAM", "${stats.ram.toInt()}%", stats.ramDetail, Color(0xFF00E676), cardBg, Modifier.weight(1f))
                    StatCard("DISCO C:", "${stats.disk.toInt()}%", "Uso actual", Color(0xFFB388FF), cardBg, Modifier.weight(1f))
                }

                // Control Deck Táctil
                Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().weight(1f)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                        Text("CONTROL DECK", color = Color.Gray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            DeckButton("⏮", Modifier.weight(1f)) { sendCmd("""{"action":"media","key":"media_prev"}""") }
                            DeckButton("⏯", Modifier.weight(1f)) { sendCmd("""{"action":"media","key":"media_play_pause"}""") }
                            DeckButton("⏭", Modifier.weight(1f)) { sendCmd("""{"action":"media","key":"media_next"}""") }
                            DeckButton("🔇", Modifier.weight(1f)) { sendCmd("""{"action":"media","key":"vol_mute"}""") }
                            DeckButton("🔉", Modifier.weight(1f)) { sendCmd("""{"action":"media","key":"vol_down"}""") }
                            DeckButton("🔊", Modifier.weight(1f)) { sendCmd("""{"action":"media","key":"vol_up"}""") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            DeckButton("Task Mgr", Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"taskmgr"}""") }
                            DeckButton("Terminal", Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"terminal"}""") }
                            DeckButton("Bloquear PC", Modifier.weight(1f)) { sendCmd("""{"action":"power","mode":"lock"}""") }
                            DeckButton("Suspender", Modifier.weight(1f)) { sendCmd("""{"action":"power","mode":"sleep"}""") }
                        }
                    }
                }
            }

            // Columna Derecha: Procesos con cierre rápido
            Surface(color = cardBg, shape = RoundedCornerShape(14.dp), modifier = Modifier.weight(0.7f).fillMaxHeight()) {
                Column(Modifier.padding(16.dp)) {
                    Text("PROCESOS TOP (RAM)", color = Color.Gray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(stats.procs) { proc ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(proc.name, color = Color.White, maxLines = 1)
                                    Text("PID ${proc.pid} • ${proc.mem}%", color = Color.Gray, fontSize = 11.sp)
                                }
                                TextButton(onClick = { sendCmd("""{"action":"kill","pid":${proc.pid}}""") }) {
                                    Text("Cerrar", color = Color(0xFFFF5252))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StatCard(title: String, value: String, sub: String, color: Color, bg: Color, modifier: Modifier) {
    Surface(color = bg, shape = RoundedCornerShape(14.dp), modifier = modifier.height(115.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = Color.Gray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(value, color = color, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
            Text(sub, color = Color.LightGray, fontSize = 11.sp, maxLines = 1)
        }
    }
}

@Composable
fun DeckButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier.height(54.dp),
        shape = RoundedCornerShape(10.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1F2937))
    ) { Text(label, color = Color.White, maxLines = 1) }
}
